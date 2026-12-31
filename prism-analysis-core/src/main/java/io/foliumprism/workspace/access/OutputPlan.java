package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 宿主在准入前仅确定产物位置。物理目录隔离由准入后的工作区预检负责，
 * 预检不创建目录，也不授予后续写入权限
 */
public final class OutputPlan {

    private final Path state;
    private final Path scratch;
    private final Path destination;
    private final boolean explicit;

    private OutputPlan(Path state, Path scratch, Path destination, boolean explicit) {
        this.state = state;
        this.scratch = scratch;
        this.destination = destination;
        this.explicit = explicit;
    }

    /**
     * 固定分析产物的路径选择，不访问文件系统
     *
     * @param base 本次调用固定的绝对基准目录
     * @param home 宿主定位的当前账号主目录绝对路径，指定产物位置后忽略
     * @param state 宿主选定的私有状态根绝对路径
     * @param scratch 宿主选定的私有暂存根绝对路径
     * @param out 指定的最终包目录，绝对路径或相对基准目录的路径，省略时传 {@code null}
     * @return 只供当前宿主预检的路径计划
     * @throws WorkspaceException 路径不合法
     */
    public static OutputPlan create(Path base, Path home, Path state, Path scratch, Path out) throws WorkspaceException {
        Path destination = out == null ? absolute(base, home).resolve(".foliumprism/outputs")
                : WorkspaceRequest.resolvePath(base, out);
        return new OutputPlan(absolute(base, state), absolute(base, scratch), destination, out != null);
    }

    Path stateRoot() {
        return state;
    }

    private static Path absolute(Path base, Path path) throws WorkspaceException {
        if (path == null || !path.isAbsolute()) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        return WorkspaceRequest.resolvePath(base, path);
    }

    /**
     * 显式目的地的父目录和默认位置的账号主目录必须存在，默认位置其下的私有目录可暂缺
     * 待建部分须复核最近现存父目录的身份、创建子目录的权限和名称空缺，安装前仍须单独鉴权
     */
    void preflight(SecureFileAccess files, List<Root> inputs) throws WorkspaceException {
        checkInputs(inputs.stream().map(root -> root.request().path).toList());
        requireSeparate(state, scratch);
        requireSeparate(destination, state);
        requireSeparate(destination, scratch);
        List<Location> locations = new ArrayList<>();
        for (Root input : inputs) {
            locations.add(new Location(input, null));
        }

        locations.add(locate(files, existingParent(files, state), state, false, locations));
        locations.add(locate(files, existingParent(files, scratch), scratch, false, locations));
        Path parent = explicit ? destination.getParent() : destination.getParent().getParent();
        Root anchor = WorkspaceAccess.root(files, parent, false);
        locations.add(locate(files, anchor, destination, explicit, locations));
        for (Location location : locations) {
            location.revalidate(files);
        }
    }

    /**
     * 在打开任何可能位于源码树内的目录之前先拒绝词法交叠，未创建的名称也需排除别名
     */
    private static void requireSeparate(Path left, Path right) throws WorkspaceException {
        Path first = WorkspaceAccess.folded(left);
        Path second = WorkspaceAccess.folded(right);
        if (first.startsWith(second) || second.startsWith(first)) {
            throw new WorkspaceException(OVERLAPPING_ROOTS);
        }
    }

    void checkInputs(List<Path> inputs) throws WorkspaceException {
        for (Path input : inputs) {
            requireSeparate(input, state);
            requireSeparate(input, scratch);
            requireSeparate(input, destination);
        }
    }

    /**
     * 状态和暂存目录可能尚未创建。仅向上寻找可核验的锚点，
     * 下级缺失必须再由锚点下的查询确认，不能把无权访问当作缺失
     */
    private static Root existingParent(SecureFileAccess files, Path target) throws WorkspaceException {
        Path parent = target.getParent();
        while (true) {
            try {
                return WorkspaceAccess.root(files, parent, false);
            } catch (WorkspaceException failure) {
                if (failure.reason() != INACCESSIBLE || parent.getNameCount() <= 1) {
                    throw failure;
                }
                parent = parent.getParent();
            }
        }
    }

    /**
     * 每次只探测一个分量，进入已有目录前核对身份并拒绝别名回源
     */
    private static Location locate(SecureFileAccess files, Root anchor, Path target, boolean mustBeNew,
                                   List<Location> previous) throws WorkspaceException {
        while (!anchor.request().path.equals(target)) {
            Path relative = anchor.request().path.relativize(target);
            for (Location other : previous) {
                other.checkDescendant(anchor, relative);
            }
            Path name = relative.getName(0);
            Entry child = files.lookup(new Lookup(anchor.request().path, anchor.chain().getLast(), name));
            if (child == null) {
                Root parent = new Root(anchor.request().forCreation(), anchor.chain());
                parent.revalidate(files);
                return new Location(parent, relative);
            }
            if (relative.getNameCount() == 1 && previous.stream()
                    .anyMatch(other -> other.anchor.chain().contains(child.identity()))) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            if (mustBeNew) {
                throw new WorkspaceException(OUTPUT_EXISTS);
            }
            if (!child.directory()) {
                throw new WorkspaceException(NOT_REGULAR);
            }
            Root next = WorkspaceAccess.root(files, anchor.request().path.resolve(name), true);
            if (!next.chain().getLast().equals(child.identity())
                    || !next.chain().subList(0, next.chain().size() - 1).equals(anchor.chain())) {
                throw new WorkspaceException(CHANGED);
            }
            anchor.revalidate(files);
            anchor = next;
        }
        return new Location(anchor, null);
    }

    /**
     * 有实体的最长前缀和其下尚未创建的后缀，后缀为空表示目录已经存在
     */
    private record Location(Root anchor, Path missing) {

        void checkDescendant(Root parent, Path relative) throws WorkspaceException {
            if (missing == null && parent.chain().contains(anchor.chain().getLast())) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            if (missing != null && parent.chain().getLast().equals(anchor.chain().getLast())) {
                requireSeparate(relative, missing);
            }
        }

        void revalidate(SecureFileAccess files) throws WorkspaceException {
            if (missing != null && files.lookup(new Lookup(anchor.request().path, anchor.chain().getLast(),
                    missing.getName(0))) != null) {
                throw new WorkspaceException(CHANGED);
            }
            anchor.revalidate(files);
        }
    }

    /**
     * 分配标识后定位本次包目录，安装前仍须复核各级目录身份、权限和最终名称空缺
     */
    Path resolve(UUID workspaceId, UUID runId) {
        return explicit ? destination : destination.resolve(workspaceId.toString()).resolve(runId.toString());
    }
}
