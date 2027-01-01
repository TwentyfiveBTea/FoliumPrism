package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PrismLinkExchangeTest {

    private static final String FILE = "file_" + "1".repeat(64);
    private static final String MODULE = "module_" + "2".repeat(64);
    private static final List<List<Object>> MVC = List.of(List.of("JAVA", 1), List.of("SPRING_MVC", 1));

    @Test
    void sendsOnlyHelloOnAnyNegotiationMismatch() {
        List<Map<String, ?>> changes = List.of(Map.of("protocol", "Other"), Map.of("version", 2),
                Map.of("worker_protocol", 1), Map.of("capability", "MVC_V1"), Map.of("channel", "wrong"),
                Map.of("task", "wrong"), Map.of("module", "wrong"), Map.of("capabilities", List.of()),
                Map.of("capabilities", MVC.reversed()), Map.of("capabilities", List.of(MVC.getFirst())),
                Map.of("capabilities", List.of(MVC.getFirst(), MVC.getFirst())),
                Map.of("capabilities", List.of(MVC.getFirst(), List.of("SPRING_MVC", 2))),
                Map.of("capabilities", List.of(MVC.getFirst(), List.of("EXTRA", 1), MVC.getLast())));
        for (Map<String, ?> change : changes) {
            Peer peer = new Peer();
            peer.change = change;
            assertThrows(IOException.class, peer::exchange);
            assertEquals(List.of("HELLO"), peer.sent());
        }
    }

    @Test
    void acceptsExactPlanBeforeSourceAndRequiresSealedResults() {
        Peer peer = new Peer();
        assertThrows(IOException.class, peer::exchange);
        assertEquals(List.of("HELLO", "BEGIN", "INPUT", "SEAL"), peer.sent());
    }

    @Test
    void distinguishesNoFactsFromSkippedAnalysisAndChecksTheActualEnvelopeDigest() throws IOException {
        Peer peer = new Peer();
        Map<String, ?> empty = fact("JAVA", "JAVA_END", Map.of("declarations", 0, "calls", 0,
                "diagnostics", List.of(), "counts", Map.of("SPRING_MVC", 0)));
        peer.facts = List.of(empty);
        assertFalse(peer.exchange().javaFacts().get(FILE).failed());
        Peer tampered = new Peer();
        tampered.facts = List.of(empty);
        tampered.mutate = line -> line.replace("sha256", "invalid");
        assertThrows(IOException.class, tampered::exchange);
        Peer wrong = new Peer();
        wrong.facts = List.of(fact("INPUT", "INPUT_VERIFIED", Map.of("start", 0, "end", wrong.source.length())));
        assertThrows(IOException.class, wrong::exchange);
        Peer input = new Peer();
        input.versions = List.of();
        input.capabilities = Set.of();
        input.facts = wrong.facts;
        assertTrue(input.exchange().javaFacts().isEmpty());
    }

    @Test
    void rejectsSpoofedFrameworksOrIncorrectCountsWithRecomputedDigest() throws IOException {
        assertEquals(1, client("OPEN_FEIGN", 1).exchange().javaFacts().get(FILE).annotations().size());
        assertThrows(IOException.class, () -> client("SPRING_MVC", 1).exchange());
        assertThrows(IOException.class, () -> client("OPEN_FEIGN", 0).exchange());
    }

    @Test
    void rejectsNonCanonicalReadyBeforeDisclosingInput() {
        Peer peer = new Peer();
        peer.mutate = data -> " " + data;
        assertThrows(IOException.class, peer::exchange);
        assertEquals(List.of("HELLO"), peer.sent());
    }

    @Test
    void rejectsAlteredWireBytesEvenWhenTheNormalizedDigestMatches() {
        Peer peer = client("OPEN_FEIGN", 1);
        peer.mutate = data -> data.replace("\"FACT\"", " \"FACT\"");
        assertThrows(IOException.class, peer::exchange);
    }

    @Test
    void clientMappingMustBeInsideTheDeclaredInterfaceEvenIfOtherTypesWereOmitted() throws IOException {
        assertEquals(2, method(" ", "").exchange().javaFacts().get(FILE).annotations().size());
        assertThrows(IOException.class, () -> method("} interface B {", "").exchange());
        assertThrows(IOException.class, () -> method("interface B {", "}").exchange());
    }

    private Peer method(String before, String after) {
        Peer peer = client("OPEN_FEIGN", 2);
        String mapping = "@org.springframework.web.bind.annotation.GetMapping";
        peer.source = peer.source.replace("{}", "{" + before + mapping + " void read();" + after + "}");
        int start = peer.source.indexOf("read");
        int annotation = peer.source.indexOf(mapping);
        peer.facts = List.of(peer.facts.getFirst(),
                fact("JAVA", "JAVA_DECLARATION", Map.of("name", "read", "kind", "METHOD", "binding",
                        "VERIFIED", "signature", List.of(), "owner", "A", "start", start, "end", start + 4,
                        "evidence", List.of(start - 5, start + 6))),
                peer.facts.get(1),
                fact("OPEN_FEIGN", "MVC_ANNOTATION", Map.of("declaration", 1, "annotation", "GetMapping",
                        "start", annotation, "end", annotation + mapping.length(), "source", List.of(),
                        "attributes", List.of())),
                fact("JAVA", "JAVA_END", Map.of("declarations", 2, "calls", 0, "diagnostics", List.of(),
                        "counts", Map.of("SPRING_MVC", 0, "OPEN_FEIGN", 2))));
        return peer;
    }

    private Peer client(String producer, int count) {
        Peer peer = new Peer();
        peer.capabilities = Set.of("SPRING_MVC", "OPEN_FEIGN");
        peer.versions = List.of(List.of("JAVA", 1), List.of("OPEN_FEIGN", 1), List.of("SPRING_MVC", 1));
        String annotation = "@org.springframework.cloud.openfeign.FeignClient";
        peer.source = annotation + " interface A {}";
        int start = peer.source.lastIndexOf('A');
        peer.facts = List.of(fact("JAVA", "JAVA_DECLARATION", Map.of("name", "A", "kind", "TYPE", "binding",
                        "VERIFIED", "signature", List.of(), "owner", "<default>", "start", start, "end", start + 1,
                        "evidence", List.of(start, start + 1))),
                fact(producer, "MVC_ANNOTATION", Map.of("declaration", 0, "annotation", "FeignClient",
                        "start", 0, "end", annotation.length(), "source", List.of(), "attributes", List.of())),
                fact("JAVA", "JAVA_END", Map.of("declarations", 1, "calls", 0, "diagnostics", List.of(),
                        "counts", Map.of("SPRING_MVC", producer.equals("SPRING_MVC") ? count : 0,
                                "OPEN_FEIGN", producer.equals("OPEN_FEIGN") ? count : 0))));
        return peer;
    }

    private Map<String, ?> fact(String capability, String code, Map<String, ?> payload) {
        return Map.of("slot", 1, "file", FILE, "capability", capability, "code", code, "payload", payload);
    }

    /**
     * 逐个测试使用独立通道，直接从首帧获得临时身份，预期协商内容单独指定
     */
    private static class Peer extends InputStream {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private Map<String, ?> change = Map.of();
        private ByteArrayInputStream reply;
        private String source = "class A {}";
        private Set<String> capabilities = Set.of("SPRING_MVC");
        private List<List<Object>> versions = MVC;
        private List<Map<String, ?>> facts = List.of();
        private UnaryOperator<String> mutate = UnaryOperator.identity();

        WorkerProtocol.Delivery exchange() throws IOException {
            Module module = Module.prismLink(UUID.randomUUID(), MODULE, List.of(new Slot(FILE, "JAVA",
                    UTF_8.encode(source))), AnalysisPlan.request(capabilities));
            return WorkerProtocol.analyze(module, this, out, () -> {}, TaskBudget.defaults(), bytes -> true);
        }

        List<String> sent() {
            return out.toString(UTF_8).lines().map(line ->
                    (String) ((Map<?, ?>) CanonicalJson.parse(line.getBytes(UTF_8))).get("type")).toList();
        }

        @Override
        public int read() {
            if (reply == null) {
                Map<?, ?> hello = (Map<?, ?>) CanonicalJson.parse(out.toByteArray());
                assertEquals("PrismLink", hello.get("protocol"));
                assertEquals(1, hello.get("version"));
                assertEquals(versions, hello.get("capabilities"));
                assertFalse(hello.containsKey("worker_protocol") || hello.containsKey("capability"));
                Map<String, Object> ready = new TreeMap<>(Map.of("protocol", "PrismLink", "version", 1,
                        "capabilities", versions, "java", Runtime.version().toString()));
                ready.putAll(change);
                StringBuilder data = new StringBuilder(response(hello, 1, "READY", ready));
                if (!facts.isEmpty()) {
                    int seq = 2;
                    StringBuilder results = new StringBuilder();
                    for (Map<String, ?> fact : facts) {
                        results.append(response(hello, seq++, "FACT", fact));
                    }
                    data.append(results).append(response(hello, seq++, "PROGRESS", Map.of("completed", 1)))
                            .append(response(hello, seq, "DONE", Map.of("facts", facts.size(), "problems", 0,
                                    "sha256", CanonicalJson.raw(UTF_8.encode(results.toString())))));
                }
                reply = new ByteArrayInputStream(mutate.apply(data.toString()).getBytes(UTF_8));
            }
            return reply.read();
        }

        private String response(Map<?, ?> hello, int seq, String type, Map<String, ?> fields) {
            Map<String, Object> frame = new TreeMap<>(Map.of("task", hello.get("task"), "channel", hello.get("channel"),
                    "module", MODULE, "seq", seq, "type", type));
            frame.putAll(fields);
            return new String(CanonicalJson.bytes(frame), UTF_8) + "\n";
        }
    }
}
