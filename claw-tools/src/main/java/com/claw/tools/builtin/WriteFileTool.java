package com.claw.tools.builtin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Writes content to a file, creating parent directories as needed.
 * Overwrites the file if it already exists.
 */
public class WriteFileTool extends WorkspaceTool {
    public WriteFileTool() { this(null); }
    private final ChangeHistory history;
    public WriteFileTool(Path directory) { this(directory,null); }
    public WriteFileTool(Path directory, ChangeHistory history) {
        super(directory);
        this.history = history;
    }

    @Override
    public String name() {
        return "write_file";
    }

    @Override
    public String description() {
        return "Write content to a file. Creates parent directories. Overwrites if file exists.";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "path", Map.of(
                    "type", "string",
                    "description", "Path to the file to write"
                ),
                "content", Map.of(
                    "type", "string",
                    "description", "Content to write to the file"
                )
            ),
            "required", List.of("path", "content")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        String pathStr = (String) arguments.get("path");
        String content = (String) arguments.get("content");

        if (pathStr == null || pathStr.isBlank()) {
            return "Error: path parameter is required";
        }
        if (content == null) {
            return "Error: content parameter is required";
        }

        Path path = resolve(pathStr);
        synchronized (lock(path)) {
            if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_FILE_BYTES)
                return "Error: Content exceeds 8 MiB";
            String before = null;
            if (Files.exists(path)) {
                if (!Files.isRegularFile(path) || Files.size(path) > MAX_FILE_BYTES)
                    return "Error: Expected a text file up to 8 MiB";
                before = Files.readString(path);
                if (before.indexOf(0) >= 0) return "Error: Cannot overwrite binary file";
            }
            write(path, content);
            if (history != null) history.record(path,before,content);
        }
        return "File written successfully: " + path + " (" + Files.size(path) + " bytes)";
    }
}
