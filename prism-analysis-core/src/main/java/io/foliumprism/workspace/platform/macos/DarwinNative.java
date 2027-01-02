package io.foliumprism.workspace.platform.macos;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.mac.SystemB.Statfs;
import com.sun.jna.platform.unix.LibCAPI;
import com.sun.jna.ptr.PointerByReference;

import static com.sun.jna.platform.mac.SystemB.MAXPATHLEN;

/**
 * macOS 文件访问的 JNA 接口与内存布局。首次访问 LIB 时才解析进程中的系统库符号
 */
final class DarwinNative {

    static final LibC LIB = Native.load(null, LibC.class);

    private DarwinNative() {}

    /**
     * 复用 JNA Platform 的用户和描述符接口，补充按目录打开、目录流、状态检查与 ACL 操作
     */
    interface LibC extends Library, LibCAPI {

        int openat(int parent, byte[] name, int flags);
        int openat(int parent, byte[] name, int flags, Object... mode);
        int mkdirat(int parent, byte[] name, short mode);
        int renameat(int source, byte[] oldName, int destination, byte[] newName);
        int unlinkat(int parent, byte[] name, int flags);
        long write(int fd, byte[] buffer, long count);
        int fsync(int fd);
        int fstat(int fd, Stat stat);
        int fstatat(int parent, byte[] name, Stat stat, int flags);
        Pointer fdopendir(int fd);
        int readdir_r(Pointer stream, Dirent entry, PointerByReference result);
        int closedir(Pointer stream);
        long pread(int fd, byte[] buffer, long count, long offset);
        int fstatfs(int fd, Statfs statfs);
        int faccessat(int parent, byte[] name, int mode, int flags);
        Pointer acl_get_fd(int fd);
        int acl_free(Pointer acl);
    }

    /**
     * macOS arm64 使用 64 位 inode 的目录项，名称按字节计长
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/dirent.h">
     *     Apple sys/dirent.h — __DARWIN_STRUCT_DIRENTRY、__DARWIN_MAXPATHLEN</a>
     */
    @Structure.FieldOrder({"inode", "offset", "recordLength", "nameLength", "type", "name"})
    public static final class Dirent extends Structure {

        public long inode;
        public long offset;
        public short recordLength;
        public short nameLength;
        public byte type;
        public byte[] name = new byte[MAXPATHLEN];
    }

    /**
     * macOS arm64 的 struct stat。JNA 按 SDK 的字段顺序和原生对齐规则映射，
     * 保留不参与身份比较的字段，保证系统调用写入完整结构
     */
    @Structure.FieldOrder({"device", "mode", "links", "inode", "owner", "group", "specialDevice",
            "accessSeconds", "accessNanos", "modifiedSeconds", "modifiedNanos", "changedSeconds",
            "changedNanos", "birthSeconds", "birthNanos", "size", "blocks", "blockSize", "flags",
            "generation", "reserved", "spare"})
    public static final class Stat extends Structure {

        public int device;
        public short mode;
        public short links;
        public long inode;
        public int owner;
        public int group;
        public int specialDevice;
        public long accessSeconds;
        public long accessNanos;
        public long modifiedSeconds;
        public long modifiedNanos;
        public long changedSeconds;
        public long changedNanos;
        public long birthSeconds;
        public long birthNanos;
        public long size;
        public long blocks;
        public int blockSize;
        public int flags;
        public int generation;
        public int reserved;
        public long[] spare = new long[2];
    }
}
