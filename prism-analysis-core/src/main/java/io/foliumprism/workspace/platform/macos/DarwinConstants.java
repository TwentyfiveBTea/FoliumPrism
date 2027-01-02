package io.foliumprism.workspace.platform.macos;

/**
 * Darwin 文件访问使用的系统常量。部分标志和错误码与 Linux 同名但取值不同
 */
final class DarwinConstants {

    /**
     * 以当前工作目录为相对路径的解析基准。打开绝对路径时，系统忽略该参数
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — AT_FDCWD</a>
     */
    static final int AT_FDCWD = -2;

    /**
     * 对目录单独检查创建子目录的权限，不要求能创建普通文件
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/unistd.h">
     *     Apple sys/unistd.h — _APPEND_OK</a>
     */
    static final int APPEND_OK = 1 << 13;

    /**
     * 使用 {@code fstatat} 检查文件状态时，禁止路径中的任何一段经过符号链接
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — AT_SYMLINK_NOFOLLOW_ANY</a>
     */
    static final int AT_SYMLINK_NOFOLLOW_ANY = 0x0800;

    /**
     * 限制 {@code openat} 在给定目录描述符所指的目录下解析路径，防止越过授权根
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_RESOLVE_BENEATH</a>
     */
    static final int O_RESOLVE_BENEATH = 0x00001000;

    /**
     * 打开文件或目录时，拒绝路径中任意位置的符号链接
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_NOFOLLOW_ANY</a>
     */
    static final int O_NOFOLLOW_ANY = 0x20000000;

    /**
     * 以非阻塞方式打开，避免文件被替换为命名管道后一直等待写入端
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_NONBLOCK</a>
     */
    static final int O_NONBLOCK = 0x00000004;

    /**
     * 要求打开的对象是目录，拒绝将普通文件用作路径的中间层
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_DIRECTORY</a>
     */
    static final int O_DIRECTORY = 0x00100000;

    /**
     * 打开时设置执行新程序即关闭的标志，避免描述符随 {@code exec} 传入新程序
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_CLOEXEC</a>
     */
    static final int O_CLOEXEC = 0x01000000;

    /**
     * 请求的对象不存在。检查已打开目录的扩展 ACL 时，用于识别没有 ACL 的情况
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/errno.h">
     *     Apple sys/errno.h — ENOENT</a>
     */
    static final int ENOENT = 2;

    /**
     * 符号链接解析次数超限，或在禁止跟随链接时遇到符号链接。统一归类为链接拒绝
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/errno.h">
     *     Apple sys/errno.h — ELOOP</a>
     */
    static final int ELOOP = 62;

    /**
     * 卷的挂载标志表明文件系统位于本机，工作区据此排除非本地卷
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/mount.h">
     *     Apple sys/mount.h — MNT_LOCAL</a>
     */
    static final int MNT_LOCAL = 0x00001000;

    /**
     * 文件属主执行位，供比较 Git 已提交文件模式与工作树权限
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/_types/_s_ifmt.h">
     *     Apple sys/_types/_s_ifmt.h — S_IXUSR</a>
     */
    static final int S_IXUSR = 0000100;

    /**
     * 从 {@code st_mode} 提取文件类型位，排除权限位的影响
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/_types/_s_ifmt.h">
     *     Apple sys/_types/_s_ifmt.h — S_IFMT</a>
     */
    static final int S_IFMT = 0170000;

    /**
     * 目录类型，用于核对输入路径中的各级父目录
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/_types/_s_ifmt.h">
     *     Apple sys/_types/_s_ifmt.h — S_IFDIR</a>
     */
    static final int S_IFDIR = 0040000;

    /**
     * 普通文件类型，只有此类对象可以作为源码或配置输入
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/_types/_s_ifmt.h">
     *     Apple sys/_types/_s_ifmt.h — S_IFREG</a>
     */
    static final int S_IFREG = 0100000;

    /**
     * 符号链接类型，用于在读取前识别并拒绝链接
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/_types/_s_ifmt.h">
     *     Apple sys/_types/_s_ifmt.h — S_IFLNK</a>
     */
    static final int S_IFLNK = 0120000;

    /**
     * 只写方式打开配置临时文件
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_WRONLY</a>
     */
    static final int O_WRONLY = 0x0001;

    /**
     * 随目录打开取得共享锁
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_SHLOCK</a>
     */
    static final int O_SHLOCK = 0x0010;

    /**
     * 随目录打开取得独占锁
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_EXLOCK</a>
     */
    static final int O_EXLOCK = 0x0020;

    /**
     * 按指定权限创建文件
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_CREAT</a>
     */
    static final int O_CREAT = 0x0200;

    /**
     * 与创建标志合用时拒绝已有路径
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/fcntl.h">
     *     Apple sys/fcntl.h — O_EXCL</a>
     */
    static final int O_EXCL = 0x0800;

    /**
     * 仅供同包的文件访问实现静态引用
     */
    private DarwinConstants() {}
}
