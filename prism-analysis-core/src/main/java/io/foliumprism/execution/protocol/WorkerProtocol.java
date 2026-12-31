package io.foliumprism.execution.protocol;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.identity.CanonicalJson;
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
import java.util.regex.Pattern;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;

/**
 * 宿主与已隔离进程之间的一次模块交接。双方使用独立递增序号，单次会话使用随机通道标识
 * 只接受输入核验能力的封闭消息集合，握手不能代替宿主对系统限制的检查
 */
public final class WorkerProtocol {

    /**
     * 与公开交换格式独立，变更后须对发行物重新进行平台验收
     */
    public static final int VERSION = 1;
    private static final String CAPABILITY = "VERIFY_INPUT";
    private static final Pattern FILE = Pattern.compile("file_[0-9a-f]{64}");
    private static final Pattern MODULE = Pattern.compile("module_[0-9a-f]{64}");
    private static final Set<String> KINDS = Set.of("JAVA", "YAML", "PROPERTIES");

    /**
     * 分块编码后正好不超过协议的单字符串上限，单位为原始字节
     */
    private static final int CHUNK = 128 * 1024 / 4 * 3;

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
    public record Module(UUID task, String moduleId, List<Slot> slots) {

        public Module {
            Objects.requireNonNull(task);
            if (!MODULE.matcher(moduleId).matches() || slots.isEmpty() || slots.size() > FILES.maximum()) {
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

    private WorkerProtocol(Module module, InputStream fromWorker, OutputStream toWorker,
                           Runnable check, TaskBudget budget) {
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
        try {
            new WorkerProtocol(module, fromWorker, toWorker, check, budget).transfer(module.slots);
        } catch (WorkerException failure) {
            throw new WorkerException(failure.code());
        } catch (IOException failure) {
            throw new IOException("工作进程通信校验失败");
        }
    }

    private void transfer(List<Slot> slots) throws IOException {
        check.run();
        withinBudget(slots.size() <= budget.limit(FILES));
        int total = 0;
        for (Slot slot : slots) {
            int length = slot.content.remaining();
            withinBudget(length <= budget.limit("JAVA".equals(slot.kind) ? JAVA_BYTES : CONFIG_BYTES)
                    && budget.fits(INPUT_BYTES, total, length));
            total += length;
        }
        send("HELLO", Map.of("worker_protocol", VERSION, "capability", CAPABILITY,
                "input_bytes", total, "frame_bytes", budget.limit(FRAME_BYTES)), null);
        Map<?, ?> ready = receive();
        Object java = ready.get("java");
        require(java instanceof String version && compatibleRuntime(version));
        expect(ready, "READY", Map.of("worker_protocol", VERSION, "capability", CAPABILITY, "java", java));
        send("BEGIN", Map.of("language", 21, "files", slots.size()), null);
        MessageDigest digest = digest();
        int index = 0;
        for (Slot slot : slots) {
            writeSlot(++index, slot, digest);
        }
        send("SEAL", Map.of("sha256", finish(digest)), null);
        requests.close();
        verify(slots);
        check.run();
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
     * 每个槽位必须且只能有一个分类回执和对应的进度帧。当前版本的事实严格覆盖整个 Java 输入，
     * 配置仅允许零位置。以宿主重新解码得到的位置为准，未通过校验的帧不参与统计
     */
    private void verify(List<Slot> slots) throws IOException {
        MessageDigest digest = digest();
        int problems = 0;
        int index = 0;
        for (Slot slot : slots) {
            index++;
            Map<?, ?> frame = receive();
            if ("PROBLEM".equals(frame.get("type"))) {
                withinBudget(++problems <= budget.limit(DIAGNOSTICS));
                expect(frame, "PROBLEM", Map.of("file", slot.fileId, "slot", index, "code", "INPUT_REJECTED"));
            } else {
                int end = "JAVA".equals(slot.kind) ? SourceText.decode(slot.content()).length() : 0;
                expect(frame, "FACT", Map.of("file", slot.fileId, "slot", index,
                        "code", "INPUT_VERIFIED", "start", 0, "end", end));
            }
            digest.update(CanonicalJson.bytes(frame));
            digest.update((byte) '\n');
            expect(receive(), "PROGRESS", Map.of("completed", index));
        }
        expect(receive(), "DONE", Map.of("facts", index - problems, "problems", problems, "sha256", finish(digest)));
        require(responses.read() == -1 && problems == 0);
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
