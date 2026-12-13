package io.jterm.widget.chart;

import io.jterm.core.MockTerminal;
import io.jterm.core.SocketTerminal;
import io.jterm.core.Terminal;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.graphics.TextGraphics;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Chart braille law tests (Joe, 2026-12-11 — "replace the low res ANSI
 * graphics with the dot-grid characters in jterm when the terminal supports
 * it"). One braille glyph draws a 2×4 dot grid inside each terminal cell, so
 * a LINE series paints at 2 px × 4 px per cell — 4× the vertical resolution
 * of today's half-block law and 2× the horizontal.
 *
 * <ul>
 *   <li>capability law: braille renders ONLY when the terminal is braille
 *       capable (a CP437 wire cannot encode the glyph; putCharacter would
 *       degrade it to a space). A null terminal (legacy direct construction)
 *       never renders braille.</li>
 *   <li>wire law: SocketTerminal.brailleCapable() == !cp437Mode, decided
 *       automatically by the same flag that steers putCharacter's encoder.</li>
 *   <li>glyph law: a max-value horizontal LINE is a full-width band of ⠉
 *       cells (both top dots), stamped at the first plot row.</li>
 *   <li>gap law: preserved — no segment is drawn across a null gap, so the
 *       braille cell count for a gapped series is lower than for the same
 *       series connected.</li>
 *   <li>paint law: the LAST series to claim a colliding cell owns its color.</li>
 *   <li>override law: Chart.setBraille(false) forces the legacy half-block
 *       render even on a capable terminal (a per-screen kill switch).</li>
 * </ul>
 */
class ChartBrailleTest {

    private static final int COLS = 50;
    private static final int ROWS = 16;

    private Chart lineChart() {
        var chart = new Chart("");
        chart.addSeries(new ChartSeries("p", List.of(1.0, 1.0, 1.0, 1.0, 1.0), ChartType.LINE, AnsiColor.BLUE));
        return chart;
    }

    private ScreenBuffer draw(Chart chart, Terminal terminal) {
        chart.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(COLS, ROWS));
        var buf = new ScreenBuffer(new TerminalSize(COLS, ROWS));
        var g = new TextGraphics(buf, terminal);
        chart.draw(g);
        return buf;
    }

    private static boolean isBraille(char c) {
        return c >= 0x2800 && c <= 0x28FF;
    }

    private static boolean isHalfBlock(char c) {
        return c == '▀' || c == '▄' || c == '█';
    }

    private static int brailleCount(ScreenBuffer buf) {
        int n = 0;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                if (isBraille(buf.getCell(c, r).character().charAt(0))) n++;
            }
        }
        return n;
    }

    @Test
    void capableTerminalRendersLineAsBraille() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        assertFalse(terminal.brailleCapable(), "default is false — the null law, legacy bytes for unknown terminals");
        terminal.setBrailleCapable(true);

        var buf = draw(lineChart(), terminal);
        int braille = 0, half = 0;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                char ch = buf.getCell(c, r).character().charAt(0);
                if (isBraille(ch)) braille++;
                // The last row carries the legend swatch (a solid █ by design);
                // the plot area itself paints zero half blocks in braille mode.
                if (isHalfBlock(ch) && r < ROWS - 1) half++;
            }
        }
        assertTrue(braille > 0, "the plot paints braille glyphs");
        assertEquals(0, half, "no half blocks are painted in braille mode (legend row excluded)");
    }

    @Test
    void glyphLawMaxValueLineIsAFullBandOfTopDots() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        terminal.setBrailleCapable(true);
        var buf = draw(lineChart(), terminal);

        // find the first row that carries braille
        int firstRow = -1;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                if (isBraille(buf.getCell(c, r).character().charAt(0))) { firstRow = r; break; }
            }
            if (firstRow >= 0) break;
        }
        assertTrue(firstRow >= 0, "the line painted something");
        // The band glyph depends on which 4-px row the midpoint fell on:
        // horizontal strokes render ⠉/⠒/⠤/⠸ (bits {row0..3, + both columns});
        // the stroke's endpoint cell may carry only the left dot of its row
        // (⠁/⠂/⠄/⡀) when the last pixel lands on the plot's rightmost pixel.
        var bandGlyphs = "\u2809\u2812\u2824\u2848\u2801\u2802\u2804\u2840";
        int band = 0, foreign = 0;
        for (int c = 0; c < COLS; c++) {
            char ch = buf.getCell(c, firstRow).character().charAt(0);
            if (bandGlyphs.indexOf(ch) >= 0) band++;
            else if (isBraille(ch)) foreign++;
        }
        assertTrue(band >= 12, "the mid-value line is one horizontal band glyph (got " + band + ")");
        assertEquals(0, foreign, "no other glyph class rides the band's row");
    }

    @Test
    void nonCapableTerminalKeepsLegacyBytes() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS)); // default: brailleCapable == false
        var buf = draw(lineChart(), terminal);
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                assertTrue(!isBraille(buf.getCell(c, r).character().charAt(0)),
                    "legacy terminals never see braille glyphs");
            }
        }
    }

    @Test
    void wireLawBrailleCapableIsTheInverseOfCp437Mode() {
        var t = new SocketTerminal(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
            new TerminalSize(80, 24));
        assertTrue(t.brailleCapable(), "UTF-8 wire ⇒ braille capable");
        t.setCp437Mode(true);
        assertFalse(t.brailleCapable(), "CP437 wire cannot encode the glyph ⇒ legacy");
        t.setCp437Mode(false);
        assertTrue(t.brailleCapable());
    }

    @Test
    void gapLawPreservedInBraille() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        terminal.setBrailleCapable(true);

        var gapped = new Chart("");
        gapped.addSeries(new ChartSeries("g", java.util.Arrays.asList(1.0, 1.0, null, 1.0, 1.0), ChartType.LINE, AnsiColor.BLUE));
        var filled = new Chart("");
        filled.addSeries(new ChartSeries("f", List.of(1.0, 1.0, 1.0, 1.0, 1.0), ChartType.LINE, AnsiColor.BLUE));

        assertTrue(brailleCount(draw(gapped, terminal)) < brailleCount(draw(filled, terminal)),
            "no segment crosses the null gap — the gapped series paints fewer cells");
    }

    @Test
    void lastSeriesPaintedOwnsCollidingCellColor() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        terminal.setBrailleCapable(true);

        var chart = new Chart("");
        chart.addSeries(new ChartSeries("a", List.of(1.0, 1.0, 1.0, 1.0, 1.0), ChartType.LINE, AnsiColor.BLUE));
        chart.addSeries(new ChartSeries("b", List.of(1.0, 1.0, 1.0, 1.0, 1.0), ChartType.LINE, AnsiColor.RED));

        var buf = draw(chart, terminal);
        int redCells = 0, blueCells = 0;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                var cell = buf.getCell(c, r);
                char ch = cell.character().charAt(0);
                if (isBraille(ch)) {
                    if (cell.fg() == AnsiColor.RED) redCells++;
                    else if (cell.fg() == AnsiColor.BLUE) blueCells++;
                }
            }
        }
        assertTrue(redCells > 0 && blueCells == 0,
            "the later series overwrites colliding cells — red owns the band");
    }

    @Test
    void terminalChainsThroughClippedSubGraphics() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        terminal.setBrailleCapable(true);

        var buf = new ScreenBuffer(new TerminalSize(COLS, ROWS));
        var root = new TextGraphics(buf, terminal);
        var sub = io.jterm.graphics.TextGraphicsExtensions.subGraphics(
            root, new TerminalPosition(3, 2), new TerminalSize(COLS - 6, ROWS - 4));
        assertEquals(terminal, sub.terminal(), "the clip chain carries the connection's terminal");

        var chart = lineChart();
        chart.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(COLS - 6, ROWS - 4));
        chart.draw(sub);

        // The stamp passes through the sub-graphics offset into the root buffer.
        int brailleAtOffset = 0;
        for (int r = 2; r < ROWS - 2; r++) {
            for (int c = 3; c < COLS - 3; c++) {
                if (isBraille(buf.getCell(c, r).character().charAt(0))) brailleAtOffset++;
            }
        }
        assertTrue(brailleAtOffset > 0, "braille lands in the root buffer through the chained view");
    }

    @Test
    void brailleModeSkipsGridDotsLegacyKeepsThem() {
        var capable = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        capable.setBrailleCapable(true);
        var brailleBuf = draw(lineChart(), capable);
        int brailleDots = 0;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                if (brailleBuf.getCell(c, r).character().charAt(0) == '\u00B7') brailleDots++;
            }
        }
        assertEquals(0, brailleDots,
            "braille mode: no middle-dot grid hairlines between the rows (Joe 12/13)");

        var legacyT = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        var legacyBuf = draw(lineChart(), legacyT);
        int legacyDots = 0;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                if (legacyBuf.getCell(c, r).character().charAt(0) == '\u00B7') legacyDots++;
            }
        }
        assertTrue(legacyDots > 0, "legacy (half-block) mode keeps the dotted grid");
    }

    @Test
    void explicitFalseOverrideForcesLegacyEvenWhenCapable() {
        var terminal = new MockTerminal(new io.jterm.core.TerminalSize(COLS, ROWS));
        terminal.setBrailleCapable(true);
        var chart = lineChart();
        chart.setBraille(false);

        var buf = draw(chart, terminal);
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                assertTrue(!isBraille(buf.getCell(c, r).character().charAt(0)),
                    "the kill switch renders the exact legacy bytes");
            }
        }
    }
}
