package io.foliumprism.workspace.policy;

import java.nio.file.Path;
import java.util.Set;

/**
 * 可信宿主授予本次请求的精确绝对路径。配置不能自行扩大授权
 * 生成源码只允许显式指定的仓内目录，不能解除其他忽略或访问限制
 *
 * @param roots 独立授权的项目根集合
 * @param generatedSources 额外许可的仓内生成源码目录
 * @param gitMetadataRoots 另行允许读取受限 Git 元数据的已授权项目根
 * @param descriptor 允许打开的外置描述绝对路径，不提供时仅接受直接传入的项目
 */
public record DiscoveryPolicy(Set<Path> roots, Set<Path> generatedSources, Path descriptor,
                              Set<Path> gitMetadataRoots) {

    public DiscoveryPolicy {
        roots = Set.copyOf(roots);
        generatedSources = Set.copyOf(generatedSources);
        gitMetadataRoots = Set.copyOf(gitMetadataRoots);
        if (!roots.containsAll(gitMetadataRoots)) {
            throw new IllegalArgumentException("版本元数据必须在已授权根内");
        }
    }

    public DiscoveryPolicy(Set<Path> roots, Set<Path> generatedSources, Path descriptor) {
        this(roots, generatedSources, descriptor, Set.of());
    }

    public DiscoveryPolicy(Set<Path> roots, Set<Path> generatedSources) {
        this(roots, generatedSources, null);
    }

    @Override
    public String toString() {
        return "DiscoveryPolicy[roots=" + roots.size() + ", generatedSources=" + generatedSources.size() + "]";
    }
}
