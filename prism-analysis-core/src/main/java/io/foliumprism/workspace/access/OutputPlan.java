package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.access.WorkspaceRegistry.Binding;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.enums.OutputNaming;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 宿主在准入前仅确定产物位置。物理目录隔离由准入后的工作区预检负责，
 * 预检不创建目录，也不授予后续写入权限
 */
public final class OutputPlan {

    /**
     * 绝对目录路径按 UTF-16 代码单元计数，保留传统 Windows 目录创建所需余量
     */
    private static final int MAX_DIRECTORY_CHARS = 247;
    private static final int MAX_COMPONENT_BYTES = 255;
    private static final Pattern ALIAS = Pattern.compile("[\\p{L}\\p{Nd}][\\p{L}\\p{Nd}._-]{0,47}");
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]) *(?:\\..*)?");
    private static final Pattern ILLEGAL = Pattern.compile("[\\x00-\\x1F<>:\"/\\\\|?*]|~[0-9]+(?:\\.|$)");
    private static final DateTimeFormatter START_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss", Locale.ROOT);
    private static final int FULL_LENGTH = 25;
    private static final List<Integer> LENGTHS = List.of(10, 12, 16, 20, FULL_LENGTH);

    private final OutputNaming naming;
    private final Path state;
    private final Path scratch;
    private final Path destination;
    private final boolean explicit;

    private OutputPlan(Path state, Path scratch, Path destination, boolean explicit, OutputNaming naming) {
        this.naming = naming;
        this.state = state;
        this.scratch = scratch;
        this.destination = destination;
        this.explicit = explicit;
    }

    /**
     * 固定分析产物的路径选择，不访问文件系统
     *
     * @param base 本次调用固定的绝对基准目录
     * @param home 宿主定位的当前账号主目录绝对路径，指定产物位置后忽略
     * @param state 宿主选定的私有状态根绝对路径
     * @param scratch 宿主选定的私有暂存根绝对路径
     * @param out 指定的最终包目录，绝对路径或相对基准目录的路径，省略时传 {@code null}
     * @return 只供当前宿主预检的路径计划
     * @throws WorkspaceException 路径不合法
     */
    public static OutputPlan create(Path base, Path home, Path state, Path scratch, Path out) throws WorkspaceException {
        return create(base, home, state, scratch, out, OutputNaming.READABLE);
    }

    /**
     * 指定宿主默认目录命名方式，显式目的地始终原样优先
     *
     * @param base 本次调用固定的绝对基准目录
     * @param home 账号主目录绝对路径，显式目的地时忽略
     * @param state 私有状态根绝对路径
     * @param scratch 私有暂存根绝对路径
     * @param out 指定目的地，省略时传 {@code null}
     * @param naming 宿主合并配置后选定的命名方式
     * @return 尚未执行物理预检的计划
     * @throws WorkspaceException 命名方式缺失或路径不合法
     * @see #create(Path, Path, Path, Path, Path)
     */
    public static OutputPlan create(Path base, Path home, Path state, Path scratch, Path out, OutputNaming naming)
            throws WorkspaceException {
        if (naming == null) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        Path destination = out == null ? absolute(base, home).resolve(".foliumprism/outputs")
                : WorkspaceRequest.resolvePath(base, out);
        checkPath(destination);
        return new OutputPlan(absolute(base, state), absolute(base, scratch), destination, out != null, naming);
    }

    /**
     * 限制跨平台路径长度，显式位置也不得使用设备名、短文件别名或歧义末尾
     */
    private static void checkPath(Path path) throws WorkspaceException {
        if (path.toString().length() > MAX_DIRECTORY_CHARS) {
            throw new WorkspaceException(INVALID_PATH);
        }
        for (Path part : path) {
            String name = part.toString();
            if (name.isBlank() || name.endsWith(".") || name.endsWith(" ") || RESERVED.matcher(name).matches()
                    || ILLEGAL.matcher(name).find() || name.getBytes(UTF_8).length > MAX_COMPONENT_BYTES) {
                throw new WorkspaceException(INVALID_PATH);
            }
        }
    }

    static boolean validAlias(String name) {
        return name != null && ALIAS.matcher(name).matches() && !name.endsWith(".")
                && !RESERVED.matcher(name).matches() && !DisclosurePolicy.sensitive(name);
    }

    private static boolean validId(UUID id) {
        return id != null && id.version() == 4 && id.variant() == 2;
    }

    OutputPlan withNaming(OutputNaming selected) {
        return explicit || selected == naming ? this : new OutputPlan(state, scratch, destination, false, selected);
    }

    Path stateRoot() {
        return state;
    }

    private static Path absolute(Path base, Path path) throws WorkspaceException {
        if (path == null || !path.isAbsolute()) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        return WorkspaceRequest.resolvePath(base, path);
    }

    /**
     * 显式目的地的父目录和默认位置的账号主目录必须存在，默认位置其下的私有目录可暂缺
     * 待建部分须复核最近现存父目录的身份、创建子目录的权限和名称空缺，安装前仍须单独鉴权
     */
    void preflight(SecureFileAccess files, List<Root> inputs) throws WorkspaceException {
        checkedLocations(files, inputs);
    }

    private List<Location> checkedLocations(SecureFileAccess files, List<Root> inputs) throws WorkspaceException {
        checkInputs(inputs.stream().map(root -> root.request().path).toList());
        requireSeparate(state, scratch);
        requireSeparate(destination, state);
        requireSeparate(destination, scratch);
        List<Location> locations = new ArrayList<>();
        for (Root input : inputs) {
            locations.add(new Location(input, null));
        }

        locations.add(locate(files, existingParent(files, state), state, false, locations));
        locations.add(locate(files, existingParent(files, scratch), scratch, false, locations));
        Path parent = explicit ? destination.getParent() : destination.getParent().getParent();
        Root anchor = WorkspaceAccess.root(files, parent, false);
        locations.add(locate(files, anchor, destination, explicit, locations));
        for (Location location : locations) {
            location.revalidate(files);
        }
        return locations;
    }

    /**
     * 仅在已授权的会话内独占预留两级名称，现存各层均须有可信登记及匹配的物理身份链
     * 这里不创建目录，安装时仍须重新鉴权、复核并独占创建，再回填实际目录身份
     */
    Path reserve(SecureFileAccess files, Binding binding, UUID runId, LocalDateTime started, String alias)
            throws WorkspaceException {
        checkRun(binding.description().workspaceId(), runId, started);
        List<Location> locations = checkedLocations(files, binding.outputInputs(state));
        Location base = locations.removeLast();
        // 每次竞争至少占用一个新候选，两级各有有限个可用长度
        for (int attempt = 0; attempt <= 2 * LENGTHS.size(); attempt++) {
            String label = !explicit && naming == OutputNaming.READABLE ? binding.outputAlias(alias) : null;
            Map<Path, Owner> pending = new HashMap<>();
            List<Location> observed = new ArrayList<>(locations);
            observed.add(base);
            Path result = resolve(binding.description().workspaceId(), runId, started, label, (path, owner) -> {
                Location current = base;
                if (!explicit && base.missing() == null) {
                    current = locate(files, base.anchor(), path, false, locations);
                    observed.add(current);
                }
                current.revalidate(files);
                Owner existing = binding.observedOutput(path, owner,
                        current.missing() == null ? current.anchor().chain() : null);
                if (existing == null) {
                    pending.put(WorkspaceAccess.folded(path), owner);
                }
                return existing;
            });
            for (Location location : observed) {
                location.revalidate(files);
            }
            if (binding.commitOutputs(label, pending)) {
                return result;
            }
        }
        throw new WorkspaceException(CHANGED);
    }

    /**
     * 在打开任何可能位于源码树内的目录之前先拒绝词法交叠，未创建的名称也需排除别名
     */
    private static void requireSeparate(Path left, Path right) throws WorkspaceException {
        Path first = WorkspaceAccess.folded(left);
        Path second = WorkspaceAccess.folded(right);
        if (first.startsWith(second) || second.startsWith(first)) {
            throw new WorkspaceException(OVERLAPPING_ROOTS);
        }
    }

    void checkInputs(List<Path> inputs) throws WorkspaceException {
        for (Path input : inputs) {
            requireSeparate(input, state);
            requireSeparate(input, scratch);
            requireSeparate(input, destination);
        }
    }

    /**
     * 状态和暂存目录可能尚未创建。仅向上寻找可核验的锚点，
     * 下级缺失必须再由锚点下的查询确认，不能把无权访问当作缺失
     */
    private static Root existingParent(SecureFileAccess files, Path target) throws WorkspaceException {
        Path parent = target.getParent();
        while (true) {
            try {
                return WorkspaceAccess.root(files, parent, false);
            } catch (WorkspaceException failure) {
                if (failure.reason() != INACCESSIBLE || parent.getNameCount() <= 1) {
                    throw failure;
                }
                parent = parent.getParent();
            }
        }
    }

    /**
     * 每次只探测一个分量，进入已有目录前核对身份并拒绝别名回源
     */
    private static Location locate(SecureFileAccess files, Root anchor, Path target, boolean mustBeNew,
                                   List<Location> previous) throws WorkspaceException {
        while (!anchor.request().path.equals(target)) {
            Path relative = anchor.request().path.relativize(target);
            for (Location other : previous) {
                other.checkDescendant(anchor, relative);
            }
            Path name = relative.getName(0);
            Entry child = files.lookup(new Lookup(anchor.request().path, anchor.chain().getLast(), name));
            if (child == null) {
                Root parent = new Root(anchor.request().forCreation(), anchor.chain());
                parent.revalidate(files);
                return new Location(parent, relative);
            }
            if (relative.getNameCount() == 1 && previous.stream()
                    .anyMatch(other -> other.anchor.chain().contains(child.identity()))) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            if (mustBeNew) {
                throw new WorkspaceException(OUTPUT_EXISTS);
            }
            if (!child.directory()) {
                throw new WorkspaceException(NOT_REGULAR);
            }
            Root next = WorkspaceAccess.root(files, anchor.request().path.resolve(name), true);
            if (!next.chain().getLast().equals(child.identity())
                    || !next.chain().subList(0, next.chain().size() - 1).equals(anchor.chain())) {
                throw new WorkspaceException(CHANGED);
            }
            anchor.revalidate(files);
            anchor = next;
        }
        return new Location(anchor, null);
    }

    /**
     * 有实体的最长前缀和其下尚未创建的后缀，后缀为空表示目录已经存在
     */
    private record Location(Root anchor, Path missing) {

        void checkDescendant(Root parent, Path relative) throws WorkspaceException {
            if (missing == null && parent.chain().contains(anchor.chain().getLast())) {
                throw new WorkspaceException(OVERLAPPING_ROOTS);
            }
            if (missing != null && parent.chain().getLast().equals(anchor.chain().getLast())) {
                requireSeparate(relative, missing);
            }
        }

        void revalidate(SecureFileAccess files) throws WorkspaceException {
            if (missing != null && files.lookup(new Lookup(anchor.request().path, anchor.chain().getLast(),
                    missing.getName(0))) != null) {
                throw new WorkspaceException(CHANGED);
            }
            anchor.revalidate(files);
        }
    }

    /**
     * 完整归属，工作区层的运行号为空
     */
    record Owner(UUID workspaceId, UUID runId) {

        UUID directoryId() {
            return runId == null ? workspaceId : runId;
        }

        /**
         * 只有同层目录、合法完整标识及相同尾码才可能产生短码碰撞
         */
        boolean collidesWith(Owner existing, String suffix) {
            if ((runId == null) != (existing.runId == null)
                    || runId != null && !workspaceId.equals(existing.workspaceId)) {
                return false;
            }
            UUID id = existing.directoryId();
            return validId(id) && encode(id).endsWith(suffix);
        }
    }

    /**
     * 由受信宿主独占申请候选名称，成功返回空，冲突只返回已核实的原归属
     * 链接、未知归属或身份变化须直接拒绝，不能按普通短标识冲突处理
     */
    @FunctionalInterface
    interface Reservation {

        Owner claim(Path path, Owner owner) throws WorkspaceException;
    }

    private void checkRun(UUID workspaceId, UUID runId, LocalDateTime started) throws WorkspaceException {
        if (!validId(workspaceId) || !validId(runId)) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        if (!explicit && naming == OutputNaming.READABLE
                && (started == null || started.getYear() < 1 || started.getYear() > 9999)) {
            throw new WorkspaceException(INVALID_INPUT);
        }
    }

    /**
     * 由分析开始时固定的本地时间定位目录，不从当前时钟或仓库路径推导名称
     */
    Path resolve(UUID workspaceId, UUID runId, LocalDateTime started, String alias, Reservation reservation)
            throws WorkspaceException {
        checkRun(workspaceId, runId, started);
        Owner run = new Owner(workspaceId, runId);
        if (explicit) {
            if (reservation.claim(destination, run) != null) {
                throw new WorkspaceException(OUTPUT_EXISTS);
            }
            return destination;
        }
        if (naming == OutputNaming.READABLE && !validAlias(alias)) {
            throw new WorkspaceException(INVALID_INPUT);
        }
        Path parent = choose(destination, alias, new Owner(workspaceId, null), reservation);
        return choose(parent, naming == OutputNaming.UUID ? null : START_TIME.format(started), run, reservation);
    }

    /**
     * 各层分别从最短长度开始独占申请，既有目录只能按完整工作区身份复用
     * 同一运行被重复申请直接拒绝，只有不同身份且短码确实相同才进入下一档
     */
    private Path choose(Path parent, String prefix, Owner owner, Reservation reservation) throws WorkspaceException {
        UUID id = owner.directoryId();
        String full = naming == OutputNaming.UUID ? id.toString() : encode(id);
        for (int length : LENGTHS) {
            String suffix = naming == OutputNaming.UUID ? full : full.substring(FULL_LENGTH - length);
            Path candidate = parent.resolve(naming == OutputNaming.UUID ? suffix : prefix + "_" + suffix);
            checkPath(candidate);
            Owner existing = reservation.claim(candidate, owner);
            if (existing == null || owner.runId() == null && owner.equals(existing)) {
                return candidate;
            }
            if (owner.equals(existing)) {
                throw new WorkspaceException(OUTPUT_EXISTS);
            }
            if (naming == OutputNaming.UUID || !owner.collidesWith(existing, suffix)) {
                throw new WorkspaceException(CHANGED);
            }
        }
        throw new WorkspaceException(OUTPUT_EXISTS);
    }

    /**
     * 按网络字节序拼接两段，显式指定无符号正数，保留编码前导零
     */
    private static String encode(UUID id) {
        byte[] bytes = ByteBuffer.allocate(2 * Long.BYTES)
                .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        String value = new BigInteger(1, bytes).toString(36);
        return "0".repeat(FULL_LENGTH - value.length()) + value;
    }
}
