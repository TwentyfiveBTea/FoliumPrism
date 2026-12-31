package io.foliumprism.api.task.enums;

import static io.foliumprism.api.task.enums.Impact.*;
import static io.foliumprism.api.task.enums.Recovery.*;
import static io.foliumprism.api.task.enums.Severity.*;

/**
 * 任务及文件诊断的固定分类。恢复动作只提供建议，重试仍需重新鉴权
 */
public enum TaskCode {

    /**
     * 无权操作或授权已撤回
     */
    DENIED(FATAL, TASK, CHECK_ACCESS, false),

    /**
     * 隔离、环境或能力未满足要求
     */
    UNSUPPORTED(FATAL, TASK, CHECK_ENVIRONMENT, false),

    /**
     * 宿主或工作区的在途任务已满
     */
    BUSY(WARN, TASK, RETRY, true),

    /**
     * 所属工作区内没有该任务
     */
    NOT_FOUND(ERROR, TASK, NONE, false),

    /**
     * 请求或输入清单不合法
     */
    INVALID_INPUT(FATAL, TASK, FIX_SOURCE, false),

    /**
     * 当前状态禁止该操作
     */
    INVALID_STATE(ERROR, TASK, NONE, false),

    /**
     * 已选文件在处理前消失
     */
    MISSING_FILE(ERROR, FILE, FIX_SOURCE, true),

    /**
     * 关联目标的源码未包含在当前选定范围内
     */
    MISSING_SOURCE(WARN, RECORD, REVIEW_BINDING, false),

    /**
     * 文件语法损坏
     */
    SYNTAX_ERROR(ERROR, FILE, FIX_SOURCE, true),

    /**
     * 依赖不全，保留可证事实
     */
    MISSING_DEPENDENCY(WARN, RECORD, PROVIDE_DEPENDENCY, true),

    /**
     * 配置引用缺失
     */
    MISSING_CONFIG(WARN, FIELD, PROVIDE_CONFIG, true),

    /**
     * 目标服务缺少可核验的名称或绑定
     */
    UNKNOWN_SERVICE(WARN, RECORD, REVIEW_BINDING, false),

    /**
     * 显式请求地址尚未解析
     */
    UNKNOWN_ADDRESS(WARN, RECORD, PROVIDE_CONFIG, true),

    /**
     * 已知服务没有兼容的接口
     */
    NO_ROUTE(WARN, RECORD, REVIEW_BINDING, false),

    /**
     * 已知请求直连外部地址，当前范围没有本地目标
     */
    DIRECT_EXTERNAL(INFO, RECORD, NONE, false),

    /**
     * 引用未确定，具体原因及最后可定位的主体见语义判定
     */
    UNRESOLVED_REFERENCE(WARN, RECORD, REVIEW_BINDING, false),

    /**
     * 关系证据互相冲突
     */
    BINDING_CONFLICT(WARN, RECORD, REVIEW_BINDING, false),

    /**
     * 单文件超过上限
     */
    FILE_LIMIT(ERROR, FILE, REDUCE_SCOPE, true),

    /**
     * 输入、内存、临时或输出预算不足
     */
    RESOURCE_LIMIT(ERROR, SCOPE, REDUCE_SCOPE, true),

    /**
     * 没有可核验的独立结果
     */
    NO_USABLE_INPUT(FATAL, SCOPE, FIX_SOURCE, true),

    /**
     * 执行单元异常退出或未封口
     */
    WORKER_FAILED(ERROR, MODULE, CHECK_ENVIRONMENT, true),

    /**
     * 贡献归属、位置或协议非法
     */
    PROTOCOL_ERROR(FATAL, TASK, CHECK_ENVIRONMENT, false),

    /**
     * 读取或释放文件失败
     */
    IO_FAILURE(ERROR, FILE, RETRY, true),

    /**
     * 任务总时间已耗尽
     */
    TIMEOUT(FATAL, TASK, REDUCE_SCOPE, true),

    /**
     * 模块处理超时
     */
    MODULE_TIMEOUT(FATAL, MODULE, REDUCE_SCOPE, true),

    /**
     * 提交前主动取消
     */
    CANCELLED(INFO, TASK, RETRY, true),

    /**
     * 中断后未在宽限内退出，占用仍被隔离
     */
    CLEANUP_TIMEOUT(FATAL, TASK, CHECK_ENVIRONMENT, false),

    /**
     * 输入修订已变化
     */
    INPUT_CHANGED(FATAL, SCOPE, RETRY, true),

    /**
     * 候选结果校验不通过
     */
    INVALID_RESULT(FATAL, TASK, CHECK_ENVIRONMENT, false),

    /**
     * 同一范围已有新的生效代次
     */
    STALE_BASE(FATAL, SCOPE, RETRY, true),

    /**
     * 提交状态未核实，禁止盲目重发
     */
    COMMIT_UNKNOWN(FATAL, SCOPE, VERIFY_COMMIT, false),

    /**
     * 未预期内部异常
     */
    INTERNAL_ERROR(FATAL, TASK, CHECK_ENVIRONMENT, false);

    private final Severity severity;
    private final Impact impact;
    private final Recovery recovery;
    private final boolean retryable;

    TaskCode(Severity severity, Impact impact, Recovery recovery, boolean retryable) {
        this.severity = severity;
        this.impact = impact;
        this.recovery = recovery;
        this.retryable = retryable;
    }

    /**
     * 返回该原因对应的严重程度
     */
    public Severity severity() {
        return severity;
    }

    /**
     * 返回影响范围
     */
    public Impact impact() {
        return impact;
    }

    /**
     * 返回建议恢复动作
     */
    public Recovery recovery() {
        return recovery;
    }

    /**
     * 说明该原因是否允许重新尝试，重试前仍须核对当前授权
     */
    public boolean retryable() {
        return retryable;
    }
}
