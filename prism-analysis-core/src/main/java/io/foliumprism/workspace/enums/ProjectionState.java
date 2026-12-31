package io.foliumprism.workspace.enums;

/**
 * 单个配置来源可获准披露的状态，不代表覆盖后的生效判断
 */
public enum ProjectionState {

    /**
     * 已核实的可公开字面值
     */
    KNOWN,

    /**
     * 当前输入无法静态确定
     */
    UNKNOWN,

    /**
     * 未获准披露原值
     */
    RESTRICTED,

    /**
     * 存在同级冲突，不能选取唯一值
     */
    CONFLICT
}
