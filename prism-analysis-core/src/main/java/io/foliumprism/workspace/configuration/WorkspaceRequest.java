package io.foliumprism.workspace.configuration;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;

/**
 * 固定本次调用的项目来源，只处理词法路径与调用方提供的受控描述副本
 */
public final class WorkspaceRequest {

    static final Pattern KEY = Pattern.compile("[a-z][a-z0-9._-]{0,63}");

    private static final List<Path> DEFAULT_CONFIG_FILES = List.of(
            Path.of("src/main/resources/application.properties"),
            Path.of("src/main/resources/application.yml"),
            Path.of("src/main/resources/application.yaml"));

    private final long maximumRepositories;
    private final Path base;
    private final List<Path> roots;
    private final Path workspace;
    private final List<String> selection;

    private WorkspaceRequest(Path base, List<Path> roots, Path workspace, List<String> selection, long maximum) {
        this.maximumRepositories = maximum;
        this.base = base;
        this.roots = roots;
        this.workspace = workspace;
        this.selection = selection;
    }

    /**
     * 校验两种来源互斥，在任何文件访问前固定调用基准和显式范围
     *
     * @param base 本次调用的规范绝对基准目录
     * @param roots 按参数顺序给出的项目根，使用描述时为空列表
     * @param workspace 外置描述文件，直接传项目根时为 null
     * @param selection 只可从描述中选择，空列表表示未提供筛选
     * @return 未访问磁盘的请求
     * @throws WorkspaceException 输入不合法或已超出仓库数量上限
     */
    public static WorkspaceRequest create(Path base, List<Path> roots, Path workspace, List<String> selection)
            throws WorkspaceException {
        return create(base, roots, workspace, selection, TaskBudget.defaults());
    }

    /**
     * 由宿主传入本次发现额度，外置描述与直接路径共用仓库数量约束
     */
    public static WorkspaceRequest create(Path base, List<Path> roots, Path workspace, List<String> selection,
                                          TaskBudget budget) throws WorkspaceException {
        if (roots == null || roots.isEmpty() != (workspace != null)) {
            throw new WorkspaceException(INVALID_INPUT, "roots", 0, 0);
        }
        if (selection == null || workspace == null && !selection.isEmpty()) {
            throw new WorkspaceException(INVALID_INPUT, "repo", 0, 0);
        }
        long maximum = budget.limit(ResourceLimit.REPOSITORIES);
        if (roots.size() > maximum || selection.size() > maximum) {
            throw new WorkspaceException(LIMIT_EXCEEDED, workspace == null ? "roots" : "repo", 0, 0);
        }
        List<Path> resolved = new ArrayList<>();
        for (Path root : roots) {
            String field = "roots[" + resolved.size() + "]";
            Path path = resolvePath(base, root, field);
            if (resolved.stream().anyMatch(other -> path.startsWith(other) || other.startsWith(path))) {
                throw new WorkspaceException(INVALID_INPUT, field, 0, 0);
            }
            resolved.add(path);
        }
        if (workspace != null) {
            workspace = resolvePath(base, workspace, "workspace");
            if (!isYaml(workspace)) {
                throw new WorkspaceException(INVALID_INPUT, "workspace", 0, 0);
            }
        }
        List<String> keys = new ArrayList<>();
        for (String key : selection) {
            if (key == null || !KEY.matcher(key).matches() || keys.contains(key)) {
                throw new WorkspaceException(INVALID_INPUT, "repo[" + keys.size() + "]", 0, 0);
            }
            keys.add(key);
        }
        return new WorkspaceRequest(base, List.copyOf(resolved), workspace, List.copyOf(keys), maximum);
    }

    /**
     * 允许从基准向上定位兄弟目录，禁止回溯消去尚未核实的目录分量
     *
     * @param base 调用起点的规范绝对路径
     * @param path 显式指定的本地路径
     * @return 未解析链接的规范绝对路径
     * @throws WorkspaceException 路径不合法、回溯越界或指向文件系统根
     */
    public static Path resolvePath(Path base, Path path) throws WorkspaceException {
        return resolvePath(base, path, null);
    }

    private static Path resolvePath(Path base, Path path, String field) throws WorkspaceException {
        if (base == null || base.getFileSystem() != FileSystems.getDefault() || !base.isAbsolute()
                || !base.equals(base.normalize())) {
            throw new WorkspaceException(INVALID_INPUT, "base", 0, 0);
        }
        if (path == null || path.getFileSystem() != FileSystems.getDefault() || path.toString().isBlank()
                || !path.isAbsolute() && path.getRoot() != null) {
            throw new WorkspaceException(INVALID_INPUT, field, 0, 0);
        }
        int parents = path.isAbsolute() ? 0 : base.getNameCount();
        for (Path part : path) {
            String name = part.toString();
            if (name.equals("..")) {
                if (parents == 0) {
                    throw new WorkspaceException(INVALID_INPUT, field, 0, 0);
                }
                parents--;
            } else if (!name.equals(".")) {
                parents = 0;
            }
        }
        Path resolved = base.resolve(path).normalize();
        if (resolved.getParent() == null) {
            throw new WorkspaceException(INVALID_INPUT, field, 0, 0);
        }
        return resolved;
    }

    static boolean isYaml(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    /**
     * 返回固定的调用基准
     */
    public Path base() {
        return base;
    }

    /**
     * 返回需单独授权读取的描述文件绝对路径，直接传项目根时为 null
     */
    public Path workspace() {
        return workspace;
    }

    /**
     * 将显式项目根或授权读取的描述副本转换为待核验的范围
     *
     * @param yaml 外置描述的剩余字节，直接传项目根时必须为 null
     * @return 本次选择的逻辑范围
     * @throws WorkspaceException 来源与内容不符、描述非法或超限
     */
    public WorkspaceDescription resolve(ByteBuffer yaml) throws WorkspaceException {
        if ((workspace == null) != (yaml == null)) {
            throw new WorkspaceException(INVALID_INPUT, "workspace", 0, 0);
        }
        if (workspace != null) {
            return WorkspaceYaml.read(yaml, workspace, selection, maximumRepositories);
        }
        List<Repository> repositories = roots.stream().map(root -> new Repository(
                root, null, "app", Path.of("src/main/java"), DEFAULT_CONFIG_FILES, true)).toList();
        return new WorkspaceDescription(null, "workspace", "main", "local", repositories, Map.of(), 0);
    }
}
