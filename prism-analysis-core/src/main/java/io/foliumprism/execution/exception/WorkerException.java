package io.foliumprism.execution.exception;

import io.foliumprism.api.task.enums.TaskCode;

import java.io.IOException;

/**
 * 宿主仅向调用方交付稳定的失败分类，不包含启动命令、通信内容或平台错误原文
 */
public final class WorkerException extends IOException {

    private final TaskCode code;

    public WorkerException(TaskCode code) {
        super(code.name());
        this.code = code;
    }

    public TaskCode code() {
        return code;
    }
}
