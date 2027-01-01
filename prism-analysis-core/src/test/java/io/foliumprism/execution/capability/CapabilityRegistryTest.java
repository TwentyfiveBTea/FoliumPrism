package io.foliumprism.execution.capability;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityRegistryTest {

    @Test
    void builtinsDescribeOnlyTheirOwnInputsAndFacts() {
        CapabilityRegistry registry = CapabilityRegistry.BUILTIN;
        assertEquals(Set.of("CONFIG", "JAVA", "OPEN_FEIGN", "SPRING_MVC"), registry.ids());
        assertEquals(Set.of("YAML", "PROPERTIES"), registry.get("CONFIG").inputs());
        assertTrue(registry.get("JAVA").facts().contains("JAVA_DECLARATION"));
        for (String framework : List.of("OPEN_FEIGN", "SPRING_MVC")) {
            assertEquals(Map.of("JAVA", 1), registry.get(framework).dependencies());
            assertEquals(Set.of("MVC_ANNOTATION"), registry.get(framework).facts());
            assertEquals(Set.of("JAVA"), registry.get(framework).inputs());
        }
        assertThrows(IllegalArgumentException.class, () -> registry.get("UNKNOWN"));
        assertThrows(UnsupportedOperationException.class, () -> registry.ids().clear());
    }

    @Test
    void rejectsDuplicateOrInvalidContracts() {
        Capability sample = new Capability("SAMPLE", 1, Map.of(), Set.of("JAVA"), Set.of("MARK"));
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(List.of(sample, sample)));
        for (String invalid : List.of("INPUT", "bad", "A B", "")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Capability(invalid, 1, Map.of(), Set.of("JAVA"), Set.of("MARK")));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("SAMPLE", 0, Map.of(), Set.of("JAVA"), Set.of("MARK")));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("SAMPLE", 1, Map.of(), Set.of("JS"), Set.of("MARK")));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("SAMPLE", 1, Map.of(), Set.of("JAVA"), Set.of("")));
    }
}
