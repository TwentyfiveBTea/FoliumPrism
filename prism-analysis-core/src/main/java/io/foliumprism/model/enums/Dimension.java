package io.foliumprism.model.enums;

import io.foliumprism.identity.StableIds;

/**
 * 推导时实际读取的修订维度
 */
public enum Dimension {

    /**
     * 对象的语义内容
     */
    SEMANTIC,

    /**
     * 可核对的来源位置和版本
     */
    LOCATION,

    /**
     * 上游判断所使用的依据
     */
    BASIS;

    /**
     * 返回本维度在给定修订中的摘要
     */
    public String hash(StableIds.Revision revision) {
        return switch (this) {
            case SEMANTIC -> revision.semanticHash();
            case LOCATION -> revision.locationHash();
            case BASIS -> revision.basisHash();
        };
    }
}
