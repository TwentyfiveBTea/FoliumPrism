package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.enums.InputKind;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 受信宿主提供的任务执行边界，仅交接受控元数据。不能把此接口交给目标项目实现
 * 发现和处理须遵守预算、响应中断并释放自有资源。仓库分析仍须通过工作区准入
 */
public interface TaskSource {

    /**
     * 读取宿主当前授权与输入修订。无权时返回 null。仅取内存中的原子视图，不执行 I/O 或回调
     */
    Revision current(AnalysisRequest request);

    /**
     * 每次尝试独立取得输入清单。发现端也须在分配和读取前检查请求预算
     */
    Plan discover(Attempt attempt) throws Exception;

    /**
     * 执行一个已预留额度的工作单元。贡献必须来自本次尝试且已经独立封口
     */
    Contribution process(Attempt attempt, Item item) throws Exception;

    /**
     * 校验本次可用部分并返回会话内结果引用。返回 null 表示校验失败
     */
    UUID verify(Attempt attempt, List<UUID> files) throws Exception;

    /**
     * 每次执行独立传入上下文，避免执行端依赖全局当前工作区或沿用上次请求
     */
    record Attempt(UUID runId, AnalysisRequest request, Revision revision) {}

    /**
     * 授权或根绑定的任何变更均应更新 grant。输入版本独立变化
     */
    record Revision(UUID grant, UUID input) {

        public Revision {
            Objects.requireNonNull(grant);
            Objects.requireNonNull(input);
        }
    }

    /**
     * 输入均来自同一修订，文件范围已经由宿主选定
     */
    record Plan(long workspaceBytes, List<Item> items) {

        public Plan {
            items = List.copyOf(items);
        }
    }

    /**
     * 仅记录授权逻辑标识、源码长度及处理前必须预留的工作集和暂存字节
     */
    record Item(UUID id, UUID moduleId, InputKind kind, long bytes, int utf16Length,
                long memoryBytes, long tempBytes) {

        public Item {
            Objects.requireNonNull(id);
            Objects.requireNonNull(moduleId);
            Objects.requireNonNull(kind);
            if (bytes < 0 || utf16Length < 0 || utf16Length > bytes || memoryBytes < 0 || tempBytes < 0) {
                throw new IllegalArgumentException("无效的输入用量");
            }
        }
    }

    /**
     * 文件内的一项诊断，subjectId 可关联到具体声明或关系
     */
    record Problem(TaskCode code, UUID subjectId, int startUtf16, int endUtf16) {}

    /**
     * 宿主对一次单文件交接的核验信息。序号从 1 开始，不接受原始消息或异常文本
     */
    record Contribution(UUID runId, UUID fileId, int protocol, int sequence, boolean sealed,
                        long frameBytes, long logBytes, List<Problem> problems) {

        public Contribution {
            problems = List.copyOf(problems);
        }
    }
}
