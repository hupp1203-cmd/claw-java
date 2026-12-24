package com.claw.core.permission;

import com.claw.core.model.ToolCall;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Decisions are scoped to one active session and are never persisted to disk. */
public class PermissionManager {
    public enum Decision { YES, NO, ALWAYS, NEVER }

    private PermissionLevel level;
    private final Map<String, Boolean> rules = new HashMap<>();
    private Function<ToolCall, Decision> prompt = call -> Decision.NO;

    public PermissionManager(PermissionLevel level) {
        this.level = Objects.requireNonNull(level);
    }

    public PermissionManager() { this(PermissionLevel.ASK); }
    public PermissionLevel getLevel() { return level; }

    public void setLevel(PermissionLevel level) {
        this.level = Objects.requireNonNull(level);
        reset();
    }

    public void reset() { rules.clear(); }
    public Map<String, Boolean> rules() { return Map.copyOf(rules); }

    public void setPrompt(Function<ToolCall, Decision> prompt) {
        this.prompt = Objects.requireNonNull(prompt);
    }

    public boolean shouldAsk(String name) {
        return level == PermissionLevel.ASK && !rules.containsKey(name);
    }

    public boolean isAllowed(String name) {
        return level != PermissionLevel.READ_ONLY && level != PermissionLevel.NONE && rules.getOrDefault(name, true);
    }

    public boolean approve(ToolCall call) { return approve(call, false); }

    public synchronized boolean approve(ToolCall call, boolean readOnly) {
        if (level == PermissionLevel.READ_ONLY) return readOnly;
        if (!shouldAsk(call.name())) return isAllowed(call.name());
        Decision answer = prompt.apply(call);
        if (answer == Decision.ALWAYS || answer == Decision.NEVER)
            rules.put(call.name(), answer == Decision.ALWAYS);
        return answer == Decision.YES || answer == Decision.ALWAYS;
    }
}
