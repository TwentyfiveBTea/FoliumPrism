package io.foliumprism.model.graph;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.model.*;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.identity.StableIds.file;
import static io.foliumprism.model.enums.Dimension.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 环可以出现在业务调用图中，依据的修订只沿实际使用的方向计算
 */
class RecursiveCallTest {

    @Test
    void acceptsACallCycleAndTracksItsEvidenceWithoutTraversingBusinessEdges() throws Exception {
        String text = "class Counter { void next() { next(); } }";
        UUID workspace = UUID.randomUUID();
        ModelVersion version = new ModelVersion(workspace, "1".repeat(64));
        SemanticRecord root = version.record(new Workspace("demo"));
        SemanticRecord repo = version.record(new Repository("demo", "DIRECTORY", null, null));
        SemanticRecord module = version.record(new SourceModule(repo.id(), "app", List.of("src")));
        String path = "src/Counter.java";
        EvidenceSource source = EvidenceSource.javaSource(file(workspace, repo.id(), path), UTF_8.encode(text));
        SemanticRecord file = version.record(new SourceFile(repo.id(), module.id(), path, source.fingerprint()));
        SemanticRecord method = version.record(new Symbol(module.id(), file.id(), SymbolKind.METHOD,
                "Counter", "next", List.of(), Binding.VERIFIED));
        SemanticRecord call = version.record(new Occurrence(method.id(), file.id(),
                List.of(new Occurrence.Step("statement", 0)), 0,
                new Occurrence.Reference("Counter", "next", List.of(), null)));
        SemanticRecord declaration = version.record(source.evidence(method.id(), "method", 0, 16, 27));
        SemanticRecord site = version.record(source.evidence(call.id(), "call", 0, 30, 36));
        SemanticRecord contains = version.record(Relation.structure(CONTAINS, method.id(), call.id(), call.id()),
                Basis.direct(site));
        Option option = new Option(method.id(), Verdict.ACCEPT, List.of("SIGNATURE"), List.of(declaration.id()));
        Decision decision = Decision.resolve(call.id(), JAVA_CALL, List.of("direct", List.of(0, 0)), true,
                "SIGNATURE", List.of(option), TaskBudget.defaults());
        SemanticRecord binding = version.record(decision,
                Basis.derive("java", "1", List.of(declaration, site), List.of(method, call)));
        List<SemanticRecord> inputs = new ArrayList<>(List.of(root, repo, module, file, method, call,
                declaration, site, contains, binding));
        SemanticGraph graph = SemanticGraph.build(version, inputs, TaskBudget.defaults(), () -> {});
        Relation recursion = graph.outgoing(call.id(), JAVA_CALL).getFirst();
        assertEquals(method.id(), recursion.toId());
        assertEquals(call.id(), graph.outgoing(method.id(), CONTAINS).getFirst().toId());
        assertEquals(2, graph.sources(recursion.id(workspace)).size());
        assertEquals(List.of(binding), graph.dependents(method.id(), SEMANTIC));
        assertEquals(List.of(graph.get(recursion.id(workspace))), graph.dependents(binding.id(), BASIS));
        assertThrows(IllegalArgumentException.class, () -> version.record(method.fact(),
                new Basis(List.of(), List.of(new Basis.Dependency(method, BASIS)), List.of())));
        inputs.remove(method);
        // 读取方法的语义不等于读取方法的依据，两者可以分别计算
        SemanticRecord annotated = version.record(method.fact(), new Basis(List.of(),
                List.of(new Basis.Dependency(binding, BASIS)), List.of()));
        inputs.add(annotated);
        assertDoesNotThrow(() -> SemanticGraph.build(version, inputs, TaskBudget.defaults(), () -> {}));
        // 再要求绑定依赖方法的依据，就形成了互相等待修订的非法依赖
        inputs.remove(binding);
        inputs.add(version.record(decision, Basis.derive("java", "1", List.of(declaration, site), List.of(annotated, call))));
        assertThrows(IllegalArgumentException.class, () -> SemanticGraph.build(version, inputs,
                TaskBudget.defaults(), () -> {}));
    }
}
