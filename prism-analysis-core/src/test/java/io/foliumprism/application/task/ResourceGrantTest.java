package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.enums.InputKind;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.api.task.enums.TaskState.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.*;

class ResourceGrantTest {

    @Test
    void anElevatedRequestMustAlsoHaveAnIndependentHostGrant() throws Exception {
        UUID workspace = UUID.randomUUID();
        TaskBudget budget = TaskBudget.authorized(Map.of(TEMP_BYTES, 1L << 30));
        AnalysisRequest request = new AnalysisRequest(workspace, UUID.randomUUID(), budget);
        ControlledSource source = new ControlledSource();
        source.plan = new TaskSource.Plan(1, List.of(new TaskSource.Item(UUID.randomUUID(), source.module,
                InputKind.JAVA, 1, 1, 100, 1L << 30)));
        try (TaskCoordinator coordinator = new TaskCoordinator(source)) {
            assertEquals(RESOURCE_LIMIT, assertThrows(TaskException.class, () -> coordinator.start(request)).code());
        }
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults(), budget);
             TaskCoordinator coordinator = new TaskCoordinator(source, host)) {
            UUID id = coordinator.start(request);
            assertEquals(SUCCEEDED, coordinator.await(workspace, id).state());
            assertEquals(1L << 30, coordinator.usage(workspace, id).temporary());
            assertEquals(0, host.usage(workspace).temporary());
            assertEquals(0, host.usage(workspace).memory());
            assertEquals(0, host.usage(workspace).workspaceTasks());
        }
    }
}
