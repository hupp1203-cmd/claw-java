package com.claw.cli;

import com.claw.core.*;
import com.claw.core.model.*;
import com.claw.core.permission.*;
import com.claw.core.trace.RunTrace;
import com.claw.tools.ToolRegistry;
import com.claw.tools.builtin.*;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Replay scripted model decisions against disposable fixtures. No shell, network or live credentials. */
final class EvalRunner {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Scenario(String id, String prompt, Map<String,String> files, String permission,
                    List<Step> steps, Expected expect) {}
    record Step(String text, List<ToolCall> calls, ProviderFailure.Kind error, String lastContains) {}
    record Expected(String answer, String failure, List<String> tools, Map<String,String> files,
                    int retries, int denied, int toolErrors) {}
    record Result(String id, boolean passed, int providerCalls, int toolCalls, int retries,
                  int denied, int toolErrors, int estimatedTokens, long durationMs, List<String> problems) {}
    record Report(int passed, int total, double passRate, List<Result> results) {}

    static Report run(Path path) throws IOException {
        List<Path> files;
        if (Files.isDirectory(path)) {
            try (var entries = Files.list(path)) {
                files = entries.filter(p -> p.toString().endsWith(".json"))
                        .filter(p -> Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).sorted().toList();
            }
        } else files = List.of(path);
        if (files.isEmpty()) throw new IllegalArgumentException("No .json eval cases found");
        var results = new ArrayList<Result>();
        for (var file : files) {
            if (Files.size(file) > 1_048_576) throw new IllegalArgumentException("Case exceeds 1 MiB");
            Scenario test = JSON.readValue(file.toFile(),Scenario.class);
            Path root = Files.createTempDirectory("claw-eval-");
            try {
                results.add(evaluate(test,root));
            } finally {
                try (var paths = Files.walk(root)) {
                    for (var item : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(item);
                }
            }
        }
        int passed = (int) results.stream().filter(Result::passed).count();
        return new Report(passed,results.size(),(double)passed/results.size(),results);
    }

    private static Result evaluate(Scenario test, Path root) throws IOException {
        long start = System.nanoTime();
        var problems = new ArrayList<String>();
        Map<String,String> fixture = test.files() == null ? Map.of() : test.files();
        for (var file : fixture.entrySet()) {
            Path target = root.resolve(file.getKey()).normalize();
            if (Path.of(file.getKey()).isAbsolute() || !target.startsWith(root) || target.equals(root))
                throw new IllegalArgumentException("Invalid fixture path");
            Files.createDirectories(target.getParent());
            Files.writeString(target,file.getValue(),StandardOpenOption.CREATE_NEW);
        }
        var registry = new ToolRegistry();
        registry.register(new FindTool(root));
        registry.register(new ReadFileTool(root));
        registry.register(new GrepTool(root));
        registry.register(new WriteFileTool(root));
        registry.register(new EditTool(root));
        var events = new CopyOnWriteArrayList<RunTrace.Event>();
        var index = new AtomicInteger();
        AgentLoop.ProviderCallback provider = (messages,onToken) -> {
            int stepNumber = index.getAndIncrement();
            if (stepNumber >= test.steps().size()) throw new IllegalStateException("Script exhausted");
            var step = test.steps().get(stepNumber);
            if (step.lastContains() != null && !messages.getLast().textContent().contains(step.lastContains()))
                problems.add("Unexpected input at step " + (stepNumber+1));
            if (step.error() != null) throw new ProviderFailure(step.error(),"Scripted failure",0);
            if (step.calls() != null) return new AgentLoop.LoopResponse.ToolUse(step.text(),step.calls());
            return new AgentLoop.LoopResponse.Text(Objects.requireNonNull(step.text()));
        };
        var tools = new AgentLoop.ToolExecutor() {
            public boolean readOnly(ToolCall call) {
                return registry.get(call.name()) != null && registry.get(call.name()).readOnly();
            }
            public String label(ToolCall call) { return call.name(); }
            public ToolResult execute(ToolCall call) throws Exception {
                var out = registry.run(call.name(),call.arguments());
                return new ToolResult(call.id(),out.content(),out.failed(),out.errorType(),out.exitCode(),out.truncated());
            }
        };
        var permissions = new PermissionManager(ClawApplication.parseLevel(test.permission()));
        var engine = new QueryEngine(AgentConfig.of("script","offline"),provider,tools,permissions,events::add);
        String answer = null, failure = null;
        try {
            answer = engine.chat(test.prompt());
        } catch (AgentLoop.AgentLoopException e) {
            failure = e.getCause() instanceof ProviderFailure p ? p.kind().name() : e.getMessage();
        }
        var expected = Objects.requireNonNull(test.expect());
        if (index.get() != test.steps().size()) problems.add("Unexpected provider call count");
        if (!Objects.equals(expected.failure(),failure)) problems.add("Unexpected failure: " + failure);
        if (!Objects.equals(expected.answer(),answer)) problems.add("Unexpected answer");
        List<String> executed = events.stream().filter(e -> e.event().equals("ToolCallStarted"))
                .sorted(Comparator.comparingInt(RunTrace.Event::round)
                        .thenComparingInt(e -> Integer.parseInt(e.detail().split(" ")[0].substring(6))))
                .map(e -> e.detail().split("tool=",2)[1]).toList();
        if (!executed.equals(expected.tools())) problems.add("Unexpected tools: " + executed);
        int retries = 0, denied = 0, errors = 0;
        for (var event : events) {
            if (event.event().equals("RetryScheduled")) retries++;
            if (event.event().equals("PermissionResolved") && event.detail().endsWith(" denied")) denied++;
            if (event.event().equals("ToolCallFinished") && !event.detail().contains("status=ok ")) errors++;
        }
        if (expected.retries() != retries) problems.add("Unexpected retry count");
        if (expected.denied() != denied) problems.add("Unexpected denial count");
        if (expected.toolErrors() != errors) problems.add("Unexpected tool error count");
        Map<String,String> actual = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (var file : paths.filter(Files::isRegularFile).toList())
                actual.put(root.relativize(file).toString().replace(java.io.File.separatorChar,'/'),Files.readString(file));
        }
        if (!actual.equals(expected.files() == null ? fixture : expected.files())) problems.add("Unexpected file diff");
        ContextBuilder.validate(engine.getConversation().getMessages());
        return new Result(test.id(),problems.isEmpty(),index.get(),executed.size(),retries,denied,errors,
                engine.estimatedTokens(),(System.nanoTime()-start)/1_000_000,problems);
    }
}
