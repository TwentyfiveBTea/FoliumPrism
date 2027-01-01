package io.foliumprism.workspace.configuration;

import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.model.Service;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;

/**
 * 把外置描述的逻辑字段与仓内相对路径转换为本次请求范围
 */
final class WorkspaceYaml {

    private static final Pattern UUID_V4 = Pattern.compile(
            "[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}");

    private WorkspaceYaml() {}

    private static Map<String, YamlValue> fields(ByteBuffer bytes) throws WorkspaceException {
        return YamlValue.read(bytes).fields("config_version", "workspace_id", "name",
                "dataset", "environment", "repositories", "bindings", "capabilities");
    }

    /**
     * 按描述中的原始顺序定位第一个非法选择，排除未选仓库，不回显名称
     */
    static WorkspaceException invalidBinding(ByteBuffer bytes, Map<String, String> selected) throws WorkspaceException {
        YamlValue bindings = fields(bytes).get("bindings");
        if (bindings != null) {
            for (YamlValue item : bindings.items()) {
                Map<String, YamlValue> mapping = item.fields("repo_key", "service_name");
                String name = selected.get(mapping.get("repo_key").key());
                if (name != null && !Service.validName(name)) {
                    return mapping.get("service_name").invalid();
                }
            }
        }
        return new WorkspaceException(INVALID_INPUT, "bindings", 0, 0);
    }

    static WorkspaceDescription read(ByteBuffer bytes, Path workspace, List<String> selection)
            throws WorkspaceException {
        Map<String, YamlValue> fields = fields(bytes);
        fields.get("config_version").requireVersionOne();
        String id = fields.get("workspace_id").text();
        if (!UUID_V4.matcher(id).matches()) {
            throw fields.get("workspace_id").invalid();
        }
        String name = fields.get("name").text();
        if (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) {
            throw fields.get("name").invalid();
        }
        List<YamlValue> capabilities = fields.get("capabilities").items();
        if (capabilities.size() != 1 || !capabilities.getFirst().text().equals("e01.direct")) {
            throw fields.get("capabilities").invalid();
        }
        Map<String, Repository> repositories = repositories(fields.get("repositories"), workspace);
        Map<String, String> bindings = new HashMap<>();
        List<YamlValue> mappings = fields.containsKey("bindings") ? fields.get("bindings").items() : List.of();
        for (YamlValue item : mappings) {
            Map<String, YamlValue> mapping = item.fields("repo_key", "service_name");
            String key = mapping.get("repo_key").key();
            if (!repositories.containsKey(key) || bindings.putIfAbsent(key, mapping.get("service_name").text()) != null) {
                throw mapping.get("repo_key").invalid();
            }
        }
        int declared = repositories.size();
        if (!selection.isEmpty()) {
            for (int index = 0; index < selection.size(); index++) {
                if (!repositories.containsKey(selection.get(index))) {
                    throw new WorkspaceException(INVALID_INPUT, "repo[" + index + "]", 0, 0);
                }
            }
            repositories.keySet().retainAll(selection);
            bindings.keySet().retainAll(selection);
        }
        return new WorkspaceDescription(UUID.fromString(id), name, fields.get("dataset").key(),
                fields.get("environment").key(), List.copyOf(repositories.values()), bindings, declared - repositories.size());
    }

    private static Map<String, Repository> repositories(YamlValue values, Path workspace) throws WorkspaceException {
        Map<String, Repository> repositories = new TreeMap<>();
        List<YamlValue> items = values.items();
        if (items.isEmpty()) {
            throw values.invalid();
        }
        if (items.size() > ResourceLimit.REPOSITORIES.maximum()) {
            throw values.limitExceeded();
        }
        for (YamlValue item : items) {
            Map<String, YamlValue> fields = item.fields("repo_key", "root", "module_key", "source_root", "config_files");
            String key = fields.get("repo_key").key();
            if (repositories.containsKey(key)) {
                throw fields.get("repo_key").invalid();
            }
            Path root = root(workspace, fields.get("root"));
            if (workspace.startsWith(root) || repositories.values().stream()
                    .anyMatch(other -> root.startsWith(other.root()) || other.root().startsWith(root))) {
                throw fields.get("root").invalid();
            }
            repositories.put(key, new Repository(root, key, fields.get("module_key").key(),
                    relative(fields.get("source_root")), configurations(fields.get("config_files")), false));
        }
        return repositories;
    }

    private static Path root(Path workspace, YamlValue value) throws WorkspaceException {
        String text = value.text();
        if (text.contains("://") || text.startsWith("//") || text.startsWith("\\")) {
            throw value.invalid();
        }
        try {
            return WorkspaceRequest.resolvePath(workspace.getParent(), Path.of(text));
        } catch (InvalidPathException | WorkspaceException error) {
            throw value.invalid();
        }
    }

    private static List<Path> configurations(YamlValue value) throws WorkspaceException {
        Set<Path> files = new LinkedHashSet<>();
        for (YamlValue item : value.items()) {
            Path file = relative(item);
            if (!WorkspaceRequest.isYaml(file) && !file.getFileName().toString().endsWith(".properties")
                    || !files.add(file)) {
                throw item.invalid();
            }
        }
        return List.copyOf(files);
    }

    /**
     * 先校验原始分段，避免宿主路径构造器合并重复分隔符或把回溯解释为正常路径
     */
    private static Path relative(YamlValue value) throws WorkspaceException {
        String text = value.text();
        if (text.contains("\\") || text.contains(":")) {
            throw value.invalid();
        }
        for (String part : text.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) {
                throw value.invalid();
            }
        }
        try {
            return Path.of(text);
        } catch (InvalidPathException error) {
            throw value.invalid();
        }
    }
}
