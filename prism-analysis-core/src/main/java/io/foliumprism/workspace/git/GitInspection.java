package io.foliumprism.workspace.git;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅使用 JGit 的内存对象校验与树遍历，不构造仓库，不读取配置、钩子或对象库重定向
 */
final class GitInspection {

    private static final int MAX_METADATA_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REF_BYTES = 1024;
    private static final int MAX_OBJECT_HEADER_BYTES = 32;
    private static final int MAX_OBJECT_BYTES = 1024 * 1024;
    private static final int MAX_INFLATED_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PATH_CHARS = 1024 * 1024;
    private static final int NAME_LENGTH_MASK = 0xfff;
    private static final int INDEX_HEADER_BYTES = 12;
    private static final int ENTRY_HEADER_BYTES = 62;
    private static final int DIRC = 0x44495243;
    private static final Pattern INVALID_PATH = Pattern.compile("[<>:\"\\\\|?*\\p{Cc}]|[ .](/|$)");

    private final TaskBudget budget;
    private final GitState.Metadata metadata;
    private final Predicate<String> selected;
    private final ObjectChecker checker = new ObjectChecker();
    private final byte[] buffer = new byte[MAX_OBJECT_BYTES + 1];
    private final Map<String, Entry> entries = new TreeMap<>();
    private int inflated;
    private int visited;
    private int pathChars;

    GitInspection(GitState.Metadata metadata, Predicate<String> selected, TaskBudget budget) {
        this.budget = budget;
        this.metadata = metadata;
        this.selected = selected;
    }

    GitState inspect(Map<String, ByteBuffer> inputs)
            throws WorkspaceException, DataFormatException, CharacterCodingException, CorruptObjectException {
        String revision = revision();
        byte[] commit = object(revision, "commit");
        checker.checkCommit(null, commit);
        tree(ObjectId.fromString(commit, 5).name(), "", 0);
        index();
        for (String path : inputs.keySet()) {
            metadata.check();
            require(selected.test(path));
            entry(path);
        }
        List<List<String>> changes = new ArrayList<>();
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            metadata.check();
            String path = item.getKey();
            ByteBuffer bytes = inputs.get(path);
            String change = item.getValue().change(bytes, bytes == null ? null : metadata.executable(path));
            if (change != null) {
                changes.add(List.of(path, change));
            }
        }
        metadata.check();
        return new GitState("GIT", revision, !changes.isEmpty(), changes);
    }

    /**
     * 只接受分离的 HEAD 或一层本地分支指向，先验证每段再向宿主请求文件
     */
    private String revision() throws WorkspaceException, DataFormatException, CharacterCodingException {
        String head = ref("HEAD");
        if (head.startsWith("ref: refs/heads/")) {
            String branch = head.substring("ref: refs/heads/".length());
            String[] components = branch.split("/", -1);
            require(components.length <= ResourceLimit.DIRECTORY_DEPTH.maximum() && !branch.contains(".."));
            for (String component : components) {
                require(component.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]*")
                        && !component.endsWith(".") && !component.endsWith(".lock"));
            }
            head = ref("refs/heads/" + branch);
        }
        require(head.matches("[0-9a-f]{40}"));
        return head;
    }

    private String ref(String path) throws WorkspaceException, DataFormatException, CharacterCodingException {
        String value = US_ASCII.newDecoder().decode(read(path, MAX_REF_BYTES)).toString();
        return value.endsWith("\n") ? value.substring(0, value.length() - 1) : value;
    }

    private ByteBuffer read(String path, int limit) throws WorkspaceException, DataFormatException {
        metadata.check();
        ByteBuffer bytes = metadata.read(path);
        require(bytes != null && bytes.remaining() <= limit);
        return bytes.slice();
    }

    /**
     * 限制解压后的总量和每个对象的大小，校验 zlib 尾部、Git 类型、长度和完整对象名
     */
    private byte[] object(String id, String type) throws WorkspaceException, DataFormatException {
        ByteBuffer compressed = read("objects/" + id.substring(0, 2) + "/" + id.substring(2), MAX_METADATA_BYTES);
        int limit = Math.min(MAX_OBJECT_BYTES, MAX_INFLATED_BYTES - inflated);
        int size = 0;
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            while (!inflater.finished()) {
                metadata.check();
                int count = inflater.inflate(buffer, size, limit + 1 - size);
                require(count > 0 && size + count <= limit);
                size += count;
            }
            require(!compressed.hasRemaining());
        } finally {
            inflater.end();
        }
        inflated += size;
        int end = 0;
        while (end < size && end < MAX_OBJECT_HEADER_BYTES && buffer[end] != 0) {
            end++;
        }
        require(end < size && buffer[end] == 0
                && new String(buffer, 0, end, US_ASCII).equals(type + " " + (size - end - 1)));
        MessageDigest digest = Constants.newMessageDigest();
        digest.update(buffer, 0, size);
        require(ObjectId.fromRaw(digest.digest()).name().equals(id));
        return Arrays.copyOfRange(buffer, end + 1, size);
    }

    /**
     * 校验树结构后逐项解析路径，目录名不参与物理访问，子树只按对象标识读取
     */
    private void tree(String id, String prefix, int depth)
            throws WorkspaceException, DataFormatException, CharacterCodingException, CorruptObjectException {
        require(depth <= ResourceLimit.DIRECTORY_DEPTH.maximum());
        byte[] bytes = object(id, "tree");
        checker.checkTree(null, bytes);
        CanonicalTreeParser parser = new CanonicalTreeParser();
        parser.reset(bytes);
        for (; !parser.eof(); parser.next(1)) {
            metadata.check();
            require(++visited <= budget.limit(ResourceLimit.ENTRIES) && parser.getEntryPathLength() < NAME_LENGTH_MASK);
            String path = prefix + UTF_8.newDecoder().decode(
                    ByteBuffer.wrap(parser.getEntryPathBuffer(), 0, parser.getEntryPathLength()));
            checkPath(path);
            int mode = parser.getEntryRawMode();
            if (mode == FileMode.TREE.getBits()) {
                tree(parser.getEntryObjectId().name(), path + "/", depth + 1);
            } else if (selectedFile(path, mode)) {
                Entry entry = entry(path);
                require(entry.head == null);
                entry.head = parser.getEntryObjectId();
                entry.headMode = mode;
            }
        }
    }

    /**
     * 只解析 Git 索引 v2，核对校验和、顺序、合并阶段与八字节对齐
     * 仅跳过大写字母开头的可选扩展，分片和稀疏索引不推断为完整索引
     *
     * @see <a href="https://git-scm.com/docs/gitformat-index">Git 索引格式</a>
     */
    private void index() throws WorkspaceException, DataFormatException, CharacterCodingException, CorruptObjectException {
        ByteBuffer data = read("index", MAX_METADATA_BYTES);
        int size = data.remaining() - Constants.OBJECT_ID_LENGTH;
        require(size >= INDEX_HEADER_BYTES);
        MessageDigest digest = Constants.newMessageDigest();
        digest.update(data.slice(0, size));
        require(data.slice(size, Constants.OBJECT_ID_LENGTH).equals(ByteBuffer.wrap(digest.digest())));
        data.limit(size);
        require(data.getInt() == DIRC && data.getInt() == 2);
        int count = data.getInt();
        require(count >= 0 && count <= budget.limit(ResourceLimit.ENTRIES));
        byte[] previous = {};
        int lastStage = 0;
        for (int i = 0; i < count; i++) {
            metadata.check();
            require(data.remaining() >= ENTRY_HEADER_BYTES);
            int start = data.position();
            // 只取固定偏移处的文件模式与对象名，时间、大小等缓存字段不能证明原文相同
            int mode = data.getInt(start + 24);
            data.position(start + 40);
            byte[] id = new byte[Constants.OBJECT_ID_LENGTH];
            data.get(id);
            int flags = Short.toUnsignedInt(data.getShort());
            int stage = (flags >>> 12) & 3;
            int length = flags & NAME_LENGTH_MASK;
            require((flags & 0x4000) == 0 && length > 0 && length < NAME_LENGTH_MASK && data.remaining() > length);
            byte[] name = new byte[length];
            data.get(name);
            do {
                require(data.hasRemaining() && data.get() == 0);
            } while ((data.position() - start) % 8 != 0);
            int order = Arrays.compareUnsigned(previous, name);
            require(order < 0 || (order == 0 && lastStage > 0 && stage > lastStage));
            previous = name;
            lastStage = stage;
            checker.checkPath(name, 0, name.length);
            String path = UTF_8.newDecoder().decode(ByteBuffer.wrap(name)).toString();
            checkPath(path);
            ObjectId object = ObjectId.fromRaw(id);
            require(!object.equals(ObjectId.zeroId()));
            if (selectedFile(path, mode)) {
                Entry entry = entry(path);
                entry.conflict = stage != 0;
                entry.staged = object;
                entry.stagedMode = mode;
            }
        }
        while (data.hasRemaining()) {
            metadata.check();
            require(data.remaining() >= 8);
            int first = data.getInt() >>> 24;
            int length = data.getInt();
            require(first >= 'A' && first <= 'Z' && length >= 0 && length <= data.remaining());
            data.position(data.position() + length);
        }
    }

    /**
     * 整体结构必须合法。未选中的链接和子模块可以略过，但不能按普通文件比较
     */
    private boolean selectedFile(String path, int mode) throws DataFormatException {
        boolean regular = mode == FileMode.REGULAR_FILE.getBits() || mode == FileMode.EXECUTABLE_FILE.getBits();
        require(regular || mode == FileMode.SYMLINK.getBits() || mode == FileMode.GITLINK.getBits());
        if (!selected.test(path)) {
            return false;
        }
        require(regular);
        return true;
    }

    private static void checkPath(String path) throws DataFormatException {
        require(path.length() < NAME_LENGTH_MASK && !INVALID_PATH.matcher(path).find());
    }

    private Entry entry(String path) throws DataFormatException {
        Entry entry = entries.get(path);
        if (entry == null) {
            pathChars += path.length();
            require(entries.size() < budget.limit(ResourceLimit.FILES) && pathChars <= MAX_PATH_CHARS);
            entry = new Entry();
            entries.put(path, entry);
        }
        return entry;
    }

    private static ObjectId blob(ByteBuffer bytes) {
        MessageDigest digest = Constants.newMessageDigest();
        digest.update(("blob " + bytes.remaining() + "\0").getBytes(US_ASCII));
        digest.update(bytes.asReadOnlyBuffer());
        return ObjectId.fromRaw(digest.digest());
    }

    private static void require(boolean valid) throws DataFormatException {
        if (!valid) {
            throw new DataFormatException();
        }
    }

    private static final class Entry {

        private ObjectId head;
        private int headMode;
        private ObjectId staged;
        private int stagedMode;
        private boolean conflict;

        /**
         * 冲突优先。暂存后工作树又恢复至提交内容，仍保留暂存差异
         */
        private String change(ByteBuffer bytes, Boolean executable) {
            if (conflict) {
                return "CONFLICT";
            }
            if (bytes == null) {
                return "DELETED";
            }
            if (head == null) {
                return staged == null ? "UNTRACKED" : "ADDED";
            }
            boolean modeChanged = executable != null && executable != (headMode == FileMode.EXECUTABLE_FILE.getBits());
            if (modeChanged || headMode != stagedMode || !head.equals(staged) || !head.equals(blob(bytes))) {
                return "MODIFIED";
            }
            return null;
        }
    }
}
