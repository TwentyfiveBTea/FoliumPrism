package io.foliumprism.workspace.input;

import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JavaFactsTest {

    @Test
    void freezesCheckedJavaRangesWithoutKeepingSourceText() throws WorkspaceException {
        String file = "file_" + "a".repeat(64);
        EvidenceSource source = EvidenceSource.javaSource(file, UTF_8.encode("\r\nclass Sample{}"));
        assertThrows(WorkspaceException.class, () -> source.location(1, 14));
        List<JavaFacts.Declaration> declarations = new ArrayList<>();
        declarations.add(new JavaFacts.Declaration(SymbolKind.TYPE, "example", "Sample", List.of(), Binding.VERIFIED,
                source.location(8, 14)));
        JavaFacts facts = new JavaFacts(declarations, List.of(), List.of(), false);
        declarations.clear();
        SourceEvidence evidence = facts.declarations().getFirst().location()
                .evidence("symbol_" + "1".repeat(64), "DECLARATION", 0);
        assertEquals(file, evidence.fileId());
        assertEquals(source.fingerprint().digest(), evidence.fingerprint());
        assertEquals(new SourceText.Range(8, 14, 2, 2), evidence.range());
        assertThrows(UnsupportedOperationException.class, () -> facts.declarations().clear());
        assertFalse(facts.toString().contains("Sample"));
        assertThrows(IllegalArgumentException.class, () ->
                new JavaFacts(facts.declarations(), List.of(), List.of("SYNTAX_ERROR"), true));
    }
}
