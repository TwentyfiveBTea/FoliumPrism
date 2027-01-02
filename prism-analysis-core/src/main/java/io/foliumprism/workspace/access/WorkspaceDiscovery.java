package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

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
    private final WorkspaceDescription description;
    private final OutputPlan output;
    private final Set<Path> gitRoots;
    private final Descriptor descriptor;
    private final WorkerIsolation.Session session;

    record Survey(DiscoveryResult result, Map<DiscoveryResult.File, SecureFileAccess.Entry> entries,
                  Map<DiscoveryResult.Project, DiscoveryInventory.Coverage> coverage) {

        /**
         * 必须比较实际纳入的对象与覆盖缺口，排除项自身的增删不进入输入版本
         */
        void verify(Survey current) throws WorkspaceException {
            if (!entries.equals(current.entries) || !result.files().equals(current.result.files())
                    || !coverage.equals(current.coverage)) {
                throw new WorkspaceException(CHANGED);
            }
            for (DiscoveryReason reason : DiscoveryReason.values()) {
                if (reason.issue() != null && !Objects.equals(result.counts().get(reason),
                        current.result.counts().get(reason))) {
                    throw new WorkspaceException(CHANGED);
                }
            }
        }
    }

    private record Descriptor(Root parent, SecureFileAccess.ReadRequest request, InputSnapshot snapshot) {

        void verify(SecureFileAccess files, InputPlan.Checkpoint checkpoint) throws WorkspaceException {
            checkpoint.check();
            parent.revalidate(files);
            checkpoint.check();
            if (!snapshot.content().equals(files.read(request))) {
                throw new WorkspaceException(CHANGED);
            }
            checkpoint.check();
            parent.revalidate(files);
        }
    }

    record Source(Repository repository, Root root, List<Path> generated) {}

    private WorkspaceDiscovery(SecureFileAccess files, List<Source> sources, TaskBudget budget,
                               WorkspaceDescription description, OutputPlan output, Set<Path> gitRoots,
                               Descriptor descriptor, WorkerIsolation.Session session) {
        this.files = files;
        this.sources = List.copyOf(sources);
        this.budget = budget;
        this.description = description;
        this.output = output;
        this.gitRoots = gitRoots;
        this.descriptor = descriptor;
        this.session = session;
    }

    /**
     * 缺少对应隔离能力时，连外置描述和目标目录的存在性也不探测
     */
    static WorkspaceDiscovery preflight(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                        OutputPlan output, ExecutionResources resources, WorkerIsolation isolation,
                                        Runnable check, FileAccessProvider provider, AnalysisPlan plan)
            throws WorkspaceException {
        if (policy.inventoryOnly()) {
            throw new WorkspaceException(DENIED);
        }
        validateIntent(request, policy, budget);
        GuardedFileAccess files = WorkspaceAccess.requireIsolation(isolation, resources, budget, check, provider, plan);
        return prepare(request, policy, budget, output, files, files.session()::check, files.session());
    }

    /**
     * 独立清单只依赖本次授权和宿主能力，不能携带分析输出、Git 授权或隔离会话
     */
    static WorkspaceDiscovery inventory(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                        ExecutionResources resources, InventoryAdmission admission, Runnable check)
            throws WorkspaceException {
        validateIntent(request, policy, budget);
        GuardedFileAccess files = admission.open(resources, check, request.workspace());
        return prepare(request, policy.forInventory(), budget, null, files, files.check(), null);
    }

    private static void validateIntent(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget)
            throws WorkspaceException {
        if (request.workspace() != null && !budget.fits(REPOSITORIES, 0, policy.roots().size())) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        if (policy.roots().isEmpty()
                || policy.roots().stream().anyMatch(root -> !root.isAbsolute() || !root.equals(root.normalize()))
                || request.workspace() != null && !request.workspace().equals(policy.descriptor())) {
            throw new WorkspaceException(DENIED);
        }
        if (request.workspace() == null) {
            checkSelection(request.resolve(null), policy, budget);
        }
    }

    /**
     * 仅供准入后的宿主和包内合成样例校验物理边界，逐根检查前先核对整个选择的授权
     */
    static WorkspaceDiscovery prepare(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                      OutputPlan output, SecureFileAccess files) throws WorkspaceException {
        return prepare(request, policy, budget, output, files, () -> {});
    }

    static WorkspaceDiscovery prepare(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                      OutputPlan output, SecureFileAccess files, Runnable check) throws WorkspaceException {
        return prepare(request, policy, budget, output, files, check, null);
    }

    private static WorkspaceDiscovery prepare(WorkspaceRequest request, DiscoveryPolicy policy, TaskBudget budget,
                                               OutputPlan output, SecureFileAccess files, Runnable check,
                                               WorkerIsolation.Session session) throws WorkspaceException {
        check.run();
        Path descriptor = request.workspace();
        Root parent = null;
        ByteBuffer yaml = null;
        Descriptor observed = null;
        Map<Path, List<SecureFileAccess.Identity>> grantedRoots = new HashMap<>();
        if (descriptor != null) {
            if (!descriptor.equals(policy.descriptor())) {
                throw new WorkspaceException(DENIED);
            }
            Path candidate = WorkspaceAccess.folded(descriptor);
            if (policy.roots().stream().map(WorkspaceAccess::folded).anyMatch(candidate::startsWith)) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            parent = WorkspaceAccess.root(files, descriptor.getParent(), false);
            // 仅核对宿主明确授权的根身份，不能等解析完描述才发现它在项目内。此处不枚举目录
            for (Path path : policy.roots()) {
                check.run();
                Root granted = inspect(files, path);
                grantedRoots.put(path, granted == null ? List.of() : granted.chain());
                if (granted != null && parent.chain().contains(granted.chain().getLast())) {
                    throw new WorkspaceException(OVERLAPPING_ROOTS);
                }
            }
            parent.revalidate(files);
            SecureFileAccess.Lookup lookup = new SecureFileAccess.Lookup(parent.request().path,
                    parent.chain().getLast(), descriptor.getFileName());
            check.run();
            SecureFileAccess.Entry entry = files.lookup(lookup);
            if (entry == null) {
                throw new WorkspaceException(INACCESSIBLE);
            }
            SecureFileAccess.ReadRequest read = new SecureFileAccess.ReadRequest(lookup.root, lookup.expected,
                    lookup.relative, (int) budget.limit(WORKSPACE_BYTES), entry);
            check.run();
            yaml = files.read(read);
            check.run();
            observed = new Descriptor(parent, read, new InputSnapshot(yaml));
            parent.revalidate(files);
        }
        WorkspaceDescription description = request.resolve(yaml);
        checkSelection(description, policy, budget);
        List<Source> selected = new ArrayList<>();
        List<Root> roots = new ArrayList<>();
        for (Repository repository : description.repositories()) {
            check.run();
            Root root = inspect(files, repository.root());
            if (descriptor != null && !grantedRoots.get(repository.root()).equals(root == null ? List.of() : root.chain())) {
                throw new WorkspaceException(CHANGED);
            }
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
            check.run();
            output.checkInputs(selected.stream().filter(item -> item.root() == null)
                    .map(item -> item.repository().root()).toList());
            output.preflight(files, roots);
        }
        return new WorkspaceDiscovery(files, selected, budget, description, output, policy.gitMetadataRoots(), observed, session);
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
     * 只为已经过分析预检的完整根集合建立会话登记，临时扫描不能建档
     */
    public InputPlan register(WorkspaceRegistry registry) throws WorkspaceException {
        return register(registry, () -> {});
    }

    /**
     * 登记前复核本次宿主授权，耗时文件系统操作期间不持登记锁
     */
    public InputPlan register(WorkspaceRegistry registry, Runnable check) throws WorkspaceException {
        requireAnalysis(registry, check);
        return bind(registry, registry.register(description, sources));
    }

    /**
     * 显式按请求顺序重绑原仓库键。须对新位置重新提交授权和分析预检
     */
    public InputPlan rebind(WorkspaceRegistry registry, UUID workspaceId, List<String> repoKeys)
            throws WorkspaceException {
        requireAnalysis(registry, () -> {});
        if (repoKeys == null || repoKeys.size() != sources.size() || repoKeys.stream().anyMatch(Objects::isNull)) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        return bind(registry, registry.rebind(description, sources, workspaceId, List.copyOf(repoKeys)));
    }

    private void requireAnalysis(WorkspaceRegistry registry, Runnable check) throws WorkspaceException {
        if (output == null || !output.stateRoot().equals(registry.stateRoot())) {
            throw new WorkspaceException(DENIED);
        }
        // 预检与登记可能相隔较久，不能凭旧描述把替换后的根登记为原仓库
        verifyDescriptor(check::run);
        for (Source source : sources) {
            check.run();
            if (source.root() == null) {
                throw new WorkspaceException(INACCESSIBLE);
            }
            source.root().revalidate(files);
        }
        check.run();
    }

    private InputPlan bind(WorkspaceRegistry registry, WorkspaceRegistry.Binding binding) {
        List<Source> registered = new ArrayList<>();
        for (Source source : sources) {
            Repository repository = binding.description().repositories().get(registered.size());
            registered.add(new Source(repository, source.root(), source.generated()));
        }
        // 授权与绑定仍逐项对应原始请求，登记后的枚举与预算分配顺序只由稳定仓库键决定
        registered.sort(Comparator.comparing(source -> source.repository().repoKey()));
        WorkspaceDiscovery workspace = new WorkspaceDiscovery(files, registered, budget, binding.description(),
                output, gitRoots, descriptor, session);
        return new InputPlan(workspace, registry, binding, files, budget);
    }

    OutputPlan output() {
        return output;
    }

    WorkerIsolation.Session session() {
        return session;
    }

    /**
     * 在返回结果前再次核实原始授权和平台版本
     */
    public void checkAdmission() {
        if (files instanceof GuardedFileAccess guarded) {
            guarded.check().run();
        }
    }

    /**
     * 仅在工程任务中复核已选服务绑定，独立清单与固定输入仍只校验描述格式
     */
    public void checkProjectBindings() throws WorkspaceException {
        if (descriptor != null) {
            checkAdmission();
            description.checkProjectBindings(descriptor.snapshot().content());
        }
    }

    List<Source> sources() {
        return sources;
    }

    boolean allowsGit(Source source) {
        return gitRoots.contains(source.repository().root());
    }

    void verifyDescriptor(InputPlan.Checkpoint checkpoint) throws WorkspaceException {
        if (descriptor != null) {
            descriptor.verify(files, checkpoint);
        }
    }

    /**
     * 受信宿主在获得扫描许可后执行。发现缺口不会推进分析结果或建立快照
     */
    public DiscoveryResult discover(DiscoveryInventory.Progress progress) throws WorkspaceException {
        if (session != null) {
            throw new WorkspaceException(DENIED);
        }
        checkAdmission();
        verifyDescriptor(this::checkAdmission);
        DiscoveryResult result = survey(progress).result();
        verifyDescriptor(this::checkAdmission);
        checkAdmission();
        return result;
    }

    Survey survey(DiscoveryInventory.Progress progress) throws WorkspaceException {
        DiscoveryInventory inventory = new DiscoveryInventory(budget, progress);
        DiscoveryWalk walk = new DiscoveryWalk(files, inventory, budget);
        boolean[] observed = new boolean[sources.size()];
        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);
            Repository repository = source.repository();
            inventory.begin(repository.repoKey(), repository.moduleKey(), repository.sourceRoot());
            // 明确的空列表无需访问仓库，即使前仓耗尽预算也已确定配置范围
            if (repository.configFiles().isEmpty()) {
                inventory.checkedConfigurations();
            }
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
        return new Survey(inventory.finish(description.excludedRepositories()), walk.entries(),
                inventory.coverage());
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
