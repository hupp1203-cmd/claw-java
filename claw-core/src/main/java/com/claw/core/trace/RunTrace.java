package com.claw.core.trace;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Metadata only. Never pass prompts, credentials, tool arguments or raw exception messages. */
public final class RunTrace {
    public record Event(String runId, String parentId, int step, long elapsedMs, String event,
                        int round, String detail) {}

    private final String id = UUID.randomUUID().toString();
    private final String parentId;
    private final long start = System.nanoTime();
    private final Consumer<Event> sink;
    private int sequence;

    public RunTrace(Consumer<Event> sink, String parentId) {
        this.sink = sink;
        this.parentId = parentId;
    }

    public String id() { return id; }

    public synchronized void emit(String event, int round, String detail) {
        sink.accept(new Event(id, parentId, ++sequence, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                event, round, detail));
    }
}
