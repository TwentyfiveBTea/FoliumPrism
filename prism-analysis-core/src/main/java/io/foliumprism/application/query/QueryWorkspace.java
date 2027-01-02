package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.workspace.access.LocalEvidenceAccess;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.project.ProjectIndex;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static io.foliumprism.api.query.enums.QueryStatus.*;

/**
 * 每个宿主工作区共享一个进度表。独立图不持有本机回源能力，任务读者只能读取已核验的这一版
 */
public final class QueryWorkspace {

    private final UUID workspace;
    private final QueryLimits ceiling;
    private final CursorStore cursors = new CursorStore(System::nanoTime);

    public QueryWorkspace(UUID workspace) {
        this(workspace, QueryLimits.maximum());
    }

    /**
     * 受信宿主为独立图和已发布工程指定统一的只读上限
     */
    public QueryWorkspace(UUID workspace, QueryLimits ceiling) {
        this.ceiling = Objects.requireNonNull(ceiling);
        this.workspace = Objects.requireNonNull(workspace);
    }

    /**
     * 独立的已核验内存图，无任务、文件系统及重分析依赖
     */
    public QuerySession open(QuerySnapshot snapshot, QueryAccess access) {
        requireWorkspace(access);
        return new QuerySession(cursors, snapshot, access, ceiling, null);
    }

    /**
     * 由任务宿主在锁外使用，平台摘要必须来自本次受信 Worker 的类型库
     */
    public QuerySession openProject(ProjectIndex project, TaskReceipt receipt, InputManifest manifest,
                                    LocalEvidenceAccess evidence, Supplier<String> view, String platformDigest,
                                    QueryAccess access) {
        requireWorkspace(access);
        UUID grant = access.requireGrant();
        QueryGuard guard = new QueryGuard(() -> {
            if (!grant.equals(access.requireGrant())) {
                throw new QueryException(DENIED);
            }
        }, access.visible(), access.cancelled(), System::nanoTime);
        guard.bind(view, ceiling);
        SemanticGraph graph = project.graph();
        if (!workspace.equals(receipt.request().workspaceId()) || !workspace.equals(graph.version().workspace())
                || !manifest.inputId().equals(graph.version().inputId())) {
            throw new QueryException(DENIED);
        }
        List<List<String>> gaps = new ArrayList<>();
        project.gaps().forEach((repo, reasons) -> reasons.forEach(reason ->
                gaps.add(List.of(repo, "DISCOVERY", reason.name()))));
        project.parseFailures().keySet().forEach(code -> gaps.add(List.of(manifest.scopeId(), "PARSE", code.name())));
        if (receipt.state() == TaskState.PARTIAL && gaps.isEmpty()) {
            gaps.add(List.of(manifest.scopeId(), "DISCOVERY", "INCOMPLETE"));
        }
        String profile = profile(graph, platformDigest, guard);
        QuerySnapshot snapshot = QuerySnapshot.seal(graph, manifest.scopeId(), profile, gaps, guard::check);
        QuerySession session = new QuerySession(cursors, snapshot, access, ceiling,
                new QuerySession.Local(receipt, manifest, evidence, view));
        guard.verify();
        return session;
    }

    /**
     * 任务已清理，及时释放不再可续查的图及队列引用
     */
    public void releaseRun(UUID runId) {
        cursors.releaseRun(runId);
    }

    private void requireWorkspace(QueryAccess access) {
        if (!workspace.equals(access.workspace())) {
            throw new QueryException(DENIED);
        }
    }

    private static String profile(SemanticGraph graph, String platformDigest, QueryGuard guard) {
        Set<List<String>> rules = new HashSet<>();
        for (RecordType type : RecordType.values()) {
            for (SemanticRecord row : graph.records(type)) {
                guard.check();
                rules.addAll(row.basis().rules());
            }
        }
        return StableIds.profile(Map.of("engine", "0.1.0", "parser", List.of("jdt", "3.41.0"),
                "language", List.of("java", "21", false), "platform", List.of("jdk", "21", platformDigest),
                "rules", List.copyOf(rules), "options", Map.of("encoding", "UTF-8",
                        "resolution_policy", "E01_DIRECT_V1", "projection_policy", "PUBLIC_FIELDS_V1")));
    }
}
