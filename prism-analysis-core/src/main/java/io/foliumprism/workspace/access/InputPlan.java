package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.identity.StableIds;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.enums.OutputNaming;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.project.ProjectIndex;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 本次分析预检后确定的根绑定及逻辑范围。任务受理时按该范围取得基准，
 * 再在宿主共享处理许可内固定输入。登记本身不授予文件权限
 */
public final class InputPlan {

    /**
     * 宿主按仓累计读取时限，序号零表示本轮读取结束，字节数不含复核产生的重复读取
     */
    @FunctionalInterface
    public interface Progress extends DiscoveryInventory.Progress {

        /**
         * 发现完整结束时保留确定的纳入数，后续失败也不依赖结果清单计算总数
         */
        default void discovered(int total) {}

        /**
         * 本次发现后、首次内容读取前固定后续额度，调用者只能收紧原有上限
         */
        default TaskBudget measured(ProjectScale scale, TaskBudget ceiling) {
            return ceiling;
        }

        default void reading(int project, long bytes) {}

        /**
         * 已完成所有原仓访问，释放扫描许可后按模块申请独立进程许可
         */
        default void dispatch() {}

        /**
         * 等待宿主处理许可，后续工程建图与输入冻结共用同一任务预算
         */
        default void resolving() throws InterruptedException {}
    }

    /**
     * 发现清单解释发现阶段的缺口，全部不可用时没有输入清单
     */
    public record Result(DiscoveryResult inventory, InputManifest manifest) {

        public Result {
            // 所有任务在交付前统一处理清单，内部复核和输入指纹仍沿用原始逻辑路径
            inventory = inventory.disclosed();
        }
    }

    record Prepared(Result result, ProjectInput project) {}

    /**
     * 仅供宿主交付本次已核验的工程结果。无可用输入时仍保留发现清单和整文件解析失败计数
     * 回源访问器仅与本次分析的清单和运行号配对，未绑定时为空
     */
    public record Analysis(Result result, ProjectIndex index, Map<TaskCode, Integer> failures,
                           LocalEvidenceAccess evidenceAccess) {

        public Analysis {
            failures = Map.copyOf(failures);
        }

        public Analysis(Result result, ProjectIndex index, Map<TaskCode, Integer> failures) {
            this(result, index, failures, null);
        }

        public Analysis(Result result, ProjectIndex index) {
            this(result, index, index == null ? Map.of() : index.parseFailures());
        }
    }

    public Analysis identify(Progress progress, UUID runId) throws WorkspaceException, InterruptedException {
        return identify(progress, runId, null);
    }

    /**
     * 在读取项目之前确认实际派生位置，全程持有运行级占位。当前阶段不创建产物
     */
    public Analysis identifyPlanned(Progress progress, UUID runId, ExecutionResources resources, OutputNaming naming)
            throws WorkspaceException, InterruptedException {
        checkBinding();
        Path output = workspace.output().withNaming(naming).reserve(files, binding, runId, LocalDateTime.now(), null);
        try {
            return identify(progress, runId, resources);
        } finally {
            binding.releaseOutput(output, runId);
        }
    }

    /**
     * 只有宿主提供共享资源的隔离分析才为本次可用结果绑定片段回源能力
     * 登记版本与物理根独立于旧隔离会话，所有回源都须重新预检
     */
    public Analysis identify(Progress progress, UUID runId, ExecutionResources resources)
            throws WorkspaceException, InterruptedException {
        return identify(progress, runId, resources, WorkerIsolation.installed(), FileAccessProvider::current);
    }

    Analysis identify(Progress progress, UUID runId, ExecutionResources resources,
                      WorkerIsolation isolation, FileAccessProvider provider)
            throws WorkspaceException, InterruptedException {
        InputFreeze freeze = new InputFreeze(workspace, files, binding, task.budget(), progress);
        Prepared prepared = freeze.run(scopeId, file -> null, runId, true);
        if (prepared.project() == null) {
            return new Analysis(prepared.result(), null);
        }
        if (!isolated()) {
            progress.resolving();
        }
        checkBinding();
        ProjectIndex index = ProjectIndex.build(prepared.project(), freeze.effectiveBudget(), freeze);
        checkBinding();
        // 孤立配置及整文件解析失败均不能单独形成可交付输入
        if (index.usableFileCount() == 0) {
            return new Analysis(new Result(prepared.result().inventory(), null), null, index.parseFailures());
        }
        LocalEvidenceAccess access = isolated() && resources != null
                ? new LocalEvidenceAccess(task, runId, prepared.result().manifest(), binding, workspace.sources(),
                        resources, isolation, provider)
                : null;
        return new Analysis(prepared.result(), index, index.parseFailures(), access);
    }

    Prepared prepare(Progress progress, Projection projection, UUID runId) throws WorkspaceException {
        return new InputFreeze(workspace, files, binding, task.budget(), progress)
                .run(scopeId, projection, runId, true);
    }

    @FunctionalInterface
    interface Checkpoint {

        void check() throws WorkspaceException;
    }

    @FunctionalInterface
    interface Projection {

        List<Field> fields(DiscoveryResult.File file);
    }

    private final WorkspaceDiscovery workspace;
    private final WorkspaceRegistry.Binding binding;
    private final SecureFileAccess files;
    private final AnalysisRequest task;
    private final String scopeId;

    InputPlan(WorkspaceDiscovery workspace, WorkspaceRegistry registry, WorkspaceRegistry.Binding binding,
              SecureFileAccess files, TaskBudget budget) {
        this.workspace = workspace;
        this.binding = binding;
        this.files = files;
        WorkspaceDescription description = binding.description();
        List<List<String>> modules = new ArrayList<>();
        List<List<String>> generated = new ArrayList<>();
        for (Source source : workspace.sources()) {
            String key = source.repository().repoKey();
            modules.add(List.of(key, source.repository().moduleKey(), "main"));
            for (Path relative : source.generated()) {
                generated.add(List.of(key, relative.toString().replace(java.io.File.separatorChar, '/')));
            }
        }
        Map<String, ?> policy = generated.isEmpty() ? Map.of("mode", "EXPLICIT_MAIN")
                : Map.of("mode", "EXPLICIT_MAIN", "generated_sources", generated);
        scopeId = StableIds.scope(description.workspaceId(), description.dataset(), description.environment(),
                modules, policy, List.of("e01.direct"));
        task = new AnalysisRequest(description.workspaceId(), registry.scopeKey(scopeId), budget);
    }

    public AnalysisRequest task() {
        return task;
    }

    /**
     * 按本次请求顺序返回仓库键，用于用户明确指定重绑关系
     */
    public List<String> repositoryKeys() {
        return binding.description().repositories().stream().map(repository -> repository.repoKey()).toList();
    }

    public String scopeId() {
        return scopeId;
    }

    /**
     * 复核受理时的会话登记，重绑后旧任务不得交付
     */
    public void checkBinding() throws WorkspaceException {
        workspace.checkAdmission();
        binding.check();
    }

    /**
     * 固定单次任务的只读视图。普通输入任务不提取配置，不公开配置长度和摘要
     */
    public Result freeze(Progress progress) throws WorkspaceException {
        return freeze(progress, file -> null);
    }

    /**
     * 已通过逐次准入的运行在副本存活期间交付输入，结果中不包含进程句柄和槽位
     */
    public Result freeze(Progress progress, UUID runId) throws WorkspaceException {
        return new InputFreeze(workspace, files, binding, task.budget(), progress)
                .run(scopeId, file -> null, runId, false).result();
    }

    /**
     * 只有经过完整准入的任务才能走重新鉴权、发现和派发的重试路径
     */
    public boolean isolated() {
        return workspace.session() != null;
    }

    /**
     * 宿主只保留本次已核验的错误流计量
     */
    public long logBytes() {
        return isolated() ? workspace.session().logBytes() : 0;
    }

    /**
     * 包内虚构语料可交付人工核实的字段，不能接触私有副本
     */
    Result freeze(Progress progress, Projection projection) throws WorkspaceException {
        return new InputFreeze(workspace, files, binding, task.budget(), progress)
                .run(scopeId, projection, null, false).result();
    }
}
