package io.foliumprism.execution.protocol;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.enums.WorkerCapability;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.SourceText;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;

/**
 * 宿主与已隔离进程之间的一次模块交接。双方使用独立递增序号，单次会话使用随机通道标识
 * 只接受本次协商能力的封闭消息集合，握手不能代替宿主对系统限制的检查
 */
public final class WorkerProtocol {

    /**
     * 与公开交换格式独立，变更后须对发行物重新进行平台验收
     */
    public static final int VERSION = 1;
    private static final Pattern FILE = Pattern.compile("file_[0-9a-f]{64}");
    private static final Pattern MODULE = Pattern.compile("module_[0-9a-f]{64}");
    private static final Set<String> EXTENDED_ANNOTATIONS = Set.of(
            "FeignClient", "PutMapping", "DeleteMapping", "PatchMapping");
    private static final Set<String> KINDS = Set.of("JAVA", "YAML", "PROPERTIES");

    // 字段、位置与集合项的保留开销，公开字符串另按 UTF-16 上界计费
    private static final long FIELD_OVERHEAD_BYTES = 256;
    private static final long JAVA_RECORD_OVERHEAD_BYTES = 512;
    private static final long JAVA_RETAINED_BYTES_PER_FRAME_BYTE = 8;

    /**
     * 分块编码后正好不超过协议的单字符串上限，单位为原始字节
     */
    private static final int CHUNK = 128 * 1024 / 4 * 3;

    private final WorkerCapability capability;
    private final InputStream responses;
    private final OutputStream requests;
    private final Runnable check;
    private final TaskBudget budget;
    private final Map<String, String> identity;
    private int sent;
    private int received;

    /**
     * 由宿主绑定到当前任务私有副本的槽位。只读输入必须来自独占且已冻结的缓冲区
     * 对可写输入额外复制，任何调用者只能取得独立的只读游标
     */
    public record Slot(String fileId, String kind, ByteBuffer content) {

        public Slot {
            if (!FILE.matcher(fileId).matches() || !KINDS.contains(kind)
                    || content.remaining() > ("JAVA".equals(kind) ? JAVA_BYTES : CONFIG_BYTES).maximum()) {
                throw new IllegalArgumentException("无效的工作进程输入");
            }
            content = content.isReadOnly() ? content.slice().asReadOnlyBuffer()
                    : ByteBuffer.allocate(content.remaining()).put(content.duplicate()).flip().asReadOnlyBuffer();
        }

        @Override
        public ByteBuffer content() {
            return content.asReadOnlyBuffer();
        }

        @Override
        @JsonValue
        public String toString() {
            return "输入内容已省略";
        }
    }

    /**
     * 单次交接的完整输入，槽位编号从一开始并严格对应列表顺序
     */
    public record Module(UUID task, String moduleId, List<Slot> slots, WorkerCapability capability) {

        /**
         * 请求配置、Java 和控制器映射证据。与原有配置及 Java 工程能力分别协商
         */
        public static Module mvc(UUID task, String moduleId, List<Slot> slots) {
            return new Module(task, moduleId, slots, WorkerCapability.MVC_V1);
        }

        /**
         * 交付同一模块的服务端与客户端声明，旧能力不能接收 Feign 记录
         */
        public static Module feign(UUID task, String moduleId, List<Slot> slots) {
            return new Module(task, moduleId, slots, WorkerCapability.FEIGN_V1);
        }

        public Module(UUID task, String moduleId, List<Slot> slots, boolean extractConfig, boolean extractJava) {
            this(task, moduleId, slots, extractJava ? WorkerCapability.PROJECT_V1
                    : extractConfig ? WorkerCapability.CONFIG_V1 : WorkerCapability.VERIFY_INPUT);
            if (extractJava && !extractConfig) {
                throw new IllegalArgumentException("无效的工作进程能力");
            }
        }

        public boolean extractConfig() {
            return capability != WorkerCapability.VERIFY_INPUT;
        }

        public boolean extractJava() {
            return capability == WorkerCapability.FEIGN_V1 || capability == WorkerCapability.MVC_V1
                    || capability == WorkerCapability.PROJECT_V1;
        }

        public static Module project(UUID task, String moduleId, List<Slot> slots) {
            return new Module(task, moduleId, slots, true, true);
        }

        public Module(UUID task, String moduleId, List<Slot> slots, boolean extractConfig) {
            this(task, moduleId, slots, extractConfig, false);
        }

        public Module(UUID task, String moduleId, List<Slot> slots) {
            this(task, moduleId, slots, false);
        }

        public Module {
            Objects.requireNonNull(task);
            Objects.requireNonNull(capability);
            if (!MODULE.matcher(moduleId).matches()
                    || slots.isEmpty() || slots.size() > FILES.maximum()) {
                throw new IllegalArgumentException("无效的工作进程模块");
            }
            slots = List.copyOf(slots);
            Set<String> ids = new HashSet<>();
            long total = 0;
            for (Slot slot : slots) {
                total += slot.content.remaining();
                if (!ids.add(slot.fileId) || total > INPUT_BYTES.maximum()) {
                    throw new IllegalArgumentException("输入重复或超过总量");
                }
            }
        }
    }

    /**
     * 已核验并正常退出的单模块响应，不含通信句柄和私有副本
     */
    public record Delivery(long logBytes, Map<String, FileFingerprint> projections, Map<String, JavaFacts> javaFacts) {

        public Delivery(long logBytes, Map<String, FileFingerprint> projections) {
            this(logBytes, projections, Map.of());
        }

        public Delivery {
            projections = Map.copyOf(projections);
            javaFacts = Map.copyOf(javaFacts);
        }
    }

    private WorkerProtocol(Module module, InputStream fromWorker, OutputStream toWorker,
                           Runnable check, TaskBudget budget) {
        capability = module.capability();
        this.responses = new BufferedInputStream(fromWorker);
        this.requests = toWorker;
        this.check = check;
        this.budget = budget;
        this.identity = Map.of("task", module.task.toString(), "channel", UUID.randomUUID().toString(),
                "module", module.moduleId);
    }

    /**
     * 使用宿主默认预算完成输入核验
     */
    public static void exchange(Module module, InputStream fromWorker, OutputStream toWorker, Runnable check)
            throws IOException {
        exchange(module, fromWorker, toWorker, check, TaskBudget.defaults());
    }

    /**
     * 按收紧的任务预算逐帧交接，发送封口后关闭写端，核对尾帧并等待读端 EOF
     * 只有本方法成功且进程管理者确认正常退出，交接才算完成。进程管理者同时负责超时、撤权中断和回收
     *
     * @param check 宿主对任务权限、策略及期限的检查，运行时异常原样传播
     * @throws IOException 通信失败、协议异常或输入被拒绝，不暴露进程返回的原始消息
     */
    public static void exchange(Module module, InputStream fromWorker, OutputStream toWorker, Runnable check,
                                TaskBudget budget) throws IOException {
        collect(module, fromWorker, toWorker, check, budget);
    }

    /**
     * 完整核验后按逻辑文件标识返回配置投影。仅在进程正常退出并完成监督后才可交付
     *
     * @throws IOException 输入、响应、计数或摘要不符合协商契约
     */
    public static Map<String, FileFingerprint> collect(Module module, InputStream fromWorker, OutputStream toWorker,
                                                        Runnable check, TaskBudget budget) throws IOException {
        return collect(module, fromWorker, toWorker, check, budget, bytes -> true);
    }

    /**
     * 在协议线程保留每条投影前，经任务账本同步申请宿主共享额度，失败立即中止
     */
    public static Map<String, FileFingerprint> collect(Module module, InputStream fromWorker, OutputStream toWorker,
                                                        Runnable check, TaskBudget budget, LongPredicate reserve)
            throws IOException {
        return analyze(module, fromWorker, toWorker, check, budget, reserve).projections();
    }

    /**
     * 同模块的 Java 与配置投影一起核验，调用者在监督结束后补记日志字节数
     */
    public static Delivery analyze(Module module, InputStream fromWorker, OutputStream toWorker,
                                   Runnable check, TaskBudget budget, LongPredicate reserve) throws IOException {
        try {
            return new WorkerProtocol(module, fromWorker, toWorker, check, budget).transfer(module.slots, reserve);
        } catch (WorkerException failure) {
            throw new WorkerException(failure.code());
        } catch (IOException failure) {
            throw new IOException("工作进程通信校验失败");
        }
    }

    private Delivery transfer(List<Slot> slots, LongPredicate reserve) throws IOException {
        check.run();
        withinBudget(slots.size() <= budget.limit(FILES));
        int total = 0;
        for (Slot slot : slots) {
            int length = slot.content.remaining();
            withinBudget(length <= budget.limit("JAVA".equals(slot.kind) ? JAVA_BYTES : CONFIG_BYTES)
                    && budget.fits(INPUT_BYTES, total, length));
            total += length;
        }
        send("HELLO", Map.of("worker_protocol", VERSION, "capability", capability.name(),
                "input_bytes", total, "frame_bytes", budget.limit(FRAME_BYTES)), null);
        Map<?, ?> ready = receive();
        Object java = ready.get("java");
        require(java instanceof String version && compatibleRuntime(version));
        expect(ready, "READY", Map.of("worker_protocol", VERSION, "capability", capability.name(), "java", java));
        send("BEGIN", Map.of("language", 21, "files", slots.size()), null);
        MessageDigest digest = digest();
        int index = 0;
        for (Slot slot : slots) {
            writeSlot(++index, slot, digest);
        }
        send("SEAL", Map.of("sha256", finish(digest)), null);
        requests.close();
        Delivery delivery = verify(slots, reserve);
        check.run();
        return delivery;
    }

    /**
     * 允许宿主和分装运行时独立更新。完整性由启动前的程序核验保证，握手只判断协议兼容性
     */
    private static boolean compatibleRuntime(String version) {
        if (version.length() > 128) {
            return false;
        }
        try {
            Runtime.Version runtime = Runtime.Version.parse(version);
            return runtime.feature() == 21 && runtime.pre().isEmpty();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void writeSlot(int index, Slot slot, MessageDigest digest) throws IOException {
        ByteBuffer content = slot.content();
        String sha = CanonicalJson.raw(content);
        int length = content.remaining();
        do {
            int offset = content.position();
            byte[] chunk = new byte[Math.min(CHUNK, content.remaining())];
            content.get(chunk);
            send("INPUT", Map.of("file", slot.fileId, "slot", index, "kind", slot.kind, "bytes", length,
                    "offset", offset, "sha256", sha, "data", Base64.getEncoder().encodeToString(chunk)), digest);
        } while (content.hasRemaining());
    }

    /**
     * 每个槽位都要封闭并确认进度。文件级解析缺口可随已封存的模块交付，输入核验失败则拒绝
     */
    private Delivery verify(List<Slot> slots, LongPredicate reserve) throws IOException {
        long retained = 0;
        MessageDigest digest = digest();
        Map<String, FileFingerprint> projections = new TreeMap<>();
        Map<String, JavaFacts> files = new TreeMap<>();
        int problems = 0;
        int facts = 0;
        int retainedRecords = 0;
        int index = 0;
        int rejectedInputs = 0;
        for (Slot slot : slots) {
            index++;
            Map<?, ?> frame = receive();
            boolean feign = capability == WorkerCapability.FEIGN_V1;
            boolean mvc = feign || capability == WorkerCapability.MVC_V1;
            boolean java = (mvc || capability == WorkerCapability.PROJECT_V1) && "JAVA".equals(slot.kind);
            boolean config = capability != WorkerCapability.VERIFY_INPUT && !"JAVA".equals(slot.kind);
            if ("PROBLEM".equals(frame.get("type"))) {
                // 文件拒绝帧按槽位有界，全部纳入摘要与计数，展示截断由任务回执负责
                problems++;
                if (java) {
                    expect(frame, "PROBLEM", Map.of("file", slot.fileId, "slot", index,
                            "code", "JAVA_REJECTED", "reason", "SYNTAX_ERROR"));
                    files.put(slot.fileId, new JavaFacts(List.of(), List.of(), List.of("SYNTAX_ERROR"), true));
                } else if (config && frame.get("reason") instanceof String reason) {
                    expect(frame, "PROBLEM", Map.of("file", slot.fileId, "slot", index,
                            "code", "CONFIG_REJECTED", "reason", reason));
                    projections.put(slot.fileId, ConfigReceipt.rejected(reason));
                } else {
                    expect(frame, "PROBLEM", Map.of("file", slot.fileId, "slot", index, "code", "INPUT_REJECTED"));
                    withinBudget(++rejectedInputs <= budget.limit(DIAGNOSTICS));
                }
            } else if (java) {
                JavaReceipt receipt = new JavaReceipt(identity.get("module"), slot);
                while ("JAVA_DECLARATION".equals(frame.get("code")) || "JAVA_CALL".equals(frame.get("code"))
                        || mvc && "MVC_ANNOTATION".equals(frame.get("code"))) {
                    withinBudget(++retainedRecords <= budget.limit(RECORDS));
                    if (frame.get("targets") instanceof List<?> targets) {
                        withinBudget(targets.size() <= budget.limit(OPTIONS));
                    }
                    // 嵌套列表、坐标、目标引用与解码字符串按规范帧长度保守计费
                    long bytes = JAVA_RECORD_OVERHEAD_BYTES
                            + JAVA_RETAINED_BYTES_PER_FRAME_BYTE * CanonicalJson.bytes(frame).length;
                    if ("MVC_ANNOTATION".equals(frame.get("code"))) {
                        if (!feign && frame.get("annotation") instanceof String name
                                && EXTENDED_ANNOTATIONS.contains(name)) {
                            throw new IOException();
                        }
                        bytes += MvcReceipt.retainedBytes(frame);
                    }
                    withinBudget(budget.fits(MEMORY_BYTES, retained, bytes) && reserve.test(bytes));
                    retained += bytes;
                    Map<String, Object> payload = new TreeMap<>();
                    frame.forEach((key, value) -> payload.put(key.toString(), value));
                    payload.keySet().removeAll(identity.keySet());
                    payload.remove("seq");
                    payload.remove("type");
                    expect(frame, "FACT", payload);
                    receipt.accept(payload, index);
                    update(digest, frame);
                    facts++;
                    frame = receive();
                }
                JavaFacts parsed = receipt.finish(frame.get("diagnostics"));
                Map<String, Object> end = new TreeMap<>(Map.of("file", slot.fileId, "slot", index, "code", "JAVA_END",
                        "declarations", parsed.declarations().size(), "calls", parsed.calls().size(),
                        "diagnostics", parsed.diagnostics()));
                if (mvc) {
                    end.put("annotations", parsed.annotations().size());
                }
                expect(frame, "FACT", end);
                files.put(slot.fileId, parsed);
                facts++;
            } else if (config) {
                ConfigReceipt receipt = new ConfigReceipt(slot);
                while ("CONFIG_FIELD".equals(frame.get("code"))) {
                    withinBudget(++retainedRecords <= budget.limit(RECORDS));
                    long bytes = FIELD_OVERHEAD_BYTES;
                    if (frame.get("value") instanceof String value) {
                        bytes += (long) Character.BYTES * value.length();
                    }
                    withinBudget(budget.fits(MEMORY_BYTES, retained, bytes) && reserve.test(bytes));
                    retained += bytes;
                    facts++;
                    expect(frame, "FACT", receipt.accept(frame, index));
                    update(digest, frame);
                    frame = receive();
                }
                expect(frame, "FACT", Map.of("file", slot.fileId, "slot", index, "code", "CONFIG_END",
                        "count", receipt.count()));
                projections.put(slot.fileId, receipt.finish());
                facts++;
            } else {
                int end = "JAVA".equals(slot.kind) ? SourceText.decode(slot.content()).length() : 0;
                expect(frame, "FACT", Map.of("file", slot.fileId, "slot", index,
                        "code", "INPUT_VERIFIED", "start", 0, "end", end));
                facts++;
            }
            update(digest, frame);
            expect(receive(), "PROGRESS", Map.of("completed", index));
        }
        expect(receive(), "DONE", Map.of("facts", facts, "problems", problems, "sha256", finish(digest)));
        require(responses.read() == -1 && rejectedInputs == 0);
        JavaReceipt.link(files, check);
        return new Delivery(0, projections, files);
    }

    private static void update(MessageDigest digest, Map<?, ?> frame) {
        digest.update(CanonicalJson.bytes(frame));
        digest.update((byte) '\n');
    }

    private Map<String, Object> frame(String type, int seq, Map<String, ?> fields) {
        Map<String, Object> frame = new TreeMap<>(identity);
        frame.put("type", type);
        frame.put("seq", seq);
        frame.putAll(fields);
        return frame;
    }

    private void send(String type, Map<String, ?> fields, MessageDigest digest) throws IOException {
        byte[] line = CanonicalJson.bytes(frame(type, sent + 1, fields));
        withinBudget(line.length < budget.limit(FRAME_BYTES));
        if (digest != null) {
            digest.update(line);
            digest.update((byte) '\n');
        }
        try {
            check.run();
        } catch (RuntimeException stopped) {
            // 封口前尽力发送无输入的取消帧，管道阻塞和封口后的取消由进程监督者直接回收
            if (sent > 0) {
                try {
                    write(CanonicalJson.bytes(frame("CANCEL", sent + 1, Map.of())));
                } catch (IOException failure) {
                    stopped.addSuppressed(new IOException("工作进程取消通知失败"));
                }
            }
            throw stopped;
        }
        write(line);
        sent++;
    }

    private void write(byte[] line) throws IOException {
        requests.write(line);
        requests.write('\n');
        requests.flush();
    }

    private void expect(Map<?, ?> response, String type, Map<String, ?> fields) throws IOException {
        require(frame(type, ++received, fields).equals(response));
    }

    private Map<?, ?> receive() throws IOException {
        check.run();
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long limit = budget.limit(FRAME_BYTES);
        while (true) {
            int next = responses.read();
            withinBudget(line.size() < limit);
            require(next >= 0 && next != '\r');
            if (next == '\n') {
                break;
            }
            line.write(next);
        }
        try {
            if (CanonicalJson.parse(line.toByteArray()) instanceof Map<?, ?> value) {
                return value;
            }
        } catch (IllegalArgumentException failure) {
            throw new IOException("响应格式错误");
        }
        throw new IOException("响应类型错误");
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

    private static void withinBudget(boolean valid) throws WorkerException {
        if (!valid) {
            throw new WorkerException(RESOURCE_LIMIT);
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException();
        }
    }
}
