package io.foliumprism.workspace.input;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.identity.StableIds;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.git.GitState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static io.foliumprism.workspace.enums.FingerprintKind.RAW;
import static io.foliumprism.workspace.enums.Inclusion.GENERATED_JAVA;
import static io.foliumprism.workspace.enums.Inclusion.JAVA;

/**
 * 仅保留可复核的输入视图和逻辑标识，不持有工作区路径、文件副本或物理身份
 * 清单不包含任务号、时间、分析配置或已登记的本机位置
 */
public final class InputManifest {

    private final String scopeId;
    private final String inputId;
    private final byte[] bytes;
    private final List<Identity> files;

    /**
     * 文件与所属仓库、模块的稳定标识，独立于文件内容修订
     */
    public record Identity(String repositoryId, String moduleId, String fileId, String repoKey, String path) {}

    private InputManifest(String scopeId, Map<String, ?> manifest, List<Identity> files) {
        this.scopeId = scopeId;
        this.inputId = StableIds.input(scopeId, manifest);
        this.bytes = CanonicalJson.bytes(manifest);
        this.files = List.copyOf(files);
    }

    /**
     * 仅接受同一次发现并复核的仓库与文件，按逻辑键和仓内相对路径排序
     * 配置只接受公开投影或不可用标记，禁止挪用配置原文长度和摘要
     */
    public static InputManifest create(WorkspaceDescription description, String scopeId, List<Project> projects,
                                       Map<File, FileFingerprint> inputs, Map<Project, GitState> states) {
        Map<String, RepositoryFiles> repositories = new TreeMap<>();
        for (Project project : projects) {
            if (repositories.putIfAbsent(project.repoKey(), new RepositoryFiles(project)) != null) {
                throw new IllegalArgumentException("重复仓库键");
            }
        }
        inputs.forEach((file, fingerprint) -> repositories.get(file.project().repoKey()).add(file, fingerprint));
        List<Map<String, ?>> records = new ArrayList<>();
        List<Map<String, String>> bindings = new ArrayList<>();
        List<Identity> identities = new ArrayList<>();
        for (RepositoryFiles repository : repositories.values()) {
            Project project = repository.project;
            records.add(repository.record(states.get(project)));
            repository.identify(description.workspaceId(), identities);
            String name = description.bindings().get(project.repoKey());
            if (name != null) {
                bindings.add(Map.of("repo_key", project.repoKey(), "service_name", name));
            }
        }
        return new InputManifest(scopeId, Map.of("name", description.name(), "repositories", records,
                "bindings", bindings), identities);
    }

    /**
     * 清单与模块槽位使用同一输入类型。生成源码和普通源码都按 Java 字节处理
     */
    public static String kind(File file) {
        return file.inclusion() == JAVA || file.inclusion() == GENERATED_JAVA ? "JAVA"
                : file.path().endsWith(".properties") ? "PROPERTIES" : "YAML";
    }

    private static final class RepositoryFiles {

        private final Project project;
        private final Map<String, List<?>> files = new TreeMap<>();
        private final List<String> configs = new ArrayList<>();

        RepositoryFiles(Project project) {
            this.project = project;
        }

        void add(File file, FileFingerprint fingerprint) {
            boolean source = file.inclusion() == JAVA || file.inclusion() == GENERATED_JAVA;
            if (!project.equals(file.project()) || source != (fingerprint.kind() == RAW)) {
                throw new IllegalArgumentException("文件归属或指纹类型不一致");
            }
            String path = file.path();
            String kind = kind(file);
            if (files.putIfAbsent(path, Arrays.asList(path, kind, fingerprint.kind().name(),
                    fingerprint.digest(), fingerprint.byteLength())) != null) {
                throw new IllegalArgumentException("重复文件路径");
            }
            if (!source) {
                configs.add(path);
            }
        }

        void identify(UUID workspace, List<Identity> identities) {
            String repository = StableIds.repository(workspace, project.repoKey());
            String module = StableIds.module(workspace, repository, project.moduleKey(), project.sourceSet());
            for (String path : files.keySet()) {
                identities.add(new Identity(repository, module, StableIds.file(workspace, repository, path),
                        project.repoKey(), path));
            }
        }

        Map<String, ?> record(GitState state) {
            Map<String, Object> result = new HashMap<>();
            result.put("repo_key", project.repoKey());
            result.put("vcs", state.vcs());
            result.put("revision", state.revision());
            result.put("dirty", state.dirty());
            result.put("module_key", project.moduleKey());
            result.put("source_set", project.sourceSet());
            result.put("source_root", project.sourceRoot());
            result.put("config_files", CanonicalJson.sortedUnique(configs));
            result.put("files", List.copyOf(files.values()));
            result.put("changes", state.changes() == null ? null : CanonicalJson.sortedUnique(state.changes()));
            result.put("classpath", List.of());
            return result;
        }
    }

    public String scopeId() {
        return scopeId;
    }

    public String inputId() {
        return inputId;
    }

    /**
     * 返回规范 JSON 副本，无 BOM 和末尾换行
     */
    public byte[] bytes() {
        return bytes.clone();
    }

    public List<Identity> files() {
        return files;
    }
}
