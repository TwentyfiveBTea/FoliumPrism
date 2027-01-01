package io.foliumprism.execution.isolation;

import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.workspace.platform.macos.MacOsSecureFileAccess;

/**
 * 按已适配的系统和运行时系列选择启动器。实际文件系统、程序完整性与隔离能力分别复验
 */
record WorkerRuntime(String os, String version, String architecture, Runtime.Version java, int protocol, String policy) {

    static WorkerRuntime current() {
        return new WorkerRuntime(System.getProperty("os.name"), System.getProperty("os.version"),
                System.getProperty("os.arch"), Runtime.version(), WorkerProtocol.PRISM_LINK_VERSION, MacOsWorker.POLICY);
    }

    boolean supported() {
        return MacOsSecureFileAccess.supportsMac(os, architecture, version)
                && java != null && java.feature() == 21 && java.pre().isEmpty()
                && protocol == WorkerProtocol.PRISM_LINK_VERSION && MacOsWorker.POLICY.equals(policy);
    }
}
