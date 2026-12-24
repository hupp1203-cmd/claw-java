package com.claw.cli;

import com.claw.core.QueryEngine;
import com.claw.core.model.Message;
import java.util.concurrent.*;

/** A deadline for the whole agent turn, including backoff, model requests and tool waits. */
final class BatchRun {
    static String chat(QueryEngine engine, Message prompt, int seconds)
            throws InterruptedException, TimeoutException {
        var job = new FutureTask<>(() -> engine.chat(prompt));
        Thread worker = Thread.ofPlatform().name("claw-batch").unstarted(job);
        Thread shutdown = Thread.ofPlatform().unstarted(() -> {
            worker.interrupt();
            try {
                worker.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            worker.start();
            return seconds == 0 ? job.get() : job.get(seconds,TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new TimeoutException("Run timed out after " + seconds + "s. Check side effects before retrying.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException failure) throw failure;
            throw new IllegalStateException("Batch run failed",cause);
        } finally {
            try {
                if (!job.isDone()) {
                    job.cancel(true);
                    worker.join(2000);
                }
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException ignored) {
                    // JVM shutdown already in progress.
                }
            }
        }
    }
}
