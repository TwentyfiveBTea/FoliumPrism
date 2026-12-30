package io.foliumprism.worker.config;

import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.Test;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.ComposerException;
import org.snakeyaml.engine.v2.exceptions.ConstructorException;
import org.snakeyaml.engine.v2.exceptions.DuplicateKeyException;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在工作进程模块的独立类路径上检查目标 YAML 的解析能力与限制。
 */
class WorkerYamlTest {

    private static final int MAX_CODE_POINTS = 64;

    private static final LoadSettings SETTINGS = LoadSettings.builder()
            .setUseMarks(true)
            .setAllowDuplicateKeys(false)
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_CODE_POINTS)
            .build();

    private final Load yaml = new Load(SETTINGS);

    @Test
    void readsDirectTargetValueWithoutResolvingPlaceholders() {
        String value = "服务-${USER}";
        assertEquals(Map.of("spring.application.name", value),
                yaml.loadFromString("spring.application.name: " + value));
    }

    @Test
    void reportsDuplicateKeyPosition() {
        DuplicateKeyException error = assertThrows(DuplicateKeyException.class,
                () -> yaml.loadFromString("spring:\n  name: 甲\n  name: 乙"));
        Mark mark = error.getProblemMark().orElseThrow();
        assertEquals(2, mark.getLine());
        assertEquals(2, mark.getColumn());
    }

    @Test
    void rejectsMultipleDocumentsAndCustomTags() {
        assertThrows(ComposerException.class, () -> yaml.loadFromString("name: 甲\n---\nname: 乙"));
        assertThrows(ConstructorException.class, () -> yaml.loadFromString("name: !custom 甲"));
    }

    @Test
    void rejectsCollectionAliasesAndExcessCodePoints() {
        assertThrows(YamlEngineException.class, () -> yaml.loadFromString("a: &v [甲]\nb: *v"));
        String boundary = "甲".repeat(MAX_CODE_POINTS);
        assertEquals(boundary, yaml.loadFromString(boundary));
        assertThrows(YamlEngineException.class, () -> yaml.loadFromString(boundary + "甲"));
    }

    @Test
    void exposesScalarAnchorsAliasesAndMergeKeysBeforeConstruction() {
        // 集合别名限额不覆盖标量别名，须在构造对象前识别原始事件。
        Iterable<Event> events = new Parse(SETTINGS).parseString("name: &v 甲\ncopy: *v\n<<: {name: 乙}");
        List<Event> nodes = StreamSupport.stream(events.spliterator(), false).toList();

        assertTrue(nodes.stream().anyMatch(e -> e instanceof ScalarEvent s && s.getAnchor().isPresent()));
        assertTrue(nodes.stream().anyMatch(AliasEvent.class::isInstance));
        assertTrue(nodes.stream().anyMatch(e -> e instanceof ScalarEvent s && "<<".equals(s.getValue())));
    }
}
