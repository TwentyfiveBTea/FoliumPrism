package io.foliumprism.model;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 同名服务按仓库和稳定键区分，缺少已知名称时不猜测目录名
 */
public record Service(String repositoryId, String serviceKey, List<String> moduleIds,
                      List<String> names, String environment) implements Fact {

    static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,8191}");

    /**
     * 外置人工绑定和语义记录共用同一套可公开名称约束，不折叠大小写
     */
    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    public Service {
        moduleIds = CanonicalJson.sortedUnique(moduleIds);
        names = CanonicalJson.sortedUnique(names);
        if (moduleIds.isEmpty() || !NAME.matcher(serviceKey).matches() || !NAME.matcher(environment).matches()
                || !names.stream().allMatch(Service::validName)) {
            throw new IllegalArgumentException("服务归属或逻辑名称无效");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.SERVICE;
    }

    @Override
    public List<?> key() {
        return List.of(repositoryId, serviceKey);
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("repository_id", repositoryId, "service_key", serviceKey, "module_ids", moduleIds,
                "names", names, "environment", environment);
    }
}
