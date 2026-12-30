package io.foliumprism.workspace.access;

import com.fasterxml.jackson.annotation.JsonValue;

import java.nio.ByteBuffer;

/**
 * 任务私有的输入副本。解析使用独立的只读游标，日志与 JSON 不提供原始字节或文件名。
 */
final class InputSnapshot {

    private final ByteBuffer bytes;

    InputSnapshot(ByteBuffer bytes) {
        this.bytes = bytes.asReadOnlyBuffer();
    }

    ByteBuffer content() {
        return bytes.asReadOnlyBuffer();
    }

    @Override
    @JsonValue
    public String toString() {
        return "输入内容已省略";
    }
}
