package io.foliumprism.workspace.git;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.eclipse.jgit.errors.CorruptObjectException;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.zip.DataFormatException;

/**
 * 本次选中范围相对已核实提交的内容变化。未知和普通目录都不声称干净
 */
public record GitState(String vcs, String revision, Boolean dirty, List<List<String>> changes) {

    public GitState {
        if (changes != null) {
            changes = changes.stream().map(List::copyOf).toList();
        }
    }

    /**
     * 宿主按授权目录句柄提供受控元数据，不允许搜索父目录、外部对象库或附加工作树
     */
    public interface Metadata {

        /**
         * 读取相对于仓内 .git 的单个受限文件
         *
         * @return 受控文件字节。文件缺失、非普通文件或超出可选 Git 识别额度时可返回 null 表示 UNKNOWN
         * @throws WorkspaceException 宿主拒绝访问、任务整体预算超限或任务中止，原样向上传播
         */
        ByteBuffer read(String path) throws WorkspaceException;

        /**
         * 从冻结时的文件状态取得已选路径的所有者执行位，平台不提供该信息时返回 null
         * 不能按名称重新打开工作树文件
         */
        default Boolean executable(String path) {
            return null;
        }

        /**
         * 在解析和计算期间复查权限与任务预算
         *
         * @throws WorkspaceException 已撤权、超限或任务中止
         */
        void check() throws WorkspaceException;
    }

    /**
     * 宿主已确认所选根没有 .git
     */
    public static GitState directory() {
        return new GitState("DIRECTORY", null, null, null);
    }

    /**
     * 元数据不支持或证据不足时省去版本和变更结论
     */
    public static GitState unknown() {
        return new GitState("UNKNOWN", null, null, null);
    }

    /**
     * 仅根据受控松散对象、索引和完整的冻结输入判断选中路径，不读取工作树或执行过滤器
     *
     * @param inputs 仓内相对路径与原始文件字节
     * @param selected 对提交和索引使用相同的选择规则，包括当前已不存在的路径
     * @throws WorkspaceException 宿主拒绝访问或中止任务，不能作为普通的版本未知处理
     */
    public static GitState inspect(Metadata metadata, Map<String, ByteBuffer> inputs, Predicate<String> selected)
            throws WorkspaceException {
        return inspect(metadata, inputs, selected, TaskBudget.defaults());
    }

    /**
     * Git 路径集合遵从当次枚举及文件额度，松散对象解压等安全限制独立保留
     */
    public static GitState inspect(Metadata metadata, Map<String, ByteBuffer> inputs, Predicate<String> selected,
                                   TaskBudget budget) throws WorkspaceException {
        metadata.check();
        try {
            return new GitInspection(metadata, selected, budget).inspect(inputs);
        } catch (CorruptObjectException | CharacterCodingException | DataFormatException malformed) {
            metadata.check();
            return unknown();
        }
    }

    @Override
    public String toString() {
        return "GitState[vcs=" + vcs + ", dirty=" + dirty + "]";
    }
}
