package com.claw.tools;

/** Structured tool result. Only content is sent back to the model. */
public record Outcome(String content, String errorType, Integer exitCode,
                      String stdout, String stderr, boolean truncated) {
    public boolean failed() { return errorType != null; }

    public static Outcome error(String type, String message) {
        return new Outcome("Error: " + message, type, null, null, null, false);
    }

    public static Outcome fromText(String text) {
        return new Outcome(text, text.startsWith("Error:") ? "tool" : null,
                null, null, null, text.contains("... (truncated"));
    }
}
