package dev.botfetch.gui;

import dev.botfetch.BotFetchClient;
import dev.botfetch.BotFetchConfig;
import dev.botfetch.RequestTracker;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.input.KeyInput;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.lwjgl.glfw.GLFW;

import java.util.List;

/**
 * 查看正在进行的请求任务界面：
 * <ul>
 *   <li>实时展示当前执行中、等待重试、排队中以及本轮已完成/失败的任务</li>
 *   <li>右下角提供「取消任务」按钮（清空队列并向机器人发送 stop）</li>
 *   <li>按 Esc 返回上一页（请求清单界面）</li>
 * </ul>
 */
public final class BotFetchTasksScreen extends Screen {
    private static final int PAD = 12;
    private static final int HEADER_H = 42;
    private static final int FOOTER_H = 36;
    private static final int ROW_H = 26;
    private static final int SCROLLBAR_GUTTER = 12;
    private static final int SCROLLBAR_W = 5;

    private static final int BG_SCREEN = 0xF0101113;
    private static final int BG_BAR = 0xFF1B1D21;
    private static final int BG_PANEL = 0xFF16181C;
    private static final int BORDER = 0xFF3A3D42;
    private static final int PANEL_BORDER = 0xFF2D3138;

    private final Screen parent;

    private ButtonWidget cancelTaskButton;

    private int panelX;
    private int panelW;
    private int panelTop;
    private int panelBottom;
    private int listTop;
    private int listBottom;

    private double scroll;
    private boolean draggingScroll;
    private double dragThumbOffset;

    public BotFetchTasksScreen(Screen parent) {
        super(Text.translatable("gui.botfetch.tasks_screen.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        panelX = PAD;
        panelW = Math.max(200, width - PAD * 2);
        panelTop = HEADER_H + 8;
        panelBottom = height - FOOTER_H - 8;
        listTop = panelTop + 22;
        listBottom = panelBottom - 2;

        Text cancelLabel = Text.translatable("gui.botfetch.tasks_screen.cancel_task").formatted(Formatting.RED);
        int cancelW = Math.max(76, textRenderer.getWidth(cancelLabel) + 16);
        cancelTaskButton = addDrawableChild(ButtonWidget.builder(cancelLabel, button -> onCancelTask())
                .dimensions(width - PAD - cancelW, height - 28, cancelW, 20).build());
        syncButtonState();
    }

    @Override
    public void tick() {
        super.tick();
        syncButtonState();
    }

    private void syncButtonState() {
        if (cancelTaskButton != null) {
            cancelTaskButton.active = RequestTracker.hasActiveTask();
        }
    }

    private void onCancelTask() {
        RequestTracker.cancelAll();
        scroll = 0.0D;
        syncButtonState();
    }

    private int maxScroll(int rowCount) {
        int viewH = Math.max(0, listBottom - listTop);
        return Math.max(0, rowCount * ROW_H - viewH);
    }

    private int rowRight(int rowCount) {
        int reserve = maxScroll(rowCount) > 0 ? SCROLLBAR_GUTTER : 0;
        return panelX + panelW - 2 - reserve;
    }

    @Override
    public boolean mouseClicked(Click click, boolean doubled) {
        if (super.mouseClicked(click, doubled)) {
            return true;
        }
        RequestTracker.TaskSnapshot snap = RequestTracker.snapshot();
        int rowCount = snap.rows().size();
        int max = maxScroll(rowCount);
        int rightEdge = rowRight(rowCount);
        if (click.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT && max > 0
                && isInside(click.x(), click.y(), rightEdge, listTop, panelX + panelW - 1 - rightEdge, listBottom - listTop)) {
            int trackY = listTop + 2;
            int trackH = Math.max(1, listBottom - listTop - 4);
            int contentH = rowCount * ROW_H;
            int thumbH = thumbHeight(trackH, contentH);
            int tY = thumbY(trackY, trackH, scroll, max, thumbH);
            if (click.y() >= tY && click.y() <= tY + thumbH) {
                dragThumbOffset = click.y() - tY;
            } else {
                dragThumbOffset = thumbH / 2.0D;
                scroll = scrollFromMouseY(click.y(), trackY, trackH, max, contentH, dragThumbOffset);
            }
            draggingScroll = true;
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(Click click, double deltaX, double deltaY) {
        if (draggingScroll) {
            int rowCount = RequestTracker.snapshot().rows().size();
            int max = maxScroll(rowCount);
            if (max > 0) {
                int trackY = listTop + 2;
                int trackH = Math.max(1, listBottom - listTop - 4);
                scroll = scrollFromMouseY(click.y(), trackY, trackH, max, rowCount * ROW_H, dragThumbOffset);
            }
            return true;
        }
        return super.mouseDragged(click, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(Click click) {
        if (draggingScroll) {
            draggingScroll = false;
            return true;
        }
        return super.mouseReleased(click);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (verticalAmount != 0.0D
                && isInside(mouseX, mouseY, panelX, listTop, panelW, listBottom - listTop)) {
            int max = maxScroll(RequestTracker.snapshot().rows().size());
            if (max > 0) {
                scroll = clampDouble(scroll - verticalAmount * ROW_H * 1.5D, 0.0D, max);
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean keyPressed(KeyInput input) {
        if (input.key() == GLFW.GLFW_KEY_ESCAPE) {
            close();
            return true;
        }
        return super.keyPressed(input);
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, width, height, BG_SCREEN);
        context.fill(0, 0, width, HEADER_H, BG_BAR);
        context.fill(0, HEADER_H, width, HEADER_H + 1, BORDER);
        context.fill(0, height - FOOTER_H, width, height, BG_BAR);
        context.fill(0, height - FOOTER_H, width, height - FOOTER_H + 1, BORDER);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        RequestTracker.TaskSnapshot snap = RequestTracker.snapshot();
        syncButtonState();

        renderBackground(context, mouseX, mouseY, delta);
        drawHeader(context, snap);
        ItemStack tooltipStack = drawTaskList(context, snap, mouseX, mouseY);
        super.render(context, mouseX, mouseY, delta);
        drawFooterHint(context);
        if (tooltipStack != null && !tooltipStack.isEmpty()) {
            context.drawItemTooltip(textRenderer, tooltipStack, mouseX, mouseY);
        }
    }

    private void drawHeader(DrawContext context, RequestTracker.TaskSnapshot snap) {
        context.drawTextWithShadow(textRenderer, title, PAD, 9, 0xFFFFFFFF);
        BotFetchConfig cfg = BotFetchClient.config;
        String botName = cfg == null ? "996_bot" : cfg.botName;

        Text subtitle;
        int color;
        if (snap.state() == RequestTracker.State.SUMMONING) {
            subtitle = Text.translatable("gui.botfetch.tasks_screen.subtitle_summoning",
                    String.join("、", snap.summonNames()));
            color = 0xFF7CFC00;
        } else if (snap.retrySeconds() > 0) {
            subtitle = Text.translatable("gui.botfetch.tasks_screen.subtitle_retry",
                    snap.retrySeconds(), snap.retryAttempt(), snap.remainingCount());
            color = 0xFFFF9E44;
        } else if (snap.state() == RequestTracker.State.WAITING) {
            long sec = snap.elapsedMillis() / 1000L;
            subtitle = Text.translatable("gui.botfetch.tasks_screen.subtitle_running",
                    botName, sec, snap.remainingCount());
            color = 0xFFFFD966;
        } else if (!snap.rows().isEmpty()) {
            subtitle = Text.translatable("gui.botfetch.tasks_screen.subtitle_finished",
                    snap.batchOk(), snap.batchFail());
            color = 0xFF7CFC00;
        } else {
            subtitle = Text.translatable("gui.botfetch.tasks_screen.subtitle_idle");
            color = 0xFF9AA0A6;
        }
        context.drawTextWithShadow(textRenderer, fitText(subtitle.getString(), width - PAD * 2), PAD, 25, color);
    }

    private ItemStack drawTaskList(DrawContext context, RequestTracker.TaskSnapshot snap, int mouseX, int mouseY) {
        context.fill(panelX, panelTop, panelX + panelW, panelBottom, BG_PANEL);
        context.drawStrokedRectangle(panelX, panelTop, panelW, panelBottom - panelTop, PANEL_BORDER);

        context.fill(panelX + 1, panelTop + 1, panelX + panelW - 1, panelTop + 21, 0xFF1D2026);
        context.fill(panelX + 1, panelTop + 21, panelX + panelW - 1, panelTop + 22, PANEL_BORDER);

        List<RequestTracker.TaskRow> rows = snap.rows();
        Text listHeader = Text.translatable("gui.botfetch.tasks_screen.list_title",
                snap.remainingCount(), rows.size());
        context.drawTextWithShadow(textRenderer, listHeader, panelX + 8, panelTop + 7, 0xFFE6E6E6);

        ItemStack tooltipStack = null;
        int viewH = Math.max(0, listBottom - listTop);
        int max = maxScroll(rows.size());
        scroll = clampDouble(scroll, 0.0D, max);

        context.enableScissor(panelX + 1, listTop, panelX + panelW - 1, listBottom);
        if (rows.isEmpty()) {
            Text empty = Text.translatable("gui.botfetch.tasks_screen.empty");
            String fitted = fitText(empty.getString(), panelW - 20);
            int tx = panelX + (panelW - textRenderer.getWidth(fitted)) / 2;
            int ty = listTop + Math.max(8, (viewH - textRenderer.fontHeight) / 2);
            context.drawTextWithShadow(textRenderer, fitted, tx, ty, 0xFF7D8590);
        } else {
            int rightEdge = rowRight(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                int rowY = (int) (listTop + i * ROW_H - scroll);
                if (rowY + ROW_H < listTop || rowY > listBottom) {
                    continue;
                }
                RequestTracker.TaskRow row = rows.get(i);
                boolean isRunning = row.status() == RequestTracker.TaskStatus.RUNNING
                        || row.status() == RequestTracker.TaskStatus.RETRYING;
                boolean hovered = !draggingScroll && isInside(mouseX, mouseY, panelX + 1, Math.max(rowY, listTop),
                        rightEdge - (panelX + 1), Math.min(rowY + ROW_H, listBottom) - Math.max(rowY, listTop));

                int bg = isRunning ? 0x26FFD966 : (hovered ? 0x20FFFFFF : (i % 2 == 0 ? 0x10FFFFFF : 0x06FFFFFF));
                context.fill(panelX + 1, rowY, rightEdge, rowY + ROW_H - 1, bg);
                if (isRunning) {
                    int accent = row.status() == RequestTracker.TaskStatus.RETRYING ? 0xFFFF9E44 : 0xFFFFD966;
                    context.fill(panelX + 1, rowY, panelX + 3, rowY + ROW_H - 1, accent);
                }

                // 图标
                int iconX = panelX + 8;
                int iconY = rowY + 5;
                context.drawItem(row.target().stack(), iconX, iconY);
                if (hovered && isInside(mouseX, mouseY, iconX, iconY, 16, 16)) {
                    tooltipStack = row.target().stack();
                }

                // 右侧状态标签
                String badge = statusLabel(row.status(), snap);
                int badgeColor = statusColor(row.status());
                int badgeW = Math.max(46, textRenderer.getWidth(badge) + 12);
                int badgeX = rightEdge - 6 - badgeW;
                int badgeY = rowY + 4;
                context.fill(badgeX, badgeY, badgeX + badgeW, badgeY + 18, 0xFF23272E);
                context.drawStrokedRectangle(badgeX, badgeY, badgeW, 18, (badgeColor & 0x00FFFFFF) | 0x60000000);
                int badgeTextX = badgeX + (badgeW - textRenderer.getWidth(badge)) / 2;
                context.drawTextWithShadow(textRenderer, badge, badgeTextX, badgeY + 5, badgeColor);

                // 数量
                String qtyStr = "×" + row.count();
                int qtyW = textRenderer.getWidth(qtyStr);
                int qtyX = badgeX - 10 - qtyW;
                context.drawTextWithShadow(textRenderer, qtyStr, qtyX, rowY + 9, 0xFFFFD966);

                // 名称 + ID
                int nameX = iconX + 22;
                int nameMaxW = Math.max(24, qtyX - nameX - 8);
                String name = row.target().stack().getName().getString();
                String withId = name + "  (" + row.target().itemId() + ")";
                String display = textRenderer.getWidth(withId) <= nameMaxW ? withId : fitText(name, nameMaxW);
                int nameColor = (row.status() == RequestTracker.TaskStatus.DONE || row.status() == RequestTracker.TaskStatus.FAILED)
                        ? 0xFF9AA0A6 : 0xFFFFFFFF;
                context.drawTextWithShadow(textRenderer, display, nameX, rowY + 9, nameColor);
            }

            if (max > 0) {
                int barX = panelX + panelW - 8;
                boolean barHover = draggingScroll
                        || isInside(mouseX, mouseY, rightEdge, listTop, panelX + panelW - 1 - rightEdge, viewH);
                drawScrollbar(context, barX, listTop + 2, viewH - 4,
                        scroll, max, rows.size() * ROW_H, barHover, draggingScroll);
            }
        }
        context.disableScissor();
        return tooltipStack;
    }

    private String statusLabel(RequestTracker.TaskStatus status, RequestTracker.TaskSnapshot snap) {
        return switch (status) {
            case RUNNING -> Text.translatable("gui.botfetch.tasks_screen.status_running",
                    snap.elapsedMillis() / 1000L).getString();
            case RETRYING -> Text.translatable("gui.botfetch.tasks_screen.status_retrying",
                    snap.retrySeconds()).getString();
            case QUEUED -> Text.translatable("gui.botfetch.tasks_screen.status_queued").getString();
            case DONE -> Text.translatable("gui.botfetch.tasks_screen.status_done").getString();
            case FAILED -> Text.translatable("gui.botfetch.tasks_screen.status_failed").getString();
        };
    }

    private static int statusColor(RequestTracker.TaskStatus status) {
        return switch (status) {
            case RUNNING -> 0xFFFFD966;
            case RETRYING -> 0xFFFF9E44;
            case QUEUED -> 0xFF8AB4F8;
            case DONE -> 0xFF7CFC00;
            case FAILED -> 0xFFFF6B6B;
        };
    }

    private void drawFooterHint(DrawContext context) {
        Text hint = Text.translatable("gui.botfetch.tasks_screen.footer_hint");
        int maxW = Math.max(40, (cancelTaskButton == null ? width - PAD : cancelTaskButton.getX()) - PAD - 8);
        context.drawTextWithShadow(textRenderer, fitText(hint.getString(), maxW), PAD, height - 22, 0xFF9AA0A6);
    }

    private void drawScrollbar(DrawContext context, int x, int y, int trackH,
                               double scrollPos, int max, int contentH,
                               boolean hovered, boolean dragging) {
        if (trackH <= 8 || max <= 0 || contentH <= 0) {
            return;
        }
        context.fill(x, y, x + SCROLLBAR_W, y + trackH, hovered ? 0x40FFFFFF : 0x26FFFFFF);
        int thumbH = thumbHeight(trackH, contentH);
        int tY = thumbY(y, trackH, scrollPos, max, thumbH);
        int thumbColor = dragging ? 0xFFFFFFFF : (hovered ? 0xCCFFFFFF : 0x90FFFFFF);
        context.fill(x, tY, x + SCROLLBAR_W, tY + thumbH, thumbColor);
    }

    private static int thumbHeight(int trackH, int contentH) {
        if (trackH <= 0 || contentH <= 0) {
            return 16;
        }
        return Math.min(trackH, Math.max(16, (int) ((double) trackH * trackH / contentH)));
    }

    private static int thumbY(int trackY, int trackH, double scrollPos, int max, int thumbH) {
        if (max <= 0 || trackH <= thumbH) {
            return trackY;
        }
        return trackY + (int) Math.round((trackH - thumbH) * (scrollPos / max));
    }

    private static double scrollFromMouseY(double mouseY, int trackY, int trackH, int max, int contentH, double offset) {
        int thumbH = thumbHeight(trackH, contentH);
        int travel = trackH - thumbH;
        if (travel <= 0 || max <= 0) {
            return 0.0D;
        }
        double ratio = (mouseY - trackY - offset) / travel;
        return clampDouble(ratio * max, 0.0D, max);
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

    private static boolean isInside(double x, double y, int left, int top, int w, int h) {
        return w > 0 && h > 0 && x >= left && x < left + w && y >= top && y < top + h;
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public void close() {
        if (client != null && parent != null) {
            client.setScreen(parent);
        } else {
            BotFetchClient.resetKeyState();
            super.close();
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
