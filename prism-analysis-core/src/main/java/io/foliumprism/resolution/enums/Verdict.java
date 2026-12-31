package io.foliumprism.resolution.enums;

/**
 * 同一判定内对单个目标的评价
 */
public enum Verdict {

    /**
     * 目标满足已核实的全部限制，最终只有已解析判定允许保留此值
     */
    ACCEPT,

    /**
     * 暂无法排除，仍需补充依据
     */
    POSSIBLE,

    /**
     * 已明确不符合条件，只供解释
     */
    EXCLUDE,

    /**
     * 证据相互矛盾，保留目标及其争议依据
     */
    DISPUTED
}
