package io.foliumprism.workspace.access;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.MacOsSecureFileAccess;

import java.nio.file.Path;
import java.util.function.Supplier;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.UNSUPPORTED;

/**
 * 独立清单按本次宿主能力准入。项目配置和历史回执不能指定平台、访问器或放宽策略
 */
record InventoryAdmission(Supplier<Host> current, FileAccessProvider provider) {

    private static final String POLICY = "local-apfs-metadata-v1";

    /**
     * 新请求按支持的系统和 JDK 系列判定，运行期间绑定完整环境。卷和根身份由平台句柄逐次核验
     */
    record Host(String os, String version, String arch, Runtime.Version runtime, boolean nativeReady, String policy) {

        // JNA 在当前类加载器内固定，首次鉴权后才初始化原生桥
        private static final boolean NATIVE_READY = FileAccessProvider.nativeAvailable();

        boolean supported() {
            return MacOsSecureFileAccess.supportsMac(os, arch, version)
                    && runtime != null && runtime.feature() == 21 && runtime.pre().isEmpty()
                    && nativeReady && POLICY.equals(policy);
        }
    }

    static InventoryAdmission installed() {
        return new InventoryAdmission(InventoryAdmission::host, FileAccessProvider::current);
    }

    static Host host() {
        return new Host(System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"),
                Runtime.version(), Host.NATIVE_READY, POLICY);
    }

    /**
     * 先验权再检查能力，枚举和交付期间一旦环境或授权变化就停止本次请求
     */
    GuardedFileAccess open(ExecutionResources resources, Runnable authority, Path descriptor) throws WorkspaceException {
        authority.run();
        Host host = current.get();
        if (resources == null || resources.isClosed() || host == null || !host.supported()) {
            throw new WorkspaceException(UNSUPPORTED);
        }
        Runnable check = () -> {
            authority.run();
            if (Thread.currentThread().isInterrupted()) {
                throw new TaskException(TaskCode.CANCELLED);
            }
            if (resources.isClosed() || !host.equals(current.get())) {
                throw new TaskException(TaskCode.UNSUPPORTED);
            }
        };
        try {
            return new GuardedFileAccess(provider.open(), null, check, descriptor);
        } catch (LinkageError unavailable) {
            throw new WorkspaceException(UNSUPPORTED);
        }
    }
}
