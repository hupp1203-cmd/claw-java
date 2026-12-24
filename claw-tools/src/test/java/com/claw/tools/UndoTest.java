package com.claw.tools;

import com.claw.tools.builtin.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class UndoTest {
    @TempDir Path dir;

    @Test void reverseEditAndCreation() throws Exception {
        var stack = new ChangeHistory(dir);
        new WriteFileTool(dir,stack).execute(Map.of("path","a","content","原文\n"));
        new EditTool(dir,stack).execute(Map.of("path","a","oldText","原文","newText","修改"));
        assertEquals(2,stack.list().size());
        assertTrue(stack.diff(1).contains("- 原文\n+ 修改"));
        stack.undo();
        assertEquals("原文\n",Files.readString(dir.resolve("a")));
        stack.undo();
        assertFalse(Files.exists(dir.resolve("a")));
    }

    @Test void leaveManualChangesIntact() throws Exception {
        var history = new ChangeHistory(dir);
        var target = Files.writeString(dir.resolve("a"),"v1");
        new WriteFileTool(dir,history).execute(Map.of("path","a","content","v2"));
        Files.writeString(target,"v3");
        assertThrows(IOException.class,history::undo);
        assertEquals("v3",Files.readString(target));
        assertEquals(1,history.list().size());
    }
}
