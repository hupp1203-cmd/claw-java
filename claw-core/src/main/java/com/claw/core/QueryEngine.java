package com.claw.core;

import com.claw.core.model.Conversation;
import com.claw.core.model.Message;
import com.claw.core.permission.PermissionLevel;
import com.claw.core.permission.PermissionManager;
import com.claw.core.trace.RunTrace;
import java.util.*;
import java.util.function.Consumer;

/** Owns one session. Rebinding a model does not reset conversation, streaming or permissions. */
public class QueryEngine {
    private AgentConfig config;
    private AgentLoop.ProviderCallback provider;
    private final AgentLoop.ToolExecutor toolExecutor;
    private final PermissionManager permissions;
    private final Consumer<RunTrace.Event> sink;
    private AgentLoop loop;
    private Conversation conversation = new Conversation();
    private String sessionId = UUID.randomUUID().toString();
    private Consumer<String> onToken;

    public QueryEngine(AgentConfig config, AgentLoop.ProviderCallback provider, AgentLoop.ToolExecutor tools) {
        this(config, provider, tools, PermissionLevel.ALLOW_ALL);
    }

    public QueryEngine(AgentConfig config, AgentLoop.ProviderCallback provider, AgentLoop.ToolExecutor tools,
                       PermissionLevel level) {
        this(config, provider, tools, new PermissionManager(level), event -> {});
    }

    public QueryEngine(AgentConfig config, AgentLoop.ProviderCallback provider, AgentLoop.ToolExecutor tools,
                       PermissionManager permissions, Consumer<RunTrace.Event> sink) {
        this.toolExecutor = Objects.requireNonNull(tools);
        this.permissions = Objects.requireNonNull(permissions);
        this.sink = Objects.requireNonNull(sink);
        reconfigure(config, provider);
        conversation.setSystemPrompt(config.systemPrompt());
    }

    public void reconfigure(AgentConfig config, AgentLoop.ProviderCallback provider) {
        this.config = Objects.requireNonNull(config);
        this.provider = Objects.requireNonNull(provider);
        int budget = loop == null ? ContextBuilder.DEFAULT_INPUT_BUDGET : loop.inputBudget();
        loop = new AgentLoop(config, permissions, sink, null);
        loop.setInputBudget(budget);
    }

    public void setOnToken(Consumer<String> onToken) { this.onToken = onToken; }

    public String chat(String userMessage) {
        return chat(Message.user(Objects.requireNonNull(userMessage)));
    }

    public String chat(Message input) {
        if (input.role() != Message.Role.USER || input.hasToolCalls() || input.toolCallId() != null)
            throw new IllegalArgumentException("Expected user input");
        if (TokenCounter.countMessage(input) > loop.inputBudget())
            throw new AgentLoop.AgentLoopException("Prompt alone exceeds the input budget");
        conversation.addMessage(input);
        return continue_();
    }

    public String continue_() {
        if (conversation.messageCount() == 0) return "";
        return loop.run(conversation, provider, toolExecutor, onToken);
    }

    public String continue_(String userMessage) { return chat(userMessage); }

    /** Persistence is injected by the caller, keeping disk and provider wiring out of core. */
    public void resume(String id, Conversation restored) {
        ContextBuilder.validate(restored.getMessages());
        sessionId = Objects.requireNonNull(id);
        conversation = restored;
        if (conversation.getSystemPrompt() == null) conversation.setSystemPrompt(config.systemPrompt());
        permissions.reset();
    }

    public void forkSession() { resume(UUID.randomUUID().toString(),conversation); }
    public void clear() { resume(UUID.randomUUID().toString(), new Conversation()); }
    public String getSessionId() { return sessionId; }
    public String lastRunId() { return loop.lastRunId(); }
    public Conversation getConversation() { return conversation; }
    public AgentConfig getConfig() { return config; }
    public boolean needsCompaction() { return conversation.shouldCompact() || estimatedTokens() > loop.inputBudget(); }
    public void compact() { conversation.compact(); }
    public void setInputBudget(int budget) { loop.setInputBudget(budget); }
    public int inputBudget() { return loop.inputBudget(); }

    /** Summarize only old turns. Keep the first request, pins and newest complete turn verbatim. */
    public String compactWithSummary() {
        int end = conversation.summaryEnd(1);
        if (end == 0) return null;
        var history = new Conversation(conversation.getMessages().subList(0, end));
        history.addMessage(Message.user("""
                Summarize this history in the user's language. Capture the goal, constraints,
                decisions, changed files, errors, outstanding tasks and next steps. Do not use tools."""));
        String summary = loop.summarize(provider, ContextBuilder.build(history, loop.inputBudget()).messages());
        conversation.replaceMiddle(end, summary);
        return summary;
    }

    public int messageCount() { return conversation.messageCount(); }
    public int estimatedTokens() { return conversation.estimateTokens(); }
}
