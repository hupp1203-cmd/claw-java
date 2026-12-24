package com.claw.core;

import com.claw.core.AgentLoop.LoopResponse.*;
import com.claw.core.model.*;
import com.claw.core.permission.*;
import com.claw.core.trace.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeTest {
    private final AgentConfig config = AgentConfig.of("test", "fake").withSystemPrompt("system");
    private final List<RunTrace.Event> events = new CopyOnWriteArrayList<>();
    private final ToolCall call = new ToolCall("a","read_file",Map.of("path","secret"));
    private final AgentLoop.ToolExecutor failTool = tool -> fail("unexpected execution");
    private final ToolUse use = new ToolUse("working",List.of(call));

    @Test void cannotBypassPermissionAtRoundLimit() {
        var loop = new AgentLoop(config.withMaxToolRounds(1), PermissionLevel.NONE);
        var conv = new Conversation();
        assertThrows(AgentLoop.AgentLoopException.class, () -> loop.run(conv, (m,s) -> use, failTool));
        assertEquals(2,conv.messageCount());
        assertTrue(conv.getMessages().getLast().textContent().contains("Permission denied"));
        ContextBuilder.validate(conv.getMessages());
    }

    @Test void rememberAndReset() {
        var pm = new PermissionManager();
        AtomicInteger prompts = new AtomicInteger();
        pm.setPrompt(tool -> {
            prompts.incrementAndGet();
            return PermissionManager.Decision.ALWAYS;
        });
        assertTrue(pm.approve(call));
        assertTrue(pm.approve(call));
        assertEquals(1,prompts.get());
        pm.reset();
        pm.setPrompt(tc -> PermissionManager.Decision.NEVER);
        assertFalse(pm.approve(call));
        assertFalse(pm.shouldAsk(call.name()));
    }

    @Test void approvalScopesAndReadOnlyGrants() {
        var pm = new PermissionManager();
        var command = new ToolCall("one","bash",Map.of("command","pwd"));
        pm.setPrompt(tc -> PermissionManager.Decision.ALWAYS);
        assertTrue(pm.approve(command));
        pm.setPrompt(tc -> PermissionManager.Decision.NO);
        assertTrue(pm.approve(command));
        assertFalse(pm.approve(new ToolCall("two","bash",Map.of("command","ls"))));
        pm.setLevel(PermissionLevel.READ_ONLY);
        pm.grant(Set.of("edit"));
        assertTrue(pm.approve(call,true));
        assertTrue(pm.approve(new ToolCall("three","edit",Map.of())));
        assertFalse(pm.approve(command));
        pm.setLevel(PermissionLevel.NONE);
        assertFalse(pm.approve(call,true));
    }

    @Test void retry429() {
        AtomicInteger attempts = new AtomicInteger();
        var loop = new AgentLoop(config,new PermissionManager(),events::add,null);
        String answer = loop.run(new Conversation(), (m,s) -> {
            if (attempts.incrementAndGet()==1) throw new ProviderFailure(ProviderFailure.Kind.RATE_LIMIT,"429",0);
            return new Text("ok");
        },failTool);
        assertEquals("ok",answer);
        assertEquals(2,attempts.get());
        assertEquals(1,events.stream().filter(e -> e.event().equals("RetryScheduled")).count());
        assertEquals("RunFinished",events.getLast().event());
    }

    @Test void neverReplayPartialResponseOrAuthFailure() {
        for (var kind : List.of(ProviderFailure.Kind.AUTH, ProviderFailure.Kind.SERVER)) {
            AtomicInteger attempts = new AtomicInteger();
            assertThrows(AgentLoop.AgentLoopException.class, () ->
                new AgentLoop(config).run(new Conversation(), (m,s) -> {
                    attempts.incrementAndGet();
                    if (kind==ProviderFailure.Kind.SERVER) s.accept("partial");
                    throw new ProviderFailure(kind,"error",0);
                },failTool,t -> {}));
            assertEquals(1,attempts.get());
        }
    }

    @Test void parallelReadsPreserveOrderAndBarrier() {
        var conv = new Conversation();
        var first = new CountDownLatch(2);
        var finished = new AtomicInteger();
        var tools = new AgentLoop.ToolExecutor() {
            @Override public boolean readOnly(ToolCall c) { return c.name().equals("read_file"); }
            public ToolResult execute(ToolCall c) throws Exception {
                if (readOnly(c)) {
                    first.countDown();
                    assertTrue(first.await(2,TimeUnit.SECONDS));
                    finished.incrementAndGet();
                } else assertEquals(2,finished.get());
                return ToolResult.success(c.id(),c.name());
            }
        };
        List<ToolCall> calls = List.of(call,new ToolCall("b","read_file",Map.of()),new ToolCall("c","edit",Map.of()));
        new AgentLoop(config).run(conv,(m,s) -> m.isEmpty() ? new ToolUse("",calls) : new Text("done"),tools);
        assertEquals(List.of("a","b","c"),conv.getMessages().stream().filter(m -> m.role()==Message.Role.TOOL)
                .map(Message::toolCallId).toList());
    }

    @Test void cancelAndResume() throws Exception {
        var loop = new AgentLoop(config,new PermissionManager(PermissionLevel.ALLOW_ALL),events::add,null);
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var conversation = new Conversation();
        var task = new FutureTask<>(() -> loop.run(conversation,(m,s) -> use, tc -> {
            started.countDown();
            try { Thread.sleep(10000); } finally { stopped.countDown(); }
            return ToolResult.success(tc.id(),"never");
        }));
        Thread worker = Thread.startVirtualThread(task);
        assertTrue(started.await(3,TimeUnit.SECONDS));
        worker.interrupt();
        var error = assertThrows(ExecutionException.class, () -> task.get(3,TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class,error.getCause());
        assertTrue(stopped.await(2,TimeUnit.SECONDS));
        assertEquals("RunCancelled",events.getLast().event());
        ContextBuilder.validate(conversation.getMessages());
    }

    @Test void modelContextErrorUsesOneSmallerView() {
        var conv = new Conversation(List.of(Message.user("read file"),new Message(Message.Role.ASSISTANT,"",List.of(call)),
                Message.tool("a","large ".repeat(5000))));
        var loop = new AgentLoop(config,new PermissionManager(),events::add,null);
        AtomicInteger requests = new AtomicInteger();
        String answer = loop.run(conv,(messages,tokens) -> {
            if (requests.incrementAndGet() == 1)
                throw new ProviderFailure(ProviderFailure.Kind.CONTEXT_LIMIT,"context overflow",0);
            assertTrue(messages.getLast().textContent().length()<512);
            return new Text("ok");
        },failTool);
        assertEquals("ok",answer);
        assertEquals(2,requests.get());
        assertEquals(30000,conv.getMessages().get(2).textContent().length());
    }

    @Test void oversizedPromptDoesNotPolluteSession() {
        var engine = new QueryEngine(config,(m,s)->new Text("ok"),failTool);
        engine.setInputBudget(20);
        assertThrows(AgentLoop.AgentLoopException.class,()->engine.chat("token ".repeat(300)));
        assertEquals(0,engine.messageCount());
        assertEquals("ok",engine.chat("hi"));
    }

    @Test void contextBudgetDoesNotDestroyHistory() {
        var conv = new Conversation(List.of(Message.user("goal"),new Message(Message.Role.ASSISTANT,"",List.of(call)),
                Message.tool("a","line\n".repeat(5000))));
        var view = ContextBuilder.build(conv,1000);
        assertEquals(1,view.trimmed());
        assertTrue(view.tokens()<1000);
        assertEquals(25000,conv.getMessages().getLast().textContent().length());
        assertThrows(IllegalArgumentException.class, () -> ContextBuilder.validate(List.of(Message.tool("a","orphan"))));
    }

    @Test void preservePinnedFactsAndRecentToolChain() {
        var engine = new QueryEngine(config,(m,s) -> new Text("summary"),failTool);
        var conv = engine.getConversation();
        conv.pin("use Java 21");
        conv.addMessages(List.of(Message.user("goal"),Message.assistant("old"),Message.user("middle"),
                Message.assistant("old"),Message.user("recent"),new Message(Message.Role.ASSISTANT,"",List.of(call)),
                Message.tool("a","important"),Message.assistant("ok")));
        int before = conv.estimateTokens();
        assertEquals("summary",engine.compactWithSummary());
        assertEquals(6,engine.messageCount());
        assertTrue(conv.buildModelMessages().getFirst().textContent().contains("Java 21"));
        assertEquals("goal",conv.getMessages().getFirst().textContent());
        assertEquals("important",conv.getMessages().get(4).textContent());
        assertEquals(engine.estimatedTokens(),TokenCounter.countMessages(conv.buildModelMessages()));
        ContextBuilder.validate(conv.getMessages());
    }

    @Test void journalNeverWritesContent(@TempDir Path dir) throws Exception {
        var loop = new AgentLoop(config,new PermissionManager(PermissionLevel.NONE),new JsonlTraceSink(dir),null);
        loop.run(new Conversation(), (m,s)->m.isEmpty()?use:new Text("secret"),failTool);
        var journal = Files.readString(dir.resolve(loop.lastRunId()+".jsonl"));
        assertFalse(journal.contains("secret"));
        assertTrue(journal.contains("PermissionResolved"));
    }

    @Test void cancelAllChildren() throws Exception {
        var started = new CountDownLatch(2);
        var stopped = new CountDownLatch(2);
        var dispatcher = new SubAgentDispatcher(config,(m,s) -> {
            started.countDown();
            try { Thread.sleep(10000); } finally { stopped.countDown(); }
            return new Text("late");
        },failTool,Duration.ofSeconds(5));
        var spec = new SubAgentDispatcher.SubAgentSpec("one","test");
        var task = new FutureTask<>(() -> dispatcher.dispatchAndMerge(List.of(spec,spec)));
        Thread parent = Thread.startVirtualThread(task);
        assertTrue(started.await(3,TimeUnit.SECONDS));
        parent.interrupt();
        assertTrue(stopped.await(3,TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class,
                assertThrows(ExecutionException.class, () -> task.get(2,TimeUnit.SECONDS)).getCause());
    }
}
