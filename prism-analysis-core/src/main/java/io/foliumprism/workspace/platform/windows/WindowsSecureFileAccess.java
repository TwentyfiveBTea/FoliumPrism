package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Platform;
import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * Windows 本地固定盘 NTFS 的文件访问实现。只在 Windows 主机实际访问时加载本机库。
 * 每次操作从盘符根逐级打开目录，返回前关闭所有句柄。
 */
public final class WindowsSecureFileAccess implements SecureFileAccess {

    @Override
    public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        Path path = request.path;
        checkPath(path);
        List<Identity> chain = new ArrayList<>();
        try (WindowsHandle drive = WindowsHandle.drive(path.getRoot())) {
            inspect(path, 0, request.writable, drive, chain);
            return List.copyOf(chain);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    private void inspect(Path path, int index, boolean writable, WindowsHandle parent, List<Identity> chain)
            throws WorkspaceException {
        boolean last = index + 1 == path.getNameCount();
        try (WindowsHandle directory = parent.directory(path.getName(index), last && writable)) {
            chain.add(directory.identity());
            if (!last) {
                inspect(path, index + 1, writable, directory, chain);
            }
            directory.verify();
        }
    }

    @Override
    public ByteBuffer read(ReadRequest request) throws WorkspaceException {
        Path path = request.root.resolve(request.relative);
        checkPath(path);
        try (WindowsHandle drive = WindowsHandle.drive(path.getRoot())) {
            return read(path, request, 0, drive);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    /**
     * 保持各级目录句柄打开且不共享删除权限。核对授权根后再继续下探，
     * 文件内容、身份和链接数均通过同一文件句柄读取。
     */
    private ByteBuffer read(Path path, ReadRequest request, int index, WindowsHandle parent)
            throws WorkspaceException {
        if (index + 1 == path.getNameCount()) {
            return parent.read(path.getFileName(), request.limit);
        }
        boolean root = index + 1 == request.root.getNameCount();
        try (WindowsHandle directory = parent.directory(path.getName(index), false)) {
            if (root && !directory.identity().equals(request.expected)) {
                throw new WorkspaceException(CHANGED);
            }
            ByteBuffer bytes = read(path, request, index + 1, directory);
            directory.verify();
            return bytes;
        }
    }

    private static void checkPath(Path path) throws WorkspaceException {
        if (!Platform.isWindows() || !Platform.is64Bit()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        WindowsPath.validate(path.toString());
    }
}
