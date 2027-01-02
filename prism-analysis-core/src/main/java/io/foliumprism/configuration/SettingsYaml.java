package io.foliumprism.configuration;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.Event.ID;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 只消费版本和两级映射的事件，不构造 YAML 对象，也不展开别名、标签或合并键
 */
final class SettingsYaml {

    static final int MAX_BYTES = 64 * 1024;

    private final Iterator<Event> events;

    private SettingsYaml(String document) {
        events = new Parse(LoadSettings.builder().build()).parseString(document).iterator();
    }

    static Map<String, String> read(byte[] bytes) {
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("配置文件过大");
        }
        try {
            String document = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return new SettingsYaml(document).parse();
        } catch (YamlEngineException | CharacterCodingException | NumberFormatException invalid) {
            // 解析器异常可能包含原始配置内容
            throw malformed();
        }
    }

    private Map<String, String> parse() {
        expect(ID.StreamStart);
        expect(ID.DocumentStart);
        expect(ID.MappingStart);
        Map<String, String> values = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Event field = next(); field.getEventId() != ID.MappingEnd; field = next()) {
            String name = scalar(field).getValue();
            if (!seen.add(name)) {
                throw malformed();
            }
            switch (name) {
                case "version" -> {
                    ScalarEvent version = scalar(next());
                    if (!version.isPlain() || !"1".equals(version.getValue())) {
                        throw malformed();
                    }
                }
                case "budget", "output" -> group(name, values);
                default -> throw malformed();
            }
        }
        if (!seen.contains("version")) {
            throw malformed();
        }
        expect(ID.DocumentEnd);
        expect(ID.StreamEnd);
        return values;
    }

    private void group(String name, Map<String, String> values) {
        expect(ID.MappingStart);
        for (Event field = next(); field.getEventId() != ID.MappingEnd; field = next()) {
            String key = name + "." + scalar(field).getValue();
            Settings.requireKey(key);
            ScalarEvent value = scalar(next());
            if ((Settings.isCount(key) && !value.isPlain()) || values.putIfAbsent(key, value.getValue()) != null) {
                throw malformed();
            }
        }
    }

    private void expect(ID expected) {
        if (next().getEventId() != expected) {
            throw malformed();
        }
    }

    private Event next() {
        if (!events.hasNext()) {
            throw malformed();
        }
        Event event = events.next();
        if (event instanceof NodeEvent node && node.getAnchor().isPresent()
                || event instanceof ScalarEvent value && value.getTag().isPresent()
                || event instanceof CollectionStartEvent start && start.getTag().isPresent()) {
            throw malformed();
        }
        return event;
    }

    private static ScalarEvent scalar(Event event) {
        if (!(event instanceof ScalarEvent value)) {
            throw malformed();
        }
        return value;
    }

    private static IllegalArgumentException malformed() {
        return new IllegalArgumentException("用户配置格式无效");
    }

    /**
     * 只写入已校验的固定键、枚举文本和正整数，不拼接任意输入
     */
    static byte[] write(Map<String, String> values) {
        StringBuilder yaml = new StringBuilder("version: 1\n");
        String previous = "";
        for (Map.Entry<String, String> entry : new TreeMap<>(values).entrySet()) {
            String key = entry.getKey();
            int split = key.indexOf('.');
            String group = key.substring(0, split);
            if (!group.equals(previous)) {
                yaml.append(group).append(":\n");
                previous = group;
            }
            yaml.append("  ").append(key.substring(split + 1)).append(": ").append(entry.getValue()).append('\n');
        }
        return yaml.toString().getBytes(UTF_8);
    }
}
