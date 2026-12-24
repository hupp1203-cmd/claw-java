package com.claw.tools;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

public class ToolRegistry {
    private final Map<String, Tool> tools = new ConcurrentHashMap<>();

    public void register(Tool tool) {
        tools.put(tool.name(), tool);
    }

    public Tool get(String name) { return tools.get(name); }

    public List<Tool> listAll() {
        return tools.values().stream().sorted(Comparator.comparing(Tool::name)).toList();
    }

    public String execute(String name, Map<String, Object> arguments) throws Exception {
        return run(name, arguments).content();
    }

    public Outcome run(String name, Map<String, Object> arguments) throws InterruptedException {
        Tool tool = tools.get(name);
        if (tool == null) return Outcome.error("unknown", "Tool not found: " + name);
        try {
            validate(tool.parametersSchema(), arguments, name);
        } catch (IllegalArgumentException e) {
            return Outcome.error("validation", e.getMessage());
        }
        if (Thread.interrupted()) throw new InterruptedException();
        var task = new FutureTask<>(() -> tool.run(arguments));
        Thread worker = Thread.startVirtualThread(task);
        try {
            return task.get(tool.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return Outcome.error("timeout", "Tool timed out after " + tool.timeout());
        } catch (ExecutionException e) {
            var cause = e.getCause();
            if (cause instanceof InterruptedException interrupted) throw interrupted;
            return Outcome.error(cause instanceof SecurityException ? "permission" : "execution",
                    cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
        } finally {
            // ExecutorService.close() would wait forever for a non-cooperative tool.
            if (task.cancel(true)) worker.join(500);
        }
    }

    // Supported JSON schema subset used by built-ins, including nested dispatch tasks.
    private static void validate(Map<?, ?> schema, Object value, String path) {
        switch (String.valueOf(schema.get("type"))) {
            case "object" -> {
                if (!(value instanceof Map<?, ?> map)) throw invalid(path, "object");
                if (schema.get("required") instanceof List<?> required) {
                    for (Object field : required) {
                        if (map.get(field) == null) throw new IllegalArgumentException("Missing " + path + "." + field);
                    }
                }
                if (schema.get("properties") instanceof Map<?, ?> properties) {
                    map.forEach((key, entry) -> {
                        if (!(properties.get(key) instanceof Map<?, ?> child))
                            throw new IllegalArgumentException("Unknown argument " + path + "." + key);
                        validate(child, entry, path + "." + key);
                    });
                }
            }
            case "array" -> {
                if (!(value instanceof List<?> list)) throw invalid(path, "array");
                if (schema.get("maxItems") instanceof Number max && list.size() > max.intValue())
                    throw new IllegalArgumentException("Too many items in " + path);
                if (schema.get("items") instanceof Map<?, ?> items)
                    for (Object item : list) validate(items, item, path + "[]");
            }
            case "string" -> {
                if (!(value instanceof String)) throw invalid(path, "string");
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) throw invalid(path, "boolean");
            }
            case "integer" -> {
                if (!(value instanceof Integer || value instanceof Long)
                        || ((Number) value).longValue() > Integer.MAX_VALUE
                        || ((Number) value).longValue() < Integer.MIN_VALUE)
                    throw invalid(path, "integer");
            }
        }
    }

    private static IllegalArgumentException invalid(String path, String type) {
        return new IllegalArgumentException(path + " must be " + type);
    }
}
