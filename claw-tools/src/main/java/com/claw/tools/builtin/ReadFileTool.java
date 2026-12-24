package com.claw.tools.builtin;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Reads a file and returns its content with line numbers.
 * Supports offset (start line, 1-indexed) and limit (max lines).
 */
public class ReadFileTool extends WorkspaceTool {
    public ReadFileTool() { this(null); }
    public ReadFileTool(Path directory) { super(directory); }
    @Override public boolean readOnly() { return true; }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "Read a file with line numbers. Specify path, optional offset (default 1), and limit (default 500).";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "path", Map.of(
                    "type", "string",
                    "description", "Path to the file to read"
                ),
                "offset", Map.of(
                    "type", "integer",
                    "description", "Line number to start reading from (1-indexed)",
                    "default", 1
                ),
                "limit", Map.of(
                    "type", "integer",
                    "description", "Maximum number of lines to read",
                    "default", 500
                )
            ),
            "required", List.of("path")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        String pathStr = (String) arguments.get("path");
        if (pathStr == null || pathStr.isBlank()) {
            return "Error: path parameter is required";
        }

        Path path = resolve(pathStr);
        if (!Files.exists(path)) {
            return "Error: File not found: " + pathStr;
        }
        if (!Files.isRegularFile(path)) {
            return "Error: Not a regular file: " + pathStr;
        }

        if (Files.size(path) > MAX_FILE_BYTES) return "Error: File exceeds 8 MiB";
        int offset = ((Number) arguments.getOrDefault("offset", 1)).intValue();
        int limit = ((Number) arguments.getOrDefault("limit", 500)).intValue();
        if (offset < 1 || limit < 1) return "Error: offset and limit must be positive";
        var out = new StringBuilder();
        int number = 0;
        try (BufferedReader reader = Files.newBufferedReader(path)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (++number < offset) continue;
                if (number - offset >= limit || out.length() >= MAX_CHARS) {
                    out.append("... (truncated, continue at offset ").append(number).append(")\n");
                    break;
                }
                if (line.indexOf(0) >= 0) return "Error: Binary file";
                out.append(number).append("|");
                if (line.length() > MAX_CHARS) out.append(line, 0, MAX_CHARS).append("... (truncated line)");
                else out.append(line);
                out.append('\n');
            }
        }
        if (number == 0 && offset == 1) return "(empty file)";
        if (number < offset) return "Error: offset exceeds file length " + number;
        return out.toString();
    }
}
