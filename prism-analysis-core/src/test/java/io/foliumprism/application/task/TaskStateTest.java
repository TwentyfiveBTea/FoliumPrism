package io.foliumprism.application.task;

import io.foliumprism.api.task.enums.TaskState;
import org.junit.jupiter.api.Test;

import static io.foliumprism.api.task.enums.TaskState.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskStateTest {

    @Test
    void completionRequiresVerificationAndEveryTerminalStateIsFinal() {
        assertTrue(ACCEPTED.canMoveTo(RUNNING));
        assertFalse(ACCEPTED.canMoveTo(SUCCEEDED));
        assertFalse(RUNNING.canMoveTo(SUCCEEDED));
        assertTrue(RUNNING.canMoveTo(VERIFYING));
        assertTrue(VERIFYING.canMoveTo(SUCCEEDED));
        assertTrue(RUNNING.canMoveTo(PARTIAL));
        for (TaskState state : TaskState.values()) {
            for (TaskState next : TaskState.values()) {
                if (state.terminal() || state == next) {
                    assertFalse(state.canMoveTo(next));
                }
            }
            if (!state.terminal()) {
                assertTrue(state.canMoveTo(CANCELLED));
                assertTrue(state.canMoveTo(FAILED));
            }
        }
    }
}
