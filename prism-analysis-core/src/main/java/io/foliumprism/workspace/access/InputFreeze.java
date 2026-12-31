package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.access.GitMetadata.Observation;
import io.foliumprism.workspace.access.GitMetadata.Version;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Survey;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.SourceText;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.Inclusion.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 单次任务独占的读取账本。内存副本仅在本次处理许可内存活，不随任务回执、登记或清单保留
 */
final class InputFreeze implements DiscoveryInventory.Progress {

    private static final long GIT_WORK_BYTES = 16L * 1024 * 1024;
    private static final long CHANGE_OVERHEAD_BYTES = 512;
    private static final long PATH_WORK_BYTES_PER_CHAR = 16;
    private static final long FILE_OVERHEAD_BYTES = 2048;

    private final WorkspaceDiscovery workspace;
    private final SecureFileAccess files;
    private final WorkspaceRegistry.Binding binding;
    private final TaskBudget budget;
    private final InputPlan.Progress progress;
    private final Map<File, InputSnapshot> snapshots = new HashMap<>();
    private final Map<File, FileFingerprint> fingerprints = new HashMap<>();
    private boolean gitReserved;
    private long reserved;
    private long copied;
    private DiscoveryResult inventory;

    InputFreeze(WorkspaceDiscovery workspace, SecureFileAccess files, WorkspaceRegistry.Binding binding,
                TaskBudget budget, InputPlan.Progress progress) {
        this.workspace = workspace;
        this.files = files;
        this.binding = binding;
        this.budget = budget;
        this.progress = progress;
    }

    /**
     * 首次枚举固定文件版本。复核时不复用枚举结果，重新验证整个选择和实际字节，
     * 包括没有进入公开指纹的配置值
     */
    InputPlan.Result run(String scopeId, InputPlan.Projection projection) throws WorkspaceException {
        checkpoint();
        workspace.verifyDescriptor(this::checkpoint);
        Survey first = workspace.survey(this);
        inventory = first.result();
        if (inventory.files().isEmpty()) {
            return new InputPlan.Result(inventory, null);
        }
        reserveCopies();
        Map<Project, Version> before = new HashMap<>();
        for (Project project : inventory.projects()) {
            before.put(project, observe(project, first).version());
        }
        progress.reading(0, copied);
        for (File file : inventory.files()) {
            progress.reading(file.project().index(), copied);
            InputSnapshot snapshot = new InputSnapshot(read(file, first.entries().get(file)));
            snapshots.put(file, snapshot);
            copied += file.bytes();
            SourceText text = SourceText.decode(snapshot.content());
            if (file.inclusion() == JAVA || file.inclusion() == GENERATED_JAVA) {
                fingerprints.put(file, FileFingerprint.javaSource(snapshot.content()));
            } else {
                List<FileFingerprint.Field> fields = projection.fields(file);
                fingerprints.put(file, fields == null ? FileFingerprint.unavailable()
                        : FileFingerprint.project(text, fields));
            }
        }
        verifyBytes(first);
        Map<Project, GitState> states = new HashMap<>();
        for (Project project : inventory.projects()) {
            Observation current = observe(project, first);
            if (!before.get(project).equals(current.version())) {
                throw new WorkspaceException(CHANGED);
            }
            reserveChanges(current.state());
            states.put(project, current.state());
        }
        progress.reading(0, copied);
        checkpoint();
        workspace.verifyDescriptor(this::checkpoint);
        first.verify(workspace.survey(this));
        checkpoint();
        InputManifest manifest;
        try {
            manifest = InputManifest.create(binding.description(), scopeId, inventory.projects(), fingerprints, states);
        } catch (IllegalArgumentException failure) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        checkpoint();
        return new InputPlan.Result(inventory, manifest);
    }

    private void verifyBytes(Survey first) throws WorkspaceException {
        for (File file : inventory.files()) {
            progress.reading(file.project().index(), copied);
            if (!snapshots.get(file).content().equals(read(file, first.entries().get(file)))) {
                throw new WorkspaceException(CHANGED);
            }
        }
        progress.reading(0, copied);
    }

    private ByteBuffer read(File file, Entry entry) throws WorkspaceException {
        Source source = workspace.sources().get(file.project().index() - 1);
        checkpoint();
        ByteBuffer bytes = files.read(new ReadRequest(source.root().request().path, source.root().chain().getLast(),
                Path.of(file.path()), Math.toIntExact(file.bytes()), entry));
        checkpoint();
        if (bytes.remaining() != file.bytes()) {
            throw new WorkspaceException(CHANGED);
        }
        return bytes;
    }

    /**
     * 先核验提交与索引，后按本次固定副本计算实际变更。覆盖有缺口时不可声称工作树干净
     */
    private Observation observe(Project project, Survey first) throws WorkspaceException {
        progress.reading(project.index(), copied);
        Source source = workspace.sources().get(project.index() - 1);
        GitMetadata metadata = new GitMetadata(files, source, this::checkpoint);
        boolean authorized = !first.incomplete().contains(project) && workspace.allowsGit(source);
        Map<String, ByteBuffer> inputs = new HashMap<>();
        if (authorized) {
            snapshots.forEach((file, snapshot) -> {
                if (file.project().equals(project)) {
                    inputs.put(file.path(), snapshot.content());
                    metadata.mode(file.path(), first.entries().get(file));
                }
            });
        }
        return metadata.observe(authorized, inputs, budget.limit(DIRECTORY_DEPTH), this::reserveGit);
    }

    private void reserveGit() throws WorkspaceException {
        if (!gitReserved && !reserve(GIT_WORK_BYTES)) {
            throw new WorkspaceException(RESOURCE_LIMIT);
        }
        gitReserved = true;
    }

    /**
     * 逐仓解析的临时工作集可复用，跨仓保留的变更元组和规范序列化空间必须额外累计
     */
    private void reserveChanges(GitState state) throws WorkspaceException {
        if (state.changes() == null) {
            return;
        }
        long bytes = 0;
        for (List<String> change : state.changes()) {
            bytes += CHANGE_OVERHEAD_BYTES + PATH_WORK_BYTES_PER_CHAR * change.getFirst().length();
        }
        if (!reserve(bytes)) {
            throw new WorkspaceException(RESOURCE_LIMIT);
        }
    }

    /**
     * 纳入净字节只计一次。预留副本、清单、解码和逐个复读的峰值空间，串行复用 Git 工作集
     */
    private void reserveCopies() throws WorkspaceException {
        long bytes = inventory.bytes();
        long largest = 0;
        for (File file : inventory.files()) {
            largest = Math.max(largest, file.bytes());
            bytes += FILE_OVERHEAD_BYTES + PATH_WORK_BYTES_PER_CHAR * file.path().length();
        }
        bytes += 4 * largest;
        if (!reserve(bytes)) {
            throw new WorkspaceException(RESOURCE_LIMIT);
        }
    }

    private void checkpoint() throws WorkspaceException {
        check(0, 0);
        binding.check();
    }

    @Override
    public void check(int enumerated, int included) {
        if (inventory == null) {
            progress.check(enumerated, included);
        } else {
            progress.check(inventory.enumerated(), inventory.files().size());
        }
    }

    @Override
    public boolean reserve(long bytes) {
        if (!budget.fits(MEMORY_BYTES, reserved, bytes) || !progress.reserve(bytes)) {
            return false;
        }
        reserved += bytes;
        return true;
    }
}
