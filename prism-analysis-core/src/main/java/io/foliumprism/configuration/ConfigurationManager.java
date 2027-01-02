package io.foliumprism.configuration;

import io.foliumprism.workspace.platform.macos.DarwinSettingsFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 在同一受信主体的会话内管理用户与工作区配置
 *
 * <p>全局层只访问授权主目录中的 {@code .foliumprism/config.yaml}，工作区覆盖按登记标识
 * 保存在本实例内。本次参数仅参与查询和验证。调用方必须核实工作区归属并共享同一实例
 */
public final class ConfigurationManager {

    private final Path home;
    private final Consumer<Settings> validator;
    private final Map<UUID, Map<String, String>> overrides = new HashMap<>();

    /**
     * 绑定宿主提供的物理主目录和上限检查，不从仓库、当前目录或配置内容获取路径
     *
     * @param authorizedHome 经宿主授权且位于目标仓库外的绝对主目录
     * @param validator 无副作用的宿主检查，拒绝时抛出异常
     */
    public ConfigurationManager(Path authorizedHome, Consumer<Settings> validator) {
        if (!authorizedHome.isAbsolute() || !authorizedHome.equals(authorizedHome.normalize())
                || authorizedHome.getParent() == null) {
            throw new IllegalArgumentException("主目录必须为规范的绝对路径");
        }
        home = authorizedHome;
        this.validator = Objects.requireNonNull(validator);
    }

    /**
     * 逐项列出已设置的值和实际来源
     *
     * @param workspace 已授权的工作区标识，空值表示不使用工作区覆盖
     * @param runtime 本次参数
     * @return 通过宿主检查的合并结果
     * @throws IOException 配置无法安全读取
     */
    public synchronized Settings list(UUID workspace, Map<String, String> runtime) throws IOException {
        byte[] content = DarwinSettingsFile.access(home, SettingsYaml.MAX_BYTES, null);
        return checked(global(content), overrides.getOrDefault(workspace, Map.of()), runtime);
    }

    /**
     * 按已知键读取生效值
     *
     * @param workspace 工作区标识，空值表示不使用工作区覆盖
     * @param runtime 本次参数
     * @param key 配置键
     * @return 各层均未设置时为空
     * @throws IOException 配置无法安全读取
     */
    public Optional<String> get(UUID workspace, Map<String, String> runtime, String key) throws IOException {
        Settings.requireKey(key);
        return Optional.ofNullable(list(workspace, runtime).values().get(key));
    }

    /**
     * 校验三层配置，不写入任何值
     *
     * @param workspace 工作区标识，空值表示不使用工作区覆盖
     * @param runtime 本次参数
     * @throws IOException 配置无法安全读取
     * @throws IllegalArgumentException 配置内容无效
     */
    public void validate(UUID workspace, Map<String, String> runtime) throws IOException {
        list(workspace, runtime);
    }

    /**
     * 通过宿主检查后更新指定层的一项
     *
     * @param workspace 工作区标识，空值表示更新全局层
     * @param key 配置键
     * @param value 未规范化的值
     * @throws IOException 无法安全读写配置
     */
    public void set(UUID workspace, String key, String value) throws IOException {
        change(workspace, key, Settings.normalize(key, value));
    }

    /**
     * 只删除指定层的值，使该项重新继承下一层或使用内置默认值
     *
     * @param workspace 工作区标识，空值表示更新全局层
     * @param key 配置键
     * @throws IOException 无法安全读写配置
     */
    public void unset(UUID workspace, String key) throws IOException {
        Settings.requireKey(key);
        change(workspace, key, null);
    }

    private synchronized void change(UUID workspace, String key, String value) throws IOException {
        if (workspace == null) {
            DarwinSettingsFile.access(home, SettingsYaml.MAX_BYTES, content -> {
                Map<String, String> global = new HashMap<>(global(content));
                boolean changed = apply(global, key, value);
                checked(global, Map.of(), Map.of());
                return changed ? SettingsYaml.write(global) : null;
            });
            return;
        }
        Map<String, String> layer = new HashMap<>(overrides.getOrDefault(workspace, Map.of()));
        apply(layer, key, value);
        checked(global(DarwinSettingsFile.access(home, SettingsYaml.MAX_BYTES, null)), layer, Map.of());
        if (layer.isEmpty()) {
            overrides.remove(workspace);
        } else {
            overrides.put(workspace, Map.copyOf(layer));
        }
    }

    private static boolean apply(Map<String, String> layer, String key, String value) {
        return value == null ? layer.remove(key) != null : !value.equals(layer.put(key, value));
    }

    private static Map<String, String> global(byte[] content) {
        return content == null ? Map.of() : Settings.parse(content).values();
    }

    private Settings checked(Map<String, String> global, Map<String, String> workspace, Map<String, String> runtime) {
        // 逐层复核，禁止用高优先级选项遮盖已失效的宿主限制
        Settings settings = Settings.merge(global, Map.of(), Map.of());
        validator.accept(settings);
        if (!workspace.isEmpty()) {
            settings = Settings.merge(global, workspace, Map.of());
            validator.accept(settings);
        }
        if (!runtime.isEmpty()) {
            settings = Settings.merge(global, workspace, runtime);
            validator.accept(settings);
        }
        return settings;
    }
}
