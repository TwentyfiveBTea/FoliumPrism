package io.foliumprism.model.symbol;

import io.foliumprism.model.symbol.Occurrence.Reference;
import io.foliumprism.model.symbol.Occurrence.Step;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OccurrenceTest {

    private static final String METHOD = "symbol_" + "1".repeat(64);
    private static final String FILE = "file_" + "2".repeat(64);
    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final List<Step> ANCHOR = List.of(new Step("RETURN", 0), new Step("CALL", 0));
    private static final Reference REF = new Reference("sample.Client", "find", List.of("long"), null);

    @Test
    void twoCallsOnOneLineHaveIndependentKeysWithoutOffsets() {
        List<Step> anchor = new ArrayList<>(ANCHOR);
        Occurrence first = new Occurrence(METHOD, FILE, anchor, 0, REF);
        anchor.clear();
        assertEquals(List.of(METHOD, "DIRECT_CALL", List.of(List.of("RETURN", 0), List.of("CALL", 0)), 0),
                first.key());
        assertEquals(first.id(WORKSPACE), new Occurrence(METHOD, FILE, ANCHOR, 0, REF).id(WORKSPACE));
        assertNotEquals(first.id(WORKSPACE), new Occurrence(METHOD, FILE, ANCHOR, 1, REF).id(WORKSPACE));
        assertNotEquals(first.id(WORKSPACE), new Occurrence(METHOD, FILE, List.of(new Step("CALL", 1)), 0, REF)
                .id(WORKSPACE));
        assertNotEquals(first.id(WORKSPACE),
                new Occurrence("symbol_" + "3".repeat(64), FILE, ANCHOR, 0, REF).id(WORKSPACE));
    }

    @Test
    void incompleteReferenceRetainsArgumentPositionAndReason() {
        List<String> arguments = new ArrayList<>(List.of("?", "long"));
        Reference unresolved = new Reference("?", "find", arguments, "MISSING_TYPE");
        Occurrence occurrence = new Occurrence(METHOD, FILE, ANCHOR, 0, unresolved);
        arguments.clear();
        assertEquals(List.of("?", "long"), occurrence.reference().parameterTypes());
        assertEquals("MISSING_TYPE", occurrence.reference().unknownReason());
        assertEquals(new Occurrence(METHOD, FILE, ANCHOR, 0, REF).id(WORKSPACE), occurrence.id(WORKSPACE));
        assertNotEquals(new Occurrence(METHOD, FILE, ANCHOR, 0, REF).data(), occurrence.data());
    }

    @Test
    void structuralAnchorsAndReferencesCannotCarrySourceFragments() {
        assertThrows(IllegalArgumentException.class, () -> new Step("client.find(id)", 1));
        assertThrows(IllegalArgumentException.class, () -> new Step("CALL", -1));
        assertThrows(IllegalArgumentException.class, () -> new Occurrence(METHOD, FILE, ANCHOR, -1, REF));
        assertThrows(IllegalArgumentException.class, () -> new Occurrence(METHOD, FILE, List.of(), 0, REF));
        assertThrows(IllegalArgumentException.class, () -> new Reference("?", "find", List.of("?"), null));
        assertThrows(IllegalArgumentException.class, () -> new Reference("sample.Client", "find(id)", List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> new Reference("?", "find", List.of(), "bad statement()"));
    }
}
