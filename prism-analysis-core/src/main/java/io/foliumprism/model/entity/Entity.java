package io.foliumprism.model.entity;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.Fact;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.entity.enums.MethodMode;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static io.foliumprism.model.entity.enums.EntityKind.*;

/**
 * 由声明及其注解和展开项序号标识的框架实体。工厂只接收获准的名称和路径片段
 * 映射保留公共路径与方法路径的输入顺序，结构化条件独立引用其证据
 */
public final class Entity implements Fact {

    /**
     * 服务引用受限或无法还原时的占位，不作为实际服务名称
     */
    public static final String UNKNOWN_REFERENCE = "${***}";

    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_$.-]+");
    private static final Pattern VARIABLE = Pattern.compile("\\{[\\p{L}\\p{N}_.-]+}");
    private static final Pattern LITERAL = Pattern.compile("[\\p{L}\\p{N}_.~%-]*");
    private static final Pattern INVALID_ESCAPE = Pattern.compile("%(?![a-fA-F0-9]{2})");

    private final EntityKind kind;
    private final String ownerId;
    private final List<Integer> slot;
    private final Map<String, String> attributes;
    private final List<String> configIds;
    private final AddressKind addressKind;
    private final Mapping mapping;

    /**
     * 请求与端点共享同一套映射形状，客户端和控制器本身不产生方法约束
     */
    private record Mapping(HttpMethods methods, List<String> pathParts, List<Condition> conditions) {

        private Mapping {
            Objects.requireNonNull(methods);
            pathParts = pathParts.stream().map(Entity::path).toList();
            conditions = List.copyOf(conditions);
        }
    }

    private Entity(EntityKind kind, String ownerId, List<Integer> slot, Map<String, String> attributes,
                   List<String> configIds, AddressKind addressKind, Mapping mapping) {
        if (ownerId.isBlank() || slot.size() != 2 || slot.getFirst() < 0 || slot.getLast() < 0) {
            throw new IllegalArgumentException("框架声明归属或映射槽位无效");
        }
        this.kind = kind;
        this.ownerId = ownerId;
        this.slot = List.copyOf(slot);
        this.attributes = attributes;
        this.configIds = CanonicalJson.sortedUnique(configIds);
        this.addressKind = addressKind;
        this.mapping = mapping;
    }

    /**
     * 依据服务名寻址的客户端，默认逻辑上下文沿用声明身份
     */
    public static Entity client(String ownerId, List<Integer> slot, String nameRef, String prefix,
                                List<String> configIds) {
        return client(ownerId, slot, nameRef, AddressKind.SERVICE, ownerId, prefix, configIds);
    }

    /**
     * 显式直连和地址未知的客户端也仅记录寻址类别，外部地址不作为服务引用
     */
    public static Entity client(String ownerId, List<Integer> slot, String nameRef, AddressKind addressKind,
                                String contextKey, String prefix, List<String> configIds) {
        return new Entity(FEIGN_CLIENT, ownerId, slot, Map.of("name_ref", reference(nameRef),
                "context_key", name(contextKey), "prefix", path(prefix)), configIds,
                Objects.requireNonNull(addressKind), null);
    }

    /**
     * 控制器声明的公共路径独立于组件名
     */
    public static Entity controller(String ownerId, List<Integer> slot, String serviceId, String stereotype,
                                    String prefix) {
        return new Entity(CONTROLLER, ownerId, slot, Map.of("service_id", serviceId,
                "stereotype", name(stereotype), "prefix", path(prefix)), List.of(), null, null);
    }

    /**
     * 客户端方法的单个请求展开项，未知方法和未知条件按原状保留
     */
    public static Entity request(String ownerId, List<Integer> slot, String clientId, String targetRef,
                                 HttpMethods methods, List<String> pathParts, List<Condition> conditions) {
        return new Entity(FEIGN_REQUEST, ownerId, slot,
                Map.of("client_id", clientId, "target_ref", reference(targetRef)), List.of(), null,
                new Mapping(methods, pathParts, conditions));
    }

    /**
     * 处理方法的单个映射展开项，无调用方时也可独立建立
     */
    public static Entity endpoint(String ownerId, List<Integer> slot, String controllerId, String serviceId,
                                  HttpMethods methods, List<String> pathParts, List<Condition> conditions) {
        return new Entity(HTTP_ENDPOINT, ownerId, slot, Map.of("controller_id", controllerId, "service_id", serviceId),
                List.of(), null, new Mapping(methods, pathParts, conditions));
    }

    private static String name(String value) {
        if (!NAME.matcher(value).matches()) {
            throw new IllegalArgumentException("框架名称不能包含地址或表达式");
        }
        return value;
    }

    private static String reference(String value) {
        if (UNKNOWN_REFERENCE.equals(value)) {
            return value;
        }
        if (value.startsWith("${") && value.endsWith("}")) {
            String key = value.substring(2, value.length() - 1);
            int colon = key.indexOf(':');
            String label = colon < 0 ? key : key.substring(0, colon);
            return DisclosurePolicy.sensitive(label) ? UNKNOWN_REFERENCE : "${" + name(label) + "}";
        }
        return name(value);
    }

    private static String path(String part) {
        if (!permittedPath(part)) {
            throw new IllegalArgumentException("路径片段含未获准的内容");
        }
        return part;
    }

    /**
     * 保留内部空段和百分号编码原貌。拒绝网络路径、相对跳转和不在静态子集内的段
     */
    public static boolean permittedPath(String part) {
        if (part.startsWith("//") || INVALID_ESCAPE.matcher(part).find()) {
            return false;
        }
        for (String segment : part.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)
                    || !LITERAL.matcher(segment).matches() && !VARIABLE.matcher(segment).matches()) {
                return false;
            }
        }
        return true;
    }

    public EntityKind kind() {
        return kind;
    }

    public String ownerId() {
        return ownerId;
    }

    public List<Integer> slot() {
        return slot;
    }

    public String controllerId() {
        return attributes.get("controller_id");
    }

    public String stereotype() {
        return attributes.get("stereotype");
    }

    public String targetRef() {
        return attributes.get("target_ref");
    }

    public String nameRef() {
        return attributes.get("name_ref");
    }

    public String contextKey() {
        return attributes.get("context_key");
    }

    public String prefix() {
        return attributes.get("prefix");
    }

    public String clientId() {
        return attributes.get("client_id");
    }

    public String serviceId() {
        return attributes.get("service_id");
    }

    public List<String> configIds() {
        return configIds;
    }

    public AddressKind addressKind() {
        return addressKind;
    }

    public HttpMethods methods() {
        return mapping == null ? null : mapping.methods();
    }

    public List<String> pathParts() {
        return mapping == null ? List.of() : mapping.pathParts();
    }

    public List<Condition> conditions() {
        return mapping == null ? List.of() : mapping.conditions();
    }

    /**
     * 请求或端点的静态映射是否存在未知项，包括不能披露的限制
     */
    public boolean uncertain() {
        return mapping != null && (methods().mode() == MethodMode.UNKNOWN
                || conditions().stream().anyMatch(condition -> !condition.known()));
    }

    /**
     * 按声明顺序组合路径。只在片段接缝增减一个分隔符，未声明路径时取根路径
     *
     * @return 保留原变量名的路径，无映射或任一片段未知时返回 null
     */
    public String fullPath() {
        if (mapping == null || conditions().stream().anyMatch(condition ->
                "PATH".equals(condition.dimension()) && !condition.known())) {
            return null;
        }
        StringBuilder result = new StringBuilder();
        for (String part : pathParts()) {
            if (part.isEmpty()) {
                continue;
            }
            boolean slash = !result.isEmpty() && result.charAt(result.length() - 1) == '/';
            if (!slash && !part.startsWith("/")) {
                result.append('/');
            }
            result.append(part, slash && part.startsWith("/") ? 1 : 0, part.length());
        }
        return result.isEmpty() ? "/" : result.toString();
    }

    /**
     * 比较视图仅忽略完整模板段的变量名，保留内部空段和尾斜杠
     * 没有已知路径时返回空列表，该视图不构成匹配判定
     */
    public List<String> segments() {
        String path = fullPath();
        return path == null ? List.of() : Arrays.stream(path.substring(1).split("/", -1))
                .map(segment -> VARIABLE.matcher(segment).matches() ? "{}" : segment).toList();
    }

    @Override
    public RecordType type() {
        return RecordType.ENTITY;
    }

    @Override
    public List<?> key() {
        return List.of(kind.name(), ownerId, slot);
    }

    @Override
    public Map<String, ?> data() {
        Map<String, Object> fields = new HashMap<>(attributes);
        if (kind == FEIGN_CLIENT) {
            fields.put("address_kind", addressKind.name());
            fields.put("config_ids", configIds);
        }
        if (mapping != null) {
            fields.put("methods", methods().data());
            fields.put("path_parts", Map.of("parts", pathParts(), "segments", segments()));
            fields.put("conditions", conditions().stream().map(Condition::tuple).toList());
        }
        return Map.of("entity_kind", kind.name(), "owner_id", ownerId, "slot", slot, "attributes", Map.copyOf(fields));
    }
}
