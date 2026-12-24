package com.claw.tools.builtin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public class GrepTool extends WorkspaceTool {
    public GrepTool() { this(null); }
    public GrepTool(Path directory) { super(directory); }
    @Override public boolean readOnly() { return true; }

    private static final Logger log = LoggerFactory.getLogger(GrepTool.class);
    private static final int MAX_MATCHES = 200;

    @Override
    public String name() {
        return "grep";
    }

    @Override
    public String description() {
        return "Search files for lines matching a regex pattern. Returns file:line_number:matched_line.";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "pattern", Map.of(
                    "type", "string",
                    "description", "Regex pattern to search for"
                ),
                "path", Map.of(
                    "type", "string",
                    "description", "Directory or file to search in",
                    "default", "."
                ),
                "fileGlob", Map.of(
                    "type", "string",
                    "description", "Optional file glob pattern to filter files (e.g., '*.java')"
                )
            ),
            "required", List.of("pattern")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        String patternStr = (String) arguments.get("pattern");
        if (patternStr == null || patternStr.isBlank()) {
            return "Error: pattern parameter is required";
        }

        String searchPath = (String) arguments.getOrDefault("path", ".");
        String fileGlob = (String) arguments.get("fileGlob");

        Path root = resolve(searchPath);
        Pattern pattern = Pattern.compile(patternStr);
        var results = new StringBuilder();
        int[] count = {0};
        SearchTree.walk(root, fileGlob, file -> {
            if (Files.size(file) > MAX_FILE_BYTES) {
                if (file.equals(root)) throw new IOException("File exceeds 8 MiB");
                return true;
            }
            try (var reader = Files.newBufferedReader(file)) {
                int number = 0;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (Thread.currentThread().isInterrupted()) return false;
                    if (line.indexOf(0) >= 0) break;
                    number++;
                    if (pattern.matcher(line).find()) {
                        if (++count[0] > MAX_MATCHES || results.length() >= MAX_CHARS) {
                            results.append("... (truncated)\n");
                            return false;
                        }
                        results.append(file).append(':').append(number).append(':')
                               .append(line, 0, Math.min(2000, line.length()))
                               .append(line.length() > 2000 ? "... (truncated line)\n" : "\n");
                    }
                }
            } catch (IOException e) {
                if (file.equals(root)) throw e;
                log.debug("Skipping unreadable file {}", file.getFileName());
            }
            return true;
        });
        return results.isEmpty() ? "No matches found for pattern: " + patternStr : results.toString();
    }
}
