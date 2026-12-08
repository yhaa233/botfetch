package dev.botfetch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 请求清单的暂存区（内存态）：
 * 用户在请求界面点「暂存」后保存在这里，下次按 V 打开界面时自动带出；
 * 点「确认请求」或「清空/取消」后清空。
 */
public final class RequestDraft {
    private static final List<RequestTracker.Pending> STASHED = new ArrayList<>();

    private RequestDraft() {
    }

    public static synchronized boolean isEmpty() {
        return STASHED.isEmpty();
    }

    public static synchronized int kindCount() {
        return STASHED.size();
    }

    public static synchronized int totalCount() {
        int total = 0;
        for (RequestTracker.Pending item : STASHED) {
            total += item.count();
        }
        return total;
    }

    public static synchronized List<RequestTracker.Pending> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(STASHED));
    }

    /** 用合并去重后的清单覆盖暂存区。 */
    public static synchronized void replaceAll(List<RequestTracker.Pending> items) {
        STASHED.clear();
        if (items == null || items.isEmpty()) {
            return;
        }
        Map<String, RequestTracker.Pending> merged = new LinkedHashMap<>();
        for (RequestTracker.Pending item : items) {
            if (item == null || item.target() == null || item.count() <= 0) {
                continue;
            }
            String id = item.target().itemId();
            RequestTracker.Pending old = merged.get(id);
            if (old == null) {
                merged.put(id, new RequestTracker.Pending(
                        new TargetPicker.Target(item.target().stack().copy(), id, item.target().projection()),
                        item.count()));
            } else {
                int sum = old.count() + item.count();
                if (sum < 0) {
                    sum = Integer.MAX_VALUE;
                }
                merged.put(id, new RequestTracker.Pending(old.target(), sum));
            }
        }
        STASHED.addAll(merged.values());
    }

    public static synchronized void clear() {
        STASHED.clear();
    }
}
