package io.foliumprism.query.evidence;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.foliumprism.model.evidence.enums.SnippetStatus.RESTRICTED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceReaderTest {

    private static final String OWNER = "occurrence_" + "b".repeat(64);
    private static final String FILE = "file_" + "a".repeat(64);
    private final UUID workspace = UUID.randomUUID();
    private final TaskReceipt receipt = new TaskReceipt(UUID.randomUUID(), null,
            new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults()), TaskState.SUCCEEDED,
            null, null, null, null, null, null, List.of(), Map.of(), false, false, null, null, null, List.of());

    @Test
    void detachedSummaryCannotBeElevatedByAnExplicitRequest() throws WorkspaceException {
        SourceEvidence call = EvidenceSource.javaSource(FILE, UTF_8.encode("client.find(id)"))
                .evidence(OWNER, "call", 0, 0, 15);
        EvidenceReader reader = EvidenceReader.summaryOnly();
        EvidenceReader.Result summary = reader.read(call, null, receipt, false, () -> true);
        assertEquals(Map.of("id", call.id(workspace), "origin", "SOURCE", "owner_id", OWNER,
                "role", "call", "ordinal", 0), summary.data());
        assertNull(summary.snippetStatus());
        EvidenceReader.Result denied = reader.read(call, null, receipt, true, () -> true);
        assertEquals(RESTRICTED, denied.snippetStatus());
        assertEquals("RESTRICTED", denied.data().get("snippet_status"));
        assertEquals(call.id(workspace), denied.data().get("id"));
        assertFalse(denied.data().containsKey("snippet"));
        assertFalse(denied.data().containsKey("location"));
        assertEquals(denied, reader.detached(call, workspace, true, () -> true));
    }

    @Test
    void locationAndSummaryAreRecheckedBeforeDelivery() throws WorkspaceException {
        SourceEvidence call = EvidenceSource.javaSource(FILE, UTF_8.encode("client.find(id)"))
                .evidence(OWNER, "call", 0, 0, 15);
        EvidenceReader located = EvidenceReader.withLocations(ignored -> true);
        EvidenceReader.Result result = located.read(call, null, receipt, true, () -> true);
        assertEquals(call.location(), result.data().get("location"));
        assertEquals(RESTRICTED, result.snippetStatus());
        AtomicBoolean grant = new AtomicBoolean(true);
        EvidenceReader changing = EvidenceReader.withLocations(ignored -> grant.getAndSet(false));
        assertFalse(changing.read(call, null, receipt, false, () -> true).data().containsKey("location"));
        grant.set(true);
        assertTrue(changing.read(call, null, receipt, false, grant::get).data().isEmpty());

        SourceEvidence binding = SourceEvidence.manual(OWNER, "apiKey", 0, "orders",
                "token-private-value", "0".repeat(64));
        Map<String, Object> hidden = located.read(binding, null, receipt, true, () -> true).data();
        assertEquals("MANUAL", hidden.get("origin"));
        assertFalse(hidden.containsKey("location"));
        assertFalse(hidden.containsKey("role"));
        assertFalse(hidden.containsKey("snippet"));
    }
}
