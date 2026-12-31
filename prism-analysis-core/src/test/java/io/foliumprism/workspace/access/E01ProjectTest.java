package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.foliumprism.api.task.enums.ResourceLimit.OPTIONS;
import static io.foliumprism.model.enums.RecordType.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 从固定样例的逻辑选择、真实枚举与复核结果建立工程图，不手工构造工程对象
 */
@EnabledIf("hasFileAccess")
class E01ProjectTest extends WorkspaceDirectories {

    private ProjectInput freeze(String scenario, InputPlan.Projection projection) throws Exception {
        Path parent = Files.createTempDirectory(input, "sample");
        List<String> selected = E01Corpus.prepare(parent, scenario);
        Path root = parent.resolve("fixture");
        Path yaml = root.resolve("config/workspace.yaml");
        Set<Path> roots = new HashSet<>(List.of(root.resolve("Order Service"), root.resolve("Product Service")));
        if (selected.contains("catalog")) {
            roots.add(root.resolve("Catalog Service"));
        }
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, selected);
        DiscoveryPolicy policy = new DiscoveryPolicy(roots, Set.of(), yaml, roots);
        OutputPlan out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        InputPlan plan = WorkspaceDiscovery.prepare(request, policy, TaskBudget.defaults(), out,
                FileAccessProvider.current()).register(new WorkspaceRegistry(UUID.randomUUID(), output));
        return plan.prepare((entries, included) -> {}, projection, null).project();
    }

    private ProjectIndex analyze(String scenario) throws Exception {
        return ProjectIndex.build(freeze(scenario, file -> null), TaskBudget.defaults(), () -> {});
    }

    /**
     * 仅对 F01 及保留相同配置字节的变体提供独立核实的公开字段，真实提取由步骤 08 负责
     */
    private ProjectIndex projected(String scenario) throws Exception {
        ProjectInput frozen = freeze(scenario, file -> {
            assertEquals("products", file.project().repoKey());
            assertEquals("src/main/resources/application.properties", file.path());
            return List.of(new FileFingerprint.Field("spring.application.name", 0, ProjectionState.KNOWN,
                    "products", 0, 32));
        });
        return ProjectIndex.build(frozen, TaskBudget.defaults(), () -> {});
    }

    private List<String> visible(ProjectIndex index, String name) {
        Service service = (Service) index.services("local", name).getFirst().fact();
        return index.sources(service.moduleIds().getFirst()).stream()
                .map(row -> ((SourceFile) row.fact()).path()).toList();
    }

    @Test
    void baselineMatchesTheFixedIdentityAndOwners() throws Exception {
        ProjectIndex index = projected("F01");
        SemanticGraph graph = index.graph();
        assertEquals("40c534a49ee9dcce1a0bab083f57355155242219cdaec1b40aaecf21a9e61a82", graph.version().inputId());
        assertTrue(index.gaps().isEmpty());
        assertEquals(1, graph.records(WORKSPACE).size());
        assertEquals(2, graph.records(REPOSITORY).size());
        assertEquals(2, graph.records(MODULE).size());
        assertEquals(2, graph.records(SERVICE).size());
        assertEquals(5, graph.records(FILE).size());
        assertEquals(3, graph.records(CONFIG).size());
        assertEquals(3, graph.records(RELATION).size());
        assertTrue(graph.diagnostics().isEmpty());
        assertTrue(graph.records(SYMBOL).isEmpty());
        for (SemanticRecord row : graph.records(MODULE)) {
            SourceModule module = (SourceModule) row.fact();
            assertEquals("app", module.moduleKey());
            assertEquals(List.of("src/main/java"), module.sourceRoots());
        }
        assertEquals(List.of("src/main/java/sample/order/OrderLookup.java",
                "src/main/java/sample/order/ProductClient.java"), visible(index, "orders"));
        assertEquals(List.of("src/main/java/sample/product/AboutController.java",
                "src/main/java/sample/product/ProductController.java"), visible(index, "products"));
        SemanticRecord products = index.services("local", "products").getFirst();
        assertEquals(Set.of(EvidenceOrigin.CONFIG, EvidenceOrigin.MANUAL), graph.sources(products.id()).stream()
                .map(source -> ((SourceEvidence) source.fact()).origin()).collect(Collectors.toSet()));
    }

    @Test
    void removingTheBindingRequiresAnApprovedProjectionAndChangesOnlyTheRelevantEvidence() throws Exception {
        ProjectIndex before = projected("F01");
        ProjectIndex after = projected("F01-auto");
        assertEquals("9538e6379a94c14476d837fcb2c32276c940648fa6aa2e7a77d04968df59406e",
                after.graph().version().inputId());
        SemanticRecord bound = before.services("local", "products").getFirst();
        SemanticRecord inferred = after.services("local", "products").getFirst();
        assertEquals(bound.id(), inferred.id());
        assertEquals(bound.revision().semanticHash(), inferred.revision().semanticHash());
        assertNotEquals(bound.revision().basisHash(), inferred.revision().basisHash());
        assertEquals(1, after.graph().sources(inferred.id()).size());
        assertEquals(before.services("local", "orders").getFirst().revision(),
                after.services("local", "orders").getFirst().revision());
        ProjectIndex unavailable = analyze("F01-auto");
        assertTrue(unavailable.services("local", "products").isEmpty());
        assertEquals(1, unavailable.graph().diagnosticCounts().get(TaskCode.MISSING_CONFIG));
    }

    @Test
    void selectedSubsetAndUnknownServiceAreDifferentFromConflictingBindings() throws Exception {
        ProjectIndex onlyOrders = analyze("F03");
        assertTrue(onlyOrders.gaps().isEmpty());
        assertEquals(1, onlyOrders.graph().records(REPOSITORY).size());
        assertEquals(1, onlyOrders.graph().records(SERVICE).size());
        assertEquals(2, onlyOrders.graph().records(FILE).size());
        assertTrue(onlyOrders.graph().diagnostics().isEmpty());
        ProjectIndex unknown = analyze("F12");
        assertEquals(2, unknown.graph().records(SERVICE).size());
        assertEquals(4, unknown.graph().records(FILE).size());
        assertTrue(unknown.services("local", "products").isEmpty());
        assertEquals(Set.of(TaskCode.UNKNOWN_SERVICE), unknown.graph().diagnosticCounts().keySet());
        assertEquals(WorkspaceRejectionReason.INVALID_INPUT,
                assertThrows(WorkspaceException.class, () -> analyze("F12-conflict")).reason());
    }

    @Test
    void declarationsInAnotherRepositoryCannotSupplementOrders() throws Exception {
        for (String scenario : List.of("F11", "F11-missing")) {
            ProjectIndex index = analyze(scenario);
            assertEquals(2, visible(index, "orders").size());
            assertEquals(3, visible(index, "products").size());
            String extra = scenario.equals("F11") ? "GetMapping.java" : "Missing.java";
            assertTrue(visible(index, "products").stream().anyMatch(path -> path.endsWith(extra)));
            assertFalse(visible(index, "orders").stream().anyMatch(path -> path.endsWith(extra)));
        }
    }

    @Test
    void reverseCreationAndRepositoryOrderKeepTheSameRecordsAcrossThreeRebuilds() throws Exception {
        SemanticGraph baseline = projected("F01").graph();
        for (int round = 0; round < 3; round++) {
            SemanticGraph actual = projected("F15").graph();
            assertEquals(baseline.version(), actual.version());
            for (RecordType type : RecordType.values()) {
                assertEquals(baseline.records(type).stream().map(SemanticRecord::id).toList(),
                        actual.records(type).stream().map(SemanticRecord::id).toList());
                for (SemanticRecord original : baseline.records(type)) {
                    assertEquals(original.revision(), actual.get(original.id()).revision());
                }
            }
        }
    }

    @Test
    void candidatesBelongToDifferentRepositoriesAndAreScopedByEnvironmentAndExactName() throws Exception {
        ProjectIndex index = analyze("F06");
        List<SemanticRecord> matches = index.services("local", "products");
        assertEquals(2, matches.size());
        assertEquals(List.of("catalog", "products"), matches.stream().map(record -> (Service) record.fact())
                .map(service -> (Repository) index.graph().get(service.repositoryId()).fact())
                .map(Repository::repoKey).sorted().toList());
        assertTrue(index.services("prod", "products").isEmpty());
        assertTrue(index.services("local", "Products").isEmpty());
        assertThrows(UnsupportedOperationException.class, matches::clear);
        List<String> ids = matches.stream().map(SemanticRecord::id).toList();
        assertEquals(ids.stream().sorted().toList(), ids);
        ProjectIndex other = analyze("F06-other");
        assertEquals(1, other.services("local", "products").size());
        assertEquals(1, other.services("local", "catalog").size());
        assertEquals(2, matches.size());
        assertEquals(1, analyze("F01").services("local", "products").size());
        assertTrue(index.graph().records(DECISION).isEmpty());
    }

    @Test
    void candidatesAreNeverTruncatedToFitABudget() throws Exception {
        ProjectInput frozen = freeze("F06", file -> null);
        TaskBudget one = TaskBudget.defaults().with(OPTIONS, 1);
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(TaskException.class,
                () -> ProjectIndex.build(frozen, one, () -> {})).code());
        ProjectIndex exact = ProjectIndex.build(frozen, TaskBudget.defaults().with(OPTIONS, 2), () -> {});
        assertEquals(2, exact.services("local", "products").size());
    }
}
