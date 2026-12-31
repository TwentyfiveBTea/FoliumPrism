package io.foliumprism.workspace.enums;

import io.foliumprism.api.task.enums.TaskCode;

/**
 * 默认排除项与影响覆盖范围的缺口分开计数，只有缺口会生成任务诊断
 */
public enum DiscoveryReason {

    /**
     * 版本控制目录
     */
    VCS,

    /**
     * 工具状态、缓存或开发环境配置
     */
    TOOL,

    /**
     * 外部依赖
     */
    DEPENDENCY,

    /**
     * 构建目录或二进制产物
     */
    BUILD,

    /**
     * 未单独授权的生成源码
     */
    GENERATED,

    /**
     * 非生产源集
     */
    TEST,

    /**
     * 日志文件
     */
    LOG,

    /**
     * 不属于本次发现范围的文件类型
     */
    OTHER,

    /**
     * 隐藏项或访问策略保留的路径
     */
    RESTRICTED,

    /**
     * 找不到指定生产源根，应改传模块根或在外置描述中指定正确源根
     */
    SOURCE_ROOT_MISSING(TaskCode.MISSING_FILE),

    /**
     * 选定仓库、文件或已发现目录消失
     */
    MISSING(TaskCode.MISSING_FILE),

    /**
     * 单个输入超过对应类型的字节上限
     */
    FILE_SIZE(TaskCode.FILE_LIMIT),

    /**
     * 目录深度超过本次允许的层数
     */
    DEPTH(TaskCode.RESOURCE_LIMIT),

    /**
     * 已枚举到目录项数量上限
     */
    ENTRY_COUNT(TaskCode.RESOURCE_LIMIT),

    /**
     * 达到本次文件数量上限
     */
    FILE_COUNT(TaskCode.RESOURCE_LIMIT),

    /**
     * 累计净输入字节数超限
     */
    INPUT_SIZE(TaskCode.RESOURCE_LIMIT),

    /**
     * 本次发现的清单工作集预留额度不足
     */
    MEMORY(TaskCode.RESOURCE_LIMIT),

    /**
     * 此前已达到全局上限，未进入该仓库
     */
    NOT_SCANNED(TaskCode.RESOURCE_LIMIT);

    private final TaskCode issue;

    DiscoveryReason() {
        this(null);
    }

    DiscoveryReason(TaskCode issue) {
        this.issue = issue;
    }

    public TaskCode issue() {
        return issue;
    }
}
