package com.claw.core.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.*;
import java.util.function.Consumer;

/** Append immediately so a crash leaves a readable journal. Logging failure must not repeat side effects. */
public final class JsonlTraceSink implements Consumer<RunTrace.Event> {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory;
    private volatile boolean failed;

    public JsonlTraceSink(Path directory) { this.directory = directory; }

    @Override public void accept(RunTrace.Event event) {
        if (failed) return;
        try {
            Files.createDirectories(directory);
            Path file = directory.resolve(event.runId() + ".jsonl");
            Files.writeString(file, JSON.writeValueAsString(event) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | SecurityException e) {
            failed = true;
            LoggerFactory.getLogger(getClass()).warn("Cannot write run journal: {}", e.getMessage());
        }
    }
}
