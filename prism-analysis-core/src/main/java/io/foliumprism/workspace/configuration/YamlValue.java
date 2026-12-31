package io.foliumprism.workspace.configuration;

import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.NodeTuple;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import org.snakeyaml.engine.v2.nodes.SequenceNode;
import org.snakeyaml.engine.v2.nodes.Tag;
import org.snakeyaml.engine.v2.schema.CoreSchema;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 只读取 YAML 节点，不调用配置指定的构造器，不对外传递节点、原文或解析器异常
 */
record YamlValue(Node node, String field) {

    private static final int MAX_DEPTH = 16;
    private static final int MAX_KEYS = 2048;
    private static final int MAX_SCALAR_BYTES = 8 * 1024;

    private static final LoadSettings SETTINGS = LoadSettings.builder()
            .setSchema(new CoreSchema())
            .setUseMarks(true)
            .setMaxAliasesForCollections(0)
            .setAllowNonScalarKeys(false)
            .build();

    static YamlValue read(ByteBuffer bytes) throws WorkspaceException {
        if (bytes.remaining() > ResourceLimit.WORKSPACE_BYTES.maximum()) {
            throw new WorkspaceException(LIMIT_EXCEEDED, "workspace", 0, 0);
        }
        try {
            String document = UTF_8.newDecoder().decode(bytes.asReadOnlyBuffer()).toString();
            checkEvents(document);
            Node value = new Compose(SETTINGS).composeString(document)
                    .orElseThrow(() -> new WorkspaceException(INVALID_INPUT, "workspace", 0, 0));
            return new YamlValue(value, "workspace");
        } catch (MarkedYamlEngineException error) {
            throw failure(INVALID_INPUT, "workspace", error.getProblemMark());
        } catch (YamlEngineException | CharacterCodingException | NumberFormatException error) {
            // 超出整数范围的 Unicode 转义会被解析器直接作为数字格式异常抛出
            throw new WorkspaceException(INVALID_INPUT, "workspace", 0, 0);
        }
    }

    /**
     * 先在事件流中约束深度和规模，再从同一份不可变文本组合节点
     * 每层映射按键、值交替计数，序列用负数标记，不把序列元素计作键
     */
    private static void checkEvents(String document) throws WorkspaceException {
        int[] children = new int[MAX_DEPTH];
        int keys = 0;
        int depth = 0;
        for (Event event : new Parse(SETTINGS).parseString(document)) {
            if (event.getEventId() == Event.ID.SequenceEnd || event.getEventId() == Event.ID.MappingEnd) {
                depth--;
                continue;
            }
            if (!(event instanceof NodeEvent value)) {
                continue;
            }
            if (value.getAnchor().isPresent() || value.getEventId() == Event.ID.Alias
                    || value instanceof ScalarEvent scalar && scalar.getTag().isPresent()
                    || value instanceof CollectionStartEvent start && start.getTag().isPresent()) {
                throw failure(INVALID_INPUT, "workspace", value.getStartMark());
            }
            if (depth > 0 && children[depth - 1] >= 0 && children[depth - 1]++ % 2 == 0) {
                // 在组合器展开合并键之前拒绝该语法
                if (!(value instanceof ScalarEvent key) || key.getValue().equals("<<")) {
                    throw failure(INVALID_INPUT, "workspace", value.getStartMark());
                }
                keys++;
                if (keys > MAX_KEYS) {
                    throw failure(LIMIT_EXCEEDED, "workspace", value.getStartMark());
                }
            }
            if (value instanceof CollectionStartEvent) {
                if (depth == MAX_DEPTH) {
                    throw failure(LIMIT_EXCEEDED, "workspace", value.getStartMark());
                }
                children[depth++] = value.getEventId() == Event.ID.MappingStart ? 0 : -1;
            } else if (value instanceof ScalarEvent scalar && scalar.getValue().getBytes(UTF_8).length > MAX_SCALAR_BYTES) {
                throw failure(LIMIT_EXCEEDED, "workspace", value.getStartMark());
            }
        }
    }

    Map<String, YamlValue> fields(String... names) throws WorkspaceException {
        if (!(node instanceof MappingNode mapping)) {
            throw invalid();
        }
        Map<String, YamlValue> result = new HashMap<>();
        List<String> allowed = List.of(names);
        for (NodeTuple entry : mapping.getValue()) {
            String name = new YamlValue(entry.getKeyNode(), field).text();
            if (!allowed.contains(name)) {
                throw failure(INVALID_INPUT, field, entry.getKeyNode().getStartMark());
            }
            String path = child(name);
            if (result.putIfAbsent(name, new YamlValue(entry.getValueNode(), path)) != null) {
                throw failure(INVALID_INPUT, path, entry.getKeyNode().getStartMark());
            }
        }
        for (String name : allowed) {
            if (!result.containsKey(name) && !name.equals("bindings")) {
                throw failure(INVALID_INPUT, child(name), node.getStartMark());
            }
        }
        return result;
    }

    private String child(String name) {
        return field.equals("workspace") ? name : field + "." + name;
    }

    List<YamlValue> items() throws WorkspaceException {
        if (!(node instanceof SequenceNode list)) {
            throw invalid();
        }
        List<YamlValue> items = new ArrayList<>();
        for (Node item : list.getValue()) {
            items.add(new YamlValue(item, field + "[" + items.size() + "]"));
        }
        return items;
    }

    String text() throws WorkspaceException {
        if (!(node instanceof ScalarNode scalar) || !Tag.STR.equals(node.getTag()) || scalar.getValue().isBlank()
                || scalar.getValue().codePoints().anyMatch(Character::isISOControl)
                || !UTF_8.newEncoder().canEncode(scalar.getValue())) {
            throw invalid();
        }
        return scalar.getValue();
    }

    String key() throws WorkspaceException {
        String value = text();
        if (!WorkspaceRequest.KEY.matcher(value).matches()) {
            throw invalid();
        }
        return value;
    }

    void requireVersionOne() throws WorkspaceException {
        if (!(node instanceof ScalarNode scalar) || !Tag.INT.equals(node.getTag()) || !"1".equals(scalar.getValue())) {
            throw invalid();
        }
    }

    WorkspaceException limitExceeded() {
        return failure(LIMIT_EXCEEDED, field, node.getStartMark());
    }

    WorkspaceException invalid() {
        return failure(INVALID_INPUT, field, node.getStartMark());
    }

    private static WorkspaceException failure(WorkspaceRejectionReason reason, String field, Optional<Mark> mark) {
        return new WorkspaceException(reason, field,
                mark.map(position -> position.getLine() + 1).orElse(0),
                mark.map(position -> position.getColumn() + 1).orElse(0));
    }
}
