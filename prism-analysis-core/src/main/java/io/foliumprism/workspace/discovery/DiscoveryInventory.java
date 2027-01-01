package io.foliumprism.workspace.discovery;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.discovery.DiscoveryResult.Skipped;
import io.foliumprism.workspace.enums.ConfigCoverage;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.DiscoveryReason.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;

/**
 * 每次枚举独享的有界清单。先核预算再纳入，达到全局上限立即停止目录流
 */
public final class DiscoveryInventory {

    // 每个候选按名称的 UTF-16 长度和固定管理开销保守预留，额外计入保留的完整相对路径
    private static final int ENTRY_OVERHEAD_BYTES = 128;

    private final List<Project> projects = new ArrayList<>();
    private final List<File> files = new ArrayList<>();
    private final List<Skipped> skipped = new ArrayList<>();
    private final Map<DiscoveryReason, Integer> counts = new EnumMap<>(DiscoveryReason.class);
    private final Set<Project> sourceRoots = new HashSet<>();
    private final Map<Project, ConfigCoverage> configs = new HashMap<>();
    private final Map<Project, Set<DiscoveryReason>> gaps = new HashMap<>();
    private final TaskBudget budget;
    private final Progress progress;
    private int entries;
    private long bytes;
    private long memory;
    private Project project;
    private boolean stopped;

    /**
     * 每次打开下一项前检查取消和权限，同时上报已处理统计。回调不得执行文件访问
     */
    @FunctionalInterface
    public interface Progress {

        void check(int enumerated, int included);

        default boolean reserve(long bytes) {
            return true;
        }
    }

    public DiscoveryInventory(TaskBudget budget, Progress progress) {
        this.budget = budget;
        this.progress = progress;
    }

    public void begin(String key, String module, Path sourceRoot) {
        project = new Project(projects.size() + 1, key, module, relative(sourceRoot));
        projects.add(project);
    }

    public void check() {
        progress.check(entries, files.size());
    }

    private boolean reserve(String text) {
        long required = ENTRY_OVERHEAD_BYTES + (long) Character.BYTES * text.length();
        if (!budget.fits(MEMORY_BYTES, memory, required) || !progress.reserve(required)) {
            return false;
        }
        memory += required;
        return true;
    }

    public void visit(String name) throws WorkspaceException {
        check();
        if (!budget.fits(ENTRIES, entries, 1)) {
            stop(ENTRY_COUNT);
        }
        entries++;
        if (!reserve(name)) {
            stop(MEMORY);
        }
    }

    public File include(Path path, Inclusion rule, long size) throws WorkspaceException {
        if (!budget.fits(rule.isJavaSource() ? JAVA_BYTES : CONFIG_BYTES, 0, size)) {
            skip(path, FILE_SIZE);
            return null;
        }
        if (!budget.fits(FILES, files.size(), 1)) {
            stop(FILE_COUNT);
        }
        if (!budget.fits(INPUT_BYTES, bytes, size)) {
            stop(INPUT_SIZE);
        }
        String name = relative(path);
        if (!reserve(name)) {
            stop(MEMORY);
        }
        File file = new File(project, name, rule, size);
        files.add(file);
        bytes += size;
        return file;
    }

    /**
     * 复核期间清除失去绑定的项目，缺口仍保留原来的范围归属
     */
    public void discardProject(int index) {
        Project removed = projects.get(index);
        files.removeIf(file -> {
            if (file.project().equals(removed)) {
                bytes -= file.bytes();
                return true;
            }
            return false;
        });
        sourceRoots.remove(removed);
        configs.remove(removed);
        skip(removed, null, MISSING);
    }

    private void stop(DiscoveryReason reason) throws WorkspaceException {
        skip(null, reason);
        stopped = true;
        throw new WorkspaceException(LIMIT_EXCEEDED);
    }

    public boolean stopped() {
        return stopped;
    }

    public void skip(Path path, DiscoveryReason reason) {
        skip(project, path, reason);
    }

    /**
     * 缺口所属仓库独立于明细上限，防止因截断而误报某仓完整
     */
    public Set<Project> incompleteProjects() {
        return Set.copyOf(gaps.keySet());
    }

    /**
     * 生产源根可以为空，缺失源根则不能从同仓配置推断模块。可选配置不存在不算缺口
     */
    public record Coverage(boolean sourceRoot, ConfigCoverage configurations, Set<DiscoveryReason> gaps) {

        public Coverage(boolean sourceRoot, boolean configsComplete, Set<DiscoveryReason> gaps) {
            this(sourceRoot, configsComplete ? ConfigCoverage.COMPLETE : ConfigCoverage.INCOMPLETE, gaps);
        }

        public boolean configsComplete() {
            return configurations == ConfigCoverage.COMPLETE;
        }
    }

    public void foundSourceRoot() {
        sourceRoots.add(project);
    }

    public void checkedConfigurations() {
        configs.put(project, ConfigCoverage.COMPLETE);
    }

    public void missingConfiguration(Path path) {
        configs.put(project, ConfigCoverage.MISSING);
        skip(path, MISSING);
    }

    public Map<Project, Coverage> coverage() {
        Map<Project, Coverage> result = new HashMap<>();
        for (Project owner : projects) {
            result.put(owner, new Coverage(sourceRoots.contains(owner),
                    configs.getOrDefault(owner, ConfigCoverage.INCOMPLETE),
                    Set.copyOf(gaps.getOrDefault(owner, Set.of()))));
        }
        return Map.copyOf(result);
    }

    private void skip(Project owner, Path path, DiscoveryReason reason) {
        if (reason.issue() != null) {
            gaps.computeIfAbsent(owner, ignored -> EnumSet.noneOf(DiscoveryReason.class)).add(reason);
        }
        counts.merge(reason, 1, Integer::sum);
        if (skipped.size() < budget.limit(DIAGNOSTICS)) {
            String name = path == null || reason == RESTRICTED ? null : relative(path);
            if (name == null || reserve(name)) {
                skipped.add(new Skipped(owner, name != null && DisclosurePolicy.sensitive(name) ? null : name, reason));
            }
        }
    }

    private static String relative(Path path) {
        return path.toString().replace(java.io.File.separatorChar, '/');
    }

    public DiscoveryResult finish(int excludedRepositories) {
        check();
        files.sort(Comparator.comparingInt((File file) -> file.project().index()).thenComparing(File::path));
        skipped.sort(Comparator.comparingInt((Skipped item) -> item.project().index())
                .thenComparing(Skipped::path, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Skipped::reason));
        return new DiscoveryResult(projects, files, skipped, counts, entries, bytes, excludedRepositories);
    }
}
