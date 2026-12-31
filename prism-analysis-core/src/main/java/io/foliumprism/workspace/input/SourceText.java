package io.foliumprism.workspace.input;

import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 在单文件处理期间按原始 UTF-16 码元核对证据位置，不去掉 BOM 或折叠行尾
 * 不提供返回原文或片段的接口
 */
public final class SourceText {

    private final CharBuffer text;

    private SourceText(CharBuffer text) {
        this.text = text;
    }

    /**
     * 从零计数的半开偏移区间，行号从一开始，结束行对应右侧光标
     */
    public record Range(int startUtf16, int endUtf16, int startLine, int endLine) {}

    /**
     * 严格解码剩余字节，保留调用者游标，拒绝非法或不完整的编码
     */
    public static SourceText decode(ByteBuffer bytes) throws WorkspaceException {
        try {
            return new SourceText(UTF_8.newDecoder().decode(bytes.asReadOnlyBuffer()));
        } catch (CharacterCodingException failure) {
            throw new WorkspaceException(INVALID_INPUT);
        }
    }

    public int length() {
        return text.length();
    }

    /**
     * 拒绝越界、逆序、切开代理对或 CRLF 的位置
     */
    public Range range(int start, int end) throws WorkspaceException {
        check(start, end);
        int line = 1;
        int startLine = 1;
        for (int index = 0; index < end; index++) {
            char current = text.get(index);
            if (current == '\r' || current == '\n' && (index == 0 || text.get(index - 1) != '\r')) {
                line++;
            }
            if (index + 1 == start) {
                startLine = line;
            }
        }
        return new Range(start, end, startLine, line);
    }

    void check(int start, int end) throws WorkspaceException {
        if (start < 0 || start > end || end > length() || split(start) || split(end)) {
            throw new WorkspaceException(INVALID_INPUT);
        }
    }

    private boolean split(int offset) {
        return offset > 0 && offset < length() && (Character.isLowSurrogate(text.get(offset))
                || text.get(offset - 1) == '\r' && text.get(offset) == '\n');
    }
}
