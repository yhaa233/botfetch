package dev.botfetch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 仓库实时库存数据源：
 * <ol>
 *   <li>优先异步请求 {@code BotFetchConfig#stockApiUrl}（默认 {@code http://202.189.4.7:8787/api/data}）</li>
 *   <li>如果 HTTP 未配置或不可达，且配置了本地 {@code BotFetchConfig#stockIndexPath}（aibot 的 {@code data/index.json}），则读取本地索引文件汇总数量（含潜影盒内物品）</li>
 * </ol>
 */
public final class WarehouseStock {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BotFetch-Stock");
        t.setDaemon(true);
        return t;
    });

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private static final AtomicBoolean FETCHING = new AtomicBoolean(false);

    private static volatile Map<String, Integer> stockMap = Map.of();
    private static volatile long lastSuccessAt;
    private static volatile long lastAttemptAt;
    private static volatile String lastError;
    private static volatile int inStockTypes;

    /** 本地索引文件 mtime:size 缓存，避免重复解析大文件。 */
    private static String lastFileSig;
    private static Map<String, Integer> lastFileMap = Map.of();

    private WarehouseStock() {
    }

    /** 距离上次尝试超过 maxAgeMs 时在后台异步刷新。 */
    public static void refreshIfStale(long maxAgeMs) {
        long now = System.currentTimeMillis();
        if (now - lastAttemptAt < maxAgeMs) {
            return;
        }
        triggerRefresh();
    }

    /** 立即触发一次后台刷新（若已有请求在进行中则跳过）。 */
    public static void triggerRefresh() {
        BotFetchConfig cfg = BotFetchClient.config;
        if (cfg == null) {
            return;
        }
        if (!FETCHING.compareAndSet(false, true)) {
            return;
        }
        lastAttemptAt = System.currentTimeMillis();
        String apiUrl = cfg.stockApiUrl == null ? "" : cfg.stockApiUrl.trim();
        String indexPath = cfg.stockIndexPath == null ? "" : cfg.stockIndexPath.trim();
        EXECUTOR.execute(() -> {
            try {
                Map<String, Integer> loaded = null;
                String error = null;

                if (!apiUrl.isEmpty()) {
                    try {
                        loaded = fetchFromHttp(apiUrl);
                    } catch (Exception e) {
                        error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    }
                }

                if (loaded == null && !indexPath.isEmpty()) {
                    try {
                        loaded = readFromLocalIndex(Path.of(indexPath));
                        error = null;
                    } catch (Exception e) {
                        if (error == null) {
                            error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        }
                    }
                }

                if (loaded != null) {
                    stockMap = Collections.unmodifiableMap(loaded);
                    int types = 0;
                    for (int c : loaded.values()) {
                        if (c > 0) {
                            types++;
                        }
                    }
                    inStockTypes = types;
                    lastError = null;
                    lastSuccessAt = System.currentTimeMillis();
                } else if (error != null) {
                    lastError = error;
                }
            } finally {
                FETCHING.set(false);
            }
        });
    }

    /** 查询物品实时库存；尚未成功拉取过时返回 -1。 */
    public static int getStock(String itemId) {
        if (lastSuccessAt == 0L || itemId == null || itemId.isEmpty()) {
            return -1;
        }
        return stockMap.getOrDefault(normalizeKey(itemId), 0);
    }

    public static boolean hasData() {
        return lastSuccessAt > 0L;
    }

    public static boolean isLoading() {
        return FETCHING.get();
    }

    public static long lastSuccessAt() {
        return lastSuccessAt;
    }

    public static int inStockTypes() {
        return inStockTypes;
    }

    public static String lastError() {
        return lastError;
    }

    static String normalizeKey(String itemId) {
        String lower = itemId.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("minecraft:")) {
            return lower.substring("minecraft:".length());
        }
        return lower;
    }

    static URI resolveApiUri(String raw) {
        String url = raw.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "http://" + url;
        }
        URI uri = URI.create(url);
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            if (url.endsWith("/")) {
                url = url + "api/data";
            } else {
                url = url + "/api/data";
            }
            uri = URI.create(url);
        }
        return uri;
    }

    private static Map<String, Integer> fetchFromHttp(String apiUrl) throws Exception {
        URI uri = resolveApiUri(apiUrl);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(4))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        JsonElement parsed = JsonParser.parseString(response.body());
        if (!parsed.isJsonObject()) {
            throw new IllegalStateException("Invalid JSON");
        }
        JsonObject root = parsed.getAsJsonObject();
        JsonElement itemsEl = root.get("items");
        if (itemsEl == null || !itemsEl.isJsonArray()) {
            // 兼容直接返回原始 index.json（含 containers）的情况
            if (root.has("containers")) {
                return parseIndexObject(root);
            }
            throw new IllegalStateException("Missing items array");
        }
        Map<String, Integer> result = new HashMap<>();
        JsonArray items = itemsEl.getAsJsonArray();
        for (JsonElement el : items) {
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject obj = el.getAsJsonObject();
            JsonElement nameEl = obj.get("name");
            JsonElement countEl = obj.get("count");
            if (nameEl == null || nameEl.isJsonNull() || countEl == null || countEl.isJsonNull()) {
                continue;
            }
            String key = normalizeKey(nameEl.getAsString());
            if (key.isEmpty()) {
                continue;
            }
            int count = safeInt(countEl.getAsLong());
            result.merge(key, count, WarehouseStock::saturatingAdd);
        }
        return result;
    }

    private static Map<String, Integer> readFromLocalIndex(Path file) throws Exception {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Index file not found");
        }
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        String sig = attrs.lastModifiedTime().toMillis() + ":" + attrs.size();
        if (sig.equals(lastFileSig) && !lastFileMap.isEmpty()) {
            return lastFileMap;
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        JsonElement parsed = JsonParser.parseString(raw);
        if (!parsed.isJsonObject()) {
            throw new IllegalStateException("Invalid index.json");
        }
        Map<String, Integer> map = parseIndexObject(parsed.getAsJsonObject());
        lastFileSig = sig;
        lastFileMap = map;
        return map;
    }

    /** 与 aibot/src/web.js 相同的汇总规则：遍历 containers[].items 以及潜影盒内的 shulker 数组。 */
    private static Map<String, Integer> parseIndexObject(JsonObject root) {
        Map<String, Integer> result = new HashMap<>();
        JsonElement containersEl = root.get("containers");
        if (containersEl == null || !containersEl.isJsonObject()) {
            return result;
        }
        JsonObject containers = containersEl.getAsJsonObject();
        for (Map.Entry<String, JsonElement> entry : containers.entrySet()) {
            JsonElement val = entry.getValue();
            if (!val.isJsonObject()) {
                continue;
            }
            JsonObject container = val.getAsJsonObject();
            JsonElement unreachable = container.get("unreachable");
            if (unreachable != null && unreachable.isJsonPrimitive() && unreachable.getAsBoolean()) {
                continue;
            }
            JsonElement itemsEl = container.get("items");
            if (itemsEl == null || !itemsEl.isJsonArray()) {
                continue;
            }
            for (JsonElement itemEl : itemsEl.getAsJsonArray()) {
                if (!itemEl.isJsonObject()) {
                    continue;
                }
                JsonObject item = itemEl.getAsJsonObject();
                addItemCount(result, item);
                JsonElement shulkerEl = item.get("shulker");
                if (shulkerEl != null && shulkerEl.isJsonArray()) {
                    for (JsonElement innerEl : shulkerEl.getAsJsonArray()) {
                        if (innerEl.isJsonObject()) {
                            addItemCount(result, innerEl.getAsJsonObject());
                        }
                    }
                }
            }
        }
        return result;
    }

    private static void addItemCount(Map<String, Integer> map, JsonObject item) {
        JsonElement nameEl = item.get("name");
        JsonElement countEl = item.get("count");
        if (nameEl == null || nameEl.isJsonNull() || countEl == null || countEl.isJsonNull()) {
            return;
        }
        String key = normalizeKey(nameEl.getAsString());
        if (key.isEmpty()) {
            return;
        }
        int count = safeInt(countEl.getAsLong());
        if (count > 0) {
            map.merge(key, count, WarehouseStock::saturatingAdd);
        }
    }

    private static int safeInt(long value) {
        if (value <= 0L) {
            return 0;
        }
        return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    private static int saturatingAdd(int a, int b) {
        long sum = (long) a + b;
        return sum >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }
}
