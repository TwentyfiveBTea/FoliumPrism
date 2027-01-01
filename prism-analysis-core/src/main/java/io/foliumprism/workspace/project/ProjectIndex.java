package io.foliumprism.workspace.project;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.workspace.access.ProjectInput;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.FingerprintKind;
import io.foliumprism.workspace.git.GitState;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 受信宿主内同一分析范围的工程事实，按本次授权的逻辑输入全量建立
 */
public final class ProjectIndex {

    private record ServiceName(String environment, String name) {}

    private final SemanticGraph graph;
    private EndpointCatalog endpoints;
    private int javaFailures;
    private final Map<TaskCode, Integer> failures = new EnumMap<>(TaskCode.class);
    private final Map<String, Set<DiscoveryReason>> gaps = new HashMap<>();
    private final Map<ServiceName, List<SemanticRecord>> services = new HashMap<>();
    private final Map<String, List<SemanticRecord>> sources = new HashMap<>();

    /**
     * 沿用本次冻结的授权、内存和计时。模块序号从一开始，零表示进入跨仓汇总
     */
    @FunctionalInterface
    public interface Progress {

        void check();

        default void module(int index) {}

        default boolean reserve(long bytes) {
            return true;
        }
    }

    private ProjectIndex(ProjectInput input, TaskBudget budget, Progress progress) {
        graph = SemanticGraph.assemble(input.version(), add -> contribute(input, budget, add, progress), budget,
                progress::check, progress::reserve);
        // 图内同类记录已按稳定身份排序，保留同名目标的完整集合
        for (SemanticRecord record : graph.records(RecordType.SERVICE)) {
            progress.check();
            Service service = (Service) record.fact();
            for (String name : service.names()) {
                ServiceName key = new ServiceName(service.environment(), name);
                List<SemanticRecord> candidates = services.computeIfAbsent(key, ignored -> new ArrayList<>());
                if (!budget.fits(ResourceLimit.OPTIONS, candidates.size(), 1)) {
                    throw new TaskException(TaskCode.RESOURCE_LIMIT);
                }
                candidates.add(record);
            }
        }
        services.replaceAll((key, values) -> List.copyOf(values));
        progress.check();
    }

    /**
     * 从同一次冻结的逻辑事实建立工程索引。调用方只在全部检查通过后取得结果
     */
    public static ProjectIndex build(ProjectInput input, TaskBudget budget, Progress progress) {
        return new ProjectIndex(input, budget, progress);
    }

    private void contribute(ProjectInput input, TaskBudget budget, Consumer<SemanticRecord> add, Progress progress) {
        ModelVersion version = input.version();
        List<SemanticRecord> mappings = new ArrayList<>();
        List<SemanticRecord> targets = new ArrayList<>();
        List<FeignSemantics.Request> requests = new ArrayList<>();
        Set<String> incomplete = new HashSet<>();
        Set<Optional<String>> missingBindings = new HashSet<>();
        Map<String, SemanticRecord> evidence = new HashMap<>();
        // 建图期间仅暂存框架匹配需要的记录引用，统一在图中核算预算和校验版本
        Consumer<SemanticRecord> framework = record -> {
            add.accept(record);
            switch (record.fact().type()) {
                case SERVICE -> targets.add(record);
                case SOURCE_EVIDENCE, CONFIG -> evidence.put(record.id(), record);
                default -> {}
            }
        };
        add.accept(version.record(new Workspace(input.name())));
        for (ProjectInput.Unit unit : input.units()) {
            progress.module(unit.project().index());
            progress.check();
            GitState state = unit.state();
            SemanticRecord repository = version.record(new Repository(unit.project().repoKey(),
                    state.vcs(), state.revision(), state.dirty()));
            add.accept(repository);
            if (!unit.coverage().gaps().isEmpty()) {
                gaps.put(repository.id(), unit.coverage().gaps());
            }
            if (!unit.coverage().sourceRoot()) {
                // 未命名的缺根仓可能对应任一请求，已明确绑定的仓只影响同名目标
                missingBindings.add(Optional.ofNullable(unit.binding()));
                continue;
            }
            List<String> roots = new ArrayList<>();
            roots.add(unit.project().sourceRoot());
            roots.addAll(unit.generatedRoots());
            SemanticRecord module = version.record(new SourceModule(repository.id(), unit.project().moduleKey(), roots));
            add.accept(module);
            List<SemanticRecord> configs = files(unit, module, add, progress);
            String serviceId = ServiceIdentity.contribute(version, repository, module, input.environment(),
                    unit.binding(), unit.coverage().configurations(), configs, framework);
            if (!input.javaFacts().isEmpty()) {
                JavaSemantics java = new JavaSemantics(version, budget, add, progress::check);
                MvcSemantics mvc = new MvcSemantics(serviceId, budget, progress::check, framework, mappings);
                FeignSemantics feign = new FeignSemantics(serviceId, budget, progress::check, framework, requests);
                JavaSemantics.Coverage coverage = java.contribute(module.id(), sources.get(module.id()),
                        input.javaFacts(), mvc, feign);
                javaFailures += coverage.failures();
                if (coverage.incomplete() || !unit.coverage().gaps().isEmpty()) {
                    incomplete.add(serviceId);
                }
            }
        }
        progress.module(0);
        endpoints = new EndpointCatalog(mappings, progress::check, add);
        // 所有仓库贡献完成后再定位服务，避免按发现顺序选中第一个同名目标
        FeignResolver resolver = new FeignResolver(budget, progress::check, add, targets, endpoints,
                input.environment(), evidence, incomplete, missingBindings);
        for (FeignSemantics.Request request : requests) {
            progress.check();
            resolver.resolve(request);
        }
    }

    /**
     * 配置归属由明确的发现范围决定，只有对应源根下的 Java 文件才进入模块源码集合
     */
    private List<SemanticRecord> files(ProjectInput.Unit unit, SemanticRecord module,
                                       Consumer<SemanticRecord> add, Progress progress) {
        List<SemanticRecord> visible = new ArrayList<>();
        List<SemanticRecord> configs = new ArrayList<>();
        String repository = ((SourceModule) module.fact()).repositoryId();
        Set<String> generated = Set.copyOf(unit.generatedRoots());
        for (ProjectInput.Entry entry : unit.files()) {
            progress.check();
            boolean admitted = switch (entry.inclusion()) {
                case JAVA -> entry.path().startsWith(unit.project().sourceRoot() + "/");
                case GENERATED_JAVA -> underGeneratedRoot(entry.path(), generated);
                case DEFAULT_CONFIG, EXPLICIT_CONFIG -> true;
            };
            SemanticRecord file = module.version().record(new SourceFile(repository, module.id(), entry.path(),
                    entry.fingerprint()));
            if (!admitted || !entry.identity().repositoryId().equals(repository)
                    || !entry.identity().moduleId().equals(module.id())
                    || !entry.identity().fileId().equals(file.id())) {
                throw new IllegalArgumentException("文件超出已核验的模块范围");
            }
            add.accept(file);
            if (entry.javaSource()) {
                visible.add(file);
            } else {
                configs.add(file);
                if (entry.fingerprint().kind() == FingerprintKind.UNAVAILABLE && entry.fingerprint().issue() != null) {
                    failures.merge(entry.fingerprint().issue().code(), 1, Integer::sum);
                }
            }
        }
        sources.put(module.id(), List.copyOf(visible));
        return configs;
    }

    private static boolean underGeneratedRoot(String path, Set<String> roots) {
        for (int end = path.lastIndexOf('/'); end > 0; end = path.lastIndexOf('/', end - 1)) {
            if (roots.contains(path.substring(0, end))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 仅统计已归属但整文件解析失败的配置，未解字段仍是有效输入
     */
    public Map<TaskCode, Integer> configurationFailures() {
        return Map.copyOf(failures);
    }

    /**
     * 合并已归属的 Java 及配置文件失败，语义缺口和可恢复的局部错误不扣除文件
     */
    public Map<TaskCode, Integer> parseFailures() {
        if (javaFailures == 0) {
            return configurationFailures();
        }
        Map<TaskCode, Integer> combined = new EnumMap<>(failures);
        combined.merge(TaskCode.SYNTAX_ERROR, javaFailures, Integer::sum);
        return Map.copyOf(combined);
    }

    /**
     * 统计已归入模块的源码及配置，包含整文件解析失败的输入。交付判断和成功数使用 {@link #usableFileCount()}
     */
    public int ownedFileCount() {
        return graph.count(RecordType.FILE);
    }

    /**
     * 从模块归属数中扣除整文件解析失败，统一控制工程交付和任务回执
     */
    public int usableFileCount() {
        return ownedFileCount() - javaFailures - failures.values().stream().mapToInt(Integer::intValue).sum();
    }

    /**
     * 按固定清单顺序提供一个模块的 Java 输入，不隐式引入其他模块或宿主类路径
     */
    public List<SemanticRecord> sources(String moduleId) {
        return sources.getOrDefault(moduleId, List.of());
    }

    /**
     * 仅按环境及名称查找本版服务，调用方仍须另行判断远程请求的实际目标
     */
    public List<SemanticRecord> services(String environment, String name) {
        return services.getOrDefault(new ServiceName(environment, name), List.of());
    }

    /**
     * 只包含本次实际选择中覆盖不完整的仓库，诊断展示截断不影响此处的归属
     */
    public Map<String, Set<DiscoveryReason>> gaps() {
        return Map.copyOf(gaps);
    }

    /**
     * 按服务身份查找本次静态映射，即使缺少可见服务名或调用者也保留目录
     */
    public EndpointCatalog endpoints() {
        return endpoints;
    }

    public SemanticGraph graph() {
        return graph;
    }
}
