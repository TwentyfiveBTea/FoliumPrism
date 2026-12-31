package io.foliumprism.model.evidence;

import io.foliumprism.model.Fact;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.workspace.input.SourceText;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 可在原输入上复核的直接依据。证据本身不保留文件字节或已解码的原文
 * 逻辑键按所属事实、用途及来源顺序确定，坐标和指纹变化仅改变位置修订
 */
public final class SourceEvidence implements Fact {

    private static final Pattern OWNER = Pattern.compile("[a-z_]+_[0-9a-f]{64}");
    private static final Pattern ROLE = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,63}");

    private final String ownerId;
    private final String role;
    private final int ordinal;
    private final EvidenceOrigin origin;
    private final SourceText.Range range;
    private final Map<String, ?> location;

    private SourceEvidence(String ownerId, String role, int ordinal, EvidenceOrigin origin,
                           SourceText.Range range, Map<String, ?> location) {
        if (!OWNER.matcher(ownerId).matches() || !ROLE.matcher(role).matches() || ordinal < 0) {
            throw new IllegalArgumentException("无效的证据归属、用途或序号");
        }
        this.ownerId = ownerId;
        this.role = role;
        this.ordinal = ordinal;
        this.origin = origin;
        this.range = range;
        this.location = location;
    }

    static SourceEvidence located(String ownerId, String role, int ordinal, EvidenceOrigin origin,
                                  String fileId, String fingerprint, SourceText.Range range) {
        return new SourceEvidence(ownerId, role, ordinal, origin, range, Map.of(
                "file_id", fileId, "fingerprint", fingerprint,
                "start_utf16", range.startUtf16(), "end_utf16", range.endUtf16(),
                "start_line", range.startLine(), "end_line", range.endLine()));
    }

    /**
     * 引用调用方核准的逻辑绑定、公开服务名和对应修订摘要，不保存描述文件路径
     */
    public static SourceEvidence manual(String ownerId, String role, int ordinal, String repoKey,
                                        String selectedService, String revision) {
        if (!repoKey.matches("[a-z][a-z0-9._-]{0,63}")
                || !selectedService.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,8191}")
                || !revision.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("无效的人工绑定证据");
        }
        return new SourceEvidence(ownerId, role, ordinal, EvidenceOrigin.MANUAL, null, Map.of(
                "repo_key", repoKey, "service_name", selectedService, "revision", revision));
    }

    public String ownerId() {
        return ownerId;
    }

    public String role() {
        return role;
    }

    public int ordinal() {
        return ordinal;
    }

    public EvidenceOrigin origin() {
        return origin;
    }

    public SourceText.Range range() {
        return range;
    }

    public String fileId() {
        return (String) location.get("file_id");
    }

    public String fingerprint() {
        return (String) location.get("fingerprint");
    }

    @Override
    public RecordType type() {
        return RecordType.SOURCE_EVIDENCE;
    }

    @Override
    public List<?> key() {
        return List.of(ownerId, role, ordinal);
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("owner_id", ownerId, "role", role, "ordinal", ordinal, "origin", origin.name());
    }

    @Override
    public Map<String, ?> location() {
        return location;
    }
}
