package io.foliumprism.workspace.project;

import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.resolution.enums.Verdict;

import java.util.Collections;
import java.util.List;

import static io.foliumprism.model.entity.enums.MethodMode.*;
import static io.foliumprism.resolution.enums.Verdict.*;

/**
 * 对比同一请求与服务目录中的静态映射。已知不兼容项优先排除，
 * 无法确定的策略或条件只能支持候选，最终状态由整个选项集合判定
 */
final class HttpMatcher {

    record Match(Verdict verdict, String reason) {}

    private final List<String> segments;
    private final HttpMethods methods;
    private final HttpConditions conditions;

    HttpMatcher(Entity request) {
        segments = request.segments();
        methods = request.methods();
        conditions = new HttpConditions(request.conditions());
    }

    Verdict method(HttpMethods required) {
        if (methods.mode() == UNKNOWN || required.mode() == UNKNOWN) {
            return POSSIBLE;
        }
        if (methods.mode() == SET && required.mode() == SET
                && Collections.disjoint(methods.values(), required.values())) {
            return EXCLUDE;
        }
        return ACCEPT;
    }

    Match compare(Entity endpoint) {
        Verdict path = path(endpoint.segments());
        if (path == EXCLUDE) {
            return new Match(EXCLUDE, "PATH");
        }
        Verdict method = method(endpoint.methods());
        if (method == EXCLUDE) {
            return new Match(EXCLUDE, "METHOD");
        }
        Match constraints = conditions.compare(endpoint.conditions());
        if (constraints.verdict() == EXCLUDE) {
            return constraints;
        }
        if (path == POSSIBLE) {
            return new Match(POSSIBLE, "UNKNOWN_PATH");
        }
        if (method == POSSIBLE) {
            return new Match(POSSIBLE, "UNKNOWN_METHOD");
        }
        return constraints;
    }

    /**
     * 规范段只抹去单段变量名。请求变量落到固定段还要知道实参值，
     * 固定非空段可匹配服务端变量。百分号编码不解码，也不假定尾斜杠策略
     */
    private Verdict path(List<String> route) {
        if (segments.isEmpty() || route.isEmpty()) {
            return POSSIBLE;
        }
        boolean uncertain = segments.size() != route.size();
        if (uncertain) {
            List<String> longer = segments.size() > route.size() ? segments : route;
            if (Math.abs(segments.size() - route.size()) != 1 || !longer.getLast().isEmpty()) {
                return encoded(segments) || encoded(route) ? POSSIBLE : EXCLUDE;
            }
        }
        for (int index = 0; index < Math.min(segments.size(), route.size()); index++) {
            String value = segments.get(index);
            String pattern = route.get(index);
            if (value.equals(pattern)) {
                continue;
            }
            if (value.contains("%") || pattern.contains("%")) {
                uncertain = true;
            } else if (pattern.equals("{}") && !value.isEmpty()) {
                continue;
            } else if (value.equals("{}") && !pattern.isEmpty()) {
                uncertain = true;
            } else {
                return EXCLUDE;
            }
        }
        return uncertain ? POSSIBLE : ACCEPT;
    }

    private static boolean encoded(List<String> segments) {
        return segments.stream().anyMatch(segment -> segment.contains("%"));
    }
}
