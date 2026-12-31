package io.foliumprism.resolution;

import io.foliumprism.resolution.enums.State;
import io.foliumprism.resolution.enums.Verdict;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static io.foliumprism.resolution.enums.Verdict.*;

/**
 * 单一目标的评价及其可回查依据。只保存稳定的原因键，不保存异常消息或请求原文
 */
public record Option(String targetId, Verdict verdict, List<String> reasons, List<String> sourceEvidenceIds) {

    private static final Pattern TARGET = Pattern.compile("(?:symbol|service|entity)_[0-9a-f]{64}");
    private static final Pattern EVIDENCE = Pattern.compile("source_evidence_[0-9a-f]{64}");
    private static final Pattern REASON = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    public Option {
        Objects.requireNonNull(verdict);
        if (!TARGET.matcher(targetId).matches() || reasons.isEmpty()) {
            throw new IllegalArgumentException("目标或判定依据不合法");
        }
        reasons = ordered(reasons, REASON);
        sourceEvidenceIds = ordered(sourceEvidenceIds, EVIDENCE);
    }

    static boolean validReason(String reason) {
        return REASON.matcher(reason).matches();
    }

    private static List<String> ordered(List<String> values, Pattern pattern) {
        if (values.stream().anyMatch(value -> !pattern.matcher(value).matches())) {
            throw new IllegalArgumentException("判定依据格式错误");
        }
        List<String> ordered = values.stream().distinct().sorted().toList();
        if (ordered.size() != values.size()) {
            throw new IllegalArgumentException("单项判定依据重复");
        }
        return ordered;
    }

    /**
     * 同一目标只计一次，先合并所有依据才判定，避免先读到的未知或排除掩盖确定矛盾
     * 只有不充分的支持时，已有明确排除仍然成立
     */
    static Option merge(List<Option> sameTarget) {
        Option first = sameTarget.getFirst();
        if (sameTarget.size() == 1) {
            return first;
        }
        Set<Verdict> verdicts = EnumSet.noneOf(Verdict.class);
        Set<String> reasons = new TreeSet<>();
        Set<String> sources = new TreeSet<>();
        for (Option option : sameTarget) {
            verdicts.add(option.verdict);
            reasons.addAll(option.reasons);
            sources.addAll(option.sourceEvidenceIds);
        }
        Verdict combined;
        if (verdicts.contains(DISPUTED) || verdicts.contains(ACCEPT) && verdicts.contains(EXCLUDE)) {
            combined = DISPUTED;
        } else if (verdicts.contains(EXCLUDE)) {
            combined = EXCLUDE;
        } else {
            combined = verdicts.contains(POSSIBLE) ? POSSIBLE : ACCEPT;
        }
        return new Option(first.targetId, combined, List.copyOf(reasons), List.copyOf(sources));
    }

    /**
     * 单值结论不能保留另一个被标为已接受的目标，明确排除项始终只供解释
     */
    Option project(State state) {
        if (verdict == EXCLUDE || state == State.RESOLVED) {
            return this;
        }
        Verdict projected = state == State.CONFLICT ? DISPUTED : POSSIBLE;
        return projected == verdict ? this : new Option(targetId, projected, reasons, sourceEvidenceIds);
    }

    Map<String, ?> data() {
        return Map.of("target_id", targetId, "verdict", verdict.name(), "reasons", reasons,
                "source_evidence_ids", sourceEvidenceIds);
    }
}
