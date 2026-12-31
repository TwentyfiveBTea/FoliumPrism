package io.foliumprism.workspace.platform.macos;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.platform.mac.SystemB.Statfs;
import com.sun.jna.ptr.PointerByReference;
import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.access.SecureFileAccess.DirectoryRequest;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.SecureFileAccess.Visitor;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.DarwinNative.Dirent;
import io.foliumprism.workspace.platform.macos.DarwinNative.LibC;
import io.foliumprism.workspace.platform.macos.DarwinNative.Stat;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static io.foliumprism.workspace.platform.macos.DarwinConstants.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 限于 macOS arm64 的本地 APFS。所有路径都从已打开的目录逐段解析，
 * 不把验证过的路径交回普通文件 API。其他平台没有经过验证的实现时拒绝访问
 */
final class DarwinHandle implements AutoCloseable {

    private record MacIdentity(int device, long inode, long birthSeconds, long birthNanos) implements Identity {}

    @FunctionalInterface
    private interface Operation<T> {

        T apply(DarwinHandle source, DarwinHandle child, Status status) throws WorkspaceException;
    }

    /**
     * 只比较身份、权限和版本，排除读取会改变的访问时间
     */
    private record Status(MacIdentity identity, int mode, int links, int owner, long size,
                          long modifiedSeconds, long modifiedNanos, long changedSeconds, long changedNanos)
            implements SecureFileAccess.FileVersion {

        @Override
        public Boolean executable() {
            return (mode & S_IXUSR) != 0;
        }

        Entry entry() {
            return new Entry(identity, directory(), directory() ? 0 : size, directory() ? null : this);
        }

        static Status from(Stat stat) {
            MacIdentity identity = new MacIdentity(stat.device, stat.inode, stat.birthSeconds, stat.birthNanos);
            return new Status(identity, Short.toUnsignedInt(stat.mode), Short.toUnsignedInt(stat.links),
                    stat.owner, stat.size, stat.modifiedSeconds, stat.modifiedNanos, stat.changedSeconds, stat.changedNanos);
        }

        void verify(Status actual) throws WorkspaceException {
            if (!equals(actual)) {
                throw new WorkspaceException(CHANGED);
            }
        }

        boolean directory() {
            return (mode & S_IFMT) == S_IFDIR;
        }
    }

    private final int fd;
    private final LibC lib;
    private Pointer stream;

    private DarwinHandle(LibC lib, int parent, String name, int flags) throws WorkspaceException {
        this.lib = lib;
        fd = lib.openat(parent, Native.toByteArray(name, UTF_8), O_NONBLOCK | O_NOFOLLOW_ANY | O_CLOEXEC | flags);
        if (fd < 0) {
            throw new WorkspaceException(Native.getLastError() == ELOOP ? LINK : INACCESSIBLE);
        }
    }

    static List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        try (DarwinHandle base = systemRoot()) {
            List<Identity> chain = new ArrayList<>();
            base.inspect(request, 0, chain);
            return List.copyOf(chain);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    static Entry lookup(Lookup request) throws WorkspaceException {
        return access(request.root, request.expected, request.relative, true,
                (source, child, status) -> status.entry());
    }

    static void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
        access(request.root, request.expected, request.relative, false, (source, child, status) -> {
            if (!status.directory() || !status.identity.equals(directory)) {
                throw new WorkspaceException(CHANGED);
            }
            child.list(source, request, status, visitor);
            return null;
        });
    }

    /**
     * 成功建立目录流后，描述符由目录流独占并随其关闭
     * 使用显式错误码区分流结束与读取失败，名称无法按 UTF-8 精确解析时拒绝访问
     */
    private void list(DarwinHandle source, Lookup request, Status status, Visitor visitor) throws WorkspaceException {
        stream = lib.fdopendir(fd);
        if (stream == null) {
            throw new WorkspaceException(IO_FAILURE);
        }
        Dirent entry = new Dirent();
        PointerByReference result = new PointerByReference();
        while (true) {
            visitor.check();
            if (lib.readdir_r(stream, entry, result) != 0) {
                throw new WorkspaceException(IO_FAILURE);
            }
            if (result.getValue() == null) {
                return;
            }
            int length = Short.toUnsignedInt(entry.nameLength);
            if (length == 0 || length >= entry.name.length || entry.name[length] != 0) {
                throw new WorkspaceException(IO_FAILURE);
            }
            String name;
            try {
                name = UTF_8.newDecoder().decode(ByteBuffer.wrap(entry.name, 0, length)).toString();
            } catch (CharacterCodingException failure) {
                throw new WorkspaceException(INVALID_PATH);
            }
            if (!name.equals(".") && !name.equals("..")) {
                // 目录流可能缓存旧名称。每次交付前确认根和目录仍绑定在原处
                source.verifyRoot(request.root, request.expected);
                status.verify(source.statAt(source.fd, request.relative.toString(), false));
                visitor.visit(name);
            }
        }
    }

    static ByteBuffer read(SecureFileAccess.ReadRequest request) throws WorkspaceException {
        return access(request.root, request.expected, request.relative, false, (source, child, status) -> {
            request.verify(status.entry());
            if (status.directory()) {
                throw new WorkspaceException(NOT_REGULAR);
            }
            return SecureFileAccess.copy(status.size, request.limit,
                    bytes -> child.lib.pread(child.fd, bytes, bytes.length, 0));
        });
    }

    /**
     * 重新打开授权时的物理根，逐段确认文件身份并在访问后反向核对每一段的绑定
     */
    private static <T> T access(Path root, Identity expected, Path relative, boolean optional, Operation<T> operation)
            throws WorkspaceException {
        try (DarwinHandle source = new DarwinHandle(DarwinNative.LIB, AT_FDCWD, root.toString(),
                O_DIRECTORY)) {
            MacIdentity actual = source.stat().identity;
            if (!actual.equals(expected)) {
                throw new WorkspaceException(CHANGED);
            }
            T result = source.access(relative, 1, actual.device(), optional, operation);
            source.verifyRoot(root, actual);
            return result;
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    /**
     * 每段都从授权根解析，避免父目录移出后继续用旧句柄打开其子文件
     * 打开前排除特殊文件，用同一描述符核对身份、执行操作和复验，逐级复核名称绑定
     * 只有首次查询时允许分量缺失，已见过的名称消失时必须拒绝
     */
    private <T> T access(Path path, int depth, int device, boolean optional, Operation<T> operation)
            throws WorkspaceException {
        String name = path.subpath(0, depth).toString();
        Status before = statAt(fd, name, optional);
        if (before == null) {
            return null;
        }
        if (before.identity.device != device) {
            throw new WorkspaceException(DIFFERENT_VOLUME);
        }
        if ((before.mode & S_IFMT) == S_IFLNK) {
            throw new WorkspaceException(LINK);
        }
        if (!before.directory() && (depth < path.getNameCount() || (before.mode & S_IFMT) != S_IFREG)) {
            throw new WorkspaceException(NOT_REGULAR);
        }
        if (!before.directory() && before.links != 1) {
            throw new WorkspaceException(LINK);
        }
        T result;
        if (depth < path.getNameCount()) {
            result = access(path, depth + 1, device, optional, operation);
        } else {
            int flags = O_RESOLVE_BENEATH | (before.directory() ? O_DIRECTORY : 0);
            try (DarwinHandle child = new DarwinHandle(lib, fd, name, flags)) {
                before.verify(child.stat());
                if (before.directory()) {
                    child.checkAccess(false);
                }
                result = operation.apply(this, child, before);
                before.verify(child.stat());
            }
        }
        before.verify(statAt(fd, name, false));
        return result;
    }

    private void verifyRoot(Path root, Identity expected) throws WorkspaceException {
        if (!statAt(AT_FDCWD, root.toString(), false).identity.equals(expected)) {
            throw new WorkspaceException(CHANGED);
        }
    }

    private Status statAt(int parent, String name, boolean optional) throws WorkspaceException {
        Stat data = new Stat();
        if (lib.fstatat(parent, Native.toByteArray(name, UTF_8), data, AT_SYMLINK_NOFOLLOW_ANY) != 0) {
            int error = Native.getLastError();
            if (optional && error == ENOENT) {
                return null;
            }
            throw new WorkspaceException(error == ELOOP ? LINK : INACCESSIBLE);
        }
        return Status.from(data);
    }

    private static DarwinHandle systemRoot() throws WorkspaceException {
        if (!Platform.isMac() || !Platform.isARM() || !Platform.is64Bit()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        return new DarwinHandle(DarwinNative.LIB, AT_FDCWD, "/", O_DIRECTORY);
    }

    private void inspect(DirectoryRequest request, int index, List<Identity> chain) throws WorkspaceException {
        Path path = request.path;
        try (DarwinHandle directory = new DarwinHandle(lib, fd, path.getName(index).toString(), O_DIRECTORY)) {
            Status stat = directory.stat();
            chain.add(stat.identity);
            if (index + 1 < path.getNameCount()) {
                directory.inspect(request, index + 1, chain);
            } else {
                directory.checkRoot(stat, request);
            }
        }
    }

    private void checkRoot(Status stat, DirectoryRequest request) throws WorkspaceException {
        Statfs volume = new Statfs();
        if (lib.fstatfs(fd, volume) != 0 || (volume.f_flags & MNT_LOCAL) == 0
                || !"apfs".equals(Native.toString(volume.f_fstypename, UTF_8))) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        if (request.writable && (stat.owner != lib.geteuid() || (stat.mode & 0777) != 0700 || hasExtendedAcl())) {
            throw new WorkspaceException(NOT_PRIVATE);
        }
        checkAccess(request.writable);
        if (request.createSubdirectory && !request.writable
                && lib.faccessat(fd, Native.toByteArray(".", UTF_8), APPEND_OK, 0) != 0) {
            throw new WorkspaceException(INACCESSIBLE);
        }
    }

    private void checkAccess(boolean writable) throws WorkspaceException {
        if (lib.faccessat(fd, Native.toByteArray(".", UTF_8), writable ? 7 : 5, 0) != 0) {
            throw new WorkspaceException(INACCESSIBLE);
        }
    }

    /**
     * 仅接受系统明确报告没有扩展 ACL 的目录。继承规则或无法核实的 ACL 一律拒绝
     */
    private boolean hasExtendedAcl() throws WorkspaceException {
        Pointer acl = lib.acl_get_fd(fd);
        if (acl == null) {
            return Native.getLastError() != ENOENT;
        }
        if (lib.acl_free(acl) != 0) {
            throw new WorkspaceException(IO_FAILURE);
        }
        return true;
    }

    private Status stat() throws WorkspaceException {
        Stat data = new Stat();
        if (lib.fstat(fd, data) != 0) {
            throw new WorkspaceException(IO_FAILURE);
        }
        return Status.from(data);
    }

    @Override
    public void close() throws WorkspaceException {
        if ((stream == null ? lib.close(fd) : lib.closedir(stream)) != 0) {
            throw new WorkspaceException(IO_FAILURE);
        }
    }
}
