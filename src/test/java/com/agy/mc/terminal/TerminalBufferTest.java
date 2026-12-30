package com.agy.mc.terminal;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class TerminalBufferTest {

    @Test
    void handlesColorsCursorAndCjkWideChars() {
        TerminalBuffer buf = new TerminalBuffer(40, 10);
        buf.feedString("\u001b[1;38;2;255;128;0mHello \u4e16\u754c\u001b[0m\r\nLine2");

        assertEquals("Hello \u4e16\u754c", buf.getRowText(0));
        assertEquals("Line2", buf.getRowText(1));

        TerminalBuffer.Snapshot snap = buf.snapshot();
        TerminalBuffer.Cell h = snap.visibleRows()[0][0];
        assertEquals('H', h.codePoint);
        assertEquals(0xFFFF8000, h.fg);
        assertTrue((h.attrs & TerminalBuffer.ATTR_BOLD) != 0);

        // CJK wide char '世' at col 6, continuation marker at col 7
        TerminalBuffer.Cell wide = snap.visibleRows()[0][6];
        TerminalBuffer.Cell cont = snap.visibleRows()[0][7];
        assertEquals('\u4e16', wide.codePoint);
        assertTrue((cont.attrs & TerminalBuffer.ATTR_WIDE_CONT) != 0);
    }

    @Test
    void handlesAltScreenAndOscTitle() {
        TerminalBuffer buf = new TerminalBuffer(40, 8);
        buf.feedString("MainScreenLine");
        buf.feedString("\u001b]0;Agy Custom Title\u0007");
        buf.feedString("\u001b[?1049h\u001b[2;5HAltTUI");

        TerminalBuffer.Snapshot altSnap = buf.snapshot();
        assertTrue(altSnap.altScreen());
        assertEquals("Agy Custom Title", altSnap.title());
        assertEquals("    AltTUI", buf.getRowText(1));

        buf.feedString("\u001b[?1049l");
        TerminalBuffer.Snapshot mainSnap = buf.snapshot();
        assertFalse(mainSnap.altScreen());
        assertEquals("MainScreenLine", buf.getRowText(0));
    }

    @Test
    void handlesSplitUtf8AcrossChunksAndScrollback() {
        TerminalBuffer buf = new TerminalBuffer(30, 5);
        byte[] chinese = "\u4f60\u597d\u4e16\u754c".getBytes(StandardCharsets.UTF_8);
        // Feed 1 byte at a time to test incremental UTF-8 decoding
        for (byte b : chinese) {
            buf.feedBytes(new byte[]{b});
        }
        assertEquals("\u4f60\u597d\u4e16\u754c", buf.getRowText(0));

        // Push 10 lines to create scrollback
        for (int i = 1; i <= 10; i++) {
            buf.feedString("\r\nRow" + i);
        }
        TerminalBuffer.Snapshot bottom = buf.snapshot();
        assertTrue(bottom.scrollbackSize() >= 5);
        assertEquals("Row10", buf.getRowText(4));

        buf.scrollLines(5);
        TerminalBuffer.Snapshot scrolled = buf.snapshot();
        assertEquals(5, scrolled.scrollOffset());
    }

    @Test
    void handlesCsiBackwardForwardTabRepAndWideCharErase() {
        TerminalBuffer buf = new TerminalBuffer(80, 10);
        // Simulate real agy DEL3 sequence: "> 你好世界中文测试" then CSI Z (back tab to col 8) + CSI K + "测试"
        buf.feedString("> \u4f60\u597d\u4e16\u754c\u4e2d\u6587\u6d4b\u8bd5");
        // Cursor is at col 18 (2 + 8*2). Move back to col 12, then CSI Z -> col 8, erase to EOL, write "测试"
        buf.feedString("\u001b[13G\u001b[Z\u001b[K\u6d4b\u8bd5");
        assertEquals("> \u4f60\u597d\u4e16\u6d4b\u8bd5", buf.getRowText(0));

        // CSI I (forward tab) from col 12 -> col 16
        buf.feedString("\u001b[IX");
        assertEquals("> \u4f60\u597d\u4e16\u6d4b\u8bd5    X", buf.getRowText(0));

        // Wide char boundary erase: land on right half (col 3) of '你' (cols 2..3) and CSI K -> '你' must be cleared too
        buf.feedString("\u001b[4G\u001b[K");
        assertEquals(">", buf.getRowText(0));

        // Kitty keyboard pop CSI < u must NOT restore cursor to (0,0)
        buf.feedString("\u001b[2;5HOK\u001b[<u!");
        assertEquals("    OK!", buf.getRowText(1));
    }

    @Test
    void clearAndRisResetEveryMode() {
        for (boolean ris : new boolean[]{false, true}) {
            TerminalBuffer buf = new TerminalBuffer(40, 10);
            buf.feedString("old\u001b[?1049h\u001b[?2004h\u001b[?1h\u001b[?25l\u001b[3;5r\u001b[41;4m");
            if (ris) {
                buf.feedString("\u001bc");
            } else {
                buf.feedBytes(new byte[]{0x1B, '[', '3', (byte) 0xE4}); // stopped in the middle of a sequence
                buf.clear();
            }
            buf.feedString("a\r\nb\r\nc\r\nd\r\ne\r\nf");

            TerminalBuffer.Snapshot snap = buf.snapshot();
            assertFalse(snap.altScreen() || snap.bracketedPaste() || snap.appCursorKeys());
            assertTrue(snap.cursorVisible());
            assertEquals("a", buf.getRowText(0));
            assertEquals("f", buf.getRowText(5), "The old scroll region must be gone");
            assertEquals(TerminalBuffer.DEFAULT_BG, snap.visibleRows()[0][0].bg);
            assertEquals(0, snap.visibleRows()[0][0].attrs);
        }
    }

    @Test
    void readsColonAndSemicolonColours() {
        assertEquals(0xFF0A141E, styled("38:2::10:20:30").fg);
        assertEquals(0xFF0A141E, styled("38:2:10:20:30").fg);
        assertEquals(0xFF0A141E, styled("38;2;10;20;30").fg);
        assertEquals(TerminalBuffer.xterm256ToArgb(196), styled("48:5:196").bg);
        assertEquals(TerminalBuffer.xterm256ToArgb(196), styled("48;5;196").bg);

        TerminalBuffer.Cell curly = styled("4:3");
        assertEquals(TerminalBuffer.ATTR_UNDERLINE, curly.attrs, "4:3 is a curly underline, not underline plus italic");
        assertEquals(0, styled("4;4:0").attrs);

        TerminalBuffer.Cell underlineColour = styled("31;58;2;1;2;3;1");
        assertEquals(TerminalBuffer.ATTR_BOLD, underlineColour.attrs, "58 must swallow its own values");
        assertEquals(styled("31").fg, underlineColour.fg);
        assertEquals(TerminalBuffer.DEFAULT_FG, styled("31;").fg, "An empty parameter means reset");
    }

    private static TerminalBuffer.Cell styled(String sgr) {
        TerminalBuffer buf = new TerminalBuffer(20, 5);
        buf.feedString("\u001b[" + sgr + "mX");
        return buf.snapshot().visibleRows()[0][0];
    }

    @Test
    void emojiWidthsMatchTheTerminalStandard() {
        for (String wide : new String[]{"\u2705", "\u26A1", "\u274C", "\u2728", "\uD83D\uDE80", "\u4E16"}) {
            assertEquals(2, TerminalBuffer.charWidth(wide.codePointAt(0)), wide);
        }
        for (String narrow : new String[]{"\u2714", "\u26A0", "\u2192", "\uD83C\uDF21", "\uD83C\uDDEF", "a"}) {
            assertEquals(1, TerminalBuffer.charWidth(narrow.codePointAt(0)), narrow);
        }
    }
}
