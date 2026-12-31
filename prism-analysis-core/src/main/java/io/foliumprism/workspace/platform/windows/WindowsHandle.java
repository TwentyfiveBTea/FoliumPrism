package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.NtDll;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.ptr.IntByReference;
import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.Visitor;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.windows.WindowsNative.FileInformation;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;

import static com.sun.jna.platform.win32.WinBase.FileFullDirectoryInfo;
import static com.sun.jna.platform.win32.WinNT.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static io.foliumprism.workspace.platform.windows.WindowsNative.KERNEL;
import static io.foliumprism.workspace.platform.windows.WindowsNtConstants.*;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_16LE;

/**
 * 管理单个 Windows 磁盘句柄。目录和文件均只允许共享读取，禁止跟随重解析点
 * 目录写权限只用于访问预检，不创建或修改文件
 */
final class WindowsHandle implements AutoCloseable {

    /**
     * 单次枚举只分配一页，缓冲区大小不随目录项数量增长
     */
    private static final int DIRECTORY_BUFFER_BYTES = 16 * 1024;

    @FunctionalInterface
    interface Operation<T> {

        T apply(WindowsHandle target) throws WorkspaceException;
    }

    private record FileId(int volume, long index, long created) implements Identity {}

    private record Status(FileId id, int attributes, int links, long size, long modified)
            implements SecureFileAccess.FileVersion {

        private static long combine(int high, int low) {
            return ((long) high << 32) | Integer.toUnsignedLong(low);
        }

        static Status from(FileInformation info) {
            FileId id = new FileId(info.volume, combine(info.indexHigh, info.indexLow),
                    combine(info.created.dwHighDateTime, info.created.dwLowDateTime));
            return new Status(id, info.attributes, info.links, combine(info.sizeHigh, info.sizeLow),
                    combine(info.modified.dwHighDateTime, info.modified.dwLowDateTime));
        }
    }

    private final Path path;
    private final HANDLE handle;
    private final Status initial;

    private WindowsHandle(Path path, HANDLE handle, boolean requireDirectory) throws WorkspaceException {
        this.path = path;
        this.handle = handle;
        if (handle == null || INVALID_HANDLE_VALUE.equals(handle)) {
            throw new WorkspaceException(INACCESSIBLE);
        }
        try {
            initial = status();
            if ((initial.attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 || (!isDirectory() && initial.links != 1)) {
                throw new WorkspaceException(LINK);
            }
            if (KERNEL.GetFileType(handle) != FILE_TYPE_DISK || (requireDirectory && !isDirectory())) {
                throw new WorkspaceException(NOT_REGULAR);
            }
            verifyName();
        } catch (WorkspaceException | RuntimeException | Error failure) {
            closeOnFailure(failure);
            throw failure;
        }
    }

    static WindowsHandle drive(Path root) throws WorkspaceException {
        if (KERNEL.GetDriveType(root.toString()) != DRIVE_FIXED) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        HANDLE handle = KERNEL.CreateFile(DOS_PREFIX + root, FILE_READ_ATTRIBUTES | FILE_LIST_DIRECTORY,
                FILE_SHARE_READ, null, OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, null);
        WindowsHandle drive = new WindowsHandle(root, handle, true);
        try {
            char[] format = new char[32];
            if (!KERNEL.GetVolumeInformationByHandleW(drive.handle, null, 0, null, null, null,
                    format, format.length) || !"NTFS".equals(Native.toString(format))) {
                throw new WorkspaceException(UNSUPPORTED);
            }
            return drive;
        } catch (WorkspaceException | RuntimeException | Error failure) {
            drive.closeOnFailure(failure);
            throw failure;
        }
    }

    /**
     * 只解析父句柄下的一个名称。绝对路径仅用于核对，不能用来重新打开子项
     */
    private WindowsHandle openChild(Path name, int access, boolean requireDirectory, boolean optional)
            throws WorkspaceException {
        String component = name.toString();
        if (name.getRoot() != null || name.getNameCount() != 1 || component.isEmpty()
                || component.equals(".") || component.equals("..") || component.length() > 255) {
            throw new WorkspaceException(INVALID_PATH);
        }
        HANDLEByReference child = new HANDLEByReference();
        int status = WindowsNative.openRelative(child, handle, component, access);
        if (status != 0) {
            // 每次仅解析一个分量。只有父句柄下明确缺少该名称时，才允许报告缺失
            if (optional && NtDll.INSTANCE.RtlNtStatusToDosError(status) == ERROR_FILE_NOT_FOUND) {
                return null;
            }
            throw new WorkspaceException(INACCESSIBLE);
        }
        return new WindowsHandle(path.resolve(name), child.getValue(), requireDirectory);
    }

    WindowsHandle directory(Path name, boolean writable, boolean createSubdirectory) throws WorkspaceException {
        int access = FILE_READ_ATTRIBUTES | FILE_LIST_DIRECTORY | FILE_TRAVERSE;
        if (createSubdirectory) {
            access |= FILE_ADD_SUBDIRECTORY;
        }
        if (writable) {
            access |= FILE_ADD_FILE | READ_CONTROL;
        }
        WindowsHandle child = openChild(name, access, true, false);
        try {
            requireSameVolume(child);
            if (writable) {
                WindowsPermissions.requirePrivate(child.handle);
            }
            return child;
        } catch (WorkspaceException | RuntimeException | Error failure) {
            child.closeOnFailure(failure);
            throw failure;
        }
    }

    Identity identity() {
        return initial.id;
    }

    private boolean isDirectory() {
        return (initial.attributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
    }

    /**
     * 各级目录句柄保持打开且不共享删除权限，核对授权根后才允许报告相对路径分量缺失
     * 在返回调用方之前，逐级复验名称、身份和元数据
     */
    <T> T access(Path target, Path root, Identity expected, boolean optional, Operation<T> operation)
            throws WorkspaceException {
        int depth = path.getNameCount();
        if (depth == root.getNameCount() && !identity().equals(expected)) {
            throw new WorkspaceException(CHANGED);
        }
        boolean last = depth + 1 == target.getNameCount();
        int access = last ? GENERIC_READ : FILE_READ_ATTRIBUTES | FILE_LIST_DIRECTORY | FILE_TRAVERSE;
        try (WindowsHandle child = openChild(target.getName(depth), access, !last,
                optional && depth >= root.getNameCount())) {
            if (child == null) {
                return null;
            }
            requireSameVolume(child);
            T result = last ? operation.apply(child) : child.access(target, root, expected, optional, operation);
            child.verify();
            return result;
        }
    }

    Entry entry() {
        return new Entry(identity(), isDirectory(), isDirectory() ? 0 : initial.size, isDirectory() ? null : initial);
    }

    ByteBuffer read(int limit) throws WorkspaceException {
        if (isDirectory()) {
            throw new WorkspaceException(NOT_REGULAR);
        }
        return SecureFileAccess.copy(initial.size, limit, bytes -> {
            IntByReference count = new IntByReference();
            return KERNEL.ReadFile(handle, bytes, bytes.length, count, null) ? count.getValue() : -1;
        });
    }

    void list(Identity directory, Visitor visitor) throws WorkspaceException {
        if (!isDirectory() || !identity().equals(directory)) {
            throw new WorkspaceException(CHANGED);
        }
        try (Memory buffer = new Memory(DIRECTORY_BUFFER_BYTES)) {
            DWORD size = new DWORD(buffer.size());
            while (true) {
                visitor.check();
                if (!KERNEL.GetFileInformationByHandleEx(handle, FileFullDirectoryInfo, buffer, size)) {
                    if (KERNEL.GetLastError() == ERROR_NO_MORE_FILES) {
                        return;
                    }
                    throw new WorkspaceException(IO_FAILURE);
                }
                visit(buffer.getByteBuffer(0, buffer.size()), visitor);
            }
        }
    }

    /**
     * 遍历一页 FILE_FULL_DIR_INFO 记录，按每条记录的字节长度解码 UTF-16 名称
     * 记录间偏移按八字节对齐，末条记录由零偏移标识
     */
    static void visit(ByteBuffer page, Visitor visitor) throws WorkspaceException {
        page.order(LITTLE_ENDIAN);
        int offset = 0;
        while (true) {
            visitor.check();
            int remaining = page.limit() - offset;
            if (remaining < FILE_NAME_OFFSET) {
                throw new WorkspaceException(IO_FAILURE);
            }
            int next = page.getInt(offset);
            int length = page.getInt(offset + FILE_NAME_LENGTH_OFFSET);
            if (next != 0 && (next < FILE_NAME_OFFSET || next % Long.BYTES != 0
                    || next > remaining - FILE_NAME_OFFSET - Character.BYTES)) {
                throw new WorkspaceException(IO_FAILURE);
            }
            int recordBytes = next == 0 ? remaining : next;
            if (length <= 0 || length % Character.BYTES != 0 || length > recordBytes - FILE_NAME_OFFSET) {
                throw new WorkspaceException(IO_FAILURE);
            }
            String name;
            try {
                name = UTF_16LE.newDecoder().decode(page.slice(offset + FILE_NAME_OFFSET, length)).toString();
            } catch (CharacterCodingException failure) {
                throw new WorkspaceException(INVALID_PATH);
            }
            if (!name.equals(".") && !name.equals("..")) {
                WindowsPath.validateComponent(name);
                visitor.visit(name);
            }
            if (next == 0) {
                return;
            }
            offset += next;
        }
    }

    private void requireSameVolume(WindowsHandle other) throws WorkspaceException {
        if (initial.id.volume != other.initial.id.volume) {
            throw new WorkspaceException(DIFFERENT_VOLUME);
        }
    }

    private Status status() throws WorkspaceException {
        FileInformation info = new FileInformation();
        if (!KERNEL.GetFileInformationByHandle(handle, info)) {
            throw new WorkspaceException(IO_FAILURE);
        }
        return Status.from(info);
    }

    // 拒绝短名称、路径重定向和无法核对的别名。盘符允许大小写差异
    private void verifyName() throws WorkspaceException {
        String expected = DOS_PREFIX + path;
        char[] actual = new char[expected.length() + 1];
        int length = KERNEL.GetFinalPathNameByHandleW(handle, actual, actual.length, 0);
        int prefixLength = DOS_PREFIX.length() + 1;
        String resolved = Native.toString(actual);
        if (length != expected.length() || !expected.regionMatches(true, 0, resolved, 0, prefixLength)
                || !expected.regionMatches(prefixLength, resolved, prefixLength, length - prefixLength)) {
            throw new WorkspaceException(CHANGED);
        }
    }

    void verify() throws WorkspaceException {
        if (!initial.equals(status())) {
            throw new WorkspaceException(CHANGED);
        }
        verifyName();
    }

    private void closeOnFailure(Throwable failure) {
        try {
            close();
        } catch (WorkspaceException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    @Override
    public void close() throws WorkspaceException {
        if (!KERNEL.CloseHandle(handle)) {
            throw new WorkspaceException(IO_FAILURE);
        }
    }
}
