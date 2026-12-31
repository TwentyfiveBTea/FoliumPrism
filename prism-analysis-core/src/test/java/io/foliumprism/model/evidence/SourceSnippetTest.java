package io.foliumprism.model.evidence;

import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.model.evidence.enums.SnippetStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SourceSnippetTest {

    private static final String FILE = "file_" + "a".repeat(64);
    private static final String OWNER = "occurrence_" + "b".repeat(64);
    private static final String CALL = "client.find(id)";

    private SourceEvidence call(String source, String selected) throws WorkspaceException {
        int start = source.indexOf(selected);
        return EvidenceSource.javaSource(FILE, UTF_8.encode(source))
                .evidence(OWNER, "DIRECT_CALL", 0, start, start + selected.length());
    }

    @Test
    void exactSourceAndCurrentPermissionAreBothRequired() throws WorkspaceException {
        String source = "// 仅用于测试 🧭\r\n" + CALL + "; " + CALL + ";";
        ByteBuffer bytes = UTF_8.encode(source);
        SourceEvidence evidence = call(source, CALL);
        assertEquals(RESTRICTED, SourceSnippet.read(evidence, FILE, bytes, ignored -> false).status());
        assertEquals(RESTRICTED, SourceSnippet.read(evidence, FILE, bytes, null).status());
        AtomicInteger checks = new AtomicInteger();
        SourceSnippet revoked = SourceSnippet.read(evidence, FILE, bytes, ignored -> checks.incrementAndGet() == 1);
        assertEquals(RESTRICTED, revoked.status());
        assertNull(revoked.text());
        assertEquals(UNAVAILABLE, SourceSnippet.read(evidence, FILE, null, ignored -> true).status());
        assertEquals(MISMATCH, SourceSnippet.read(evidence, "file_" + "c".repeat(64), bytes, ignored -> true).status());
        SourceSnippet changed = SourceSnippet.read(evidence, FILE, UTF_8.encode(source + " "), ignored -> true);
        assertEquals(MISMATCH, changed.status());
        assertNull(changed.text());
        SourceSnippet result = SourceSnippet.read(evidence, FILE, bytes, ignored -> true);
        assertEquals(AVAILABLE, result.status());
        assertEquals(CALL, result.text());
        assertFalse(result.toString().contains(CALL));
        assertEquals(0, bytes.position());
    }

    @Test
    void projectionAndManualBindingsCannotReturnSnippets() throws WorkspaceException {
        ByteBuffer bytes = UTF_8.encode("spring.application.name=products");
        Field field = new Field("spring.application.name", 0, ProjectionState.KNOWN, "products", 0, 32);
        SourceEvidence config = EvidenceSource.configuration(FILE, bytes, List.of(field))
                .evidence(OWNER, "CONFIG", 0, 0, 32);
        SourceEvidence manual = SourceEvidence.manual(OWNER, "BINDING", 0, "products", "catalog", "b".repeat(64));
        for (SourceEvidence evidence : List.of(config, manual)) {
            SourceSnippet result = SourceSnippet.read(evidence, FILE, bytes, ignored -> true);
            assertEquals(RESTRICTED, result.status());
            assertNull(result.text());
        }
    }

    @Test
    void refusesCommentsConstantsSensitiveValuesAndSubrangesOfLiterals() throws WorkspaceException {
        for (String source : List.of("// " + CALL, "/*\n" + CALL + "\n*/", "password = " + CALL,
                "String constant = \"" + CALL + "\";", "String data = \"\"\"\n" + CALL + "\n\"\"\";")) {
            SourceSnippet result = SourceSnippet.read(call(source, CALL), FILE, UTF_8.encode(source), ignored -> true);
            assertEquals(RESTRICTED, result.status());
            assertNull(result.text());
        }
        for (String source : List.of("client.find(token)", "client.find(\"synthetic\")", "client.read(/home/private)")) {
            SourceSnippet result = SourceSnippet.read(call(source, source), FILE, UTF_8.encode(source), ignored -> true);
            assertEquals(RESTRICTED, result.status());
            assertNull(result.text());
        }
    }

    @Test
    void commentDelimitersCannotOverlapOrEscapeTheirLexicalContext() throws WorkspaceException {
        for (String prefix : List.of("/*/\n", "/*/\n/*\n", "String end = \"*/\";\n/*/\n", "// */\n/*/\n",
                "\\u002f\\u002a\n", "String unfinished = \"\n")) {
            String source = prefix + CALL + "\n*/";
            SourceSnippet result = SourceSnippet.read(call(source, CALL), FILE, UTF_8.encode(source), ignored -> true);
            assertEquals(RESTRICTED, result.status(), prefix);
            assertNull(result.text());
        }
    }

    @Test
    void markersInPriorCommentsAndLiteralsLeaveBothCallsIndividuallyVisible() throws WorkspaceException {
        String prefix = "String a = \"\\\"/*\";\nchar b = '\\'';\n/* // */\n/*/\n/*/\n// /*\r\n";
        String source = prefix + "String marker = \"/*\"; " + CALL + "; " + CALL + ";";
        EvidenceSource document = EvidenceSource.javaSource(FILE, UTF_8.encode(source));
        for (int start : List.of(source.indexOf(CALL), source.lastIndexOf(CALL))) {
            SourceEvidence evidence = document.evidence(OWNER, "DIRECT_CALL", 0, start, start + CALL.length());
            SourceSnippet result = SourceSnippet.read(evidence, FILE, UTF_8.encode(source), ignored -> true);
            assertEquals(AVAILABLE, result.status());
            assertEquals(CALL, result.text());
        }
    }

    @Test
    void refusesLiteralAndKeywordTokensInEveryIdentifierSlot() throws WorkspaceException {
        for (String source : List.of("client.find(true)", "client.find(id, false)", "client.find(null)",
                "this.find(id)", "client.class(id)", "client.find(int)", "client.find(_)")) {
            SourceSnippet result = SourceSnippet.read(call(source, source), FILE, UTF_8.encode(source), ignored -> true);
            assertEquals(RESTRICTED, result.status(), source);
            assertNull(result.text());
        }
        String identifiers = "client.classify(nullable, trueValue)";
        SourceSnippet allowed = SourceSnippet.read(call(identifiers, identifiers), FILE, UTF_8.encode(identifiers),
                ignored -> true);
        assertEquals(identifiers, allowed.text());
    }

    @Test
    void boundsByUtf8BytesAndLogicalLinesWithoutBreakingCharacters() throws WorkspaceException {
        String prefix = "client.find(" + "a".repeat(4083);
        String exact = prefix + ")";
        SourceSnippet full = SourceSnippet.read(call(exact, exact), FILE, UTF_8.encode(exact), ignored -> true);
        assertEquals(AVAILABLE, full.status());
        assertEquals(4096, full.text().getBytes(UTF_8).length);
        String longValue = prefix + "汉字)";
        SourceSnippet bytes = SourceSnippet.read(call(longValue, longValue), FILE, UTF_8.encode(longValue), ignored -> true);
        assertEquals(TRUNCATED, bytes.status());
        assertEquals(prefix, bytes.text());

        String astralValue = prefix + "𐐀)";
        SourceSnippet astral = SourceSnippet.read(call(astralValue, astralValue), FILE, UTF_8.encode(astralValue),
                ignored -> true);
        assertEquals(TRUNCATED, astral.status());
        assertEquals(prefix, astral.text());

        String lines = "client.find(" + "id,\r\n".repeat(20) + "last)";
        SourceSnippet rows = SourceSnippet.read(call(lines, lines), FILE, UTF_8.encode(lines), ignored -> true);
        assertEquals(TRUNCATED, rows.status());
        assertEquals("client.find(" + "id,\r\n".repeat(19) + "id,", rows.text());
    }
}
