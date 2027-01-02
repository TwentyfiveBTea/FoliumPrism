package io.foliumprism.workspace.access;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.budget.BudgetPlanner;
import io.foliumprism.application.budget.HostCapacity;
import io.foliumprism.application.query.QueryAccess;
import io.foliumprism.application.query.QuerySession;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator.InputTask;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.configuration.Settings;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.isolation.IsolationFixture;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.SourceText;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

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

    private static final long PROJECT_TIMEOUT_MILLIS = 1500;
    private static final long SYNC_TIMEOUT_SECONDS = 3;
    private static final long POLL_INTERVAL_MILLIS = 5;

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
        return plan(intent, gate, roots);
    }

    private DiscoveryPlan plan(AnalysisRequest requestIntent, WorkerIsolation gate, Path... roots)
            throws WorkspaceException {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(roots), null, List.of());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(roots), Set.of());
        return new DiscoveryPlan(requestIntent, (resources, check, scope) -> WorkspaceDiscovery.preflight(
                request, policy, requestIntent.budget(), out, resources, gate, check, FileAccessProvider::current, scope));
    }

    @Test
    void retryRechecksStorageButPreservesTheFirstAssessment() throws Exception {
        AtomicInteger probes = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> check.run());
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host)) {
            BudgetPlanner planner = new BudgetPlanner(host.grant(), Settings.merge(Map.of(), Map.of(), Map.of()), () -> {
                long space = probes.incrementAndGet() == 1 ? 1024 : 1L << 30;
                HostCapacity.Disk disk = new HostCapacity.Disk(1, space);
                return new HostCapacity(4, 1L << 30, 1L << 30, true, host.usage(intent.workspaceId()),
                        new HostCapacity.Storage(disk, disk, disk));
            });
            AnalysisRequest request = new AnalysisRequest(intent.workspaceId(), intent.scopeKey(), planner.discovery());
            InputTask first = tasks.startProject(plan(request, gate, input, other), registry, planner);
            UUID workspace = first.request().workspaceId();
            assertEquals(TaskCode.RESOURCE_LIMIT, tasks.await(workspace, first.id()).reason());
            UUID second = tasks.retry(workspace, first.id());
            assertEquals(SUCCEEDED, tasks.await(workspace, second).state());
            assertEquals(2, probes.get());
            assertEquals(Set.of("DISK"), tasks.budgetResult(workspace, first.id()).orElseThrow().blockers());
            assertTrue(tasks.budgetResult(workspace, second).orElseThrow().blockers().isEmpty());
        }
    }

    @Test
    void hostTimeLimitAlsoAppliesWhenOpeningTheProjectSnapshot() throws Exception {
        WorkerIsolation gate = IsolationFixture.create((module, check) -> check.run());
        QueryLimits tight = new QueryLimits(100, 1000, 2000, 2 * 1024 * 1024, 20000, 1);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults(), TaskBudget.defaults(), tight);
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources, "1".repeat(64))) {
            InputTask first = tasks.startProject(plan(gate, input, other), registry);
            UUID workspace = first.request().workspaceId();
            assertEquals(SUCCEEDED, tasks.await(workspace, first.id()).state());
            UUID epoch = UUID.randomUUID();
            QueryAccess slow = new QueryAccess(workspace, () -> epoch, id -> true, x -> false, x -> false, () -> {
                LockSupport.parkNanos(5_000_000);
                return false;
            });
            assertEquals(QueryStatus.RESOURCE_LIMIT,
                    assertThrows(QueryException.class, () -> tasks.openQuery(first.id(), slow)).status());
        }
    }

    @Test
    void onlyFilesOwnedByAnIdentifiedModuleCanMakeAProjectUsable() throws Exception {
        Files.delete(java);
        Files.move(other.resolve("src/main/java"), other.resolve("src/main/unselected"));
        Files.writeString(Files.createDirectories(other.resolve("src/main/resources")).resolve("application.yml"),
                "spring.application.name: orphan");
        WorkerIsolation gate = IsolationFixture.create((module, check) -> check.run());
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            InputTask empty = tasks.startProject(plan(gate, input, other), registry);
            UUID workspace = empty.request().workspaceId();
            TaskReceipt receipt = tasks.await(workspace, empty.id());
            assertEquals(FAILED, receipt.state());
            assertEquals(TaskCode.NO_USABLE_INPUT, receipt.reason());
            assertEquals(0, receipt.progress().succeeded());
            assertEquals(1, receipt.progress().skipped());
            assertTrue(tasks.inputResult(workspace, empty.id()).isEmpty());
            assertTrue(tasks.projectResult(workspace, empty.id()).isEmpty());
            assertEquals(1, tasks.discoveryResult(workspace, empty.id()).orElseThrow().files().size());

            Files.writeString(java, "class A {}");
            InputTask partial = tasks.startProject(plan(gate, input, other), registry);
            TaskReceipt result = tasks.await(workspace, partial.id());
            assertEquals(PARTIAL, result.state());
            assertEquals(2, result.progress().discovered());
            assertEquals(1, result.progress().succeeded());
            assertEquals(1, result.progress().skipped());
            ProjectIndex index = tasks.projectResult(workspace, partial.id()).orElseThrow();
            assertEquals(1, index.graph().records(RecordType.FILE).size());
            assertEquals(1, index.gaps().size());
        }
    }

    @Test
    void projectRejectsOnlyTheSelectedInvalidBindingAtItsOriginalPositionBeforeRegistration() throws Exception {
        Path yaml = directory.resolve("scope.yaml");
        String invalid = """
                config_version: 1
                workspace_id: "00000000-0000-4000-8000-000000000007"
                name: sample
                dataset: main
                environment: dev
                repositories:
                  - {repo_key: orders, root: input, module_key: app, source_root: src/main/java, config_files: []}
                  - {repo_key: catalog, root: other, module_key: app, source_root: src/main/java, config_files: []}
                capabilities: [e01.direct]
                bindings:
                  - repo_key: catalog
                    service_name: -ignored
                  - repo_key: orders
                    service_name: -private
                """;
        Files.writeString(yaml, invalid);
        WorkerIsolation gate = IsolationFixture.create((module, check) -> check.run());
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of("orders"));
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of(), yaml);
        DiscoveryPlan plan = new DiscoveryPlan(intent, (resources, check, scope) ->
                WorkspaceDiscovery.preflight(request, policy, intent.budget(), out, resources, gate, check,
                        FileAccessProvider::current, scope));
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            WorkspaceException failure = assertThrows(WorkspaceException.class, () -> tasks.startProject(plan, registry));
            assertEquals(INVALID_INPUT, failure.reason());
            assertEquals("bindings[1].service_name", failure.field());
            assertEquals(14, failure.line());
            assertEquals(19, failure.column());
            assertFalse(failure.toString().contains("-private"));
            Files.writeString(yaml, invalid.replace("-private", "OrderApp"));
            InputTask task = tasks.startProject(plan, registry);
            UUID workspace = task.request().workspaceId();
            assertEquals(SUCCEEDED, tasks.await(workspace, task.id()).state());
            assertEquals(1, tasks.projectResult(workspace, task.id()).orElseThrow().services("dev", "OrderApp").size());
        }
    }

    @Test
    void queryReadersPinRunsWithoutRescanningOrPromotingOlderResults() throws Exception {
        AtomicBoolean granted = new AtomicBoolean(true);
        AtomicBoolean broken = new AtomicBoolean();
        ControlledSource source = new ControlledSource() {

            @Override
            public Revision current(AnalysisRequest request) {
                if (broken.get()) {
                    throw new IllegalStateException("内部错误");
                }
                return request.equals(intent) && !granted.get() ? null : super.current(request);
            }
        };
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> launches.incrementAndGet());
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(source, resources, "1".repeat(64))) {
            InputTask first = tasks.startProject(plan(gate, input, other), registry);
            UUID workspace = first.request().workspaceId();
            UUID epoch = UUID.randomUUID();
            QueryAccess access = new QueryAccess(workspace, () -> epoch, id -> true);
            assertEquals(SUCCEEDED, tasks.await(workspace, first.id()).state());
            try (QuerySession old = tasks.openQuery(first.id(), access)) {
                assertEquals("CURRENT", ((Map<?, ?>) old.open().fields().get("freshness")).get("view"));
                SearchQuery files = SearchQuery.byKind("FILE");
                QueryLimits one = QueryLimits.defaults().withItems(1);
                String token = (String) ((Map<?, ?>) old.query(files, one, null).fields().get("page")).get("cursor");
                assertNotNull(token);
                Files.writeString(java, "class Changed {}");
                InputTask second = tasks.startProject(plan(gate, input, other), registry);
                assertEquals(SUCCEEDED, tasks.await(workspace, second.id()).state());
                int started = launches.get();
                try (QuerySession latest = tasks.openQuery(second.id(), access)) {
                    assertEquals("HISTORICAL", ((Map<?, ?>) old.open().fields().get("freshness")).get("view"));
                    assertNotEquals(latest.open().fields().get("snapshot_id"), old.open().fields().get("snapshot_id"));
                    assertThrows(QueryException.class, () -> latest.query(files, one, token));
                    assertThrows(QueryException.class, () -> old.query(files, one, token));
                    assertEquals(QueryStatus.OK, old.query(files).status());
                    tasks.releaseReceipt(workspace, first.id());
                    assertEquals(QueryStatus.NOT_FOUND, assertThrows(QueryException.class, old::open).status());
                    assertEquals(QueryStatus.OK, latest.query(files).status());
                    broken.set(true);
                    assertEquals(QueryStatus.FAILED, assertThrows(QueryException.class, latest::open).status());
                    broken.set(false);
                    QueryAccess change = new QueryAccess(workspace, () -> epoch, id -> granted.getAndSet(false));
                    try (QuerySession interrupted = tasks.openQuery(second.id(), change)) {
                        assertEquals(QueryStatus.DENIED, assertThrows(QueryException.class,
                                () -> interrupted.query(files)).status());
                    }
                    assertEquals(QueryStatus.DENIED, assertThrows(QueryException.class, latest::open).status());
                    assertEquals(started, launches.get());
                }
            }
        }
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
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            assertNull(module.capability());
            assertEquals(Set.of("CONFIG", "JAVA", "SPRING_MVC", "OPEN_FEIGN"), module.plan().enabled());
            launches.incrementAndGet();
        });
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
    void countsBrokenJavaAtParseAndWithholdsAnEntirelyBrokenProject() throws Exception {
        Files.writeString(java, "class A {");
        Path valid = Files.writeString(java.resolveSibling("B.java"), "class B {}");
        WorkerIsolation gate = IsolationFixture.language(slot -> {
            boolean rejected = StandardCharsets.UTF_8.decode(slot.content()).toString().equals("class A {");
            return new JavaFacts(List.of(), List.of(), rejected ? List.of("SYNTAX_ERROR") : List.of(), rejected);
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            for (boolean usable : List.of(true, false)) {
                if (!usable) {
                    Files.delete(valid);
                }
                InputTask task = tasks.startProject(plan(gate, input), registry);
                UUID workspace = task.request().workspaceId();
                TaskReceipt receipt = tasks.await(workspace, task.id());
                assertEquals(usable ? PARTIAL : FAILED, receipt.state());
                assertEquals(usable ? 1 : 0, receipt.progress().succeeded());
                assertEquals(1, receipt.progress().failed());
                assertEquals(1, receipt.diagnosticCounts().get(TaskCode.SYNTAX_ERROR));
                assertTrue(receipt.diagnostics().stream().anyMatch(item ->
                        item.stage() == TaskStage.PARSE && item.code() == TaskCode.SYNTAX_ERROR));
                assertEquals(usable, tasks.inputResult(workspace, task.id()).isPresent());
                assertEquals(usable, tasks.projectResult(workspace, task.id()).isPresent());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"INVALID, SYNTAX_ERROR", "LIMIT, FILE_LIMIT", "OVERLAY, UNRESOLVED_REFERENCE",
            "UNSAFE, SYNTAX_ERROR", "UNSUPPORTED, UNRESOLVED_REFERENCE", "DUPLICATE, BINDING_CONFLICT"})
    void rejectedConfigurationsAreFailuresAndCannotAlonePublishAnInput(ConfigIssue issue, TaskCode expected)
            throws Exception {
        Path resources = Files.createDirectories(input.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.yml"), "invalid");
        Files.writeString(resources.resolve("application.properties"), "invalid");
        WorkerIsolation gate = IsolationFixture.project(slot -> FileFingerprint.unavailable(issue));
        AnalysisRequest limited = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(),
                TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, 1));
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            for (boolean withSource : List.of(true, false)) {
                if (!withSource) {
                    Files.delete(java);
                }
                InputTask task = tasks.startProject(plan(limited, gate, input), registry);
                UUID workspace = task.request().workspaceId();
                TaskReceipt receipt = tasks.await(workspace, task.id());
                assertEquals(withSource ? PARTIAL : FAILED, receipt.state());
                assertEquals(withSource ? 1 : 0, receipt.progress().succeeded());
                assertEquals(2, receipt.progress().failed());
                assertEquals(0, receipt.progress().skipped());
                assertEquals(0, receipt.progress().unprocessed());
                assertEquals(2, receipt.diagnosticCounts().get(expected));
                assertEquals(1, receipt.diagnostics().stream()
                        .filter(item -> item.stage() == TaskStage.PARSE && item.code() == expected).count());
                assertEquals(withSource, tasks.inputResult(workspace, task.id()).isPresent());
                assertEquals(withSource, tasks.projectResult(workspace, task.id()).isPresent());
                DiscoveryResult discovery = tasks.discoveryResult(workspace, task.id()).orElseThrow();
                assertEquals(withSource ? 3 : 2, discovery.files().size());
                assertTrue(discovery.counts().isEmpty());
                if (withSource) {
                    ProjectIndex index = tasks.projectResult(workspace, task.id()).orElseThrow();
                    assertEquals(3, index.ownedFileCount());
                    assertEquals(1, index.usableFileCount());
                    assertEquals(2, index.graph().diagnosticCounts().get(expected));
                } else {
                    assertEquals(issue == ConfigIssue.LIMIT ? TaskCode.RESOURCE_LIMIT : TaskCode.NO_USABLE_INPUT,
                            receipt.reason());
                }
            }
        }
    }

    @Test
    void threeDefaultFormatsAgreeOrConflictOnlyWithinTheirOwnRepository() throws Exception {
        Path resources = Files.createDirectories(input.resolve("src/main/resources"));
        Path another = Files.createDirectories(other.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.properties"), "spring.application.name=products");
        Files.writeString(resources.resolve("application.yml"), "spring.application.name: products");
        Files.writeString(another.resolve("application.yml"), "spring.application.name: products");
        WorkerIsolation gate = IsolationFixture.project(slot -> {
            String line = UTF_8.decode(slot.content()).toString();
            String name = line.substring(line.lastIndexOf(' ') + 1);
            if (line.contains("=")) {
                name = line.substring(line.indexOf('=') + 1);
            }
            return FileFingerprint.project(SourceText.decode(slot.content()), List.of(
                    new FileFingerprint.Field("spring.application.name", 0, ProjectionState.KNOWN, name, 0, line.length())));
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            for (String name : List.of("catalog", "products")) {
                Files.writeString(resources.resolve("application.yaml"), "spring.application.name: " + name);
                InputTask task = tasks.startProject(plan(gate, input, other), registry);
                UUID workspace = task.request().workspaceId();
                assertEquals(SUCCEEDED, tasks.await(workspace, task.id()).state());
                ProjectIndex index = tasks.projectResult(workspace, task.id()).orElseThrow();
                assertEquals(4, index.graph().count(RecordType.CONFIG));
                assertTrue(index.services("local", "catalog").isEmpty());
                boolean conflict = name.equals("catalog");
                assertEquals(conflict ? 1 : 2, index.services("local", "products").size());
                assertEquals(conflict, index.graph().diagnosticCounts().containsKey(TaskCode.BINDING_CONFLICT));
            }
        }
    }

    @Test
    void sealsIdentityOnlyAfterTheVerifiedProjectionAndKeepsTheOrdinaryInputContract() throws Exception {
        Path config = Files.createDirectories(input.resolve("src/main/resources")).resolve("application.properties");
        AtomicReference<String> current = new AtomicReference<>("products");
        WorkerIsolation gate = IsolationFixture.project(slot -> {
            String name = current.get();
            return FileFingerprint.project(SourceText.decode(slot.content()), List.of(
                    new FileFingerprint.Field("spring.application.name", 0, ProjectionState.KNOWN,
                            name, 0, 24 + name.length())));
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            List<String> inputs = new ArrayList<>();
            for (String name : List.of("products", "products", "catalog")) {
                current.set(name);
                Files.writeString(config, "spring.application.name=" + name + "\r\npassword=private" + inputs.size());
                InputTask task = tasks.startProject(plan(gate, input), registry);
                UUID workspace = task.request().workspaceId();
                assertEquals(SUCCEEDED, tasks.await(workspace, task.id()).state());
                ProjectIndex index = tasks.projectResult(workspace, task.id()).orElseThrow();
                assertEquals(1, index.services("local", name).size());
                String id = tasks.inputResult(workspace, task.id()).orElseThrow().inputId();
                assertEquals(id, index.graph().version().inputId());
                inputs.add(id);
            }
            assertEquals(inputs.getFirst(), inputs.get(1));
            assertNotEquals(inputs.getFirst(), inputs.getLast());
            InputTask plain = tasks.startInput(plan(gate, input), registry);
            UUID workspace = plain.request().workspaceId();
            assertEquals(SUCCEEDED, tasks.await(workspace, plain.id()).state());
            String manifest = new String(tasks.inputResult(workspace, plain.id()).orElseThrow().bytes(), UTF_8);
            assertTrue(manifest.contains("UNAVAILABLE"));
            assertFalse(manifest.contains("private"));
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
            for (Module module : delivered) {
                assertNull(module.capability());
                assertTrue(module.plan().enabled().isEmpty());
            }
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
            DiscoveryPlan denied = new DiscoveryPlan(intent, (resources, check, scope) ->
                    WorkspaceDiscovery.preflight(request, policy, intent.budget(), out, resources, broken, check, FileAccessProvider::current, scope));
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stoppingWhileReacquiringProcessingNeverPublishesTheFrozenInput(boolean cancel) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ControlledSource holder = new ControlledSource() {

            @Override
            public Plan discover(Attempt attempt) throws Exception {
                held.countDown();
                release.await();
                return super.discover(attempt);
            }
        };
        CountDownLatch dispatched = new CountDownLatch(1);
        CompletableFuture<Thread> returning = new CompletableFuture<>();
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            if (launches.incrementAndGet() == 2) {
                dispatched.countDown();
                held.await();
                returning.complete(Thread.currentThread());
            }
        });
        TaskBudget budget = cancel ? intent.budget()
                : intent.budget().with(ResourceLimit.TASK_MILLIS, PROJECT_TIMEOUT_MILLIS);
        AnalysisRequest request = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), budget);
        try (ExecutionResources shared = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(holder, shared)) {
            InputTask project = tasks.startProject(plan(request, gate, input), registry);
            UUID workspace = project.request().workspaceId();
            assertTrue(dispatched.await(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            UUID blocker = tasks.start(intent);
            try {
                Thread thread = returning.get(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (cancel) {
                    // 另一任务独占许可且进程响应已放行，只在主动取消时等待宿主阻塞
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SYNC_TIMEOUT_SECONDS);
                    while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                        Thread.sleep(POLL_INTERVAL_MILLIS);
                    }
                    assertEquals(Thread.State.TIMED_WAITING, thread.getState());
                    assertEquals(TaskStage.PARSE, tasks.status(workspace, project.id()).stage());
                    tasks.cancel(workspace, project.id());
                }
                TaskReceipt result = tasks.await(workspace, project.id());
                assertEquals(cancel ? CANCELLED : FAILED, result.state());
                assertEquals(cancel ? TaskCode.CANCELLED : TaskCode.TIMEOUT, result.reason());
                assertEquals(1, result.progress().unprocessed());
                assertFalse(result.progress().stageNanos().containsKey(TaskStage.RESOLVE));
                assertTrue(tasks.projectResult(workspace, project.id()).isEmpty());
                assertTrue(tasks.inputResult(workspace, project.id()).isEmpty());
                assertTrue(tasks.discoveryResult(workspace, project.id()).isEmpty());
            } finally {
                release.countDown();
            }
            assertEquals(SUCCEEDED, tasks.await(intent.workspaceId(), blocker).state());
            assertEquals(0, shared.inFlight());
            InputTask next = tasks.startProject(plan(gate, input), registry);
            assertEquals(SUCCEEDED, tasks.await(workspace, next.id()).state());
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
