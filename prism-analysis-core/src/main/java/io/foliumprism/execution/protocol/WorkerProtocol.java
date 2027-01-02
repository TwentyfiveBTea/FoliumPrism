package io.foliumprism.execution.protocol;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.enums.WorkerCapability;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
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
    public static final int PRISM_LINK_VERSION = PrismLink.VERSION;

    /**
     * 仅用于旧版 worker_protocol 握手
     */
    public static final int VERSION = 1;
    private static final Pattern FILE = Pattern.compile("file_[0-9a-f]{64}");
    private static final Pattern MODULE = Pattern.compile("module_[0-9a-f]{64}");

    /**
     * 分块编码后正好不超过协议的单字符串上限，单位为原始字节
     */
    private static final int CHUNK = 128 * 1024 / 4 * 3;

    /**
     * 单个受限进程始终只接收一个完整模块，独立于宿主可授权的任务总输入量
     */
    public static final int MAX_MODULE_INPUT_BYTES = 128 * 1024 * 1024;
    private static final int MAX_MODULE_FILES = 20_000;

    private final WorkerCapability capability;
    private final AnalysisPlan plan;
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
            if (!FILE.matcher(fileId).matches() || !AnalysisPlan.supportsInput(kind)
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
    public record Module(UUID task, String moduleId, List<Slot> slots, WorkerCapability capability, AnalysisPlan plan) {

        /**
         * 新协议仅使用计划，旧能力标识只允许从兼容入口传入
         */
        public static Module prismLink(UUID task, String moduleId, List<Slot> slots, AnalysisPlan plan) {
            return new Module(task, moduleId, slots, null, plan);
        }

        public Module(UUID task, String moduleId, List<Slot> slots, WorkerCapability capability) {
            this(task, moduleId, slots, capability, capability.plan());
        }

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
            return plan.enabled().contains("CONFIG");
        }

        public boolean extractJava() {
            return plan.enabled().contains("JAVA");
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
            Objects.requireNonNull(plan);
            if (capability != null && !capability.plan().versions().equals(plan.versions())) {
                throw new IllegalArgumentException("旧协议能力与提取计划不一致");
            }
            long maxFiles = capability == null ? FILES.ceiling() : FILES.maximum();
            long maxBytes = capability == null ? INPUT_BYTES.ceiling() : MAX_MODULE_INPUT_BYTES;
            if (!MODULE.matcher(moduleId).matches() || slots.isEmpty() || slots.size() > maxFiles) {
                throw new IllegalArgumentException("无效的工作进程模块");
            }
            slots = List.copyOf(slots);
            Set<String> ids = new HashSet<>();
            long total = 0;
            for (Slot slot : slots) {
                total += slot.content.remaining();
                if (!ids.add(slot.fileId) || total > maxBytes) {
                    throw new IllegalArgumentException("输入重复或超过总量");
                }
            }
        }

        /**
         * 在启动进程前及发送握手前分别核对实际槽位与有效预算
         *
         * @param budget 宿主确认的有效任务预算
         * @return 本模块的净输入字节数
         * @throws WorkerException 超过任务或单进程上限
         */
        public int checkedInputBytes(TaskBudget budget) throws WorkerException {
            withinBudget(slots.size() <= MAX_MODULE_FILES && slots.size() <= budget.limit(FILES));
            int total = 0;
            for (Slot slot : slots) {
                int length = slot.content.remaining();
                withinBudget(length <= budget.limit("JAVA".equals(slot.kind) ? JAVA_BYTES : CONFIG_BYTES)
                        && budget.fits(INPUT_BYTES, total, length) && length <= MAX_MODULE_INPUT_BYTES - total);
                total += length;
            }
            return total;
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
        plan = module.plan();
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
     * 按有效任务预算逐帧交接，发送封口后关闭写端，核对尾帧并等待读端 EOF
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
            return new WorkerProtocol(module, fromWorker, toWorker, check, budget).transfer(module, reserve);
        } catch (WorkerException failure) {
            throw new WorkerException(failure.code());
        } catch (IOException failure) {
            throw new IOException("工作进程通信校验失败");
        }
    }

    private Delivery transfer(Module module, LongPredicate reserve) throws IOException {
        check.run();
        int total = module.checkedInputBytes(budget);
        List<Slot> slots = module.slots;
        Map<String, Object> contract = capability == null ? PrismLink.handshake(plan)
                : Map.of("worker_protocol", VERSION, "capability", capability.name());
        Map<String, Object> hello = new TreeMap<>(contract);
        hello.put("input_bytes", total);
        hello.put("frame_bytes", budget.limit(FRAME_BYTES));
        send("HELLO", hello, null);
        Map<?, ?> ready = receive().fields();
        Object java = ready.get("java");
        require(java instanceof String version && compatibleRuntime(version));
        Map<String, Object> accepted = new TreeMap<>(contract);
        accepted.put("java", java);
        expect(ready, "READY", accepted);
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
        FactDispatcher dispatcher = new FactDispatcher(identity.get("module"), plan, capability, budget, reserve);
        MessageDigest digest = digest();
        int problems = 0;
        int facts = 0;
        int index = 0;
        for (Slot slot : slots) {
            FactDispatcher.Receiver receiver = dispatcher.open(slot, ++index);
            boolean complete;
            do {
                Response response = receive();
                Map<?, ?> raw = response.fields();
                boolean problem = "PROBLEM".equals(raw.get("type"));
                Map<String, Object> fields = new TreeMap<>();
                raw.forEach((key, value) -> fields.put(key.toString(), value));
                fields.keySet().removeAll(identity.keySet());
                fields.remove("seq");
                fields.remove("type");
                expect(raw, problem ? "PROBLEM" : "FACT", fields);
                PrismLink.Fact fact = capability == null ? PrismLink.decode(plan, slot.kind(), fields)
                        : new PrismLink.Fact(null, fields);
                byte[] encoded = response.encoded();
                complete = receiver.accept(fact, problem, encoded.length);
                digest.update(encoded);
                digest.update((byte) '\n');
                if (problem) {
                    problems++;
                } else {
                    facts++;
                }
            } while (!complete);
            expect(receive().fields(), "PROGRESS", Map.of("completed", index));
        }
        expect(receive().fields(), "DONE", Map.of("facts", facts, "problems", problems, "sha256", finish(digest)));
        require(responses.read() == -1);
        return dispatcher.finish(check);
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

    private record Response(Map<?, ?> fields, byte[] encoded) {}

    /**
     * PrismLink 从首帧开始核对规范字节，摘要和计费复用同一份编码。旧协议仍按规范化结果计量
     */
    private Response receive() throws IOException {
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
            byte[] wire = line.toByteArray();
            if (CanonicalJson.parse(wire) instanceof Map<?, ?> value) {
                byte[] encoded = CanonicalJson.bytes(value);
                require(capability != null || Arrays.equals(wire, encoded));
                return new Response(value, encoded);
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

    static void withinBudget(boolean valid) throws WorkerException {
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
