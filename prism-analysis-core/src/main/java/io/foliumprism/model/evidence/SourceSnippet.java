package io.foliumprism.model.evidence;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.model.evidence.enums.EvidenceOrigin;
import io.foliumprism.model.evidence.enums.SnippetStatus;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.SourceText;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import javax.lang.model.SourceVersion;
import java.nio.ByteBuffer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.foliumprism.api.task.enums.ResourceLimit.JAVA_BYTES;
import static io.foliumprism.model.evidence.enums.SnippetStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅在本次授权内临时披露一处 Java 调用。片段不加入事实、修订或日志
 * 只允许接收者、方法、标识符参数及分隔符，涉及常量或不可安全分离的上下文时省略
 */
public final class SourceSnippet {

    private static final int MAX_BYTES = 4 * 1024;
    private static final int MAX_LINES = 20;
    private static final Pattern NAME = Pattern.compile("[\\p{L}_$][\\p{L}\\p{Nd}_$]*+");
    private static final Pattern CALL = Pattern.compile(NAME + "\\s*+\\.\\s*+" + NAME
            + "\\s*+\\(\\s*+(?:" + NAME + "\\s*+(?:,\\s*+" + NAME + "\\s*+)*+)?+\\)");
    private static final SourceSnippet HIDDEN = new SourceSnippet(RESTRICTED, null);
    private static final SourceSnippet MISSING = new SourceSnippet(UNAVAILABLE, null);
    private static final SourceSnippet CHANGED = new SourceSnippet(MISMATCH, null);

    private final SnippetStatus status;
    private final String text;

    private SourceSnippet(SnippetStatus status, String text) {
        this.status = status;
        this.text = text;
    }

    /**
     * 宿主完成回源准入后传入同版本的只读输入，原件已不可得时传空
     * 读取前及交付前分别核实单条证据的片段权限，未提供授权时拒绝
     */
    public static SourceSnippet read(SourceEvidence evidence, String fileId, ByteBuffer current,
                                     Predicate<SourceEvidence> authorized) {
        if (evidence.origin() != EvidenceOrigin.SOURCE || authorized == null || !authorized.test(evidence)) {
            return HIDDEN;
        }
        SourceSnippet result = inspect(evidence, fileId, current);
        return authorized.test(evidence) ? result : HIDDEN;
    }

    private static SourceSnippet inspect(SourceEvidence evidence, String fileId, ByteBuffer current) {
        if (current == null) {
            return MISSING;
        }
        if (!evidence.fileId().equals(fileId) || current.remaining() > JAVA_BYTES.maximum()) {
            return CHANGED;
        }
        ByteBuffer copy = ByteBuffer.allocate(current.remaining()).put(current.duplicate()).flip();
        if (!evidence.fingerprint().equals(FileFingerprint.javaSource(copy).digest())) {
            return CHANGED;
        }
        // 仅匹配固定输入中已经严格解码并验证区间的 Java 字节
        String source = UTF_8.decode(copy).toString();
        SourceText.Range range = evidence.range();
        int start = range.startUtf16();
        int end = range.endUtf16();
        if (end > source.length() || !CALL.matcher(source).region(start, end).matches() || !inCode(source, start)) {
            return HIDDEN;
        }
        // Java 关键字、布尔字面量和 null 虽然满足字符形状，也不属于可展示的标识符
        Matcher names = NAME.matcher(source).region(start, end);
        while (names.find()) {
            if (SourceVersion.isKeyword(names.group(), SourceVersion.RELEASE_21)) {
                return HIDDEN;
            }
        }
        // 已选区间可能只是注释、字符串或凭据表达式的一部分，不能只检查截短后的值
        int left = start;
        int right = end;
        while (left > 0 && source.charAt(left - 1) != '\n' && source.charAt(left - 1) != '\r') {
            left--;
        }
        while (right < source.length() && source.charAt(right) != '\n' && source.charAt(right) != '\r') {
            right++;
        }
        String context = source.substring(left, right);
        if (DisclosurePolicy.sensitive(context)
                || start > 0 && Character.isJavaIdentifierPart(source.codePointBefore(start))) {
            return HIDDEN;
        }
        return bounded(source, start, end);
    }

    /**
     * 从文件开头按顺序跳过注释及普通引号，起止分隔符不共享字符
     * 遇到 Unicode 转义、文本块或未闭合的字面量时拒绝披露
     */
    private static boolean inCode(String source, int start) {
        if (source.lastIndexOf("\\u", start) >= 0) {
            return false;
        }
        int index = 0;
        while (index < start) {
            char token = source.charAt(index++);
            if (token == '/' && source.charAt(index) == '*') {
                int close = source.indexOf("*/", index + 1);
                if (close < 0 || close + 2 > start) {
                    return false;
                }
                index = close + 2;
            } else if (token == '/' && source.charAt(index) == '/') {
                while (index < start && source.charAt(index) != '\r' && source.charAt(index) != '\n') {
                    index++;
                }
                if (index == start) {
                    return false;
                }
            } else if (token == '"' || token == '\'') {
                if (token == '"' && source.startsWith("\"\"", index)) {
                    return false;
                }
                while (index < start && source.charAt(index) != token) {
                    if (source.charAt(index) == '\\') {
                        index++;
                    }
                    if (index == start || source.charAt(index) == '\r' || source.charAt(index) == '\n') {
                        return false;
                    }
                    index++;
                }
                if (index == start) {
                    return false;
                }
                index++;
            }
        }
        return true;
    }

    /**
     * 按完整码点累计 UTF-8 字节，CRLF 整体处理，避免越界展示下一行
     */
    private static SourceSnippet bounded(String source, int start, int end) {
        int bytes = 0;
        int lines = 1;
        int index = start;
        while (index < end) {
            int point = source.codePointAt(index);
            boolean crlf = point == '\r' && index + 1 < end && source.charAt(index + 1) == '\n';
            if ((point == '\r' || point == '\n') && ++lines > MAX_LINES) {
                break;
            }
            bytes += crlf ? 2 : point < 128 ? 1 : point < 2048 ? 2 : point < 65536 ? 3 : 4;
            if (bytes > MAX_BYTES) {
                break;
            }
            index += crlf ? 2 : Character.charCount(point);
        }
        return new SourceSnippet(index == end ? AVAILABLE : TRUNCATED, source.substring(start, index));
    }

    public SnippetStatus status() {
        return status;
    }

    /**
     * 仅在完整或受限长度的披露成功时返回片段，其他情况返回空引用
     */
    public String text() {
        return text;
    }

    @Override
    @JsonValue
    public String toString() {
        return status.name();
    }
}
