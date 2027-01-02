package io.foliumprism.worker.protocol;

import io.foliumprism.worker.protocol.CapabilityRegistry.Capability;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 每个受限进程只接收一个模块。封口后只按槽位访问内存副本，不接收任何宿主路径
 * 按握手能力调度受信提取器，未选取对应能力时只核验输入
 */
public final class WorkerMain {

    private static final String PROTOCOL = "PrismLink";
    private static final int VERSION = 1;
    // HELLO 根对象、能力列表和名称版本对
    private static final int MAX_INPUT_DEPTH = 3;
    private static final int MEMORY_EXIT = 3;
    private static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_INPUT_BYTES = 128 * 1024 * 1024;
    private static final int MAX_DIAGNOSTICS = 5_000;
    private static final int MAX_FILES = 20_000;
    private static final int LEGACY_MAX_FILES = 10_000;
    private static final int JAVA_BYTES = 2 * 1024 * 1024;
    private static final int CONFIG_BYTES = 256 * 1024;
    static final Map<String, Integer> INPUT_LIMITS = Map.of("JAVA", JAVA_BYTES, "YAML", CONFIG_BYTES,
            "PROPERTIES", CONFIG_BYTES);
    private static final Set<String> RESERVED = Set.of("task", "module", "channel", "type", "seq",
            "capability", "code", "slot", "file", "payload");
    private static final int MAX_STRING_BYTES = 128 * 1024;
    private static final int CHUNK_BYTES = MAX_STRING_BYTES / 4 * 3;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_INPUT_DEPTH)
                            .maxNameLength(32).maxStringLength(MAX_STRING_BYTES).maxNumberLength(10).build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES, JsonWriteFeature.WRITE_HEX_UPPER_CASE)
            .build();

    private final InputStream input;
    private final OutputStream output;
    private final MessageDigest inputs = digest();
    private final MessageDigest results = digest();
    private final Map<String, String> identity;
    private final LegacyProtocol legacy;
    private final Map<String, Capability> selected;
    private final int frameLimit;
    private final int byteLimit;
    private int received;
    private int sent;
    private int facts;
    private int problems;
    private int rejectedInputs;

    private WorkerMain(InputStream input, OutputStream output, CapabilityRegistry registry) throws IOException {
        this.input = new BufferedInputStream(input);
        this.output = output;
        Map<?, ?> hello = read(MAX_FRAME_BYTES);
        String task = text(hello, "task");
        String channel = text(hello, "channel");
        String module = text(hello, "module");
        require(UUID.fromString(task).toString().equals(task) && UUID.fromString(channel).toString().equals(channel)
                && module.matches("module_[0-9a-f]{64}"));
        identity = Map.of("task", task, "channel", channel, "module", module);
        frameLimit = number(hello, "frame_bytes");
        byteLimit = number(hello, "input_bytes");
        require(frameLimit <= MAX_FRAME_BYTES && byteLimit <= MAX_INPUT_BYTES && JSON.writeValueAsBytes(hello).length < frameLimit);
        if (hello.containsKey("protocol")) {
            validate(hello, "HELLO", 5);
            require(PROTOCOL.equals(hello.get("protocol")) && number(hello, "version") == VERSION);
            selected = registry.select(hello.get("capabilities"));
            legacy = null;
        } else {
            validate(hello, "HELLO", 4);
            require(number(hello, "worker_protocol") == LegacyProtocol.VERSION);
            legacy = new LegacyProtocol(text(hello, "capability"));
            selected = legacy.select(registry);
        }
    }

    /**
     * 不允许通过启动参数覆盖模块、输入或策略。失败时非零退出，禁止回显异常及通信内容
     */
    public static void main(String[] args) {
        int status = execute(args, System.in, System.out);
        if (status != 0) {
            System.exit(status);
        }
    }

    /**
     * 直接内存等由 Java 抛出的内存不足也使用受限 JVM 内存耗尽的退出码
     */
    static int execute(String[] args, InputStream input, PrintStream output) {
        try {
            require(args.length == 0);
            exchange(input, output);
            require(!output.checkError());
            return 0;
        } catch (OutOfMemoryError exhausted) {
            return MEMORY_EXIT;
        } catch (IOException | RuntimeException failure) {
            return 1;
        }
    }

    static void exchange(InputStream input, OutputStream output) throws IOException {
        exchange(input, output, CapabilityRegistry.BUILTIN);
    }

    static void exchange(InputStream input, OutputStream output, CapabilityRegistry registry) throws IOException {
        try {
            new WorkerMain(input, output, registry).run();
        } catch (InterruptedIOException cancelled) {
            throw new InterruptedIOException("工作进程已取消");
        } catch (RuntimeException | IOException failure) {
            throw new IOException("工作进程协议校验失败");
        }
    }

    private void run() throws IOException {
        send("READY", legacy != null ? legacy.ready() : Map.of("protocol", PROTOCOL, "version", VERSION,
                "java", Runtime.version().toString(), "capabilities",
                selected.keySet().stream().sorted().map(id -> List.of(id, selected.get(id).version())).toList()), null);
        Map<?, ?> begin = receive("BEGIN", 2);
        int count = number(begin, "files");
        int fileLimit = legacy == null ? MAX_FILES : LEGACY_MAX_FILES;
        require(count > 0 && count <= fileLimit && number(begin, "language") == 21);
        Set<String> files = new HashSet<>();
        List<Slot> slots = new ArrayList<>(count);
        int remaining = byteLimit;
        for (int index = 1; index <= count; index++) {
            Slot slot = readSlot(index, remaining);
            require(files.add(slot.file()));
            remaining -= slot.content().remaining();
            slots.add(slot);
        }
        Map<?, ?> seal = receive("SEAL", 1);
        require(remaining == 0 && finish(inputs).equals(seal.get("sha256")) && input.read() == -1);
        acknowledge(slots);
    }

    /**
     * 校验完整的分块序列和原文摘要。空文件也须提交一帧，非末块长度固定，避免碎片耗尽预算
     */
    private Slot readSlot(int index, int remaining) throws IOException {
        Map<?, ?> frame = receive("INPUT", 7);
        String file = text(frame, "file");
        String kind = text(frame, "kind");
        String sha = text(frame, "sha256");
        int length = number(frame, "bytes");
        int limit = INPUT_LIMITS.getOrDefault(kind, -1);
        require(file.matches("file_[0-9a-f]{64}") && length <= remaining && length <= limit);
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (true) {
            require(index == number(frame, "slot") && file.equals(frame.get("file"))
                    && kind.equals(frame.get("kind")) && sha.equals(frame.get("sha256"))
                    && length == number(frame, "bytes") && buffer.position() == number(frame, "offset"));
            String data = text(frame, "data");
            byte[] chunk = Base64.getDecoder().decode(data);
            require(chunk.length == Math.min(CHUNK_BYTES, buffer.remaining())
                    && Base64.getEncoder().encodeToString(chunk).equals(data));
            buffer.put(chunk);
            if (!buffer.hasRemaining()) {
                break;
            }
            frame = receive("INPUT", 7);
        }
        buffer.flip();
        MessageDigest hash = digest();
        hash.update(buffer.asReadOnlyBuffer());
        require(finish(hash).equals(sha));
        return new Slot(file, kind, buffer.asReadOnlyBuffer());
    }

    /**
     * 同类槽位按提取器分组。共享提取器只初始化一次，按输入槽位顺序输出并统一封口
     */
    private void acknowledge(List<Slot> slots) throws IOException {
        Map<String, List<Plan>> plans = new LinkedHashMap<>();
        for (Slot slot : slots) {
            check();
            if (!plans.containsKey(slot.kind())) {
                plans.put(slot.kind(), prepare(slot.kind(), slots));
            }
        }
        int completed = 0;
        for (Slot slot : slots) {
            check();
            int index = ++completed;
            List<Plan> active = plans.get(slot.kind());
            if (active.isEmpty()) {
                verify(slot, index);
            }
            for (Plan plan : active) {
                plan.prepared().emit(slot.file(), (type, id, code, payload) -> {
                    check();
                    require(plan.capabilities().contains(id));
                    Capability capability = selected.get(id);
                    require("FACT".equals(type) && capability.facts().contains(code)
                            || "PROBLEM".equals(type) && capability.problems().contains(code));
                    result(slot, index, type, id, code, payload);
                });
            }
            send("PROGRESS", Map.of("completed", completed), null);
        }
        send("DONE", Map.of("facts", facts, "problems", problems, "sha256", finish(results)), null);
    }

    /**
     * 按依赖顺序合并共享提取器的能力。每组只获得同类输入的独立只读游标，
     * 共同使用 Java 类型环境的能力因此只准备一次，彼此独立的提取器不会改变对方的读取位置
     */
    private List<Plan> prepare(String kind, List<Slot> slots) throws IOException {
        Map<Extractor, Set<String>> groups = new LinkedHashMap<>();
        for (Capability capability : selected.values()) {
            if (capability.inputKinds().contains(kind)) {
                Extractor extractor = legacy == null ? capability.extractor() : legacy.extractor(capability);
                groups.computeIfAbsent(extractor, key -> new LinkedHashSet<>()).add(capability.id());
            }
        }
        List<Plan> plans = new ArrayList<>();
        for (Map.Entry<Extractor, Set<String>> group : groups.entrySet()) {
            Map<String, ByteBuffer> sources = new LinkedHashMap<>();
            for (Slot slot : slots) {
                check();
                if (kind.equals(slot.kind())) {
                    sources.put(slot.file(), slot.content().asReadOnlyBuffer());
                }
            }
            Set<String> ids = Set.copyOf(group.getValue());
            plans.add(new Plan(ids, group.getKey().prepare(kind, Collections.unmodifiableMap(sources),
                    ids, WorkerMain::check)));
        }
        return plans;
    }

    private record Plan(Set<String> capabilities, Extractor.Prepared prepared) {}

    private static void check() {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException();
        }
    }

    private void verify(Slot slot, int index) throws IOException {
        int length;
        try {
            length = UTF_8.newDecoder().decode(slot.content().asReadOnlyBuffer()).length();
        } catch (CharacterCodingException invalid) {
            require(++rejectedInputs <= MAX_DIAGNOSTICS);
            result(slot, index, "PROBLEM", "INPUT", "INPUT_REJECTED", Map.of());
            return;
        }
        result(slot, index, "FACT", "INPUT", "INPUT_VERIFIED", Map.of("start", 0,
                "end", "JAVA".equals(slot.kind()) ? length : 0));
    }

    /**
     * 只对实际发送的事实和问题计数与摘要。槽位和文件身份始终由已封口的输入决定
     */
    private void result(Slot slot, int index, String type, String id, String code, Map<String, ?> payload)
            throws IOException {
        require(Collections.disjoint(RESERVED, payload.keySet()));
        Map<String, Object> fields = new TreeMap<>(Map.of("file", slot.file(), "slot", index, "code", code));
        if (legacy == null) {
            fields.put("capability", id);
            fields.put("payload", new TreeMap<>(payload));
        } else {
            fields.putAll(legacy.flatten(code, payload));
        }
        send(type, fields, results);
        if ("FACT".equals(type)) {
            facts++;
        } else {
            problems++;
        }
    }

    private record Slot(String file, String kind, ByteBuffer content) {}

    private Map<?, ?> receive(String type, int fields) throws IOException {
        Map<?, ?> frame = read(frameLimit);
        if ("CANCEL".equals(frame.get("type"))) {
            validate(frame, "CANCEL", 0);
            throw new InterruptedIOException();
        }
        validate(frame, type, fields);
        return frame;
    }

    private void validate(Map<?, ?> frame, String type, int fields) throws IOException {
        require(frame.size() == identity.size() + 2 + fields && type.equals(frame.get("type"))
                && frame.entrySet().containsAll(identity.entrySet()) && number(frame, "seq") == ++received);
    }

    /**
     * 单帧仅接受规范 ASCII JSON。二进制数据以 Base64 传入，换行符同时计入帧长和顺序摘要
     */
    private Map<?, ?> read(int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int next = input.read();
            require(bytes.size() < limit && next >= 0 && next < 128);
            if (next == '\n') {
                break;
            }
            bytes.write(next);
        }
        byte[] line = bytes.toByteArray();
        Map<?, ?> frame = JSON.readValue(line, Map.class);
        require(java.util.Arrays.equals(line, JSON.writeValueAsBytes(new TreeMap<>(frame))));
        if ("INPUT".equals(frame.get("type"))) {
            inputs.update(line);
            inputs.update((byte) '\n');
        }
        return frame;
    }

    private void send(String type, Map<String, ?> fields, MessageDigest digest) throws IOException {
        Map<String, Object> frame = new TreeMap<>(identity);
        frame.put("seq", ++sent);
        frame.put("type", type);
        frame.putAll(fields);
        byte[] line = JSON.writeValueAsBytes(frame);
        require(line.length < frameLimit);
        if (digest != null) {
            digest.update(line);
            digest.update((byte) '\n');
        }
        output.write(line);
        output.write('\n');
        output.flush();
    }

    private static int number(Map<?, ?> frame, String key) throws IOException {
        require(frame.get(key) instanceof Integer value && value >= 0);
        return (Integer) frame.get(key);
    }

    private static String text(Map<?, ?> frame, String key) throws IOException {
        require(frame.get(key) instanceof String);
        return (String) frame.get(key);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String finish(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException();
        }
    }
}
