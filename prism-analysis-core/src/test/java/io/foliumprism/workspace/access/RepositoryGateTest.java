package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.IsolationFixture;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryGateTest {

    @Test
    void rejectsRealAnalysisBeforeEvenInspectingTheRoots(@TempDir Path directory) throws IOException {
        Path unknown = directory.resolve("SYNTHETIC_PRIVATE");
        AtomicInteger opened = new AtomicInteger();
        FileAccessProvider observed = () -> {
            opened.incrementAndGet();
            return FileAccessProvider.current();
        };
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(unknown), null, List.of());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(unknown), Set.of());
        WorkerIsolation failed = IsolationFixture.create((module, check) -> {
            throw new IOException("SYNTHETIC_PRIVATE");
        });
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            for (WorkerIsolation gate : List.of(WorkerIsolation.installed(), failed)) {
                WorkspaceException failure = assertThrows(WorkspaceException.class, () ->
                        WorkspaceDiscovery.preflight(request, policy, TaskBudget.defaults(), null,
                                resources, gate, () -> {}, observed, AnalysisPlan.forTask(true)));
                assertEquals(WorkspaceRejectionReason.ISOLATION_UNAVAILABLE, failure.reason());
                assertFalse(failure.toString().contains("SYNTHETIC_PRIVATE"));
            }
        }
        assertEquals(0, opened.get());
        assertFalse(Files.exists(unknown));
    }
}
