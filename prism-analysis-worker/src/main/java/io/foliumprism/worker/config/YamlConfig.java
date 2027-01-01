package io.foliumprism.worker.config;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.nodes.Tag;
import org.snakeyaml.engine.v2.resolver.ScalarResolver;
import org.snakeyaml.engine.v2.schema.CoreSchema;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * 在 YAML 事件流中检查单文档目标配置，仅读取映射中的直接声明
 * 不构造配置对象，不展开别名，不按出现顺序覆盖同名声明
 */
final class YamlConfig {

    private static final ScalarResolver RESOLVER = new CoreSchema().getScalarResolver();
    private static final LoadSettings SETTINGS = LoadSettings.builder()
            .setUseMarks(true)
            .setMaxAliasesForCollections(0)
            .setAllowDuplicateKeys(false)
            .setAllowNonScalarKeys(false)
            .build();

    private final ConfigSource source;
    private final Iterator<Event> events;
    private int codePoint;
    private int utf16;

    private YamlConfig(ConfigSource source) {
        this.source = source;
        events = new Parse(SETTINGS).parseString(source.text()).iterator();
    }

    static void parse(ConfigSource source) {
        try {
            new YamlConfig(source).document();
        } catch (YamlEngineException error) {
            throw source.reject("INVALID");
        }
    }

    private void document() {
        next(); // 流开始
        if (next().getEventId() == Event.ID.StreamEnd) {
            return;
        }
        Event root = next();
        if (root.getEventId() != Event.ID.MappingStart) {
            throw source.reject("UNSUPPORTED");
        }
        collection((CollectionStartEvent) root, "", 1, -1);
        next(); // 当前文档结束
        if (next().getEventId() != Event.ID.StreamEnd) {
            throw source.reject("OVERLAY");
        }
    }

    private Event next() {
        source.check();
        Event event;
        try {
            event = events.next();
        } catch (IllegalArgumentException error) {
            // 非法 Unicode 转义可能直接由数字或码点转换抛出
            throw source.reject("INVALID");
        }
        if (event instanceof NodeEvent node && node.getAnchor().isPresent()
                || event.getEventId() == Event.ID.Alias
                || event instanceof ScalarEvent scalar && scalar.getTag().isPresent()
                || event instanceof CollectionStartEvent start && start.getTag().isPresent()) {
            throw source.reject("UNSAFE");
        }
        return event;
    }

    /**
     * 每层映射独立查重，序列内部不参与服务定位，但仍检查全部安全和资源限制
     */
    private void collection(CollectionStartEvent start, String prefix, int depth, int inlineLine) {
        source.depth(depth);
        if (start.isFlow() && inlineLine < 0) {
            inlineLine = start.getStartMark().orElseThrow().getLine();
        }
        if (start.getEventId() == Event.ID.SequenceStart) {
            for (Event item = next(); item.getEventId() != Event.ID.SequenceEnd; item = next()) {
                value(item, null, depth, inlineLine);
            }
            return;
        }
        Set<String> keys = new HashSet<>();
        for (Event event = next(); event.getEventId() != Event.ID.MappingEnd; event = next()) {
            if (!(event instanceof ScalarEvent key)) {
                throw source.reject("UNSUPPORTED");
            }
            String name = key.getValue();
            source.key(name);
            if ("<<".equals(name)) {
                throw source.reject("UNSAFE");
            }
            literal(key);
            String path = prefix == null ? null : prefix + name;
            if (path != null && ConfigSource.isOverlay(path)) {
                throw source.reject("OVERLAY");
            }
            if (ConfigSource.NAME.equals(path)) {
                declaration(key, next(), inlineLine);
            } else {
                if (!keys.add(name)) {
                    throw source.reject("DUPLICATE");
                }
                value(next(), path, depth, inlineLine);
            }
        }
    }

    private void value(Event event, String path, int depth, int inlineLine) {
        if (event instanceof ScalarEvent scalar) {
            source.scalar(scalar.getValue());
        } else {
            // 仅延续有意义的前缀，避免为无关深层配置重复拼接长键
            String prefix = "spring".equals(path) || "spring.application".equals(path)
                    || "spring.config".equals(path) ? path + "." : null;
            collection((CollectionStartEvent) event, prefix, depth + 1, inlineLine);
        }
    }

    private void declaration(ScalarEvent key, Event event, int inlineLine) {
        if (!(event instanceof ScalarEvent value)) {
            throw source.reject("UNSUPPORTED");
        }
        source.scalar(value.getValue());
        literal(value);
        if (value.isPlain() && !value.getValue().isEmpty()
                && !Tag.STR.equals(RESOLVER.resolve(value.getValue(), true))) {
            throw source.reject("UNSUPPORTED");
        }
        Mark begin = key.getStartMark().orElseThrow();
        Mark end = value.getEndMark().orElseThrow();
        if (begin.getLine() != end.getLine() || inlineLine >= 0 && inlineLine != begin.getLine()) {
            throw source.reject("UNSUPPORTED");
        }
        int start = offset(begin);
        if (value.isPlain() && value.getValue().isEmpty()) {
            // 省略冒号时，空值的事件位置可能落在注释或空白之后，证据只保留键本身
            int keyEnd = offset(key.getEndMark().orElseThrow());
            int next = keyEnd;
            String text = source.text();
            while (next < text.length() && (text.charAt(next) == ' ' || text.charAt(next) == '\t')) {
                next++;
            }
            if (next == text.length() || text.charAt(next) != ':') {
                end = key.getEndMark().orElseThrow();
            }
        }
        source.value(value.getValue(), start, offset(end));
    }

    /**
     * 单行字面量只允许原文与解码值之间相差一对引号，拒绝转义、折叠和拼接
     */
    private void literal(ScalarEvent scalar) {
        Mark begin = scalar.getStartMark().orElseThrow();
        Mark end = scalar.getEndMark().orElseThrow();
        String value = scalar.getValue();
        int quotes = scalar.isPlain() ? 0 : 2;
        if (begin.getLine() != end.getLine() || scalar.isFolded() || scalar.isLiteral()
                || end.getIndex() - begin.getIndex() != value.codePointCount(0, value.length()) + quotes) {
            throw source.reject("UNSUPPORTED");
        }
    }

    /**
     * 标记按码点计数，按事件顺序向前换算为原文 UTF-16 码元，保留 BOM 和 CRLF
     */
    private int offset(Mark mark) {
        utf16 = source.text().offsetByCodePoints(utf16, mark.getIndex() - codePoint);
        codePoint = mark.getIndex();
        return utf16;
    }
}
