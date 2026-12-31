package io.foliumprism.workspace.discovery;

import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 单次发现的只读清单。大小是发现时观察到的字节数，不代表已读取或固定内容
 * 排除明细可以截断，准确计数及缺口不随明细丢失
 */
public record DiscoveryResult(List<Project> projects, List<File> files, List<Skipped> skipped,
                              Map<DiscoveryReason, Integer> counts, int enumerated, long bytes,
                              int excludedRepositories) {

    public DiscoveryResult {
        projects = List.copyOf(projects);
        files = List.copyOf(files);
        skipped = List.copyOf(skipped);
        EnumMap<DiscoveryReason, Integer> ordered = new EnumMap<>(DiscoveryReason.class);
        ordered.putAll(counts);
        counts = Collections.unmodifiableMap(ordered);
    }

    /**
     * 序号从一开始，临时请求不合成仓库键。发现阶段不探测 Git
     */
    public record Project(int index, String repoKey, String moduleKey, String sourceRoot) {

        public String sourceSet() {
            return "main";
        }

        public String revision() {
            return "UNKNOWN";
        }
    }

    /**
     * 纳入项均已通过物理归属及普通文件检查，路径相对于各自仓库
     */
    public record File(Project project, String path, Inclusion inclusion, long bytes) {}

    /**
     * 对不应展示名称的跳过项只给出归属及原因
     */
    public record Skipped(Project project, String path, DiscoveryReason reason) {}

    /**
     * 对外清单只保留可披露的相对位置和归属。序号与计数保持不变，遮蔽名不能用来回源
     */
    public DiscoveryResult disclosed() {
        List<Project> owners = projects.stream().map(project -> new Project(project.index(),
                visible(project.repoKey()), visible(project.moduleKey()), visible(project.sourceRoot()))).toList();
        List<File> included = files.stream().map(file -> new File(owners.get(file.project().index() - 1),
                visible(file.path()), file.inclusion(), file.bytes())).toList();
        List<Skipped> excluded = skipped.stream().map(item -> new Skipped(owners.get(item.project().index() - 1),
                visible(item.path()), item.reason())).toList();
        return new DiscoveryResult(owners, included, excluded, counts, enumerated, bytes, excludedRepositories);
    }

    private static String visible(String value) {
        return value != null && DisclosurePolicy.sensitive(value) ? "***" : value;
    }

    /**
     * 根据完整的原因统计提供恢复建议，不依赖可能截断或遮蔽的路径明细
     */
    public List<String> recoveryHints() {
        return counts.containsKey(DiscoveryReason.SOURCE_ROOT_MISSING)
                ? List.of("请传入实际模块根目录，或在外置工作区描述中指定正确的 source_root") : List.of();
    }

    public boolean truncated() {
        return counts.values().stream().mapToInt(Integer::intValue).sum() > skipped.size();
    }

    public boolean complete() {
        return !files.isEmpty() && counts.keySet().stream().noneMatch(reason -> reason.issue() != null);
    }

    @Override
    public String toString() {
        return "DiscoveryResult[projects=" + projects.size() + ", files=" + files.size() + ", counts=" + counts + "]";
    }
}
