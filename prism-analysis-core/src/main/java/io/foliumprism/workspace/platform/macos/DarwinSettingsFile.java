package io.foliumprism.workspace.platform.macos;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.platform.mac.SystemB.Statfs;
import io.foliumprism.workspace.platform.macos.DarwinNative.Stat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static io.foliumprism.workspace.platform.macos.DarwinConstants.*;
import static io.foliumprism.workspace.platform.macos.DarwinNative.LIB;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * macOS arm64 本地 APFS 上固定用户配置的读改写操作
 *
 * <p>在私有目录上使用非阻塞锁，避免不同宿主同时覆盖对方的更新
 * 每次以同一目录句柄完成读取、复验和同目录原子替换
 */
public final class DarwinSettingsFile {

    private static final int DIRECTORY_MODE = 0700;
    private static final int FILE_MODE = 0600;
    private static final int SAFE_OPEN = O_CLOEXEC | O_NONBLOCK | O_NOFOLLOW_ANY;
    private static final byte[] DIRECTORY = Native.toByteArray(".foliumprism", UTF_8);
    private static final byte[] FILE = Native.toByteArray("config.yaml", UTF_8);

    private DarwinSettingsFile() {}

    /**
     * 只接受受信宿主授权的规范主目录，拒绝链接、非私有配置和并发写入
     *
     * @param home 物理主目录
     * @param maxBytes 允许的最大配置字节数
     * @param edit 受信编辑函数，空值表示只读。输入为空表示缺少文件，返回空值表示不写入
     * @return 更新前的配置副本，不存在时为空
     * @throws IOException 无法安全访问、配置超限或发现冲突
     */
    public static byte[] access(Path home, int maxBytes, UnaryOperator<byte[]> edit) throws IOException {
        require(Platform.isMac() && Platform.isARM() && Platform.is64Bit()
                && System.getProperty("os.version", "").startsWith("26.")
                && home.isAbsolute() && home.getParent() != null && home.normalize().equals(home)
                && home.equals(Path.of(home.toString())));
        byte[] path = Native.toByteArray(home.toString(), UTF_8);
        try (Handle base = Handle.open(LIB.openat(AT_FDCWD, path, SAFE_OPEN | O_DIRECTORY))) {
            Stat owner = base.stat();
            require(owner.owner == LIB.geteuid() && (owner.mode & 0022) == 0);
            Statfs volume = new Statfs();
            require(LIB.fstatfs(base.fd, volume) == 0 && (volume.f_flags & MNT_LOCAL) != 0
                    && "apfs".equals(Native.toString(volume.f_fstypename, UTF_8)));
            byte[] initial = null;
            if (lookup(base.fd, DIRECTORY) == null) {
                initial = edit == null ? null : edit.apply(null);
                require(sameObject(owner, lookup(AT_FDCWD, path)));
                if (initial == null) {
                    return null;
                }
                require(initial.length <= maxBytes && LIB.mkdirat(base.fd, DIRECTORY, (short) DIRECTORY_MODE) == 0);
            }
            int lock = edit == null ? O_SHLOCK : O_EXLOCK;
            try (Handle root = Handle.open(LIB.openat(base.fd, DIRECTORY, SAFE_OPEN | O_DIRECTORY | lock))) {
                Stat directory = root.checkPrivate(S_IFDIR, DIRECTORY_MODE, owner.device);
                Stat before = lookup(root.fd, FILE);
                require(initial == null || before == null);
                Binding binding = new Binding(path, base, owner, root, directory, before);
                binding.verify();
                byte[] bytes = before == null ? null : root.read(before, maxBytes);
                byte[] next = initial;
                if (edit != null && initial == null) {
                    next = edit.apply(bytes);
                }
                binding.verify();
                if (next != null) {
                    require(next.length <= maxBytes);
                    root.replace(next, binding);
                }
                return bytes;
            }
        } catch (LinkageError unsupported) {
            throw new IOException("宿主不支持配置访问");
        }
    }

    private static Stat lookup(int parent, byte[] name) throws IOException {
        Stat stat = new Stat();
        if (LIB.fstatat(parent, name, stat, AT_SYMLINK_NOFOLLOW_ANY) == 0) {
            return stat;
        }
        require(Native.getLastError() == ENOENT);
        return null;
    }

    private static boolean sameObject(Stat expected, Stat actual) {
        return actual != null && expected.inode == actual.inode && expected.device == actual.device
                && expected.birthSeconds == actual.birthSeconds && expected.birthNanos == actual.birthNanos
                && expected.mode == actual.mode && expected.owner == actual.owner;
    }

    private static boolean unchanged(Stat expected, Stat actual) {
        if (expected == null) {
            return actual == null;
        }
        return sameObject(expected, actual) && expected.links == actual.links && expected.size == actual.size
                && expected.changedSeconds == actual.changedSeconds && expected.changedNanos == actual.changedNanos
                && expected.modifiedSeconds == actual.modifiedSeconds && expected.modifiedNanos == actual.modifiedNanos;
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) {
            throw new IOException("无法安全访问用户配置");
        }
    }

    /**
     * 同时检查授权主目录、私有目录和配置文件的名称绑定，拒绝在读写期间切换目录
     */
    private record Binding(byte[] path, Handle home, Stat owner, Handle root, Stat directory, Stat before) {

        void verify() throws IOException {
            require(sameObject(owner, lookup(AT_FDCWD, path))
                    && sameObject(directory, lookup(home.fd, DIRECTORY))
                    && sameObject(directory, root.checkPrivate(S_IFDIR, DIRECTORY_MODE, owner.device))
                    && unchanged(before, lookup(root.fd, FILE)));
        }
    }

    private record Handle(int fd) implements AutoCloseable {

        private static Handle open(int fd) throws IOException {
            require(fd >= 0);
            return new Handle(fd);
        }

        private Stat stat() throws IOException {
            Stat stat = new Stat();
            require(LIB.fstat(fd, stat) == 0);
            return stat;
        }

        private Stat checkPrivate(int type, int mode, int device) throws IOException {
            Stat stat = stat();
            require(stat.owner == LIB.geteuid() && stat.device == device
                    && Short.toUnsignedInt(stat.mode) == (type | mode) && (type == S_IFDIR || stat.links == 1));
            Pointer acl = LIB.acl_get_fd(fd);
            if (acl != null) {
                require(LIB.acl_free(acl) == 0);
                throw new IOException("用户配置有扩展访问权限");
            }
            require(Native.getLastError() == ENOENT);
            return stat;
        }

        private byte[] read(Stat expected, int limit) throws IOException {
            require((expected.mode & S_IFMT) == S_IFREG && expected.links == 1
                    && expected.size >= 0 && expected.size <= limit);
            try (Handle input = Handle.open(LIB.openat(fd, FILE, SAFE_OPEN))) {
                require(unchanged(expected, input.checkPrivate(S_IFREG, FILE_MODE, stat().device)));
                byte[] bytes = new byte[(int) expected.size];
                require(LIB.pread(input.fd, bytes, bytes.length, 0) == bytes.length
                        && unchanged(expected, input.stat()));
                return bytes;
            }
        }

        /**
         * 只操作本次独占创建的临时文件，写完同步后复核原目录和新旧名称绑定
         */
        private void replace(byte[] next, Binding binding) throws IOException {
            byte[] name = Native.toByteArray(".config-" + UUID.randomUUID() + ".tmp", UTF_8);
            int output = LIB.openat(fd, name, SAFE_OPEN | O_WRONLY | O_CREAT | O_EXCL, FILE_MODE);
            try (Handle temp = Handle.open(output)) {
                try {
                    temp.checkPrivate(S_IFREG, FILE_MODE, binding.directory.device);
                    require(LIB.write(output, next, next.length) == next.length && LIB.fsync(output) == 0);
                    binding.verify();
                    Stat written = temp.checkPrivate(S_IFREG, FILE_MODE, binding.directory.device);
                    require(written.size == next.length && unchanged(written, lookup(fd, name)));
                    require(LIB.renameat(fd, name, fd, FILE) == 0);
                } catch (IOException failure) {
                    try {
                        if (sameObject(temp.stat(), lookup(fd, name))) {
                            require(LIB.unlinkat(fd, name, 0) == 0);
                        }
                    } catch (IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    throw failure;
                }
            }
        }

        @Override
        public void close() throws IOException {
            require(LIB.close(fd) == 0);
        }
    }
}
