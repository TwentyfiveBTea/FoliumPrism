package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Native;
import com.sun.jna.ptr.IntByReference;
import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.windows.WindowsNative.FileInformation;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import static com.sun.jna.platform.win32.WinNT.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static io.foliumprism.workspace.platform.windows.WindowsNative.KERNEL;
import static io.foliumprism.workspace.platform.windows.WindowsNtConstants.DOS_PREFIX;

/**
 * 管理单个 Windows 磁盘句柄。目录和文件均只允许共享读取，禁止跟随重解析点。
 * 目录写权限只用于访问预检，不创建或修改文件。
 */
final class WindowsHandle implements AutoCloseable {

    private record FileId(int volume, long index, long created) implements Identity {}

    private record Status(FileId id, int attributes, int links, long size, long modified) {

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

    private WindowsHandle(Path path, HANDLE handle, boolean directory) throws WorkspaceException {
        this.path = path;
        this.handle = handle;
        if (handle == null || INVALID_HANDLE_VALUE.equals(handle)) {
            throw new WorkspaceException(INACCESSIBLE);
        }
        try {
            initial = status();
            if ((initial.attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 || (!directory && initial.links != 1)) {
                throw new WorkspaceException(LINK);
            }
            if (KERNEL.GetFileType(handle) != FILE_TYPE_DISK
                    || directory != ((initial.attributes & FILE_ATTRIBUTE_DIRECTORY) != 0)) {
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
     * 只解析父句柄下的一个名称。绝对路径仅用于核对，不能用来重新打开子项。
     */
    private WindowsHandle openChild(Path name, int access, boolean directory) throws WorkspaceException {
        String component = name.toString();
        if (name.getRoot() != null || name.getNameCount() != 1 || component.isEmpty()
                || component.equals(".") || component.equals("..") || component.length() > 255) {
            throw new WorkspaceException(INVALID_PATH);
        }
        HANDLEByReference child = new HANDLEByReference();
        if (WindowsNative.openRelative(child, handle, component, access) != 0) {
            throw new WorkspaceException(INACCESSIBLE);
        }
        return new WindowsHandle(path.resolve(name), child.getValue(), directory);
    }

    WindowsHandle directory(Path name, boolean writable) throws WorkspaceException {
        int access = FILE_READ_ATTRIBUTES | FILE_LIST_DIRECTORY | FILE_TRAVERSE;
        if (writable) {
            access |= FILE_ADD_FILE | FILE_ADD_SUBDIRECTORY | READ_CONTROL;
        }
        WindowsHandle child = openChild(name, access, true);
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

    ByteBuffer read(Path name, int limit) throws WorkspaceException {
        try (WindowsHandle child = openChild(name, GENERIC_READ, false)) {
            requireSameVolume(child);
            ByteBuffer copy = SecureFileAccess.copy(child.initial.size, limit, bytes -> {
                IntByReference count = new IntByReference();
                return KERNEL.ReadFile(child.handle, bytes, bytes.length, count, null) ? count.getValue() : -1;
            });
            child.verify();
            return copy;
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

    // 拒绝短名称、路径重定向和无法核对的别名。盘符允许大小写差异。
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
