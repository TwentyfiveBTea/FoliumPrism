package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 同一主体和状态根共享的私有内存登记，由受信宿主在核验本次授权和物理根后使用
 * 会话结束后不保留登记，不读取或创建状态目录，也不以已有登记授予访问权限
 */
public final class WorkspaceRegistry {

    private final UUID principal;
    private final Path stateRoot;
    private final Map<Selection, UUID> paths = new HashMap<>();
    private final Map<Set<Identity>, UUID> physical = new HashMap<>();
    private final Map<UUID, Registration> registrations = new HashMap<>();
    private final Map<String, UUID> scopes = new HashMap<>();

    private record Selection(UUID principal, Path stateRoot, Set<Path> roots) {}

    private record Registration(boolean direct, int declared, Map<Path, RegisteredRoot> roots) {

        Set<Identity> identities() {
            return roots.values().stream().map(item -> item.root().chain().getLast())
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    private record RegisteredRoot(String key, Root root) {}

    /**
     * 为指定主体及私有状态根创建独立会话，同一会话的各入口须共享本实例
     *
     * @param principal 宿主已核实的主体
     * @param stateRoot 宿主选定的规范绝对路径
     * @throws IllegalArgumentException 状态目录不是规范的本地绝对路径或指向文件系统根
     */
    public WorkspaceRegistry(UUID principal, Path stateRoot) {
        this.principal = Objects.requireNonNull(principal);
        if (stateRoot.getFileSystem() != FileSystems.getDefault() || !stateRoot.isAbsolute()
                || stateRoot.getParent() == null || !stateRoot.equals(stateRoot.normalize())) {
            throw new IllegalArgumentException();
        }
        this.stateRoot = stateRoot;
    }

    Path stateRoot() {
        return stateRoot;
    }

    /**
     * 将完整范围标识映射为当前会话的任务键，避免截断摘要
     */
    synchronized UUID scopeKey(String scopeId) {
        return scopes.computeIfAbsent(Objects.requireNonNull(scopeId), ignored -> UUID.randomUUID());
    }

    /**
     * 直接路径按完整根集合查建，外置描述按指定工作区核验
     * 描述仅提交已选根，未选仓库须等后续获授权且核验物理身份后才能补登
     */
    synchronized Binding register(WorkspaceDescription description, List<Source> sources) throws WorkspaceException {
        Selection selection = selection(description, sources);
        boolean direct = description.workspaceId() == null;
        UUID id = direct ? paths.get(selection) : description.workspaceId();
        Registration previous = registrations.get(id);
        int declared = sources.size() + description.excludedRepositories();
        Map<Path, RegisteredRoot> roots = new HashMap<>();
        if (previous != null) {
            declared = previous.declared();
            roots.putAll(previous.roots());
        }
        for (Source source : sources) {
            Path path = source.repository().root();
            String key = source.repository().repoKey();
            RegisteredRoot existing = roots.get(path);
            if (existing == null) {
                if (roots.size() >= declared) {
                    throw new WorkspaceException(CHANGED);
                }
                add(roots, source.root(), direct ? "r-" + UUID.randomUUID() : key);
            } else if (!existing.root().chain().equals(source.root().chain())
                    || !direct && !existing.key().equals(key)) {
                throw new WorkspaceException(CHANGED);
            }
        }
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (previous == null || previous.roots().size() != roots.size()) {
            replace(id, previous, selection, new Registration(direct, declared, Map.copyOf(roots)));
        }
        return new Binding(id, description);
    }

    /**
     * 只接受经重新授权和核验的完整原键集合，按本次请求顺序对应到新根
     * 全部核验通过后一次替换，先前签发的绑定即使迁回原址也不得复用
     */
    synchronized Binding rebind(WorkspaceDescription description, List<Source> sources, UUID workspaceId,
                                List<String> repoKeys) throws WorkspaceException {
        Selection selection = selection(description, sources);
        Registration previous = registrations.get(workspaceId);
        if (previous == null || description.workspaceId() != null && !description.workspaceId().equals(workspaceId)) {
            throw new WorkspaceException(CHANGED);
        }
        if (repoKeys == null || repoKeys.size() != sources.size() || sources.size() != previous.roots().size()) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        Map<Path, RegisteredRoot> replacement = new HashMap<>();
        Set<String> remaining = new HashSet<>();
        previous.roots().values().forEach(root -> remaining.add(root.key()));
        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);
            String key = repoKeys.get(index);
            if (!remaining.remove(key)
                    || description.workspaceId() != null && !source.repository().repoKey().equals(key)) {
                throw new WorkspaceException(INVALID_INPUT);
            }
            add(replacement, source.root(), key);
        }
        replace(workspaceId, previous, selection,
                new Registration(previous.direct(), previous.declared(), Map.copyOf(replacement)));
        return new Binding(workspaceId, description);
    }

    /**
     * 路径模式另核对完整物理根集合，避免移动或别名绕过原绑定
     * 仅部分根相同的独立工作区和显式描述不共用这一索引
     */
    private void replace(UUID id, Registration previous, Selection selection, Registration next)
            throws WorkspaceException {
        if (next.direct()) {
            Set<Identity> identities = next.identities();
            if (!id.equals(paths.getOrDefault(selection, id)) || !id.equals(physical.getOrDefault(identities, id))) {
                throw new WorkspaceException(CHANGED);
            }
            if (previous != null) {
                paths.remove(new Selection(principal, stateRoot, previous.roots().keySet()));
                physical.remove(previous.identities());
            }
            paths.put(selection, id);
            physical.put(identities, id);
        }
        registrations.put(id, next);
    }

    /**
     * 选仓可能分多次完成，须同时排除与先前登记键、物理目录的冲突
     */
    private static void add(Map<Path, RegisteredRoot> roots, Root root, String key) throws WorkspaceException {
        if (roots.containsKey(root.request().path) || roots.values().stream()
                .anyMatch(other -> other.key().equals(key) || other.root().overlaps(root))) {
            throw new WorkspaceException(CHANGED);
        }
        Root snapshot = new Root(root.request(), List.copyOf(root.chain()));
        roots.put(root.request().path, new RegisteredRoot(key, snapshot));
    }

    private Selection selection(WorkspaceDescription description, List<Source> sources) throws WorkspaceException {
        if (sources.isEmpty()
                || !description.repositories().equals(sources.stream().map(Source::repository).toList())) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        for (Source source : sources) {
            if (source.root() == null) {
                throw new WorkspaceException(INACCESSIBLE);
            }
            if (!source.repository().root().equals(source.root().request().path)) {
                throw new WorkspaceException(CHANGED);
            }
        }
        return new Selection(principal, stateRoot,
                Set.copyOf(description.repositories().stream().map(Repository::root).toList()));
    }

    /**
     * 按本次请求顺序投影已核实的逻辑键，保留本次选择的模块及配置
     */
    final class Binding {

        private final Registration version;
        private final WorkspaceDescription description;

        private Binding(UUID workspaceId, WorkspaceDescription request) {
            version = registrations.get(workspaceId);
            List<Repository> repositories = request.repositories().stream().map(repository -> new Repository(
                    repository.root(), version.roots().get(repository.root()).key(), repository.moduleKey(),
                    repository.sourceRoot(), repository.configFiles(), repository.defaultCandidates())).toList();
            description = new WorkspaceDescription(workspaceId, request.name(), request.dataset(),
                    request.environment(), repositories, request.bindings(), request.excludedRepositories());
        }

        WorkspaceDescription description() {
            return description;
        }

        void check() throws WorkspaceException {
            synchronized (WorkspaceRegistry.this) {
                if (registrations.get(description.workspaceId()) != version) {
                    throw new WorkspaceException(CHANGED);
                }
            }
        }
    }
}
