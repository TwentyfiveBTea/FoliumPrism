package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.DiscoveryReason.MISSING;
import static io.foliumprism.workspace.enums.DiscoveryReason.NOT_SCANNED;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 固定本次发现获准使用的物理根。预检在受理前完成，枚举在宿主的扫描许可内执行
 * 只交付受控清单，路径和原生访问请求不进入回执
 */
public final class WorkspaceDiscovery {

    private final SecureFileAccess files;
    private final List<Source> sources;
    private final TaskBudget budget;
    private final int excludedRepositories;

    record Source(Repository repository, Root root, List<Path> generated) {}

    private WorkspaceDiscovery(SecureFileAccess files, List<Source> sources, TaskBudget budget, int excludedRepositories) {
        this.files = files;
        this.sources = List.copyOf(sources);
        this.budget = budget;
        this.excludedRepositories = excludedRepositories;
    }

    /**
     * 缺少对应隔离能力时，连外置描述和目标目录的存在性也不探测
     */
    static WorkspaceDiscovery preflight(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                        OutputPlan output) throws WorkspaceException {
        if (policy.roots().isEmpty()
                || request.workspace() != null && !request.workspace().equals(policy.descriptor())) {
            throw new WorkspaceException(DENIED);
        }
        if (request.workspace() == null) {
            checkSelection(request.resolve(null), policy, budget);
        }
        WorkspaceAccess.requireIsolation();
        return prepare(request, policy, budget, output, FileAccessProvider.current());
    }

    /**
     * 仅供准入后的宿主和包内合成样例校验物理边界，逐根检查前先核对整个选择的授权
     */
    static WorkspaceDiscovery prepare(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                      OutputPlan output, SecureFileAccess files) throws WorkspaceException {
        Path descriptor = request.workspace();
        Root parent = null;
        ByteBuffer yaml = null;
        if (descriptor != null) {
            if (!descriptor.equals(policy.descriptor())) {
                throw new WorkspaceException(DENIED);
            }
            Path candidate = WorkspaceAccess.folded(descriptor);
            if (policy.roots().stream().map(WorkspaceAccess::folded).anyMatch(candidate::startsWith)) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            parent = WorkspaceAccess.root(files, descriptor.getParent(), false);
            yaml = files.read(new SecureFileAccess.ReadRequest(parent.request().path, parent.chain().getLast(),
                    descriptor.getFileName(), (int) budget.limit(WORKSPACE_BYTES)));
            parent.revalidate(files);
        }
        WorkspaceDescription description = request.resolve(yaml);
        checkSelection(description, policy, budget);
        List<Source> selected = new ArrayList<>();
        List<Root> roots = new ArrayList<>();
        for (Repository repository : description.repositories()) {
            Root root = inspect(files, repository.root());
            if (root == null) {
                selected.add(new Source(repository, null, List.of()));
                continue;
            }
            if (roots.stream().anyMatch(root::overlaps)
                    || parent != null && parent.chain().contains(root.chain().getLast())) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            roots.add(root);
            List<Path> generated = policy.generatedSources().stream()
                    .filter(path -> path.startsWith(repository.root()))
                    .map(repository.root()::relativize).sorted().toList();
            for (Path path : generated) {
                DiscoveryWalk.validate(path, true);
            }
            selected.add(new Source(repository, root, generated));
        }
        if (output != null) {
            output.checkInputs(selected.stream().filter(item -> item.root() == null)
                    .map(item -> item.repository().root()).toList());
            output.preflight(files, roots);
        }
        return new WorkspaceDiscovery(files, selected, budget, description.excludedRepositories());
    }

    /**
     * 只将已核实父目录下确实缺少的根记为缺仓，其他访问失败一律拒绝
     */
    private static Root inspect(SecureFileAccess files, Path path) throws WorkspaceException {
        try {
            return WorkspaceAccess.root(files, path, false);
        } catch (WorkspaceException failure) {
            if (failure.reason() != INACCESSIBLE || path.getNameCount() < 2 || failure.getSuppressed().length > 0) {
                throw failure;
            }
            Root parent = WorkspaceAccess.root(files, path.getParent(), false);
            if (files.lookup(new SecureFileAccess.Lookup(path.getParent(), parent.chain().getLast(),
                    path.getFileName())) != null) {
                throw failure;
            }
            parent.revalidate(files);
            return null;
        }
    }

    private static void checkSelection(WorkspaceDescription description, DiscoveryPolicy policy, TaskBudget budget)
            throws WorkspaceException {
        if (description.repositories().isEmpty()) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        if (!budget.fits(REPOSITORIES, 0, description.repositories().size())
                || !budget.fits(ENTRIES, 0, policy.generatedSources().size())) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        for (Repository repository : description.repositories()) {
            if (!policy.roots().contains(repository.root())) {
                throw new WorkspaceException(DENIED);
            }
            DiscoveryWalk.validate(repository.sourceRoot(), false);
            for (Path config : repository.configFiles()) {
                DiscoveryWalk.validate(config, false);
                WorkspaceAccess.limit(config.getFileName().toString());
            }
        }
        for (Path path : policy.generatedSources()) {
            if (!path.isAbsolute() || !path.normalize().equals(path)
                    || policy.roots().stream().noneMatch(path::startsWith)) {
                throw new WorkspaceException(DENIED);
            }
        }
    }

    /**
     * 受信宿主在获得扫描许可后执行。发现缺口不会推进分析结果或建立快照
     */
    public DiscoveryResult discover(DiscoveryInventory.Progress progress) throws WorkspaceException {
        DiscoveryInventory inventory = new DiscoveryInventory(budget, progress);
        DiscoveryWalk walk = new DiscoveryWalk(files, inventory, budget);
        boolean[] observed = new boolean[sources.size()];
        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);
            Repository repository = source.repository();
            inventory.begin(repository.repoKey(), repository.moduleKey(), repository.sourceRoot());
            if (source.root() == null) {
                inventory.skip(null, MISSING);
            } else if (inventory.stopped()) {
                inventory.skip(null, NOT_SCANNED);
            } else {
                observed[index] = true;
                try {
                    walk.scan(source);
                } catch (WorkspaceException failure) {
                    if (inventory.stopped() && failure.reason() == LIMIT_EXCEEDED && failure.getSuppressed().length == 0) {
                        continue;
                    }
                    missingOrThrow(inventory, source, index, failure);
                    observed[index] = false;
                }
            }
        }
        for (int index = 0; index < sources.size(); index++) {
            if (observed[index]) {
                Source source = sources.get(index);
                try {
                    walk.verify(source, index);
                } catch (WorkspaceException failure) {
                    missingOrThrow(inventory, source, index, failure);
                }
            }
        }
        return inventory.finish(excludedRepositories);
    }

    private void missingOrThrow(DiscoveryInventory inventory, Source source, int index, WorkspaceException failure)
            throws WorkspaceException {
        inventory.check();
        if (failure.reason() != INACCESSIBLE || failure.getSuppressed().length != 0 || !removed(source.root())) {
            throw failure;
        }
        inventory.discardProject(index);
    }

    /**
     * 只对原父目录下已确定不存在的选定根保留其他项目，拒绝把撤权或目录替换当作缺失
     */
    private boolean removed(Root root) throws WorkspaceException {
        int parent = root.chain().size() - 2;
        Path path = root.request().path;
        return parent >= 0 && files.lookup(new SecureFileAccess.Lookup(
                path.getParent(), root.chain().get(parent), path.getFileName())) == null;
    }
}
