package io.foliumprism.workspace.configuration;

import java.nio.file.Path;
import java.util.List;

/**
 * 一个模块的生产源根及配置范围，路径尚需宿主逐项授权
 *
 * @param root 词法归一化后的绝对项目根
 * @param repoKey 描述指定的仓库键，直接路径请求尚未登记时为 null
 * @param moduleKey 工作区内该仓库的模块键
 * @param sourceRoot 仓内相对的生产源根
 * @param configFiles 仓内相对的配置路径
 * @param defaultCandidates 仅默认候选在首次发现时允许不存在
 */
public record Repository(Path root, String repoKey, String moduleKey, Path sourceRoot, List<Path> configFiles,
                         boolean defaultCandidates) {

    public Repository {
        configFiles = List.copyOf(configFiles);
    }

    @Override
    public String toString() {
        return "Repository[defaultCandidates=" + defaultCandidates + "]";
    }
}
