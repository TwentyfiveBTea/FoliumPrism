package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.*;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.query.QueryControl;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.model.enums.RelationKind.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 用虚构的固定文件和可校验的直接证据生成业务关系
 */
final class TraceFacts implements QueryControl {

    private static final String TEXT = "class Client { void load() { find(); find(); } void find() { load(); } "
            + "void find(long id) {} }";
    static final List<Integer> SLOT = List.of(0, 0);
    final ModelVersion version = new ModelVersion(UUID.randomUUID(), "1".repeat(64));
    final List<SemanticRecord> inputs = new ArrayList<>();
    final SemanticRecord repo = add(new Repository("demo", "DIRECTORY", null, null));
    final SemanticRecord module = add(new SourceModule(repo.id(), "app", List.of("src")));
    final SemanticRecord file;
    private final EvidenceSource source;
    int visited;
    Set<String> hidden = Set.of();

    TraceFacts() throws WorkspaceException {
        add(new Workspace("demo"));
        String path = "src/Client.java";
        source = EvidenceSource.javaSource(StableIds.file(version.workspace(), repo.id(), path),
                UTF_8.encode(TEXT));
        file = add(new SourceFile(repo.id(), module.id(), path, source.fingerprint()));
    }

    SemanticRecord add(Fact fact) {
        return add(fact, Basis.empty());
    }

    SemanticRecord add(Fact fact, Basis basis) {
        SemanticRecord record = version.record(fact, basis);
        inputs.add(record);
        return record;
    }

    SemanticRecord method(String name, String... parameters) {
        return add(new Symbol(module.id(), file.id(), SymbolKind.METHOD, "Client", name,
                List.of(parameters), Binding.VERIFIED));
    }

    SemanticRecord evidence(SemanticRecord owner, String fragment) throws WorkspaceException {
        int start = TEXT.indexOf(fragment);
        return add(source.evidence(owner.id(), "source", 0, start, start + fragment.length()));
    }

    record CallSite(SemanticRecord point, SemanticRecord source, SemanticRecord contains) {}

    CallSite site(SemanticRecord caller, int index, Occurrence.Reference reference) throws WorkspaceException {
        SemanticRecord point = add(new Occurrence(caller.id(), file.id(), List.of(new Occurrence.Step("statement", index)),
                0, reference));
        String expression = reference.name() + "()";
        int start = TEXT.indexOf(expression + ";");
        if (index == 1) {
            start = TEXT.indexOf(expression + ";", start + 1);
        }
        SemanticRecord location = add(source.evidence(point.id(), "source", 0, start, start + expression.length()));
        SemanticRecord contains = add(Relation.structure(CONTAINS, caller.id(), point.id(), point.id()),
                Basis.direct(location));
        return new CallSite(point, location, contains);
    }

    SemanticRecord call(SemanticRecord caller, int index, SemanticRecord callee) throws WorkspaceException {
        Symbol target = (Symbol) callee.fact();
        CallSite call = site(caller, index, new Occurrence.Reference(target.owner(), target.name(), target.signature(), null));
        SemanticRecord declaration = evidence(callee, "void " + target.name() + "()");
        decide(call.point(), JAVA_CALL, "SIGNATURE", List.of(new Option(callee.id(), Verdict.ACCEPT,
                List.of("SIGNATURE"), List.of(declaration.id()))), List.of(call.source(), declaration),
                List.of(call.point(), callee));
        return call.point();
    }

    SemanticRecord decide(SemanticRecord subject, RelationKind kind, String reason, List<Option> options,
                          List<SemanticRecord> sources, List<SemanticRecord> inputs) {
        return add(Decision.resolve(subject.id(), kind, List.of("direct", SLOT), true, reason, options,
                TaskBudget.defaults()), Basis.derive("test", "1", sources, inputs));
    }

    SemanticGraph graph() {
        return SemanticGraph.build(version, inputs, TaskBudget.defaults(), () -> {});
    }

    List<Map<String, Object>> trace(SemanticRecord start, boolean reverse, int depth) {
        return trace(new TraceQuery(start.id(), reverse, depth, Set.of(), Set.of()));
    }

    List<Map<String, Object>> trace(TraceQuery query) {
        GraphTrace trace = new GraphTrace(graph(), query);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row;
        while ((row = trace.next(this)) != null) {
            rows.add(row);
        }
        return rows;
    }

    @Override
    public void check() {}

    @Override
    public void visitEdge() {
        visited++;
    }

    @Override
    public boolean visible(String id) {
        return !hidden.contains(id);
    }
}
