package io.foliumprism.worker.protocol;

import io.foliumprism.worker.protocol.CapabilityRegistry.Capability;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityRegistryTest {

    @Test
    void negotiatesOnlyExplicitBuiltInVersions() {
        CapabilityRegistry registry = CapabilityRegistry.BUILTIN;
        assertEquals(Set.of(), registry.select(List.of()).keySet());
        assertEquals(Set.of("CONFIG", "JAVA", "OPEN_FEIGN", "SPRING_MVC"), registry.select(List.of(
                List.of("CONFIG", 1), List.of("JAVA", 1), List.of("OPEN_FEIGN", 1), List.of("SPRING_MVC", 1))).keySet());
        for (List<?> pair : List.of(List.of("INPUT", 1), List.of("PLUGIN", 1), List.of("JAVA", 2),
                List.of("JAVA", 0), List.of("JAVA", "1"), List.of("JAVA", 1, 1), List.of("JAVA"))) {
            assertThrows(IllegalArgumentException.class, () -> registry.select(List.of(pair)));
        }
    }

    @Test
    void requiresCanonicalOrderAndExplicitDependencies() {
        CapabilityRegistry registry = CapabilityRegistry.BUILTIN;
        List<?> java = List.of("JAVA", 1);
        for (List<?> pairs : List.of(List.of(java, java), List.of(java, List.of("CONFIG", 1)),
                List.of(List.of("OPEN_FEIGN", 1)), List.of(List.of("CONFIG", 1), List.of("SPRING_MVC", 1)))) {
            assertThrows(IllegalArgumentException.class, () -> registry.select(pairs));
        }
    }

    @Test
    void rejectsConflictingOrUnsatisfiableRegistrations() {
        Capability base = capability("BASE", Map.of());
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(base, base));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(capability("INPUT", Map.of())));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(capability("EXT", Map.of("BASE", 1))));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(base, capability("EXT", Map.of("BASE", 2))));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(
                capability("BASE", Map.of("EXT", 1)), capability("EXT", Map.of("BASE", 1))));
    }

    @Test
    void rejectsContractsOutsideTheWireVocabulary() {
        Extractor extractor = capability("BASE", Map.of()).extractor();
        assertThrows(IllegalArgumentException.class, () -> capability("X".repeat(65), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Capability("BASE", 1, Map.of(), Set.of("UNKNOWN"),
                Set.of("SIZE"), Set.of(), extractor));
        assertThrows(IllegalArgumentException.class, () -> new Capability("BASE", 1, Map.of(), Set.of("JAVA"),
                Set.of("not a code"), Set.of(), extractor));
    }

    private static Capability capability(String id, Map<String, Integer> dependencies) {
        return new Capability(id, 1, dependencies, Set.of("JAVA"), Set.of("DETAIL"), Set.of(),
                (kind, files, enabled, check) -> (file, output) -> output.send("FACT", id, "DETAIL", Map.of()));
    }
}
