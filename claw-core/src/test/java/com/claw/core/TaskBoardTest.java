package com.claw.core;

import com.claw.core.model.TaskBoard;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TaskBoardTest {
    @Test void keepOneActiveAndRejectBadUpdatesAtomically() {
        var board = new TaskBoard();
        board.add("design");
        board.add("test");
        board.change(1,TaskBoard.Status.active);
        board.change(2,TaskBoard.Status.active);
        assertEquals("1. [ ] design\n2. [>] test",board.render());
        var before = board.items();
        assertThrows(IllegalArgumentException.class, () -> board.replace(List.of(before.getLast(),before.getLast())));
        assertEquals(before,board.items());
        board.change(2,TaskBoard.Status.done);
        assertTrue(board.render().contains("[x] test"));
    }
}
