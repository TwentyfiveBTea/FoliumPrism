package io.foliumprism.api.task.enums;

/**
 * 当前执行阶段，终态保留最后阶段
 */
public enum TaskStage {

    /**
     * 授权及预算预检
     */
    PREFLIGHT,

    /**
     * 确认本次文件清单
     */
    DISCOVERY,

    /**
     * 固定输入字节并复核工作区、仓库版本和文件身份
     */
    FREEZE,

    /**
     * 受控处理输入
     */
    PARSE,

    /**
     * 汇总独立贡献
     */
    RESOLVE,

    /**
     * 校验候选结果
     */
    VERIFY,

    /**
     * 检查并切换生效基准
     */
    COMMIT,

    /**
     * 回收占用资源
     */
    CLEANUP
}
