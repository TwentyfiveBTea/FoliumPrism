package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.Diagnostic;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.TaskReceipt.Version;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.budget.BudgetPlan;
import io.foliumprism.application.budget.BudgetPlanner;
import io.foliumprism.application.task.TaskSource.Contribution;
import io.foliumprism.application.task.TaskSource.Item;
import io.foliumprism.application.task.TaskSource.Problem;
import io.foliumprism.application.task.enums.InputKind;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.workspace.access.LocalEvidenceAccess;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.project.ProjectIndex;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.*;

/**
 * 单次尝试的可变账本。只在宿主协调器的短临界区修改，对外仅返回不可变回执
 */
final class TaskRun {

    final UUID id = UUID.randomUUID();
    final UUID parent;
    final AnalysisRequest request;
    final TaskSource.Revision revision;
    final Version base;
    private final Version visibleBase;
    final TaskSource.Attempt attempt;
    TaskBudget budget;
    BudgetPlanner planner;
    BudgetPlan assessment;
    final boolean inventoryOnly;
    TaskCoordinator.InputIntent inputIntent;
    boolean dispatching;
    final long createdNanos;
    final Map<UUID, Long> moduleNanos = new HashMap<>();
    final List<UUID> accepted = new ArrayList<>();
    private final Instant createdAt = Instant.now();
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private final Map<TaskCode, Integer> counts = new EnumMap<>(TaskCode.class);

    TaskState state = ACCEPTED;
    private TaskStage stage = TaskStage.PREFLIGHT;
    private long stageStarted;
    private final Map<TaskStage, Long> stageNanos = new EnumMap<>(TaskStage.class);
    TaskCode stop;
    ExecutionResources.Lease lease;
    ExecutionResources.Allocation allocation;
    ScheduledFuture<?> deadline;
    long alarm;
    long memoryBytes;
    long tempBytes;
    Integer total;
    int enumerated;
    int discovered;
    DiscoveryResult inventory;
    InputManifest manifest;
    AnalysisRequest projectRequest;
    ProjectIndex project;
    LocalEvidenceAccess evidenceAccess;
    boolean currentProject;
    private long inputBytes;
    long logBytes;
    private int failed;
    private int skipped;
    private boolean truncated;
    private Instant startedAt;
    private Instant endedAt;
    private TaskCode reason;
    private Version committed;
    private UUID resultId;

    TaskRun(AnalysisRequest request, UUID parent, TaskSource.Revision revision, Version base, boolean inventoryOnly,
            boolean showReference, long createdNanos) {
        this.createdNanos = createdNanos;
        this.stageStarted = createdNanos;
        this.request = request;
        this.parent = parent;
        this.revision = revision;
        this.base = base;
        this.visibleBase = showReference ? base : new Version(base.generation(), null);
        this.inventoryOnly = inventoryOnly;
        this.attempt = new TaskSource.Attempt(id, request, revision);
        this.budget = request.budget();
    }

    private void transition(TaskState next) {
        if (!state.canMoveTo(next)) {
            throw new TaskException(INVALID_STATE);
        }
        if (next.terminal()) {
            stageNanos.put(stage, System.nanoTime() - stageStarted);
        }
        state = next;
    }

    void reading(long bytes) {
        if (stage == TaskStage.DISCOVERY) {
            enter(TaskStage.FREEZE);
        }
        inputBytes = bytes;
    }

    void enter(TaskStage next) {
        long now = System.nanoTime();
        stageNanos.put(stage, now - stageStarted);
        stageStarted = now;
        stage = next;
    }

    void begin() {
        transition(RUNNING);
        startedAt = Instant.now();
        enter(TaskStage.DISCOVERY);
    }

    boolean reserve(Item item) {
        ResourceLimit unit = item.kind() == InputKind.JAVA ? JAVA_BYTES : CONFIG_BYTES;
        if (!budget.fits(unit, 0, item.bytes())) {
            skip(item, FILE_LIMIT);
            return false;
        }
        if (!budget.fits(INPUT_BYTES, inputBytes, item.bytes())
                || !budget.fits(MEMORY_BYTES, memoryBytes, item.memoryBytes())
                || !budget.fits(TEMP_BYTES, tempBytes, item.tempBytes())
                || !lease.reserve(item.memoryBytes(), item.tempBytes())) {
            skip(item, RESOURCE_LIMIT);
            return false;
        }
        inputBytes += item.bytes();
        memoryBytes += item.memoryBytes();
        tempBytes += item.tempBytes();
        return true;
    }

    private void skip(Item item, TaskCode code) {
        skipped++;
        report(code, item.id(), null);
    }

    void fileFailure(Item item, TaskCode code) {
        failed++;
        report(code, item.id(), null);
    }

    /**
     * 先核对整份贡献，再采纳诊断和文件引用。缺封口只丢弃该独立单元，越权或错序中止整次任务
     */
    void accept(Item item, Contribution result) {
        if (result == null || !id.equals(result.runId()) || !item.id().equals(result.fileId())
                || result.protocol() != 1 || result.sequence() != 1
                || result.frameBytes() <= 0 || result.logBytes() < 0) {
            throw new TaskException(PROTOCOL_ERROR);
        }
        if (!budget.fits(LOG_BYTES, logBytes, result.logBytes())) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        logBytes += result.logBytes();
        if (!result.sealed() || !budget.fits(FRAME_BYTES, 0, result.frameBytes())) {
            fileFailure(item, result.sealed() ? RESOURCE_LIMIT : WORKER_FAILED);
            return;
        }
        boolean usable = true;
        for (Problem problem : result.problems()) {
            if (problem.code() == null || problem.subjectId() == null || problem.startUtf16() < 0
                    || problem.endUtf16() < problem.startUtf16() || problem.endUtf16() > item.utf16Length()) {
                throw new TaskException(PROTOCOL_ERROR);
            }
            switch (problem.code()) {
                case SYNTAX_ERROR -> usable = false;
                case MISSING_SOURCE, MISSING_DEPENDENCY, MISSING_CONFIG, BINDING_CONFLICT -> {
                    // 语义未解不改变文件的采集完整性
                }
                default -> throw new TaskException(PROTOCOL_ERROR);
            }
        }
        for (Problem problem : result.problems()) {
            report(problem.code(), problem.subjectId(),
                    new Diagnostic.Location(item.id(), problem.startUtf16(), problem.endUtf16()));
        }
        if (usable) {
            accepted.add(item.id());
        } else {
            failed++;
        }
    }

    private void report(TaskCode code, UUID subject, Diagnostic.Location location) {
        report(code, stage, subject, location);
    }

    private void report(TaskCode code, TaskStage origin, UUID subject, Diagnostic.Location location) {
        counts.merge(code, 1, Integer::sum);
        if (diagnostics.size() < budget.limit(DIAGNOSTICS)) {
            diagnostics.add(new Diagnostic(code, origin, subject, location));
        } else {
            truncated = true;
        }
    }

    boolean incomplete() {
        return failed > 0 || skipped > 0;
    }

    void verify() {
        enter(TaskStage.RESOLVE);
        if (accepted.size() + failed + skipped != total) {
            throw new TaskException(INVALID_RESULT);
        }
        if (accepted.isEmpty()) {
            throw new TaskException(counts.containsKey(FILE_LIMIT) || counts.containsKey(RESOURCE_LIMIT)
                    ? RESOURCE_LIMIT : NO_USABLE_INPUT);
        }
        transition(VERIFYING);
        enter(TaskStage.VERIFY);
    }

    /**
     * 发现缺口与文件解析失败分阶段汇总，不向已验证文件列表写入临时标识
     * 发现清单仅保留发现阶段的计数与明细。解析失败按诊断码计入回执，摘要受展示上限约束
     * 工程部分交付时可从语义图追溯文件级解析诊断，没有可用输入时不交付语义图
     */
    void finishDiscovery(DiscoveryResult result, int usable, Map<TaskCode, Integer> failures) {
        result.counts().forEach((reason, count) -> {
            TaskCode issue = reason.issue();
            if (issue != null) {
                report(issue, TaskStage.DISCOVERY, null, null);
                counts.merge(issue, count - 1, Integer::sum);
            }
        });
        inventory = result;
        // 工程任务只计算已归属文件。孤立配置仍留在发现清单中，计入跳过
        failures.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            report(entry.getKey(), TaskStage.PARSE, null, null);
            counts.merge(entry.getKey(), entry.getValue() - 1, Integer::sum);
            failed += entry.getValue();
        });
        skipped = result.files().size() - usable - failed;
        if (usable == 0) {
            fail(counts.containsKey(FILE_LIMIT) || counts.containsKey(RESOURCE_LIMIT)
                    ? RESOURCE_LIMIT : NO_USABLE_INPUT);
            return;
        }
        if (result.complete()) {
            total = discovered;
        }
        transition(VERIFYING);
        transition(result.complete() && failed == 0 ? SUCCEEDED : PARTIAL);
        endedAt = Instant.now();
    }

    void finish(UUID result, Version version) {
        transition(incomplete() ? PARTIAL : SUCCEEDED);
        resultId = result;
        committed = version;
        endedAt = Instant.now();
    }

    void fail(TaskCode code) {
        transition(code == TaskCode.CANCELLED ? TaskState.CANCELLED : FAILED);
        reason = code;
        report(code, null, null);
        endedAt = Instant.now();
    }

    boolean retryable() {
        return (!inventoryOnly || inputIntent != null) && (state == PARTIAL || reason != null && reason.retryable());
    }

    TaskReceipt receipt() {
        int succeeded = inventory == null ? accepted.size() : discovered - skipped - failed;
        // 发现提前结束时总量未知，仍须核算已经发现但尚未交付的文件
        int known = total != null ? total : discovered;
        int pending = known - succeeded - failed - skipped;
        Map<TaskStage, Long> elapsed = new EnumMap<>(stageNanos);
        if (!state.terminal()) {
            elapsed.put(stage, System.nanoTime() - stageStarted);
        }
        TaskReceipt.Progress progress = new TaskReceipt.Progress(total, succeeded, failed, skipped,
                pending, inputBytes, logBytes, elapsed, enumerated, discovered);
        return new TaskReceipt(id, parent, request, state, stage, createdAt, startedAt, endedAt, progress,
                reason, diagnostics, counts, truncated, retryable(), visibleBase, committed, resultId,
                resultId == null ? List.of() : accepted);
    }
}
