package io.foliumprism.api.task.enums;

/**
 * 宿主允许的首轮资源上限。字节和毫秒均含上限
 */
public enum ResourceLimit {

    /**
     * 单次选择的项目根目录数量
     */
    REPOSITORIES(16, 32),

    /**
     * 从仓库根起计算的目录层数
     */
    DIRECTORY_DEPTH(32),

    /**
     * 发现期间实际枚举的目录项数量，含随后被排除的项
     */
    ENTRIES(100_000, 200_000),

    /**
     * 工作区描述字节数
     */
    WORKSPACE_BYTES(128 * 1024),

    /**
     * 单份 Java 源码字节数
     */
    JAVA_BYTES(2 * 1024 * 1024),

    /**
     * 单份配置字节数
     */
    CONFIG_BYTES(256 * 1024),

    /**
     * 单任务净输入总字节数
     */
    INPUT_BYTES(128 * 1024 * 1024, 256L << 20),

    /**
     * 单任务纳入的文件数
     */
    FILES(10_000, 20_000),

    /**
     * 单份语义图中的全部记录，包含关系与诊断
     */
    RECORDS(300_000, 600_000),

    /**
     * 单份语义图中的关系数，平行边分别计数
     */
    RELATIONS(100_000, 200_000),

    /**
     * 单个判定允许的目标选项数，含排除项
     */
    OPTIONS(1_000),

    /**
     * 单任务候选工作集预留字节数
     */
    MEMORY_BYTES(256 * 1024 * 1024),

    /**
     * 单任务临时空间预留字节数
     */
    TEMP_BYTES(768 * 1024 * 1024, 2L << 30),

    /**
     * 单包语义数据文件的字节预算，清单和单行另行限制
     */
    PACKAGE_BYTES(256 << 20, 1L << 30),

    /**
     * 最多接收的日志字节数
     */
    LOG_BYTES(1024 * 1024),

    /**
     * 单帧最大字节数
     */
    FRAME_BYTES(1024 * 1024),

    /**
     * 可展示的诊断条数
     */
    DIAGNOSTICS(5_000),

    /**
     * 含排队的任务时限
     */
    TASK_MILLIS(300_000, 600_000),

    /**
     * 单模块累计处理时限
     */
    MODULE_MILLIS(90_000),

    /**
     * 中断后退出宽限
     */
    CLEANUP_MILLIS(2_000);

    private final int maximum;

    private final long ceiling;

    ResourceLimit(int maximum) {
        this(maximum, maximum);
    }

    ResourceLimit(int maximum, long ceiling) {
        this.ceiling = ceiling;
        this.maximum = maximum;
    }

    /**
     * 返回宿主允许的默认上限
     */
    public int maximum() {
        return maximum;
    }

    /**
     * 当前实现能接收的最大值，宿主仍须根据实际验证范围单独授权
     */
    public long ceiling() {
        return ceiling;
    }

    /**
     * 只有项目规模项允许受信宿主提高默认额度
     */
    public boolean scalable() {
        return ceiling > maximum;
    }
}
