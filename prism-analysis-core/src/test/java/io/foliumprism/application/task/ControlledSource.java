package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.application.task.enums.InputKind;

import java.util.List;
import java.util.UUID;

/**
 * 用可控的工作单元测试编排，不启动解析器或访问外部仓库
 */
public class ControlledSource implements TaskSource {

    volatile Revision revision = new Revision(UUID.randomUUID(), UUID.randomUUID());
    final UUID module = UUID.randomUUID();
    final Item item = file(10);
    volatile Plan plan = new Plan(1, List.of(item));
    volatile UUID result = UUID.randomUUID();

    Item file(int size) {
        return new Item(UUID.randomUUID(), module, InputKind.JAVA, size, size, size, size);
    }

    @Override
    public Revision current(AnalysisRequest request) {
        return revision;
    }

    @Override
    public Plan discover(Attempt attempt) throws Exception {
        return plan;
    }

    @Override
    public Contribution process(Attempt attempt, Item file) throws Exception {
        return new Contribution(attempt.runId(), file.id(), 1, 1, true, 1, 0, List.of());
    }

    @Override
    public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
        return result;
    }
}
