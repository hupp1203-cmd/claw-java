package com.claw.cli;

import com.claw.core.trace.RunTrace.Event;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Read-only replay. Never executes a command or calls a model. */
final class RunReport {
    static final Path DIRECTORY = Path.of(System.getProperty("user.home"), ".claw-java", "runs");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TERMINAL = Set.of("RunFinished","RunFailed","RunCancelled");

    static String render(String id, int from, boolean markdown) throws IOException {
        Path path = SessionStore.resolve(DIRECTORY,id,"jsonl");
        var out = new StringBuilder();
        int sequence = 0, terminal = 0, started = 0, completed = 0, requested = 0, approved = 0, appended = 0;
        String state = "incomplete";
        try (var lines = Files.newBufferedReader(path)) {
            String line;
            while ((line = lines.readLine()) != null) {
                Event event;
                try {
                    event = JSON.readValue(line,Event.class);
                } catch (IOException e) {
                    out.append("Warning: unreadable journal entry\n");
                    continue;
                }
                if (sequence == 0) {
                    out.append(markdown ? "## Run " : "Run ").append(event.runId()).append('\n');
                    if (event.parentId() != null) out.append("Parent: ").append(event.parentId()).append('\n');
                }
                if (++sequence != event.step()) out.append("Warning: missing or duplicate step\n");
                switch (event.event()) {
                    case "ToolCallStarted" -> started++;
                    case "ToolCallFinished" -> completed++;
                    case "PermissionRequested" -> requested++;
                    case "PermissionResolved" -> approved++;
                    case "ToolResultAppended" -> appended++;
                }
                if (TERMINAL.contains(event.event())) {
                    terminal++;
                    state = event.event();
                }
                if (event.step() >= from) out.append(markdown ? "- " : "  ")
                        .append("%3d  %6dms  r%d  %-24s %s%n".formatted(event.step(), event.elapsedMs(),
                                event.round(), event.event(), event.detail()));
            }
        }
        if (terminal == 1 && state.equals("RunCancelled")) {
            out.append("Interrupted: ").append(started - completed).append(" tools in progress\n");
        } else if (terminal != 1 || started != completed || approved != requested || appended != requested)
            out.append("Warning: incomplete or inconsistent run\n");
        return out.append(state).append(" | ").append(completed).append(" tools | ")
                .append(approved).append(" decisions | ").append(sequence).append(" events\n").toString();
    }
}
