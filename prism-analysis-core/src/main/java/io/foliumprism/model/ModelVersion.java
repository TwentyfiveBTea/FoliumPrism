package io.foliumprism.model;

import java.util.UUID;

/**
 * 封存快照前的工作区和固定输入身份。每次建图只接受本版本的记录
 */
public record ModelVersion(UUID workspace, String inputId) {

    public ModelVersion {
        if (workspace.version() != 4 || workspace.variant() != 2 || !inputId.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("语义版本无效");
        }
    }

    public SemanticRecord record(Fact fact) {
        return record(fact, Basis.empty());
    }

    public SemanticRecord record(Fact fact, Basis basis) {
        return new SemanticRecord(this, fact, basis);
    }
}
