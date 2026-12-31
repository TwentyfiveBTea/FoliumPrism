package io.foliumprism.model;

import io.foliumprism.identity.StableIds;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.workspace.enums.FingerprintKind;
import io.foliumprism.workspace.input.FileFingerprint;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 来自同版固定输入的文件，配置位置仅含可公开的投影摘要和投影长度
 */
public record SourceFile(String repositoryId, String moduleId, String path, FileFingerprint fingerprint) implements Fact {

    public SourceFile {
        if (!StableIds.relative(path) || !(path.endsWith(".java") || path.endsWith(".properties")
                || path.endsWith(".yaml") || path.endsWith(".yml"))
                || path.endsWith(".java") != (fingerprint.kind() == FingerprintKind.RAW)) {
            throw new IllegalArgumentException("文件类型、相对路径或指纹不匹配");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.FILE;
    }

    @Override
    public List<?> key() {
        return List.of(repositoryId, path);
    }

    @Override
    public Map<String, ?> data() {
        String kind = path.endsWith(".java") ? "JAVA" : path.endsWith(".properties") ? "PROPERTIES" : "YAML";
        return Map.of("repository_id", repositoryId, "module_id", moduleId, "path", path,
                "file_kind", kind, "encoding", "UTF-8");
    }

    @Override
    public Map<String, ?> location() {
        Map<String, Object> fields = new HashMap<>();
        fields.put("fingerprint_kind", fingerprint.kind().name());
        fields.put("fingerprint", fingerprint.digest());
        fields.put("byte_length", fingerprint.byteLength());
        return Collections.unmodifiableMap(fields);
    }
}
