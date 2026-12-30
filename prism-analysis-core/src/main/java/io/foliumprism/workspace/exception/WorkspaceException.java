package io.foliumprism.workspace.exception;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;

import java.io.IOException;

/**
 * 工作区拒绝原因仅携带固定分类，避免从路径、系统消息或异常链回显输入。
 */
public final class WorkspaceException extends IOException {

    private final WorkspaceRejectionReason reason;

    /**
     * 仅使用固定的拒绝原因构造异常。
     */
    public WorkspaceException(WorkspaceRejectionReason reason) {
        super(reason.name());
        this.reason = reason;
    }

    /**
     * 返回供调用方判断的拒绝原因。
     */
    public WorkspaceRejectionReason reason() {
        return reason;
    }
}
