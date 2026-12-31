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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
    private final Map<Identity, File> included = new LinkedHashMap<>();
    private Source source;

    DiscoveryWalk(SecureFileAccess files, DiscoveryInventory inventory, TaskBudget budget) {
        this.files = files;
        this.inventory = inventory;
        this.depth = budget.limit(DIRECTORY_DEPTH);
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
        for (Path config : repository.configFiles().stream().sorted().toList()) {
            configuration(config, repository.defaultCandidates());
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
            inventory.skip(path, SOURCE_ROOT_MISSING);
        } else if (!entry.directory()) {
            throw new WorkspaceException(NOT_REGULAR);
        } else {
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
        for (Map.Entry<Identity, File> observed : included.entrySet()) {
            File file = observed.getValue();
            if (file.project().index() != index + 1) {
                continue;
            }
            inventory.check();
            Entry current = files.lookup(request(Path.of(file.path())));
            if (current == null || !current.identity().equals(observed.getKey()) || current.size() != file.bytes()) {
                throw new WorkspaceException(CHANGED);
            }
        }
        inventory.check();
        source.root().revalidate(files);
    }

    private void configuration(Path path, boolean optional) throws WorkspaceException {
        inventory.check();
        if (path.getNameCount() - 1 > depth) {
            inventory.skip(path, DEPTH);
            return;
        }
        Entry entry = files.lookup(request(path));
        if (entry == null) {
            if (!optional) {
                inventory.skip(path, MISSING);
            }
        } else if (entry.directory()) {
            throw new WorkspaceException(NOT_REGULAR);
        } else {
            include(path, optional ? DEFAULT_CONFIG : EXPLICIT_CONFIG, entry);
        }
    }

    private void include(Path path, Inclusion rule, Entry entry) throws WorkspaceException {
        File file = inventory.include(path, rule, entry.size());
        if (file != null && included.putIfAbsent(entry.identity(), file) != null) {
            throw new WorkspaceException(OVERLAPPING_ROOTS);
        }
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
