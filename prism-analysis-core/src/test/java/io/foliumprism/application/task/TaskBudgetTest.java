package io.foliumprism.application.task;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import org.junit.jupiter.api.Test;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskBudgetTest {

    @Test
    void defaultLimitsAreInclusiveAndRequestsMayOnlyNarrowThem() {
        TaskBudget defaults = TaskBudget.defaults();
        assertEquals(2 * 1024 * 1024, defaults.limit(JAVA_BYTES));
        assertEquals(256 * 1024, defaults.limit(CONFIG_BYTES));
        assertEquals(128 * 1024, defaults.limit(WORKSPACE_BYTES));
        assertEquals(128 * 1024 * 1024, defaults.limit(INPUT_BYTES));
        assertEquals(10_000, defaults.limit(FILES));
        assertEquals(16, defaults.limit(REPOSITORIES));
        assertEquals(32, defaults.limit(DIRECTORY_DEPTH));
        assertEquals(100_000, defaults.limit(ENTRIES));
        assertEquals(300_000, defaults.limit(TASK_MILLIS));
        assertEquals(90_000, defaults.limit(MODULE_MILLIS));
        assertEquals(5_000, defaults.limit(DIAGNOSTICS));
        for (ResourceLimit unit : ResourceLimit.values()) {
            long max = defaults.limit(unit);
            assertTrue(defaults.fits(unit, 0, max - 1));
            assertTrue(defaults.fits(unit, max - 1, 1));
            assertFalse(defaults.fits(unit, max, 1));
            assertFalse(defaults.fits(unit, Long.MAX_VALUE, 1));
            assertThrows(IllegalArgumentException.class, () -> defaults.with(unit, max + 1));
            assertThrows(IllegalArgumentException.class, () -> defaults.with(unit, 0));
        }
        assertEquals(5, defaults.with(FILES, 5).limit(FILES));
        assertEquals(10_000, defaults.limit(FILES));
    }
}
