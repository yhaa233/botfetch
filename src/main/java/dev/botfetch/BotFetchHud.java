package dev.botfetch;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;

/**
 * 准星下方的状态条。
 *
 * <p>平时不显示；仅在有请求执行/召唤、刚出结果提示、或存在暂存清单时显示状态。</p>
 */
public final class BotFetchHud implements HudElement {
    private static final int BACKGROUND = 0xB4000000;
    private static final int BORDER = 0x60FFFFFF;

    @Override
    public void render(DrawContext context, RenderTickCounter tickCounter) {
        BotFetchConfig cfg = BotFetchClient.config;
        MinecraftClient client = MinecraftClient.getInstance();
        if (cfg == null || !cfg.hudEnabled || client.player == null || client.currentScreen != null) {
            return;
        }
        if (client.options.hudHidden) {
            return;
        }

        boolean busy = RequestTracker.state() != RequestTracker.State.IDLE || RequestTracker.hasNotice();
        boolean hasDraft = !RequestDraft.isEmpty();
        if (!busy && !hasDraft) {
            return;
        }

        TextRenderer textRenderer = client.textRenderer;
        Text statusLine;
        int statusColor;
        if (busy) {
            statusLine = RequestTracker.statusText();
            statusColor = RequestTracker.statusColor();
        } else {
            String keyName = InputUtil.Type.KEYSYM.createFromCode(cfg.requestKey).getLocalizedText().getString();
            statusLine = Text.translatable("hud.botfetch.draft",
                    RequestDraft.kindCount(), RequestDraft.totalCount(), keyName);
            statusColor = 0xFF8AB4F8;
        }

        int textWidth = textRenderer.getWidth(statusLine);
        int boxWidth = textWidth + 14;
        int boxHeight = 18;
        int screenWidth = client.getWindow().getScaledWidth();
        int screenHeight = client.getWindow().getScaledHeight();
        int x = screenWidth / 2 - boxWidth / 2;
        int y = screenHeight - 68;

        context.fill(x, y, x + boxWidth, y + boxHeight, BACKGROUND);
        context.drawHorizontalLine(x, x + boxWidth, y, BORDER);
        context.drawHorizontalLine(x, x + boxWidth, y + boxHeight, BORDER);
        context.drawTextWithShadow(textRenderer, statusLine, x + 7, y + 5, statusColor);
    }
}
