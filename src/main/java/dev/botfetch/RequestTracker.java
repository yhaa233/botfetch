package dev.botfetch;

import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 请求的生命周期：发出 → 等 996_bot 私聊回复 → 解析假人名字 → kill + spawn 到身边。
 *
 * <p>机器人有两种完成回复，且都可能列出多个假人（qyb_botyong 满了会用 SF_1…）：</p>
 * <pre>
 * 取到 1728/1728 个 黏性活塞，来自 3 个箱子，已放到假人 qyb_botyong、SF_1 身上，用时 6s
 * 完成：取盒 2 个，零头装盒 59 件，交给假人 qyb_botyong、SF_1，共 2 个盒子
 * </pre>
 *
 * <p>回复里出现几个假人，就把几个全部 kill + spawn 到玩家脚下（命令同一瞬间发）。</p>
 */
public final class RequestTracker {
    public enum State {
        IDLE, WAITING, SUMMONING
    }

    public enum TaskStatus {
        RUNNING, RETRYING, QUEUED, DONE, FAILED
    }

    /** 队列里的一项。 */
    public record Pending(TargetPicker.Target target, int count) {
    }

    /** 任务查看界面的单行快照。 */
    public record TaskRow(TargetPicker.Target target, int count, TaskStatus status) {
    }

    /** 当前任务总览快照。 */
    public record TaskSnapshot(
            State state,
            boolean active,
            boolean batch,
            int batchOk,
            int batchFail,
            int remainingCount,
            long elapsedMillis,
            int retrySeconds,
            int retryAttempt,
            List<String> summonNames,
            List<TaskRow> rows) {
    }

    /** find 的完成回复。 */
    private static final Pattern SUCCESS = Pattern.compile(
            "取到\\s*(\\d+)\\s*/\\s*(\\d+)\\s*个\\s*([^，,]+)[，,]\\s*来自\\s*(\\d+)\\s*个箱(?:子)?");
    /** findbox 的完成回复。 */
    private static final Pattern FINDBOX_SUCCESS = Pattern.compile("完成：取盒\\s*(\\d+)\\s*个");
    /** 只认这两种假人名：qyb_botyong 和 SF_1~SF_99；括号里的件数等一律忽略。 */
    private static final Pattern FAKE_NAME = Pattern.compile(
            "(?<![A-Za-z0-9_])(qyb_botyong|SF_(?:[1-9]|[1-9][0-9]))(?![A-Za-z0-9_])",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FAILURE = Pattern.compile("没取到|正在忙「|索引是空的|仓库里没有");
    private static final Pattern BUSY = Pattern.compile("正在忙「");
    private static final int BUSY_RETRIES = 3;
    private static final int BUSY_RETRY_TICKS = 100;
    /** 机器人投递失败时会把 "drop-fallback" 之类当成假人名，别去 kill 它。 */
    private static final Set<String> NOT_A_PLAYER =
            Set.of("drop-fallback", "drop", "chest", "failed", "none", "fakeplayer");

    private static State state = State.IDLE;
    private static TargetPicker.Target target;
    private static int count = 1;
    private static long sentAt;
    private static List<String> fakeNames = List.of();

    private static final Deque<Pending> QUEUE = new ArrayDeque<>();
    private static final List<TaskRow> SESSION_HISTORY = new ArrayList<>();
    private static boolean batch;
    private static int batchIndex;
    private static int batchTotal;
    private static int batchOk;
    private static int batchFail;
    /** 整个批量过程中出现过的假人（最后一个任务结束后一起召唤）。 */
    private static final LinkedHashSet<String> batchFakeNames = new LinkedHashSet<>();

    /** HTTP 整批提交模式（由 996_bot 统一分发给 996_bot + z1~z10 并行执行）。 */
    private static final ConcurrentLinkedQueue<Runnable> MAIN_ACTIONS = new ConcurrentLinkedQueue<>();
    private static boolean httpBatchMode;
    private static String remoteJobId;
    private static int remotePollTicks;
    private static final Map<String, TargetPicker.Target> remoteTargetMap = new HashMap<>();
    private static List<TaskRow> remoteRows = List.of();
    private static List<Pending> fallbackQueueCopy = List.of();

    private static List<String> summonNames = List.of();
    private static int summonTicks;

    private static Pending retryPending;
    private static int retryTicks;
    private static int retryCount;

    private static Text notice;
    private static int noticeColor = 0xFFFFFF;
    private static long noticeUntil;

    private RequestTracker() {
    }

    public static State state() {
        return state;
    }

    public static boolean isBusy() {
        return state == State.WAITING || retryPending != null;
    }

    /** 当前是否有正在执行、重试中、排队中或召唤中的任务。 */
    public static boolean hasActiveTask() {
        return state != State.IDLE || retryPending != null || !QUEUE.isEmpty();
    }

    /** 剩余未完成任务数（含正在执行/重试中 + 队列等待中）。 */
    public static int activeTaskCount() {
        if (httpBatchMode && state == State.WAITING) {
            int rem = 0;
            for (TaskRow row : remoteRows) {
                if (row.status() == TaskStatus.RUNNING || row.status() == TaskStatus.QUEUED || row.status() == TaskStatus.RETRYING) {
                    rem++;
                }
            }
            return Math.max(rem, remoteRows.isEmpty() ? batchTotal : 0);
        }
        int active = QUEUE.size();
        if (state == State.WAITING && target != null) {
            active++;
        } else if (retryPending != null) {
            active++;
        }
        return active;
    }

    /** 构造给「查看任务」界面渲染用的实时快照。 */
    public static TaskSnapshot snapshot() {
        List<TaskRow> rows = new ArrayList<>();
        if (httpBatchMode && state == State.WAITING && !remoteRows.isEmpty()) {
            rows.addAll(remoteRows);
        } else {
            if (state == State.WAITING && target != null) {
                rows.add(new TaskRow(target, count, TaskStatus.RUNNING));
            } else if (retryPending != null) {
                rows.add(new TaskRow(retryPending.target(), retryPending.count(), TaskStatus.RETRYING));
            }
            for (Pending p : QUEUE) {
                rows.add(new TaskRow(p.target(), p.count(), TaskStatus.QUEUED));
            }
            for (int i = SESSION_HISTORY.size() - 1; i >= 0; i--) {
                rows.add(SESSION_HISTORY.get(i));
            }
        }
        long elapsed = (state == State.WAITING && sentAt > 0L)
                ? Math.max(0L, System.currentTimeMillis() - sentAt)
                : 0L;
        int retrySec = retryTicks > 0 ? Math.max(1, (retryTicks + 19) / 20) : 0;
        return new TaskSnapshot(
                state,
                hasActiveTask(),
                batch,
                batchOk,
                batchFail,
                activeTaskCount(),
                elapsed,
                retrySec,
                retryCount,
                List.copyOf(summonNames),
                List.copyOf(rows));
    }

    /** 取消正在进行的任务与全部排队项，并在需要时通知机器人 stop。 */
    public static boolean cancelAll() {
        boolean hadActive = hasActiveTask();
        boolean shouldStopBot = state == State.WAITING || retryPending != null;
        boolean wasHttpBatch = httpBatchMode;
        QUEUE.clear();
        SESSION_HISTORY.clear();
        clearRetry();
        httpBatchMode = false;
        remoteJobId = null;
        remotePollTicks = 0;
        remoteRows = List.of();
        remoteTargetMap.clear();
        fallbackQueueCopy = List.of();
        state = State.IDLE;
        target = null;
        count = 1;
        sentAt = 0L;
        batch = false;
        batchIndex = 0;
        batchTotal = 0;
        batchOk = 0;
        batchFail = 0;
        fakeNames = List.of();
        batchFakeNames.clear();
        summonNames = List.of();
        summonTicks = 0;

        if (hadActive) {
            BotFetchConfig cfg = BotFetchClient.config;
            if (wasHttpBatch && cfg != null && cfg.stockApiUrl != null && !cfg.stockApiUrl.isBlank()) {
                BatchApiClient.cancelBatchAsync(cfg.stockApiUrl);
            }
            if (shouldStopBot && cfg != null && cfg.stopCommand != null && !cfg.stopCommand.isBlank()) {
                BotFetchClient.sendCommand(cfg.stopCommand.replace("{bot}", cfg.botName));
            }
            Text msg = Text.translatable("message.botfetch.cancelled");
            setNotice(msg, 0xFFFF8A65, 4000);
            BotFetchClient.chat(msg);
        }
        return hadActive;
    }

    public static TargetPicker.Target target() {
        return target;
    }

    public static int count() {
        return count;
    }

    public static boolean isBatch() {
        return batch;
    }

    /** 单条请求。 */
    public static void begin(TargetPicker.Target requested, int amount) {
        QUEUE.clear();
        SESSION_HISTORY.clear();
        httpBatchMode = false;
        remoteJobId = null;
        remoteRows = List.of();
        remoteTargetMap.clear();
        fallbackQueueCopy = List.of();
        batch = false;
        batchIndex = 0;
        batchTotal = 0;
        batchOk = 0;
        batchFail = 0;
        batchFakeNames.clear();
        clearRetry();
        send(requested, amount);
    }

    /**
     * 批量请求：大件优先排序。
     * 优先通过 HTTP /api/batch 一次性把整份清单发给 996_bot（由 996_bot 统一拆分，>10 种或 >10000 件自动上线 z1~z10 协同）；
     * 若 HTTP 不可达则自动无缝回退到逐条私聊发送。
     */
    public static void beginBatch(List<Pending> items) {
        QUEUE.clear();
        SESSION_HISTORY.clear();
        httpBatchMode = false;
        remoteJobId = null;
        remotePollTicks = 0;
        remoteRows = List.of();
        remoteTargetMap.clear();
        fallbackQueueCopy = List.of();

        List<Pending> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparingInt(Pending::count).reversed());

        batch = true;
        batchIndex = 0;
        batchTotal = sorted.size();
        batchOk = 0;
        batchFail = 0;
        batchFakeNames.clear();
        clearRetry();

        BotFetchConfig cfg = BotFetchClient.config;
        String apiUrl = cfg == null || cfg.stockApiUrl == null ? "" : cfg.stockApiUrl.trim();
        if (!apiUrl.isEmpty() && !sorted.isEmpty()) {
            httpBatchMode = true;
            state = State.WAITING;
            target = sorted.get(0).target();
            count = sorted.get(0).count();
            sentAt = System.currentTimeMillis();
            fallbackQueueCopy = List.copyOf(sorted);
            List<TaskRow> initRows = new ArrayList<>();
            for (Pending p : sorted) {
                remoteTargetMap.put(WarehouseStock.normalizeKey(p.target().itemId()), p.target());
                initRows.add(new TaskRow(p.target(), p.count(), TaskStatus.QUEUED));
            }
            remoteRows = initRows;

            MinecraftClient mc = MinecraftClient.getInstance();
            String requester = (mc != null && mc.player != null) ? mc.player.getName().getString() : "";
            BatchApiClient.submitBatchAsync(apiUrl, requester, sorted, res -> MAIN_ACTIONS.add(() -> onHttpBatchSubmitted(res)));
            return;
        }

        QUEUE.addAll(sorted);
        sendNext();
    }

    private static void onHttpBatchSubmitted(BatchApiClient.SubmitResult res) {
        if (!httpBatchMode || state != State.WAITING) {
            return;
        }
        if (res.ok()) {
            remoteJobId = res.jobId();
            remotePollTicks = 15;
            if (res.useSwarm()) {
                BotFetchClient.chat(Text.literal("§b[BotFetch] 已触发集群协同，996_bot 将自动上线 z1~z10 分发取货"));
            }
            return;
        }
        if (res.fallbackToWhisper()) {
            BotFetchClient.LOGGER.info("[BotFetch] HTTP 批量接口不可用（{}），回退逐条私聊下单", res.error());
            List<Pending> fallback = fallbackQueueCopy;
            httpBatchMode = false;
            remoteJobId = null;
            remoteRows = List.of();
            fallbackQueueCopy = List.of();
            QUEUE.clear();
            QUEUE.addAll(fallback);
            sendNext();
            return;
        }
        // 明确业务拒绝（如机器人正忙 409 / 无权限 403）
        httpBatchMode = false;
        remoteJobId = null;
        remoteRows = List.of();
        fallbackQueueCopy = List.of();
        state = State.IDLE;
        batch = false;
        Text errText = Text.literal("§c[BotFetch] 批量下单被拒绝：" + (res.error() == null ? "未知错误" : res.error()));
        setNotice(errText, 0xFF6B6B, 4000);
        BotFetchClient.chat(errText);
    }

    private static void onHttpBatchStatus(BatchApiClient.RemoteStatus st) {
        if (!httpBatchMode || state != State.WAITING || st == null) {
            return;
        }
        if (remoteJobId != null && !remoteJobId.isEmpty() && st.jobId() != null && !st.jobId().isEmpty()
                && !remoteJobId.equals(st.jobId())) {
            return;
        }
        List<TaskRow> rows = new ArrayList<>();
        for (BatchApiClient.RemoteItem it : st.items()) {
            TargetPicker.Target t = remoteTargetMap.get(WarehouseStock.normalizeKey(it.item()));
            if (t == null) {
                continue;
            }
            TaskStatus ts = switch (it.status()) {
                case "running" -> TaskStatus.RUNNING;
                case "done" -> TaskStatus.DONE;
                case "failed" -> TaskStatus.FAILED;
                default -> TaskStatus.QUEUED;
            };
            rows.add(new TaskRow(t, it.count(), ts));
        }
        if (!rows.isEmpty()) {
            remoteRows = rows;
        }
        batchOk = st.okCount();
        batchFail = st.failCount();
        batchIndex = Math.min(batchTotal, batchOk + batchFail + (st.remainingCount() > 0 ? 1 : 0));

        if (!st.active() && ("done".equals(st.state()) || "failed".equals(st.state()) || "cancelled".equals(st.state()))) {
            httpBatchMode = false;
            remoteJobId = null;
            remotePollTicks = 0;
            fallbackQueueCopy = List.of();
            SESSION_HISTORY.clear();
            for (int i = remoteRows.size() - 1; i >= 0; i--) {
                SESSION_HISTORY.add(remoteRows.get(i));
            }
            remoteRows = List.of();
            state = State.IDLE;
            if ("cancelled".equals(st.state())) {
                batch = false;
                return;
            }
            List<String> resolved = resolveNames(st.recipients());
            if (!resolved.isEmpty()) {
                batchFakeNames.addAll(resolved);
            }
            finishBatch();
        }
    }

    private static void clearRetry() {
        retryPending = null;
        retryTicks = 0;
        retryCount = 0;
    }

    private static void send(TargetPicker.Target requested, int amount) {
        BotFetchConfig cfg = BotFetchClient.config;
        if (cfg == null) {
            return;
        }
        state = State.WAITING;
        target = requested;
        count = amount;
        sentAt = System.currentTimeMillis();
        fakeNames = List.of();
        String command = cfg.requestCommand
                .replace("{bot}", cfg.botName)
                .replace("{item}", requested.itemId())
                .replace("{count}", Integer.toString(amount));
        BotFetchClient.sendCommand(command);
    }

    private static void sendNext() {
        Pending next = QUEUE.poll();
        if (next == null) {
            finishBatch();
            return;
        }
        batchIndex = batchTotal - QUEUE.size();
        send(next.target(), next.count());
    }

    private static void setNotice(Text text, int color, long millis) {
        notice = text;
        noticeColor = color;
        noticeUntil = System.currentTimeMillis() + millis;
    }

    public static void tick() {
        Runnable action;
        while ((action = MAIN_ACTIONS.poll()) != null) {
            action.run();
        }
        BotFetchConfig cfg = BotFetchClient.config;
        if (cfg == null) {
            return;
        }
        if (httpBatchMode && state == State.WAITING && remoteJobId != null) {
            if (--remotePollTicks <= 0) {
                remotePollTicks = 20;
                BatchApiClient.pollStatusAsync(cfg.stockApiUrl, st -> MAIN_ACTIONS.add(() -> onHttpBatchStatus(st)));
            }
        }
        if (retryTicks > 0 && state == State.IDLE) {
            if (--retryTicks == 0) {
                Pending pending = retryPending;
                retryPending = null;
                if (pending != null) {
                    send(pending.target(), pending.count());
                }
            }
        }
        if (state == State.WAITING && System.currentTimeMillis() - sentAt > cfg.replyTimeoutSeconds * 1000L) {
            boolean wasBatch = batch;
            if (httpBatchMode) {
                httpBatchMode = false;
                remoteJobId = null;
                remoteRows = List.of();
                fallbackQueueCopy = List.of();
            } else if (target != null) {
                SESSION_HISTORY.add(new TaskRow(target, count, TaskStatus.FAILED));
            }
            QUEUE.clear();
            batch = false;
            state = State.IDLE;
            Text text = Text.translatable("message.botfetch.timeout", cfg.replyTimeoutSeconds);
            setNotice(text, 0xFF6B6B, 4000);
            BotFetchClient.chat(text);
            if (wasBatch) {
                BotFetchClient.chat(Text.translatable("message.botfetch.batch_aborted"));
            }
        }
        if (state == State.SUMMONING && summonTicks-- <= 0) {
            List<String> names = summonNames;
            summonNames = List.of();
            state = State.IDLE;
            if (!names.isEmpty()) {
                // 全部同一瞬间发
                for (String name : names) {
                    BotFetchClient.sendCommand(cfg.spawnCommand.replace("{fake}", name));
                }
                Text text = summary("message.botfetch.summoned", names);
                BotFetchClient.chat(text);
                setNotice(text, 0x7CFC00, 5000);
            }
        }
    }

    /** 所有聊天消息都会进来，这里只认机器人那两句完成回复。 */
    public static void onChat(Text message) {
        if (state != State.WAITING) {
            return;
        }
        if (httpBatchMode) {
            // HTTP 整批模式下由 /api/batch/status 统一驱动完成与召唤；收到批量完成私聊时立刻触发一次拉取加快响应
            String text = message.getString();
            if (text != null && text.contains("批量完成")) {
                remotePollTicks = 0;
            }
            return;
        }
        String text = message.getString().replace('\n', ' ').replace('\r', ' ').trim();

        boolean find = SUCCESS.matcher(text).find();
        boolean findbox = FINDBOX_SUCCESS.matcher(text).find();
        if (find || findbox) {
            advance(resolveNames(parseFakeNames(text)), true);
            return;
        }

        Matcher failure = FAILURE.matcher(text);
        if (failure.find()) {
            if (BUSY.matcher(text).find() && retryCount < BUSY_RETRIES) {
                // 机器人正忙：保留这条请求，过几秒重发，别当成失败
                retryCount++;
                retryPending = new Pending(target, count);
                retryTicks = BUSY_RETRY_TICKS;
                state = State.IDLE;
                BotFetchClient.chat(Text.translatable("message.botfetch.retry",
                        BUSY_RETRY_TICKS / 20, retryCount));
                return;
            }
            advance(List.of(), false);
        }
    }

    /** 从回复里扫出所有白名单假人名（按出现顺序去重）。 */
    static List<String> parseFakeNames(String text) {
        List<String> names = new ArrayList<>();
        Matcher matcher = FAKE_NAME.matcher(text);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /** 过滤掉 "drop-fallback" 之类的伪名字；回复里完全没写假人时才用配置兜底。 */
    private static List<String> resolveNames(List<String> parsed) {
        List<String> out = new ArrayList<>();
        for (String name : parsed) {
            if (name == null || name.isBlank()) {
                continue;
            }
            if (NOT_A_PLAYER.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (!out.contains(name)) {
                out.add(name);
            }
        }
        if (out.isEmpty() && parsed.isEmpty()) {
            BotFetchConfig cfg = BotFetchClient.config;
            String fallback = cfg == null || cfg.fallbackFakePlayer == null ? "" : cfg.fallbackFakePlayer.trim();
            if (!fallback.isEmpty()) {
                out.add(fallback);
            }
        }
        return out;
    }

    private static void advance(List<String> names, boolean ok) {
        TargetPicker.Target finishedTarget = target;
        int finishedCount = count;
        state = State.IDLE;
        if (finishedTarget != null) {
            SESSION_HISTORY.add(new TaskRow(finishedTarget, finishedCount,
                    ok ? TaskStatus.DONE : TaskStatus.FAILED));
        }
        if (ok) {
            retryCount = 0;
            batchOk++;
            if (!names.isEmpty()) {
                fakeNames = names;
                batchFakeNames.addAll(names);
            }
        } else {
            batchFail++;
        }
        if (!QUEUE.isEmpty()) {
            sendNext();
            return;
        }
        finishBatch();
    }

    private static void finishBatch() {
        boolean wasBatch = batch;
        batch = false;
        if (wasBatch) {
            BotFetchClient.chat(Text.translatable("message.botfetch.batch_done", batchOk, batchFail));
        }
        setNotice(Text.translatable("message.botfetch.done"), 0x7CFC00, 4000);

        BotFetchConfig cfg = BotFetchClient.config;
        List<String> names = new ArrayList<>(batchFakeNames);
        batchFakeNames.clear();
        fakeNames = List.of();
        if (cfg == null || !cfg.summonEnabled || names.isEmpty()) {
            return;
        }
        state = State.SUMMONING;
        summonNames = names;
        summonTicks = Math.max(1, cfg.summonDelayTicks);
        for (String name : names) {
            BotFetchClient.sendCommand(cfg.killCommand.replace("{fake}", name));
        }
        BotFetchClient.chat(summary("message.botfetch.summoning", names));
    }

    private static Text summary(String key, List<String> names) {
        String joined = String.join("、", names);
        if (names.size() == 1) {
            return Text.translatable(key, joined);
        }
        return Text.translatable(key + ".multi", names.size(), joined);
    }

    /** HUD 第二行。 */
    public static Text statusText() {
        BotFetchConfig cfg = BotFetchClient.config;
        if (notice != null && System.currentTimeMillis() < noticeUntil) {
            return notice;
        }
        if (retryTicks > 0) {
            return Text.translatable("hud.botfetch.retry");
        }
        if (batch && state == State.WAITING) {
            return Text.translatable("hud.botfetch.batch", batchIndex, batchTotal);
        }
        return switch (state) {
            case WAITING -> Text.translatable("hud.botfetch.waiting",
                    cfg == null ? "996_bot" : cfg.botName);
            case SUMMONING -> Text.translatable("hud.botfetch.summoning",
                    String.join("、", summonNames));
            default -> Text.empty();
        };
    }

    public static int statusColor() {
        if (notice != null && System.currentTimeMillis() < noticeUntil) {
            return noticeColor;
        }
        return switch (state) {
            case WAITING -> 0xFFD966;
            case SUMMONING -> 0x7CFC00;
            default -> 0xA0A0A0;
        };
    }

    /** 是否有还没过期的提示（完成/失败/超时）。 */
    public static boolean hasNotice() {
        return notice != null && System.currentTimeMillis() < noticeUntil;
    }

    /** HUD 上显示的目标：等待中显示上次请求的，否则显示当前瞄准的。 */
    public static TargetPicker.Target displayTarget() {
        if (state != State.IDLE) {
            return target;
        }
        return TargetPicker.current();
    }

    public static int displayCount() {
        if (state != State.IDLE && target != null) {
            return count;
        }
        BotFetchConfig cfg = BotFetchClient.config;
        return cfg == null ? 1 : cfg.count;
    }

    /** 供批量请求组装数据用。 */
    public static List<Pending> toPending(List<LitematicaMaterials.Need> needs) {
        List<Pending> list = new ArrayList<>();
        for (LitematicaMaterials.Need need : needs) {
            int amount = BotFetchConfig.clamp(need.missing(), 1, Integer.MAX_VALUE);
            list.add(new Pending(new TargetPicker.Target(need.stack(), need.itemId(), false), amount));
        }
        return list;
    }
}
