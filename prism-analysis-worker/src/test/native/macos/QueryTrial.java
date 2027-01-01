package io.foliumprism.execution.platform.macos;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.QueryResponse;
import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.application.query.QueryAccess;
import io.foliumprism.application.query.QuerySession;
import io.foliumprism.application.task.TaskCoordinator;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 从查询入口验证真实受限分析结果。仅修改本次创建的虚构语料，标准答案仍由外部进程独立核对
 */
final class QueryTrial {

    private QueryTrial() {}

    static String platform(Path worker) throws Exception {
        Path modules = worker.getParent().getParent().resolve("Runtime/Contents/Home/lib/modules");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new DigestInputStream(Files.newInputStream(modules), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static void verify(TaskCoordinator tasks, TaskReceipt receipt, String scenario, Path fixture) throws Exception {
        int expected = switch (scenario) {
            case "F01" -> 2;
            case "F13-one" -> 1;
            case "F13-none" -> 0;
            default -> -1;
        };
        if (expected < 0) {
            return;
        }
        UUID grant = UUID.randomUUID();
        QueryAccess access = new QueryAccess(receipt.request().workspaceId(), () -> grant,
                id -> true, location -> true, snippet -> true, () -> false);
        try (QuerySession reader = tasks.openQuery(receipt.runId(), access)) {
            List<Map<?, ?>> endpoints = items(reader.query(new SearchQuery(null, "HTTP_ENDPOINT",
                    "products", "/products/{sku}", null)));
            if (endpoints.size() != 2 || !reader.open().fields().get("diagnostics").toString().contains("MISSING_DEPENDENCY")) {
                throw new AssertionError("同路径端点或依赖缺口未保留");
            }
            String get = (String) endpoints.stream().filter(row -> List.of("GET")
                    .equals(((Map<?, ?>) row.get("methods")).get("values"))).findFirst().orElseThrow().get("id");
            TraceQuery reverse = TraceQuery.reverse(get);
            List<Map<?, ?>> merged = new ArrayList<>();
            String cursor = null;
            do {
                QueryResponse page = reader.trace(reverse, QueryLimits.defaults().withItems(1), cursor);
                merged.addAll(items(page));
                cursor = (String) ((Map<?, ?>) page.fields().get("page")).get("cursor");
            } while (cursor != null);
            List<Map<?, ?>> calls = merged.stream().filter(row -> "JAVA_CALL".equals(row.get("kind"))).toList();
            if (!merged.equals(items(reader.trace(reverse))) || calls.size() != expected
                    || merged.stream().noneMatch(row -> "HTTP_MATCH".equals(row.get("kind")))) {
                throw new AssertionError("反查跨页、契约或剩余调用数量不符");
            }
            if (scenario.equals("F01")) {
                String site = (String) calls.getFirst().get("site_id");
                String evidence = (String) ((List<?>) items(reader.query(SearchQuery.byId(site)))
                        .getFirst().get("source_evidence_ids")).getFirst();
                QueryResponse allowed = reader.evidence(evidence, true);
                if (!"client.find(id)".equals(((Map<?, ?>) allowed.fields().get("result")).get("snippet"))) {
                    throw new AssertionError("未取得获准的最小调用片段");
                }
                Path lookup = fixture.resolve("Order Service/src/main/java/sample/order/OrderLookup.java");
                Files.writeString(lookup, "class Changed {}");
                QueryResponse changed = reader.evidence(evidence, true);
                if (changed.status() != QueryStatus.PARTIAL
                        || !"SOURCE_CHANGED".equals(((Map<?, ?>) changed.fields().get("freshness")).get("source"))
                        || ((Map<?, ?>) changed.fields().get("result")).containsKey("snippet")
                        || !merged.equals(items(reader.trace(reverse)))) {
                    throw new AssertionError("文件变化后未隔离当前原文和旧图");
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<?, ?>> items(QueryResponse page) {
        return (List<Map<?, ?>>) ((Map<?, ?>) page.fields().get("result")).get("items");
    }
}
