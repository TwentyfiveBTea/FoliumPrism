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
    void preservesAnnotationOriginsAndDoesNotExposeValuesInDiagnostics() throws Exception {
        String file = "file_" + "1".repeat(64);
        EvidenceSource source = EvidenceSource.javaSource(file, UTF_8.encode("@GetMapping(\"/items\") void get() {}"));
        JavaFacts.Declaration method = new JavaFacts.Declaration(SymbolKind.METHOD, "A", "get", List.of(),
                Binding.VERIFIED, source.location(22, 32));
        JavaFacts.Attribute attribute = new JavaFacts.Attribute("value", "/items", source.location(12, 20), List.of());
        JavaFacts.Annotation mapping = new JavaFacts.Annotation(0, "GetMapping", source.location(0, 21),
                null, List.of(attribute), 0);
        List<JavaFacts.Annotation> annotations = new ArrayList<>(List.of(mapping));
        JavaFacts facts = new JavaFacts(List.of(method), List.of(), List.of(), false, annotations);
        annotations.clear();
        assertEquals(List.of(mapping), facts.annotations());
        assertFalse(attribute.toString().contains("/items"));
        assertThrows(IllegalArgumentException.class,
                () -> new JavaFacts(List.of(), List.of(), List.of("SYNTAX_ERROR"), true, List.of(mapping)));
    }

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
