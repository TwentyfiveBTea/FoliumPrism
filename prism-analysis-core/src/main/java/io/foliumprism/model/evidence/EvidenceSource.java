package io.foliumprism.model.evidence;

import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.workspace.enums.FingerprintKind;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.SourceText;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.foliumprism.api.task.enums.ResourceLimit.CONFIG_BYTES;
import static io.foliumprism.api.task.enums.ResourceLimit.JAVA_BYTES;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;

/**
 * 单个已授权文件的短期定位上下文，核验一次原文后可提取多处坐标
 * 宿主在文件处理完成时丢弃上下文，只有证据记录进入语义图
 */
public final class EvidenceSource {

    private static final Pattern FILE = Pattern.compile("file_[0-9a-f]{64}");

    private final String fileId;
    private final SourceText text;
    private final FileFingerprint fingerprint;
    private final Map<Integer, Integer> projectedRanges;

    private EvidenceSource(String fileId, SourceText text, FileFingerprint fingerprint,
                           Map<Integer, Integer> projectedRanges) {
        if (!FILE.matcher(fileId).matches()) {
            throw new IllegalArgumentException("无效的文件标识");
        }
        this.fileId = fileId;
        this.text = text;
        this.fingerprint = fingerprint;
        this.projectedRanges = projectedRanges;
    }

    /**
     * 用同一份独占字节计算原文摘要和 UTF-16 范围，保留调用方游标
     */
    public static EvidenceSource javaSource(String fileId, ByteBuffer bytes) throws WorkspaceException {
        if (bytes.remaining() > JAVA_BYTES.maximum()) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        ByteBuffer copy = ByteBuffer.allocate(bytes.remaining()).put(bytes.duplicate()).flip();
        return new EvidenceSource(fileId, SourceText.decode(copy), FileFingerprint.javaSource(copy), Map.of());
    }

    /**
     * 仅接受已核准、经过来源核验的配置投影，不能改用配置原文摘要
     * 定位范围限定为投影中每个字段的完整区间
     */
    public static EvidenceSource configuration(String fileId, ByteBuffer bytes, List<FileFingerprint.Field> approved)
            throws WorkspaceException {
        if (bytes.remaining() > CONFIG_BYTES.maximum()) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        // 获准片段均为互不重叠的非空区间，先限制字段副本的分配
        if (approved.size() > bytes.remaining()) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        SourceText text = SourceText.decode(bytes);
        FileFingerprint projection = FileFingerprint.project(text, approved);
        Map<Integer, Integer> ranges = new HashMap<>();
        for (FileFingerprint.Field field : projection.fields()) {
            ranges.put(field.startUtf16(), field.endUtf16());
        }
        return new EvidenceSource(fileId, text, projection, Map.copyOf(ranges));
    }

    /**
     * 同一归属与用途按文件字段顺序逐项取证，字段序号与证据序号相同
     *
     * @throws IllegalArgumentException 文件标识无效、投影不可用或字段未获准
     */
    public static SourceEvidence projected(String fileId, FileFingerprint fingerprint, String ownerId,
                                           String role, int ordinal) {
        return projected(fileId, fingerprint, ordinal, ownerId, role, ordinal);
    }

    /**
     * 按文件内字段序号定位获准投影，证据序号独立按所属事实和用途编号
     *
     * @throws IllegalArgumentException 文件标识、证据归属或序号无效，投影不可用或字段未获准
     */
    public static SourceEvidence projected(String fileId, FileFingerprint fingerprint, int fieldOrdinal,
                                           String ownerId, String role, int evidenceOrdinal) {
        if (!FILE.matcher(fileId).matches() || fingerprint.kind() != FingerprintKind.PROJECTION
                || fieldOrdinal < 0 || fieldOrdinal >= fingerprint.fields().size()) {
            throw new IllegalArgumentException("无效的配置投影来源");
        }
        return SourceEvidence.located(ownerId, role, evidenceOrdinal, EvidenceOrigin.CONFIG, fileId,
                fingerprint.digest(), fingerprint.range(fieldOrdinal));
    }

    public FileFingerprint fingerprint() {
        return fingerprint;
    }

    /**
     * 在原始 UTF-16 序列上验证非空半开区间，起止均不得切开代理对或 CRLF
     */
    public SourceEvidence evidence(String ownerId, String role, int ordinal, int startUtf16, int endUtf16)
            throws WorkspaceException {
        return location(startUtf16, endUtf16).evidence(ownerId, role, ordinal);
    }

    /**
     * 在原文释放前核对区间，允许等待同模块声明齐备后再绑定证据归属
     */
    public Location location(int startUtf16, int endUtf16) throws WorkspaceException {
        boolean config = fingerprint.kind() == FingerprintKind.PROJECTION;
        if (startUtf16 >= endUtf16 || config && projectedRanges.getOrDefault(startUtf16, -1) != endUtf16) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        SourceText.Range range = text.range(startUtf16, endUtf16);
        EvidenceOrigin origin = config ? EvidenceOrigin.CONFIG : EvidenceOrigin.SOURCE;
        return new Location(origin, fileId, fingerprint.digest(), range);
    }

    /**
     * 已核验的坐标和指纹，不持有定位上下文或文件内容
     */
    public static final class Location {

        private final EvidenceOrigin origin;
        private final String fileId;
        private final String fingerprint;
        private final SourceText.Range range;

        private Location(EvidenceOrigin origin, String fileId, String fingerprint, SourceText.Range range) {
            this.origin = origin;
            this.fileId = fileId;
            this.fingerprint = fingerprint;
            this.range = range;
        }

        public SourceText.Range range() {
            return range;
        }

        public SourceEvidence evidence(String ownerId, String role, int ordinal) {
            return SourceEvidence.located(ownerId, role, ordinal, origin, fileId, fingerprint, range);
        }
    }
}
