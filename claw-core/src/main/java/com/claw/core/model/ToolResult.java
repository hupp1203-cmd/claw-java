package com.claw.core.model;

import java.util.Objects;

public record ToolResult(String toolCallId, String content, boolean isError, String errorType,
                         Integer exitCode, boolean truncated) {
    public ToolResult {
        Objects.requireNonNull(toolCallId);
        Objects.requireNonNull(content);
    }

    public ToolResult(String id, String content, boolean error) {
        this(id, content, error, error ? "tool" : null, null, false);
    }

    public static ToolResult success(String id, String content) {
        return new ToolResult(id, content, false);
    }

    public static ToolResult error(String id, String message) {
        return new ToolResult(id, message, true);
    }
}
