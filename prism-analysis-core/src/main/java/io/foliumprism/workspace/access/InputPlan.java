package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.StableIds;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.InputManifest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

        default void reading(int project, long bytes) {}
    }

    /**
     * 缺口由发现清单解释，全部不可用时没有输入清单
     */
    public record Result(DiscoveryResult inventory, InputManifest manifest) {}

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
        binding.check();
    }

    /**
     * 固定单次任务的只读视图。正式配置提取接入前，缺少安全投影时不公开配置长度和摘要
     */
    public Result freeze(Progress progress) throws WorkspaceException {
        return freeze(progress, file -> null);
    }

    /**
     * 包内虚构语料可交付人工核实的字段，不能接触私有副本
     */
    Result freeze(Progress progress, Projection projection) throws WorkspaceException {
        return new InputFreeze(workspace, files, binding, task.budget(), progress).run(scopeId, projection);
    }
}
