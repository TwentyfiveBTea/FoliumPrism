package io.foliumprism.workspace.exception;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * 工作区拒绝原因仅携带固定分类和受控的字段位置，不回显输入或系统消息
 */
public final class WorkspaceException extends IOException {

    private static final Pattern FIELD = Pattern.compile(
            "(?:base|workspace|config_version|workspace_id|name|dataset|environment|"
                    + "(?:roots|repo|capabilities)(?:\\[\\d{1,6}])?|"
                    + "repositories(?:\\[\\d{1,6}](?:\\.(?:repo_key|root|module_key|source_root|"
                    + "config_files(?:\\[\\d{1,6}])?))?)?|bindings(?:\\[\\d{1,6}](?:\\.(?:repo_key|service_name))?)?)");

    private final WorkspaceRejectionReason reason;
    private final String field;
    private final int line;
    private final int column;

    /**
     * 仅使用固定的拒绝原因构造异常
     */
    public WorkspaceException(WorkspaceRejectionReason reason) {
        this(reason, null, 0, 0);
    }

    /**
     * 字段限已知描述结构，行列从一开始，未知位置记零
     */
    public WorkspaceException(WorkspaceRejectionReason reason, String field, int line, int column) {
        super(reason.name());
        this.reason = reason;
        this.field = field != null && FIELD.matcher(field).matches() ? field : null;
        this.line = Math.max(0, line);
        this.column = Math.max(0, column);
    }

    public WorkspaceRejectionReason reason() {
        return reason;
    }

    public String field() {
        return field;
    }

    public int line() {
        return line;
    }

    public int column() {
        return column;
    }
}
