package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.api.task.enums.ResourceLimit.DIRECTORY_DEPTH;
import static io.foliumprism.workspace.enums.DiscoveryReason.*;
import static io.foliumprism.workspace.enums.Inclusion.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 在已固定的根下流式发现生产源码，配置只逐个查询。所有子项访问均重新从授权根锚定
 */
final class DiscoveryWalk {

    private final SecureFileAccess files;
    private final DiscoveryInventory inventory;
    private final long depth;
    private final Map<File, Entry> included = new LinkedHashMap<>();
    private final Set<Identity> identities = new HashSet<>();
    private Source source;

    DiscoveryWalk(SecureFileAccess files, DiscoveryInventory inventory, TaskBudget budget) {
        this.files = files;
        this.inventory = inventory;
        this.depth = budget.limit(DIRECTORY_DEPTH);
    }

    Map<File, Entry> entries() {
        return included;
    }

    void scan(Source selected) throws WorkspaceException {
        source = selected;
        Repository repository = source.repository();
        inventory.check();
        source.root().revalidate(files);
        directory(repository.sourceRoot(), JAVA);
        for (Path path : source.generated()) {
            directory(path, GENERATED_JAVA);
        }
        if (!repository.configFiles().isEmpty()) {
            boolean complete = true;
            for (Path config : repository.configFiles().stream().sorted().toList()) {
                complete &= configuration(config, repository.defaultCandidates());
            }
            if (complete) {
                inventory.checkedConfigurations();
            }
        }
        inventory.check();
        source.root().revalidate(files);
    }

    private Lookup request(Path relative) {
        return new Lookup(source.root().request().path, source.root().chain().getLast(), relative);
    }

    private void directory(Path path, Inclusion rule) throws WorkspaceException {
        inventory.check();
        if (path.getNameCount() > depth) {
            inventory.skip(path, DEPTH);
            return;
        }
        Entry entry = files.lookup(request(path));
        if (entry == null) {
            inventory.skip(path, rule == JAVA ? SOURCE_ROOT_MISSING : MISSING);
        } else if (!entry.directory()) {
            throw new WorkspaceException(NOT_REGULAR);
        } else {
            if (rule == JAVA) {
                inventory.foundSourceRoot();
            }
            walk(path, entry.identity(), rule);
        }
    }

    /**
     * 只缓存当前目录的直属名称，计量在入列前完成。按名称排序后再决定纳入或截断，
     * 防止受限任务的保留集合随原生枚举顺序而变化
     */
    private void walk(Path path, Identity identity, Inclusion rule) throws WorkspaceException {
        inventory.check();
        List<String> names = new ArrayList<>();
        files.list(request(path), identity, new SecureFileAccess.Visitor() {

            @Override
            public void check() {
                inventory.check();
            }

            @Override
            public void visit(String name) throws WorkspaceException {
                inventory.visit(name);
                names.add(name);
                inventory.check();
            }
        });
        inventory.check();
        names.sort(null);
        for (String name : names) {
            inventory.check();
            Path child = path.resolve(name);
            DiscoveryReason ignored = exclusion(name);
            if (ignored != null) {
                inventory.skip(child, ignored);
                continue;
            }
            Entry entry = files.lookup(request(child));
            if (entry == null) {
                inventory.skip(child, MISSING);
            } else if (entry.directory()) {
                if (child.getNameCount() > depth) {
                    inventory.skip(child, DEPTH);
                } else {
                    walk(child, entry.identity(), rule);
                }
            } else if (name.endsWith(".java")) {
                include(child, rule, entry);
            } else {
                inventory.skip(child, OTHER);
            }
        }
        inventory.check();
        Entry current = files.lookup(request(path));
        if (current == null || !current.identity().equals(identity)) {
            throw new WorkspaceException(CHANGED);
        }
    }

    /**
     * 交付前按原根重新核对纳入项，不能把先前见到的名称当作仍然可用的文件
     */
    void verify(Source selected, int index) throws WorkspaceException {
        source = selected;
        inventory.check();
        source.root().revalidate(files);
        for (Map.Entry<File, Entry> observed : included.entrySet()) {
            File file = observed.getKey();
            if (file.project().index() != index + 1) {
                continue;
            }
            inventory.check();
            Entry current = files.lookup(request(Path.of(file.path())));
            if (!observed.getValue().equals(current)) {
                throw new WorkspaceException(CHANGED);
            }
        }
        inventory.check();
        source.root().revalidate(files);
    }

    private boolean configuration(Path path, boolean optional) throws WorkspaceException {
        inventory.check();
        if (path.getNameCount() - 1 > depth) {
            inventory.skip(path, DEPTH);
            return false;
        }
        Entry entry = files.lookup(request(path));
        if (entry == null) {
            if (!optional) {
                inventory.missingConfiguration(path);
            }
            return optional;
        } else if (entry.directory()) {
            throw new WorkspaceException(NOT_REGULAR);
        } else {
            return include(path, optional ? DEFAULT_CONFIG : EXPLICIT_CONFIG, entry);
        }
    }

    private boolean include(Path path, Inclusion rule, Entry entry) throws WorkspaceException {
        File file = inventory.include(path, rule, entry.size());
        if (file != null && (!identities.add(entry.identity()) || included.putIfAbsent(file, entry) != null)) {
            throw new WorkspaceException(OVERLAPPING_ROOTS);
        }
        return file != null;
    }

    /**
     * 显式源根和配置也受忽略策略约束。生成树只能由宿主单独指定，
     * 允许穿过构建目录到达该树，不允许顺带纳入同级其他内容
     */
    static void validate(Path path, boolean generated) throws WorkspaceException {
        WorkspaceAccess.checkRelative(path);
        boolean generatedTree = false;
        for (Path part : path) {
            DiscoveryReason reason = exclusion(part.toString());
            if (generated && reason == GENERATED) {
                generatedTree = true;
            } else if (reason != null && !(generated && reason == BUILD && !generatedTree)) {
                throw new WorkspaceException(DENIED);
            }
        }
        if (generated && !generatedTree) {
            throw new WorkspaceException(DENIED);
        }
    }

    /**
     * 对提交树中本次可能已删除的文件使用相同的筛选规则，不能把无关改动记入工作树状态
     */
    static boolean selected(Source source, String path, long depth) {
        Path relative = Path.of(path);
        if (relative.getNameCount() - 1 > depth) {
            return false;
        }
        if (source.repository().configFiles().contains(relative)) {
            return true;
        }
        if (!path.endsWith(".java")) {
            return false;
        }
        if (under(relative, source.repository().sourceRoot())) {
            return true;
        }
        return source.generated().stream().anyMatch(root -> under(relative, root));
    }

    private static boolean under(Path path, Path root) {
        if (!path.startsWith(root) || path.equals(root)) {
            return false;
        }
        for (Path part : root.relativize(path)) {
            if (exclusion(part.toString()) != null) {
                return false;
            }
        }
        return true;
    }

    private static DiscoveryReason exclusion(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case ".git", ".svn", ".hg" -> VCS;
            case ".foliumprism", ".idea", ".vscode", ".gradle" -> TOOL;
            case "node_modules", "vendor", ".m2" -> DEPENDENCY;
            case "target", "build", "out" -> BUILD;
            case "generated-sources", "generated" -> GENERATED;
            case "test", "test-classes" -> TEST;
            default -> {
                if (WorkspaceAccess.restricted(name) || name.indexOf('\\') >= 0) {
                    yield RESTRICTED;
                }
                if (lower.endsWith(".class") || lower.endsWith(".jar")) {
                    yield BUILD;
                }
                yield lower.endsWith(".log") ? LOG : null;
            }
        };
    }
}
