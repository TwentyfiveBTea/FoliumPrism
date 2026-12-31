package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.TaskCoordinator.InputTask;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.isolation.IsolationFixture;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.ReadOnlyBufferException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskState.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅替换受信发行物和进程响应，访问、登记、冻结、调度和重试使用真实宿主逻辑
 */
@Timeout(20)
@EnabledIf("hasFileAccess")
class RepositoryAdmissionTest extends WorkspaceDirectories {

    private WorkspaceRegistry registry;
    private OutputPlan out;
    private Path other;
    private Path java;
    private final AnalysisRequest intent = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), TaskBudget.defaults());

    @BeforeEach
    void inputs() throws IOException {
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        out = OutputPlan.create(directory, directory, output, scratch, Path.of("delivery"));
        java = Files.createDirectories(input.resolve("src/main/java")).resolve("A.java");
        Files.writeString(java, "class A {}");
        other = Files.createDirectory(directory.resolve("other"));
        Files.writeString(Files.createDirectories(other.resolve("src/main/java")).resolve("B.java"), "class B {}");
    }

    private DiscoveryPlan plan(WorkerIsolation gate, Path... roots) throws WorkspaceException {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(roots), null, List.of());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(roots), Set.of());
        return new DiscoveryPlan(intent, (resources, check) ->
                WorkspaceDiscovery.preflight(request, policy, intent.budget(), out, resources, gate, check, FileAccessProvider::current));
    }

    @Test
    void projectStageChecksTheGrantAndPublishesOnlyAnEphemeralGraphAfterAllTransfers() throws Exception {
        AtomicBoolean granted = new AtomicBoolean(true);
        ControlledSource source = new ControlledSource() {

            @Override
            public Revision current(AnalysisRequest request) {
                return request.equals(intent) && !granted.get() ? null : super.current(request);
            }
        };
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> launches.incrementAndGet());
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(source, resources)) {
            InputTask task = tasks.startProject(plan(gate, input, other), registry);
            UUID workspace = task.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, task.id());
            assertEquals(SUCCEEDED, receipt.state());
            assertEquals(TaskStage.RESOLVE, receipt.stage());
            assertEquals(3, launches.get());
            assertNull(receipt.committed());
            ProjectIndex index = tasks.projectResult(workspace, task.id()).orElseThrow();
            assertEquals(2, index.graph().records(RecordType.MODULE).size());
            assertEquals(2, index.graph().records(RecordType.FILE).size());
            assertEquals(tasks.inputResult(workspace, task.id()).orElseThrow().inputId(),
                    index.graph().version().inputId());
            assertEquals(0, resources.inFlight());
            granted.set(false);
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class,
                    () -> tasks.projectResult(workspace, task.id())).code());
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class,
                    () -> tasks.inputResult(workspace, task.id())).code());
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class,
                    () -> tasks.discoveryResult(workspace, task.id())).code());
            assertEquals(SUCCEEDED, tasks.status(workspace, task.id()).state());
        }
    }

    @Test
    void probesBeforeAccessThenSendsVerifiedBytesByModuleOnly() throws Exception {
        List<Module> delivered = new ArrayList<>();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> delivered.add(module));
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask task = tasks.startInput(plan(gate, input, other), registry);
            UUID workspace = task.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, task.id());
            assertEquals(SUCCEEDED, receipt.state());
            assertEquals(TaskStage.PARSE, receipt.stage());
            assertEquals(3, delivered.size());
            assertNotEquals(task.id(), delivered.getFirst().task());
            assertNotEquals(delivered.get(1).moduleId(), delivered.get(2).moduleId());
            List<String> expected = tasks.inputResult(workspace, task.id()).orElseThrow().files().stream()
                    .map(identity -> identity.fileId()).toList();
            List<String> values = new ArrayList<>();
            for (int index = 1; index <= 2; index++) {
                Module module = delivered.get(index);
                assertEquals(task.id(), module.task());
                assertEquals(1, module.slots().size());
                Slot slot = module.slots().getFirst();
                assertEquals(expected.get(index - 1), slot.fileId());
                assertEquals("JAVA", slot.kind());
                assertThrows(ReadOnlyBufferException.class, () -> slot.content().put((byte) 0));
                values.add(UTF_8.decode(slot.content()).toString());
                assertFalse(module.toString().contains("class "));
            }
            assertEquals(Set.of("class A {}", "class B {}"), Set.copyOf(values));
            assertEquals("class A {}", Files.readString(java));
            assertNull(receipt.committed());
            assertFalse(Files.exists(directory.resolve("delivery")));
        }
    }

    @Test
    void missingAuthorityRejectsEvenTheProbeAndFailedProbeHidesRootExistence() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        WorkerIsolation broken = IsolationFixture.create((module, check) -> {
            attempts.incrementAndGet();
            throw new IOException("synthetic_secret");
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            for (Path root : List.of(input, directory.resolve("absent"))) {
                WorkspaceException failure = assertThrows(WorkspaceException.class,
                        () -> tasks.startInput(plan(broken, root), registry));
                assertEquals(ISOLATION_UNAVAILABLE, failure.reason());
                assertFalse(failure.toString().contains("synthetic_secret"));
            }
            assertEquals(2, attempts.get());
            WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(other), null, List.of());
            DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of());
            DiscoveryPlan denied = new DiscoveryPlan(intent, (resources, check) ->
                    WorkspaceDiscovery.preflight(request, policy, intent.budget(), out, resources, broken, check, FileAccessProvider::current));
            assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> tasks.startInput(denied, registry)).reason());
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void retryReopensTheOriginalSelectionUnderNewAdmissionAndLinksItsParent() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<String> policy = new AtomicReference<>("one");
        WorkerIsolation gate = IsolationFixture.create(policy::get, (module, check) -> {
            if (launches.incrementAndGet() == 2) {
                throw new WorkerException(TaskCode.WORKER_FAILED);
            }
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask first = tasks.startInput(plan(gate, input), registry);
            UUID workspace = first.request().workspaceId();
            TaskReceipt failed = tasks.await(workspace, first.id());
            assertEquals(TaskCode.WORKER_FAILED, failed.reason());
            assertTrue(failed.retryable());
            assertTrue(tasks.inputResult(workspace, first.id()).isEmpty());
            policy.set("two");
            assertEquals(TaskCode.UNSUPPORTED, assertThrows(TaskException.class,
                    () -> tasks.retry(workspace, first.id())).code());
            assertEquals(2, launches.get());
            policy.set("one");
            UUID next = tasks.retry(workspace, first.id());
            TaskReceipt retried = tasks.await(workspace, next);
            assertNotEquals(next, first.id());
            assertEquals(first.id(), retried.parentRunId());
            assertEquals(SUCCEEDED, retried.state());
            assertEquals(4, launches.get());
            assertNull(retried.committed());
        }
    }

    @Test
    void projectRetryRechecksAdmissionAndKeepsTheRequestedStage() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            if (calls.incrementAndGet() == 2) {
                throw new WorkerException(TaskCode.WORKER_FAILED);
            }
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask failed = tasks.startProject(plan(gate, input), registry);
            UUID workspace = failed.request().workspaceId();
            assertEquals(TaskCode.WORKER_FAILED, tasks.await(workspace, failed.id()).reason());
            assertTrue(tasks.projectResult(workspace, failed.id()).isEmpty());
            UUID next = tasks.retry(workspace, failed.id());
            assertEquals(SUCCEEDED, tasks.await(workspace, next).state());
            assertEquals(4, calls.get());
            assertTrue(tasks.projectResult(workspace, next).isPresent());
            tasks.releaseReceipt(workspace, next);
            assertEquals(TaskCode.NOT_FOUND, assertThrows(TaskException.class,
                    () -> tasks.projectResult(workspace, next)).code());
        }
    }

    @Test
    void policyLossDuringTransferWithholdsTheEntireInput() throws Exception {
        AtomicReference<String> policy = new AtomicReference<>("initial");
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create(policy::get, (module, check) -> {
            if (launches.incrementAndGet() == 2) {
                policy.set("changed");
                check.run();
            }
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask first = tasks.startInput(plan(gate, input, other), registry);
            UUID workspace = first.request().workspaceId();
            assertEquals(TaskCode.UNSUPPORTED, tasks.await(workspace, first.id()).reason());
            assertTrue(tasks.inputResult(workspace, first.id()).isEmpty());
            assertEquals(2, launches.get());
        }
    }

    @Test
    void revokesOriginalGrantEvenAfterWorkspaceRegistration() throws Exception {
        Revision granted = new ControlledSource().current(intent);
        AtomicReference<Revision> original = new AtomicReference<>(granted);
        ControlledSource source = new ControlledSource() {

            @Override
            public Revision current(AnalysisRequest request) {
                return request.equals(intent) ? original.get() : granted;
            }
        };
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            if (launches.incrementAndGet() == 2) {
                original.set(null);
                check.run();
            }
        });
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            InputTask first = tasks.startInput(plan(gate, input), registry);
            UUID workspace = first.request().workspaceId();
            assertEquals(TaskCode.DENIED, tasks.await(workspace, first.id()).reason());
            assertTrue(tasks.inputResult(workspace, first.id()).isEmpty());
        }
    }

    @Test
    void cancellationDoesNotBlockAnotherScanOrAffectAnEqualNamedWorkspace() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            if (count.incrementAndGet() == 2) {
                started.countDown();
                release.await();
            }
        });
        Path second = Files.createDirectories(other.resolve("input"));
        Files.writeString(Files.createDirectories(second.resolve("src/main/java")).resolve("A.java"), "class B {}");
        try (ExecutionResources shared = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), shared)) {
            InputTask first = tasks.startInput(plan(gate, input), registry);
            UUID workspace = first.request().workspaceId();
            assertTrue(started.await(3, TimeUnit.SECONDS));
            try {
                InputTask next = tasks.startInput(plan(gate, second), registry);
                assertNotEquals(workspace, next.request().workspaceId());
                assertEquals(SUCCEEDED, tasks.await(next.request().workspaceId(), next.id()).state());
                tasks.cancel(workspace, first.id());
                tasks.cancel(workspace, first.id());
                assertEquals(CANCELLED, tasks.await(workspace, first.id()).state());
                assertTrue(tasks.inputResult(workspace, first.id()).isEmpty());
                assertEquals(0, shared.inFlight());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void fullHostRejectsBeforeStartingAnotherProbeOrOpeningRoots() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> launches.incrementAndGet());
        try (ExecutionResources shared = new ExecutionResources(new ExecutionPolicy(1, 1, 1, 2000));
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), shared)) {
            ExecutionResources.Lease existing = shared.tryAdmit(UUID.randomUUID(), UUID.randomUUID(),
                    () -> {}, () -> {}, () -> {});
            assertNotNull(existing);
            try {
                assertEquals(TaskCode.BUSY, assertThrows(TaskException.class,
                        () -> tasks.startInput(plan(gate, input), registry)).code());
                assertEquals(0, launches.get());
            } finally {
                existing.rollback();
            }
        }
    }
}
