package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts.Attribute;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class WorkerProtocolTest {

    private static final String MODULE = "module_" + "1".repeat(64);
    private static final String FILE = "file_" + "2".repeat(64);

    @Test
    void protectsSlotContentsAndRejectsPathsAndDuplicateIds() {
        ByteBuffer input = UTF_8.encode("abc");
        input.position(1);
        Slot slot = new Slot(FILE, "JAVA", input);
        input.put(1, (byte) '!');
        assertThrows(ReadOnlyBufferException.class, () -> slot.content().put((byte) 'x'));
        assertEquals("bc", UTF_8.decode(slot.content()).toString());
        assertEquals(2, slot.content().remaining());
        assertThrows(IllegalArgumentException.class, () -> new Slot("../x", "JAVA", input));
        assertThrows(IllegalArgumentException.class, () -> new Slot(FILE, "SHELL", input));
        assertThrows(IllegalArgumentException.class, () -> new Module(UUID.randomUUID(), MODULE, List.of(slot, slot)));
    }

    @Test
    void transfersMaximumFileInBoundedChunksUsingFreshChannels() throws IOException {
        String source = "😀\r\n" + "a".repeat(2 * 1024 * 1024 - 6);
        Peer first = new Peer(source, UnaryOperator.identity());
        first.exchange(TaskBudget.defaults(), () -> {});
        List<String> lines = first.requests.toString(UTF_8).lines().toList();
        assertEquals(25, lines.size());
        assertEquals("HELLO", parse(lines.getFirst()).get("type"));
        assertEquals("BEGIN", parse(lines.get(1)).get("type"));
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        for (int i = 2; i < lines.size() - 1; i++) {
            Map<?, ?> frame = parse(lines.get(i));
            assertEquals("INPUT", frame.get("type"));
            assertEquals(FILE, frame.get("file"));
            assertEquals(i + 1, frame.get("seq"));
            assertEquals(assembled.size(), frame.get("offset"));
            String data = (String) frame.get("data");
            assertTrue(data.length() <= 128 * 1024);
            assembled.writeBytes(Base64.getDecoder().decode(data));
        }
        assertEquals(source, assembled.toString(UTF_8));
        assertEquals("SEAL", parse(lines.getLast()).get("type"));
        Peer next = new Peer("", UnaryOperator.identity());
        next.exchange(TaskBudget.defaults(), () -> {});
        assertNotEquals(next.channel, first.channel);
        assertEquals(4, next.requests.toString(UTF_8).lines().count());
    }

    @Test
    void rejectsForeignMalformedOrMissingResponsesAndSanitizesFailures() {
        for (UnaryOperator<String> change : List.<UnaryOperator<String>>of(
                s -> s.replace("VERIFY_INPUT", "EXEC"), s -> s.replace("\"worker_protocol\":1", "\"worker_protocol\":2"),
                s -> s.replace("\"seq\":1", "\"seq\":0"), s -> s.replace("\"seq\":2", "\"seq\":1"),
                s -> s.replace("\"seq\":3", "\"seq\":4"), s -> s.replace(MODULE, "module_" + "2".repeat(64)),
                s -> s.replace("\"task\":", "\"task\":\"other\",\"task\":"),
                s -> s.replace("\"channel\":\"", "\"channel\":\"bad"),
                s -> s.replace(FILE, "file_" + "1".repeat(64)), s -> s.replace("\"slot\":1", "\"slot\":2"),
                s -> s.replace("\"end\":4", "\"end\":5"), s -> s.replace("\"start\":0", "\"start\":1"),
                s -> s.replace("\"end\":4", "\"end\":4,\"secret\":\"synthetic_secret\""),
                s -> s.replace("\"facts\":1", "\"facts\":2"), s -> s.replace("\"sha256\":\"", "\"sha256\":\"0"),
                s -> s.replace("PROGRESS", "OTHER"), s -> s.replace("DONE", "INPUT"),
                s -> s.substring(0, s.lastIndexOf('\n', s.length() - 2) + 1), String::stripTrailing,
                s -> s + "{}\n", s -> "not json\n", s -> "{}{}\n", s -> "[\n", s -> " ".repeat(1024 * 1024) + "\n")) {
            Peer peer = new Peer("text", change);
            IOException failure = assertThrows(IOException.class, () -> peer.exchange(TaskBudget.defaults(), () -> {}));
            assertNull(failure.getCause());
            assertFalse(failure.getMessage().contains("synthetic_secret"));
        }
    }

    @Test
    void acceptsCompatibleJavaUpdatesAndRejectsInvalidRuntimeBeforeSendingInput() throws IOException {
        String current = Runtime.version().toString();
        Peer updated = new Peer("text", reply -> reply.replace(current, "21.0.99+7-LTS"));
        updated.exchange(TaskBudget.defaults(), () -> {});
        for (String invalid : List.of("17.0.11", "22", "21.0.bad", "21.0.1-ea", "21evil", "21.0.1+1".repeat(100))) {
            Peer rejected = new Peer("text", reply -> reply.replace(current, invalid));
            assertThrows(IOException.class, () -> rejected.exchange(TaskBudget.defaults(), () -> {}));
            assertEquals(1, rejected.requests.toString(UTF_8).lines().count());
        }
    }

    @Test
    void rechecksAuthorityBeforeEachChunk() {
        Peer peer = new Peer("a".repeat(130_000), UnaryOperator.identity());
        assertThrows(SecurityException.class, () -> peer.exchange(TaskBudget.defaults(), () -> {
            if (peer.requests.toString(UTF_8).contains("\"type\":\"INPUT\"")) {
                throw new SecurityException();
            }
        }));
        assertEquals("CANCEL", parse(peer.requests.toString(UTF_8).lines().toList().getLast()).get("type"));
        assertEquals(1, peer.requests.toString(UTF_8).lines().filter(line -> line.contains("\"type\":\"INPUT\"")).count());
    }

    @Test
    void respectsReducedByteAndFrameBudgetsBeforeWriting() {
        for (ResourceLimit limit : List.of(ResourceLimit.FRAME_BYTES, ResourceLimit.INPUT_BYTES, ResourceLimit.JAVA_BYTES)) {
            Peer peer = new Peer("text", UnaryOperator.identity());
            WorkerException failure = assertThrows(WorkerException.class, () ->
                    peer.exchange(TaskBudget.defaults().with(limit, 3), () -> {}));
            assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
            assertEquals(0, peer.requests.size());
        }
    }

    @Test
    void expandedFileAllowanceRequiresBothPrismLinkAndAnAuthorizedBudget() throws IOException {
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < 10_001; i++) {
            slots.add(new Slot("file_%064x".formatted(i), "JAVA", UTF_8.encode(" ")));
        }
        UUID task = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new Module(task, MODULE, slots));
        Module module = Module.prismLink(task, MODULE, slots, AnalysisPlan.forTask(false));
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        WorkerException failure = assertThrows(WorkerException.class, () ->
                WorkerProtocol.exchange(module, InputStream.nullInputStream(), sent, () -> {}));
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
        assertEquals(0, sent.size());
        TaskBudget budget = TaskBudget.authorized(Map.of(ResourceLimit.FILES, 10_001L));
        assertEquals(10_001, module.checkedInputBytes(budget));
    }

    @Test
    void countsLineFeedAtExactFrameBoundary() throws IOException {
        String source = "x".repeat(800);
        Peer baseline = new Peer(source, UnaryOperator.identity());
        baseline.exchange(TaskBudget.defaults(), () -> {});
        int required = baseline.requests.toString(UTF_8).lines().toList().get(2).getBytes(UTF_8).length + 1;
        for (int budget : List.of(required, required + 1)) {
            Peer allowed = new Peer(source, UnaryOperator.identity());
            allowed.exchange(TaskBudget.defaults().with(ResourceLimit.FRAME_BYTES, budget), () -> {});
        }
        Peer denied = new Peer(source, UnaryOperator.identity());
        WorkerException failure = assertThrows(WorkerException.class, () ->
                denied.exchange(TaskBudget.defaults().with(ResourceLimit.FRAME_BYTES, required - 1), () -> {}));
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
        assertFalse(denied.requests.toString(UTF_8).contains("\"type\":\"INPUT\""));
    }

    @Test
    void honorsDiagnosticBudgetAndDiscardsEvenAuthenticatedProblemReports() {
        String other = "file_" + "3".repeat(64);
        for (int limit : List.of(1, 2, 3)) {
            Peer peer = new Peer("text", reply -> {
                String ready = reply.lines().findFirst().orElseThrow() + "\n";
                String first = Peer.problem(ready, FILE, 1);
                String second = Peer.problem(ready, other, 2);
                String digest = CanonicalJson.raw(UTF_8.encode(first + second));
                return ready + first + Peer.response(ready, 3, "PROGRESS", Map.of("completed", 1))
                        + second + Peer.response(ready, 5, "PROGRESS", Map.of("completed", 2))
                        + Peer.response(ready, 6, "DONE", Map.of("facts", 0, "problems", 2, "sha256", digest));
            });
            Module module = new Module(peer.task, MODULE, List.of(new Slot(FILE, "JAVA", UTF_8.encode("text")),
                    new Slot(other, "YAML", UTF_8.encode("key: synthetic_secret"))));
            TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, limit);
            IOException failure = assertThrows(IOException.class, () ->
                    WorkerProtocol.exchange(module, peer, peer.requests, () -> {}, budget));
            if (limit < 2) {
                assertEquals(TaskCode.RESOURCE_LIMIT, assertInstanceOf(WorkerException.class, failure).code());
                assertTrue(peer.reply.available() > 0);
            } else {
                assertFalse(failure instanceof WorkerException);
                assertEquals(0, peer.reply.available());
            }
        }
    }

    @Test
    void aDisplayLimitDoesNotDiscardRecoverableConfigurationFailures() throws IOException {
        String first = "file_" + "3".repeat(64);
        String second = "file_" + "4".repeat(64);
        Module module = new Module(UUID.randomUUID(), MODULE, List.of(new Slot(FILE, "JAVA", UTF_8.encode("a")),
                new Slot(first, "YAML", UTF_8.encode("a: [")), new Slot(second, "YAML", UTF_8.encode("b: ["))), true);
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        Peer peer = new Peer("", UnaryOperator.identity()) {

            @Override
            String responses() {
                String hello = requests.toString(UTF_8);
                String ready = Peer.response(hello, 1, "READY", Map.of("worker_protocol", 1, "capability",
                        "CONFIG_V1", "java", Runtime.version().toString()));
                String fact = Peer.response(hello, 2, "FACT", Map.of("file", FILE, "slot", 1, "code", "INPUT_VERIFIED",
                        "start", 0, "end", 1));
                String one = Peer.response(hello, 4, "PROBLEM", Map.of("file", first, "slot", 2,
                        "code", "CONFIG_REJECTED", "reason", "INVALID"));
                String two = Peer.response(hello, 6, "PROBLEM", Map.of("file", second, "slot", 3,
                        "code", "CONFIG_REJECTED", "reason", "INVALID"));
                return ready + fact + Peer.response(hello, 3, "PROGRESS", Map.of("completed", 1))
                        + one + Peer.response(hello, 5, "PROGRESS", Map.of("completed", 2))
                        + two + Peer.response(hello, 7, "PROGRESS", Map.of("completed", 3))
                        + Peer.response(hello, 8, "DONE", Map.of("facts", 1, "problems", 2,
                        "sha256", CanonicalJson.raw(UTF_8.encode(fact + one + two))));
            }
        };
        TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, 1);
        Map<String, FileFingerprint> results = WorkerProtocol.collect(module, peer, requests, () -> {}, budget);
        assertEquals(2, results.size());
        assertEquals(TaskCode.SYNTAX_ERROR, results.get(first).issue().code());
        assertEquals(TaskCode.SYNTAX_ERROR, results.get(second).issue().code());
    }

    @Test
    void checksSealedConfigAgainstOriginalDeclarationBeforeReturningFields() throws IOException {
        String source = "spring.application.name=products\r\npassword=hidden";
        Map<String, Object> field = Map.of("key", "spring.application.name", "ordinal", 0, "state", "KNOWN",
                "start", 0, "end", 32, "value", "products", "reason", "DIRECT");
        FileFingerprint projection = config(source, field, UnaryOperator.identity());
        assertEquals("products", projection.fields().getFirst().publicValue());
        assertEquals(32, projection.range(0).endUtf16());
        for (Map.Entry<String, ?> mutation : Map.of("key", "password", "ordinal", 1, "state", "UNKNOWN",
                "start", 1, "end", 33, "value", "service", "reason", "REFERENCE", "extra", "private",
                "slot", 2, "file", MODULE).entrySet()) {
            Map<String, Object> forged = new TreeMap<>(field);
            forged.put(mutation.getKey(), mutation.getValue());
            assertThrows(IOException.class, () -> config(source, forged, UnaryOperator.identity()), mutation.getKey());
        }
        assertThrows(IOException.class, () -> config("private.application.key=products", field, UnaryOperator.identity()));
        assertThrows(IOException.class, () -> config(source, field, reply -> reply.replace("CONFIG_V1", "VERIFY_INPUT")));
        assertThrows(IOException.class, () -> config(source, field, reply -> reply.replace("DONE", "FACT")));
        assertThrows(IOException.class, () -> config(source, field, reply -> reply + "\n"));
    }

    @Test
    void accountsForTheRetainedValueBeforeAcceptingAField() throws IOException {
        TaskBudget small = TaskBudget.defaults().with(ResourceLimit.MEMORY_BYTES, 1024);
        for (String name : List.of("products", "a".repeat(8192))) {
            String line = "spring.application.name=" + name;
            Map<String, Object> field = Map.of("key", "spring.application.name", "ordinal", 0, "state", "KNOWN",
                    "start", 0, "end", line.length(), "value", name, "reason", "DIRECT");
            if (name.equals("products")) {
                assertEquals(name, config(line, field, UnaryOperator.identity(), small).fields().getFirst().publicValue());
            } else {
                assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(WorkerException.class,
                        () -> config(line, field, UnaryOperator.identity(), small)).code());
            }
        }
    }

    @Test
    void validatesProjectFramesAndAccountsForEveryJavaDeclarationBeforeRetention() throws IOException {
        WorkerProtocol.Delivery delivered = project(UnaryOperator.identity(), bytes -> true);
        assertTrue(delivered.projections().isEmpty());
        assertEquals("A", delivered.javaFacts().get(FILE).declarations().getFirst().name());
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(WorkerException.class,
                () -> project(UnaryOperator.identity(), bytes -> false)).code());
        for (String[] mutation : List.of(new String[]{"\"name\":\"A\"", "\"name\":\"B\""},
                new String[]{"\"kind\":\"TYPE\"", "\"kind\":\"OTHER\""},
                new String[]{"\"binding\":\"VERIFIED\"", "\"binding\":\"OTHER\""},
                new String[]{"\"end\":7", "\"end\":100"},
                new String[]{"\"slot\":1", "\"slot\":2"},
                new String[]{"\"declarations\":1", "\"declarations\":0"},
                new String[]{"\"diagnostics\":[]", "\"diagnostics\":[\"OTHER\"]"},
                new String[]{"\"start\":6", "\"start\":6,\"text\":\"hidden\""})) {
            assertThrows(IOException.class, () -> project(s -> s.replace(mutation[0], mutation[1]), bytes -> true));
        }
    }

    private WorkerProtocol.Delivery project(UnaryOperator<String> change, LongPredicate reserve) throws IOException {
        String source = "class A {}";
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        Module module = Module.project(UUID.randomUUID(), MODULE, List.of(new Slot(FILE, "JAVA", UTF_8.encode(source))));
        InputStream input = new Peer(source, UnaryOperator.identity()) {

            @Override
            String responses() {
                String hello = requests.toString(UTF_8);
                String ready = Peer.response(hello, 1, "READY", Map.of("worker_protocol", 1,
                        "capability", "PROJECT_V1", "java", Runtime.version().toString()));
                Map<String, Object> item = new TreeMap<>(Map.of("slot", 1, "file", FILE, "code", "JAVA_DECLARATION",
                        "name", "A", "kind", "TYPE", "binding", "VERIFIED", "signature", List.of(),
                        "owner", "<default>", "start", 6, "end", 7));
                item.put("evidence", List.of(6, 7));
                String facts = change.apply(Peer.response(hello, 2, "FACT", item)
                        + Peer.response(hello, 3, "FACT", Map.of("slot", 1, "file", FILE, "code", "JAVA_END",
                        "declarations", 1, "calls", 0, "diagnostics", List.of())));
                return ready + facts + Peer.response(hello, 4, "PROGRESS", Map.of("completed", 1))
                        + Peer.response(hello, 5, "DONE", Map.of("facts", 2, "problems", 0,
                        "sha256", CanonicalJson.raw(UTF_8.encode(facts))));
            }
        };
        return WorkerProtocol.analyze(module, input, requests, () -> {}, TaskBudget.defaults(), reserve);
    }

    @Test
    void negotiatesMvcAndRejectsChangedOriginsEvenWithRecomputedDigests() throws IOException {
        WorkerProtocol.Delivery result = mvc(UnaryOperator.identity(), TaskBudget.defaults());
        assertEquals("Controller", result.javaFacts().get(FILE).annotations().getFirst().name());
        for (String[] change : List.of(new String[]{"\"annotations\":1", "\"annotations\":0"},
                new String[]{"\"annotation\":\"Controller\"", "\"annotation\":\"RestController\""},
                new String[]{"\"declaration\":0", "\"declaration\":1"},
                new String[]{"\"attributes\":[]", "\"attributes\":[],\"raw\":\"synthetic\""},
                new String[]{"\"source\":[]", "\"source\":[0,4]"},
                new String[]{"\"start\":0", "\"start\":1"})) {
            assertThrows(IOException.class, () -> mvc(line -> line.replace(change[0], change[1]), TaskBudget.defaults()));
        }
        TaskBudget tight = TaskBudget.defaults().with(ResourceLimit.RECORDS, 1);
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(WorkerException.class,
                () -> mvc(UnaryOperator.identity(), tight)).code());
    }

    @Test
    void verifiesFeignCapabilityAndReceivesOnlySafeLogicalFields() throws IOException {
        String client = "@org.springframework.cloud.openfeign.FeignClient";
        String mapping = client + "(name=\"products\", url=\"https://user:private@invalid.test\", contextId=\"lookup\")";
        List<?> attributes = List.of(field(mapping, "name"), field(mapping, "url"), field(mapping, "contextId"));
        WorkerProtocol.Delivery result = annotated(true, mapping, "interface", attributes,
                UnaryOperator.identity(), TaskBudget.defaults());
        List<Attribute> values = result.javaFacts().get(FILE).annotations().getFirst().attributes();
        assertEquals("products", values.getFirst().value());
        assertTrue(values.get(1).restricted());
        assertNull(values.get(1).value());
        assertEquals("lookup", values.getLast().value());
        assertFalse(result.toString().contains("private"));
        assertThrows(IOException.class, () -> annotated(false, mapping, "interface", attributes,
                UnaryOperator.identity(), TaskBudget.defaults()));
        assertThrows(IOException.class, () -> annotated(true, mapping, "class", attributes,
                UnaryOperator.identity(), TaskBudget.defaults()));
        assertThrows(IOException.class, () -> annotated(true, mapping, "interface", attributes.subList(0, 1),
                UnaryOperator.identity(), TaskBudget.defaults()));
        assertThrows(IOException.class, () -> annotated(true, mapping, "interface", attributes,
                line -> line.replace("\"url\"", "\"path\""), TaskBudget.defaults()));
    }

    @Test
    void separatesUnresolvedAddressFromDirectAddressAndRedactsPlaceholderDefaults() throws IOException {
        String mapping = "@org.springframework.cloud.openfeign.FeignClient(value=\"${catalog.name:private}\","
                + " url=\"${catalog.url}\", path=\"/products\")";
        List<?> attributes = List.of(field(mapping, "value"), field(mapping, "url"), field(mapping, "path"));
        WorkerProtocol.Delivery result = annotated(true, mapping, "interface", attributes,
                UnaryOperator.identity(), TaskBudget.defaults());
        List<Attribute> values = result.javaFacts().get(FILE).annotations().getFirst().attributes();
        assertEquals("${catalog.name}", values.getFirst().value());
        assertFalse(values.get(1).restricted());
        assertNull(values.get(1).value());
        assertEquals("/products", values.getLast().value());
        String sensitive = "@org.springframework.cloud.openfeign.FeignClient(name=\"${catalog.password:private}\")";
        Attribute hidden = annotated(true, sensitive, "interface", List.of(field(sensitive, "name")),
                UnaryOperator.identity(), TaskBudget.defaults()).javaFacts().get(FILE)
                .annotations().getFirst().attributes().getFirst();
        assertNull(hidden.value());
        assertTrue(hidden.restricted());
    }

    private List<?> field(String annotation, String key) {
        int start = annotation.indexOf('"', annotation.indexOf(key + "="));
        int end = annotation.indexOf('"', start + 1) + 1;
        return List.of(key, start, end, "STRING", List.of(List.of(start, end)));
    }

    private WorkerProtocol.Delivery mvc(UnaryOperator<String> change, TaskBudget budget) throws IOException {
        return annotated(false, "@org.springframework.stereotype.Controller", "class", List.of(), change, budget);
    }

    private WorkerProtocol.Delivery annotated(boolean feign, String annotation, String kind, List<?> attributes,
                                              UnaryOperator<String> change, TaskBudget budget) throws IOException {
        String source = annotation + " " + kind + " A {}";
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        List<Slot> slots = List.of(new Slot(FILE, "JAVA", UTF_8.encode(source)));
        Module module = feign ? Module.feign(UUID.randomUUID(), MODULE, slots) : Module.mvc(UUID.randomUUID(), MODULE, slots);
        InputStream input = new Peer(source, UnaryOperator.identity()) {

            @Override
            String responses() {
                String hello = requests.toString(UTF_8);
                String ready = Peer.response(hello, 1, "READY", Map.of("worker_protocol", 1,
                        "capability", module.capability().name(), "java", Runtime.version().toString()));
                int pos = source.lastIndexOf('A');
                Map<String, Object> item = new TreeMap<>(Map.of("slot", 1, "file", FILE, "code", "JAVA_DECLARATION",
                        "name", "A", "kind", "TYPE", "binding", "VERIFIED", "signature", List.of(),
                        "owner", "<default>", "start", pos, "end", pos + 1));
                item.put("evidence", List.of(pos, pos + 1));
                String facts = change.apply(Peer.response(hello, 2, "FACT", item)
                        + Peer.response(hello, 3, "FACT", Map.of("slot", 1, "file", FILE, "code", "MVC_ANNOTATION",
                        "declaration", 0, "annotation", annotation.contains("FeignClient") ? "FeignClient" : "Controller",
                        "start", 0, "end", annotation.length(), "source", List.of(), "attributes", attributes))
                        + Peer.response(hello, 4, "FACT", Map.of("slot", 1, "file", FILE, "code", "JAVA_END",
                        "declarations", 1, "calls", 0, "annotations", 1, "diagnostics", List.of())));
                return ready + facts + Peer.response(hello, 5, "PROGRESS", Map.of("completed", 1))
                        + Peer.response(hello, 6, "DONE", Map.of("facts", 3, "problems", 0,
                        "sha256", CanonicalJson.raw(UTF_8.encode(facts))));
            }
        };
        return WorkerProtocol.analyze(module, input, requests, () -> {}, budget, bytes -> true);
    }

    private FileFingerprint config(String source, Map<String, Object> field, UnaryOperator<String> change)
            throws IOException {
        return config(source, field, change, TaskBudget.defaults());
    }

    private FileFingerprint config(String source, Map<String, Object> field, UnaryOperator<String> change,
                                   TaskBudget budget) throws IOException {
        ByteArrayOutputStream requests = new ByteArrayOutputStream();
        Module module = new Module(UUID.randomUUID(), MODULE,
                List.of(new Slot(FILE, "PROPERTIES", UTF_8.encode(source))), true);
        InputStream input = new Peer(source, change) {

            @Override
            String responses() {
                String hello = requests.toString(UTF_8);
                String ready = Peer.response(hello, 1, "READY", Map.of("worker_protocol", 1, "capability",
                        "CONFIG_V1", "java", Runtime.version().toString()));
                Map<String, Object> data = new TreeMap<>(Map.of("file", FILE, "slot", 1, "code", "CONFIG_FIELD"));
                data.putAll(field);
                String facts = Peer.response(hello, 2, "FACT", data) + Peer.response(hello, 3, "FACT",
                        Map.of("file", FILE, "slot", 1, "code", "CONFIG_END", "count", 1));
                return ready + facts + Peer.response(hello, 4, "PROGRESS", Map.of("completed", 1))
                        + Peer.response(hello, 5, "DONE", Map.of("facts", 2, "problems", 0,
                        "sha256", CanonicalJson.raw(UTF_8.encode(facts))));
            }
        };
        return WorkerProtocol.collect(module, input, requests, () -> {}, budget).get(FILE);
    }

    private static Map<?, ?> parse(String line) {
        return (Map<?, ?>) CanonicalJson.parse(line.getBytes(UTF_8));
    }

    /**
     * 用受控对端读出 HELLO 的一次性通道并生成具有独立预期的响应，逐项改变线路数据
     */
    private static class Peer extends InputStream {

        private final ByteArrayOutputStream requests = new ByteArrayOutputStream();
        private final UUID task = UUID.randomUUID();
        private final String source;
        private final UnaryOperator<String> change;
        private String channel;
        private ByteArrayInputStream reply;

        Peer(String source, UnaryOperator<String> change) {
            this.source = source;
            this.change = change;
        }

        void exchange(TaskBudget budget, Runnable check) throws IOException {
            Module module = new Module(task, MODULE, List.of(new Slot(FILE, "JAVA", UTF_8.encode(source))));
            WorkerProtocol.exchange(module, this, requests, check, budget);
        }

        @Override
        public int read() {
            if (reply == null) {
                reply = new ByteArrayInputStream(change.apply(responses()).getBytes(UTF_8));
            }
            return reply.read();
        }

        String responses() {
            String hello = requests.toString(UTF_8);
            channel = (String) parse(hello).get("channel");
            String ready = response(hello, 1, "READY", Map.of("worker_protocol", 1, "capability", "VERIFY_INPUT",
                    "java", Runtime.version().toString()));
            String fact = response(hello, 2, "FACT", Map.of("file", FILE, "slot", 1, "code", "INPUT_VERIFIED",
                    "start", 0, "end", source.length()));
            String progress = response(hello, 3, "PROGRESS", Map.of("completed", 1));
            String done = response(hello, 4, "DONE", Map.of("facts", 1, "problems", 0, "sha256",
                    CanonicalJson.raw(UTF_8.encode(fact))));
            return ready + fact + progress + done;
        }

        private static String problem(String ready, String file, int slot) {
            return response(ready, slot * 2, "PROBLEM", Map.of("file", file, "slot", slot, "code", "INPUT_REJECTED"));
        }

        private static String response(String reference, int seq, String type, Map<String, ?> fields) {
            Map<?, ?> first = parse(reference);
            Map<String, Object> frame = new TreeMap<>(fields);
            frame.putAll(Map.of("task", first.get("task"), "channel", first.get("channel"),
                    "module", MODULE, "seq", seq, "type", type));
            return new String(CanonicalJson.bytes(frame), UTF_8) + "\n";
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            int count = 0;
            while (count < length) {
                int next = read();
                if (next < 0) {
                    return count == 0 ? -1 : count;
                }
                buffer[offset + count++] = (byte) next;
                if (next == '\n') {
                    break;
                }
            }
            return count;
        }
    }
}
