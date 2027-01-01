package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.query.QueryControl;
import io.foliumprism.query.ResultStream;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.enums.State;
import io.foliumprism.resolution.enums.Verdict;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 固定版本上的有界双向广度优先追踪。正反向都使用原边的身份、方向和判定
 * 同层先按当前节点分组，再按关系名和图中唯一边标识展开，每条来路分别计费和防环
 */
public final class GraphTrace implements ResultStream {

    private static final long CURSOR_BYTES = 1024;
    private static final long GROUP_BYTES = 160;
    private static final long PREFIX_BYTES = 64;

    private final SemanticGraph graph;
    private final TraceQuery query;
    private final List<RelationKind> kinds;
    private TreeMap<String, List<Path>> layer = new TreeMap<>();
    private TreeMap<String, List<Path>> following = new TreeMap<>();
    private long bytes = CURSOR_BYTES;
    private List<Path> paths = List.of();
    private List<Relation> edges = List.of();
    private List<Decision> decisions = List.of();
    private int kindIndex;
    private int itemIndex;
    private int pathIndex;
    private boolean isolated;

    /**
     * 只保留图中已有标识的引用，不把响应或授权保存到续查进度
     */
    private record Path(String node, Path parent, String via, int depth, State state) {

        Path append(String target, String edgeId, State edgeState) {
            State combined = state == State.CONFLICT || edgeState == State.CONFLICT ? State.CONFLICT
                    : state == State.CANDIDATE || edgeState == State.CANDIDATE ? State.CANDIDATE : State.RESOLVED;
            return new Path(target, this, edgeId, depth + 1, combined);
        }

        boolean contains(String target) {
            for (Path path = this; path != null; path = path.parent) {
                if (path.node.equals(target)) {
                    return true;
                }
            }
            return false;
        }

        List<String> ids() {
            String[] ids = new String[depth];
            for (Path path = this; path.parent != null; path = path.parent) {
                ids[path.depth - 1] = path.via;
            }
            return List.of(ids);
        }
    }

    /**
     * 绑定已核验的语义图及单入口查询，首次取数时检查可见性
     */
    public GraphTrace(SemanticGraph graph, TraceQuery query) {
        this.graph = graph;
        this.query = query;
        kinds = Arrays.stream(RelationKind.values())
                .filter(kind -> query.relations().isEmpty() || query.relations().contains(kind))
                .sorted(Comparator.comparing(RelationKind::name)).toList();
        if (graph.get(query.id()) != null) {
            enqueue(layer, new Path(query.id(), null, null, 0, State.RESOLVED));
        }
    }

    /**
     * 每次交付一条路径末端的关系或断点。关系状态取自原判定，路径状态保留沿途冲突或候选
     * 未解断点不占深度。入口无邻边只在未指定筛选且该方向确实为空时报告
     */
    @Override
    public Map<String, Object> next(QueryControl control) {
        control.check();
        TraceProjection projection = new TraceProjection(graph, control);
        while (advance(control)) {
            if (itemIndex >= edges.size()) {
                control.check();
                Decision decision = decisions.get(itemIndex - edges.size());
                if (!isBreak(decision)) {
                    itemIndex++;
                    continue;
                }
                String id = decision.id(graph.version().workspace());
                if (!control.visible(id)) {
                    itemIndex++;
                    continue;
                }
                return projection.stop(id, decision, nextPath().ids());
            }
            control.visitEdge();
            Relation edge = edges.get(itemIndex);
            Path path = nextPath();
            if (!query.states().isEmpty() && !query.states().contains(edge.state())) {
                continue;
            }
            String target = query.reverse() ? edge.fromId() : edge.toId();
            SemanticRecord record = graph.get(edge.id(graph.version().workspace()));
            if (!control.visible(record.id()) || !control.visible(target) || !control.visible(edge.siteId())
                    || edge.decisionId() != null && !control.visible(edge.decisionId())) {
                continue;
            }
            Path step = path.append(target, record.id(), edge.state());
            boolean recursive = path.contains(target);
            if (!recursive && (step.depth < query.depth() || hasBreak(target, control))) {
                enqueue(following, step);
            }
            return projection.edge(record.id(), edge, step.ids(), step.state, recursive);
        }
        if (isolated) {
            isolated = false;
            return projection.isolated(query.id(), query.reverse());
        }
        return null;
    }

    /**
     * 深度上限只限制实际边。终层仅把确有判定断点的路径排入下一轮，不再访问邻边
     */
    private boolean hasBreak(String node, QueryControl control) {
        if (query.reverse()) {
            return false;
        }
        for (RelationKind kind : kinds) {
            if (!kind.requiresDecision()) {
                continue;
            }
            for (Decision decision : graph.decisions(node, kind)) {
                control.check();
                if (isBreak(decision) && control.visible(decision.id(graph.version().workspace()))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 只补没有任何投影边的判定，按完整选项判断，不能把筛选或撤权导致的空集合当成断点
     */
    private boolean isBreak(Decision decision) {
        if (!query.states().isEmpty() && !query.states().contains(decision.state())) {
            return false;
        }
        return decision.state() == State.UNRESOLVED || decision.state() == State.CONFLICT
                && decision.options().stream().allMatch(option -> option.verdict() == Verdict.EXCLUDE);
    }

    /**
     * 一个节点的每条边先覆盖该点的所有进入路径。只在本层耗尽后才交换下一层
     */
    private boolean advance(QueryControl control) {
        while (itemIndex == edges.size() + decisions.size()) {
            control.check();
            if (paths.isEmpty() || kindIndex == kinds.size()) {
                if (!paths.isEmpty()) {
                    bytes -= weight(paths.getFirst()) * paths.size() + GROUP_BYTES;
                    paths = List.of();
                }
                if (layer.isEmpty()) {
                    layer = following;
                    following = new TreeMap<>();
                }
                if (layer.isEmpty()) {
                    return false;
                }
                paths = layer.pollFirstEntry().getValue();
                kindIndex = 0;
                if (!control.visible(paths.getFirst().node)) {
                    kindIndex = kinds.size();
                    continue;
                }
                isolated = paths.getFirst().depth == 0 && query.relations().isEmpty() && query.states().isEmpty();
            }
            String node = paths.getFirst().node;
            RelationKind kind = kinds.get(kindIndex++);
            edges = paths.getFirst().depth == query.depth() ? List.of()
                    : query.reverse() ? graph.incoming(node, kind) : graph.outgoing(node, kind);
            decisions = !query.reverse() && kind.requiresDecision() ? graph.decisions(node, kind) : List.of();
            isolated &= edges.isEmpty() && decisions.isEmpty();
            itemIndex = 0;
        }
        return true;
    }

    private Path nextPath() {
        Path path = paths.get(pathIndex++);
        if (pathIndex == paths.size()) {
            pathIndex = 0;
            itemIndex++;
        }
        return path;
    }

    private void enqueue(TreeMap<String, List<Path>> queue, Path path) {
        queue.computeIfAbsent(path.node, ignored -> {
            bytes += GROUP_BYTES;
            return new ArrayList<>(1);
        }).add(path);
        bytes += weight(path);
    }

    /**
     * 按每条路径独占全部前缀保守估算，含分组、列表和引用开销，不计共享图及其只读索引
     */
    private static long weight(Path path) {
        return (path.depth + 1) * PREFIX_BYTES;
    }

    @Override
    public long retainedBytes() {
        return bytes;
    }
}
