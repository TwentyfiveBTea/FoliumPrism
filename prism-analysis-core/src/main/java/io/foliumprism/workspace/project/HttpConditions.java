package io.foliumprism.workspace.project;

import io.foliumprism.model.entity.Condition;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.project.HttpMatcher.Match;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static io.foliumprism.resolution.enums.Verdict.*;

/**
 * 按维度归并直接映射条件。未声明发送某个值不等于确定没有发送，
 * 同一维度的参数和头条件同时成立，媒体列表则是可选范围
 */
final class HttpConditions {

    private final Map<String, Field> fields = new TreeMap<>();
    private final Map<String, Media> media = new TreeMap<>();
    private String unknown;

    HttpConditions(List<Condition> conditions) {
        for (Condition item : conditions) {
            String key = item.dimension();
            if (key.equals("CONSUMES") || key.equals("PRODUCES")) {
                Media range = media.computeIfAbsent(key, ignored -> new Media());
                range.add(item);
                if (range.unknown) {
                    unknown = key;
                }
            } else if (!item.known()) {
                unknown = reason(key);
            } else if (key.startsWith("HEADER.") || key.startsWith("PARAM.")) {
                String field = key.startsWith("HEADER.") ? key.toUpperCase(Locale.ROOT) : key;
                if (!fields.computeIfAbsent(field, ignored -> new Field()).add(item)) {
                    unknown = reason(key);
                }
            } else {
                unknown = "CONDITION";
            }
        }
    }

    private static String reason(String key) {
        if (key.startsWith("HEADER")) {
            return "HEADER";
        }
        if (key.startsWith("PARAM")) {
            return "PARAM";
        }
        return switch (key) {
            case "CONSUMES", "PRODUCES", "PATH" -> key;
            default -> "CONDITION";
        };
    }

    Match compare(List<Condition> restrictions) {
        HttpConditions target = new HttpConditions(restrictions);
        String gap = unknown == null ? target.unknown : unknown;
        for (Map.Entry<String, Field> entry : target.fields.entrySet()) {
            String key = entry.getKey();
            Verdict verdict = entry.getValue().check(fields.get(key));
            if (verdict == EXCLUDE) {
                return new Match(EXCLUDE, reason(key));
            }
            if (verdict == POSSIBLE) {
                gap = reason(key);
            }
        }
        for (Map.Entry<String, Media> entry : target.media.entrySet()) {
            String key = entry.getKey();
            Verdict verdict = entry.getValue().check(media.get(key));
            if (verdict == EXCLUDE) {
                return new Match(EXCLUDE, key);
            }
            if (verdict == POSSIBLE) {
                gap = key;
            }
        }
        return gap == null ? new Match(ACCEPT, "MATCH") : new Match(POSSIBLE, "UNKNOWN_" + gap);
    }

    /**
     * 等值约束同时证明存在。仅有不等式时不能反推存在，
     * 同一声明内互斥的条件不作为排除另一方的可靠依据
     */
    private static final class Field {

        private boolean present;
        private boolean absent;
        private String value;
        private final Set<String> forbidden = new HashSet<>();
        private boolean conflict;

        boolean add(Condition condition) {
            switch (condition.operator()) {
                case "PRESENT" -> present = true;
                case "ABSENT" -> absent = true;
                case "=" -> {
                    present = true;
                    conflict |= value != null && !value.equals(condition.value());
                    value = condition.value();
                }
                case "!=" -> forbidden.add(condition.value());
                default -> conflict = true;
            }
            conflict |= present && absent || forbidden.contains(value);
            return !conflict;
        }

        /**
         * 仅在存在性或取值确定相斥时排除，未给出足够条件时保留候选
         */
        Verdict check(Field sent) {
            if (sent == null || sent.conflict || conflict) {
                return POSSIBLE;
            }
            if (absent && sent.present || present && sent.absent || forbidden.contains(sent.value)
                    || value != null && (sent.forbidden.contains(value)
                    || sent.value != null && !value.equals(sent.value))) {
                return EXCLUDE;
            }
            if (absent && !sent.absent || present && !sent.present || value != null && sent.value == null
                    || !sent.absent && sent.value == null && !sent.forbidden.containsAll(forbidden)) {
                return POSSIBLE;
            }
            return ACCEPT;
        }
    }

    /**
     * 仅解释完整类型、类型通配和全通配。复杂通配或未解备选项不能用来证明不相交
     */
    private static final class Media {

        private final Set<String> values = new HashSet<>();
        private final Set<String> types = new HashSet<>();
        private final Set<String> negatives = new HashSet<>();
        private boolean unknown;

        void add(Condition item) {
            if (!item.known()) {
                unknown = true;
                return;
            }
            String value = item.value().toLowerCase(Locale.ROOT);
            int slash = value.indexOf('/');
            if (slash <= 0 || value.contains("*") && !value.endsWith("/*")) {
                unknown = true;
            } else if ("=".equals(item.operator())) {
                values.add(value);
                types.add(value.substring(0, slash));
            } else if ("!=".equals(item.operator())) {
                negatives.add(value);
            } else {
                unknown = true;
            }
        }

        /**
         * 任一备选类型能证明相交即可。含否定约束的通配先记为未知，
         * 继续检查其他独立选项，避免由集合遍历顺序决定结果
         */
        Verdict check(Media sent) {
            if (sent == null || unknown || sent.unknown || !sent.negatives.isEmpty()) {
                return POSSIBLE;
            }
            boolean uncertain = false;
            for (String value : sent.values) {
                String type = value.substring(0, value.indexOf('/'));
                if (values.contains("*/*") || values.contains(type + "/*") || values.contains(value)
                        || value.equals("*/*") && !values.isEmpty() || value.endsWith("/*") && types.contains(type)) {
                    return ACCEPT;
                }
                if (!negatives.isEmpty()) {
                    if (value.endsWith("/*")) {
                        uncertain = true;
                        continue;
                    }
                    int excluded = (negatives.contains(value) ? 1 : 0) + (negatives.contains(type + "/*") ? 1 : 0)
                            + (negatives.contains("*/*") ? 1 : 0);
                    if (excluded < negatives.size()) {
                        return ACCEPT;
                    }
                }
            }
            return uncertain ? POSSIBLE : EXCLUDE;
        }
    }
}
