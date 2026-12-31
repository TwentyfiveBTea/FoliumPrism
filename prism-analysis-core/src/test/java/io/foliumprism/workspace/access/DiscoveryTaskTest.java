package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.api.task.enums.TaskState.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
@EnabledIf("hasFileAccess")
class DiscoveryTaskTest extends WorkspaceDirectories {

    private final UUID workspace = UUID.randomUUID();
    private final AnalysisRequest request = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());

    @BeforeEach
    void project() throws IOException {
        Path source = Files.createDirectories(input.resolve("src/main/java"));
        Files.writeString(source.resolve("User.java"), "class User {}");
        Files.writeString(source.resolve("Order.java"), "class Order {}");
    }

    private DiscoveryPlan scan(SecureFileAccess files, AnalysisRequest task) throws WorkspaceException {
        WorkspaceRequest paths = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        InventoryAdmission admission = new InventoryAdmission(WorkspaceDirectories::inventoryHost, () -> files);
        return DiscoveryPlan.forScan(task, paths, new DiscoveryPolicy(Set.of(input), Set.of()), admission);
    }

    @Test
    void changingTheGrantDuringPreflightPreventsAdmission() throws Exception {
        AtomicInteger grants = new AtomicInteger();
        UUID inputRevision = UUID.randomUUID();
        ControlledSource host = new ControlledSource() {

            @Override
            public Revision current(AnalysisRequest task) {
                return new Revision(new UUID(1, grants.get()), inputRevision);
            }
        };
        SecureFileAccess changed = new ForwardingFileAccess() {

            @Override
            public List<Identity> inspect(DirectoryRequest directory) throws WorkspaceException {
                grants.incrementAndGet();
                return super.inspect(directory);
            }
        };
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(host, resources)) {
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class,
                    () -> tasks.startDiscovery(scan(changed, request))).code());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    void insufficientInventoryMemoryStopsBeforeRetainingDirectoryNames() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            AnalysisRequest tiny = limited(ResourceLimit.MEMORY_BYTES, 1);
            UUID id = tasks.startDiscovery(scan(FileAccessProvider.current(), tiny));
            assertEquals(TaskCode.RESOURCE_LIMIT, tasks.await(workspace, id).reason());
            assertTrue(tasks.discoveryResult(workspace, id).orElseThrow().files().isEmpty());
        }
    }

    @Test
    void temporaryScanNeverPublishesOrClaimsFilesHaveBeenParsed() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            UUID id = tasks.startDiscovery(scan(FileAccessProvider.current(), request));
            TaskReceipt receipt = tasks.await(workspace, id);
            assertEquals(SUCCEEDED, receipt.state());
            assertEquals(TaskStage.DISCOVERY, receipt.stage());
            assertTrue(receipt.verifiedFiles().isEmpty());
            assertNull(receipt.resultId());
            assertNull(receipt.committed());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            assertEquals(2, tasks.discoveryResult(workspace, id).orElseThrow().files().size());
            tasks.releaseReceipt(workspace, id);
            assertThrows(TaskException.class, () -> tasks.discoveryResult(workspace, id));
        }
    }

    @Test
    void emptyAndPartialScansExposeTheirGapsWithoutCreatingABaseline() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            AnalysisRequest limited = limited(ResourceLimit.FILES, 1);
            UUID id = tasks.startDiscovery(scan(FileAccessProvider.current(), limited));
            TaskReceipt partial = tasks.await(workspace, id);
            assertEquals(PARTIAL, partial.state());
            assertEquals(1, partial.diagnosticCounts().get(TaskCode.RESOURCE_LIMIT));
            assertFalse(tasks.discoveryResult(workspace, id).orElseThrow().complete());
            assertThrows(TaskException.class, () -> tasks.retry(workspace, id));
            AnalysisRequest tiny = limited(ResourceLimit.JAVA_BYTES, 1);
            UUID failed = tasks.startDiscovery(scan(FileAccessProvider.current(), tiny));
            TaskReceipt empty = tasks.await(workspace, failed);
            assertEquals(FAILED, empty.state());
            assertEquals(TaskCode.RESOURCE_LIMIT, empty.reason());
            assertEquals(2, empty.diagnosticCounts().get(TaskCode.FILE_LIMIT));
            assertTrue(tasks.lastSuccess(request).isEmpty());
        }
    }

    private AnalysisRequest limited(ResourceLimit limit, int value) {
        return new AnalysisRequest(workspace, request.scopeKey(), TaskBudget.defaults().with(limit, value));
    }

    @Test
    void cancellationInsideNativeEnumerationStopsBeforeNextLookupAndReleasesLeaseOnlyAfterExit() throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            Gate gate = new Gate();
            UUID id = tasks.startDiscovery(scan(gate, request));
            try {
                assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
                TaskReceipt progress = tasks.status(workspace, id);
                assertEquals(TaskStage.DISCOVERY, progress.stage());
                assertEquals(1, progress.progress().enumerated());
                assertNull(progress.progress().total());
                UUID queued = tasks.startDiscovery(scan(FileAccessProvider.current(), request));
                assertEquals(ACCEPTED, tasks.status(workspace, queued).state());
                assertEquals(TaskCode.BUSY, assertThrows(TaskException.class, () ->
                        tasks.startDiscovery(scan(FileAccessProvider.current(), request))).code());
                tasks.cancel(workspace, queued);
                tasks.cancel(workspace, id);
                assertTrue(gate.interrupted.await(3, TimeUnit.SECONDS));
                assertTrue(resources.isActive(id));
                assertTrue(tasks.discoveryResult(workspace, id).isEmpty());
                assertEquals(CANCELLED, tasks.await(workspace, queued).state());
            } finally {
                gate.release.countDown();
            }
            assertEquals(CANCELLED, tasks.await(workspace, id).state());
            assertEquals(0, gate.lookups.get());
            assertEquals(1, gate.names.get());
            assertEquals(0, resources.inFlight());
            assertTrue(tasks.discoveryResult(workspace, id).isEmpty());
        }
    }

    @Test
    void timeoutDuringDiscoveryStopsFurtherReads() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            Gate gate = new Gate();
            AnalysisRequest shortTask = limited(ResourceLimit.TASK_MILLIS, 500);
            UUID id = tasks.startDiscovery(scan(gate, shortTask));
            try {
                assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
                assertTrue(gate.interrupted.await(3, TimeUnit.SECONDS));
            } finally {
                gate.release.countDown();
            }
            assertEquals(TaskCode.TIMEOUT, tasks.await(workspace, id).reason());
            assertEquals(0, gate.lookups.get());
            assertEquals(1, gate.names.get());
            assertTrue(tasks.discoveryResult(workspace, id).isEmpty());
        }
    }

    /**
     * 在第一次子项已交付、下一项尚未处理时阻塞。刻意消耗中断，要求宿主重新核验取消状态
     */
    private static final class Gate extends ForwardingFileAccess {

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicInteger names = new AtomicInteger();

        Gate() throws WorkspaceException {}

        @Override
        public Entry lookup(Lookup request) throws WorkspaceException {
            if (request.relative.getNameCount() > 3) {
                lookups.incrementAndGet();
            }
            return super.lookup(request);
        }

        @Override
        public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
            super.list(request, directory, new Visitor() {

                @Override
                public void check() {
                    visitor.check();
                }

                @Override
                public void visit(String name) throws WorkspaceException {
                    names.incrementAndGet();
                    visitor.visit(name);
                    entered.countDown();
                    while (release.getCount() > 0) {
                        try {
                            release.await();
                        } catch (InterruptedException cancelled) {
                            interrupted.countDown();
                        }
                    }
                }
            });
        }
    }
}
