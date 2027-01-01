package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryResponse;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.identity.CanonicalJson;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.foliumprism.api.query.enums.QueryStatus.*;

/**
 * 计入状态、覆盖、行尾和游标的实际字节。仅登记能向前推进且完整交付的进度
 */
final class PageDelivery {

    private static final String PLACEHOLDER = "00000000-0000-0000-0000-000000000000";
    private final QueryEnvelope envelope;
    private final PageProgress progress;
    private final List<Map<String, Object>> items;
    private String reason;
    private boolean more;

    PageDelivery(QueryEnvelope envelope, PageProgress progress, PageProgress.Page page) {
        this.envelope = envelope;
        this.progress = progress;
        this.items = page.items();
        this.reason = page.reason();
        this.more = page.more();
    }

    /**
     * 用等长令牌核算完整信封，超限从页尾逐项退回。若最终交付失败，撤销本次还未交付的游标
     */
    QueryResponse finish(CursorStore cursors, CursorStore.Key key, QueryGuard guard) {
        int limit = key.limits().bytes();
        long extra = CanonicalJson.sizeWithin(items, limit + 2L) - 2;
        while (!items.isEmpty() && !fits(extra, limit)) {
            guard.check();
            if (items.size() == 1 && more) {
                // 单项可交付而游标放不下时，保留这条完整结果并明确无法续查
                more = false;
                reason = "CURSOR_LIMIT";
                continue;
            }
            Map<String, Object> last = items.removeLast();
            extra -= CanonicalJson.sizeWithin(last, limit) + (items.isEmpty() ? 0 : 1);
            if (items.isEmpty()) {
                more = false;
                reason = "ITEM_TOO_LARGE";
            } else if (reason == null || more) {
                more = progress.push(last);
                reason = more ? "PAGE_LIMIT" : "CURSOR_LIMIT";
            }
        }
        String token = null;
        if (more) {
            token = cursors.put(key, progress);
            if (token == null) {
                more = false;
                reason = "CURSOR_LIMIT";
            }
        }
        try {
            QueryResponse result = QueryEnvelope.deliver(fields(token, items), limit, guard);
            progress.save(guard);
            return result;
        } catch (RuntimeException failure) {
            if (token != null) {
                cursors.discard(token);
            }
            throw failure;
        }
    }

    private boolean fits(long extra, int bytes) {
        long available = bytes - 1L - extra;
        return available >= 0 && CanonicalJson.sizeWithin(fields(more ? PLACEHOLDER : null, List.of()), available) >= 0;
    }

    private Map<String, Object> fields(String token, List<Map<String, Object>> rows) {
        Map<String, Object> page = new HashMap<>();
        page.put("returned", items.size());
        page.put("truncated", reason != null);
        page.put("has_more", more);
        page.put("reason", reason);
        if (token != null) {
            page.put("cursor", token);
        }
        QueryStatus status;
        if (reason != null && !more) {
            status = items.isEmpty() ? RESOURCE_LIMIT : PARTIAL;
        } else {
            status = items.isEmpty() ? NO_MATCH : OK;
        }
        return envelope.fields(status, Map.of("items", rows), page);
    }
}
