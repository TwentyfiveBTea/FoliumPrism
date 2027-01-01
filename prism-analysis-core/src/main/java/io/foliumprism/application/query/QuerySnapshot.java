package io.foliumprism.application.query;

import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.graph.SemanticGraph;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 受信宿主对一次已核验建图结果的封存。快照与查询条件、运行号、时间和可见字段无关
 * 仅完整分析或独立的局部分析可封存，查询筛选不得在此生成新快照
 */
public final class QuerySnapshot {

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private final SemanticGraph graph;
    private final String scopeId;
    private final String profileId;
    private final String id;
    private final List<List<String>> gaps;

    private QuerySnapshot(SemanticGraph graph, String scopeId, String profileId,
                          List<List<String>> gaps, Runnable check) {
        if (!HASH.matcher(scopeId).matches() || !HASH.matcher(profileId).matches()) {
            throw new IllegalArgumentException("无效的查询范围或分析配置标识");
        }
        this.graph = graph;
        this.scopeId = scopeId;
        this.profileId = profileId;
        this.gaps = CanonicalJson.sortedSet(gaps.stream().map(List::copyOf).toList());
        for (List<String> gap : this.gaps) {
            if (gap.size() != 3 || gap.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("不完整的覆盖缺口");
            }
        }
        String digest = recordsDigest(graph, check);
        id = CanonicalJson.hash(List.of("snapshot", 1, scopeId, graph.version().inputId(), profileId,
                Map.of("state", partial() ? "PARTIAL" : "COMPLETE", "gaps", this.gaps), digest));
        check.run();
    }

    /**
     * 接受建图端已核验的范围、分析配置摘要和覆盖三元组，读取期间由宿主检查时限与授权
     */
    public static QuerySnapshot seal(SemanticGraph graph, String scopeId, String profileId,
                                     List<List<String>> gaps, Runnable check) {
        check.run();
        return new QuerySnapshot(graph, scopeId, profileId, gaps, check);
    }

    /**
     * 按记录标识排序，只暂存引用，写入散列流时才生成当前一行。避免组装整个结果集的 JSON
     */
    private static String recordsDigest(SemanticGraph graph, Runnable check) {
        List<SemanticRecord> rows = new ArrayList<>();
        for (RecordType type : RecordType.values()) {
            check.run();
            rows.addAll(graph.records(type));
        }
        rows.sort(Comparator.comparing(SemanticRecord::id));
        List<List<String>> pairs = new AbstractList<>() {

            @Override
            public List<String> get(int index) {
                check.run();
                SemanticRecord row = rows.get(index);
                return List.of(row.id(), row.revision().revisionId());
            }

            @Override
            public int size() {
                return rows.size();
            }
        };
        return CanonicalJson.hash(List.of("rows", 1, pairs));
    }

    public String id() {
        return id;
    }

    public String scopeId() {
        return scopeId;
    }

    public String profileId() {
        return profileId;
    }

    public boolean partial() {
        return !gaps.isEmpty();
    }

    List<List<String>> gaps() {
        return gaps;
    }

    SemanticGraph graph() {
        return graph;
    }
}
