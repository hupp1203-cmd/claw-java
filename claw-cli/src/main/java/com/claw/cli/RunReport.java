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

    record Summary(String id, String parentId, String state, long durationMs, int requests,
                   int retries, int tools, int denied, int errors) {
        String line() {
            return "%s  %-13s %6dms  requests=%d  retries=%d  tools=%d  denied=%d  errors=%d%s"
                    .formatted(id,state,durationMs,requests,retries,tools,denied,errors,
                            parentId == null ? "" : "  parent=" + parentId);
        }
    }

    static List<Summary> recent() throws IOException {
        var result = new ArrayList<Summary>();
        for (var file : SessionStore.files(DIRECTORY,"jsonl").stream().limit(30).toList()) {
            try (var lines = Files.newBufferedReader(file)) {
                String state = "incomplete", parent = null;
                long elapsed = 0;
                int requests = 0, retries = 0, tools = 0, denied = 0, errors = 0;
                String line;
                while ((line = lines.readLine()) != null) {
                    Event event = JSON.readValue(line,Event.class);
                    elapsed = event.elapsedMs();
                    parent = event.parentId();
                    if (TERMINAL.contains(event.event())) state = event.event();
                    switch (event.event()) {
                        case "ProviderRequestStarted" -> requests++;
                        case "RetryScheduled" -> retries++;
                        case "ToolCallFinished" -> {
                            tools++;
                            if (event.status() != null && !event.status().equals("ok")) errors++;
                        }
                        case "PermissionResolved" -> { if ("denied".equals(event.status())) denied++; }
                    }
                }
                result.add(new Summary(file.getFileName().toString().substring(0,36),parent,state,elapsed,
                        requests,retries,tools,denied,errors));
            } catch (IOException | RuntimeException ignored) {
                // A partial line at the end of an active run should not prevent listing completed runs.
            }
        }
        return result;
    }

    static String render(String id, int from, boolean markdown) throws IOException {
        Path path = SessionStore.resolve(DIRECTORY,id,"jsonl");
        var out = new StringBuilder();
        int sequence = 0, terminal = 0, started = 0, completed = 0, requested = 0, approved = 0, appended = 0;
        String state = "incomplete";
        var permissions = new HashMap<String,String>();
        var running = new HashSet<String>();
        var results = new HashSet<String>();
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
                if (event.toolIndex() != null) {
                    String key = event.round() + "/" + event.toolIndex();
                    boolean valid = switch (event.event()) {
                        case "PermissionResolved" -> permissions.putIfAbsent(key,event.status()) == null;
                        case "ToolCallStarted" -> "allowed".equals(permissions.get(key)) && running.add(key);
                        case "ToolCallFinished" -> running.remove(key);
                        case "ToolResultAppended" -> permissions.containsKey(key) && !running.contains(key)
                                && results.add(key);
                        default -> true;
                    };
                    if (!valid) out.append("Warning: unexpected tool event at step ").append(sequence).append('\n');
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
