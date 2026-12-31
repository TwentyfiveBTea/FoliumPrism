package io.foliumprism.model;

import io.foliumprism.model.evidence.SourceEvidence;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BasisTest {

    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord repo = version.record(new Repository("demo", "DIRECTORY", null, null));

    @Test
    void changesOnlyBasisForAnUpdatedRuleOrSourceSelection() {
        SemanticRecord source = manual("1");
        SemanticRecord original = derived("1", source);
        for (SemanticRecord changed : List.of(derived("2", source), derived("1", manual("2")))) {
            assertEquals(original.id(), changed.id());
            assertEquals(original.revision().semanticHash(), changed.revision().semanticHash());
            assertNotEquals(original.revision().basisHash(), changed.revision().basisHash());
        }
        assertThrows(IllegalArgumentException.class, () -> Basis.direct(repo));
        assertThrows(IllegalArgumentException.class, () -> version.record(new Workspace("demo"),
                new Basis(List.of(source.id()), List.of(), List.of())));
    }

    private SemanticRecord manual(String marker) {
        return version.record(SourceEvidence.manual(repo.id(), "binding", 0, "demo", "orders", marker.repeat(64)));
    }

    private SemanticRecord derived(String ruleVersion, SemanticRecord source) {
        return version.record(new Service(repo.id(), "orders", List.of("module"), List.of("orders"), "local"),
                Basis.derive("service", ruleVersion, List.of(source), List.of(repo)));
    }
}
