package com.agy.mc.terminal;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/**
 * Pure-Java VT100 / xterm-256color / 24-bit TrueColor terminal emulator screen buffer.
 * Supports normal + alternate screen buffers, scrollback history, cursor positioning,
 * SGR colors/styles, scroll regions, CJK wide characters, bracketed paste, and resize.
 */
public class TerminalBuffer {
    public static final int DEFAULT_FG = 0xFFE6EDF3;
    public static final int DEFAULT_BG = 0xFF0D1117;

    public static final int ATTR_BOLD = 1;
    public static final int ATTR_DIM = 1 << 1;
    public static final int ATTR_ITALIC = 1 << 2;
    public static final int ATTR_UNDERLINE = 1 << 3;
    public static final int ATTR_INVERSE = 1 << 4;
    public static final int ATTR_STRIKE = 1 << 5;
    public static final int ATTR_WIDE_CONT = 1 << 6;

    private static final int MAX_SCROLLBACK = 2000;

    private static final int[] ANSI_16 = {
            0xFF161B22, // 0 black
            0xFFFF7B72, // 1 red
            0xFF3FB950, // 2 green
            0xFFD29922, // 3 yellow
            0xFF58A6FF, // 4 blue
            0xFFBC8CFF, // 5 magenta
            0xFF39C5CF, // 6 cyan
            0xFFB1BAC4, // 7 white
            0xFF6E7681, // 8 bright black
            0xFFFFA198, // 9 bright red
            0xFF56D364, // 10 bright green
            0xFFE3B341, // 11 bright yellow
            0xFF79C0FF, // 12 bright blue
            0xFFD2A8FF, // 13 bright magenta
            0xFF56D4DD, // 14 bright cyan
            0xFFF0F6FC  // 15 bright white
    };

    public static final class Cell {
        public int codePoint = ' ';
        public int fg = DEFAULT_FG;
        public int bg = DEFAULT_BG;
        public int attrs = 0;

        public void reset(int fg, int bg) {
            this.codePoint = ' ';
            this.fg = fg;
            this.bg = bg;
            this.attrs = 0;
        }

        public Cell copy() {
            Cell c = new Cell();
            c.codePoint = this.codePoint;
            c.fg = this.fg;
            c.bg = this.bg;
            c.attrs = this.attrs;
            return c;
        }
    }

    public record Snapshot(
            int cols,
            int rows,
            Cell[][] visibleRows,
            int cursorRow,
            int cursorCol,
            boolean cursorVisible,
            boolean altScreen,
            boolean appCursorKeys,
            boolean bracketedPaste,
            int scrollOffset,
            int scrollbackSize,
            String title
    ) {}

    private enum State {
        GROUND,
        ESCAPE,
        ESCAPE_INTERMEDIATE,
        CSI_ENTRY,
        OSC_STRING,
        OSC_ESC,
        DCS_OR_ST_STRING,
        DCS_ESC
    }

    private int cols;
    private int rows;
    private Cell[][] grid;
    private Cell[][] savedMainGrid;
    private final Deque<Cell[]> scrollback = new ArrayDeque<>();

    private int cursorRow = 0;
    private int cursorCol = 0;
    private int savedCursorRow = 0;
    private int savedCursorCol = 0;
    private int savedMainCursorRow = 0;
    private int savedMainCursorCol = 0;
    private boolean pendingWrap = false;

    private int scrollTop = 0;
    private int scrollBottom;

    private int curFg = DEFAULT_FG;
    private int curBg = DEFAULT_BG;
    private int curAttrs = 0;

    private boolean cursorVisible = true;
    private boolean altScreen = false;
    private boolean appCursorKeys = false;
    private boolean bracketedPaste = false;
    private boolean originMode = false;
    private boolean autoWrap = true;
    private int lastGraphicCodePoint = ' ';

    private int scrollOffset = 0;
    private String title = "agy";

    private State state = State.GROUND;
    private final StringBuilder csiBuf = new StringBuilder();
    private final StringBuilder oscBuf = new StringBuilder();

    private final CharsetDecoder utf8Decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private byte[] pendingUtf8 = new byte[0];

    public TerminalBuffer(int cols, int rows) {
        this.cols = Math.max(20, cols);
        this.rows = Math.max(5, rows);
        this.scrollBottom = this.rows - 1;
        this.grid = createGrid(this.rows, this.cols);
    }

    private static Cell[][] createGrid(int r, int c) {
        Cell[][] g = new Cell[r][c];
        for (int i = 0; i < r; i++) {
            g[i] = createRow(c, DEFAULT_FG, DEFAULT_BG);
        }
        return g;
    }

    private static Cell[] createRow(int c, int fg, int bg) {
        Cell[] row = new Cell[c];
        for (int j = 0; j < c; j++) {
            Cell cell = new Cell();
            cell.fg = fg;
            cell.bg = bg;
            row[j] = cell;
        }
        return row;
    }

    public synchronized void feedBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        byte[] combined;
        if (pendingUtf8.length > 0) {
            combined = new byte[pendingUtf8.length + bytes.length];
            System.arraycopy(pendingUtf8, 0, combined, 0, pendingUtf8.length);
            System.arraycopy(bytes, 0, combined, pendingUtf8.length, bytes.length);
            pendingUtf8 = new byte[0];
        } else {
            combined = bytes;
        }

        ByteBuffer in = ByteBuffer.wrap(combined);
        CharBuffer out = CharBuffer.allocate(combined.length * 2 + 8);
        utf8Decoder.decode(in, out, false);
        out.flip();

        if (in.hasRemaining()) {
            pendingUtf8 = new byte[in.remaining()];
            in.get(pendingUtf8);
        }

        feedString(out.toString());
    }

    public synchronized void feedString(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int i = 0;
        int len = text.length();
        while (i < len) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            processCodePoint(cp);
        }
    }

    public synchronized void writeSystemMessage(String text) {
        feedString("\r\n\u001b[36m[agy-mc]\u001b[0m " + text + "\r\n");
    }

    public synchronized void resize(int newCols, int newRows) {
        newCols = Math.max(20, newCols);
        newRows = Math.max(5, newRows);
        if (newCols == this.cols && newRows == this.rows) {
            return;
        }
        Cell[][] resized = createGrid(newRows, newCols);
        int copyRows = Math.min(this.rows, newRows);
        int copyCols = Math.min(this.cols, newCols);
        for (int r = 0; r < copyRows; r++) {
            for (int c = 0; c < copyCols; c++) {
                resized[r][c] = this.grid[r][c];
            }
        }
        this.grid = resized;
        if (this.savedMainGrid != null) {
            Cell[][] resizedMain = createGrid(newRows, newCols);
            int mRows = Math.min(this.savedMainGrid.length, newRows);
            int mCols = Math.min(this.savedMainGrid[0].length, newCols);
            for (int r = 0; r < mRows; r++) {
                for (int c = 0; c < mCols; c++) {
                    resizedMain[r][c] = this.savedMainGrid[r][c];
                }
            }
            this.savedMainGrid = resizedMain;
        }
        this.cols = newCols;
        this.rows = newRows;
        this.scrollTop = 0;
        this.scrollBottom = newRows - 1;
        this.cursorRow = clamp(this.cursorRow, 0, newRows - 1);
        this.cursorCol = clamp(this.cursorCol, 0, newCols - 1);
        this.pendingWrap = false;
        this.scrollOffset = Math.min(this.scrollOffset, scrollback.size());
    }

    public synchronized void clear() {
        resetTerminal();
        state = State.GROUND;
        pendingUtf8 = new byte[0];
    }

    public synchronized void scrollLines(int delta) {
        if (altScreen) {
            scrollOffset = 0;
            return;
        }
        scrollOffset = clamp(scrollOffset + delta, 0, scrollback.size());
    }

    public synchronized void resetScroll() {
        scrollOffset = 0;
    }

    public synchronized boolean isAppCursorKeys() {
        return appCursorKeys;
    }

    public synchronized boolean isBracketedPaste() {
        return bracketedPaste;
    }

    public synchronized boolean isAltScreen() {
        return altScreen;
    }

    public synchronized int getCols() {
        return cols;
    }

    public synchronized int getRows() {
        return rows;
    }

    public synchronized Snapshot snapshot() {
        Cell[][] visible = new Cell[rows][cols];
        int effectiveOffset = altScreen ? 0 : Math.min(scrollOffset, scrollback.size());

        if (effectiveOffset == 0) {
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < cols; c++) {
                    visible[r][c] = grid[r][c].copy();
                }
            }
        } else {
            List<Cell[]> history = new ArrayList<>(scrollback);
            int total = history.size() + rows;
            int start = Math.max(0, total - rows - effectiveOffset);
            for (int r = 0; r < rows; r++) {
                int idx = start + r;
                Cell[] src = idx < history.size() ? history.get(idx) : grid[idx - history.size()];
                for (int c = 0; c < cols; c++) {
                    visible[r][c] = c < src.length ? src[c].copy() : new Cell();
                }
            }
        }

        return new Snapshot(
                cols,
                rows,
                visible,
                cursorRow,
                cursorCol,
                cursorVisible && effectiveOffset == 0,
                altScreen,
                appCursorKeys,
                bracketedPaste,
                effectiveOffset,
                scrollback.size(),
                title
        );
    }

    private void processCodePoint(int cp) {
        switch (state) {
            case GROUND -> handleGround(cp);
            case ESCAPE -> handleEscape(cp);
            case ESCAPE_INTERMEDIATE -> {
                if (cp >= 0x30 && cp <= 0x7E) {
                    state = State.GROUND;
                }
            }
            case CSI_ENTRY -> handleCsi(cp);
            case OSC_STRING -> {
                if (cp == 0x07) {
                    finishOsc();
                    state = State.GROUND;
                } else if (cp == 0x1B) {
                    state = State.OSC_ESC;
                } else if (oscBuf.length() < 512) {
                    oscBuf.appendCodePoint(cp);
                }
            }
            case OSC_ESC -> {
                if (cp == '\\') {
                    finishOsc();
                }
                state = State.GROUND;
            }
            case DCS_OR_ST_STRING -> {
                if (cp == 0x07) {
                    state = State.GROUND;
                } else if (cp == 0x1B) {
                    state = State.DCS_ESC;
                }
            }
            case DCS_ESC -> {
                if (cp == '\\') {
                    state = State.GROUND;
                } else {
                    state = State.DCS_OR_ST_STRING;
                }
            }
        }
    }

    private void handleGround(int cp) {
        switch (cp) {
            case 0x1B -> {
                state = State.ESCAPE;
                return;
            }
            case '\r' -> {
                cursorCol = 0;
                pendingWrap = false;
                return;
            }
            case '\n', 0x0B, 0x0C -> {
                lineFeed();
                return;
            }
            case '\b' -> {
                if (pendingWrap) {
                    pendingWrap = false;
                } else if (cursorCol > 0) {
                    cursorCol--;
                }
                return;
            }
            case '\t' -> {
                pendingWrap = false;
                int nextTab = ((cursorCol / 8) + 1) * 8;
                cursorCol = Math.min(cols - 1, nextTab);
                return;
            }
            case 0x07, 0x00, 0x0E, 0x0F -> {
                return;
            }
            default -> {
                if (cp < 0x20 || cp == 0x7F) {
                    return;
                }
                putChar(cp);
            }
        }
    }

    private void handleEscape(int cp) {
        switch (cp) {
            case '[' -> {
                csiBuf.setLength(0);
                state = State.CSI_ENTRY;
            }
            case ']' -> {
                oscBuf.setLength(0);
                state = State.OSC_STRING;
            }
            case 'P', '^', '_' -> state = State.DCS_OR_ST_STRING;
            case '(', ')', '*', '+', '#', '%' -> state = State.ESCAPE_INTERMEDIATE;
            case '7' -> {
                savedCursorRow = cursorRow;
                savedCursorCol = cursorCol;
                state = State.GROUND;
            }
            case '8' -> {
                cursorRow = clamp(savedCursorRow, 0, rows - 1);
                cursorCol = clamp(savedCursorCol, 0, cols - 1);
                pendingWrap = false;
                state = State.GROUND;
            }
            case 'D' -> {
                lineFeed();
                state = State.GROUND;
            }
            case 'E' -> {
                cursorCol = 0;
                lineFeed();
                state = State.GROUND;
            }
            case 'M' -> {
                reverseIndex();
                state = State.GROUND;
            }
            case 'c' -> {
                resetTerminal();
                state = State.GROUND;
            }
            default -> state = State.GROUND;
        }
    }

    private void handleCsi(int cp) {
        if (cp >= 0x40 && cp <= 0x7E) {
            executeCsi((char) cp, csiBuf.toString());
            state = State.GROUND;
        } else if (cp == 0x1B) {
            state = State.ESCAPE;
        } else if (cp >= 0x20 && cp <= 0x3F) {
            if (csiBuf.length() < 128) {
                csiBuf.append((char) cp);
            }
        }
    }

    private void finishOsc() {
        String s = oscBuf.toString();
        int sep = s.indexOf(';');
        if (sep > 0) {
            String cmd = s.substring(0, sep);
            if ("0".equals(cmd) || "2".equals(cmd)) {
                String newTitle = s.substring(sep + 1).trim();
                if (!newTitle.isEmpty()) {
                    this.title = newTitle;
                }
            }
        }
    }

    private void putChar(int cp) {
        int width = charWidth(cp);
        if (width == 0) {
            // Combining character - skip separate cell advancement
            return;
        }

        if (pendingWrap) {
            if (autoWrap) {
                cursorCol = 0;
                lineFeed();
            }
            pendingWrap = false;
        }

        if (width == 2 && cursorCol == cols - 1) {
            if (autoWrap) {
                grid[cursorRow][cursorCol].reset(curFg, curBg);
                cursorCol = 0;
                lineFeed();
            } else {
                return;
            }
        }

        clearWideOverlap(cursorRow, cursorCol);
        Cell cell = grid[cursorRow][cursorCol];
        cell.codePoint = cp;
        cell.fg = curFg;
        cell.bg = curBg;
        cell.attrs = curAttrs;
        lastGraphicCodePoint = cp;

        if (width == 2 && cursorCol + 1 < cols) {
            clearWideOverlap(cursorRow, cursorCol + 1);
            Cell cont = grid[cursorRow][cursorCol + 1];
            cont.codePoint = ' ';
            cont.fg = curFg;
            cont.bg = curBg;
            cont.attrs = curAttrs | ATTR_WIDE_CONT;
        }

        if (cursorCol + width >= cols) {
            cursorCol = cols - 1;
            pendingWrap = autoWrap;
        } else {
            cursorCol += width;
        }
    }

    private void clearWideOverlap(int row, int col) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) return;
        Cell c = grid[row][col];
        if ((c.attrs & ATTR_WIDE_CONT) != 0 && col > 0) {
            grid[row][col - 1].reset(curFg, curBg);
            c.reset(curFg, curBg);
        } else if (charWidth(c.codePoint) == 2 && col + 1 < cols && (grid[row][col + 1].attrs & ATTR_WIDE_CONT) != 0) {
            grid[row][col + 1].reset(curFg, curBg);
        }
    }

    private void lineFeed() {
        pendingWrap = false;
        if (cursorRow == scrollBottom) {
            scrollUp(1);
        } else if (cursorRow < rows - 1) {
            cursorRow++;
        }
    }

    private void reverseIndex() {
        pendingWrap = false;
        if (cursorRow == scrollTop) {
            scrollDown(1);
        } else if (cursorRow > 0) {
            cursorRow--;
        }
    }

    private void scrollUp(int count) {
        count = Math.max(1, Math.min(count, scrollBottom - scrollTop + 1));
        for (int n = 0; n < count; n++) {
            if (!altScreen && scrollTop == 0 && scrollBottom == rows - 1) {
                Cell[] topCopy = new Cell[cols];
                for (int c = 0; c < cols; c++) {
                    topCopy[c] = grid[0][c].copy();
                }
                scrollback.addLast(topCopy);
                while (scrollback.size() > MAX_SCROLLBACK) {
                    scrollback.removeFirst();
                }
                if (scrollOffset > 0) {
                    scrollOffset = Math.min(scrollOffset + 1, scrollback.size());
                }
            }
            for (int r = scrollTop; r < scrollBottom; r++) {
                grid[r] = grid[r + 1];
            }
            grid[scrollBottom] = createRow(cols, DEFAULT_FG, curBg);
        }
    }

    private void scrollDown(int count) {
        count = Math.max(1, Math.min(count, scrollBottom - scrollTop + 1));
        for (int n = 0; n < count; n++) {
            for (int r = scrollBottom; r > scrollTop; r--) {
                grid[r] = grid[r - 1];
            }
            grid[scrollTop] = createRow(cols, DEFAULT_FG, curBg);
        }
    }

    private void executeCsi(char finalChar, String rawParams) {
        boolean decPrivate = rawParams.startsWith("?");
        boolean gtPrivate = rawParams.startsWith(">");
        boolean ltPrivate = rawParams.startsWith("<");
        boolean eqPrivate = rawParams.startsWith("=");
        String clean = (decPrivate || gtPrivate || ltPrivate || eqPrivate) ? rawParams.substring(1) : rawParams;

        // Strip trailing intermediate bytes (like space before q)
        int end = clean.length();
        while (end > 0 && clean.charAt(end - 1) >= 0x20 && clean.charAt(end - 1) <= 0x2F) {
            end--;
        }
        clean = clean.substring(0, end);

        if (decPrivate) {
            handleDecPrivate(finalChar, parseParams(clean));
            return;
        }
        if (gtPrivate || ltPrivate || eqPrivate) {
            // Secondary DA / Kitty keyboard protocol (>5u, <u, =...) - ignore gracefully
            return;
        }

        int[] params = parseParams(clean);
        switch (finalChar) {
            case 'A' -> {
                cursorRow = Math.max(scrollTop, cursorRow - param(params, 0, 1));
                pendingWrap = false;
            }
            case 'B' -> {
                cursorRow = Math.min(scrollBottom, cursorRow + param(params, 0, 1));
                pendingWrap = false;
            }
            case 'C' -> {
                cursorCol = Math.min(cols - 1, cursorCol + param(params, 0, 1));
                pendingWrap = false;
            }
            case 'D' -> {
                cursorCol = Math.max(0, cursorCol - param(params, 0, 1));
                pendingWrap = false;
            }
            case 'E' -> {
                cursorRow = Math.min(scrollBottom, cursorRow + param(params, 0, 1));
                cursorCol = 0;
                pendingWrap = false;
            }
            case 'F' -> {
                cursorRow = Math.max(scrollTop, cursorRow - param(params, 0, 1));
                cursorCol = 0;
                pendingWrap = false;
            }
            case 'G', '`' -> {
                cursorCol = clamp(param(params, 0, 1) - 1, 0, cols - 1);
                pendingWrap = false;
            }
            case 'I' -> {
                // CHT: Cursor Horizontal Forward Tabulation
                int n = param(params, 0, 1);
                for (int i = 0; i < n && cursorCol < cols - 1; i++) {
                    cursorCol = Math.min(cols - 1, ((cursorCol / 8) + 1) * 8);
                }
                pendingWrap = false;
            }
            case 'Z' -> {
                // CBT: Cursor Backward Tabulation (used heavily by BubbleTea/agy cursor optimizer!)
                int n = param(params, 0, 1);
                for (int i = 0; i < n && cursorCol > 0; i++) {
                    cursorCol = ((cursorCol - 1) / 8) * 8;
                }
                pendingWrap = false;
            }
            case 'b' -> {
                // REP: Repeat preceding graphic character
                int n = Math.min(cols * 2, param(params, 0, 1));
                for (int i = 0; i < n; i++) {
                    putChar(lastGraphicCodePoint);
                }
            }
            case 'd' -> {
                cursorRow = clamp(param(params, 0, 1) - 1, 0, rows - 1);
                pendingWrap = false;
            }
            case 'H', 'f' -> {
                int r = param(params, 0, 1) - 1;
                int c = param(params, 1, 1) - 1;
                if (originMode) {
                    cursorRow = clamp(scrollTop + r, scrollTop, scrollBottom);
                } else {
                    cursorRow = clamp(r, 0, rows - 1);
                }
                cursorCol = clamp(c, 0, cols - 1);
                pendingWrap = false;
            }
            case 'J' -> eraseInDisplay(param(params, 0, 0));
            case 'K' -> eraseInLine(param(params, 0, 0));
            case 'X' -> {
                int n = param(params, 0, 1);
                int endCol = Math.min(cols, cursorCol + n);
                clearWideOverlap(cursorRow, cursorCol);
                if (endCol > 0 && endCol - 1 < cols) {
                    clearWideOverlap(cursorRow, endCol - 1);
                }
                for (int c = cursorCol; c < endCol; c++) {
                    grid[cursorRow][c].reset(DEFAULT_FG, curBg);
                }
            }
            case 'L' -> insertLines(param(params, 0, 1));
            case 'M' -> deleteLines(param(params, 0, 1));
            case '@' -> insertChars(param(params, 0, 1));
            case 'P' -> deleteChars(param(params, 0, 1));
            case 'S' -> scrollUp(param(params, 0, 1));
            case 'T' -> scrollDown(param(params, 0, 1));
            case 'r' -> {
                int top = param(params, 0, 1) - 1;
                int bot = params.length >= 2 && params[1] > 0 ? params[1] - 1 : rows - 1;
                top = clamp(top, 0, rows - 1);
                bot = clamp(bot, 0, rows - 1);
                if (top < bot) {
                    scrollTop = top;
                    scrollBottom = bot;
                } else {
                    scrollTop = 0;
                    scrollBottom = rows - 1;
                }
                cursorRow = originMode ? scrollTop : 0;
                cursorCol = 0;
                pendingWrap = false;
            }
            case 's' -> {
                savedCursorRow = cursorRow;
                savedCursorCol = cursorCol;
            }
            case 'u' -> {
                cursorRow = clamp(savedCursorRow, 0, rows - 1);
                cursorCol = clamp(savedCursorCol, 0, cols - 1);
                pendingWrap = false;
            }
            case 'm' -> handleSgr(clean);
            default -> {
                // Ignore unsupported CSI sequences cleanly
            }
        }
    }

    private void handleDecPrivate(char finalChar, int[] params) {
        if (finalChar != 'h' && finalChar != 'l') {
            return;
        }
        boolean enable = (finalChar == 'h');
        for (int p : params) {
            switch (p) {
                case 1 -> appCursorKeys = enable;
                case 6 -> {
                    originMode = enable;
                    cursorRow = originMode ? scrollTop : 0;
                    cursorCol = 0;
                }
                case 7 -> autoWrap = enable;
                case 25 -> cursorVisible = enable;
                case 47, 1047 -> switchAltScreen(enable, false);
                case 1049 -> switchAltScreen(enable, true);
                case 2004 -> bracketedPaste = enable;
                default -> {
                    // Ignore other modes (mouse reporting, sync output ?2026, focus ?1004, etc.)
                }
            }
        }
    }

    private void switchAltScreen(boolean enable, boolean saveCursor) {
        if (enable == altScreen) {
            return;
        }
        if (enable) {
            if (saveCursor) {
                savedMainCursorRow = cursorRow;
                savedMainCursorCol = cursorCol;
            }
            savedMainGrid = grid;
            grid = createGrid(rows, cols);
            altScreen = true;
            scrollTop = 0;
            scrollBottom = rows - 1;
            cursorRow = 0;
            cursorCol = 0;
            scrollOffset = 0;
            pendingWrap = false;
        } else {
            if (savedMainGrid != null) {
                grid = savedMainGrid;
                savedMainGrid = null;
            } else {
                grid = createGrid(rows, cols);
            }
            altScreen = false;
            scrollTop = 0;
            scrollBottom = rows - 1;
            if (saveCursor) {
                cursorRow = clamp(savedMainCursorRow, 0, rows - 1);
                cursorCol = clamp(savedMainCursorCol, 0, cols - 1);
            }
            pendingWrap = false;
        }
    }

    private void eraseInDisplay(int mode) {
        switch (mode) {
            case 0 -> {
                eraseInLine(0);
                for (int r = cursorRow + 1; r < rows; r++) {
                    grid[r] = createRow(cols, DEFAULT_FG, curBg);
                }
            }
            case 1 -> {
                for (int r = 0; r < cursorRow; r++) {
                    grid[r] = createRow(cols, DEFAULT_FG, curBg);
                }
                eraseInLine(1);
            }
            case 2 -> {
                for (int r = 0; r < rows; r++) {
                    grid[r] = createRow(cols, DEFAULT_FG, curBg);
                }
            }
            case 3 -> {
                scrollback.clear();
                scrollOffset = 0;
                for (int r = 0; r < rows; r++) {
                    grid[r] = createRow(cols, DEFAULT_FG, curBg);
                }
            }
        }
    }

    private void eraseInLine(int mode) {
        switch (mode) {
            case 0 -> {
                clearWideOverlap(cursorRow, cursorCol);
                for (int c = cursorCol; c < cols; c++) {
                    grid[cursorRow][c].reset(DEFAULT_FG, curBg);
                }
            }
            case 1 -> {
                clearWideOverlap(cursorRow, cursorCol);
                for (int c = 0; c <= cursorCol && c < cols; c++) {
                    grid[cursorRow][c].reset(DEFAULT_FG, curBg);
                }
            }
            case 2 -> grid[cursorRow] = createRow(cols, DEFAULT_FG, curBg);
        }
    }

    private void insertLines(int n) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return;
        n = Math.min(n, scrollBottom - cursorRow + 1);
        for (int i = 0; i < n; i++) {
            for (int r = scrollBottom; r > cursorRow; r--) {
                grid[r] = grid[r - 1];
            }
            grid[cursorRow] = createRow(cols, DEFAULT_FG, curBg);
        }
        cursorCol = 0;
        pendingWrap = false;
    }

    private void deleteLines(int n) {
        if (cursorRow < scrollTop || cursorRow > scrollBottom) return;
        n = Math.min(n, scrollBottom - cursorRow + 1);
        for (int i = 0; i < n; i++) {
            for (int r = cursorRow; r < scrollBottom; r++) {
                grid[r] = grid[r + 1];
            }
            grid[scrollBottom] = createRow(cols, DEFAULT_FG, curBg);
        }
        cursorCol = 0;
        pendingWrap = false;
    }

    private void insertChars(int n) {
        n = Math.min(n, cols - cursorCol);
        clearWideOverlap(cursorRow, cursorCol);
        Cell[] row = grid[cursorRow];
        for (int c = cols - 1; c >= cursorCol + n; c--) {
            row[c] = row[c - n];
        }
        for (int c = cursorCol; c < cursorCol + n; c++) {
            Cell cell = new Cell();
            cell.reset(DEFAULT_FG, curBg);
            row[c] = cell;
        }
        if (cols > 0 && (row[cols - 1].attrs & ATTR_WIDE_CONT) == 0 && charWidth(row[cols - 1].codePoint) == 2) {
            row[cols - 1].reset(DEFAULT_FG, curBg);
        }
    }

    private void deleteChars(int n) {
        n = Math.min(n, cols - cursorCol);
        clearWideOverlap(cursorRow, cursorCol);
        if (cursorCol + n < cols) {
            clearWideOverlap(cursorRow, cursorCol + n);
        }
        Cell[] row = grid[cursorRow];
        for (int c = cursorCol; c < cols - n; c++) {
            row[c] = row[c + n];
        }
        for (int c = cols - n; c < cols; c++) {
            Cell cell = new Cell();
            cell.reset(DEFAULT_FG, curBg);
            row[c] = cell;
        }
    }

    private void handleSgr(String raw) {
        String[] groups = raw.split(";", -1);
        int[] params = new int[groups.length];
        for (int i = 0; i < groups.length; i++) {
            params[i] = param(parseParams(groups[i]), 0, 0);
        }
        for (int i = 0; i < params.length; i++) {
            int p = params[i];
            // "4:3" is one parameter with a sub-parameter, unlike "4;3".
            int[] sub = parseParams(groups[i]);
            if (p == 0) {
                resetSgr();
            } else if (p == 1) {
                curAttrs |= ATTR_BOLD;
            } else if (p == 2) {
                curAttrs |= ATTR_DIM;
            } else if (p == 3) {
                curAttrs |= ATTR_ITALIC;
            } else if (p == 4) {
                if (sub.length > 1 && sub[1] == 0) {
                    curAttrs &= ~ATTR_UNDERLINE;
                } else {
                    curAttrs |= ATTR_UNDERLINE;
                }
            } else if (p == 7) {
                curAttrs |= ATTR_INVERSE;
            } else if (p == 9) {
                curAttrs |= ATTR_STRIKE;
            } else if (p == 22) {
                curAttrs &= ~(ATTR_BOLD | ATTR_DIM);
            } else if (p == 23) {
                curAttrs &= ~ATTR_ITALIC;
            } else if (p == 24) {
                curAttrs &= ~ATTR_UNDERLINE;
            } else if (p == 27) {
                curAttrs &= ~ATTR_INVERSE;
            } else if (p == 29) {
                curAttrs &= ~ATTR_STRIKE;
            } else if (p >= 30 && p <= 37) {
                curFg = ANSI_16[p - 30];
            } else if (p == 39) {
                curFg = DEFAULT_FG;
            } else if (p >= 40 && p <= 47) {
                curBg = ANSI_16[p - 40];
            } else if (p == 49) {
                curBg = DEFAULT_BG;
            } else if (p >= 90 && p <= 97) {
                curFg = ANSI_16[8 + (p - 90)];
            } else if (p >= 100 && p <= 107) {
                curBg = ANSI_16[8 + (p - 100)];
            } else if (p == 38 || p == 48 || p == 58) {
                boolean colon = sub.length > 1;
                int[] spec = colon ? sub : params;
                int mode = colon ? 1 : i + 1;
                int color;
                int used;
                if (mode + 1 < spec.length && spec[mode] == 5) {
                    color = xterm256ToArgb(spec[mode + 1]);
                    used = 2;
                } else if (mode + 3 < spec.length && spec[mode] == 2) {
                    // The colon form may carry a colour space id first: 38:2:<id>:r:g:b
                    int rgb = colon && spec.length >= 6 ? 3 : mode + 1;
                    color = 0xFF000000 | (clamp(spec[rgb], 0, 255) << 16)
                            | (clamp(spec[rgb + 1], 0, 255) << 8) | clamp(spec[rgb + 2], 0, 255);
                    used = 4;
                } else {
                    continue;
                }
                if (p == 38) curFg = color;
                if (p == 48) curBg = color; // 58 is the underline colour, which is not drawn
                if (!colon) i += used;
            }
        }
    }

    private void resetSgr() {
        curFg = DEFAULT_FG;
        curBg = DEFAULT_BG;
        curAttrs = 0;
    }

    private void resetTerminal() {
        altScreen = false;
        savedMainGrid = null;
        grid = createGrid(rows, cols);
        cursorRow = 0;
        cursorCol = 0;
        scrollTop = 0;
        scrollBottom = rows - 1;
        cursorVisible = true;
        appCursorKeys = false;
        bracketedPaste = false;
        originMode = false;
        autoWrap = true;
        pendingWrap = false;
        scrollback.clear();
        scrollOffset = 0;
        savedCursorRow = 0;
        savedCursorCol = 0;
        lastGraphicCodePoint = ' ';
        resetSgr();
    }

    private static int[] parseParams(String s) {
        if (s.isEmpty()) {
            return new int[0];
        }
        String[] parts = s.split("[;:]", -1);
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty()) {
                out[i] = 0;
            } else {
                try {
                    out[i] = Integer.parseInt(p);
                } catch (NumberFormatException e) {
                    out[i] = 0;
                }
            }
        }
        return out;
    }

    private static int param(int[] params, int idx, int def) {
        if (idx >= params.length || params[idx] <= 0) {
            return def;
        }
        return params[idx];
    }

    public static int xterm256ToArgb(int idx) {
        if (idx < 0) return DEFAULT_FG;
        if (idx < 16) return ANSI_16[idx];
        if (idx < 232) {
            int n = idx - 16;
            int r = (n / 36) % 6;
            int g = (n / 6) % 6;
            int b = n % 6;
            int rr = r == 0 ? 0 : 55 + r * 40;
            int gg = g == 0 ? 0 : 55 + g * 40;
            int bb = b == 0 ? 0 : 55 + b * 40;
            return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
        }
        if (idx <= 255) {
            int gray = 8 + (idx - 232) * 10;
            return 0xFF000000 | (gray << 16) | (gray << 8) | gray;
        }
        return DEFAULT_FG;
    }

    public static int charWidth(int cp) {
        if (cp == 0) return 0;
        int type = Character.getType(cp);
        if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK || type == Character.FORMAT) {
            return 0;
        }
        if (cp >= 0x1F1E6 && cp <= 0x1F1FF) {
            return 1; // a flag is two of these and takes two cells
        }
        // CJK Unified Ideographs, Fullwidth Forms, Hangul, Hiragana, Katakana, emoji drawn wide by default
        if ((cp >= 0x1100 && cp <= 0x115F)
                || (cp >= 0x2E80 && cp <= 0xA4CF && cp != 0x303F)
                || (cp >= 0xAC00 && cp <= 0xD7A3)
                || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0xFE10 && cp <= 0xFE19)
                || (cp >= 0xFE30 && cp <= 0xFE6F)
                || (cp >= 0xFF00 && cp <= 0xFF60)
                || (cp >= 0xFFE0 && cp <= 0xFFE6)
                || Character.isEmojiPresentation(cp)
                || (cp >= 0x20000 && cp <= 0x3FFFD)) {
            return 2;
        }
        return 1;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Utility for unit testing: returns trimmed text of a visible row. */
    public synchronized String getRowText(int row) {
        if (row < 0 || row >= rows) return "";
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < cols; c++) {
            if ((grid[row][c].attrs & ATTR_WIDE_CONT) != 0) continue;
            sb.appendCodePoint(grid[row][c].codePoint);
        }
        return sb.toString().stripTrailing();
    }
}
