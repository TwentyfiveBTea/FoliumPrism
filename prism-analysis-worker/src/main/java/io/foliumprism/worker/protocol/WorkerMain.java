package io.foliumprism.worker.protocol;

import io.foliumprism.worker.config.ConfigProjection;
import io.foliumprism.worker.java.JavaProjection;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 每个受限进程只接收一个模块。封口后只按槽位访问内存副本，不接收任何宿主路径
 * 按握手能力选择输入核验、配置提取、模块内 Java 与配置联合提取及可选的 MVC 和 Feign 证据
 */
public final class WorkerMain {

    private static final String MVC = "MVC_V1";
    private static final String FEIGN = "FEIGN_V1";
    private static final int MEMORY_EXIT = 3;
    private static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_INPUT_BYTES = 128 * 1024 * 1024;
    private static final int MAX_DIAGNOSTICS = 5_000;
    private static final int MAX_FILES = 10_000;
    private static final int JAVA_BYTES = 2 * 1024 * 1024;
    private static final int CONFIG_BYTES = 256 * 1024;
    static final Map<String, Integer> INPUT_LIMITS = Map.of("JAVA", JAVA_BYTES, "YAML", CONFIG_BYTES,
            "PROPERTIES", CONFIG_BYTES);
    private static final int MAX_STRING_BYTES = 128 * 1024;
    private static final int CHUNK_BYTES = MAX_STRING_BYTES / 4 * 3;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1)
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
    private final Map<String, String> identity;
    private final String capability;
    private final int frameLimit;
    private final int byteLimit;
    private int received;
    private int sent;

    private WorkerMain(InputStream input, OutputStream output) throws IOException {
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
        validate(hello, "HELLO", 4);
        capability = text(hello, "capability");
        require(Set.of("VERIFY_INPUT", "CONFIG_V1", "PROJECT_V1", MVC, FEIGN).contains(capability)
                && number(hello, "worker_protocol") == 1);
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
        try {
            new WorkerMain(input, output).run();
        } catch (InterruptedIOException cancelled) {
            throw new InterruptedIOException("工作进程已取消");
        } catch (RuntimeException | IOException failure) {
            throw new IOException("工作进程协议校验失败");
        }
    }

    private void run() throws IOException {
        send("READY", Map.of("worker_protocol", 1, "capability", capability,
                "java", Runtime.version().toString()), null);
        Map<?, ?> begin = receive("BEGIN", 2);
        int count = number(begin, "files");
        require(count > 0 && count <= MAX_FILES && number(begin, "language") == 21);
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
     * 封口后才能在同一类型环境解析模块内全部 Java 文件。响应仍严格按输入槽位顺序输出
     */
    private void acknowledge(List<Slot> slots) throws IOException {
        boolean project = "PROJECT_V1".equals(capability) || MVC.equals(capability) || FEIGN.equals(capability);
        Map<String, JavaProjection> language = project ? analyze(slots) : Map.of();
        MessageDigest results = digest();
        int completed = 0;
        int problems = 0;
        int rejectedInputs = 0;
        int facts = 0;
        for (Slot slot : slots) {
            completed++;
            if (project && "JAVA".equals(slot.kind())) {
                JavaProjection projection = language.get(slot.file());
                if (projection.failed()) {
                    problems++;
                    send("PROBLEM", Map.of("code", "JAVA_REJECTED", "slot", completed, "file", slot.file(),
                            "reason", "SYNTAX_ERROR"), results);
                } else {
                    language(slot, completed, projection, results);
                    facts += projection.declarations().size() + projection.calls().size()
                            + projection.annotations().size() + 1;
                }
            } else if ((project || "CONFIG_V1".equals(capability)) && !"JAVA".equals(slot.kind())) {
                ConfigProjection projection = ConfigProjection.read(slot.kind(), slot.content(), WorkerMain::check);
                if (projection.problem() != null) {
                    // 每份配置至多一条拒绝帧，不占用致命输入拒绝额度
                    problems++;
                    send("PROBLEM", Map.of("code", "CONFIG_REJECTED", "slot", completed, "file", slot.file(),
                            "reason", projection.problem()), results);
                } else {
                    configuration(slot, completed, projection, results);
                    facts += projection.fields().size() + 1;
                }
            } else if (verify(slot, completed, results)) {
                facts++;
            } else {
                require(++rejectedInputs <= MAX_DIAGNOSTICS);
                problems++;
                send("PROBLEM", Map.of("code", "INPUT_REJECTED", "slot", completed, "file", slot.file()), results);
            }
            send("PROGRESS", Map.of("completed", completed), null);
        }
        send("DONE", Map.of("facts", facts, "problems", problems, "sha256", finish(results)), null);
    }

    private static void check() {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException();
        }
    }

    private Map<String, JavaProjection> analyze(List<Slot> slots) throws IOException {
        Map<String, ByteBuffer> sources = new LinkedHashMap<>();
        for (Slot slot : slots) {
            if ("JAVA".equals(slot.kind())) {
                sources.put(slot.file(), slot.content().asReadOnlyBuffer());
            }
        }
        Map<String, JavaProjection> result = switch (capability) {
            case FEIGN -> JavaProjection.readFeign(sources, WorkerMain::check);
            case MVC -> JavaProjection.readMvc(sources, WorkerMain::check);
            default -> JavaProjection.read(sources, WorkerMain::check);
        };
        require(result.keySet().equals(sources.keySet()));
        return result;
    }

    /**
     * 声明和调用各占一帧。引用只携带本模块逻辑文件标识和声明序号，不传源码片段或 JDT 对象
     */
    private void language(Slot slot, int index, JavaProjection projection, MessageDigest digest) throws IOException {
        for (JavaProjection.Declaration declaration : projection.declarations()) {
            check();
            Map<String, Object> data = new TreeMap<>(Map.of("file", slot.file(), "slot", index,
                    "code", "JAVA_DECLARATION",
                    "kind", declaration.kind(), "owner", declaration.owner(), "name", declaration.name(),
                    "signature", declaration.signature(), "binding", declaration.binding(),
                    "start", declaration.start(), "end", declaration.end()));
            data.put("evidence", List.of(declaration.evidenceStart(), declaration.evidenceEnd()));
            send("FACT", data, digest);
        }
        for (JavaProjection.Call call : projection.calls()) {
            check();
            Map<String, Object> data = new TreeMap<>(Map.of("file", slot.file(), "slot", index, "code", "JAVA_CALL",
                    "caller", call.caller(), "ordinal", call.ordinal(), "receiver", call.receiver(),
                    "name", call.name(), "arguments", call.arguments(), "start", call.start(), "end", call.end()));
            data.put("reason", call.reason());
            data.put("anchor", call.anchor().stream().map(step -> List.of(step.role(), step.index())).toList());
            data.put("targets", call.targets().stream().map(target -> List.of(target.file(), target.declaration())).toList());
            send("FACT", data, digest);
        }
        Map<String, Object> end = new TreeMap<>(Map.of("file", slot.file(), "slot", index, "code", "JAVA_END",
                "declarations", projection.declarations().size(), "calls", projection.calls().size(),
                "diagnostics", projection.diagnostics()));
        if (MVC.equals(capability) || FEIGN.equals(capability)) {
            for (JavaProjection.MvcAnnotation item : projection.annotations()) {
                annotation(slot, index, item, digest);
            }
            end.put("annotations", projection.annotations().size());
        }
        send("FACT", end, digest);
    }

    /**
     * 注解帧只携带白名单名称和同文件原文区间，属性及叶子顺序保持不变
     */
    private void annotation(Slot slot, int index, JavaProjection.MvcAnnotation item, MessageDigest digest)
            throws IOException {
        check();
        List<List<?>> attributes = new ArrayList<>();
        for (JavaProjection.Attribute attribute : item.attributes()) {
            check();
            attributes.add(List.of(attribute.key(), attribute.start(), attribute.end(), attribute.form(),
                    attribute.leaves().stream().map(range -> List.of(range.start(), range.end())).toList()));
        }
        JavaProjection.Range source = item.source();
        send("FACT", Map.of("file", slot.file(), "slot", index, "code", "MVC_ANNOTATION",
                "declaration", item.declaration(), "annotation", item.annotation(),
                "start", item.start(), "end", item.end(),
                "source", source == null ? List.of() : List.of(source.start(), source.end()),
                "attributes", attributes), digest);
    }

    private boolean verify(Slot slot, int completed, MessageDigest results) throws IOException {
        try {
            int length = UTF_8.newDecoder().decode(slot.content().asReadOnlyBuffer()).length();
            send("FACT", Map.of("code", "INPUT_VERIFIED", "slot", completed, "file", slot.file(),
                    "start", 0, "end", "JAVA".equals(slot.kind()) ? length : 0), results);
            return true;
        } catch (CharacterCodingException invalid) {
            return false;
        }
    }

    /**
     * 每条声明独占一帧。文件结束事实覆盖空投影并封闭声明数量，拒绝时不发送部分字段
     */
    private void configuration(Slot slot, int index, ConfigProjection projection, MessageDigest results)
            throws IOException {
        for (ConfigProjection.Field field : projection.fields()) {
            Map<String, Object> data = new TreeMap<>(Map.of("code", "CONFIG_FIELD", "slot", index,
                    "file", slot.file(), "key", "spring.application.name", "ordinal", field.ordinal(),
                    "state", field.state(), "reason", field.reason(), "start", field.start(), "end", field.end()));
            if (field.publicValue() != null) {
                data.put("value", field.publicValue());
            }
            send("FACT", data, results);
        }
        send("FACT", Map.of("code", "CONFIG_END", "slot", index, "file", slot.file(),
                "count", projection.fields().size()), results);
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
