package io.foliumprism.workspace.access;

import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.function.ToLongFunction;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 工作区与本机文件系统之间的内部契约。实现必须拒绝无法验证的访问，
 * 不允许退回到先检查路径再按名称读取的方式。
 */
public interface SecureFileAccess {

    /**
     * 物理目录身份由平台定义，工作区只比较其值，不解析平台字段。
     */
    interface Identity {}

    /**
     * 工作区校验过的根目录和访问要求。复验时沿用授权时的要求。
     */
    final class DirectoryRequest {

        public final Path path;
        public final boolean writable;

        DirectoryRequest(Path path, boolean writable) {
            this.path = path;
            this.writable = writable;
        }
    }

    /**
     * 只有工作区访问包能在校验路径和预算后构造读取请求。
     */
    final class ReadRequest {

        public final Path root;
        public final Identity expected;
        public final Path relative;
        public final int limit;

        ReadRequest(Path root, Identity expected, Path relative, int limit) {
            this.root = root;
            this.expected = expected;
            this.relative = relative;
            this.limit = limit;
        }
    }

    /**
     * 用平台已经核实的同一文件句柄读取，额外保留一个字节检测文件增长。
     * 只有读取长度与检查结果一致时才交付只读视图。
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
     * 检查物理目录及各级父目录，返回从上级到目标目录的非空身份链。
     * 临时与输出目录还须验证私有权限和写入能力。此操作不创建任何文件。
     *
     * @throws WorkspaceException 路径、权限或文件系统不能满足访问约束
     */
    List<Identity> inspect(DirectoryRequest request) throws WorkspaceException;

    /**
     * 核验授权根并从同一文件句柄检查、读取和复验普通文件，返回独立的只读副本。
     *
     * @throws WorkspaceException 发现链接、越界、身份变化、超限或无法核实的输入
     */
    ByteBuffer read(ReadRequest request) throws WorkspaceException;
}
