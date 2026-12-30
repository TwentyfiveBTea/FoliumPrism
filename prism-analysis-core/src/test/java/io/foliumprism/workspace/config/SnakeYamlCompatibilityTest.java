package io.foliumprism.workspace.config;

import org.junit.jupiter.api.Test;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.ConstructorException;
import org.snakeyaml.engine.v2.exceptions.DuplicateKeyException;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.ParserException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证工作区配置依赖的节点类型、错误位置和解析限额。
 */
class SnakeYamlCompatibilityTest {

    private static final int MAX_CODE_POINTS = 64;

    private final Load yaml = new Load(LoadSettings.builder()
            .setUseMarks(true)
            .setAllowDuplicateKeys(false)
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_CODE_POINTS)
            .build());

    @Test
    void loadsNestedMappingsAndSequencesWithChineseScalars() {
        Object document = yaml.loadFromString("""
                仓库:
                  - 名称: 示例
                    路径: 源码/服务
                """);
        assertEquals(Map.of("仓库", List.of(Map.of("名称", "示例", "路径", "源码/服务"))), document);
    }

    @Test
    void reportsInvalidSyntaxAtTheUnexpectedDelimiter() {
        ParserException error = assertThrows(ParserException.class,
                () -> yaml.loadFromString("配置:\n  路径: [甲, 乙}"));
        Mark mark = error.getProblemMark().orElseThrow();
        assertEquals(1, mark.getLine());
        assertEquals(11, mark.getColumn());
    }

    @Test
    void identifiesTheDuplicateKeyInsideANestedMapping() {
        DuplicateKeyException error = assertThrows(DuplicateKeyException.class, () ->
                yaml.loadFromString("配置:\n  名称: 甲\n  名称: 乙"));
        Mark mark = error.getProblemMark().orElseThrow();
        assertEquals(2, mark.getLine());
        assertEquals(2, mark.getColumn());
    }

    @Test
    void rejectsCustomTagsAndCollectionAliases() {
        assertThrows(ConstructorException.class, () -> yaml.loadFromString("配置: !custom 值"));
        assertThrows(YamlEngineException.class, () -> yaml.loadFromString("甲: &a [一, 二]\n乙: *a"));
    }

    @Test
    void enforcesTheCodePointLimit() {
        String boundary = "文".repeat(MAX_CODE_POINTS);
        assertEquals(boundary, yaml.loadFromString(boundary));
        assertThrows(YamlEngineException.class, () -> yaml.loadFromString(boundary + "字"));
    }
}
