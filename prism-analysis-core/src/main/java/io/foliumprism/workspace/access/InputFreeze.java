package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.protocol.WorkerProtocol.Delivery;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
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
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.SourceText;
import io.foliumprism.workspace.project.ProjectIndex;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 单次任务独占的读取账本。内存副本仅在本次处理许可内存活，不随任务回执、登记或清单保留
 */
final class InputFreeze implements DiscoveryInventory.Progress, ProjectIndex.Progress {

    private static final long GIT_WORK_BYTES = 16L * 1024 * 1024;
    private static final long CHANGE_OVERHEAD_BYTES = 512;
    private static final long PATH_WORK_BYTES_PER_CHAR = 16;
    private static final long FILE_OVERHEAD_BYTES = 2048;
    private static final long JAVA_WORK_BYTES_PER_SOURCE_BYTE = 10;

    private final WorkspaceDiscovery workspace;
    private final SecureFileAccess files;
    private final WorkspaceRegistry.Binding binding;
    private final TaskBudget budget;
    private final InputPlan.Progress progress;
    private final Map<File, InputSnapshot> snapshots = new HashMap<>();
    private final Map<File, FileFingerprint> fingerprints = new HashMap<>();
    private final Map<String, JavaFacts> javaFacts = new HashMap<>();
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
    InputPlan.Prepared run(String scopeId, InputPlan.Projection projection, UUID runId, boolean identify)
            throws WorkspaceException {
        if (workspace.session() != null && runId == null) {
            throw new WorkspaceException(DENIED);
        }
        checkpoint();
        workspace.verifyDescriptor(this::checkpoint);
        if (identify) {
            workspace.checkProjectBindings();
        }
        Survey first = workspace.survey(this);
        inventory = first.result();
        if (inventory.complete()) {
            progress.discovered(inventory.files().size());
        }
        if (inventory.files().isEmpty()) {
            return new InputPlan.Prepared(new InputPlan.Result(inventory, null), null);
        }
        reserveCopies(identify && workspace.session() != null);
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
            if (file.inclusion().isJavaSource()) {
                SourceText.decode(snapshot.content());
                fingerprints.put(file, FileFingerprint.javaSource(snapshot.content()));
            } else if (!identify || workspace.session() == null) {
                SourceText text = SourceText.decode(snapshot.content());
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
        // 只有提取任务依赖进程返回的投影。等待处理许可期间不创建最终输入标识
        if (identify && workspace.session() != null) {
            dispatch(runId, true);
            try {
                progress.resolving();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new TaskException(TaskCode.CANCELLED);
            }
            checkpoint();
        }
        InputManifest manifest;
        try {
            manifest = InputManifest.create(binding.description(), scopeId, inventory.projects(), fingerprints, states);
        } catch (IllegalArgumentException failure) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        checkpoint();
        ProjectInput project = identify ? new ProjectInput(binding.description(), workspace.sources(), first, manifest,
                fingerprints, states, () -> check(0, 0), javaFacts) : null;
        if (!identify && workspace.session() != null) {
            dispatch(runId, false);
        }
        snapshots.clear();
        checkpoint();
        return new InputPlan.Prepared(new InputPlan.Result(inventory, manifest), project);
    }

    /**
     * 按已登记的仓库键和相对路径派发固定字节。仅根据逻辑键分配槽位，不预造临时输入版本
     * 每份输入必须由同一进程交回对应投影或明确缺口，不能借用其他模块的结果
     */
    private void dispatch(UUID runId, boolean identify) throws WorkspaceException {
        progress.dispatch();
        List<File> files = inventory.files();
        int cursor = 0;
        while (cursor < files.size()) {
            int begin = cursor;
            Project project = files.get(begin).project();
            progress.reading(project.index(), copied);
            while (cursor < files.size() && files.get(cursor).project().equals(project)) {
                cursor++;
            }
            List<File> group = files.subList(begin, cursor);
            List<InputManifest.Identity> identities = InputManifest.identify(binding.description().workspaceId(),
                    project, group.stream().map(File::path).toList());
            List<Slot> slots = new ArrayList<>(group.size());
            Map<String, File> configs = new HashMap<>();
            Set<String> sources = new HashSet<>();
            for (int index = 0; index < group.size(); index++) {
                checkpoint();
                File file = group.get(index);
                String id = identities.get(index).fileId();
                slots.add(new Slot(id, InputManifest.kind(file), snapshots.remove(file).content()));
                if (identify && !file.inclusion().isJavaSource()) {
                    configs.put(id, file);
                } else if (identify) {
                    sources.add(id);
                }
            }
            String moduleId = identities.getFirst().moduleId();
            Module module = identify ? Module.project(runId, moduleId, slots) : new Module(runId, moduleId, slots);
            Delivery result = workspace.session().analyze(module, this::checkTransfer, this::reserve);
            if (!result.projections().keySet().equals(configs.keySet()) || !result.javaFacts().keySet().equals(sources)
                    || sources.stream().anyMatch(javaFacts::containsKey)) {
                throw new TaskException(TaskCode.PROTOCOL_ERROR);
            }
            javaFacts.putAll(result.javaFacts());
            result.projections().forEach((id, projection) -> fingerprints.put(configs.get(id), projection));
            progress.reading(0, copied);
        }
        if (!snapshots.isEmpty()) {
            throw new WorkspaceException(CHANGED);
        }
        checkpoint();
    }

    private void checkTransfer() {
        try {
            checkpoint();
        } catch (WorkspaceException changed) {
            throw new TaskException(TaskCode.INPUT_CHANGED);
        }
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
        boolean authorized = first.coverage().get(project).gaps().isEmpty() && workspace.allowsGit(source);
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
    private void reserveCopies(boolean analyze) throws WorkspaceException {
        long bytes = inventory.bytes();
        long largest = 0;
        long largestJava = 0;
        for (File file : inventory.files()) {
            largest = Math.max(largest, file.bytes());
            if (analyze && file.inclusion().isJavaSource()) {
                largestJava = Math.max(largestJava, file.bytes());
            }
            bytes += FILE_OVERHEAD_BYTES + PATH_WORK_BYTES_PER_CHAR * file.path().length();
        }
        // Java 回执按文件串行核对，额外预留原文、括号索引与证据定位工作集
        bytes += 4 * largest + JAVA_WORK_BYTES_PER_SOURCE_BYTE * largestJava;
        if (!reserve(bytes)) {
            throw new WorkspaceException(RESOURCE_LIMIT);
        }
    }

    private void checkpoint() throws WorkspaceException {
        check(0, 0);
        binding.check();
    }

    @Override
    public void module(int index) {
        progress.reading(index, copied);
    }

    @Override
    public void check() {
        workspace.checkAdmission();
        check(0, 0);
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
