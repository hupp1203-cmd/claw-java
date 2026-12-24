package com.claw.cli;

import com.claw.core.model.TaskBoard;
import com.claw.tools.Tool;
import java.util.*;
import java.util.function.Supplier;

/** Replace a session plan in one validated operation. */
final class TodoTool implements Tool {
    private final Supplier<TaskBoard> current;
    TodoTool(Supplier<TaskBoard> current) { this.current = current; }

    @Override public String name() { return "todo_write"; }
    @Override public String description() {
        return "Replace the current session checklist. Include all tasks. At most one task may be active.";
    }
    @Override public Map<String,Object> parametersSchema() {
        return Map.of("type","object","required",List.of("tasks"),"properties",Map.of(
                "tasks",Map.of("type","array","maxItems",30,"items",Map.of(
                        "type","object","required",List.of("text","status"),"properties",Map.of(
                                "text",Map.of("type","string","maxLength",300),
                                "status",Map.of("type","string","enum",List.of("pending","active","done")))))));
    }
    @Override public String execute(Map<String,Object> arguments) {
        var items = new ArrayList<TaskBoard.Item>();
        for (Object raw : (List<?>) arguments.get("tasks")) {
            Map<?,?> item = (Map<?,?>) raw;
            items.add(new TaskBoard.Item((String)item.get("text"),TaskBoard.Status.valueOf((String)item.get("status"))));
        }
        var board = current.get();
        board.replace(items);
        return board.render();
    }
}
