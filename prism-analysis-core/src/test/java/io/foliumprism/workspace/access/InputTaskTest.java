package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.budget.BudgetPlan;
import io.foliumprism.application.budget.BudgetPlanner;
import io.foliumprism.application.budget.HostCapacity;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.configuration.Settings;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.TaskCoordinator.InputTask;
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

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskState.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.ISOLATION_UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
@EnabledIf("hasFileAccess")
class InputTaskTest extends WorkspaceDirectories {

    private WorkspaceRegistry registry;
    private WorkspaceRequest request;
    private OutputPlan out;
    private Path folder;

    @BeforeEach
    void prepare() throws Exception {
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        request = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        folder = Files.createDirectories(input.resolve("src/main/java"));
        Files.writeString(folder.resolve("A.java"), "class A {}");
        Files.writeString(folder.resolve("B.java"), "class B {}");
    }

    private DiscoveryPlan plan(SecureFileAccess files, TaskBudget budget) {
        AnalysisRequest intent = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), budget);
        return new DiscoveryPlan(intent, (resources, check, scope) -> WorkspaceDiscovery.prepare(request,
                new DiscoveryPolicy(Set.of(input), Set.of()), budget, out, files, check));
    }

    @Test
    void configurationWithoutASourceRootOnlyDeliversTheDiscoveryDiagnostic() throws Exception {
        Files.move(folder, folder.resolveSibling("unselected"));
        Files.writeString(Files.createDirectories(input.resolve("src/main/resources")).resolve("application.yml"),
                "spring.application.name: shop");
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask task = tasks.startProject(plan(FileAccessProvider.current(), TaskBudget.defaults()), registry);
            UUID workspace = task.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, task.id());
            assertEquals(FAILED, receipt.state());
            assertEquals(TaskCode.NO_USABLE_INPUT, receipt.reason());
            assertEquals(TaskStage.RESOLVE, receipt.stage());
            assertEquals(TaskStage.DISCOVERY, receipt.diagnostics().stream()
                    .filter(item -> item.code() == TaskCode.MISSING_FILE).findFirst().orElseThrow().stage());
            assertTrue(tasks.projectResult(workspace, task.id()).isEmpty());
            assertTrue(tasks.inputResult(workspace, task.id()).isEmpty());
            assertFalse(tasks.discoveryResult(workspace, task.id()).orElseThrow().complete());
            assertEquals(List.of("请传入实际模块根目录，或在外置工作区描述中指定正确的 source_root"),
                    tasks.discoveryResult(workspace, task.id()).orElseThrow().recoveryHints());
        }
    }

    @Test
    void discoveryLimitKeepsItsStageAfterProjectResolution() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.FILES, 1);
            InputTask task = tasks.startProject(plan(FileAccessProvider.current(), budget), registry);
            TaskReceipt receipt = tasks.await(task.request().workspaceId(), task.id());
            assertEquals(PARTIAL, receipt.state());
            assertNull(receipt.progress().total());
            assertEquals(1, receipt.progress().succeeded());
            assertEquals(TaskStage.RESOLVE, receipt.stage());
            assertEquals(TaskCode.RESOURCE_LIMIT, receipt.diagnostics().getFirst().code());
            assertEquals(TaskStage.DISCOVERY, receipt.diagnostics().getFirst().stage());
        }
    }

    @Test
    void failedProjectDoesNotExposeFrozenInputOrPartOfTheGraph() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.RECORDS, 3);
            InputTask run = tasks.startProject(plan(FileAccessProvider.current(), budget), registry);
            UUID workspace = run.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, run.id());
            assertEquals(TaskCode.RESOURCE_LIMIT, receipt.reason());
            assertEquals(TaskStage.RESOLVE, receipt.stage());
            TaskReceipt.Progress progress = receipt.progress();
            assertEquals(2, progress.discovered());
            assertEquals(2, progress.total());
            assertEquals(0, progress.succeeded());
            assertEquals(2, progress.unprocessed());
            assertEquals(progress.discovered(), progress.succeeded() + progress.failed()
                    + progress.skipped() + progress.unprocessed());
            assertTrue(tasks.inputResult(workspace, run.id()).isEmpty());
            assertTrue(tasks.projectResult(workspace, run.id()).isEmpty());
            assertTrue(tasks.lastSuccess(run.request()).isEmpty());
        }
    }

    @Test
    void capturesTheExistingGenerationWithoutPublishingOrPretendingToParse() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            DiscoveryPlan plan = plan(FileAccessProvider.current(), TaskBudget.defaults());
            InputTask first = tasks.startInput(plan, registry);
            UUID workspace = first.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, first.id());
            assertEquals(SUCCEEDED, receipt.state());
            assertEquals(TaskStage.FREEZE, receipt.stage());
            assertEquals(new TaskReceipt.Version(0, null), receipt.base());
            assertNull(receipt.committed());
            assertTrue(receipt.verifiedFiles().isEmpty());
            assertEquals(20, receipt.progress().inputBytes());
            assertTrue(tasks.lastSuccess(first.request()).isEmpty());
            String inputId = tasks.inputResult(workspace, first.id()).orElseThrow().inputId();
            TaskReceipt published = tasks.await(workspace, tasks.start(first.request()));
            InputTask next = tasks.startInput(plan, registry);
            assertEquals(first.request(), next.request());
            assertEquals(published.committed(), tasks.await(workspace, next.id()).base());
            assertEquals(published.committed(), tasks.lastSuccess(next.request()).orElseThrow());
            assertEquals(inputId, tasks.inputResult(workspace, next.id()).orElseThrow().inputId());
            tasks.releaseReceipt(workspace, next.id());
            assertEquals(TaskCode.NOT_FOUND, assertThrows(TaskException.class,
                    () -> tasks.inputResult(workspace, next.id())).code());
        }
    }

    @Test
    void withdrawalDuringReadStopsAllSubsequentOpensAndReturnsTheLease() throws Exception {
        AtomicReference<Revision> authorization = new AtomicReference<>(new Revision(UUID.randomUUID(), UUID.randomUUID()));
        ControlledSource host = new ControlledSource() {

            @Override
            public Revision current(AnalysisRequest task) {
                return authorization.get();
            }
        };
        AtomicInteger opened = new AtomicInteger();
        ForwardingFileAccess revoke = new ForwardingFileAccess() {

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                opened.incrementAndGet();
                ByteBuffer copy = super.read(request);
                authorization.set(null);
                return copy;
            }
        };
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(host, resources)) {
            InputTask run = tasks.startInput(plan(revoke, TaskBudget.defaults()), registry);
            resources.awaitExit(run.id());
            assertEquals(0, resources.inFlight());
            assertEquals(1, opened.get());
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class,
                    () -> tasks.inputResult(run.request().workspaceId(), run.id())).code());
            Files.delete(folder.resolve("A.java"));
        }
    }

    @Test
    void cancelledReadAndModuleTimeoutKeepTheLeaseUntilRealExit() throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            for (boolean cancel : List.of(true, false)) {
                Gate gate = new Gate();
                TaskBudget budget = cancel ? TaskBudget.defaults()
                        : TaskBudget.defaults().with(ResourceLimit.MODULE_MILLIS, 500);
                InputTask run = tasks.startInput(plan(gate, budget), registry);
                UUID workspace = run.request().workspaceId();
                try {
                    assertTrue(gate.opened.await(3, TimeUnit.SECONDS));
                    assertEquals(TaskStage.FREEZE, tasks.status(workspace, run.id()).stage());
                    if (cancel) {
                        tasks.cancel(workspace, run.id());
                    }
                    assertTrue(gate.interrupted.await(3, TimeUnit.SECONDS));
                    assertTrue(resources.isActive(run.id()));
                    assertTrue(tasks.inputResult(workspace, run.id()).isEmpty());
                } finally {
                    gate.release.countDown();
                }
                TaskReceipt receipt = tasks.await(workspace, run.id());
                assertEquals(cancel ? TaskCode.CANCELLED : TaskCode.MODULE_TIMEOUT, receipt.reason());
                assertEquals(1, gate.reads.get());
                assertEquals(0, resources.inFlight());
                assertTrue(tasks.lastSuccess(run.request()).isEmpty());
            }
        }
    }

    @Test
    void staleGenerationCannotReturnFrozenInputAfterAnotherTaskCommits() throws Exception {
        CountDownLatch verifying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ControlledSource host = new ControlledSource() {

            @Override
            public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
                verifying.countDown();
                release.await();
                return super.verify(attempt, files);
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(host)) {
            DiscoveryPlan plan = plan(FileAccessProvider.current(), TaskBudget.defaults());
            AnalysisRequest task = plan.prepare().register(registry).task();
            UUID workspace = task.workspaceId();
            UUID writer = tasks.start(task);
            Gate read = new Gate();
            InputTask freeze;
            try {
                assertTrue(verifying.await(3, TimeUnit.SECONDS));
                freeze = tasks.startInput(plan(read, TaskBudget.defaults()), registry);
                assertTrue(read.opened.await(3, TimeUnit.SECONDS));
                release.countDown();
                assertEquals(SUCCEEDED, tasks.await(workspace, writer).state());
            } finally {
                release.countDown();
                read.release.countDown();
            }
            assertEquals(TaskCode.STALE_BASE, tasks.await(workspace, freeze.id()).reason());
            assertTrue(tasks.inputResult(workspace, freeze.id()).isEmpty());
            assertEquals(1, tasks.lastSuccess(task).orElseThrow().generation());
        }
    }

    @Test
    void memoryIsReservedBeforeCopyAndPartialInventoryNeverPublishes() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            AtomicInteger reads = new AtomicInteger();
            SecureFileAccess files = new ForwardingFileAccess() {

                @Override
                public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                    reads.incrementAndGet();
                    return super.read(request);
                }
            };
            InputTask tiny = tasks.startInput(plan(files, TaskBudget.defaults().with(ResourceLimit.MEMORY_BYTES, 1024)),
                    registry);
            UUID workspace = tiny.request().workspaceId();
            assertEquals(TaskCode.RESOURCE_LIMIT, tasks.await(workspace, tiny.id()).reason());
            assertEquals(0, reads.get());
            InputTask partial = tasks.startInput(plan(files, TaskBudget.defaults().with(ResourceLimit.INPUT_BYTES, 10)),
                    registry);
            TaskReceipt receipt = tasks.await(workspace, partial.id());
            assertEquals(PARTIAL, receipt.state());
            assertEquals(10, receipt.progress().inputBytes());
            assertEquals(1, receipt.diagnosticCounts().get(TaskCode.RESOURCE_LIMIT));
            assertEquals(1, tasks.inputResult(workspace, partial.id()).orElseThrow().files().size());
            assertTrue(tasks.lastSuccess(partial.request()).isEmpty());
        }
    }

    private static final class Gate extends ForwardingFileAccess {

        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger reads = new AtomicInteger();

        Gate() throws WorkspaceException {}

        @Override
        public ByteBuffer read(ReadRequest request) throws WorkspaceException {
            reads.incrementAndGet();
            ByteBuffer result = super.read(request);
            opened.countDown();
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException cancelled) {
                    interrupted.countDown();
                }
            }
            return result;
        }
    }

    @Test
    void productionEntryRejectsBeforeOpeningOrRegisteringAnyProject() throws Exception {
        AnalysisRequest intent = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), TaskBudget.defaults());
        DiscoveryPlan plan = DiscoveryPlan.forAnalysis(intent, request, new DiscoveryPolicy(Set.of(input), Set.of()), out);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            assertEquals(ISOLATION_UNAVAILABLE,
                    assertThrows(WorkspaceException.class, () -> tasks.startInput(plan, registry)).reason());
            assertEquals(0, resources.inFlight());
            assertFalse(Files.exists(directory.resolve("result")));
        }
    }

    @Test
    void automaticAnalysisUsesItsOwnInventoryAndFreezesTheConfiguredLimits() throws Exception {
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host)) {
            HostCapacity capacity = HostCapacity.inspect(host, UUID.randomUUID(), output, scratch, directory);
            Settings settings = Settings.merge(Map.of("budget.max-records", "5"), Map.of(), Map.of());
            BudgetPlanner planner = new BudgetPlanner(host.grant(), settings, capacity);
            assertEquals("GLOBAL", planner.show().sources().get(ResourceLimit.RECORDS));
            InputTask run = tasks.startProject(plan(FileAccessProvider.current(), planner.discovery()), registry, planner);
            UUID workspace = run.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, run.id());
            assertEquals(TaskCode.RESOURCE_LIMIT, receipt.reason());
            BudgetPlan estimate = tasks.budgetResult(workspace, run.id()).orElseThrow();
            assertEquals(2, estimate.scale().javaFiles());
            assertEquals(20, estimate.scale().inputBytes());
            assertEquals(3, estimate.limits().limit(ResourceLimit.FILES));
            assertEquals(5, estimate.limits().limit(ResourceLimit.RECORDS));
            assertTrue(tasks.projectResult(workspace, run.id()).isEmpty());
        }
    }

    @Test
    void automaticRunChecksTheDerivedOutputBeforeReadingSource() throws Exception {
        SecureFileAccess files = FileAccessProvider.current();
        out = OutputPlan.create(directory, directory, output, scratch, null);
        WorkspaceRegistry.Binding binding = registry.register(request.resolve(null),
                List.of(new WorkspaceDiscovery.Source(request.resolve(null).repositories().getFirst(),
                        WorkspaceAccess.root(files, input, false), List.of())));
        Path outputs = privateDirectory(privateDirectory(directory.resolve(".foliumprism")).resolve("outputs"));
        Path planned = out.resolve(binding.description().workspaceId(), UUID.randomUUID(),
                java.time.LocalDateTime.now(), "workspace", (path, owner) -> null);
        assertEquals(outputs, planned.getParent().getParent());
        privateDirectory(planned.getParent());
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host)) {
            HostCapacity capacity = HostCapacity.inspect(host, UUID.randomUUID(), output, scratch, directory);
            BudgetPlanner planner = new BudgetPlanner(host.grant(), Settings.merge(Map.of(), Map.of(), Map.of()), capacity);
            InputTask run = tasks.startProject(plan(files, planner.discovery()), registry, planner);
            TaskReceipt receipt = tasks.await(run.request().workspaceId(), run.id());
            assertEquals(TaskCode.INPUT_CHANGED, receipt.reason());
            assertEquals(0, receipt.progress().inputBytes());
        }
    }
}
