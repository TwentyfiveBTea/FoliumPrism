package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.graph.SemanticGraph;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class QueryContextTest {

    private static final String SCOPE = "a".repeat(64);
    private static final String PROFILE = "b".repeat(64);
    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord workspace = version.record(new Workspace("demo"));
    private final SemanticRecord repo = version.record(new Repository("orders", "DIRECTORY", null, null));

    private QuerySnapshot seal(List<SemanticRecord> rows, String profile, List<List<String>> gaps) {
        SemanticGraph graph = SemanticGraph.build(version, rows, TaskBudget.defaults(), () -> {});
        return QuerySnapshot.seal(graph, SCOPE, profile, gaps, () -> {});
    }

    @Test
    void closingDuringGrantLookupCannotReturnAReleasedSnapshot() {
        UUID grant = UUID.randomUUID();
        AtomicReference<QueryContext> current = new AtomicReference<>();
        QueryAccess policy = new QueryAccess(version.workspace(), () -> {
            if (current.get() != null) {
                current.get().close();
            }
            return grant;
        }, id -> true);
        QueryContext context = new QueryContext(seal(List.of(workspace), PROFILE, List.of()), policy);
        current.set(context);
        assertEquals(QueryStatus.CANCELLED, assertThrows(QueryException.class, context::snapshot).status());
    }

    @Test
    void snapshotUsesOrderedRevisionsCoverageAndProducerProfile() {
        List<SemanticRecord> rows = List.of(workspace, repo);
        QuerySnapshot snapshot = seal(rows, PROFILE, List.of());
        String digest = CanonicalJson.hash(List.of("rows", 1, rows.stream()
                .sorted(Comparator.comparing(SemanticRecord::id))
                .map(record -> List.of(record.id(), record.revision().revisionId())).toList()));
        assertEquals(CanonicalJson.hash(List.of("snapshot", 1, SCOPE, version.inputId(), PROFILE,
                Map.of("state", "COMPLETE", "gaps", List.of()), digest)), snapshot.id());
        assertEquals(snapshot.id(), seal(rows.reversed(), PROFILE, List.of()).id());
        assertNotEquals(snapshot.id(), seal(rows, "d".repeat(64), List.of()).id());
        assertNotEquals(snapshot.id(), seal(List.of(workspace), PROFILE, List.of()).id());
        assertNotEquals(snapshot.id(), seal(rows, PROFILE, List.of(List.of(repo.id(), "PARSE", "SYNTAX_ERROR"))).id());
    }

    @Test
    void closingOneReaderDoesNotCloseAnotherAndOldGrantsCannotBeReused() {
        AtomicReference<UUID> grant = new AtomicReference<>(UUID.randomUUID());
        QuerySnapshot snapshot = seal(List.of(workspace, repo), PROFILE, List.of());
        QueryAccess policy = new QueryAccess(version.workspace(), grant::get, id -> !id.equals(repo.id()));
        QueryContext first = new QueryContext(snapshot, policy);
        QueryContext second = new QueryContext(snapshot, policy);
        assertThrows(QueryException.class, () -> new QueryContext(snapshot,
                new QueryAccess(UUID.randomUUID(), grant::get, id -> true)));
        first.close();
        first.close();
        assertThrows(QueryException.class, first::snapshot);
        assertEquals(snapshot, second.snapshot());
        assertFalse(policy.visible().test(repo.id()));
        grant.set(UUID.randomUUID());
        assertEquals(QueryStatus.DENIED, assertThrows(QueryException.class, second::snapshot).status());
        grant.set(null);
        assertThrows(QueryException.class, second::check);
    }

    @Test
    void explicitQueriesCannotBypassReaderCeilings() {
        UUID grant = UUID.randomUUID();
        QueryWorkspace host = new QueryWorkspace(version.workspace(), QueryLimits.defaults().withItems(15));
        QueryAccess policy = new QueryAccess(version.workspace(), () -> grant, ignored -> true);
        try (QuerySession reader = host.open(seal(List.of(workspace, repo), PROFILE, List.of()), policy)) {
            assertDoesNotThrow(() -> reader.open());
            assertEquals(QueryStatus.RESOURCE_LIMIT, assertThrows(QueryException.class,
                    () -> reader.open(QueryLimits.defaults().withItems(16))).status());
        }
    }
}
