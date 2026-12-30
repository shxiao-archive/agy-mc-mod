package com.agy.mc.client;

import com.agy.mc.network.TerminalPayloads;
import com.agy.mc.terminal.TerminalBuffer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.IMEPreeditOverlay;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.PreeditEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import org.lwjgl.glfw.GLFW;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Floating, draggable, and resizable in-game dark ANSI terminal GUI for `agy` CLI.
 * Uses agy's own native prompt input directly (single input box, zero duplicate bars)
 * with MC 26.2 native IME support and unobstructed live world view around the window.
 */
public class AgyTerminalScreen extends Screen {
    private static final int MIN_WIN_W = 220;
    private static final int MIN_WIN_H = 120;
    private static final int HEADER_HEIGHT = 20;
    private static final int FOOTER_HEIGHT = 14;
    private static final int INNER_PAD_X = 6;
    private static final int INNER_PAD_Y = 3;
    private static final int RESIZE_HIT_MARGIN = 7;
    private static final int CELL_W = 6;
    private static final int CELL_H = 10;

    private static final int[] BG_ALPHAS = {0x88, 0xB8, 0xE2};
    private static final int[] BAR_ALPHAS = {0xB0, 0xD2, 0xEE};
    private static final String[] ALPHA_LABELS = {"高透", "中透", "深色"};
    private static final int COLOR_BORDER = 0x9930363D;
    private static final int COLOR_BORDER_ACTIVE = 0xFF58A6FF;
    private static final int COLOR_BTN_BG = 0xAA21262D;
    private static final int COLOR_BTN_HOVER = 0xDD30363D;
    private static final int COLOR_BTN_DANGER_HOVER = 0xDD6E2424;
    private static final int COLOR_TEXT_MUTED = 0xFFB1BAC4;
    private static final int COLOR_TEXT_BRIGHT = 0xFFF0F6FC;
    private static final int COLOR_DOT_ON = 0xFF3FB950;
    private static final int COLOR_DOT_OFF = 0xFFF85149;

    // Persisted floating window geometry across screen close/reopen
    private static int savedWinX = -1;
    private static int savedWinY = -1;
    private static int savedWinW = -1;
    private static int savedWinH = -1;
    private static int savedAlphaIdx = 0; // Default to high transparency (~53%) so world shows clearly!

    private record ToolbarButton(String label, int x, int y, int w, int h, boolean danger, Runnable action) {
        boolean contains(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }
    }

    /** Stays below the bridge's 1 MiB input queue even when every character takes 3 bytes. */
    private static final int MAX_PASTE_CHARS = 300_000;

    private final TerminalBuffer buffer;
    private final List<ToolbarButton> toolbarButtons = new ArrayList<>();

    private int winX, winY, winW, winH;
    private int termX, termY, termCols, termRows;
    private int lastSentCols = -1, lastSentRows = -1;
    private boolean openRequested = false;

    // Drag & resize interaction state
    private boolean draggingMove = false;
    private boolean resizingRight = false;
    private boolean resizingBottom = false;
    private double dragOffsetX = 0;
    private double dragOffsetY = 0;

    private IMEPreeditOverlay preeditOverlay = null;
    private int lastImeX = -1;
    private int lastImeY = -1;

    public AgyTerminalScreen(TerminalBuffer buffer) {
        super(Component.literal("Agy CLI Terminal"));
        this.buffer = buffer;
    }

    @Override
    protected void init() {
        super.init();

        if (savedWinW < 0 || savedWinH < 0) {
            winW = Math.max(MIN_WIN_W, Math.min(this.width - 24, (int) (this.width * 0.60)));
            winH = Math.max(MIN_WIN_H, Math.min(this.height - 24, (int) (this.height * 0.68)));
            winX = Math.max(8, this.width - winW - 12);
            winY = Math.max(8, (this.height - winH) / 2);
        } else {
            winX = savedWinX;
            winY = savedWinY;
            winW = savedWinW;
            winH = savedWinH;
        }

        clampAndRecomputeLayout();
        buffer.resize(termCols, termRows);
        enableTextInput();

        if (!openRequested) {
            openRequested = true;
            lastSentCols = termCols;
            lastSentRows = termRows;
            ClientPlayNetworking.send(new TerminalPayloads.TerminalOpenRequestPayload(termCols, termRows, false));
        } else {
            syncPtySizeIfChanged();
        }
    }

    @Override
    public void added() {
        super.added();
        enableTextInput();
    }

    /** Another screen took the terminal's place, such as a crafting table that UnionClef opened. */
    private static boolean replaced;

    /** Brings the terminal back once that other screen is gone. */
    static void restore(Minecraft client) {
        if (replaced && client.gui.screen() == null && client.player != null && AgyTerminalClient.isSessionRunning()) {
            client.gui.setScreen(new AgyTerminalScreen(AgyTerminalClient.getBuffer()));
        }
    }

    @Override
    public void onClose() {
        super.onClose();
        replaced = false; // the player closed it
    }

    @Override
    public void removed() {
        replaced = true;
        persistGeometry();
        disableTextInput();
        super.removed();
    }

    @Override
    public void resize(int width, int height) {
        super.resize(width, height);
        clampAndRecomputeLayout();
        buffer.resize(termCols, termRows);
        syncPtySizeIfChanged();
    }

    private void enableTextInput() {
        if (this.minecraft != null) {
            this.minecraft.onTextInputFocusChange(this, true);
        }
    }

    private void disableTextInput() {
        this.preeditOverlay = null;
        this.lastImeX = -1;
        this.lastImeY = -1;
        if (this.minecraft != null) {
            this.minecraft.onTextInputFocusChange(this, false);
        }
    }

    private void persistGeometry() {
        savedWinX = winX;
        savedWinY = winY;
        savedWinW = winW;
        savedWinH = winH;
    }

    private void clampAndRecomputeLayout() {
        int maxW = Math.max(MIN_WIN_W, this.width - 12);
        int maxH = Math.max(MIN_WIN_H, this.height - 12);
        winW = Math.max(MIN_WIN_W, Math.min(winW, maxW));
        winH = Math.max(MIN_WIN_H, Math.min(winH, maxH));
        winX = Math.max(4, Math.min(winX, Math.max(4, this.width - winW - 4)));
        winY = Math.max(4, Math.min(winY, Math.max(4, this.height - winH - 4)));

        termX = winX + INNER_PAD_X;
        termY = winY + HEADER_HEIGHT + INNER_PAD_Y;

        int availW = Math.max(CELL_W * 20, winW - INNER_PAD_X * 2 - 6);
        int availH = Math.max(CELL_H * 5, (winH - HEADER_HEIGHT - FOOTER_HEIGHT) - INNER_PAD_Y * 2);

        termCols = Math.max(20, Math.min(240, availW / CELL_W));
        termRows = Math.max(5, Math.min(90, availH / CELL_H));

        buildToolbarButtons();
        persistGeometry();
    }

    private void syncPtySizeIfChanged() {
        if (termCols != lastSentCols || termRows != lastSentRows) {
            lastSentCols = termCols;
            lastSentRows = termRows;
            ClientPlayNetworking.send(new TerminalPayloads.TerminalResizePayload(termCols, termRows));
        }
    }

    private boolean isLargeWindow() {
        return winW >= (int) (this.width * 0.80) && winH >= (int) (this.height * 0.80);
    }

    private void toggleWindowPreset() {
        if (isLargeWindow()) {
            winW = Math.max(MIN_WIN_W, (int) (this.width * 0.48));
            winH = Math.max(MIN_WIN_H, (int) (this.height * 0.56));
            winX = Math.max(8, this.width - winW - 10);
            winY = Math.max(8, this.height - winH - 10);
        } else {
            winW = Math.max(MIN_WIN_W, this.width - 28);
            winH = Math.max(MIN_WIN_H, this.height - 22);
            winX = 14;
            winY = 11;
        }
        clampAndRecomputeLayout();
        buffer.resize(termCols, termRows);
        syncPtySizeIfChanged();
    }

    private void buildToolbarButtons() {
        toolbarButtons.clear();
        int btnH = 13;
        int btnY = winY + (HEADER_HEIGHT - btnH) / 2;
        int right = winX + winW - 4;

        right = addRightButton("×", right, btnY, btnH, true, this::onClose);
        right = addRightButton(isLargeWindow() ? "小窗" : "大窗", right, btnY, btnH, false, this::toggleWindowPreset);
        right = addRightButton(ALPHA_LABELS[savedAlphaIdx], right, btnY, btnH, false, () -> {
            savedAlphaIdx = (savedAlphaIdx + 1) % BG_ALPHAS.length;
            buildToolbarButtons();
        });
        addRightButton("重启", right, btnY, btnH, false, () -> {
            buffer.clear();
            ClientPlayNetworking.send(new TerminalPayloads.TerminalOpenRequestPayload(termCols, termRows, true));
        });
    }

    private int addRightButton(String label, int rightEdge, int y, int h, boolean danger, Runnable action) {
        int w = this.font.width(label) + 8;
        int x = rightEdge - w;
        toolbarButtons.add(new ToolbarButton(label, x, y, w, h, danger, action));
        return x - 3;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean isInGameUi() {
        return true;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        // Override to skip MC's default Gaussian blur & dim tint so the game world stays 100% sharp!
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public boolean preeditUpdated(PreeditEvent event) {
        boolean active = event != null && event.fullText() != null && !event.fullText().isEmpty();
        this.preeditOverlay = active
                ? new IMEPreeditOverlay(event, this.font, this.font.lineHeight + 1)
                : null;
        return true;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int winBg = (BG_ALPHAS[savedAlphaIdx] << 24) | 0x0D1117;
        int barBg = (BAR_ALPHAS[savedAlphaIdx] << 24) | 0x161B22;

        // Subtle drop shadow behind floating window (world around window stays 100% sharp & clear)
        graphics.fill(winX + 2, winY + 2, winX + winW + 2, winY + winH + 2, 0x38000000);

        // Floating translucent terminal window frame
        graphics.fill(winX, winY, winX + winW, winY + winH, winBg);
        graphics.fill(winX, winY, winX + winW, winY + HEADER_HEIGHT, barBg);
        graphics.fill(winX, winY + winH - FOOTER_HEIGHT, winX + winW, winY + winH, barBg);

        // Borders & dividers
        int outerBorder = (draggingMove || resizingRight || resizingBottom) ? COLOR_BORDER_ACTIVE : COLOR_BORDER;
        graphics.outline(winX, winY, winW, winH, outerBorder);
        graphics.fill(winX, winY + HEADER_HEIGHT, winX + winW, winY + HEADER_HEIGHT + 1, COLOR_BORDER);
        graphics.fill(winX, winY + winH - FOOTER_HEIGHT, winX + winW, winY + winH - FOOTER_HEIGHT + 1, COLOR_BORDER);

        TerminalBuffer.Snapshot snap = buffer.snapshot();

        // Header: status dot + draggable title + status
        boolean running = AgyTerminalClient.isSessionRunning();
        int dotColor = running ? COLOR_DOT_ON : COLOR_DOT_OFF;
        graphics.fill(winX + 7, winY + 7, winX + 13, winY + 13, dotColor);

        String fullHeader = "agy [" + AgyTerminalClient.getStatusText() + "]";
        int minBtnX = toolbarButtons.stream().mapToInt(ToolbarButton::x).min().orElse(winX + winW - 10);
        int maxTitleW = Math.max(30, minBtnX - (winX + 18) - 6);
        String clippedHeader = this.font.plainSubstrByWidth(fullHeader, maxTitleW);
        graphics.text(this.font, clippedHeader, winX + 18, winY + 6, COLOR_TEXT_BRIGHT, false);

        // Header toolbar buttons
        for (ToolbarButton btn : toolbarButtons) {
            boolean hovered = btn.contains(mouseX, mouseY);
            int bg = hovered ? (btn.danger() ? COLOR_BTN_DANGER_HOVER : COLOR_BTN_HOVER) : COLOR_BTN_BG;
            graphics.fill(btn.x(), btn.y(), btn.x() + btn.w(), btn.y() + btn.h(), bg);
            graphics.outline(btn.x(), btn.y(), btn.w(), btn.h(), COLOR_BORDER);
            int tx = btn.x() + (btn.w() - this.font.width(btn.label())) / 2;
            int ty = btn.y() + (btn.h() - 8) / 2;
            graphics.text(this.font, btn.label(), tx, ty, COLOR_TEXT_BRIGHT, false);
        }

        // Terminal cells
        TerminalBuffer.Cell[][] rows = snap.visibleRows();
        int rCount = Math.min(rows.length, termRows);
        int cCount = Math.min(snap.cols(), termCols);

        for (int r = 0; r < rCount; r++) {
            int py = termY + r * CELL_H;
            TerminalBuffer.Cell[] row = rows[r];
            for (int c = 0; c < cCount; c++) {
                TerminalBuffer.Cell cell = row[c];
                if ((cell.attrs & TerminalBuffer.ATTR_WIDE_CONT) != 0) {
                    continue;
                }
                int px = termX + c * CELL_W;
                int fg = cell.fg;
                int bg = cell.bg;
                boolean inverse = (cell.attrs & TerminalBuffer.ATTR_INVERSE) != 0;
                if (inverse) {
                    int tmp = fg;
                    fg = bg;
                    bg = tmp;
                }
                if ((cell.attrs & TerminalBuffer.ATTR_DIM) != 0) {
                    fg = dimColor(fg);
                }

                int span = TerminalBuffer.charWidth(cell.codePoint) == 2 ? 2 : 1;
                if (bg != TerminalBuffer.DEFAULT_BG || inverse) {
                    graphics.fill(px, py, px + CELL_W * span, py + CELL_H, bg);
                }

                if (cell.codePoint != ' ' && cell.codePoint != 0) {
                    String glyph = new String(Character.toChars(cell.codePoint));
                    Style style = Style.EMPTY.withColor(fg & 0x00FFFFFF);
                    if ((cell.attrs & TerminalBuffer.ATTR_BOLD) != 0) style = style.withBold(true);
                    if ((cell.attrs & TerminalBuffer.ATTR_ITALIC) != 0) style = style.withItalic(true);
                    if ((cell.attrs & TerminalBuffer.ATTR_UNDERLINE) != 0) style = style.withUnderlined(true);
                    if ((cell.attrs & TerminalBuffer.ATTR_STRIKE) != 0) style = style.withStrikethrough(true);
                    graphics.text(this.font, Component.literal(glyph).setStyle(style), px, py + 1, fg, true);
                }
            }
        }

        // Terminal blinking cursor & native IME cursor positioning
        int clampedCr = Math.max(0, Math.min(snap.cursorRow(), termRows - 1));
        int clampedCc = Math.max(0, Math.min(snap.cursorCol(), termCols - 1));
        int cursorPx = termX + clampedCc * CELL_W;
        int cursorPy = termY + clampedCr * CELL_H;

        if (this.minecraft != null && (cursorPx != lastImeX || cursorPy != lastImeY)) {
            lastImeX = cursorPx;
            lastImeY = cursorPy;
            this.minecraft.textInputManager().setTextInputArea(cursorPx, cursorPy, cursorPx + CELL_W, cursorPy + CELL_H);
        }

        if (snap.cursorVisible() && ((System.currentTimeMillis() / 530L) % 2L == 0L)) {
            int cr = snap.cursorRow();
            int cc = snap.cursorCol();
            if (cr >= 0 && cr < termRows && cc >= 0 && cc < termCols) {
                graphics.fill(cursorPx, cursorPy, cursorPx + CELL_W, cursorPy + CELL_H, 0xAA58A6FF);
            }
        }

        if (this.preeditOverlay != null) {
            this.preeditOverlay.updateInputPosition(cursorPx, cursorPy + 1);
            graphics.setPreeditOverlay(this.preeditOverlay);
        }

        // Scrollbar indicator
        if (!snap.altScreen() && snap.scrollbackSize() > 0) {
            int trackX = winX + winW - 5;
            int trackY = winY + HEADER_HEIGHT + 2;
            int trackH = (winH - HEADER_HEIGHT - FOOTER_HEIGHT) - 4;
            graphics.fill(trackX, trackY, trackX + 3, trackY + trackH, 0xFF1B2028);

            int totalLines = snap.scrollbackSize() + snap.rows();
            int thumbH = Math.max(12, (int) ((long) trackH * snap.rows() / totalLines));
            double ratio = (double) (snap.scrollbackSize() - snap.scrollOffset()) / snap.scrollbackSize();
            int thumbY = trackY + (int) ((trackH - thumbH) * ratio);
            graphics.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xFF58A6FF);
        }

        // Minimal footer hint + bottom-right resize grip indicator
        String scrollInfo = snap.scrollOffset() > 0 ? ("  [历史 -" + snap.scrollOffset() + "]") : "";
        String footerLeft = "Shift+Esc: 关闭界面(后台保活)" + scrollInfo;
        graphics.text(this.font, this.font.plainSubstrByWidth(footerLeft, Math.max(30, winW - 22)),
                winX + 7, winY + winH - FOOTER_HEIGHT + 3, COLOR_TEXT_MUTED, false);

        boolean hoverGrip = isOnRightEdge(mouseX, mouseY) || isOnBottomEdge(mouseX, mouseY);
        int gripColor = (hoverGrip || resizingRight || resizingBottom) ? COLOR_BORDER_ACTIVE : COLOR_TEXT_MUTED;
        int gx = winX + winW - 8;
        int gy = winY + winH - 8;
        graphics.fill(gx + 4, gy + 4, gx + 6, gy + 6, gripColor);
        graphics.fill(gx + 1, gy + 4, gx + 3, gy + 6, gripColor);
        graphics.fill(gx + 4, gy + 1, gx + 6, gy + 3, gripColor);
    }

    private boolean isOnRightEdge(double mx, double my) {
        return mx >= winX + winW - RESIZE_HIT_MARGIN && mx <= winX + winW + 3
                && my >= winY && my <= winY + winH + 3;
    }

    private boolean isOnBottomEdge(double mx, double my) {
        return my >= winY + winH - RESIZE_HIT_MARGIN && my <= winY + winH + 3
                && mx >= winX && mx <= winX + winW + 3;
    }

    private boolean isInsideWindow(double mx, double my) {
        return mx >= winX && mx <= winX + winW && my >= winY && my <= winY + winH;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();

            for (ToolbarButton btn : toolbarButtons) {
                if (btn.contains(mx, my)) {
                    btn.action().run();
                    return true;
                }
            }

            boolean rightEdge = isOnRightEdge(mx, my);
            boolean bottomEdge = isOnBottomEdge(mx, my);
            if (rightEdge || bottomEdge) {
                resizingRight = rightEdge;
                resizingBottom = bottomEdge;
                return true;
            }

            if (mx >= winX && mx <= winX + winW && my >= winY && my < winY + HEADER_HEIGHT) {
                if (doubleClick) {
                    toggleWindowPreset();
                    return true;
                }
                draggingMove = true;
                dragOffsetX = mx - winX;
                dragOffsetY = my - winY;
                return true;
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            if (draggingMove) {
                winX = (int) Math.round(event.x() - dragOffsetX);
                winY = (int) Math.round(event.y() - dragOffsetY);
                clampAndRecomputeLayout();
                return true;
            }
            if (resizingRight || resizingBottom) {
                if (resizingRight) {
                    winW = (int) Math.round(event.x() - winX);
                }
                if (resizingBottom) {
                    winH = (int) Math.round(event.y() - winY);
                }
                clampAndRecomputeLayout();
                buffer.resize(termCols, termRows);
                return true;
            }
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            boolean wasResizing = resizingRight || resizingBottom;
            boolean wasDragging = draggingMove;
            draggingMove = false;
            resizingRight = false;
            resizingBottom = false;
            if (wasResizing) {
                buffer.resize(termCols, termRows);
                syncPtySizeIfChanged();
                return true;
            }
            if (wasDragging) {
                persistGeometry();
                return true;
            }
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (!isInsideWindow(mouseX, mouseY)) {
            return false;
        }
        int lines = (int) Math.round(verticalAmount * 3.0);
        if (lines == 0) {
            lines = verticalAmount > 0 ? 1 : -1;
        }
        if (buffer.isAltScreen()) {
            String seq = lines > 0 ? "\u001b[A" : "\u001b[B";
            int repeat = Math.min(4, Math.abs(lines));
            sendUtf8(seq.repeat(repeat));
        } else {
            buffer.scrollLines(lines);
        }
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        boolean ctrl = event.hasControlDown();
        boolean shift = event.hasShiftDown();
        boolean alt = event.hasAltDown();

        if (key == GLFW.GLFW_KEY_ESCAPE && (shift || !AgyTerminalClient.isSessionRunning())) {
            this.onClose();
            return true;
        }
        if (ctrl && key == GLFW.GLFW_KEY_Q) {
            this.onClose();
            return true;
        }

        if (shift && key == GLFW.GLFW_KEY_PAGE_UP) {
            buffer.scrollLines(Math.max(5, termRows / 2));
            return true;
        }
        if (shift && key == GLFW.GLFW_KEY_PAGE_DOWN) {
            buffer.scrollLines(-Math.max(5, termRows / 2));
            return true;
        }

        if (ctrl && key == GLFW.GLFW_KEY_V) {
            pasteFromClipboard();
            return true;
        }

        if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER || key == GLFW.GLFW_KEY_ESCAPE) {
            this.preeditOverlay = null;
        }

        buffer.resetScroll();

        if (ctrl && !alt && key >= GLFW.GLFW_KEY_A && key <= GLFW.GLFW_KEY_Z) {
            int ctrlCode = (key - GLFW.GLFW_KEY_A) + 1;
            sendRawBytes(new byte[]{(byte) ctrlCode});
            return true;
        }
        if (ctrl && key == GLFW.GLFW_KEY_LEFT_BRACKET) {
            sendRawBytes(new byte[]{0x1B});
            return true;
        }
        if (ctrl && key == GLFW.GLFW_KEY_BACKSLASH) {
            sendRawBytes(new byte[]{0x1C});
            return true;
        }
        if (ctrl && key == GLFW.GLFW_KEY_RIGHT_BRACKET) {
            sendRawBytes(new byte[]{0x1D});
            return true;
        }

        boolean appCursor = buffer.isAppCursorKeys();
        String seq = switch (key) {
            case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> shift ? "\n" : "\r";
            case GLFW.GLFW_KEY_BACKSPACE -> "\u007f";
            case GLFW.GLFW_KEY_TAB -> shift ? "\u001b[Z" : "\t";
            case GLFW.GLFW_KEY_ESCAPE -> "\u001b";
            case GLFW.GLFW_KEY_UP -> appCursor ? "\u001bOA" : "\u001b[A";
            case GLFW.GLFW_KEY_DOWN -> appCursor ? "\u001bOB" : "\u001b[B";
            case GLFW.GLFW_KEY_RIGHT -> appCursor ? "\u001bOC" : "\u001b[C";
            case GLFW.GLFW_KEY_LEFT -> appCursor ? "\u001bOD" : "\u001b[D";
            case GLFW.GLFW_KEY_HOME -> "\u001b[H";
            case GLFW.GLFW_KEY_END -> "\u001b[F";
            case GLFW.GLFW_KEY_INSERT -> "\u001b[2~";
            case GLFW.GLFW_KEY_DELETE -> "\u001b[3~";
            case GLFW.GLFW_KEY_PAGE_UP -> "\u001b[5~";
            case GLFW.GLFW_KEY_PAGE_DOWN -> "\u001b[6~";
            case GLFW.GLFW_KEY_F1 -> "\u001bOP";
            case GLFW.GLFW_KEY_F2 -> "\u001bOQ";
            case GLFW.GLFW_KEY_F3 -> "\u001bOR";
            case GLFW.GLFW_KEY_F4 -> "\u001bOS";
            case GLFW.GLFW_KEY_F5 -> "\u001b[15~";
            case GLFW.GLFW_KEY_F6 -> "\u001b[17~";
            case GLFW.GLFW_KEY_F7 -> "\u001b[18~";
            case GLFW.GLFW_KEY_F8 -> "\u001b[19~";
            case GLFW.GLFW_KEY_F9 -> "\u001b[20~";
            case GLFW.GLFW_KEY_F10 -> "\u001b[21~";
            case GLFW.GLFW_KEY_F11 -> "\u001b[23~";
            case GLFW.GLFW_KEY_F12 -> "\u001b[24~";
            default -> null;
        };

        if (seq != null) {
            sendUtf8(seq);
            return true;
        }
        return false;
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        this.preeditOverlay = null;
        int cp = event.codepoint();
        if (cp < 0x20 || cp == 0x7F) {
            return false;
        }
        buffer.resetScroll();
        sendUtf8(event.codepointAsString());
        return true;
    }

    private void pasteFromClipboard() {
        if (this.minecraft == null) return;
        String clip = this.minecraft.keyboardHandler.getClipboard();
        if (clip == null || clip.isEmpty()) return;
        if (clip.length() > MAX_PASTE_CHARS) {
            AgyTerminalClient.setStatusText("粘贴内容过大，请改用文件");
            return;
        }
        buffer.resetScroll();
        String normalized = clip.replace("\r\n", "\r").replace("\n", "\r");
        if (buffer.isBracketedPaste()) {
            sendUtf8("\u001b[200~" + normalized + "\u001b[201~");
        } else {
            sendUtf8(normalized);
        }
    }

    private void sendUtf8(String text) {
        if (text == null || text.isEmpty()) return;
        sendRawBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendRawBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        TerminalPayloads.TerminalInputPayload.split(bytes).forEach(ClientPlayNetworking::send);
    }

    private static int dimColor(int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = ((argb >>> 16) & 0xFF) * 2 / 3;
        int g = ((argb >>> 8) & 0xFF) * 2 / 3;
        int b = (argb & 0xFF) * 2 / 3;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
