package io.foliumprism.resolution.enums;

/**
 * 对同一静态问题、同一上下文的整体判定
 */
public enum State {

    /**
     * 依据充分且满足所需的目标数量
     */
    RESOLVED,

    /**
     * 仍有可行目标，但缺少关键条件或无法唯一选择
     */
    CANDIDATE,

    /**
     * 当前无法建立可行的目标集合
     */
    UNRESOLVED,

    /**
     * 同一生效范围内存在相互矛盾的依据
     */
    CONFLICT
}
