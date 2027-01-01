package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.FingerprintKind;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.model.enums.RecordType.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class ProjectBoundaryTest extends WorkspaceDirectories {

    private WorkspaceRegistry registry;
    private OutputPlan out;

    @BeforeEach
    void init() throws Exception {
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
    }

    private ProjectInput direct(Path... roots) throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(roots), null, List.of());
        return prepare(request, new DiscoveryPolicy(Set.of(roots), Set.of(), null, Set.of(roots)));
    }

    private ProjectInput prepare(WorkspaceRequest request, DiscoveryPolicy policy) throws Exception {
        InputPlan plan = WorkspaceDiscovery.prepare(request, policy, TaskBudget.defaults(), out,
                FileAccessProvider.current()).register(registry);
        return plan.prepare((entries, included) -> {}, file -> null, null).project();
    }

    @Test
    void emptyRootRemainsDistinctFromAMissingRootInTheSameSelection() throws Exception {
        Path empty = input.resolve("empty");
        Path missing = Files.createDirectory(input.resolve("missing"));
        Path valid = input.resolve("valid");
        Files.createDirectories(empty.resolve("src/main/java"));
        write(valid, "src/main/java/A.java");
        ProjectIndex index = build(direct(empty, missing, valid));
        assertEquals(3, index.graph().records(REPOSITORY).size());
        assertEquals(2, index.graph().records(MODULE).size());
        assertEquals(1, index.gaps().size());
        assertTrue(index.gaps().containsValue(Set.of(DiscoveryReason.SOURCE_ROOT_MISSING)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[config/not-visited.yml]"})
    void fileBudgetDoesNotInventAMissingConfiguration(String configs) throws Exception {
        write(input, "backend/java/A.java");
        write(input, "backend/java/B.java");
        Path other = Files.createDirectory(directory.resolve("other"));
        Path yaml = descriptor(configs);
        Files.writeString(yaml, Files.readString(yaml).replace("capabilities:", """
                  - repo_key: products
                    root: other
                    module_key: backend
                    source_root: backend/java
                    config_files: %s
                capabilities:""".formatted(configs)));
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of());
        TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.FILES, 1);
        InputPlan plan = WorkspaceDiscovery.prepare(request, new DiscoveryPolicy(Set.of(input, other), Set.of(), yaml),
                budget, out, FileAccessProvider.current()).register(registry);
        ProjectInput frozen = plan.prepare((entries, included) -> {}, file -> null, null).project();
        assertEquals(2, frozen.units().size());
        assertEquals(Set.of(DiscoveryReason.NOT_SCANNED), frozen.units().getLast().coverage().gaps());
        for (ProjectInput.Unit unit : frozen.units()) {
            assertEquals(configs.equals("[]"), unit.coverage().configsComplete());
        }
        ProjectIndex index = build(frozen);
        assertEquals(1, index.graph().records(FILE).size());
        assertTrue(index.gaps().containsValue(Set.of(DiscoveryReason.FILE_COUNT)));
        assertFalse(index.graph().diagnosticCounts().containsKey(TaskCode.MISSING_CONFIG));
        assertTrue(index.services("dev", "Shop").isEmpty());
    }

    @Test
    void missingExplicitConfigurationDoesNotPromoteTheRemainingName() throws Exception {
        write(input, "backend/java/Order.java");
        Files.writeString(write(input, "config/app.yml"), "spring.application.name: Shop");
        Path yaml = descriptor("[config/app.yml, config/missing.yml]");
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of(), yaml);
        InputPlan plan = WorkspaceDiscovery.prepare(request, policy, TaskBudget.defaults(), out,
                FileAccessProvider.current()).register(registry);
        ProjectInput frozen = plan.prepare((entries, included) -> {}, file -> List.of(
                new FileFingerprint.Field("spring.application.name", 0, ProjectionState.KNOWN, "Shop", 0, 29)),
                null).project();
        ProjectIndex index = build(frozen);
        String repo = index.graph().records(REPOSITORY).getFirst().id();
        assertEquals(Set.of(DiscoveryReason.MISSING), index.gaps().get(repo));
        assertTrue(index.services("dev", "Shop").isEmpty());
        assertEquals(1, index.graph().records(CONFIG).size());
        assertEquals(1, index.graph().diagnosticCounts().get(TaskCode.MISSING_CONFIG));
    }

    @Test
    void moduleAccountingCoversBothRepositoriesUntilCrossRepositoryValidation() throws Exception {
        Path left = input.resolve("orders");
        Path right = input.resolve("products");
        write(left, "src/main/java/Order.java");
        write(right, "src/main/java/Product.java");
        List<Integer> phases = new ArrayList<>();
        ProjectIndex.build(direct(left, right), TaskBudget.defaults(), new ProjectIndex.Progress() {

            @Override
            public void check() {}

            @Override
            public void module(int index) {
                phases.add(index);
            }
        });
        assertEquals(List.of(1, 2, 0), phases);
    }

    @Test
    void taskCheckpointsAndHostReservationStopContributionsImmediately() throws Exception {
        write(input, "src/main/java/A.java");
        write(input, "src/main/java/B.java");
        ProjectInput frozen = direct(input);
        AtomicInteger reserved = new AtomicInteger();
        ProjectIndex.Progress limited = new ProjectIndex.Progress() {

            @Override
            public void check() {}

            @Override
            public boolean reserve(long bytes) {
                return reserved.incrementAndGet() < 3;
            }
        };
        TaskException failure = assertThrows(TaskException.class, () -> ProjectIndex.build(frozen,
                TaskBudget.defaults(), limited));
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
        assertEquals(3, reserved.get());
        for (TaskCode reason : List.of(TaskCode.CANCELLED, TaskCode.DENIED, TaskCode.TIMEOUT)) {
            reserved.set(0);
            ProjectIndex.Progress interrupted = new ProjectIndex.Progress() {

                @Override
                public void check() {
                    if (reserved.get() == 4) {
                        throw new TaskException(reason);
                    }
                }

                @Override
                public boolean reserve(long bytes) {
                    reserved.incrementAndGet();
                    return true;
                }
            };
            TaskException stopped = assertThrows(TaskException.class, () -> ProjectIndex.build(frozen,
                    TaskBudget.defaults(), interrupted));
            assertEquals(reason, stopped.code());
            assertEquals(4, reserved.get());
        }
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(TaskException.class,
                () -> ProjectIndex.build(frozen, TaskBudget.defaults().with(ResourceLimit.MEMORY_BYTES, 1),
                        () -> {})).code());
    }

    private ProjectIndex build(ProjectInput frozen) {
        return ProjectIndex.build(frozen, TaskBudget.defaults(), () -> {});
    }

    private Path write(Path root, String path) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "class Sample {}");
    }

    @Test
    void repositoriesWithIdenticalDirectoryNamesKeepRegisteredIdentities() throws Exception {
        Path first = input.resolve("a/demo");
        Path second = input.resolve("b/demo");
        write(first, "src/main/java/Sample.java");
        write(second, "src/main/java/Sample.java");
        SemanticGraph graph = build(direct(first, second)).graph();
        assertEquals(List.of(new Workspace("workspace")),
                graph.records(WORKSPACE).stream().map(SemanticRecord::fact).toList());
        List<SemanticRecord> repositories = graph.records(REPOSITORY);
        assertEquals(2, repositories.size());
        for (SemanticRecord row : repositories) {
            Repository repo = (Repository) row.fact();
            assertNotEquals("demo", repo.repoKey());
            assertEquals("DIRECTORY", repo.vcs());
            assertNull(repo.dirty());
            assertNull(repo.revision());
        }
        assertEquals(repositories.stream().map(SemanticRecord::id).toList(),
                build(direct(second, first)).graph().records(REPOSITORY).stream().map(SemanticRecord::id).toList());
    }

    @Test
    void standardLayoutOnlyUsesTheMainSourceSet() throws Exception {
        write(input, "src/main/java/Sample.java");
        write(input, "src/test/java/Example.java");
        write(input, "target/classes/Other.java");
        ProjectInput frozen = direct(input);
        SemanticGraph graph = build(frozen).graph();
        SemanticRecord module = graph.records(MODULE).getFirst();
        assertEquals(new SourceModule(graph.records(REPOSITORY).getFirst().id(), "app", List.of("src/main/java")),
                module.fact());
        assertEquals("main", module.fact().data().get("source_set"));
        assertEquals(List.of("src/main/java/Sample.java"),
                frozen.units().getFirst().files().stream().map(ProjectInput.Entry::path).toList());
    }

    @Test
    void parentWithoutSourceRootDoesNotAdoptNestedModuleOrGuessService() throws Exception {
        write(input, "nested/src/main/java/Child.java");
        write(input, "src/main/resources/application.yml");
        ProjectInput frozen = direct(input);
        assertTrue(frozen.units().getFirst().coverage().gaps().contains(DiscoveryReason.SOURCE_ROOT_MISSING));
        SemanticGraph graph = build(frozen).graph();
        assertTrue(graph.records(MODULE).isEmpty());
        assertTrue(graph.records(SERVICE).isEmpty());
    }

    private Path descriptor(String configs) throws Exception {
        return Files.writeString(directory.resolve("workspace.yaml"), """
                config_version: 1
                workspace_id: "00000000-0000-4000-8000-000000000008"
                name: sample
                dataset: main
                environment: dev
                repositories:
                  - repo_key: orders
                    root: input
                    module_key: backend
                    source_root: backend/java
                    config_files: %s
                capabilities: [e01.direct]
                """.formatted(configs));
    }

    private ProjectInput described(Path yaml, Set<Path> generated) throws Exception {
        return prepare(WorkspaceRequest.create(directory, List.of(), yaml, List.of()),
                new DiscoveryPolicy(Set.of(input), generated, yaml));
    }

    @Test
    void explicitLayoutOnlyIncludesAuthorizedGeneratedSources() throws Exception {
        write(input, "backend/java/Order.java");
        write(input, "target/generated-sources/mapper/Mapper.java");
        write(input, "src/main/resources/application.yml");
        Path yaml = descriptor("[]");
        ProjectInput ordinary = described(yaml, Set.of());
        assertEquals(1, ordinary.units().getFirst().files().size());
        assertEquals("dev", ordinary.environment());
        assertEquals("UNKNOWN", ((Repository) build(ordinary).graph().records(REPOSITORY).getFirst().fact()).vcs());
        ProjectInput generated = described(yaml, Set.of(input.resolve("target/generated-sources/mapper")));
        assertEquals(2, generated.units().getFirst().files().size());
        SourceModule module = (SourceModule) build(generated).graph().records(MODULE).getFirst().fact();
        assertEquals("backend", module.moduleKey());
        assertEquals(List.of("backend/java", "target/generated-sources/mapper"), module.sourceRoots());
        assertNotEquals(ordinary.version(), generated.version());
    }

    @Test
    void moduleSourcesAndFingerprintsDistinguishJavaFromBothConfigurationModes() throws Exception {
        write(input, "src/main/java/Default.java");
        write(input, "src/main/resources/application.yml");
        assertJavaSources(direct(input), List.of("src/main/java/Default.java"));

        write(input, "backend/java/Order.java");
        String generated = "target/generated-sources/mapper";
        write(input, generated + "/Mapper.java");
        write(input, "config/app.properties");
        ProjectInput explicit = described(descriptor("[config/app.properties]"), Set.of(input.resolve(generated)));
        assertJavaSources(explicit, List.of("backend/java/Order.java", generated + "/Mapper.java"));
    }

    private void assertJavaSources(ProjectInput frozen, List<String> expected) {
        List<ProjectInput.Entry> files = frozen.units().getFirst().files();
        assertEquals(expected.size() + 1, files.size());
        for (ProjectInput.Entry file : files) {
            boolean source = expected.contains(file.path());
            assertEquals(source, file.javaSource());
            assertEquals(source ? FingerprintKind.RAW : FingerprintKind.UNAVAILABLE, file.fingerprint().kind());
        }
        ProjectIndex index = build(frozen);
        String module = index.graph().records(MODULE).getFirst().id();
        assertEquals(expected, index.sources(module).stream().map(record -> ((SourceFile) record.fact()).path()).toList());
    }

    @Test
    void filesUseTheFrozenIdentityAndProjectionEvenOutsideTheSourceRoot() throws Exception {
        write(input, "backend/java/Order.java");
        Path config = write(input, "config/app.yml");
        ProjectInput frozen = described(descriptor("[config/app.yml]"), Set.of());
        Files.delete(config);
        SemanticGraph graph = build(frozen).graph();
        assertEquals(2, graph.records(FILE).size());
        for (ProjectInput.Entry entry : frozen.units().getFirst().files()) {
            SourceFile file = (SourceFile) graph.get(entry.identity().fileId()).fact();
            assertEquals(entry.path(), file.path());
            assertEquals(entry.identity().repositoryId(), file.repositoryId());
            assertEquals(entry.identity().moduleId(), file.moduleId());
            assertSame(entry.fingerprint(), file.fingerprint());
            if (file.path().endsWith(".yml")) {
                assertEquals(FingerprintKind.UNAVAILABLE, file.fingerprint().kind());
                assertNull(file.fingerprint().digest());
                assertNull(file.fingerprint().byteLength());
            }
        }
    }

    @Test
    void filesWithIdenticalPathsAndBytesHaveDifferentOwnersAndIds() throws Exception {
        Path left = input.resolve("left");
        Path right = input.resolve("right");
        write(left, "src/main/java/Sample.java");
        write(right, "src/main/java/Sample.java");
        List<SemanticRecord> files = build(direct(left, right)).graph().records(FILE);
        assertEquals(2, files.size());
        SourceFile a = (SourceFile) files.getFirst().fact();
        SourceFile b = (SourceFile) files.getLast().fact();
        assertEquals(a.path(), b.path());
        assertNotEquals(a.moduleId(), b.moduleId());
        assertNotEquals(a.repositoryId(), b.repositoryId());
        assertNotEquals(files.getFirst().id(), files.getLast().id());
    }

    @Test
    void visibilityNeverBorrowsATypeFromAnotherRootOrTestTree() throws Exception {
        Path orders = input.resolve("orders");
        Path products = input.resolve("products");
        write(orders, "src/main/java/sample/Order.java");
        write(orders, "src/test/java/sample/Missing.java");
        write(orders, "src/main/resources/application.properties");
        write(products, "src/main/java/sample/Missing.java");
        write(products, "src/main/java/sample/Order.java");
        ProjectIndex index = build(direct(products, orders));
        ProjectIndex reversed = build(direct(orders, products));
        List<SemanticRecord> modules = index.graph().records(MODULE);
        assertEquals(2, modules.size());
        List<Integer> sizes = modules.stream().map(row -> index.sources(row.id()).size()).sorted().toList();
        assertEquals(List.of(1, 2), sizes);
        for (SemanticRecord module : modules) {
            List<SemanticRecord> visible = index.sources(module.id());
            assertEquals(visible.stream().map(SemanticRecord::id).toList(),
                    reversed.sources(module.id()).stream().map(SemanticRecord::id).toList());
            assertTrue(visible.stream().map(row -> (SourceFile) row.fact())
                    .allMatch(file -> file.moduleId().equals(module.id()) && file.path().endsWith(".java")));
            assertEquals("src/main/java/sample/Order.java", ((SourceFile) visible.getLast().fact()).path());
            assertThrows(UnsupportedOperationException.class, visible::clear);
        }
        assertTrue(index.sources("missing").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders/private", "not a name", "-bad", "a．b"})
    void rejectsUnrepresentableSelectedBindingAtProjectStage(String value) throws Exception {
        write(input, "backend/java/Order.java");
        Path yaml = descriptor("[]");
        Files.writeString(yaml, Files.readString(yaml) + "bindings:\n  - repo_key: orders\n    service_name: " + value);
        WorkspaceException failure = assertThrows(
                WorkspaceException.class, () -> described(yaml, Set.of()));
        assertEquals(WorkspaceRejectionReason.INVALID_INPUT, failure.reason());
        assertEquals("bindings[0].service_name", failure.field());
        assertEquals(15, failure.line());
        assertEquals(19, failure.column());
        assertFalse(failure.getMessage().contains(value));
    }

    @Test
    void serviceWithoutANameKeepsTheActualModuleAndEnvironment() throws Exception {
        write(input, "backend/java/Order.java");
        SemanticGraph graph = build(described(descriptor("[]"), Set.of())).graph();
        Service service = (Service) graph.records(SERVICE).getFirst().fact();
        assertEquals("backend", service.serviceKey());
        assertEquals("dev", service.environment());
        assertEquals(List.of(graph.records(MODULE).getFirst().id()), service.moduleIds());
        assertTrue(service.names().isEmpty());
        assertEquals(1, graph.diagnosticCounts().get(TaskCode.UNKNOWN_SERVICE));
    }
}
