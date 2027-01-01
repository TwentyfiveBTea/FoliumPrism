package io.foliumprism.execution.protocol;

import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.protocol.enums.WorkerCapability;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class PrismLinkTest {

    private final AnalysisPlan plan = AnalysisPlan.request(Set.of("OPEN_FEIGN"));

    @Test
    void legacyAdaptersKeepExactlyFiveFrozenScopes() {
        Map<String, Set<String>> expected = Map.of(
                "VERIFY_INPUT", Set.of(), "CONFIG_V1", Set.of("CONFIG"),
                "PROJECT_V1", Set.of("CONFIG", "JAVA"), "MVC_V1", Set.of("CONFIG", "JAVA", "SPRING_MVC"),
                "FEIGN_V1", Set.of("CONFIG", "JAVA", "SPRING_MVC", "OPEN_FEIGN"));
        assertEquals(expected.size(), WorkerCapability.values().length);
        for (WorkerCapability entry : WorkerCapability.values()) {
            assertEquals(expected.get(entry.name()), entry.plan().enabled());
            assertThrows(IllegalArgumentException.class, () -> AnalysisPlan.request(List.of(entry.name())));
        }
    }

    @Test
    void distinguishesTheWireIdentityFromTheIndependentFactVersions() {
        assertEquals(Map.of("protocol", "PrismLink", "version", 1,
                "capabilities", List.of(List.of("JAVA", 1), List.of("OPEN_FEIGN", 1))), PrismLink.handshake(plan));
        assertEquals(List.of(), PrismLink.handshake(AnalysisPlan.request(Set.of())).get("capabilities"));
    }

    @Test
    void acceptsOnlyDeclaredEnvelopeFieldsAndNegotiatedFactKinds() throws IOException {
        Map<String, Object> frame = Map.of("capability", "OPEN_FEIGN", "code", "MVC_ANNOTATION",
                "slot", 1, "file", "f", "payload", Map.of("start", 0));
        PrismLink.Fact decoded = PrismLink.decode(plan, "JAVA", frame);
        assertEquals("OPEN_FEIGN", decoded.capability());
        assertEquals(Map.of("code", "MVC_ANNOTATION", "slot", 1, "file", "f", "start", 0), decoded.fields());
        for (Map<String, ?> delta : List.of(Map.of("capability", "SPRING_MVC"), Map.of("extra", true),
                Map.of("code", "JAVA_END"), Map.of("payload", List.of()), Map.of("payload", Map.of("file", "f")),
                Map.of("payload", Map.of("type", "PROBLEM")), Map.of("capability", "INPUT"))) {
            Map<String, Object> forged = new TreeMap<>(frame);
            forged.putAll(delta);
            assertThrows(IOException.class, () -> PrismLink.decode(plan, "JAVA", forged));
        }
        assertThrows(IOException.class, () -> PrismLink.decode(plan, "YAML", frame));
    }
}
