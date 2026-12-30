package io.foliumprism.execution.enums;

/**
 * 受信宿主对工作进程输入的许可清单。现有发行物只有自检 JVM，
 * 尚无通过平台验收的隔离启动器，不能把仓库内容交给它。
 */
public enum WorkerInput {

    /**
     * 随工作进程提供的固定 Java 样例，仅用于工程自检。
     */
    BUILT_IN_SAMPLE,

    /**
     * 来自用户指定仓库的分析输入，须先验证工作进程的隔离能力。
     */
    REPOSITORY;

    /**
     * 当前构建仅支持固定的内置样例，未获准的输入默认拒绝。
     *
     * @return 当前构建是否允许工作进程处理此类输入
     */
    public boolean isSupported() {
        return this == BUILT_IN_SAMPLE;
    }
}
