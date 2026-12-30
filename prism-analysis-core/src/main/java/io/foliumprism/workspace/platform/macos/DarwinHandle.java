package io.foliumprism.workspace.platform.macos;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.platform.mac.SystemB.Statfs;
import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.DarwinNative.LibC;
import io.foliumprism.workspace.platform.macos.DarwinNative.Stat;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static io.foliumprism.workspace.platform.macos.DarwinConstants.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 限于 macOS arm64 的本地 APFS。所有路径都从已打开的目录逐段解析，
 * 不把验证过的路径交回普通文件 API。其他平台没有经过验证的实现时拒绝访问。
 */
final class DarwinHandle implements AutoCloseable {

    private record MacIdentity(int device, long inode, long birthSeconds, long birthNanos) implements Identity {}

    /**
     * 只比较身份、权限和版本，排除读取会改变的访问时间。
     */
    private record Status(MacIdentity identity, int mode, int links, int owner, long size,
                          long modifiedSeconds, long modifiedNanos, long changedSeconds, long changedNanos) {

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
    }

    private final int fd;
    private final LibC lib;

    private DarwinHandle(LibC lib, int parent, String name, int flags) throws WorkspaceException {
        this.lib = lib;
        fd = lib.openat(parent, Native.toByteArray(name, UTF_8), O_NONBLOCK | O_NOFOLLOW_ANY | O_CLOEXEC | flags);
        if (fd < 0) {
            throw new WorkspaceException(Native.getLastError() == ELOOP ? LINK : INACCESSIBLE);
        }
    }

    static List<Identity> inspect(Path path, boolean writable) throws WorkspaceException {
        try (DarwinHandle base = systemRoot()) {
            List<Identity> chain = new ArrayList<>();
            base.inspect(path, 0, writable, chain);
            return List.copyOf(chain);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    /**
     * 重新打开授权时的物理根，逐段确认文件身份并在读取后反向核对每一段的绑定。
     */
    static ByteBuffer read(Path root, Identity expected, Path relative, int limit) throws WorkspaceException {
        try (DarwinHandle source = new DarwinHandle(DarwinNative.LIB, AT_FDCWD, root.toString(),
                O_DIRECTORY)) {
            MacIdentity actual = source.stat().identity;
            if (!actual.equals(expected)) {
                throw new WorkspaceException(CHANGED);
            }
            return source.read(relative, 1, actual.device(), limit);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    /**
     * 每段都从授权根解析，避免父目录移出后继续用旧句柄打开其子文件。
     * 打开前排除特殊文件，用同一描述符核对身份、拷贝和复验，逐级复核名称绑定。
     */
    private ByteBuffer read(Path path, int depth, int device, int limit) throws WorkspaceException {
        String name = path.subpath(0, depth).toString();
        boolean directory = depth < path.getNameCount();
        Status before = statChild(name);
        if (before.identity.device != device) {
            throw new WorkspaceException(DIFFERENT_VOLUME);
        }
        if ((before.mode & S_IFMT) == S_IFLNK) {
            throw new WorkspaceException(LINK);
        }
        if ((before.mode & S_IFMT) != (directory ? S_IFDIR : S_IFREG)) {
            throw new WorkspaceException(NOT_REGULAR);
        }
        if (!directory && before.links != 1) {
            throw new WorkspaceException(LINK);
        }
        ByteBuffer result;
        if (directory) {
            result = read(path, depth + 1, device, limit);
        } else {
            try (DarwinHandle child = new DarwinHandle(lib, fd, name, O_RESOLVE_BENEATH)) {
                before.verify(child.stat());
                result = SecureFileAccess.copy(before.size, limit,
                        bytes -> lib.pread(child.fd, bytes, bytes.length, 0));
                before.verify(child.stat());
            }
        }
        before.verify(statChild(name));
        return result;
    }

    private Status statChild(String name) throws WorkspaceException {
        Stat data = new Stat();
        if (lib.fstatat(fd, Native.toByteArray(name, UTF_8), data, AT_SYMLINK_NOFOLLOW_ANY) != 0) {
            throw new WorkspaceException(Native.getLastError() == ELOOP ? LINK : INACCESSIBLE);
        }
        return Status.from(data);
    }

    private static DarwinHandle systemRoot() throws WorkspaceException {
        if (!Platform.isMac() || !Platform.isARM() || !Platform.is64Bit()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        return new DarwinHandle(DarwinNative.LIB, AT_FDCWD, "/", O_DIRECTORY);
    }

    private void inspect(Path path, int index, boolean writable, List<Identity> chain) throws WorkspaceException {
        try (DarwinHandle directory = new DarwinHandle(lib, fd, path.getName(index).toString(), O_DIRECTORY)) {
            Status stat = directory.stat();
            chain.add(stat.identity);
            if (index + 1 < path.getNameCount()) {
                directory.inspect(path, index + 1, writable, chain);
            } else {
                directory.checkRoot(stat, writable);
            }
        }
    }

    private void checkRoot(Status stat, boolean writable) throws WorkspaceException {
        Statfs volume = new Statfs();
        if (lib.fstatfs(fd, volume) != 0 || (volume.f_flags & MNT_LOCAL) == 0
                || !"apfs".equals(Native.toString(volume.f_fstypename, UTF_8))) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        if (writable && (stat.owner != lib.geteuid() || (stat.mode & 0777) != 0700 || hasExtendedAcl())) {
            throw new WorkspaceException(NOT_PRIVATE);
        }
        if (lib.faccessat(fd, Native.toByteArray(".", UTF_8), writable ? 7 : 5, 0) != 0) {
            throw new WorkspaceException(INACCESSIBLE);
        }
    }

    /**
     * 仅接受系统明确报告没有扩展 ACL 的目录。继承规则或无法核实的 ACL 一律拒绝。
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
        if (lib.close(fd) != 0) {
            throw new WorkspaceException(IO_FAILURE);
        }
    }
}
