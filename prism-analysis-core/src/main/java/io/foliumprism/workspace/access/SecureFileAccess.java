package io.foliumprism.workspace.access;

import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.List;
import java.util.function.ToLongFunction;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 工作区与本机文件系统之间的内部契约。实现必须拒绝无法验证的访问，
 * 不允许退回到先检查路径再按名称读取的方式
 */
public interface SecureFileAccess {

    /**
     * 文件和目录的物理身份由平台定义，工作区只比较其值，不解析平台字段
     */
    interface Identity {}

    /**
     * 经过访问检查的目录或单链接普通文件。目录大小记为零，文件大小以字节为单位
     */
    record Entry(Identity identity, boolean directory, long size, FileVersion version) {}

    /**
     * 平台句柄观测的文件状态，包含修改时间，排除本次读取可能改变的访问时间
     */
    interface FileVersion {

        /**
         * 仅在平台有属主执行位时给出其值
         */
        default Boolean executable() {
            return null;
        }
    }

    /**
     * 由工作区访问包提供的授权根、根身份及非空相对路径
     */
    final class Lookup {

        public final Path root;
        public final Identity expected;
        public final Path relative;

        Lookup(Path root, Identity expected, Path relative) {
            this.root = root;
            this.expected = expected;
            this.relative = relative;
        }

        /**
         * 在首次查询前排除会改变解析基准或越过授权根的路径，避免把非法路径误报为缺失
         */
        public void validate() throws WorkspaceException {
            if (relative.getFileSystem() != FileSystems.getDefault() || relative.getRoot() != null
                    || relative.toString().isEmpty() || relative.startsWith("..")
                    || !relative.equals(relative.normalize())) {
                throw new WorkspaceException(INVALID_PATH);
            }
        }
    }

    /**
     * 同步处理单个未经筛选的子项名称。抛出异常时立即停止枚举并释放目录资源
     */
    @FunctionalInterface
    interface Visitor {

        /**
         * 在请求下一项目录数据前检查取消和授权，不执行文件访问
         */
        default void check() {}

        void visit(String name) throws WorkspaceException;
    }

    /**
     * 工作区校验过的根目录和访问要求。复验时沿用授权时的要求
     */
    final class DirectoryRequest {

        public final Path path;
        /**
         * 供应用独占的私有可写目录，允许创建文件和子目录
         */
        public final boolean writable;
        /**
         * 最近的现存父目录必须能创建子目录，父目录本身可以非私有
         */
        public final boolean createSubdirectory;

        DirectoryRequest(Path path, boolean writable) {
            this(path, writable, writable);
        }

        private DirectoryRequest(Path path, boolean writable, boolean createSubdirectory) {
            this.path = path;
            this.writable = writable;
            this.createSubdirectory = createSubdirectory;
        }

        DirectoryRequest forCreation() {
            return createSubdirectory ? this : new DirectoryRequest(path, writable, true);
        }
    }

    /**
     * 只有工作区访问包能在校验路径和预算后构造读取请求
     */
    final class ReadRequest {

        public final Path root;
        public final Identity expected;
        public final Path relative;
        public final int limit;
        private final Entry observed;

        ReadRequest(Path root, Identity expected, Path relative, int limit) {
            this(root, expected, relative, limit, null);
        }

        ReadRequest(Path root, Identity expected, Path relative, int limit, Entry observed) {
            this.observed = observed;
            this.root = root;
            this.expected = expected;
            this.relative = relative;
            this.limit = limit;
        }

        /**
         * 只能对通过发现核验的那份文件执行拷贝，禁止在两次路径检查之间读到替身
         */
        public void verify(Entry actual) throws WorkspaceException {
            if (observed != null && !observed.equals(actual)) {
                throw new WorkspaceException(CHANGED);
            }
        }
    }

    /**
     * 用平台已经核实的同一文件句柄读取，额外保留一个字节检测文件增长
     * 只有读取长度与检查结果一致时才交付只读视图
     *
     * @param size 文件句柄报告的字节数
     * @param limit 工作区批准的单文件字节上限
     * @param reader 一次读取操作，返回实际字节数，负数表示本机调用失败
     * @throws WorkspaceException 文件超限、读取失败或读取期间长度变化
     */
    static ByteBuffer copy(long size, int limit, ToLongFunction<byte[]> reader) throws WorkspaceException {
        if (size < 0 || size > limit || size >= Integer.MAX_VALUE) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        byte[] bytes = new byte[(int) size + 1];
        long count = reader.applyAsLong(bytes);
        if (count < 0) {
            throw new WorkspaceException(IO_FAILURE);
        }
        if (count != size) {
            throw new WorkspaceException(CHANGED);
        }
        return ByteBuffer.wrap(bytes, 0, (int) size).slice().asReadOnlyBuffer();
    }

    /**
     * 检查物理目录及各级父目录，返回从上级到目标目录的非空身份链
     * 临时与输出目录还须验证私有权限和写入能力。此操作不创建任何文件
     *
     * @throws WorkspaceException 路径、权限或文件系统不能满足访问约束
     */
    List<Identity> inspect(DirectoryRequest request) throws WorkspaceException;

    /**
     * 核验授权根及各级路径，只检查目录或普通文件的元数据
     *
     * @return 目标信息，仅在相对路径中有分量确实不存在时返回 {@code null}
     * @throws WorkspaceException 路径不安全、不可访问或无法复核
     */
    Entry lookup(Lookup request) throws WorkspaceException;

    /**
     * 通过已核实身份的目录句柄逐项交付直接子项名称，排除当前目录和上级目录
     * 名称本身不代表子项可信，访问子项须单独核验
     *
     * @param directory 先前检查得到的目标目录身份
     * @throws WorkspaceException 目录无法复核、枚举失败或访问者中止
     */
    void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException;

    /**
     * 核验授权根并从同一文件句柄检查、读取和复验普通文件，返回独立的只读副本
     *
     * @throws WorkspaceException 发现链接、越界、身份变化、超限或无法核实的输入
     */
    ByteBuffer read(ReadRequest request) throws WorkspaceException;
}
