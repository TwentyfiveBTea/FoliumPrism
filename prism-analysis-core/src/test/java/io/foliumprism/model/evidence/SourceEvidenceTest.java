package io.foliumprism.model.evidence;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.SourceText;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SourceEvidenceTest {

    private static final String FILE = "file_" + "a".repeat(64);
    private static final String OWNER = "occurrence_" + "b".repeat(64);

    @Test
    void coordinatesAreBoundToOriginalUtf8AndIndependentOfBufferMutation() throws WorkspaceException {
        ByteBuffer bytes = UTF_8.encode("\uFEFF中文🧭\r\nclient.find(id)");
        EvidenceSource source = EvidenceSource.javaSource(FILE, bytes);
        bytes.put(0, (byte) 'x');
        SourceEvidence evidence = source.evidence(OWNER, "DIRECT_CALL", 0, 7, 22);
        assertEquals(0, bytes.position());
        assertEquals(List.of(OWNER, "DIRECT_CALL", 0), evidence.key());
        assertEquals(FILE, evidence.fileId());
        assertEquals(source.fingerprint().digest(), evidence.fingerprint());
        assertEquals(new SourceText.Range(7, 22, 2, 2), evidence.range());
        assertEquals(7, evidence.location().get("start_utf16"));
        assertEquals(22, evidence.location().get("end_utf16"));
        assertFalse(evidence.data().containsKey("fingerprint"));
    }

    @Test
    void configurationRequiresApprovedFieldAndNeverCarriesRawBytes() throws WorkspaceException {
        ByteBuffer bytes = UTF_8.encode("spring.application.name=products\r\npassword=synthetic_value");
        Field name = new Field("spring.application.name", 0, ProjectionState.KNOWN, "products", 0, 32);
        EvidenceSource source = EvidenceSource.configuration(FILE, bytes, List.of(name));
        SourceEvidence evidence = source.evidence(OWNER, "CONFIG", 0, 0, 32);
        assertEquals(EvidenceOrigin.CONFIG, evidence.origin());
        assertEquals("3a4f5ebff942c481bcc87b8dcff7379bb32e4cb4cc2f9415ea5ca8ef2edced49", evidence.fingerprint());
        assertThrows(WorkspaceException.class, () -> source.evidence(OWNER, "CONFIG", 0, 0, 31));
        assertThrows(WorkspaceException.class, () -> source.evidence(OWNER, "CONFIG", 0, 34, 57));
        assertThrows(WorkspaceException.class, () -> EvidenceSource.configuration(FILE, bytes, List.of(
                new Field("password", 0, ProjectionState.KNOWN, "synthetic_value", 34, 57))));
        assertFalse(evidence.location().toString().contains("products"));
        assertFalse(evidence.data().toString().contains("synthetic"));
    }

    @Test
    void manualBindingNeverClaimsAFileOrLineAndRejectsFreeText() {
        String revision = "a".repeat(64);
        SourceEvidence binding = SourceEvidence.manual(OWNER, "BINDING", 0, "products", "catalog", revision);
        assertEquals(EvidenceOrigin.MANUAL, binding.origin());
        assertNull(binding.fileId());
        assertNull(binding.range());
        assertNull(binding.fingerprint());
        assertEquals(revision, binding.location().get("revision"));
        assertEquals("catalog", binding.location().get("service_name"));
        assertThrows(IllegalArgumentException.class, () ->
                SourceEvidence.manual(OWNER, "BINDING", 0, "/src/products", "catalog", revision));
        assertThrows(IllegalArgumentException.class, () ->
                SourceEvidence.manual(OWNER, "BINDING", 0, "products", "password=synthetic", revision));
        assertThrows(IllegalArgumentException.class, () ->
                SourceEvidence.manual(OWNER, "BINDING", 0, "products", "catalog", "invalid"));
    }

    @Test
    void rejectsInvalidOffsetsMalformedEncodingAndOversizedInput() throws WorkspaceException {
        EvidenceSource source = EvidenceSource.javaSource(FILE, UTF_8.encode("ab🧭\r\nz"));
        for (int boundary : new int[]{-1, 3, 5, 8}) {
            assertThrows(WorkspaceException.class, () -> source.evidence(OWNER, "CALL", 0, 0, boundary));
            assertThrows(WorkspaceException.class, () -> source.evidence(OWNER, "CALL", 0, boundary, 7));
        }
        assertThrows(WorkspaceException.class, () -> source.evidence(OWNER, "CALL", 0, 2, 2));
        assertThrows(WorkspaceException.class, () -> EvidenceSource.javaSource(FILE, ByteBuffer.wrap(new byte[]{-1})));
        assertThrows(WorkspaceException.class, () -> EvidenceSource.javaSource(FILE, ByteBuffer.allocate(2_097_153)));
        assertThrows(WorkspaceException.class, () ->
                EvidenceSource.configuration(FILE, ByteBuffer.allocate(262_145), List.of()));
        assertThrows(IllegalArgumentException.class, () -> source.evidence(OWNER, "CALL", -1, 0, 2));
        assertThrows(IllegalArgumentException.class, () -> source.evidence(OWNER, "/tmp/file", 0, 0, 2));
    }

    @Test
    void locatesUnorderedRangesAcrossManyDifferentLineEndings() throws WorkspaceException {
        String unit = "中".repeat(255) + "\r\n" + "😀".repeat(128) + "\n正文\r";
        EvidenceSource source = EvidenceSource.javaSource(FILE, UTF_8.encode(unit.repeat(512)));
        for (int i = 511; i >= 0; i--) {
            int start = i * unit.length() + 255;
            int end = (i + 1) * unit.length();
            SourceText.Range range = source.evidence(OWNER, "CALL", i, start, end).range();
            assertEquals(i * 3 + 1, range.startLine());
            assertEquals(i * 3 + 4, range.endLine());
        }
    }

    @Test
    void relocationChangesCoordinatesAndFingerprintButPreservesLogicalEvidenceKey() throws WorkspaceException {
        SourceEvidence original = EvidenceSource.javaSource(FILE, UTF_8.encode("client.find(id)"))
                .evidence(OWNER, "CALL", 0, 0, 15);
        SourceEvidence moved = EvidenceSource.javaSource(FILE, UTF_8.encode("\r\nclient.find(id)"))
                .evidence(OWNER, "CALL", 0, 2, 17);
        assertEquals(original.key(), moved.key());
        assertEquals(original.data(), moved.data());
        assertNotEquals(original.fingerprint(), moved.fingerprint());
        assertEquals(2, moved.range().startLine());
    }

    @Test
    void locatesAllTwelveE01EvidenceRangesOnTheirOriginalFiles() throws IOException {
        UUID workspace = UUID.fromString("00000000-0000-4000-8000-000000000001");
        Map<String, String> roots = Map.of("orders", "Order Service", "products", "Product Service");
        Map<String, EvidenceSource> sources = new HashMap<>();
        Map<String, String> originals = new HashMap<>();
        try (BufferedReader rows = new BufferedReader(new InputStreamReader(resource("expected/evidence.jsonl"), UTF_8))) {
            int count = 0;
            for (String line : rows.lines().toList()) {
                Map<?, ?> row = (Map<?, ?>) CanonicalJson.parse(line.getBytes(UTF_8));
                String repo = (String) row.get("repo_key");
                String path = (String) row.get("path");
                String fileId = StableIds.file(workspace, StableIds.repository(workspace, repo), path);
                if (!sources.containsKey(fileId)) {
                    try (InputStream input = resource("input/" + roots.get(repo) + "/" + path)) {
                        byte[] bytes = input.readAllBytes();
                        ByteBuffer buffer = ByteBuffer.wrap(bytes);
                        originals.put(fileId, new String(bytes, UTF_8));
                        sources.put(fileId, path.endsWith(".java") ? EvidenceSource.javaSource(fileId, buffer)
                                : EvidenceSource.configuration(fileId, buffer, List.of(new Field(
                                "spring.application.name", 0, ProjectionState.KNOWN, "products", 0, 32))));
                    }
                }
                SourceEvidence evidence = sources.get(fileId).evidence(fileId, (String) row.get("id"), 0,
                        (int) row.get("start_utf16"), (int) row.get("end_utf16"));
                SourceText.Range span = evidence.range();
                assertEquals(row.get("line"), span.startLine());
                assertEquals(row.get("line"), span.endLine());
                assertEquals(fileId, evidence.fileId());
                assertEquals(row.get("text"), originals.get(fileId).substring(span.startUtf16(), span.endUtf16()));
                count++;
            }
            assertEquals(12, count);
            assertEquals(5, sources.size());
        }
    }

    private InputStream resource(String name) {
        return Objects.requireNonNull(getClass().getResourceAsStream("/corpus/e01-mini-v1/" + name));
    }
}
