package io.foliumprism.workspace.access;

import io.foliumprism.model.ModelVersion;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Survey;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.discovery.DiscoveryInventory.Coverage;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.JavaFacts;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 同一次冻结中核实的逻辑归属，不持有工作区路径、句柄或原文字节
 * 仅从宿主复核后的清单构造，不能通过展示用清单还原
 */
public final class ProjectInput {

    private final ModelVersion version;
    private final String name;
    private final String environment;
    private final List<Unit> units;
    private final Map<String, JavaFacts> javaFacts;

    public record Entry(InputManifest.Identity identity, Inclusion inclusion, FileFingerprint fingerprint) {

        public boolean javaSource() {
            return inclusion.isJavaSource();
        }

        public String path() {
            return identity.path();
        }

        @Override
        public String toString() {
            return inclusion.name();
        }
    }

    public record Unit(Project project, GitState state, String binding, List<String> generatedRoots,
                       List<Entry> files, Coverage coverage) {

        public Unit {
            generatedRoots = List.copyOf(generatedRoots);
            files = List.copyOf(files);
        }

        @Override
        public String toString() {
            return "Unit[files=" + files.size() + ", gaps=" + coverage.gaps().size() + "]";
        }
    }

    ProjectInput(WorkspaceDescription description, List<Source> sources, Survey survey, InputManifest manifest,
                 Map<File, FileFingerprint> fingerprints, Map<Project, GitState> states, Runnable check) {
        this(description, sources, survey, manifest, fingerprints, states, check, Map.of());
    }

    /**
     * 登记后的两份清单均按仓库键、相对路径排序，逐项核对，不能用显示名或输入序号重建身份
     * Java 事实只允许附在固定清单内的源码文件上
     */
    ProjectInput(WorkspaceDescription description, List<Source> sources, Survey survey, InputManifest manifest,
                 Map<File, FileFingerprint> fingerprints, Map<Project, GitState> states, Runnable check,
                 Map<String, JavaFacts> javaFacts) {
        version = new ModelVersion(description.workspaceId(), manifest.inputId());
        this.javaFacts = Map.copyOf(javaFacts);
        name = description.name();
        environment = description.environment();
        List<Unit> selected = new ArrayList<>();
        List<File> files = survey.result().files();
        int position = 0;
        int matched = 0;
        for (Project project : survey.result().projects()) {
            check.run();
            Source source = sources.get(project.index() - 1);
            List<Entry> entries = new ArrayList<>();
            while (position < files.size() && files.get(position).project().equals(project)) {
                check.run();
                File file = files.get(position);
                InputManifest.Identity id = manifest.files().get(position++);
                if (!id.repoKey().equals(project.repoKey()) || !id.path().equals(file.path())) {
                    throw new IllegalArgumentException("文件与固定清单不一致");
                }
                entries.add(new Entry(id, file.inclusion(), fingerprints.get(file)));
                if (file.inclusion().isJavaSource() && this.javaFacts.containsKey(id.fileId())) {
                    matched++;
                }
            }
            List<String> generated = source.generated().stream().map(Path::toString)
                    .map(path -> path.replace(java.io.File.separatorChar, '/')).toList();
            selected.add(new Unit(project, states.get(project), description.bindings().get(project.repoKey()),
                    generated, entries, survey.coverage().get(project)));
        }
        if (position != manifest.files().size() || position != files.size() || matched != this.javaFacts.size()) {
            throw new IllegalArgumentException("固定清单中存在未归属的文件");
        }
        units = List.copyOf(selected);
    }

    public ModelVersion version() {
        return version;
    }

    public String name() {
        return name;
    }

    public String environment() {
        return environment;
    }

    public List<Unit> units() {
        return units;
    }

    /**
     * 只包含本次已交付的 Java 槽位，以固定清单文件标识为键
     */
    public Map<String, JavaFacts> javaFacts() {
        return javaFacts;
    }
}
