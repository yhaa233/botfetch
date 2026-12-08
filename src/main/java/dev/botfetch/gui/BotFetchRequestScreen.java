package dev.botfetch.gui;

import dev.botfetch.BotFetchClient;
import dev.botfetch.BotFetchConfig;
import dev.botfetch.RequestDraft;
import dev.botfetch.RequestTracker;
import dev.botfetch.TargetPicker;
import dev.botfetch.WarehouseStock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 按 V 打开的请求界面：
 * <ul>
 *   <li>左侧：待请求清单 + 选中项数量编辑器（支持滚轮 ±1 / Shift ±10 / Ctrl ±64、手动输入和快捷加减）</li>
 *   <li>右侧：全物品搜索框，点击即可加入待请求清单</li>
 *   <li>右下角三个按钮：确认请求、暂存、清空/取消</li>
 * </ul>
 */
public final class BotFetchRequestScreen extends Screen {
    private static final int PAD = 12;
    private static final int HEADER_H = 42;
    private static final int FOOTER_H = 36;
    private static final int PANEL_GAP = 10;
    private static final int CART_ROW_H = 24;
    private static final int SEARCH_ROW_H = 22;
    private static final int EDITOR_H = 48;
    private static final int SCROLLBAR_GUTTER = 12;
    private static final int SCROLLBAR_W = 5;

    private static final int BG_SCREEN = 0xF0101113;
    private static final int BG_BAR = 0xFF1B1D21;
    private static final int BG_PANEL = 0xFF16181C;
    private static final int BG_EDITOR = 0xFF1E2127;
    private static final int BORDER = 0xFF3A3D42;
    private static final int PANEL_BORDER = 0xFF2D3138;

    private static final class CartEntry {
        final TargetPicker.Target target;
        int count;

        CartEntry(TargetPicker.Target target, int count) {
            this.target = target;
            this.count = count;
        }
    }

    private record CatalogItem(ItemStack stack, String itemId, String path, String displayName,
                               String nameLower, String idLower) {
    }

    /** 物品目录缓存（按游戏语言失效）。 */
    private static String cachedLanguage;
    private static List<CatalogItem> catalogCache = List.of();

    private final List<CartEntry> entries = new ArrayList<>();
    private final String aimedItemId;
    private int selectedIndex = -1;

    private String searchQuery = "";
    private List<CatalogItem> searchResults = List.of();

    private double cartScroll;
    private double searchScroll;
    private boolean draggingCartScroll;
    private boolean draggingSearchScroll;
    private double dragThumbOffset;

    private TextFieldWidget countField;
    private TextFieldWidget searchField;
    private boolean syncingCountField;

    private ButtonWidget btnMinus10;
    private ButtonWidget btnMinus1;
    private ButtonWidget btnPlus1;
    private ButtonWidget btnPlus10;
    private ButtonWidget btnPlus64;

    private ButtonWidget tasksButton;
    private ButtonWidget confirmButton;
    private ButtonWidget stashButton;
    private ButtonWidget clearCancelButton;

    // 布局缓存（随窗口大小重算）
    private int leftX;
    private int leftW;
    private int rightX;
    private int rightW;
    private int bodyTop;
    private int bodyBottom;
    private int cartListTop;
    private int cartListBottom;
    private int editorY;
    private int searchListTop;
    private int searchListBottom;

    private Text statusMessage;
    private int statusColor = 0xFF9AA0A6;
    private long statusUntil;
    private boolean initialFocusApplied;
    private long lastStockTimestamp;

    public BotFetchRequestScreen(TargetPicker.Target aimedTarget) {
        super(Text.translatable("gui.botfetch.request_screen.title"));
        this.aimedItemId = aimedTarget == null ? null : aimedTarget.itemId();

        // 1. 先载入已暂存的清单
        for (RequestTracker.Pending pending : RequestDraft.snapshot()) {
            entries.add(new CartEntry(pending.target(), clampCount(pending.count())));
        }

        // 2. 如果准星瞄准了方块/投影，自动带入或定位到已有项
        if (aimedTarget != null) {
            int existing = findEntryIndex(aimedTarget.itemId());
            if (existing >= 0) {
                selectedIndex = existing;
            } else {
                BotFetchConfig cfg = cfg();
                int initialCount = cfg == null ? 1 : clampCount(cfg.count);
                entries.add(new CartEntry(
                        new TargetPicker.Target(aimedTarget.stack().copy(), aimedTarget.itemId(), aimedTarget.projection()),
                        initialCount));
                selectedIndex = entries.size() - 1;
            }
        } else if (!entries.isEmpty()) {
            selectedIndex = entries.size() - 1;
        }
    }

    private static BotFetchConfig cfg() {
        return BotFetchClient.config;
    }

    private static int minCount() {
        BotFetchConfig c = cfg();
        return c == null ? 1 : Math.max(1, c.minCount);
    }

    private static int maxCount() {
        BotFetchConfig c = cfg();
        return c == null ? 9999 : Math.max(minCount(), c.maxCount);
    }

    private static int clampCount(int value) {
        return BotFetchConfig.clamp(value, minCount(), maxCount());
    }

    private int findEntryIndex(String itemId) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).target.itemId().equals(itemId)) {
                return i;
            }
        }
        return -1;
    }

    @Override
    protected void init() {
        ensureCatalog();
        WarehouseStock.refreshIfStale(5000L);
        lastStockTimestamp = WarehouseStock.lastSuccessAt();
        updateSearchResults();

        bodyTop = HEADER_H + 8;
        bodyBottom = height - FOOTER_H - 8;
        int totalW = Math.max(260, width - PAD * 2 - PANEL_GAP);
        leftW = Math.max(150, (int) (totalW * 0.56));
        rightW = Math.max(110, totalW - leftW);
        leftX = PAD;
        rightX = leftX + leftW + PANEL_GAP;

        editorY = Math.max(bodyTop + 44, bodyBottom - EDITOR_H);
        cartListTop = bodyTop + 22;
        cartListBottom = editorY - 2;

        searchListTop = bodyTop + 46;
        searchListBottom = bodyBottom - 4;

        initEditorWidgets();
        initSearchWidget();
        initFooterButtons();

        syncCountField(false);
        ensureSelectedVisible();

        if (!initialFocusApplied) {
            initialFocusApplied = true;
            if (selectedIndex >= 0 && countField != null) {
                setFocused(countField);
                countField.setSelectionStart(0);
                countField.setSelectionEnd(countField.getText().length());
            } else if (searchField != null) {
                setFocused(searchField);
            }
        }
    }

    private void initEditorWidgets() {
        btnMinus10 = null;
        btnMinus1 = null;
        btnPlus1 = null;
        btnPlus10 = null;
        btnPlus64 = null;

        int rowY = editorY + 23;
        int innerW = leftW - 12;
        int gap = 3;
        int inputW = Math.min(62, Math.max(44, innerW / 4));

        boolean showTens = innerW >= inputW + 26 + 22 + 22 + 26 + 30 + gap * 5;
        boolean showStack = innerW >= inputW + 22 + 22 + 30 + gap * 3;

        int totalControlsW = inputW + 22 + 22 + gap * 2;
        if (showTens) {
            totalControlsW += 26 + 26 + gap * 2;
        }
        if (showStack) {
            totalControlsW += 30 + gap;
        }
        int x = leftX + Math.max(6, (leftW - totalControlsW) / 2);

        if (showTens) {
            btnMinus10 = addDrawableChild(ButtonWidget.builder(Text.literal("-10"), b -> adjustSelected(-10))
                    .dimensions(x, rowY, 26, 20).build());
            x += 26 + gap;
        }

        btnMinus1 = addDrawableChild(ButtonWidget.builder(Text.literal("-"), b -> adjustSelected(-1))
                .dimensions(x, rowY, 22, 20).build());
        x += 22 + gap;

        countField = new TextFieldWidget(textRenderer, x, rowY, inputW, 20,
                Text.translatable("gui.botfetch.request_screen.count"));
        countField.setMaxLength(6);
        countField.setTextPredicate(s -> s.isEmpty() || isAllDigits(s));
        countField.setChangedListener(this::onCountFieldChanged);
        addDrawableChild(countField);
        x += inputW + gap;

        btnPlus1 = addDrawableChild(ButtonWidget.builder(Text.literal("+"), b -> adjustSelected(1))
                .dimensions(x, rowY, 22, 20).build());
        x += 22 + gap;

        if (showTens) {
            btnPlus10 = addDrawableChild(ButtonWidget.builder(Text.literal("+10"), b -> adjustSelected(10))
                    .dimensions(x, rowY, 26, 20).build());
            x += 26 + gap;
        }

        if (showStack) {
            btnPlus64 = addDrawableChild(ButtonWidget.builder(Text.literal("+64"), b -> adjustSelected(64))
                    .dimensions(x, rowY, 30, 20).build());
        }
    }

    private void initSearchWidget() {
        searchField = new TextFieldWidget(textRenderer, rightX + 6, bodyTop + 22, Math.max(60, rightW - 12), 18,
                Text.translatable("gui.botfetch.request_screen.search"));
        searchField.setMaxLength(64);
        searchField.setPlaceholder(Text.translatable("gui.botfetch.request_screen.search_placeholder")
                .formatted(Formatting.DARK_GRAY));
        searchField.setText(searchQuery);
        searchField.setChangedListener(text -> {
            searchQuery = text;
            searchScroll = 0;
            updateSearchResults();
        });
        addDrawableChild(searchField);
    }

    private void initFooterButtons() {
        Text tasksLabel = buildTasksButtonLabel();
        Text confirmLabel = Text.translatable("gui.botfetch.request_screen.confirm").formatted(Formatting.GREEN);
        Text stashLabel = Text.translatable("gui.botfetch.request_screen.stash").formatted(Formatting.YELLOW);
        Text clearLabel = Text.translatable("gui.botfetch.request_screen.clear_cancel").formatted(Formatting.RED);

        int tasksW = Math.max(66, textRenderer.getWidth(tasksLabel) + 14);
        int confirmW = Math.max(66, textRenderer.getWidth(confirmLabel) + 14);
        int stashW = Math.max(48, textRenderer.getWidth(stashLabel) + 14);
        int clearW = Math.max(66, textRenderer.getWidth(clearLabel) + 14);

        int gap = 6;
        int y = height - 28;
        int clearX = width - PAD - clearW;
        int stashX = clearX - gap - stashW;
        int confirmX = stashX - gap - confirmW;
        int tasksX = confirmX - gap - tasksW;

        tasksButton = addDrawableChild(ButtonWidget.builder(tasksLabel, b -> openTasksScreen())
                .dimensions(tasksX, y, tasksW, 20).build());
        confirmButton = addDrawableChild(ButtonWidget.builder(confirmLabel, b -> onConfirmRequest())
                .dimensions(confirmX, y, confirmW, 20).build());
        stashButton = addDrawableChild(ButtonWidget.builder(stashLabel, b -> onStash())
                .dimensions(stashX, y, stashW, 20).build());
        clearCancelButton = addDrawableChild(ButtonWidget.builder(clearLabel, b -> onClearAndCancel())
                .dimensions(clearX, y, clearW, 20).build());
    }

    private Text buildTasksButtonLabel() {
        int active = RequestTracker.activeTaskCount();
        if (active > 0) {
            return Text.translatable("gui.botfetch.request_screen.view_tasks_count", active)
                    .formatted(Formatting.AQUA);
        }
        if (RequestTracker.hasActiveTask()) {
            return Text.translatable("gui.botfetch.request_screen.view_tasks").formatted(Formatting.AQUA);
        }
        return Text.translatable("gui.botfetch.request_screen.view_tasks");
    }

    private void openTasksScreen() {
        commitCountField();
        if (client != null) {
            client.setScreen(new BotFetchTasksScreen(this));
        }
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private void onCountFieldChanged(String text) {
        if (syncingCountField || selectedIndex < 0 || selectedIndex >= entries.size()) {
            return;
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        try {
            long parsed = Long.parseLong(text);
            int clamped = clampCount((int) Math.min(Integer.MAX_VALUE, Math.max(1L, parsed)));
            entries.get(selectedIndex).count = clamped;
            if (parsed > maxCount()) {
                syncCountField(false);
            }
        } catch (NumberFormatException ignored) {
        }
    }

    /** 把输入框当前文本规整写回选中项（例如清空后恢复到当前合法数值）。 */
    private void commitCountField() {
        if (countField == null || selectedIndex < 0 || selectedIndex >= entries.size()) {
            return;
        }
        String text = countField.getText();
        if (text != null && !text.isEmpty()) {
            try {
                long parsed = Long.parseLong(text);
                entries.get(selectedIndex).count = clampCount((int) Math.min(Integer.MAX_VALUE, Math.max(1L, parsed)));
            } catch (NumberFormatException ignored) {
            }
        }
        entries.get(selectedIndex).count = clampCount(entries.get(selectedIndex).count);
        syncCountField(false);
    }

    private void syncCountField(boolean selectAll) {
        boolean hasSelection = selectedIndex >= 0 && selectedIndex < entries.size();
        if (btnMinus10 != null) btnMinus10.active = hasSelection;
        if (btnMinus1 != null) btnMinus1.active = hasSelection;
        if (btnPlus1 != null) btnPlus1.active = hasSelection;
        if (btnPlus10 != null) btnPlus10.active = hasSelection;
        if (btnPlus64 != null) btnPlus64.active = hasSelection;
        if (confirmButton != null) confirmButton.active = !entries.isEmpty();

        if (countField == null) {
            return;
        }
        syncingCountField = true;
        try {
            countField.setEditable(hasSelection);
            if (hasSelection) {
                String value = Integer.toString(entries.get(selectedIndex).count);
                countField.setText(value);
                if (selectAll) {
                    countField.setSelectionStart(0);
                    countField.setSelectionEnd(value.length());
                } else {
                    countField.setCursorToEnd(false);
                }
            } else {
                countField.setText("");
            }
        } finally {
            syncingCountField = false;
        }
    }

    private void selectEntry(int index, boolean focusCountAndSelectAll) {
        commitCountField();
        if (index < 0 || index >= entries.size()) {
            selectedIndex = entries.isEmpty() ? -1 : Math.min(selectedIndex, entries.size() - 1);
        } else {
            selectedIndex = index;
        }
        syncCountField(focusCountAndSelectAll);
        ensureSelectedVisible();
        if (focusCountAndSelectAll && countField != null && selectedIndex >= 0) {
            setFocused(countField);
        }
    }

    private void adjustSelected(int delta) {
        if (selectedIndex < 0 || selectedIndex >= entries.size()) {
            return;
        }
        commitCountField();
        CartEntry entry = entries.get(selectedIndex);
        long next = (long) entry.count + delta;
        entry.count = clampCount((int) Math.max(minCount(), Math.min(maxCount(), next)));
        syncCountField(false);
    }

    private void adjustSelectedByScroll(double verticalAmount) {
        if (selectedIndex < 0 || selectedIndex >= entries.size()) {
            return;
        }
        BotFetchConfig c = cfg();
        int baseStep = c == null ? 1 : Math.max(1, c.scrollStep);
        int shiftStep = c == null ? 10 : Math.max(1, c.scrollShiftStep);
        int step;
        if (isCtrlDown()) {
            step = 64;
        } else if (isShiftDown()) {
            step = shiftStep;
        } else {
            step = baseStep;
        }
        int delta = verticalAmount > 0.0D ? step : -step;
        adjustSelected(delta);
    }

    private void removeEntry(int index) {
        if (index < 0 || index >= entries.size()) {
            return;
        }
        entries.remove(index);
        if (entries.isEmpty()) {
            selectedIndex = -1;
        } else if (selectedIndex >= entries.size()) {
            selectedIndex = entries.size() - 1;
        } else if (selectedIndex > index) {
            selectedIndex--;
        }
        clampCartScroll();
        syncCountField(false);
    }

    private void addOrIncrementFromCatalog(CatalogItem item, int addAmount, boolean focusCount) {
        commitCountField();
        int existing = findEntryIndex(item.itemId());
        if (existing >= 0) {
            CartEntry entry = entries.get(existing);
            long next = (long) entry.count + addAmount;
            entry.count = clampCount((int) Math.min(maxCount(), next));
            selectedIndex = existing;
        } else {
            entries.add(new CartEntry(
                    new TargetPicker.Target(item.stack().copy(), item.itemId(), false),
                    clampCount(addAmount)));
            selectedIndex = entries.size() - 1;
        }
        ensureSelectedVisible();
        syncCountField(focusCount);
        if (focusCount && countField != null) {
            setFocused(countField);
        }
    }

    private void ensureSelectedVisible() {
        if (selectedIndex < 0) {
            return;
        }
        int viewH = Math.max(CART_ROW_H, cartListBottom - cartListTop);
        double rowTop = selectedIndex * CART_ROW_H;
        double rowBottom = rowTop + CART_ROW_H;
        if (rowTop < cartScroll) {
            cartScroll = rowTop;
        } else if (rowBottom > cartScroll + viewH) {
            cartScroll = rowBottom - viewH;
        }
        clampCartScroll();
    }

    private void clampCartScroll() {
        int maxScroll = Math.max(0, entries.size() * CART_ROW_H - Math.max(0, cartListBottom - cartListTop));
        cartScroll = clampDouble(cartScroll, 0.0D, maxScroll);
    }

    private List<RequestTracker.Pending> buildPendingList() {
        commitCountField();
        List<RequestTracker.Pending> list = new ArrayList<>();
        for (CartEntry entry : entries) {
            int count = clampCount(entry.count);
            if (count > 0) {
                list.add(new RequestTracker.Pending(entry.target, count));
            }
        }
        return list;
    }

    private int totalItemsCount() {
        int total = 0;
        for (CartEntry entry : entries) {
            total += entry.count;
        }
        return total;
    }

    // ---------------------------------------------------------------- 三个按钮行为

    private void onConfirmRequest() {
        List<RequestTracker.Pending> pending = buildPendingList();
        if (pending.isEmpty()) {
            setStatus(Text.translatable("gui.botfetch.request_screen.empty_error"), 0xFFFF6B6B);
            return;
        }
        BotFetchConfig c = cfg();
        if (c == null || client == null || client.getNetworkHandler() == null) {
            return;
        }
        if (RequestTracker.isBusy()) {
            setStatus(Text.translatable("message.botfetch.busy", c.botName), 0xFFFF6B6B);
            return;
        }

        if (pending.size() == 1) {
            RequestTracker.Pending single = pending.get(0);
            RequestTracker.begin(single.target(), single.count());
            BotFetchClient.chat(Text.translatable("message.botfetch.sent",
                    single.target().stack().getName(), single.count()));
        } else {
            int total = 0;
            for (RequestTracker.Pending p : pending) {
                total += p.count();
            }
            RequestTracker.beginBatch(pending);
            BotFetchClient.chat(Text.translatable("message.botfetch.batch_start", pending.size(), total));
        }
        RequestDraft.clear();
        close();
    }

    private void onStash() {
        List<RequestTracker.Pending> pending = buildPendingList();
        RequestDraft.replaceAll(pending);
        if (pending.isEmpty()) {
            BotFetchClient.chat(Text.translatable("message.botfetch.stash_empty"));
        } else {
            int total = 0;
            for (RequestTracker.Pending p : pending) {
                total += p.count();
            }
            BotFetchClient.chat(Text.translatable("message.botfetch.stashed", pending.size(), total));
        }
        close();
    }

    private void onClearAndCancel() {
        boolean hadAnything = !RequestDraft.isEmpty() || !entries.isEmpty();
        entries.clear();
        selectedIndex = -1;
        RequestDraft.clear();
        if (hadAnything) {
            BotFetchClient.chat(Text.translatable("message.botfetch.cleared"));
        }
        close();
    }

    private void setStatus(Text text, int color) {
        statusMessage = text;
        statusColor = color;
        statusUntil = System.currentTimeMillis() + 4000L;
    }

    // ---------------------------------------------------------------- 搜索目录

    private void ensureCatalog() {
        MinecraftClient mc = MinecraftClient.getInstance();
        String lang = mc.getLanguageManager() == null ? "" : mc.getLanguageManager().getLanguage();
        if (lang.equals(cachedLanguage) && !catalogCache.isEmpty()) {
            return;
        }
        List<CatalogItem> list = new ArrayList<>();
        for (Item item : Registries.ITEM) {
            if (item == Items.AIR) {
                continue;
            }
            ItemStack stack = new ItemStack(item);
            String id = Registries.ITEM.getId(item).toString();
            String path = Registries.ITEM.getId(item).getPath();
            String name = stack.getName().getString();
            list.add(new CatalogItem(
                    stack,
                    id,
                    path,
                    name,
                    name.toLowerCase(Locale.ROOT),
                    id.toLowerCase(Locale.ROOT)));
        }
        list.sort(Comparator.comparing(CatalogItem::displayName));
        catalogCache = list;
        cachedLanguage = lang;
    }

    @Override
    public void tick() {
        super.tick();
        if (tasksButton != null) {
            tasksButton.setMessage(buildTasksButtonLabel());
        }
        WarehouseStock.refreshIfStale(5000L);
        long ts = WarehouseStock.lastSuccessAt();
        if (ts != lastStockTimestamp) {
            lastStockTimestamp = ts;
            updateSearchResults();
        }
    }

    private void updateSearchResults() {
        String trimmed = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        boolean hasStock = WarehouseStock.hasData();
        Comparator<CatalogItem> stockComparator = (a, b) -> {
            int sa = WarehouseStock.getStock(a.itemId());
            int sb = WarehouseStock.getStock(b.itemId());
            if (sa != sb) {
                return Integer.compare(sb, sa);
            }
            return a.displayName().compareTo(b.displayName());
        };

        if (trimmed.isEmpty()) {
            if (hasStock) {
                List<CatalogItem> sorted = new ArrayList<>(catalogCache);
                sorted.sort(stockComparator);
                searchResults = sorted;
            } else {
                searchResults = catalogCache;
            }
            return;
        }
        String[] tokens = trimmed.split("\\s+");
        List<CatalogItem> exactOrPrefix = new ArrayList<>();
        List<CatalogItem> contains = new ArrayList<>();
        for (CatalogItem item : catalogCache) {
            boolean match = true;
            for (String token : tokens) {
                if (!item.nameLower().contains(token) && !item.idLower().contains(token)) {
                    match = false;
                    break;
                }
            }
            if (!match) {
                continue;
            }
            if (item.nameLower().startsWith(trimmed) || item.path().toLowerCase(Locale.ROOT).startsWith(trimmed)) {
                exactOrPrefix.add(item);
            } else {
                contains.add(item);
            }
        }
        if (hasStock) {
            exactOrPrefix.sort(stockComparator);
            contains.sort(stockComparator);
        }
        exactOrPrefix.addAll(contains);
        searchResults = exactOrPrefix;
    }

    // ---------------------------------------------------------------- 输入事件

    @Override
    public boolean mouseClicked(Click click, boolean doubled) {
        double mouseX = click.x();
        double mouseY = click.y();

        // 先让子控件（按钮、输入框）处理点击
        if (super.mouseClicked(click, doubled)) {
            if (countField != null && countField.isMouseOver(mouseX, mouseY) && countField.isFocused()) {
                countField.setSelectionStart(0);
                countField.setSelectionEnd(countField.getText().length());
            }
            return true;
        }

        // 左侧滚动条点击/拖拽（独立区域，绝不误触行内按钮）
        int cartMax = cartMaxScroll();
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT && cartMax > 0
                && isInside(mouseX, mouseY, cartRowRight(), cartListTop, leftX + leftW - 1 - cartRowRight(), cartListBottom - cartListTop)) {
            int trackY = cartListTop + 2;
            int trackH = Math.max(1, cartListBottom - cartListTop - 4);
            int contentH = entries.size() * CART_ROW_H;
            int thumbH = thumbHeight(trackH, contentH);
            int tY = thumbY(trackY, trackH, cartScroll, cartMax, thumbH);
            if (mouseY >= tY && mouseY <= tY + thumbH) {
                dragThumbOffset = mouseY - tY;
            } else {
                dragThumbOffset = thumbH / 2.0D;
                cartScroll = scrollFromMouseY(mouseY, trackY, trackH, cartMax, contentH, dragThumbOffset);
            }
            draggingCartScroll = true;
            return true;
        }

        // 左侧待请求清单点击（严格限定在滚动条左侧）
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT
                && isInside(mouseX, mouseY, leftX + 1, cartListTop, cartRowRight() - (leftX + 1), cartListBottom - cartListTop)) {
            int idx = cartIndexAt(mouseX, mouseY);
            if (idx >= 0 && idx < entries.size()) {
                int delX = cartRowRight() - 20;
                int rowY = (int) (cartListTop + idx * CART_ROW_H - cartScroll);
                if (isInside(mouseX, mouseY, delX, rowY + 3, 18, 18)) {
                    removeEntry(idx);
                } else {
                    selectEntry(idx, true);
                }
                return true;
            }
        }

        // 点击右侧标题栏手动刷新实时库存
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT
                && isInside(mouseX, mouseY, rightX + 1, bodyTop + 1, rightW - 2, 20)) {
            WarehouseStock.triggerRefresh();
            return true;
        }

        // 右侧滚动条点击/拖拽（独立区域，绝不误触添加按钮）
        int searchMax = searchMaxScroll();
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT && searchMax > 0
                && isInside(mouseX, mouseY, searchRowRight(), searchListTop, rightX + rightW - 1 - searchRowRight(), searchListBottom - searchListTop)) {
            int trackY = searchListTop + 2;
            int trackH = Math.max(1, searchListBottom - searchListTop - 4);
            int contentH = searchResults.size() * SEARCH_ROW_H;
            int thumbH = thumbHeight(trackH, contentH);
            int tY = thumbY(trackY, trackH, searchScroll, searchMax, thumbH);
            if (mouseY >= tY && mouseY <= tY + thumbH) {
                dragThumbOffset = mouseY - tY;
            } else {
                dragThumbOffset = thumbH / 2.0D;
                searchScroll = scrollFromMouseY(mouseY, trackY, trackH, searchMax, contentH, dragThumbOffset);
            }
            draggingSearchScroll = true;
            return true;
        }

        // 右侧搜索结果点击（严格限定在滚动条左侧）
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT
                && isInside(mouseX, mouseY, rightX + 1, searchListTop, searchRowRight() - (rightX + 1), searchListBottom - searchListTop)) {
            int idx = searchIndexAt(mouseX, mouseY);
            if (idx >= 0 && idx < searchResults.size()) {
                int addAmount = isShiftDown() ? 64 : 1;
                addOrIncrementFromCatalog(searchResults.get(idx), addAmount, false);
                return true;
            }
        }

        return false;
    }

    @Override
    public boolean mouseDragged(Click click, double deltaX, double deltaY) {
        if (draggingSearchScroll) {
            int max = searchMaxScroll();
            if (max > 0) {
                int trackY = searchListTop + 2;
                int trackH = Math.max(1, searchListBottom - searchListTop - 4);
                searchScroll = scrollFromMouseY(click.y(), trackY, trackH, max, searchResults.size() * SEARCH_ROW_H, dragThumbOffset);
            }
            return true;
        }
        if (draggingCartScroll) {
            int max = cartMaxScroll();
            if (max > 0) {
                int trackY = cartListTop + 2;
                int trackH = Math.max(1, cartListBottom - cartListTop - 4);
                cartScroll = scrollFromMouseY(click.y(), trackY, trackH, max, entries.size() * CART_ROW_H, dragThumbOffset);
            }
            return true;
        }
        return super.mouseDragged(click, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(Click click) {
        if (draggingCartScroll || draggingSearchScroll) {
            draggingCartScroll = false;
            draggingSearchScroll = false;
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (verticalAmount == 0.0D) {
            return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
        }

        // 1. 右侧搜索结果列表滚动
        if (isInside(mouseX, mouseY, rightX, searchListTop, rightW, searchListBottom - searchListTop)) {
            int maxScroll = Math.max(0, searchResults.size() * SEARCH_ROW_H - Math.max(0, searchListBottom - searchListTop));
            searchScroll = clampDouble(searchScroll - verticalAmount * SEARCH_ROW_H * 2.0D, 0.0D, maxScroll);
            return true;
        }

        // 2. 选中项数量编辑区：滚轮直接调数量
        if (isInside(mouseX, mouseY, leftX, editorY, leftW, EDITOR_H)) {
            adjustSelectedByScroll(verticalAmount);
            return true;
        }

        // 3. 左侧清单区域
        if (isInside(mouseX, mouseY, leftX, cartListTop, leftW, cartListBottom - cartListTop)) {
            int maxCartScroll = Math.max(0, entries.size() * CART_ROW_H - Math.max(0, cartListBottom - cartListTop));
            int hovered = cartIndexAt(mouseX, mouseY);
            boolean overQtyZone = mouseX >= leftX + leftW - 92;
            if (hovered >= 0 && (maxCartScroll == 0 || overQtyZone)) {
                selectEntry(hovered, false);
                adjustSelectedByScroll(verticalAmount);
                return true;
            }
            if (maxCartScroll > 0) {
                cartScroll = clampDouble(cartScroll - verticalAmount * CART_ROW_H, 0.0D, maxCartScroll);
                return true;
            }
            if (!entries.isEmpty()) {
                adjustSelectedByScroll(verticalAmount);
                return true;
            }
        }

        // 4. 其他区域（如屏幕中央刚按 V 打开时）：只要有选中项就直接调数量
        if (!entries.isEmpty()) {
            adjustSelectedByScroll(verticalAmount);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean keyPressed(KeyInput input) {
        int key = input.key();
        if (key == GLFW.GLFW_KEY_ESCAPE) {
            close();
            return true;
        }
        if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
            if (searchField != null && searchField.isFocused()) {
                if (!searchResults.isEmpty()) {
                    int addAmount = isShiftDown() ? 64 : 1;
                    addOrIncrementFromCatalog(searchResults.get(0), addAmount, true);
                }
                return true;
            }
            if (!entries.isEmpty()) {
                onConfirmRequest();
                return true;
            }
        }
        if ((key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_DOWN)
                && (searchField == null || !searchField.isFocused())
                && !entries.isEmpty()) {
            if (countField != null && countField.isFocused()) {
                adjustSelected(key == GLFW.GLFW_KEY_UP ? 1 : -1);
                return true;
            }
            int next = selectedIndex + (key == GLFW.GLFW_KEY_UP ? -1 : 1);
            next = Math.max(0, Math.min(entries.size() - 1, next));
            selectEntry(next, false);
            return true;
        }
        return super.keyPressed(input);
    }

    // ---------------------------------------------------------------- 渲染

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, width, height, BG_SCREEN);
        // Header
        context.fill(0, 0, width, HEADER_H, BG_BAR);
        context.fill(0, HEADER_H, width, HEADER_H + 1, BORDER);
        // Footer
        context.fill(0, height - FOOTER_H, width, height, BG_BAR);
        context.fill(0, height - FOOTER_H, width, height - FOOTER_H + 1, BORDER);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context, mouseX, mouseY, delta);
        drawHeader(context);
        ItemStack hoveredTooltipStack = drawLeftPanel(context, mouseX, mouseY);
        ItemStack searchTooltipStack = drawRightPanel(context, mouseX, mouseY);
        if (hoveredTooltipStack == null) {
            hoveredTooltipStack = searchTooltipStack;
        }
        super.render(context, mouseX, mouseY, delta);
        drawFooterStatus(context);
        if (hoveredTooltipStack != null && !hoveredTooltipStack.isEmpty()) {
            context.drawItemTooltip(textRenderer, hoveredTooltipStack, mouseX, mouseY);
        }
    }

    private void drawHeader(DrawContext context) {
        context.drawTextWithShadow(textRenderer, title, PAD, 9, 0xFFFFFFFF);
        Text summary = Text.translatable("gui.botfetch.request_screen.subtitle",
                entries.size(), totalItemsCount());
        context.drawTextWithShadow(textRenderer, summary, PAD, 25, 0xFF9AA0A6);
    }

    private ItemStack drawLeftPanel(DrawContext context, int mouseX, int mouseY) {
        // 面板框
        context.fill(leftX, bodyTop, leftX + leftW, bodyBottom, BG_PANEL);
        context.drawStrokedRectangle(leftX, bodyTop, leftW, bodyBottom - bodyTop, PANEL_BORDER);

        // 标题栏
        context.fill(leftX + 1, bodyTop + 1, leftX + leftW - 1, bodyTop + 21, 0xFF1D2026);
        context.fill(leftX + 1, bodyTop + 21, leftX + leftW - 1, bodyTop + 22, PANEL_BORDER);
        Text listHeader = Text.translatable("gui.botfetch.request_screen.cart_title", entries.size());
        context.drawTextWithShadow(textRenderer, listHeader, leftX + 8, bodyTop + 7, 0xFFE6E6E6);

        // 清单列表
        ItemStack tooltipStack = null;
        int viewH = Math.max(0, cartListBottom - cartListTop);
        context.enableScissor(leftX + 1, cartListTop, leftX + leftW - 1, cartListBottom);
        if (entries.isEmpty()) {
            Text emptyText = Text.translatable("gui.botfetch.request_screen.empty_hint");
            String fitted = fitText(emptyText.getString(), leftW - 16);
            int tx = leftX + (leftW - textRenderer.getWidth(fitted)) / 2;
            int ty = cartListTop + Math.max(8, (viewH - textRenderer.fontHeight) / 2);
            context.drawTextWithShadow(textRenderer, fitted, tx, ty, 0xFF7D8590);
        } else {
            int maxScroll = Math.max(0, entries.size() * CART_ROW_H - viewH);
            int rowRight = cartRowRight();
            for (int i = 0; i < entries.size(); i++) {
                int rowY = (int) (cartListTop + i * CART_ROW_H - cartScroll);
                if (rowY + CART_ROW_H < cartListTop || rowY > cartListBottom) {
                    continue;
                }
                CartEntry entry = entries.get(i);
                boolean selected = i == selectedIndex;
                boolean hovered = !draggingCartScroll && isInside(mouseX, mouseY, leftX + 1, Math.max(rowY, cartListTop),
                        rowRight - (leftX + 1), Math.min(rowY + CART_ROW_H, cartListBottom) - Math.max(rowY, cartListTop));

                int bg = selected ? 0x3A4A90E2 : (hovered ? 0x22FFFFFF : (i % 2 == 0 ? 0x10FFFFFF : 0x06FFFFFF));
                context.fill(leftX + 1, rowY, rowRight, rowY + CART_ROW_H - 1, bg);
                if (selected) {
                    context.fill(leftX + 1, rowY, leftX + 3, rowY + CART_ROW_H - 1, 0xFF5EA8FF);
                }

                // 物品图标
                int iconX = leftX + 6;
                int iconY = rowY + 4;
                context.drawItem(entry.target.stack(), iconX, iconY);
                if (hovered && isInside(mouseX, mouseY, iconX, iconY, 16, 16)) {
                    tooltipStack = entry.target.stack();
                }

                // 删除按钮 [×]
                int delX = rowRight - 20;
                int delY = rowY + 3;
                boolean delHover = hovered && isInside(mouseX, mouseY, delX, delY, 18, 18);
                context.fill(delX, delY, delX + 18, delY + 18, delHover ? 0xA0D94A4A : 0x30FFFFFF);
                context.drawTextWithShadow(textRenderer, "×", delX + 6, delY + 5, delHover ? 0xFFFFFFFF : 0xFFB0B6BE);

                // 数量胶囊
                String qtyStr = "×" + entry.count;
                int qtyW = Math.max(30, textRenderer.getWidth(qtyStr) + 10);
                int qtyX = delX - 4 - qtyW;
                int qtyY = rowY + 3;
                boolean qtyHover = hovered && isInside(mouseX, mouseY, qtyX, qtyY, qtyW, 18);
                context.fill(qtyX, qtyY, qtyX + qtyW, qtyY + 18,
                        selected || qtyHover ? 0xFF283546 : 0xFF23272E);
                context.drawStrokedRectangle(qtyX, qtyY, qtyW, 18,
                        selected || qtyHover ? 0xFF5EA8FF : 0xFF3A3F47);
                int qtyTextX = qtyX + (qtyW - textRenderer.getWidth(qtyStr)) / 2;
                context.drawTextWithShadow(textRenderer, qtyStr, qtyTextX, qtyY + 5, 0xFFFFD966);

                // 物品名
                int nameX = iconX + 20;
                int nameMaxW = Math.max(20, qtyX - nameX - 6);
                String name = entry.target.stack().getName().getString();
                if (aimedItemId != null && aimedItemId.equals(entry.target.itemId())) {
                    String tagged = name + " " + Text.translatable("gui.botfetch.request_screen.aimed_tag").getString();
                    if (textRenderer.getWidth(tagged) <= nameMaxW) {
                        name = tagged;
                    }
                }
                context.drawTextWithShadow(textRenderer, fitText(name, nameMaxW), nameX, rowY + 8,
                        selected ? 0xFFFFFFFF : 0xFFE0E4EA);
            }
            if (maxScroll > 0) {
                int barX = leftX + leftW - 8;
                boolean barHover = draggingCartScroll
                        || isInside(mouseX, mouseY, cartRowRight(), cartListTop, leftX + leftW - 1 - cartRowRight(), viewH);
                drawScrollbar(context, barX, cartListTop + 2, viewH - 4,
                        cartScroll, maxScroll, entries.size() * CART_ROW_H, barHover, draggingCartScroll);
            }
        }
        context.disableScissor();

        // 底部选中项编辑区
        context.fill(leftX + 1, editorY, leftX + leftW - 1, bodyBottom - 1, BG_EDITOR);
        context.fill(leftX + 1, editorY, leftX + leftW - 1, editorY + 1, PANEL_BORDER);
        if (selectedIndex >= 0 && selectedIndex < entries.size()) {
            CartEntry sel = entries.get(selectedIndex);
            context.drawItem(sel.target.stack(), leftX + 6, editorY + 3);
            int stock = WarehouseStock.getStock(sel.target.itemId());
            int rightReserve = 8;
            if (stock >= 0) {
                String stockLabel = Text.translatable("gui.botfetch.request_screen.stock_value",
                        formatStock(stock)).getString();
                int stockW = textRenderer.getWidth(stockLabel);
                int stockColor = sel.count > stock ? 0xFFFF8A65 : 0xFF7AA2FF;
                context.drawTextWithShadow(textRenderer, stockLabel, leftX + leftW - 8 - stockW, editorY + 7, stockColor);
                rightReserve = stockW + 14;
            }
            String label = sel.target.stack().getName().getString() + " (" + sel.target.itemId() + ")";
            context.drawTextWithShadow(textRenderer, fitText(label, leftW - 26 - rightReserve),
                    leftX + 26, editorY + 7, 0xFFE6E6E6);
        } else {
            Text none = Text.translatable("gui.botfetch.request_screen.no_selection");
            context.drawTextWithShadow(textRenderer, fitText(none.getString(), leftW - 16),
                    leftX + 8, editorY + 7, 0xFF7D8590);
        }
        return tooltipStack;
    }

    private ItemStack drawRightPanel(DrawContext context, int mouseX, int mouseY) {
        context.fill(rightX, bodyTop, rightX + rightW, bodyBottom, BG_PANEL);
        context.drawStrokedRectangle(rightX, bodyTop, rightW, bodyBottom - bodyTop, PANEL_BORDER);

        context.fill(rightX + 1, bodyTop + 1, rightX + rightW - 1, bodyTop + 20, 0xFF1D2026);
        context.fill(rightX + 1, bodyTop + 20, rightX + rightW - 1, bodyTop + 21, PANEL_BORDER);
        String stockStateText = null;
        int stockStateColor = 0xFF9AA0A6;
        if (WarehouseStock.hasData()) {
            stockStateText = Text.translatable("gui.botfetch.request_screen.stock_ready",
                    WarehouseStock.inStockTypes()).getString();
            stockStateColor = 0xFF7CFC00;
        } else if (WarehouseStock.isLoading()) {
            stockStateText = Text.translatable("gui.botfetch.request_screen.stock_loading").getString();
            stockStateColor = 0xFFFFD966;
        } else if (WarehouseStock.lastError() != null) {
            stockStateText = Text.translatable("gui.botfetch.request_screen.stock_offline").getString();
            stockStateColor = 0xFFFF6B6B;
        }
        int titleMaxW = rightW - 16;
        if (stockStateText != null) {
            int sw = textRenderer.getWidth(stockStateText);
            if (sw < rightW / 2) {
                context.drawTextWithShadow(textRenderer, stockStateText, rightX + rightW - 8 - sw, bodyTop + 6, stockStateColor);
                titleMaxW = rightW - 20 - sw;
            }
        }
        Text searchHeader = Text.translatable("gui.botfetch.request_screen.search_title");
        context.drawTextWithShadow(textRenderer, fitText(searchHeader.getString(), titleMaxW),
                rightX + 8, bodyTop + 6, 0xFFE6E6E6);

        ItemStack tooltipStack = null;
        int viewH = Math.max(0, searchListBottom - searchListTop);
        context.enableScissor(rightX + 1, searchListTop, rightX + rightW - 1, searchListBottom);
        if (searchResults.isEmpty()) {
            Text noMatch = Text.translatable("gui.botfetch.request_screen.no_results");
            String fitted = fitText(noMatch.getString(), rightW - 16);
            int tx = rightX + (rightW - textRenderer.getWidth(fitted)) / 2;
            int ty = searchListTop + Math.max(8, (viewH - textRenderer.fontHeight) / 2);
            context.drawTextWithShadow(textRenderer, fitted, tx, ty, 0xFF7D8590);
        } else {
            int maxScroll = searchMaxScroll();
            int rowRight = searchRowRight();
            int firstIndex = Math.max(0, (int) (searchScroll / SEARCH_ROW_H));
            int lastIndex = Math.min(searchResults.size() - 1, firstIndex + viewH / SEARCH_ROW_H + 2);
            for (int i = firstIndex; i <= lastIndex; i++) {
                int rowY = (int) (searchListTop + i * SEARCH_ROW_H - searchScroll);
                CatalogItem item = searchResults.get(i);
                boolean hovered = !draggingSearchScroll && isInside(mouseX, mouseY, rightX + 1, Math.max(rowY, searchListTop),
                        rowRight - (rightX + 1), Math.min(rowY + SEARCH_ROW_H, searchListBottom) - Math.max(rowY, searchListTop));

                int bg = hovered ? 0x2AFFFFFF : (i % 2 == 0 ? 0x0EFFFFFF : 0x04FFFFFF);
                context.fill(rightX + 1, rowY, rowRight, rowY + SEARCH_ROW_H - 1, bg);

                int iconX = rightX + 5;
                int iconY = rowY + 3;
                context.drawItem(item.stack(), iconX, iconY);
                if (hovered && isInside(mouseX, mouseY, iconX, iconY, 16, 16)) {
                    tooltipStack = item.stack();
                }

                int cartIdx = findEntryIndex(item.itemId());
                String badge = cartIdx >= 0 ? "×" + entries.get(cartIdx).count : "+";
                int badgeColor = cartIdx >= 0 ? 0xFF7CFC00 : (hovered ? 0xFF7CFC00 : 0xFF8B949E);
                int badgeW = textRenderer.getWidth(badge);
                int badgeX = rowRight - badgeW - 6;
                context.drawTextWithShadow(textRenderer, badge, badgeX, rowY + 7, badgeColor);

                int stock = WarehouseStock.getStock(item.itemId());
                int rightLimit = badgeX;
                if (stock >= 0) {
                    String stockText = formatStock(stock);
                    int stockW = textRenderer.getWidth(stockText);
                    int stockX = badgeX - 6 - stockW;
                    int stockColor = stock > 0 ? 0xFF7AA2FF : 0xFF5C6370;
                    context.drawTextWithShadow(textRenderer, stockText, stockX, rowY + 7, stockColor);
                    rightLimit = stockX;
                }

                int nameX = iconX + 20;
                int nameMaxW = Math.max(16, rightLimit - nameX - 6);
                int nameColor;
                if (hovered) {
                    nameColor = 0xFFFFFFFF;
                } else if (stock == 0) {
                    nameColor = 0xFF8B949E;
                } else {
                    nameColor = 0xFFD8DCE2;
                }
                context.drawTextWithShadow(textRenderer, fitText(item.displayName(), nameMaxW),
                        nameX, rowY + 7, nameColor);
            }
            if (maxScroll > 0) {
                int barX = rightX + rightW - 8;
                boolean barHover = draggingSearchScroll
                        || isInside(mouseX, mouseY, searchRowRight(), searchListTop, rightX + rightW - 1 - searchRowRight(), viewH);
                drawScrollbar(context, barX, searchListTop + 2, viewH - 4,
                        searchScroll, maxScroll, searchResults.size() * SEARCH_ROW_H, barHover, draggingSearchScroll);
            }
        }
        context.disableScissor();
        return tooltipStack;
    }

    private void drawScrollbar(DrawContext context, int x, int y, int trackH,
                               double scroll, int maxScroll, int contentH,
                               boolean hovered, boolean dragging) {
        if (trackH <= 8 || maxScroll <= 0 || contentH <= 0) {
            return;
        }
        context.fill(x, y, x + SCROLLBAR_W, y + trackH, hovered ? 0x40FFFFFF : 0x26FFFFFF);
        int thumbH = thumbHeight(trackH, contentH);
        int tY = thumbY(y, trackH, scroll, maxScroll, thumbH);
        int thumbColor = dragging ? 0xFFFFFFFF : (hovered ? 0xCCFFFFFF : 0x90FFFFFF);
        context.fill(x, tY, x + SCROLLBAR_W, tY + thumbH, thumbColor);
    }

    private static int thumbHeight(int trackH, int contentH) {
        if (trackH <= 0 || contentH <= 0) {
            return 16;
        }
        return Math.min(trackH, Math.max(16, (int) ((double) trackH * trackH / contentH)));
    }

    private static int thumbY(int trackY, int trackH, double scroll, int maxScroll, int thumbH) {
        if (maxScroll <= 0 || trackH <= thumbH) {
            return trackY;
        }
        return trackY + (int) Math.round((trackH - thumbH) * (scroll / maxScroll));
    }

    private static double scrollFromMouseY(double mouseY, int trackY, int trackH, int maxScroll, int contentH, double offset) {
        int thumbH = thumbHeight(trackH, contentH);
        int travel = trackH - thumbH;
        if (travel <= 0 || maxScroll <= 0) {
            return 0.0D;
        }
        double ratio = (mouseY - trackY - offset) / travel;
        return clampDouble(ratio * maxScroll, 0.0D, maxScroll);
    }

    private void drawFooterStatus(DrawContext context) {
        Text line;
        int color;
        if (statusMessage != null && System.currentTimeMillis() < statusUntil) {
            line = statusMessage;
            color = statusColor;
        } else {
            line = Text.translatable("gui.botfetch.request_screen.footer_hint");
            color = 0xFF9AA0A6;
        }
        int rightAnchor = tasksButton != null ? tasksButton.getX()
                : (confirmButton != null ? confirmButton.getX() : width - PAD);
        int maxW = Math.max(40, rightAnchor - PAD - 8);
        context.drawTextWithShadow(textRenderer, fitText(line.getString(), maxW), PAD, height - 22, color);
    }

    private int cartMaxScroll() {
        int viewH = Math.max(0, cartListBottom - cartListTop);
        return Math.max(0, entries.size() * CART_ROW_H - viewH);
    }

    private int searchMaxScroll() {
        int viewH = Math.max(0, searchListBottom - searchListTop);
        return Math.max(0, searchResults.size() * SEARCH_ROW_H - viewH);
    }

    private int cartRowRight() {
        int scrollbarReserve = cartMaxScroll() > 0 ? SCROLLBAR_GUTTER : 0;
        return leftX + leftW - 2 - scrollbarReserve;
    }

    private int searchRowRight() {
        int scrollbarReserve = searchMaxScroll() > 0 ? SCROLLBAR_GUTTER : 0;
        return rightX + rightW - 2 - scrollbarReserve;
    }

    private int cartIndexAt(double mouseX, double mouseY) {
        if (!isInside(mouseX, mouseY, leftX + 1, cartListTop, cartRowRight() - (leftX + 1), cartListBottom - cartListTop)) {
            return -1;
        }
        int idx = (int) ((mouseY - cartListTop + cartScroll) / CART_ROW_H);
        return idx >= 0 && idx < entries.size() ? idx : -1;
    }

    private int searchIndexAt(double mouseX, double mouseY) {
        if (!isInside(mouseX, mouseY, rightX + 1, searchListTop, searchRowRight() - (rightX + 1), searchListBottom - searchListTop)) {
            return -1;
        }
        int idx = (int) ((mouseY - searchListTop + searchScroll) / SEARCH_ROW_H);
        return idx >= 0 && idx < searchResults.size() ? idx : -1;
    }

    private String fitText(String text, int maxWidth) {
        if (maxWidth <= 0 || text == null || text.isEmpty()) {
            return "";
        }
        if (textRenderer.getWidth(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "…";
        int limit = maxWidth - textRenderer.getWidth(ellipsis);
        if (limit <= 0) {
            return ellipsis;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (textRenderer.getWidth(sb.toString() + c) > limit) {
                break;
            }
            sb.append(c);
        }
        return sb + ellipsis;
    }

    private static String formatStock(int count) {
        if (count >= 1_000_000) {
            return String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0D);
        }
        return Integer.toString(count);
    }

    private static boolean isInside(double x, double y, int left, int top, int w, int h) {
        return w > 0 && h > 0 && x >= left && x < left + w && y >= top && y < top + h;
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private boolean isShiftDown() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return InputUtil.isKeyPressed(mc.getWindow(), GLFW.GLFW_KEY_LEFT_SHIFT)
                || InputUtil.isKeyPressed(mc.getWindow(), GLFW.GLFW_KEY_RIGHT_SHIFT);
    }

    private boolean isCtrlDown() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return InputUtil.isKeyPressed(mc.getWindow(), GLFW.GLFW_KEY_LEFT_CONTROL)
                || InputUtil.isKeyPressed(mc.getWindow(), GLFW.GLFW_KEY_RIGHT_CONTROL);
    }

    @Override
    public void close() {
        BotFetchClient.resetKeyState();
        super.close();
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
