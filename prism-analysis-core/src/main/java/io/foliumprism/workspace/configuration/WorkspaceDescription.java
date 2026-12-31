package io.foliumprism.workspace.configuration;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 本次请求的逻辑范围，不代表物理身份、读取权限或持久登记
 *
 * @param workspaceId 描述指定的工作区标识，直接路径请求为 null
 * @param name 公开逻辑名称
 * @param dataset 数据集标签
 * @param environment 分析环境标签，不激活目标工程的配置
 * @param repositories 已选仓库，直接路径按参数顺序，描述按仓库键排序
 * @param excludedRepositories 主动撤出仓库的数量，不保留未选仓库的位置和绑定
 * @param bindings 仅含已选仓库的人工服务绑定
 */
public record WorkspaceDescription(UUID workspaceId, String name, String dataset, String environment,
                                   List<Repository> repositories, Map<String, String> bindings, int excludedRepositories) {

    public WorkspaceDescription {
        repositories = List.copyOf(repositories);
        bindings = Map.copyOf(bindings);
    }

    @Override
    public String toString() {
        return "WorkspaceDescription[repositories=" + repositories.size() + "]";
    }
}
