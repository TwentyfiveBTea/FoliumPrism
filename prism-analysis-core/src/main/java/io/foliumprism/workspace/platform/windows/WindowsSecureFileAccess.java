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
 * Windows 本地固定盘 NTFS 的文件访问实现。只在 Windows 主机实际访问时加载本机库
 * 每次操作从盘符根逐级打开目录，返回前关闭所有句柄
 */
public final class WindowsSecureFileAccess implements SecureFileAccess {

    @Override
    public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        Path path = request.path;
        checkPath(path);
        List<Identity> chain = new ArrayList<>();
        try (WindowsHandle drive = WindowsHandle.drive(path.getRoot())) {
            inspect(request, 0, drive, chain);
            return List.copyOf(chain);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    private void inspect(DirectoryRequest request, int index, WindowsHandle parent, List<Identity> chain)
            throws WorkspaceException {
        Path path = request.path;
        boolean last = index + 1 == path.getNameCount();
        try (WindowsHandle directory = parent.directory(path.getName(index), last && request.writable,
                last && request.createSubdirectory)) {
            chain.add(directory.identity());
            if (!last) {
                inspect(request, index + 1, directory, chain);
            }
            directory.verify();
        }
    }

    @Override
    public Entry lookup(Lookup request) throws WorkspaceException {
        request.validate();
        return access(request.root, request.expected, request.relative, true, WindowsHandle::entry);
    }

    @Override
    public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
        request.validate();
        access(request.root, request.expected, request.relative, false, child -> {
            child.list(directory, visitor);
            return null;
        });
    }

    @Override
    public ByteBuffer read(ReadRequest request) throws WorkspaceException {
        return access(request.root, request.expected, request.relative, false, child -> {
            request.verify(child.entry());
            return child.read(request.limit);
        });
    }

    private <T> T access(Path root, Identity expected, Path relative, boolean optional, WindowsHandle.Operation<T> operation)
            throws WorkspaceException {
        Path path = root.resolve(relative);
        checkPath(path);
        try (WindowsHandle drive = WindowsHandle.drive(path.getRoot())) {
            return drive.access(path, root, expected, optional, operation);
        } catch (LinkageError e) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }

    private static void checkPath(Path path) throws WorkspaceException {
        if (!Platform.isWindows() || !Platform.is64Bit()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        WindowsPath.validate(path.toString());
    }
}
