package dev.botfetch;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 与 AIbot 内置 HTTP 服务（默认 8787 端口）通信的批量下单客户端：
 * <ul>
 *   <li>POST /api/batch        一次提交整份清单（由 996_bot 统一拆分并按阈值拉起 z1~z10 协同）</li>
 *   <li>GET  /api/batch/status 轮询各物品并行进度与已收货假人列表</li>
 *   <li>POST /api/batch/cancel 中断当前批量任务并令所有子代理下线</li>
 * </ul>
 */
public final class BatchApiClient {
    private static final Gson GSON = new Gson();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BotFetch-BatchApi");
        t.setDaemon(true);
        return t;
    });
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private static final AtomicBoolean POLLING = new AtomicBoolean(false);

    public record SubmitResult(boolean ok, String jobId, boolean useSwarm, String error, boolean fallbackToWhisper) {
    }

    public record RemoteItem(String item, int count, int got, String status, String worker, String reason) {
    }

    public record RemoteStatus(
            boolean active,
            String jobId,
            String state,
            boolean useSwarm,
            List<String> workers,
            List<String> recipients,
            int okCount,
            int failCount,
            int remainingCount,
            List<RemoteItem> items,
            String summary) {
    }

    private BatchApiClient() {
    }

    /** 把 stockApiUrl（如 http://202.189.4.7:8787/api/data）规整为根地址 http://202.189.4.7:8787 */
    static URI resolveEndpoint(String rawStockApiUrl, String endpointPath) {
        if (rawStockApiUrl == null || rawStockApiUrl.isBlank()) {
            return null;
        }
        URI dataUri = WarehouseStock.resolveApiUri(rawStockApiUrl);
        String scheme = dataUri.getScheme() == null ? "http" : dataUri.getScheme();
        String authority = dataUri.getRawAuthority();
        if (authority == null || authority.isBlank()) {
            return null;
        }
        String suffix = endpointPath.startsWith("/") ? endpointPath : "/" + endpointPath;
        return URI.create(scheme + "://" + authority + suffix);
    }

    public static void submitBatchAsync(
            String rawStockApiUrl,
            String requester,
            List<RequestTracker.Pending> items,
            Consumer<SubmitResult> callback) {
        URI uri = resolveEndpoint(rawStockApiUrl, "/api/batch");
        if (uri == null) {
            callback.accept(new SubmitResult(false, null, false, "未配置 HTTP 地址", true));
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("requester", requester == null ? "" : requester);
        JsonArray arr = new JsonArray();
        for (RequestTracker.Pending p : items) {
            if (p == null || p.target() == null || p.count() <= 0) {
                continue;
            }
            JsonObject row = new JsonObject();
            row.addProperty("item", p.target().itemId());
            row.addProperty("count", p.count());
            arr.add(row);
        }
        body.add("items", arr);
        String json = GSON.toJson(body);

        EXECUTOR.execute(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json; charset=utf-8")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                JsonObject obj = parseObject(resp.body());
                if (code >= 200 && code < 300 && obj != null && boolOf(obj, "ok")) {
                    String jobId = strOf(obj, "jobId");
                    boolean useSwarm = false;
                    if (obj.has("snapshot") && obj.get("snapshot").isJsonObject()) {
                        useSwarm = boolOf(obj.getAsJsonObject("snapshot"), "useSwarm");
                    }
                    callback.accept(new SubmitResult(true, jobId, useSwarm, null, false));
                    return;
                }
                String err = obj != null ? strOf(obj, "error") : ("HTTP " + code);
                // 404/503 说明远端是旧版或只读网页，自动回退逐条私聊；409/403/400 为明确业务拒绝
                boolean fallback = (code == 404 || code == 503 || code >= 500);
                callback.accept(new SubmitResult(false, null, false, err, fallback));
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                callback.accept(new SubmitResult(false, null, false, msg, true));
            }
        });
    }

    public static void pollStatusAsync(String rawStockApiUrl, Consumer<RemoteStatus> callback) {
        URI uri = resolveEndpoint(rawStockApiUrl, "/api/batch/status");
        if (uri == null || !POLLING.compareAndSet(false, true)) {
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(4))
                        .header("Accept", "application/json")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    return;
                }
                JsonObject obj = parseObject(resp.body());
                if (obj == null) {
                    return;
                }
                List<String> workers = stringListOf(obj, "workers");
                List<String> recipients = stringListOf(obj, "recipients");
                List<RemoteItem> items = new ArrayList<>();
                if (obj.has("items") && obj.get("items").isJsonArray()) {
                    for (JsonElement el : obj.getAsJsonArray("items")) {
                        if (!el.isJsonObject()) {
                            continue;
                        }
                        JsonObject it = el.getAsJsonObject();
                        items.add(new RemoteItem(
                                strOf(it, "item"),
                                intOf(it, "count"),
                                intOf(it, "got"),
                                strOf(it, "status"),
                                strOf(it, "worker"),
                                strOf(it, "reason")));
                    }
                }
                callback.accept(new RemoteStatus(
                        boolOf(obj, "active"),
                        strOf(obj, "jobId"),
                        strOf(obj, "state"),
                        boolOf(obj, "useSwarm"),
                        workers,
                        recipients,
                        intOf(obj, "okCount"),
                        intOf(obj, "failCount"),
                        intOf(obj, "remainingCount"),
                        items,
                        strOf(obj, "summary")));
            } catch (Exception ignored) {
                // 网络瞬断忽略，下一次 tick 重试
            } finally {
                POLLING.set(false);
            }
        });
    }

    public static void cancelBatchAsync(String rawStockApiUrl) {
        URI uri = resolveEndpoint(rawStockApiUrl, "/api/batch/cancel");
        if (uri == null) {
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(4))
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build();
                HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            } catch (Exception ignored) {
            }
        });
    }

    private static JsonObject parseObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(raw);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean boolOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsBoolean();
    }

    private static int intOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonPrimitive()) ? el.getAsInt() : 0;
    }

    private static String strOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonPrimitive()) ? el.getAsString() : "";
    }

    private static List<String> stringListOf(JsonObject obj, String key) {
        List<String> out = new ArrayList<>();
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonArray()) {
            for (JsonElement item : el.getAsJsonArray()) {
                if (item != null && item.isJsonPrimitive()) {
                    String s = item.getAsString();
                    if (!s.isBlank()) {
                        out.add(s);
                    }
                }
            }
        }
        return out;
    }
}
