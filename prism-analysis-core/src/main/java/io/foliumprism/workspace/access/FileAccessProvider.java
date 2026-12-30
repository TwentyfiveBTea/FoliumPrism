package io.foliumprism.workspace.access;

import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.MacOsSecureFileAccess;
import io.foliumprism.workspace.platform.windows.WindowsSecureFileAccess;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.UNSUPPORTED;

/**
 * 按宿主 JVM 的运行环境选择文件访问实现。工作区和目标项目不能指定实现。
 */
final class FileAccessProvider {

    private FileAccessProvider() {}

    static SecureFileAccess current() throws WorkspaceException {
        return select(System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                System.getProperty("os.version", ""));
    }

    static SecureFileAccess select(String os, String arch, String version) throws WorkspaceException {
        if ("Mac OS X".equals(os) && "aarch64".equals(arch) && version.startsWith("26.")) {
            return new MacOsSecureFileAccess();
        }
        if (os.startsWith("Windows ") && ("amd64".equals(arch) || "aarch64".equals(arch))) {
            return new WindowsSecureFileAccess();
        }
        throw new WorkspaceException(UNSUPPORTED);
    }
}
