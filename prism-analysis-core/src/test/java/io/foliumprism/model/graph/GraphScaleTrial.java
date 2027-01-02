package io.foliumprism.model.graph;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.model.*;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.identity.StableIds.file;
import static io.foliumprism.model.enums.RelationKind.CONTAINS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 手工事实压力语料，独立执行以免将高内存峰值带入每次增量验证
 */
class GraphScaleTrial {

    @Test
    void acceptsExtraRowsAndEdgesWithAnExplicitGrant() throws Exception {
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
        SemanticRecord declaration = version.record(source.evidence(method.id(), "method", 0, 16, 27));
        TaskBudget grant = TaskBudget.authorized(Map.of(RECORDS, 300_001L, RELATIONS, 100_001L));
        SemanticGraph graph = SemanticGraph.assemble(version, add -> {
            List.of(root, repo, module, file, method, declaration).forEach(add);
            for (int i = 0; i < 100_001; i++) {
                SemanticRecord call = version.record(new Occurrence(method.id(), file.id(),
                        List.of(new Occurrence.Step("statement", i)), 0,
                        new Occurrence.Reference("Counter", "next", List.of(), null)));
                add.accept(call);
                add.accept(version.record(Relation.structure(CONTAINS, method.id(), call.id(), call.id()),
                        Basis.direct(declaration)));
            }
            for (int i = 0; i < 99_993; i++) {
                add.accept(version.record(new Repository("repo" + i, "DIRECTORY", null, null)));
            }
        }, grant, () -> {}, bytes -> true);
        assertEquals(300_001, graph.usage().records());
        assertEquals(100_001, graph.usage().relations());
        assertEquals(100_001, graph.outgoing(method.id(), CONTAINS).size());
        System.out.println(graph.usage());
    }
}
