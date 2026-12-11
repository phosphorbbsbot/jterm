package io.jterm.widget;

import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.graphics.TextGraphics;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import io.jterm.style.Color;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.style.ThemeManager;
import io.jterm.widget.model.AbstractTableModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Flash presentation law tests — Card 3 of the sprint plan
 * docs/plans/2026-12-11-table-flash-customization.md (Joe's 12/11 brainstorm:
 * stepped fades, afterglow, per-column config, row scope, directional colors).
 *
 * <p>The built-in tier is now the DECAY LADDER over the base (bg and unrelated
 * modifiers always kept), fraction = elapsed/window of the cell's OWN resolved
 * window:
 * <ul>
 *   <li>HARD: [0,1) bright+BOLD — byte-for-byte today's look.</li>
 *   <li>FADE: [0,1/3) bright+BOLD; [1/3,2/3) bright (BOLD dropped); [2/3,1)
 *       NEUTRAL: plain fg + BOLD kept / DIRECTIONAL: fg color kept, BOLD
 *       dropped (the color is the signal; weight is the neutral signal).</li>
 *   <li>AFTERGLOW: [0,2/5) bright+BOLD; [2/5,1) SGR.DIM replaces BOLD, fg
 *       plain (neutral) / directional fg kept.</li>
 *   <li>DIRECTIONAL base (directionAware + stored UP/DOWN): BRIGHT_GREEN (UP)
 *       / BRIGHT_RED (DOWN) fg + BOLD, bg kept; NONE → neutral.</li>
 * </ul>
 *
 * <p>Plus: Scope.ROW (one stamped cell lights the whole row — text AND
 * padding; separators keep the row style; header never flashes; glyphs stay
 * column-scoped) and PER-COLUMN ColumnFlash resolution goes LIVE (window at
 * stamp/sweep/draw, decay, tri-state directionAware, onlyIfChanged,
 * minGapMillis, forcedStyle — column value when set, else global).
 *
 * <p>Harness identical to {@link TableUpdateHighlightTest} (scan-based
 * assertions; data row i paints at y = i + 1, header skipped; LazyRowModel).
 * No sleeps: the injectable clock seam drives ladder phases and expiries are
 * settled with explicit sweeps before asserting (the ambient 10fps timer
 * reads the same injected clock). Style-dial precedence stays resolver &gt;
 * forced style (column when set) &gt; built-in ladder.
 */
class TableFlashPresentationTest {

    private static ScreenBuffer draw(Table table, int cols, int rows) {
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(cols, rows));
        var buf = new ScreenBuffer(new TerminalSize(cols, rows));
        table.draw(new TextGraphics(buf));
        return buf;
    }

    /** Cells in data row {@code modelRow} (y = modelRow + 1) carrying BOLD. */
    private static List<int[]> flashedCells(ScreenBuffer buf, int modelRow, int cols) {
        List<int[]> hits = new ArrayList<>();
        int y = modelRow + 1;
        for (int x = 0; x < cols; x++) {
            var cell = buf.getCell(x, y);
            if (cell.modifiers().contains(SGR.BOLD)) {
                hits.add(new int[]{x, y});
            }
        }
        return hits;
    }

    private static boolean anyBold(ScreenBuffer buf, int modelRow, int cols) {
        return !flashedCells(buf, modelRow, cols).isEmpty();
    }

    /** The rendered glyphs of data row {@code modelRow}, as one String (scan-based text asserts). */
    private static String rowText(ScreenBuffer buf, int modelRow, int cols) {
        int y = modelRow + 1;
        var sb = new StringBuilder();
        for (int x = 0; x < cols; x++) {
            sb.append(buf.getCell(x, y).character());
        }
        return sb.toString();
    }

    /** Left x of column {@code col}'s drawn span (widths of earlier columns + one "│" each). */
    private static int spanStart(Table table, int col) {
        int x = 0;
        for (int c = 0; c < col; c++) {
            x += table.getColumnWidth(c) + 1; // widths settled by an up-front plain draw
        }
        return x;
    }

    /** One-past-the-right x of column {@code col}'s drawn span (text AND padding). */
    private static int spanEnd(Table table, int col) {
        return spanStart(table, col) + table.getColumnWidth(col);
    }

    /**
     * Asserts every cell of the span carries exactly the given flash look:
     * fg color, BOLD/DIM membership, and (when {@code bg != null}) the
     * background — scanned off the buffer, text and padding alike.
     */
    private static void assertSpanLooks(ScreenBuffer buf, int y, int startX, int endX,
                                        Color fg, boolean bold, boolean dim, Color bg, String label) {
        assertTrue(startX < endX, label + ": span is non-empty (widths settled by an up-front draw)");
        for (int x = startX; x < endX; x++) {
            var cell = buf.getCell(x, y);
            assertEquals(fg, cell.fg(), label + " fg at x=" + x);
            assertEquals(bold, cell.modifiers().contains(SGR.BOLD), label + " BOLD at x=" + x);
            assertEquals(dim, cell.modifiers().contains(SGR.DIM), label + " DIM at x=" + x);
            if (bg != null) {
                assertSame(bg, cell.bg(), label + " bg at x=" + x);
            }
        }
    }

    /** Config builder pre-set to the standard 1000ms flash window (HARD, CELL). */
    private static TableFlashConfig.Builder window1000() {
        return new TableFlashConfig.Builder().windowMillis(1_000);
    }

    /**
     * Two-col model that emits its own events (copied from
     * TableUpdateHighlightTest + the StampingTest mutators): {@link #setCell}
     * fires a column-scoped CELLS_CHANGED (the genuine change shape),
     * {@link #updateRow} fires the lazy row-level ROWS_CHANGED re-emit.
     */
    private static final class LazyRowModel extends AbstractTableModel {
        private String[][] rows;

        LazyRowModel(String[][] rows) {
            this.rows = rows;
        }

        void setCell(int row, int col, String value) {
            rows[row][col] = value;
            fireCellsChanged(row, row, col);
        }

        void updateRow(int row) {
            fireRowsChanged(row, row);
        }

        @Override
        public int getRowCount() {
            return rows.length;
        }

        @Override
        public int getColumnCount() {
            return 2;
        }

        @Override
        public String getColumnName(int col) {
            return col == 0 ? "Ticker" : "Price";
        }

        @Override
        public String getValueAt(int row, int col) {
            return rows[row][col];
        }
    }

    /** The static theme default is JVM-global — never leak it into sibling test classes. */
    @AfterEach
    void clearStaticDefault() {
        Table.setDefaultFlash(null);
    }

    // ─── FADE ladder (neutral base): exact step boundaries at window/3 and 2·window/3 ──

    @Test
    void fade_neutralLadderSteps_exactBoundaries() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(900).decay(TableFlashConfig.Decay.FADE).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4); // settle widths
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "sanity: nothing flashing before the update");
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50"); // stamp at t0=1000
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1), "sanity: stamped");

        // [0, 300): step 1 — bright + BOLD
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "FADE step1 @elapsed=0");
        clock[0] = 1_299L; // elapsed 299 < 300
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "FADE step1 @elapsed=299: boundary not yet crossed");

        // [300, 600): step 2 — bright, BOLD dropped
        clock[0] = 1_300L; // elapsed 300 — EXACT step-2 boundary
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, false, false,
                theme.background(), "FADE step2 @elapsed=300: bright, BOLD dropped");
        clock[0] = 1_599L;
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, false, false,
                theme.background(), "FADE step2 @elapsed=599: still pre-boundary");

        // [600, 1): step 3 — plain fg + BOLD kept (weight is the neutral signal)
        clock[0] = 1_600L; // elapsed 600 — EXACT step-3 boundary
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, theme.foreground(), true, false,
                theme.background(), "FADE step3 @elapsed=600: plain fg + BOLD kept");
        clock[0] = 1_899L; // elapsed 899, still inside the 900 window
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, theme.foreground(), true, false,
                theme.background(), "FADE step3 @elapsed=899: last live instant");

        clock[0] = 1_900L; // elapsed 900 ≥ window
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "settled: the sweep retires the stamp at its window");
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "after the window: fully reverted");
    }

    // ─── FADE ladder (directional base): the color survives every step ──

    @Test
    void fade_directionalLadderSteps_colorSurvivesTheTail() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(900).decay(TableFlashConfig.Decay.FADE).directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));
        draw(table, 20, 5);
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50"); // UP
        model.setCell(1, 1, "95.00");  // DOWN

        // Step 1: directional fg + BOLD
        assertSpanLooks(draw(table, 20, 5), 1, s, e, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "FADE step1 UP");
        assertSpanLooks(draw(table, 20, 5), 2, s, e, AnsiColor.BRIGHT_RED, true, false,
                theme.background(), "FADE step1 DOWN");

        clock[0] = 1_299L;
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 5), 1, s, e, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "FADE step1 UP still");

        // Step 2: directional fg KEPT, BOLD dropped
        clock[0] = 1_300L;
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 5), 1, s, e, AnsiColor.BRIGHT_GREEN, false, false,
                theme.background(), "FADE step2 UP: color kept, BOLD dropped");
        assertSpanLooks(draw(table, 20, 5), 2, s, e, AnsiColor.BRIGHT_RED, false, false,
                theme.background(), "FADE step2 DOWN: color kept, BOLD dropped");

        // Step 3: directional fg STILL kept, BOLD dropped (asymmetric vs neutral's bold-kept tail)
        clock[0] = 1_600L;
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 5), 1, s, e, AnsiColor.BRIGHT_GREEN, false, false,
                theme.background(), "FADE step3 UP: the color is the signal, kept to the tail");
        assertSpanLooks(draw(table, 20, 5), 2, s, e, AnsiColor.BRIGHT_RED, false, false,
                theme.background(), "FADE step3 DOWN: the color is the signal, kept to the tail");
    }

    // ─── AFTERGLOW: exact boundary at 2·window/5; DIM replaces BOLD ──

    @Test
    void afterglow_dimPhaseAtTwoFifths_neutral() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().decay(TableFlashConfig.Decay.AFTERGLOW).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50");

        // [0, 400): phase 1 — bright + BOLD
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "AFTERGLOW phase1 @elapsed=0");
        clock[0] = 1_399L; // elapsed 399 < 400
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "AFTERGLOW phase1 @elapsed=399: boundary not yet crossed");

        // [400, 1): phase 2 — SGR.DIM replaces BOLD, plain fg
        clock[0] = 1_400L; // elapsed 400 — EXACT dim boundary
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, theme.foreground(), false, true,
                theme.background(), "AFTERGLOW phase2 @elapsed=400: DIM replaces BOLD, plain fg");
        clock[0] = 1_999L; // last live instant of the 1000 window
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, theme.foreground(), false, true,
                theme.background(), "AFTERGLOW phase2 @elapsed=999: dim afterglow holds");

        clock[0] = 2_000L;
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "settled at the window");
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "after the window: reverted");
    }

    @Test
    void afterglow_dimPhaseAtTwoFifths_directional() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000()
                .decay(TableFlashConfig.Decay.AFTERGLOW).directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50"); // UP

        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "AFTERGLOW phase1 UP: directional fg + BOLD");
        clock[0] = 1_400L;
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_GREEN, false, true,
                theme.background(), "AFTERGLOW phase2 UP: DIM + directional fg, BOLD gone");
    }

    // ─── HARD == today (byte-for-byte; TableUpdateHighlightTest is the proof) ──

    @Test
    void hardLadder_isTodaysWholeWindowLook() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().decay(TableFlashConfig.Decay.HARD).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50");

        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "HARD @elapsed=0: bright + BOLD");
        clock[0] = 1_700L; // deep into the window: still the ONE un-stepped look
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "HARD @elapsed=700: one un-stepped flash, no decay");
        clock[0] = 1_999L; // last live instant
        table.sweepExpiryForTesting();
        assertSpanLooks(draw(table, 20, 4), 1, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "HARD @elapsed=999: the whole window is one step");

        clock[0] = 2_000L;
        table.sweepExpiryForTesting();
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "HARD reverts exactly like today");
    }

    // ─── Directional base colors: ONLY under directionAware ──

    @Test
    void directionalBase_colors_onlyUnderDirectionAware() {
        // directionAware(true), no style tiers, built-in HARD: UP → BRIGHT_GREEN,
        // DOWN → BRIGHT_RED, NONE → neutral bright+bold.
        var model = new LazyRowModel(new String[][]{
                {"AAPL", "100.00"}, {"MSFT", "200.00"}, {"GOOG", "300.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));
        draw(table, 20, 6);
        var theme = ThemeManager.active();
        int s = spanStart(table, 1);
        int e = spanEnd(table, 1);

        model.setCell(0, 1, "104.50"); // 100.00 -> 104.50: UP
        model.setCell(1, 1, "95.00");  // 200.00 -> 95.00: DOWN
        model.setCell(2, 1, "N/A");    // 300.00 -> N/A: unparseable → NONE

        assertSpanLooks(draw(table, 20, 6), 1, s, e, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "UP renders the directional base");
        assertSpanLooks(draw(table, 20, 6), 2, s, e, AnsiColor.BRIGHT_RED, true, false,
                theme.background(), "DOWN renders the directional base");
        assertSpanLooks(draw(table, 20, 6), 3, s, e, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "NONE renders the neutral base");

        // directionAware(false): numeric changes still stamp but carry NONE → neutral base.
        var model2 = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table2 = new Table(model2);
        table2.setUpdateHighlight(window1000().build());
        table2.setClockForTesting(() -> clock[0]);
        table2.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table2, 20, 4);
        int s2 = spanStart(table2, 1);
        int e2 = spanEnd(table2, 1);

        model2.setCell(0, 1, "104.50");
        assertSame(TableFlashConfig.Direction.NONE,
                table2.updateDirectionForTesting(0, 1), "no capture without directionAware");
        assertSpanLooks(draw(table2, 20, 4), 1, s2, e2, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "directionAware off: neutral base even on a numeric change");
    }

    // ─── Scope.ROW: one stamped cell lights the whole row ──

    @Test
    void scopeRow_oneStampedCellLightsTheWholeRow() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true)
                .scope(TableFlashConfig.Scope.ROW).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));
        draw(table, 20, 5);
        var theme = ThemeManager.active();
        int w0 = table.getColumnWidth(0);
        int w1 = table.getColumnWidth(1);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 1, "104.50"); // ONE stamped cell (col 1 of row 0), UP
        var buf = draw(table, 20, 5);

        // Every cell of row 0 (y=1) — text AND padding, both columns — takes the
        // stamped cell's flash, direction base included.
        assertSpanLooks(buf, 1, 0, w0, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "ROW scope: the unstamped ticker column lights too");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "ROW scope: the stamped column lights");
        // Separators KEEP the row style (never flash).
        assertSpanLooks(buf, 1, w0, w0 + 1, theme.foreground(), false, false,
                theme.background(), "ROW scope: the separator keeps the row style");
        // The header NEVER flashes — it keeps its own theme style (the header
        // is BOLD by design, so the law is "no flash look rides on": fg/bg
        // stay header-themed, not the flash's directional green).
        assertSpanLooks(buf, 0, 0, w0 + 1 + w1, theme.headerFg(), true, false,
                theme.headerBg(), "header keeps its own (bold-by-design) style under ROW scope");
        // The untouched row stays plain.
        assertFalse(anyBold(buf, 1, 20), "row 1 was not updated: no flash");
        // No glyph configured: the model text renders verbatim.
        assertTrue(rowText(buf, 0, 20).startsWith("AAPL"), "ticker text verbatim");
    }

    @Test
    void scopeRowOff_isCellScope_card2ShapeUnchanged() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // default CELL scope
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int w0 = table.getColumnWidth(0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 1, "104.50");
        var buf = draw(table, 20, 4);

        assertSpanLooks(buf, 1, 0, w0, theme.foreground(), false, false,
                theme.background(), "CELL scope: the unstamped ticker stays plain");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "CELL scope: only the stamped column flashes");
    }

    // ─── Per-column window: LONGER outlives the global (sweep nuance) ──

    @Test
    void perColumnWindow_longerStaysLive_pastGlobalExpiry() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // global window 1000
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(3_000).build()); // this column lives longer
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "META");   // global window
        model.setCell(0, 1, "104.50"); // column window 3000

        clock[0] = 2_001L; // past the GLOBAL window
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 0), "the global-window stamp expired and swept");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "sweepExpired must NOT retire the longer per-column stamp at the global window");
        assertNotNull(table.updateDirectionForTesting(0, 1),
                "the stamp record survives the global-window sweep WITH its direction");
        var buf = draw(table, 20, 4);
        assertSpanLooks(buf, 1, s0, e0, theme.foreground(), false, false,
                theme.background(), "the global-window column reverted");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "the longer per-column window is still flashing");

        clock[0] = 4_001L; // past the COLUMN window
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "the column stamp retires at ITS OWN window");
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "all settled: nothing flashes");
    }

    // ─── Per-column window: SHORTER expires before the global ──

    @Test
    void perColumnWindow_shorterExpiresBeforeGlobal() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // global window 1000
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(300).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");

        clock[0] = 1_301L; // past the COLUMN window only
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "the shorter column window expired first");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 0),
                "the global-window stamp keeps running");
        var buf = draw(table, 20, 4);
        assertSpanLooks(buf, 1, s1, e1, theme.foreground(), false, false,
                theme.background(), "the short-window column reverted");
        assertSpanLooks(buf, 1, s0, e0, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "the global-window column is still flashing");
    }

    // ─── Per-column decay override: FADE column beside a HARD column ──

    @Test
    void perColumnDecay_besideGlobalHard_rendersDifferentlyAtTheSameInstant() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // global decay HARD, window 1000
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(900).decay(TableFlashConfig.Decay.FADE).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "META");   // HARD (global)
        model.setCell(0, 1, "104.50"); // FADE (column)

        clock[0] = 1_400L; // elapsed 400: HARD column mid-flash; FADE column in step 2
        table.sweepExpiryForTesting();
        var buf = draw(table, 20, 4);
        assertSpanLooks(buf, 1, s0, e0, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "HARD column @elapsed=400: bright + BOLD");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.BRIGHT_WHITE, false, false,
                theme.background(), "FADE column @elapsed=400/900: step 2, BOLD dropped");
    }

    // ─── Per-column tri-state directionAware ──

    @Test
    void perColumnDirectionAware_falseSuppresses_trueActivates() {
        // Part A: global directionAware(true); the column's FALSE suppresses the
        // directional base on THAT column (numeric change still stamps — as NONE).
        var model = new LazyRowModel(new String[][]{{"100.00", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000).directionAware(Boolean.FALSE).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "105.00"); // global awareness: UP
        model.setCell(0, 1, "199.00"); // column FALSE: numeric decrease SUPPRESSED → NONE

        assertSame(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 0),
                "the un-overridden column captures UP");
        assertSame(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "per-column directionAware FALSE suppresses capture at stamp time");
        var buf = draw(table, 20, 4);
        assertSpanLooks(buf, 1, s0, e0, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "the aware column renders the directional base");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "the suppressed column renders the neutral base");

        // Part B: global directionAware(false); the column's TRUE activates capture
        // AND the directional base on that column.
        var model2 = new LazyRowModel(new String[][]{{"50.00", "75.00"}});
        var table2 = new Table(model2);
        table2.setUpdateHighlight(window1000().build()); // global awareness off
        table2.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000).directionAware(Boolean.TRUE).build());
        table2.setClockForTesting(() -> clock[0]);
        table2.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table2, 20, 4);
        int s1b = spanStart(table2, 1);
        int e1b = spanEnd(table2, 1);

        model2.setCell(0, 1, "80.00"); // column TRUE: 75.00 -> 80.00 = UP
        assertSame(TableFlashConfig.Direction.UP, table2.updateDirectionForTesting(0, 1),
                "per-column TRUE captures the direction even though the global is off");
        assertSpanLooks(draw(table2, 20, 4), 1, s1b, e1b, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "the per-column-aware column renders the directional base");
    }

    // ─── Per-column onlyIfChanged ──

    @Test
    void perColumnOnlyIfChanged_columnPolicyGovernsStamping() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build()); // global change-only
        table.setColumnFlash(0, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000).onlyIfChanged(false).build()); // column: stamp-always
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));

        model.setCell(0, 0, "GOOG");   // genuine change: stamps
        model.setCell(1, 1, "204.50"); // genuine change: stamps
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 0), "sanity: col0 stamped");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(1, 1), "sanity: col1 stamped");

        clock[0] = 2_100L; // both expired
        table.sweepExpiryForTesting();
        model.setCell(0, 0, "GOOG"); // SAME text, onlyIfChanged(false) column → STAMPS
        assertEquals(Long.valueOf(2_100L), table.updateStampForTesting(0, 0),
                "a same-text update to a onlyIfChanged=false column stamps (column beats global true)");
        model.setCell(1, 1, "204.50"); // SAME text, un-overridden column → global true BLOCKS
        assertNull(table.updateStampForTesting(1, 1),
                "the global change-only policy still governs the un-overridden column");
    }

    // ─── Per-column minGapMillis ──

    @Test
    void perColumnMinGap_columnGapGovernsStamping() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(new TableFlashConfig.Builder().windowMillis(1_500).build()); // global gap 0
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_500).minGapMillis(2_000).build()); // column rate limit
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 0), "sanity");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1), "sanity");

        clock[0] = 2_600L; // both expired (1600ms elapsed)
        table.sweepExpiryForTesting();
        model.setCell(0, 0, "GOOG"); // global gap 0 → stamps fresh
        assertEquals(Long.valueOf(2_600L), table.updateStampForTesting(0, 0),
                "the un-overridden column is not rate-limited");
        model.setCell(0, 1, "104.60"); // 2600-1000 = 1600 < gap 2000 → blocked
        assertNull(table.updateStampForTesting(0, 1),
                "the column's own gap blocks the fresh stamp (global gap 0 would have stamped)");

        clock[0] = 3_100L; // 2100ms ≥ gap 2000
        model.setCell(0, 1, "104.70");
        assertEquals(Long.valueOf(3_100L), table.updateStampForTesting(0, 1),
                "past the column gap the cell stamps again");
    }

    // ─── Per-column forcedStyle ──

    @Test
    void perColumnForcedStyle_isTheWholeColumnLook() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // built-in look, no tiers
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");

        var buf = draw(table, 20, 4);
        // The column forced style is the WHOLE look — the built-in ladder never rides on top.
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.DEFAULT, false, false, AnsiColor.RED,
                "per-column forced style: exactly RED bg, no BOLD, no brightened fg");
        assertSpanLooks(buf, 1, s0, e0, AnsiColor.BRIGHT_WHITE, true, false,
                theme.background(), "the un-overridden column keeps the built-in look");
    }

    @Test
    void perColumnForcedStyle_beatsGlobalForced_losesToResolver() {
        // (a) column forced style beats the GLOBAL forced style;
        // (b) both lose to a non-null global resolver result.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000()
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .resolver((row, col, direction, base, phaseFraction) ->
                        new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_CYAN))
                .build());
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_YELLOW))
                .build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        int s0 = spanStart(table, 0);
        int e0 = spanEnd(table, 0);
        int s1 = spanStart(table, 1);
        int e1 = spanEnd(table, 1);

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");

        var buf = draw(table, 20, 4);
        assertSpanLooks(buf, 1, s0, e0, AnsiColor.DEFAULT, false, false, AnsiColor.BRIGHT_CYAN,
                "resolver is the top tier for every stamped cell");
        assertSpanLooks(buf, 1, s1, e1, AnsiColor.DEFAULT, false, false, AnsiColor.BRIGHT_CYAN,
                "the per-column forced style loses to the global resolver");
        // Nothing of the forced tiers shows while the resolver answers.
        for (int x = s0; x < e1; x++) {
            assertNotEquals(AnsiColor.RED, buf.getCell(x, 1).bg(), "no RED at x=" + x);
            assertNotEquals(AnsiColor.BRIGHT_YELLOW, buf.getCell(x, 1).bg(), "no YELLOW at x=" + x);
        }

        // Declining resolver: the per-column forced style shows through on its column.
        var model2 = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table2 = new Table(model2);
        table2.setUpdateHighlight(window1000()
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .resolver((row, col, direction, base, phaseFraction) -> null)
                .build());
        table2.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_YELLOW))
                .build());
        table2.setClockForTesting(() -> clock[0]);
        table2.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table2, 20, 4);
        int s0b = spanStart(table2, 0);
        int e0b = spanEnd(table2, 0);
        int s1b = spanStart(table2, 1);
        int e1b = spanEnd(table2, 1);

        model2.setCell(0, 0, "META");
        model2.setCell(0, 1, "104.50");

        var buf2 = draw(table2, 20, 4);
        assertSpanLooks(buf2, 1, s0b, e0b, AnsiColor.DEFAULT, false, false, AnsiColor.RED,
                "declining resolver: the global forced style takes col0");
        assertSpanLooks(buf2, 1, s1b, e1b, AnsiColor.DEFAULT, false, false, AnsiColor.BRIGHT_YELLOW,
                "declining resolver: the COLUMN forced style takes col1 (column beats global forced)");
    }

    // ─── Resolver phaseFraction: real, monotone, per-cell window ──

    @Test
    void resolverPhaseFraction_monotone_perCellWindow() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        Map<Integer, List<Double>> phases = new HashMap<>();
        table.setUpdateHighlight(window1000()
                .resolver((row, col, direction, base, phaseFraction) -> {
                    phases.computeIfAbsent(col, k -> new ArrayList<>()).add(phaseFraction);
                    return new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_CYAN);
                })
                .build());
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(2_000).build()); // this column's phase runs on ITS window
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");
        draw(table, 20, 4); // draw at t0: phase 0.0 for both columns
        clock[0] = 1_300L;
        table.sweepExpiryForTesting();
        draw(table, 20, 4);
        clock[0] = 1_600L;
        table.sweepExpiryForTesting();
        draw(table, 20, 4);

        // col0 rides the global 1000 window: 0.0 → 0.3 → 0.6.
        // col1 rides its own 2000 window: 0.0 → 0.15 → 0.3.
        double[][] expected = {{0.0, 0.3, 0.6}, {0.0, 0.15, 0.3}};
        for (int c = 0; c < 2; c++) {
            List<Double> seen = phases.get(c);
            assertNotNull(seen, "the resolver styled column " + c);
            assertEquals(expected[c].length, seen.size(),
                    "one phase per draw on column " + c + ": " + seen);
            for (int i = 0; i < expected[c].length; i++) {
                assertEquals(expected[c][i], seen.get(i), 1e-9,
                        "phaseFraction = elapsed/OWN-window (column " + c + ", draw " + i + ")");
            }
            for (int i = 1; i < seen.size(); i++) {
                assertTrue(seen.get(i) > seen.get(i - 1),
                        "phaseFraction advances monotonically with the clock on column " + c);
            }
        }
    }

    // ─── Glyphs under ROW scope: global flag, stamped column only ──

    @Test
    void glyphsUnderRowScope_stayOnTheStampedColumn() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setColumnMinWidth(1, 12); // room for "▲ 104.50"
        table.setUpdateHighlight(window1000().directionAware(true).directionGlyphs(true)
                .scope(TableFlashConfig.Scope.ROW).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));
        draw(table, 20, 4);
        var theme = ThemeManager.active();
        int w0 = table.getColumnWidth(0);
        int s1 = spanStart(table, 1);

        model.setCell(0, 1, "104.50"); // UP
        var buf = draw(table, 20, 4);

        // Glyph prefix on the stamped column's displayed text.
        String row = rowText(buf, 0, 20);
        assertTrue(row.contains("▲ 104.50"), "the stamped column carries glyph + ' ' + text");
        assertTrue(row.startsWith("AAPL"), "unstamped columns keep their text verbatim");
        assertTrue(row.indexOf('▲') >= s1, "the glyph sits inside the stamped column's span");
        int upCount = 0;
        for (char ch : row.toCharArray()) {
            if (ch == '▲') {
                upCount++;
            }
        }
        assertEquals(1, upCount, "exactly one glyph — the stamped column only");

        // The whole row still lights, with the stamped cell's direction base.
        assertSpanLooks(buf, 1, 0, w0, AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "ROW scope: the row takes the stamped cell's direction base");
        assertSpanLooks(buf, 1, s1, spanEnd(table, 1), AnsiColor.BRIGHT_GREEN, true, false,
                theme.background(), "ROW scope: the stamped column flashes with its glyph");
        // Separators keep the row style; the header keeps its own (bold-by-design)
        // style and never carries a glyph.
        assertSpanLooks(buf, 1, w0, w0 + 1, theme.foreground(), false, false,
                theme.background(), "separator keeps the row style");
        for (int x = 0; x < 20; x++) {
            assertNotEquals('▲', buf.getCell(x, 0).character().charAt(0),
                    "no header glyph at x=" + x);
            assertEquals(theme.headerFg(), buf.getCell(x, 0).fg(),
                    "header keeps its own style (no flash look) at x=" + x);
        }
    }

    // ─── Timer retirement with per-column windows ──

    @Test
    void expiryTimer_retiresOnlyWhenEveryStampIsSettled_underItsOwnWindow() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // global 1000
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(3_000).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 0, "META");
        model.setCell(0, 1, "104.50");
        assertTrue(table.expiryTimerRunningForTesting(), "a pending stamp arms the timer");

        clock[0] = 2_001L; // global stamp expired; column stamp live for 2s more
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 0));
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));
        assertTrue(table.expiryTimerRunningForTesting(),
                "a live per-column stamp keeps the timer armed after the global one settled");

        clock[0] = 4_001L;
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1));
        assertFalse(table.expiryTimerRunningForTesting(),
                "every stamp settled under its OWN window: the timer retires");
    }
}
