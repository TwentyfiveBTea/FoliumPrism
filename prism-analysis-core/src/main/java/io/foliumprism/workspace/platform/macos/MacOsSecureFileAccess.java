package io.foliumprism.workspace.platform.macos;

import io.foliumprism.workspace.access.SecureFileAccess;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * macOS 本地 APFS 的工作区访问实现。原生描述符的打开、身份校验和释放由 DarwinHandle 管理
 */
public final class MacOsSecureFileAccess implements SecureFileAccess {

    /**
     * 清单和分析共用已适配的系统系列。打开目录时仍须通过原生句柄核验架构和本地 APFS
     */
    public static boolean supportsMac(String os, String arch, String version) {
        return "Mac OS X".equals(os) && "aarch64".equals(arch) && version != null
                && version.matches("26\\.[0-9]+(?:\\.[0-9]+)?");
    }

    @Override
    public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        return DarwinHandle.inspect(request);
    }

    @Override
    public Entry lookup(Lookup request) throws WorkspaceException {
        request.validate();
        return DarwinHandle.lookup(request);
    }

    @Override
    public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
        request.validate();
        DarwinHandle.list(request, directory, visitor);
    }

    @Override
    public ByteBuffer read(ReadRequest request) throws WorkspaceException {
        return DarwinHandle.read(request);
    }
}
