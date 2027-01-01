package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.capability.CapabilityFixture;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.execution.protocol.enums.WorkerCapability;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PrismLinkTest {

    private final AnalysisPlan plan = AnalysisPlan.request(Set.of("OPEN_FEIGN"));

    @Test
    void registeredExtensionMustFinishAfterItsLanguageAndPassItsOwnValidator() throws IOException {
        AnalysisPlan extended = CapabilityFixture.details();
        assertThrows(IllegalArgumentException.class, () -> AnalysisPlan.request(Set.of("DETAILS")));
        assertEquals(List.of(List.of("DETAILS", 2), List.of("JAVA", 1)), extended.versions());
        Slot slot = new Slot("file_" + "2".repeat(64), "JAVA", UTF_8.encode(" "));
        String module = "module_" + "1".repeat(64);
        FactDispatcher dispatcher = new FactDispatcher(module, extended, null, TaskBudget.defaults(), bytes -> true,
                Map.of("DETAILS", (input, index) -> (fact, problem, bytes) -> {
                    JavaReceipt.require(!problem && fact.fields().equals(Map.of("slot", index, "file", input.fileId(),
                            "code", "SIZE", "length", input.content().remaining())));
                    return true;
                }));
        Map<String, Object> size = Map.of("capability", "DETAILS", "slot", 1, "file", slot.fileId(),
                "code", "SIZE", "payload", Map.of("length", 1));
        PrismLink.Fact detail = PrismLink.decode(extended, "JAVA", size);
        assertThrows(IOException.class, () -> PrismLink.decode(AnalysisPlan.forTask(true), "JAVA", size));
        assertThrows(IOException.class, () -> dispatcher.open(slot, 1).accept(detail, false, 100));
        FactDispatcher.Receiver receiver = dispatcher.open(slot, 1);
        PrismLink.Fact end = PrismLink.decode(extended, "JAVA", Map.of("capability", "JAVA", "slot", 1,
                "file", slot.fileId(), "code", "JAVA_END", "payload", Map.of("declarations", 0, "calls", 0,
                        "diagnostics", List.of(), "counts", Map.of())));
        assertFalse(receiver.accept(end, false, 100));
        Map<String, Object> invalid = new TreeMap<>(size);
        invalid.put("payload", Map.of("length", 2));
        assertThrows(IOException.class, () -> receiver.accept(PrismLink.decode(extended, "JAVA", invalid), false, 100));
        assertTrue(receiver.accept(detail, false, 100));
        assertEquals(Set.of(slot.fileId()), dispatcher.finish(() -> {}).javaFacts().keySet());
    }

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
