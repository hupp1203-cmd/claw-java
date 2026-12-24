package com.claw.tools.builtin;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class FindTool extends WorkspaceTool {
    public FindTool() { this(null); }
    public FindTool(Path directory) { super(directory); }
    @Override public boolean readOnly() { return true; }

    private static final int DEFAULT_MAX_RESULTS = 200;
    private static final String DEFAULT_PATH = ".";

    @Override
    public String name() {
        return "find";
    }

    @Override
    public String description() {
        return "Find files matching a glob pattern under a directory tree.";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "glob", Map.of(
                    "type", "string",
                    "description", "Glob pattern to match, e.g. '*.java' or '**/*.xml'"
                ),
                "path", Map.of(
                    "type", "string",
                    "description", "Base directory to search from",
                    "default", DEFAULT_PATH
                ),
                "maxResults", Map.of(
                    "type", "integer",
                    "description", "Maximum number of results to return",
                    "default", DEFAULT_MAX_RESULTS
                )
            ),
            "required", List.of("glob")
        );
    }

    @Override
    public String execute(Map<String, Object> arguments) throws Exception {
        String glob = (String) arguments.get("glob");
        if (glob == null || glob.isBlank()) {
            return "Error: glob parameter is required";
        }

        String pathStr = (String) arguments.getOrDefault("path", DEFAULT_PATH);
        Object maxResultsArg = arguments.get("maxResults");
        int maxResults = (maxResultsArg instanceof Number n)
                ? n.intValue()
                : DEFAULT_MAX_RESULTS;

        if (maxResults < 1 || maxResults > DEFAULT_MAX_RESULTS)
            return "Error: maxResults must be between 1 and 200";
        var matches = new java.util.ArrayList<String>();
        SearchTree.walk(resolve(pathStr), glob, file -> {
            matches.add(file.toString());
            return matches.size() <= maxResults;
        });
        if (matches.isEmpty()) return "No files found matching glob: " + glob;
        boolean truncated = matches.size() > maxResults;
        if (truncated) matches.removeLast();
        matches.sort(String::compareTo);
        return String.join("\n", matches) + (truncated ? "\n... (truncated, max " + maxResults + " results)" : "");
    }
}
