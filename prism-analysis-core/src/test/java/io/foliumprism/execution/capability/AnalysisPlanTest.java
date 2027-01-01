package io.foliumprism.execution.capability;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisPlanTest {

    @Test
    void allSubsetsReduceToTenIndependentAndDeterministicPlans() {
        List<String> names = List.of("SPRING_MVC", "CONFIG", "OPEN_FEIGN", "JAVA");
        Set<Set<String>> combinations = new HashSet<>();
        for (int mask = 0; mask < 16; mask++) {
            List<String> ids = new ArrayList<>();
            for (int bit = 0; bit < names.size(); bit++) {
                if ((mask & 1 << bit) != 0) {
                    ids.add(names.get(bit));
                }
            }
            AnalysisPlan plan = AnalysisPlan.request(ids);
            Set<String> expected = new HashSet<>(ids);
            if (ids.contains("SPRING_MVC") || ids.contains("OPEN_FEIGN")) {
                expected.add("JAVA");
            }
            assertEquals(Set.copyOf(ids), plan.requested());
            assertEquals(expected, plan.enabled());
            assertEquals(plan.versions(), AnalysisPlan.request(ids.reversed()).versions());
            assertEquals(expected.stream().sorted().map(name -> List.of(name, 1)).toList(), plan.versions());
            combinations.add(plan.enabled());
        }
        assertEquals(10, combinations.size());
        assertEquals(Set.of("JAVA"), AnalysisPlan.request(List.of("JAVA", "JAVA")).enabled());
        assertThrows(IllegalArgumentException.class, () -> AnalysisPlan.request(Set.of("UNKNOWN")));
    }

    @Test
    void validatesTheWholeDependencyGraphAndAllowsOnlyRegisteredFacts() {
        Capability java = CapabilityRegistry.BUILTIN.get("JAVA");
        Capability extra = framework("SAMPLE", "JAVA", 1);
        Capability second = framework("SECOND", "SAMPLE", 1);
        CapabilityRegistry registry = new CapabilityRegistry(List.of(second, extra, java));
        AnalysisPlan plan = registry.resolve(Set.of("SECOND"));
        assertEquals(List.of("JAVA", "SAMPLE", "SECOND"), List.copyOf(plan.enabled()));
        assertTrue(plan.permits("SAMPLE", "JAVA", "MARK"));
        assertFalse(plan.permits("SAMPLE", "YAML", "MARK"));
        assertFalse(plan.permits("JAVA", "JAVA", "MARK"));
        assertFalse(plan.permits("CONFIG", "JAVA", "CONFIG_FIELD"));
        assertThrows(UnsupportedOperationException.class, () -> plan.enabled().clear());
        assertThrows(IllegalArgumentException.class, () -> new CapabilityRegistry(List.of(java, second)));
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityRegistry(List.of(java, framework("SAMPLE", "JAVA", 2))));
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityRegistry(List.of(second, framework("SAMPLE", "SECOND", 1))));
    }

    private Capability framework(String id, String dependency, int version) {
        return new Capability(id, 1, Map.of(dependency, version), Set.of("JAVA"), Set.of("MARK"));
    }
}
