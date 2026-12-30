package io.foliumprism.application.task.exception;

import io.foliumprism.api.task.enums.TaskCode;

/**
 * 用稳定原因拒绝请求或中止任务，不回显调用参数和底层异常
 */
public final class TaskException extends RuntimeException {

    private final TaskCode code;

    public TaskException(TaskCode code) {
        super(code.name());
        this.code = code;
    }

    /**
     * 返回受控的失败原因，调用者不解析异常消息
     */
    public TaskCode code() {
        return code;
    }
}
