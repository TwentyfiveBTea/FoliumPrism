package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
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

    private static Map<?, ?> parse(String line) {
        return (Map<?, ?>) CanonicalJson.parse(line.getBytes(UTF_8));
    }

    /**
     * 用受控对端读出 HELLO 的一次性通道并生成具有独立预期的响应，逐项改变线路数据
     */
    private static final class Peer extends InputStream {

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
                String hello = requests.toString(UTF_8);
                channel = (String) parse(hello).get("channel");
                String ready = response(hello, 1, "READY", Map.of("worker_protocol", 1, "capability", "VERIFY_INPUT",
                        "java", Runtime.version().toString()));
                String fact = response(hello, 2, "FACT", Map.of("file", FILE, "slot", 1, "code", "INPUT_VERIFIED",
                        "start", 0, "end", source.length()));
                String progress = response(hello, 3, "PROGRESS", Map.of("completed", 1));
                String done = response(hello, 4, "DONE", Map.of("facts", 1, "problems", 0, "sha256",
                        CanonicalJson.raw(UTF_8.encode(fact))));
                reply = new ByteArrayInputStream(change.apply(ready + fact + progress + done).getBytes(UTF_8));
            }
            return reply.read();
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
