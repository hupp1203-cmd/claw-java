package com.claw.core.permission;

import com.claw.core.model.ToolCall;
import java.util.*;
import java.util.function.Function;

/** Temporary decisions are scoped to an active session. Only startup grants survive /clear. */
public class PermissionManager {
    public enum Decision { YES, NO, ALWAYS, NEVER }

    private PermissionLevel level;
    private final Map<String, Boolean> rules = new HashMap<>();
    private final Set<Scope> scopes = new HashSet<>();
    private Set<String> grants = Set.of();
    private Function<ToolCall, Decision> prompt = call -> Decision.NO;

    /** Do not generalize an accepted shell command, URL or write path to other targets. */
    private record Scope(String name, String target) {
        static Scope of(ToolCall call) {
            String key = switch (call.name()) {
                case "bash" -> "command";
                case "web_fetch" -> "url";
                case "write_file", "edit" -> "path";
                default -> null;
            };
            return key == null ? null : new Scope(call.name(),String.valueOf(call.arguments().get(key)));
        }
    }

    public PermissionManager(PermissionLevel level) {
        this.level = Objects.requireNonNull(level);
    }

    public PermissionManager() { this(PermissionLevel.ASK); }
    public PermissionLevel getLevel() { return level; }

    public void setLevel(PermissionLevel level) {
        this.level = Objects.requireNonNull(level);
        grants = Set.of();
        reset();
    }

    public void grant(Set<String> tools) {
        if (level != PermissionLevel.READ_ONLY) throw new IllegalArgumentException("Grants require read-only mode");
        grants = Set.copyOf(tools);
    }
    public Set<String> grants() { return grants; }
    public int scopedGrants() { return scopes.size(); }
    public void reset() { rules.clear(); scopes.clear(); }
    public Map<String, Boolean> rules() { return Map.copyOf(rules); }

    public void setPrompt(Function<ToolCall, Decision> prompt) { this.prompt = Objects.requireNonNull(prompt); }

    public boolean shouldAsk(String name) {
        return level == PermissionLevel.ASK && !rules.containsKey(name);
    }

    public boolean isAllowed(String name) {
        return switch (level) {
            case NONE -> false;
            case READ_ONLY -> grants.contains(name);
            case ALLOW_ALL -> true;
            case ASK -> rules.getOrDefault(name,false);
        };
    }

    public boolean approve(ToolCall call) { return approve(call, false); }

    public synchronized boolean approve(ToolCall call, boolean readOnly) {
        if (level == PermissionLevel.READ_ONLY) return readOnly || grants.contains(call.name());
        if (!shouldAsk(call.name())) return isAllowed(call.name());
        Scope scope = Scope.of(call);
        if (scope != null && scopes.contains(scope)) return true;
        Decision answer = prompt.apply(call);
        if (answer == Decision.ALWAYS && scope != null) scopes.add(scope);
        else if (answer == Decision.ALWAYS || answer == Decision.NEVER)
            rules.put(call.name(), answer == Decision.ALWAYS);
        return answer == Decision.YES || answer == Decision.ALWAYS;
    }
}
