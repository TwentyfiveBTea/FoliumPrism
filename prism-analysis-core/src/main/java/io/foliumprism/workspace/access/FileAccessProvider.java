package io.foliumprism.workspace.access;

import com.sun.jna.Native;
import com.sun.jna.platform.FileUtils;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.MacOsSecureFileAccess;
import io.foliumprism.workspace.platform.windows.WindowsSecureFileAccess;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.UNSUPPORTED;

/**
 * 按宿主 JVM 的运行环境选择文件访问实现。工作区和目标项目不能指定实现
 */
@FunctionalInterface
interface FileAccessProvider {

    SecureFileAccess open() throws WorkspaceException;

    static SecureFileAccess current() throws WorkspaceException {
        if (!nativeAvailable()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        return select(System.getProperty("os.name", ""), System.getProperty("os.arch", ""),
                System.getProperty("os.version", ""));
    }

    /**
     * 清单与分析均在打开目标前核对原生桥，要求两包版本一致且具有 64 位指针
     */
    static boolean nativeAvailable() {
        try {
            String version = Native.class.getPackage().getImplementationVersion();
            return version != null && !version.isBlank() && Native.POINTER_SIZE == Long.BYTES
                    && version.equals(FileUtils.class.getPackage().getImplementationVersion());
        } catch (LinkageError missing) {
            return false;
        }
    }

    static SecureFileAccess select(String os, String arch, String version) throws WorkspaceException {
        if (MacOsSecureFileAccess.supportsMac(os, arch, version)) {
            return new MacOsSecureFileAccess();
        }
        if (os.startsWith("Windows ") && ("amd64".equals(arch) || "aarch64".equals(arch))) {
            return new WindowsSecureFileAccess();
        }
        throw new WorkspaceException(UNSUPPORTED);
    }
}
