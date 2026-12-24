package com.claw.core.trace;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Metadata only. Never pass prompts, credentials, tool arguments or raw exception messages. */
public final class RunTrace {
    public record Event(String runId, String parentId, int step, long elapsedMs, String event,
                        int round, String detail, Integer toolIndex, String tool, String status) {}

    private final String id = UUID.randomUUID().toString();
    private final String parentId;
    private final long start = System.nanoTime();
    private final Consumer<Event> sink;
    private int sequence;
    private boolean closed;

    public RunTrace(Consumer<Event> sink, String parentId) {
        this.sink = sink;
        this.parentId = parentId;
    }

    public String id() { return id; }

    public void emit(String event, int round, String detail) {
        emit(event,round,detail,null,null,null);
    }

    public synchronized void emit(String event, int round, String detail,
                                  Integer toolIndex, String tool, String status) {
        if (closed) return;
        if (event.equals("RunFinished") || event.equals("RunFailed") || event.equals("RunCancelled")) closed = true;
        sink.accept(new Event(id, parentId, ++sequence, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                event, round, detail, toolIndex, tool, status));
    }
}
