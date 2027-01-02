package io.foliumprism.application.budget;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.configuration.Settings;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.workspace.discovery.ProjectScale;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static org.junit.jupiter.api.Assertions.*;

class BudgetPlannerTest {

    private static final TaskBudget GRANT = TaskBudget.authorized(Map.of(FILES, 20_000L,
            RECORDS, 600_000L, INPUT_BYTES, 256L << 20, TASK_MILLIS, 600_000L));

    private static HostCapacity host(long memory, long space) {
        HostCapacity.Disk disk = new HostCapacity.Disk(1, space);
        return new HostCapacity(4, memory, memory, true, new ExecutionResources.Usage(0, 0, false, 0, 0, 1),
                new HostCapacity.Storage(disk, disk, disk));
    }

    private static BudgetPlanner planner(Map<String, String> runtime) {
        return new BudgetPlanner(GRANT, Settings.merge(Map.of(), Map.of(), runtime), host(1L << 30, 4L << 30));
    }

    private static ProjectScale scale(int files) {
        return new ProjectScale(1, files + 3, files, 0, files * 100L, 0, 100, 100, files * 100L,
                20L * files, Map.of(), true);
    }

    @Test
    void automaticPlanAdaptsOnlyWithinGrantAndPreservesExplicitValues() {
        BudgetPlanner planner = planner(Map.of("budget.timeout-ms", "400000"));
        BudgetPlan small = planner.estimate(scale(10));
        BudgetPlan large = planner.estimate(scale(15_000));
        assertEquals(large, planner.estimate(scale(15_000)));
        assertTrue(large.limits().limit(FILES) >= 15_000);
        assertTrue(large.limits().limit(RECORDS) > 300_000);
        assertTrue(small.limits().limit(FILES) < large.limits().limit(FILES));
        assertEquals(400_000, large.limits().limit(TASK_MILLIS));
        assertEquals("RUNTIME", large.sources().get(TASK_MILLIS));
        assertTrue(large.blockers().isEmpty());
        assertFalse(planner.estimate(scale(20_001)).blockers().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> planner(Map.of("budget.max-files", "20001")));
        assertEquals(20_000, planner.discovery().limit(FILES));
    }

    @Test
    void fixedAndConservativeModesKeepTheirOwnBounds() {
        BudgetPlan custom = planner(Map.of("budget.mode", "custom")).estimate(scale(12_000));
        assertEquals(10_000, custom.limits().limit(FILES));
        assertTrue(custom.blockers().contains("FILES"));
        assertTrue(planner(Map.of("budget.mode", "conservative")).discovery().limit(FILES) < 10_000);
        BudgetPlan low = new BudgetPlanner(GRANT, Settings.merge(Map.of(), Map.of(), Map.of()), host(1, 10))
                .estimate(scale(100));
        assertTrue(low.blockers().contains("MEMORY_BYTES"));
        assertTrue(low.blockers().contains("DISK"));
        assertThrows(IllegalStateException.class, low::requireUsable);
    }

    @Test
    void aLargeSingleModuleCannotBorrowTheEntireMultiModuleAllowance() {
        long size = 129L << 20;
        ProjectScale single = new ProjectScale(1, 67, 65, 0, size, 0, 2L << 20, 2L << 20,
                size, 2048, Map.of(), true);
        BudgetPlan result = planner(Map.of()).estimate(single);
        assertTrue(result.limits().limit(INPUT_BYTES) > size);
        assertEquals(java.util.Set.of("MODULE_INPUT_BYTES"), result.blockers());
    }

    @Test
    void inventoryRemainsAvailableWhenExecutionCannotStart() {
        HostCapacity sample = host(1L << 30, 4L << 30);
        HostCapacity busy = new HostCapacity(1, sample.heapAvailable(), sample.physicalFree(), false,
                new ExecutionResources.Usage(1, 1, true, 0, 0, 0), sample.storage());
        BudgetPlanner planner = new BudgetPlanner(GRANT, Settings.merge(Map.of(), Map.of(), Map.of()), busy);
        assertEquals(20_000, planner.discovery().limit(FILES));
        assertEquals(java.util.Set.of("WORKER_PLATFORM", "BUSY"), planner.estimate(scale(2)).blockers());
    }
}
