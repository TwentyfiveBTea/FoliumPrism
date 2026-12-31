package io.foliumprism.model;

import io.foliumprism.identity.StableIds;

/**
 * 同一固定输入内的逻辑对象，修订由三份投影计算，不能由调用方指定
 */
public final class SemanticRecord {

    private final ModelVersion version;
    private final Fact fact;
    private final Basis basis;
    private final String id;
    private final StableIds.Revision revision;

    SemanticRecord(ModelVersion version, Fact fact, Basis basis) {
        this.version = version;
        this.fact = fact;
        this.basis = basis;
        id = fact.id(version.workspace());
        revision = StableIds.revision(fact.type().name(), id, fact.data(), fact.location(), basis.projection());
    }

    public ModelVersion version() {
        return version;
    }

    public Fact fact() {
        return fact;
    }

    public Basis basis() {
        return basis;
    }

    public String id() {
        return id;
    }

    public StableIds.Revision revision() {
        return revision;
    }
}
