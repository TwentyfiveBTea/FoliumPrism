package io.foliumprism.query.evidence;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.evidence.SourceSnippet;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.evidence.enums.SnippetStatus;
import io.foliumprism.workspace.access.LocalEvidenceAccess;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static io.foliumprism.model.evidence.enums.SnippetStatus.*;

/**
 * 对查询已定位的单条证据独立核验摘要、位置和片段，拒绝从请求参数推断本机读取权限
 */
public final class EvidenceReader {

    private final Predicate<SourceEvidence> location;
    private final Predicate<SourceEvidence> disclosure;
    private final LocalEvidenceAccess access;
    private final long timeoutMillis;

    private EvidenceReader(Predicate<SourceEvidence> location, Predicate<SourceEvidence> disclosure,
                           LocalEvidenceAccess access, long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
        this.location = Objects.requireNonNull(location);
        this.disclosure = Objects.requireNonNull(disclosure);
        this.access = access;
    }

    /**
     * 本次获准展示的字段和片段状态。未申请片段时状态为空，日志中只保留状态
     */
    public record Result(Map<String, Object> data, SnippetStatus snippetStatus) {

        public Result {
            data = Map.copyOf(data);
        }

        @Override
        public String toString() {
            return "Result[snippetStatus=" + snippetStatus + "]";
        }
    }

    /**
     * 默认仅交付不含文件名、路径及原文的摘要
     */
    public static EvidenceReader summaryOnly() {
        return withLocations(ignored -> false);
    }

    /**
     * 仅允许查看另行授权的已存位置，独立包也可使用，不打开源文件
     */
    public static EvidenceReader withLocations(Predicate<SourceEvidence> location) {
        return new EvidenceReader(location, ignored -> false, null, QueryLimits.MAX_MILLIS);
    }

    /**
     * 受信宿主分别限定位置与本机片段，访问器缺失时只保留摘要及获准位置
     */
    public static EvidenceReader local(Predicate<SourceEvidence> location, Predicate<SourceEvidence> snippet,
                                       LocalEvidenceAccess access) {
        return local(location, snippet, access, QueryLimits.MAX_MILLIS);
    }

    /**
     * 将本次剩余查询时长传给隔离预检，宿主授权回调仍须复核整个查询的单调时限
     */
    public static EvidenceReader local(Predicate<SourceEvidence> location, Predicate<SourceEvidence> snippet,
                                       LocalEvidenceAccess access, long timeoutMillis) {
        if (timeoutMillis <= 0 || timeoutMillis > QueryLimits.MAX_MILLIS) {
            throw new IllegalArgumentException("片段读取超时必须在查询预算内");
        }
        return new EvidenceReader(location, snippet, access, timeoutMillis);
    }

    /**
     * 由宿主传入固定版本的证据、清单和回执。独立包没有本机清单，不能触发回源
     * 摘要权限丢失时不交付字段，由查询入口报告撤权
     */
    public Result read(SourceEvidence evidence, InputManifest manifest, TaskReceipt receipt,
                       boolean snippet, BooleanSupplier authorized) {
        return read(evidence, receipt.request().workspaceId(), manifest, receipt, snippet, authorized);
    }

    /**
     * 独立包只提供已校验的工作区标识与逻辑证据，不能借宿主已有的本机访问器回源
     */
    public Result detached(SourceEvidence evidence, UUID workspace, boolean snippet, BooleanSupplier authorized) {
        return read(evidence, workspace, null, null, snippet, authorized);
    }

    private Result read(SourceEvidence evidence, UUID workspace, InputManifest manifest, TaskReceipt receipt,
                        boolean snippet, BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) {
            return new Result(Map.of(), null);
        }
        boolean located = location.test(evidence) && visible(evidence);
        Map<String, Object> data = new HashMap<>(evidence.data());
        data.put("id", evidence.id(workspace));
        if (DisclosurePolicy.sensitive(evidence.role())) {
            data.remove("role");
        }
        SnippetStatus status = snippet ? disclose(evidence, manifest, receipt, authorized, data) : null;
        if (located && location.test(evidence)) {
            data.put("location", evidence.location());
        }
        if (snippet) {
            if (data.containsKey("snippet") && !disclosure.test(evidence)) {
                data.remove("snippet");
                status = RESTRICTED;
            }
            data.put("snippet_status", status.name());
        }
        return authorized.getAsBoolean() ? new Result(data, status) : new Result(Map.of(), null);
    }

    private SnippetStatus disclose(SourceEvidence evidence, InputManifest manifest, TaskReceipt receipt,
                                   BooleanSupplier authorized, Map<String, Object> data) {
        if (access == null || manifest == null || evidence.origin() != EvidenceOrigin.SOURCE) {
            return RESTRICTED;
        }
        try {
            SourceSnippet snippet = access.read(evidence, manifest, receipt, timeoutMillis,
                    () -> authorized.getAsBoolean() && disclosure.test(evidence));
            if (snippet.text() != null) {
                data.put("snippet", snippet.text());
            }
            return snippet.status();
        } catch (WorkspaceException failure) {
            return switch (failure.reason()) {
                case CHANGED -> MISMATCH;
                case INACCESSIBLE, IO_FAILURE, ISOLATION_UNAVAILABLE, RESOURCE_LIMIT, UNSUPPORTED -> UNAVAILABLE;
                default -> RESTRICTED;
            };
        }
    }

    private static boolean visible(SourceEvidence evidence) {
        return evidence.origin() != EvidenceOrigin.MANUAL
                || !DisclosurePolicy.restrictedMapping("value", (String) evidence.location().get("repo_key"))
                && !DisclosurePolicy.restrictedMapping("value", (String) evidence.location().get("service_name"));
    }
}
