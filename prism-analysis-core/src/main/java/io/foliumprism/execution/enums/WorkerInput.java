package io.foliumprism.execution.enums;

import io.foliumprism.execution.isolation.WorkerIsolation;

/**
 * 工作进程的输入类型。仅内置样例可交给普通自检 JVM
 */
public enum WorkerInput {

    /**
     * 随工作进程提供的固定 Java 样例，仅用于工程自检
     */
    BUILT_IN_SAMPLE,

    /**
     * 来自用户指定仓库的分析输入，须先验证工作进程的隔离能力
     */
    REPOSITORY;

    /**
     * 仅表示当前发行物的能力声明。实际读取还需逐次核验授权与隔离策略
     *
     * @return 当前构建是否具备该输入类型的候选执行入口
     */
    public boolean isSupported() {
        return this == BUILT_IN_SAMPLE || WorkerIsolation.installed().hasCandidate();
    }
}
