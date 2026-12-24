package com.claw.tools.builtin;

import java.nio.file.Path;

import com.claw.tools.Outcome;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Executes shell commands via ProcessBuilder.
 * Captures stdout and stderr using virtual threads. Output limited to 50KB.
 */
public class BashTool extends WorkspaceTool {
    public BashTool() { this(null); }
    public BashTool(Path directory) { super(directory); }

    private static final int MAX_OUTPUT_BYTES = 50 * 1024; // 50KB
    private static final long TIMEOUT_SECONDS = 30;

    @Override
    public String name() {
        return "bash";
    }

    @Override
    public String description() {
        return "Execute a shell command via bash. Returns exit code, stdout, and stderr.";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(TIMEOUT_SECONDS);
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "command", Map.of(
                    "type", "string",
                    "description", "The shell command to execute"
                )
            ),
            "required", List.of("command")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        return run(arguments).content();
    }

    @Override
    public Outcome run(Map<String, Object> arguments) throws Exception {
        String command = (String) arguments.get("command");
        if (command == null || command.isBlank()) return Outcome.error("validation", "Missing command");
        var builder = new ProcessBuilder("bash", "--noprofile", "--norc", "-c", command);
        builder.directory(workingDirectory().toFile());
        builder.environment().keySet().retainAll(List.of("PATH", "HOME", "USER", "LANG", "LC_ALL",
                "JAVA_HOME", "TMPDIR", "SHELL", "TERM", "TZ"));
        var process = builder.start();
        var out = capture(process.getInputStream());
        var err = capture(process.getErrorStream());
        try {
            process.getOutputStream().close();
            if (!process.waitFor(timeout().toMillis(), TimeUnit.MILLISECONDS))
                return Outcome.error("timeout", "Command timed out");
            var stdout = out.get(2, TimeUnit.SECONDS);
            var stderr = err.get(2, TimeUnit.SECONDS);
            int code = process.exitValue();
            String content = "Exit code: " + code + "\n"
                    + (stdout.text.isEmpty() ? "" : "stdout:\n" + stdout.text + "\n")
                    + (stderr.text.isEmpty() ? "" : "stderr:\n" + stderr.text);
            return new Outcome(content, code == 0 ? null : "exit", code,
                    stdout.text, stderr.text, stdout.truncated || stderr.truncated);
        } finally {
            if (process.isAlive()) {
                var descendants = process.descendants().toList();
                for (var child : descendants.reversed()) child.destroyForcibly();
                process.destroyForcibly();
            }
            out.cancel(true);
            err.cancel(true);
        }
    }

    private record Capture(String text, boolean truncated) {}

    private static FutureTask<Capture> capture(InputStream stream) {
        var task = new FutureTask<>(() -> {
            try (stream) {
                byte[] bytes = stream.readNBytes(MAX_OUTPUT_BYTES);
                // Drain the rest so large outputs cannot deadlock the child or induce SIGPIPE.
                boolean truncated = stream.transferTo(java.io.OutputStream.nullOutputStream()) > 0;
                return new Capture(new String(bytes, StandardCharsets.UTF_8)
                        + (truncated ? "\n... (truncated)" : ""), truncated);
            }
        });
        // Native process pipes may pin Java 21 carrier threads and starve cancellation.
        Thread.ofPlatform().daemon().name("claw-bash-drain").start(task);
        return task;
    }
}
