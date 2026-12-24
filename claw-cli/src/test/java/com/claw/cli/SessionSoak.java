package com.claw.cli;

import com.claw.core.ContextBuilder;
import com.claw.core.permission.PermissionLevel;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline lifecycle stress check. Use a disposable user.home and workspace via scripts/soak.py. */
public final class SessionSoak {
    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]).toRealPath();
        int turns = Integer.parseInt(args[1]);
        if (turns <= 0) throw new IllegalArgumentException("Positive turn count required");
        var compactions = new AtomicInteger();
        var finished = new AtomicInteger();
        var toolResults = new AtomicInteger();
        var ctx = ClawContext.create("demo","offline",work,3,PermissionLevel.READ_ONLY,event -> {
            switch (event.event()) {
                case "CompactionFinished" -> compactions.incrementAndGet();
                case "RunFinished" -> finished.incrementAndGet();
                case "ToolResultAppended" -> toolResults.incrementAndGet();
            }
        });
        var engine = ctx.engine();
        String id = engine.getSessionId();
        engine.getConversation().pin("keep-this-fact");
        engine.getConversation().tasks().add("test restored tasks");
        long start = System.nanoTime();
        int peakMessages = 0;
        for (int i=1; i<=turns; i++) {
            String answer = engine.chat("Turn " + i + ". Verify the workspace. " + "check ".repeat(100));
            if (!answer.contains("fixture.txt")) throw new AssertionError("Missing file on turn " + i);
            peakMessages = Math.max(peakMessages,engine.messageCount());
            if (i % 17 == 0) ctx.setModel("offline-" + i);
            if (i % 20 == 0 || i == turns) {
                SessionStore.save(ctx);
                var saved = SessionStore.load(id.substring(0,8));
                if (!saved.conversation().getMessages().equals(engine.getConversation().getMessages()))
                    throw new AssertionError("History mismatch on turn " + i);
                SessionStore.restore(ctx,saved);
                if (!engine.getSessionId().equals(id) || !engine.getConversation().pins().contains("keep-this-fact")
                        || engine.getConversation().tasks().items().size()!=1)
                    throw new AssertionError("Session metadata lost");
                ContextBuilder.validate(engine.getConversation().getMessages());
            }
            if (i % 250 == 0 || i == turns) {
                var runtime = Runtime.getRuntime();
                System.out.printf("turns=%d compactions=%d peakMessages=%d elapsedMs=%d usedHeapMiB=%d%n",
                        i,compactions.get(),peakMessages,(System.nanoTime()-start)/1_000_000,
                        (runtime.totalMemory()-runtime.freeMemory())/(1024*1024));
            }
        }
        if (finished.get()!=turns || toolResults.get()!=turns || (turns>=250 && compactions.get()==0))
            throw new AssertionError("Missing run, result or compaction");
    }
}
