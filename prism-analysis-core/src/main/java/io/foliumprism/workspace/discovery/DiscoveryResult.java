package io.foliumprism.workspace.discovery;

import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;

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
