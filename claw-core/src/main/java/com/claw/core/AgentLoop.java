package com.claw.core;

import com.claw.core.model.*;
import com.claw.core.permission.PermissionLevel;
import com.claw.core.permission.PermissionManager;
import com.claw.core.trace.RunTrace;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** One run owns one thread. Interrupting that thread cancels provider, retry and tool waits. */
public class AgentLoop {
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_PARALLEL = 4;
    private final AgentConfig config;
    private final PermissionManager permissions;
    private final Consumer<RunTrace.Event> sink;
    private final String parentId;
    private volatile String lastRunId;
    private int inputBudget = ContextBuilder.DEFAULT_INPUT_BUDGET;

    public AgentLoop(AgentConfig config) { this(config, PermissionLevel.ALLOW_ALL); }

    public AgentLoop(AgentConfig config, PermissionLevel level) {
        this(config, new PermissionManager(level), event -> {}, null);
    }

    public AgentLoop(AgentConfig config, PermissionManager permissions,
                     Consumer<RunTrace.Event> sink, String parentId) {
        this.config = Objects.requireNonNull(config);
        this.permissions = Objects.requireNonNull(permissions);
        this.sink = Objects.requireNonNull(sink);
        this.parentId = parentId;
    }

    public String lastRunId() { return lastRunId; }
    public void setInputBudget(int budget) {
        if (budget < 1) throw new IllegalArgumentException("Input budget must be positive");
        inputBudget = budget;
    }
    public int inputBudget() { return inputBudget; }

    public String run(Conversation conversation, ProviderCallback provider, ToolExecutor tools) {
        return run(conversation, provider, tools, null);
    }

    public String run(Conversation conversation, ProviderCallback provider,
                      ToolExecutor tools, Consumer<String> onToken) {
        return traced(trace -> {
            StringBuilder answer = new StringBuilder();
            for (int round = 1; round <= config.maxToolRounds() + 1; round++) {
                checkCancelled();
                if (conversation.shouldCompact() || conversation.estimateTokens() > inputBudget) {
                    int before = conversation.messageCount();
                    trace.emit("CompactionStarted", round, "messages=" + before);
                    conversation.compact();
                    trace.emit("CompactionFinished", round, "messages=" + conversation.messageCount());
                }
                var view = ContextBuilder.build(conversation, inputBudget);
                trace.emit("ContextBuilt", round, "tokens=" + view.tokens() + " trimmed=" + view.trimmed());
                boolean finalRound = round > config.maxToolRounds();
                List<Message> messages = view.messages();
                if (finalRound) {
                    var copy = new ArrayList<>(messages);
                    copy.add(Message.user("Tool round limit reached. Answer now using only existing results."));
                    messages = List.copyOf(copy);
                }
                var response = request(provider, messages, onToken,
                        !finalRound && permissions.getLevel() != PermissionLevel.NONE, trace, round);
                checkCancelled();
                if (response instanceof LoopResponse.Text(var text)) {
                    conversation.addMessage(Message.assistant(text));
                    return answer.append(text).toString();
                }
                var use = (LoopResponse.ToolUse) response;
                if (finalRound) throw new AgentLoopException("Tool round limit reached. No further tools executed.");
                String text = Objects.requireNonNullElse(use.text(), "");
                answer.append(text);
                if (use.toolCalls().isEmpty()) {
                    conversation.addMessage(Message.assistant(text));
                    return answer.toString();
                }
                runTools(conversation, text, use.toolCalls(), tools, trace, round);
            }
            throw new AgentLoopException("Invalid tool round limit");
        });
    }

    String summarize(ProviderCallback provider, List<Message> messages) {
        return traced(trace -> {
            trace.emit("CompactionStarted", 0, "summary");
            var response = request(provider, messages, null, false, trace, 0);
            if (!(response instanceof LoopResponse.Text(var text)) || text.isBlank())
                throw new AgentLoopException("Expected a text summary");
            trace.emit("CompactionFinished", 0, "chars=" + text.length());
            return text;
        });
    }

    private interface Run { String execute(RunTrace trace) throws Exception; }

    private String traced(Run run) {
        var trace = new RunTrace(sink, parentId);
        lastRunId = trace.id();
        trace.emit("RunStarted", 0, "maxRounds=" + config.maxToolRounds());
        try {
            String answer = run.execute(trace);
            trace.emit("RunFinished", 0, "chars=" + answer.length());
            return answer;
        } catch (Exception e) {
            if (e instanceof InterruptedException || e instanceof CancellationException
                    || Thread.currentThread().isInterrupted()) {
                // NIO writes fail on interrupted threads. Restore the flag after journalling.
                Thread.interrupted();
                trace.emit("RunCancelled", 0, "cancelled");
                Thread.currentThread().interrupt();
                throw new CancellationException("Run cancelled");
            }
            trace.emit("RunFailed", 0, e instanceof ProviderFailure p ? p.kind().name() : e.getClass().getSimpleName());
            if (e instanceof AgentLoopException failure) throw failure;
            throw new AgentLoopException("Run failed: " + e.getMessage(), e);
        }
    }

    private LoopResponse request(ProviderCallback provider, List<Message> messages, Consumer<String> onToken,
                                 boolean enableTools, RunTrace trace, int round) throws Exception {
        var emitted = new java.util.concurrent.atomic.AtomicBoolean();
        Consumer<String> stream = onToken == null ? null : token -> {
            if (!token.isEmpty()) emitted.set(true);
            onToken.accept(token);
        };
        boolean reduced = false;
        for (int attempt = 1; ; attempt++) {
            checkCancelled();
            trace.emit("ProviderRequestStarted", round, "attempt=" + attempt + " tools=" + enableTools);
            try {
                var response = Objects.requireNonNull(provider.complete(messages, stream, enableTools));
                trace.emit("ProviderRequestFinished", round, response instanceof LoopResponse.Text ? "text" : "tools");
                return response;
            } catch (ProviderFailure error) {
                trace.emit("ProviderRequestFailed", round, error.kind().name());
                if (attempt >= MAX_ATTEMPTS || emitted.get()) throw error;
                if (error.kind() == ProviderFailure.Kind.CONTEXT_LIMIT && !reduced) {
                    var smaller = ContextBuilder.reduced(messages);
                    if (smaller == messages) throw error;
                    messages = smaller;
                    reduced = true;
                    trace.emit("RetryScheduled",round,"reason=CONTEXT_LIMIT attempt=" + (attempt+1));
                    trace.emit("ContextBuilt",round,"tokens=" + TokenCounter.countMessages(messages) + " reduced=true");
                    continue;
                }
                if (!error.retryable() || error.retryAfterMillis() > 30_000) throw error;
                long delay = Math.max(error.retryAfterMillis(),
                        (250L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(100));
                trace.emit("RetryScheduled", round, "delayMs=" + delay + " reason=" + error.kind() + " attempt=" + (attempt+1));
                Thread.sleep(delay);
            }
        }
    }

    private static void checkCancelled() throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
    }

    private void runTools(Conversation conversation, String text, List<ToolCall> calls,
                          ToolExecutor executor, RunTrace trace, int round) throws Exception {
        if (calls.size() > 64) throw new AgentLoopException("Too many tools in one turn");
        Set<String> ids = new HashSet<>();
        for (ToolCall call : calls) {
            if (call.id().isBlank() || call.name().isBlank() || !ids.add(call.id()))
                throw new AgentLoopException("Invalid or duplicate tool call identifier");
        }
        conversation.addMessage(new Message(Message.Role.ASSISTANT, text, calls));
        int appended = 0;
        try {
            while (appended < calls.size()) {
                checkCancelled();
                int start = appended;
                int end = start + 1;
                if (executor.readOnly(calls.get(start))) {
                    while (end < calls.size() && end - start < MAX_PARALLEL && executor.readOnly(calls.get(end))) end++;
                }
                var batch = new ArrayList<FutureTask<ToolResult>>();
                for (int i = start; i < end; i++) {
                    checkCancelled();
                    var call = calls.get(i);
                    int index = i;
                    String tool = executor.label(call);
                    String label = "index=" + index + " tool=" + tool;
                    trace.emit("PermissionRequested", round, label,index,tool,null);
                    boolean approved = permissions.approve(call, executor.readOnly(call));
                    String decision = approved ? "allowed" : "denied";
                    trace.emit("PermissionResolved", round, label + " " + decision,index,tool,decision);
                    batch.add(new FutureTask<>(() -> approved
                            ? execute(executor, call, trace, round, index, tool)
                            : ToolResult.error(call.id(), "Permission denied: " + call.name())));
                }
                var workers = new ArrayList<Thread>();
                try {
                    for (var task : batch) {
                        checkCancelled();
                        workers.add(Thread.startVirtualThread(task));
                    }
                    for (var task : batch) {
                        var result = task.get();
                        conversation.addMessage(Message.tool(result.toolCallId(),
                                (result.isError() ? "[ERROR] " : "") + result.content()));
                        trace.emit("ToolResultAppended", round, "index=" + appended, appended,
                                executor.label(calls.get(appended)), result.isError() ? "error" : "ok");
                        appended++;
                    }
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof InterruptedException) throw new InterruptedException();
                    if (e.getCause() instanceof CancellationException cancelled) throw cancelled;
                    throw e;
                } finally {
                    batch.forEach(task -> task.cancel(true));
                    // Give interrupted process tools a bounded opportunity to reap their children before CLI exit.
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(750);
                    for (Thread worker : workers) {
                        long left = deadline - System.nanoTime();
                        if (worker.isAlive() && left > 0) worker.join(java.time.Duration.ofNanos(left));
                    }
                }
            }
        } finally {
            // A cancelled turn must never leave dangling tool calls in a resumable session.
            while (appended < calls.size()) {
                conversation.addMessage(Message.tool(calls.get(appended++).id(),
                        "[ERROR] Interrupted. Verify any side effects before retrying."));
            }
        }
    }

    private ToolResult execute(ToolExecutor executor, ToolCall call, RunTrace trace, int round,
                               int index, String tool) throws InterruptedException {
        String label = "index=" + index + " tool=" + tool;
        checkCancelled();
        long start = System.nanoTime();
        trace.emit("ToolCallStarted", round, label,index,tool,null);
        ToolResult result;
        try {
            result = executor.execute(call, trace.id());
            if (!call.id().equals(result.toolCallId())) throw new IllegalStateException("Mismatched tool result");
        } catch (InterruptedException | CancellationException e) {
            throw e;
        } catch (Exception e) {
            result = ToolResult.error(call.id(), "Tool execution failed: " + e.getMessage());
        }
        String status = result.isError() ? result.errorType() : "ok";
        trace.emit("ToolCallFinished", round, label + " status=" + status
                + " ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                + " truncated=" + result.truncated() + (result.exitCode() == null ? "" : " exit=" + result.exitCode()),index,tool,status);
        return result;
    }

    public sealed interface LoopResponse {
        record Text(String content) implements LoopResponse {}
        record ToolUse(String text, List<ToolCall> toolCalls) implements LoopResponse {}
    }

    @FunctionalInterface
    public interface ProviderCallback {
        LoopResponse complete(List<Message> messages, Consumer<String> onToken) throws Exception;
        default LoopResponse complete(List<Message> messages, Consumer<String> onToken, boolean enableTools)
                throws Exception { return complete(messages, onToken); }
    }

    @FunctionalInterface
    public interface ToolExecutor {
        ToolResult execute(ToolCall call) throws Exception;
        default ToolResult execute(ToolCall call, String runId) throws Exception { return execute(call); }
        default boolean readOnly(ToolCall call) { return false; }
        default String label(ToolCall call) { return "custom"; }
    }

    public static class AgentLoopException extends RuntimeException {
        public AgentLoopException(String message) { super(message); }
        public AgentLoopException(String message, Throwable cause) { super(message, cause); }
    }
}
