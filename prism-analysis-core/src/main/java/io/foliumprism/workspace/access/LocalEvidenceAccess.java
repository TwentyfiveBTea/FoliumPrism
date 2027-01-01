package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.ExecutionResources.Reservation;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.SourceSnippet;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.InputManifest;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 仅接受宿主固定的任务、清单及已登记根。不保存原文或旧隔离会话，不接受查询方提供的路径
 * 每次只在受限进程预检通过后按清单读取一个普通文件，按当前授权交付经复核的片段
 */
public final class LocalEvidenceAccess {

    /**
     * 单文件只读副本、摘要校验副本、解码和披露检查的工作集上限按输入字节折算
     */
    private static final int WORK_BYTES_PER_SOURCE_BYTE = 10;

    private final AnalysisRequest task;
    private final UUID runId;
    private final InputManifest manifest;
    private final WorkspaceRegistry.Binding binding;
    private final List<Source> sources;
    private final ExecutionResources resources;
    private final WorkerIsolation isolation;
    private final FileAccessProvider provider;

    LocalEvidenceAccess(AnalysisRequest task, UUID runId, InputManifest manifest, WorkspaceRegistry.Binding binding,
                        List<Source> sources, ExecutionResources resources, WorkerIsolation isolation,
                        FileAccessProvider provider) {
        this.task = task;
        this.runId = runId;
        this.manifest = manifest;
        this.binding = binding;
        this.sources = sources;
        this.resources = resources;
        this.isolation = isolation;
        this.provider = provider;
    }

    /**
     * 按文件标识回到同次固定清单，重新验证登记代次、授权和运行隔离。访问期间多次检查当次授权
     *
     * @return 仅含状态或通过披露检查的片段
     * @throws WorkspaceException 准入、资源、文件身份或读取检查失败
     */
    public SourceSnippet read(SourceEvidence evidence, InputManifest input, TaskReceipt receipt,
                              long timeoutMillis, BooleanSupplier authorized) throws WorkspaceException {
        if (manifest != input || !runId.equals(receipt.runId()) || !task.equals(receipt.request())
                || evidence.origin() != EvidenceOrigin.SOURCE || !authorized.getAsBoolean()) {
            throw new WorkspaceException(DENIED);
        }
        InputManifest.Identity file = manifest.files().stream().filter(item -> item.fileId().equals(evidence.fileId()))
                .findFirst().orElseThrow(() -> new WorkspaceException(CHANGED));
        Root root = sources.stream().filter(source -> source.repository().repoKey().equals(file.repoKey()))
                .map(Source::root).findFirst().orElseThrow(() -> new WorkspaceException(CHANGED));
        Path relative = Path.of(file.path());
        WorkspaceAccess.checkRelative(relative);
        if (!file.path().endsWith(".java")) {
            throw new WorkspaceException(DENIED);
        }
        TaskBudget budget = task.budget().with(TASK_MILLIS, Math.min(timeoutMillis, task.budget().limit(TASK_MILLIS)));
        long limit = Math.min(Math.min(budget.limit(JAVA_BYTES), budget.limit(INPUT_BYTES)),
                budget.limit(MEMORY_BYTES) / WORK_BYTES_PER_SOURCE_BYTE);
        binding.check();
        try (Reservation reservation = resources.reserveAdmission(task.workspaceId())) {
            if (reservation == null || limit == 0) {
                throw new WorkspaceException(RESOURCE_LIMIT);
            }
            GuardedFileAccess files = WorkspaceAccess.requireIsolation(isolation, resources, budget,
                    () -> check(authorized), provider, AnalysisPlan.forTask(false));
            if (!reservation.tryAcquireReading(limit * WORK_BYTES_PER_SOURCE_BYTE)) {
                throw new WorkspaceException(RESOURCE_LIMIT);
            }
            ByteBuffer bytes = readFile(files, root, relative, Math.toIntExact(limit));
            SourceSnippet snippet = SourceSnippet.read(evidence, file.fileId(), bytes, ignored -> authorized.getAsBoolean());
            files.session().check();
            return snippet;
        } catch (RejectedExecutionException closed) {
            throw new WorkspaceException(RESOURCE_LIMIT);
        } catch (TaskException failure) {
            throw new WorkspaceException(switch (failure.code()) {
                case DENIED -> DENIED;
                case INPUT_CHANGED -> CHANGED;
                default -> ISOLATION_UNAVAILABLE;
            });
        }
    }

    private void check(BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) {
            throw new TaskException(TaskCode.DENIED);
        }
        try {
            binding.check();
        } catch (WorkspaceException changed) {
            throw new TaskException(TaskCode.INPUT_CHANGED);
        }
    }

    /**
     * 重新核对完整根链及单文件身份，受控读取器在同一文件句柄上复核元数据并限制字节数
     */
    private static ByteBuffer readFile(GuardedFileAccess files, Root root, Path relative, int limit)
            throws WorkspaceException {
        root.revalidate(files);
        Lookup lookup = new Lookup(root.request().path, root.chain().getLast(), relative);
        Entry entry = files.lookup(lookup);
        if (entry == null) {
            return null;
        }
        ByteBuffer bytes = files.read(new ReadRequest(lookup.root, lookup.expected, relative, limit, entry));
        if (!entry.equals(files.lookup(lookup))) {
            throw new WorkspaceException(CHANGED);
        }
        root.revalidate(files);
        return bytes;
    }
}
