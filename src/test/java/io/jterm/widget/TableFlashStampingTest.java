package io.jterm.widget;

import io.jterm.graphics.TextGraphics;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.style.ThemeManager;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.widget.model.AbstractTableModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Flash stamp-intelligence law tests — Card 2 of the sprint plan
 * docs/plans/2026-12-11-table-flash-customization.md (Joe's 12/11 brainstorm:
 * only-if-changed, rate limit, direction, glyphs).
 *
 * <p>A stamp is now a record (creationMillis, Direction): the direction is
 * decided at stamp time and stored. A SECOND map keeps the cell's previous
 * stamp creation AFTER expiry (the min-gap law holds against expired stamps).
 * A text mirror tracks the last-seen model text per cell — the onlyIfChanged
 * baseline and the direction's old side — updated for EVERY event cell
 * regardless of the stamp decision so it never drifts.
 *
 * <ul>
 *   <li>onlyIfChanged (opt-in): text identical to the mirror stamps nothing —
 *       but the mirror keeps tracking, so a later genuine change still stamps.</li>
 *   <li>minGapMillis: a fresh stamp inside the gap of the cell's PREVIOUS
 *       stamp creation is blocked — no stamp, no window move, no direction
 *       change; the gap holds against EXPIRED previous stamps too.</li>
 *   <li>Direction: numeric compare of mirror-vs-model text after stripping
 *       '$', ',' and whitespace; both parse → UP/DOWN/=; any unparseable side
 *       → NONE. An active-window re-emit keeps the original anchor AND
 *       direction (first-stamp-wins, aa9f5c9 — no flip).</li>
 *   <li>Glyphs: directionAware + directionGlyphs prefix the flashed cell's
 *       DISPLAYED text (glyph + ' ' + model text) at draw time only —
 *       defaults ▲/▼, off by default, none on NONE, stamped column only;
 *       the stamp and mirror contents never change.</li>
 *   <li>Stamps + directions move with row adds/removes (d8c2f9b mapping);
 *       the mirror remaps with the same mapping; a removed row's record dies
 *       and its successor slot inherits nothing.</li>
 *   <li>CARD 3 AMENDMENTS (sanctioned by the plan verifier notes — the pins
 *       below were CARD-2-SCOPED and were replaced when card 3 landed): the
 *       per-column ColumnFlash resolution goes LIVE (window/decay/
 *       directionAware/onlyIfChanged/minGap/forcedStyle — column value when
 *       set, else global), replacing the original "overrides inert" pin; and
 *       the built-in flash becomes the DIRECTIONAL base under directionAware
 *       (BRIGHT_GREEN/BRIGHT_RED fg + BOLD, bg kept), replacing the original
 *       neutral-for-both pin (its own title said "colors are Card 3"). All
 *       other laws unchanged.</li>
 * </ul>
 *
 * <p>Harness identical to {@link TableUpdateHighlightTest} (scan-based
 * assertions; data row i paints at y = i + 1, header skipped; LazyRowModel).
 * The static theme default is process-wide — every test class clears it in
 * {@code @AfterEach} (Card 1 ratification 5). No sleeps: the injectable clock
 * seam drives all timing.
 */
class TableFlashStampingTest {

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

    /** First x in data row {@code modelRow} whose glyph is a digit — inside the price cell's span. */
    private static int digitX(ScreenBuffer buf, int modelRow, int cols) {
        int y = modelRow + 1;
        for (int x = 0; x < cols; x++) {
            if (Character.isDigit(buf.getCell(x, y).character().charAt(0))) {
                return x;
            }
        }
        throw new AssertionError("no digit glyph in data row " + modelRow);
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

    /** Config builder pre-set to the card's standard 1000ms flash window. */
    private static TableFlashConfig.Builder window1000() {
        return new TableFlashConfig.Builder().windowMillis(1_000);
    }

    /**
     * Two-col model that emits its own events (copied from
     * TableUpdateHighlightTest; + row insert/remove/structure helpers for the
     * remap laws): {@link #setCell} fires a column-scoped CELLS_CHANGED (the
     * genuine change shape), {@link #updateRow} fires the lazy row-level
     * ROWS_CHANGED re-emit (column = -1, the common quote-model shape).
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

        void insertRow(int at, String... cells) {
            String[][] next = new String[rows.length + 1][];
            System.arraycopy(rows, 0, next, 0, at);
            next[at] = cells;
            System.arraycopy(rows, at, next, at + 1, rows.length - at);
            rows = next;
            fireRowsAdded(at, at);
        }

        void removeRow(int at) {
            String[][] next = new String[rows.length - 1][];
            System.arraycopy(rows, 0, next, 0, at);
            System.arraycopy(rows, at + 1, next, at, rows.length - at - 1);
            rows = next;
            fireRowsRemoved(at, at);
        }

        /** Wholesale content swap firing a STRUCTURE_CHANGED (not index-mappable). */
        void structureReset(String[][] newRows) {
            this.rows = newRows;
            fireStructureChanged();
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

    // ─── Law 1: onlyIfChanged — same-text re-emits stamp nothing; mirror never drifts ──

    @Test
    void onlyIfChanged_sameTextReEmit_stampsNothing_mirrorNeverDrifts() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // genuine change: stamps
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "sanity: a genuine text change stamps");

        clock[0] = 1_300L;
        model.setCell(0, 1, "104.50"); // same text re-emitted while active
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "same-text re-emit never restarts the active flash");

        clock[0] = 2_100L;
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "sanity: the sweep retires the expired stamp");

        clock[0] = 2_500L;
        model.setCell(0, 1, "104.50"); // SAME text after expiry — onlyIfChanged must skip the fresh stamp
        assertNull(table.updateStampForTesting(0, 1),
                "onlyIfChanged: identical text stamps nothing even for a cell OUTSIDE its window");

        clock[0] = 2_600L;
        model.setCell(0, 1, "105.75"); // a genuine change still stamps (the mirror never drifted)
        assertEquals(Long.valueOf(2_600L), table.updateStampForTesting(0, 1),
                "the mirror kept tracking blocked events: a later genuine change stamps");
    }

    @Test
    void onlyIfChanged_lazyRowReEmit_leavesUnstampedSiblingsQuiet() {
        // (Law 2) The quote-model shape: a lazy ROWS_CHANGED covers the whole
        // row on every emit. With onlyIfChanged, cells whose text did not
        // change — including UNSTAMPED siblings that never earned a flash —
        // must stay quiet.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));

        model.setCell(0, 1, "104.50"); // genuine change: price stamps, ticker untouched
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1), "sanity: the price stamps");
        assertNull(table.updateStampForTesting(0, 0), "sanity: the ticker sibling was not touched");

        clock[0] = 1_333L;
        model.updateRow(0); // lazy row-level re-emit, unchanged text
        assertNull(table.updateStampForTesting(0, 0),
                "the unstamped sibling (never-flashing ticker) stays quiet on a lazy re-emit");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "the active price stamp keeps its original anchor");

        var buf = draw(table, 20, 5);
        var flashed = flashedCells(buf, 0, 20);
        assertTrue(flashed.stream().anyMatch(xy -> xy[0] == digitX(buf, 0, 20)),
                "the genuinely-changed price still flashes");
        assertTrue(flashed.stream().noneMatch(xy -> xy[0] == 0),
                "the unchanged sibling renders plain — no phantom flash");

        clock[0] = 1_500L;
        model.setCell(0, 0, "META"); // a genuine sibling change still stamps
        assertEquals(Long.valueOf(1_500L), table.updateStampForTesting(0, 0),
                "a later genuine sibling change stamps (mirror never drifted)");
    }

    // ─── Law 3: default onlyIfChanged=false stamps same-text re-emits (legacy parity) ──

    @Test
    void defaultPolicy_stampsSameTextReEmit_legacyParity() {
        // Same shape as the onlyIfChanged law above, under the LEGACY opt-in:
        // every emitted event stamps (mirror never consulted). The expired
        // same-text re-emit is the discriminating case: it stamps here where
        // onlyIfChanged kept null.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));

        clock[0] = 1_300L;
        model.setCell(0, 1, "104.50"); // same text, still active: first-stamp-wins keeps the anchor
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "legacy parity: the active-window anchor never restarts");

        clock[0] = 2_100L;
        table.sweepExpiryForTesting();
        clock[0] = 2_500L;
        model.setCell(0, 1, "104.50"); // same text after expiry — legacy policy STAMPS
        assertEquals(Long.valueOf(2_500L), table.updateStampForTesting(0, 1),
                "legacy parity: default (onlyIfChanged=false) stamps the same-text re-emit");
        assertTrue(anyBold(draw(table, 20, 4), 0, 20), "and it flashes");
    }

    // ─── Laws 4-5: minGapMillis rate limit — blocked attempts never move the window ──

    @Test
    void minGap_blockedAttempt_leavesOriginalAnchorIntact() {
        // A blocked attempt (inside the gap of the previous creation) must
        // neither restart nor re-anchor the cell: the original anchor stays.
        // gap (1500) > window (1000) so the gap COULD bite before the window
        // does; the first-stamp-wins interplay (aa9f5c9) keeps an ACTIVE
        // window on its original anchor while the gap holds the line.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().minGapMillis(1_500).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // stamp: creation 1000, gap history 1000
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));

        clock[0] = 1_300L;
        model.setCell(0, 1, "104.60"); // 300ms after the previous creation < gap 1500
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "the gap-eligible attempt leaves the original anchor intact (no restart, no re-anchor)");

        clock[0] = 2_600L; // 1600ms >= gap (and >= window): the anchor is free
        table.sweepExpiryForTesting();
        model.setCell(0, 1, "104.70");
        assertEquals(Long.valueOf(2_600L), table.updateStampForTesting(0, 1),
                "past the gap the stamp anchors fresh");
        assertTrue(anyBold(draw(table, 20, 4), 0, 20), "the fresh stamp flashes");
    }

    @Test
    void minGap_holdsAgainstExpiredPreviousStamps() {
        // The gap history OUTLIVES expiry: even with the stamp swept away, a
        // re-change inside the gap is blocked against the EXPIRED previous
        // creation.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().minGapMillis(1_500).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // stamp at 1000
        clock[0] = 2_100L;
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "sanity: expired stamp swept away");

        clock[0] = 2_200L; // 1200ms after the PREVIOUS creation < gap 1500
        model.setCell(0, 1, "104.60");
        assertNull(table.updateStampForTesting(0, 1),
                "the gap holds against the EXPIRED previous stamp: no fresh stamp");
        assertFalse(anyBold(draw(table, 20, 4), 0, 20), "nothing flashes while rate-limited");

        clock[0] = 2_600L; // 1600ms >= gap
        model.setCell(0, 1, "104.70");
        assertEquals(Long.valueOf(2_600L), table.updateStampForTesting(0, 1),
                "past the gap the cell stamps again");
    }

    // ─── Law 6: direction decided at stamp time — numeric parse laws ──

    @Test
    void direction_decidedAtStampTime_numericParsingLaws() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        // Each step: 1110ms after the previous stamp — past the 1000ms window, so
        // every attempt is a FRESH stamp that re-evaluates direction from the
        // mirror's old text vs the model's new text.
        model.setCell(0, 1, "104.50");   // 100.00 -> 104.50
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1),
                "numeric increase = UP");

        clock[0] = 2_110L;
        model.setCell(0, 1, "99.00");    // 104.50 -> 99.00
        assertEquals(TableFlashConfig.Direction.DOWN, table.updateDirectionForTesting(0, 1),
                "numeric decrease = DOWN");

        clock[0] = 3_220L;
        model.setCell(0, 1, "99.00");    // 99.00 -> 99.00
        assertEquals(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "numerically equal = NONE");

        clock[0] = 4_330L;
        model.setCell(0, 1, "$1,234.56"); // 99.00 -> 1234.56 (junk stripped)
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1),
                "'$', ',' and whitespace junk is stripped before the compare");

        clock[0] = 5_440L;
        model.setCell(0, 1, "  $1,234.56  "); // same numeric value, padded junk
        assertEquals(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "equality survives the junk stripping");

        clock[0] = 6_550L;
        model.setCell(0, 1, "abc");      // new side unparseable
        assertEquals(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "non-numeric new text = NONE");

        clock[0] = 7_660L;
        model.setCell(0, 1, "5");        // old side ("abc") unparseable
        assertEquals(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "either side failing to parse = NONE");

        clock[0] = 8_770L;
        model.setCell(0, 1, "N/A");      // both sides unparseable
        assertEquals(TableFlashConfig.Direction.NONE, table.updateDirectionForTesting(0, 1),
                "both sides non-numeric = NONE");
    }

    // ─── Law 7: active putIfAbsent miss keeps anchor AND direction; mirror tracks blocked text ──

    @Test
    void activeReEmit_keepsAnchorAndDirection_mirrorTracksBlockedText() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // stamp UP at 1000
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1));

        clock[0] = 1_200L;
        model.setCell(0, 1, "90.00"); // a DOWN-ish re-emit lands inside the ACTIVE window
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "first-stamp-wins: the active anchor never restarts");
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1),
                "and the ORIGINAL direction never flips on an active-window miss");

        clock[0] = 2_100L; // expired: a fresh stamp re-evaluates direction
        model.setCell(0, 1, "95.00"); // 90.00 -> 95.00 = UP
        assertEquals(Long.valueOf(2_100L), table.updateStampForTesting(0, 1),
                "expired re-change anchors fresh");
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1),
                "the blocked attempt's text was mirrored (old = 90.00, not 104.50): "
                        + "a drifted mirror would have computed DOWN here");
    }

    // ─── Law 8: the dial receives the STORED direction ──

    @Test
    void resolver_receivesTheStoredDirection() {
        var seen = new TableFlashConfig.Direction[]{null};
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000()
                .directionAware(true)
                .resolver((row, col, direction, base, phaseFraction) -> {
                    seen[0] = direction;
                    return new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_CYAN);
                })
                .build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        draw(table, 20, 4);
        assertSame(TableFlashConfig.Direction.UP, seen[0], "the dial receives the stored UP");

        clock[0] = 1_200L;
        model.setCell(0, 1, "90.00"); // active-window miss: anchor+direction keep
        draw(table, 20, 4);
        assertSame(TableFlashConfig.Direction.UP, seen[0],
                "the dial still sees the STORED direction, not a re-evaluated one");

        clock[0] = 2_100L;
        model.setCell(0, 1, "80.00"); // fresh stamp after expiry: direction re-evaluates
        draw(table, 20, 4);
        assertSame(TableFlashConfig.Direction.DOWN, seen[0], "the dial receives the fresh DOWN");

        clock[0] = 3_200L;
        model.setCell(0, 1, "xyz"); // non-numeric change
        draw(table, 20, 4);
        assertSame(TableFlashConfig.Direction.NONE, seen[0], "the dial receives NONE");
    }

    // ─── Law 9: glyphs prefix the flashed cell's displayed text at draw time ──

    @Test
    void glyphs_offByDefault() {
        // directionGlyphs is opt-in: even a direction-aware config draws no
        // glyph until it asks for one (legacy parity of the untouched look).
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        var buf = draw(table, 20, 4);
        String row = rowText(buf, 0, 20);
        assertTrue(row.contains("104.50"), "the model text renders unchanged");
        assertFalse(row.contains("▲") || row.contains("▼"),
                "no glyph without directionGlyphs(true)");
        assertTrue(anyBold(buf, 0, 20), "the stamped cell still flashes");
    }

    @Test
    void glyphs_prefixUpAndDownWithDefaults() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setColumnMinWidth(1, 12); // room for "▲ 104.50" beyond the natural column width
        table.setUpdateHighlight(window1000().directionAware(true).directionGlyphs(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // UP
        model.setCell(1, 1, "99.00");  // DOWN
        var buf = draw(table, 20, 4);
        assertTrue(rowText(buf, 0, 20).contains("▲ 104.50"), "up glyph + space + model text");
        assertTrue(rowText(buf, 1, 20).contains("▼ 99.00"), "down glyph + space + model text");
        assertTrue(anyBold(buf, 0, 20) && anyBold(buf, 1, 20), "both cells still flash");
    }

    @Test
    void glyphs_noneDirectionDrawsNoGlyph_butCellStillFlashes() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).directionGlyphs(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "N/A"); // non-numeric change: direction NONE
        var buf = draw(table, 20, 4);
        String row = rowText(buf, 0, 20);
        assertTrue(row.contains("N/A"), "the text renders plain");
        assertFalse(row.contains("▲") || row.contains("▼"),
                "NONE draws no glyph");
        assertTrue(anyBold(buf, 0, 20), "a NONE-direction stamp is still a stamp: the cell flashes");
    }

    @Test
    void glyphs_stampedColumnOnly() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setColumnMinWidth(1, 12);
        table.setUpdateHighlight(window1000().directionAware(true).directionGlyphs(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));

        model.setCell(0, 1, "104.50"); // only (0,1) is stamped
        var buf = draw(table, 20, 5);
        String stampedRow = rowText(buf, 0, 20);
        int glyphX = stampedRow.indexOf('▲');
        assertTrue(glyphX >= table.getColumnWidth(0) + 1,
                "the glyph sits in the stamped price column (past the ticker span + separator)");
        assertTrue(stampedRow.startsWith("AAPL"), "the unstamped ticker column keeps its text verbatim");
        String quietRow = rowText(buf, 1, 20);
        assertFalse(quietRow.contains("▲") || quietRow.contains("▼"),
                "nothing stamped, nothing glyphed");
    }

    @Test
    void glyphs_customGlyphsDelivered() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setColumnMinWidth(1, 12);
        table.setUpdateHighlight(window1000()
                .directionAware(true)
                .directionGlyphs(true)
                .upGlyph("↑")
                .downGlyph("↓")
                .build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        var buf = draw(table, 20, 4);
        assertTrue(rowText(buf, 0, 20).contains("↑ 104.50"), "the configured up glyph is used");
    }

    @Test
    void glyphs_rightAligned_keepsPaddingWhole() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setColumnMinWidth(1, 12);
        table.setColumnAlignment(1, Table.Alignment.RIGHT);
        table.setUpdateHighlight(window1000().directionAware(true).directionGlyphs(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        var buf = draw(table, 20, 4);
        int start = table.getColumnWidth(0) + 1; // ticker span + one "│" separator
        int width = table.getColumnWidth(1);
        var span = new StringBuilder();
        for (int x = start; x < start + width; x++) {
            span.append(buf.getCell(x, 1).character());
        }
        assertEquals("    ▲ 104.50", span.toString(),
                "RIGHT-aligned: the glyph prefixes the text and the padded cell keeps its padding whole");
    }

    // ─── Law 10: stamps + directions move with row adds/removes; the mirror remaps too ──

    @Test
    void remap_insertSlidesStampsDirectionAndMirror() {
        var model = new LazyRowModel(new String[][]{
                {"AAPL", "100.00"}, {"MSFT", "200.00"}, {"GOOG", "300.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).onlyIfChanged(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        model.setCell(1, 1, "204.50"); // MSFT stamps UP at row 1
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(1, 1));

        model.insertRow(0, "NEW", "50.00"); // a row lands above: the stamp slides WITH its content
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(2, 1),
                "the anchor slid down with the row");
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(2, 1),
                "the direction slid with it");
        assertNull(table.updateStampForTesting(1, 0), "the inserted row carries no stamp");
        assertNull(table.updateStampForTesting(1, 1), "the inserted row carries no stamp");

        clock[0] = 1_333L;
        model.updateRow(2); // lazy re-emit over the SLID row, unchanged text
        assertNull(table.updateStampForTesting(2, 0),
                "the slid sibling's mirror slid too: its unchanged text stamps nothing");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(2, 1),
                "the slid stamp keeps its anchor");

        clock[0] = 2_200L;
        model.setCell(2, 1, "210.00"); // genuine change on the slid row, well past the slid window
        assertEquals(Long.valueOf(2_200L), table.updateStampForTesting(2, 1),
                "the slid cell re-stamps fresh past its (slid) window");
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(2, 1),
                "direction computed against the SLID mirror (204.50 -> 210.00): "
                        + "a mirror left behind at row 1 would have parsed nothing");

        model.insertRow(3, "TAIL", "1.00"); // an insert BELOW leaves the stamp unmoved
        assertEquals(Long.valueOf(2_200L), table.updateStampForTesting(2, 1),
                "an insert below the stamped row changes nothing");
    }

    @Test
    void remap_removalSlidesKillsAndNeverInherits_directionsIncluded() {
        var model = new LazyRowModel(new String[][]{
                {"AAPL", "100.00"}, {"MSFT", "200.00"}, {"GOOG", "300.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        model.setCell(1, 1, "204.50"); // MSFT stamps UP at row 1
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(1, 1));

        model.removeRow(2); // GOOG below is deleted: MSFT keeps its index + direction
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(1, 1));
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(1, 1),
                "a removal below changes nothing");

        model.removeRow(0); // AAPL above is deleted: MSFT slides UP with its flash
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "the anchor slid up with the content");
        assertEquals(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1),
                "the direction slid up with the content");

        model.removeRow(0); // the flashed MSFT row itself is deleted: its record dies
        assertNull(table.updateStampForTesting(0, 1),
                "a removed row's stamp dies with its content");
        assertNull(table.updateDirectionForTesting(0, 1),
                "the successor slot (GOOG) inherits nothing");
        assertFalse(anyBold(draw(table, 20, 6), 0, 20), "no phantom flash on the successor row");
        assertFalse(table.expiryTimerRunningForTesting(), "nothing left pending: the timer retires");
    }

    // ─── Law 11: the mirror dies on STRUCTURE_CHANGED / setModel / flash-off ──

    @Test
    void mirror_diesOnStructureChanged_reseedsFromModel() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // mirror now: 104.50
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));

        model.structureReset(new String[][]{{"AAPL", "200.00"}});
        assertNull(table.updateStampForTesting(0, 1),
                "STRUCTURE_CHANGED drops stamps whole (d8c2f9b law)");

        clock[0] = 1_100L;
        model.setCell(0, 1, "200.00"); // same as the model's CURRENT text
        assertNull(table.updateStampForTesting(0, 1),
                "the mirror died with the structure change: the reseeded baseline is the "
                        + "model as it stands, so this emit stamps nothing "
                        + "(a surviving '104.50' baseline would have stamped)");

        clock[0] = 1_200L;
        model.setCell(0, 1, "210.00");
        assertEquals(Long.valueOf(1_200L), table.updateStampForTesting(0, 1),
                "a genuine change after the reseed stamps");
    }

    @Test
    void mirror_diesOnSetModel_reseedsFromModel() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // mirror: 104.50
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));

        var model2 = new LazyRowModel(new String[][]{{"AAPL", "200.00"}});
        table.setModel(model2); // a new model is a new content universe

        clock[0] = 2_100L; // the model-1-era stamp (1000) has EXPIRED by now
        table.sweepExpiryForTesting(); // deterministic settle of the expired carry-over stamp
        assertNull(table.updateStampForTesting(0, 1), "sanity: the expired carry-over stamp swept");

        clock[0] = 2_200L;
        model2.setCell(0, 1, "200.00"); // same as the new model's current text
        assertNull(table.updateStampForTesting(0, 1),
                "the mirror died on setModel: the reseeded baseline ('200.00') matches the "
                        + "re-emitted text, so this emit stamps nothing "
                        + "(a surviving pre-swap '104.50' baseline would have stamped)");

        clock[0] = 2_300L;
        model2.setCell(0, 1, "210.00");
        assertEquals(Long.valueOf(2_300L), table.updateStampForTesting(0, 1),
                "a genuine change on the new model stamps");
    }

    @Test
    void mirror_diesOnFlashOff_reseedsOnReinstall() {
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        var cfg = window1000().onlyIfChanged(true).build();
        table.setUpdateHighlight(cfg);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50"); // mirror: 104.50
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1));

        table.setUpdateHighlight(null); // flash off (no static default in play)
        assertNull(table.updateStampForTesting(0, 1), "off drops the stamps");

        clock[0] = 1_050L;
        model.setCell(0, 1, "200.00"); // emitted while OFF
        assertNull(table.updateStampForTesting(0, 1), "an off table stamps nothing");

        clock[0] = 1_100L;
        table.setUpdateHighlight(window1000().onlyIfChanged(true).build()); // re-enable

        clock[0] = 1_150L;
        model.setCell(0, 1, "200.00"); // same as the model's current text
        assertNull(table.updateStampForTesting(0, 1),
                "the mirror dropped at flash-off: the reseeded baseline (200.00) matches, "
                        + "so the re-emit stamps nothing (a surviving '104.50' baseline would stamp)");

        clock[0] = 1_250L;
        model.setCell(0, 1, "210.00");
        assertEquals(Long.valueOf(1_250L), table.updateStampForTesting(0, 1),
                "a genuine change after re-enabling stamps");
    }

    // ─── Law 12: per-column overrides GO LIVE (Card 3 amendment of the card-2 inertness pin) ──

    @Test
    void columnFlashOverride_resolutionGoesLiveInCard3() {
        // CARD 3 AMENDMENT: card 2 pinned these same knobs as INERT; per the
        // plan verifier notes the resolution goes live here — the column's
        // own window/onlyIfChanged/minGap beat the global at stamp time and
        // the column's window drives expiry (lazy AND sweep).
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().build()); // global: stamp-always, gap 0, window 1000
        table.setColumnFlash(1, new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(300)
                .onlyIfChanged(true)
                .minGapMillis(1_500)
                .build());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "a genuine change stamps under the column override");

        clock[0] = 1_050L;
        model.setCell(0, 1, "104.50"); // same text while ACTIVE: first-stamp-wins keeps the anchor
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
                "an active-window re-emit never restarts the flash");

        clock[0] = 1_400L; // 400ms ≥ the column's 300ms window — yet < the global 1000
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1),
                "the COLUMN window governs expiry: swept at 300ms where the global 1000 would keep it");

        clock[0] = 1_500L;
        model.setCell(0, 1, "104.50"); // same text, expired: the column's onlyIfChanged(true) blocks
        assertNull(table.updateStampForTesting(0, 1),
                "the column's own onlyIfChanged gates the same-text re-emit (global is stamp-always)");

        clock[0] = 2_100L;
        model.setCell(0, 1, "104.60"); // genuine change, but 1100ms ≤ the column's gap 1500
        assertNull(table.updateStampForTesting(0, 1),
                "the column's own minGapMillis blocks the fresh stamp (global gap is 0)");

        clock[0] = 2_600L; // 1600ms ≥ gap 1500
        model.setCell(0, 1, "104.70");
        assertEquals(Long.valueOf(2_600L), table.updateStampForTesting(0, 1),
                "past the column gap the stamp anchors fresh");

        clock[0] = 2_950L; // 350ms ≥ the column's 300ms window
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "the fresh stamp expires under the column window too");
        assertFalse(anyBold(draw(table, 20, 4), 0, 20),
                "the COLUMN 300ms window expires the flash, not the global 1000");
    }

    // ─── Law 13: the built-in flash is the DIRECTIONAL base (Card 3 amendment of the neutral pin) ──

    @Test
    void builtInFlash_card3DirectionalBaseColors() {
        // CARD 3 AMENDMENT: card 2 pinned the built-in look NEUTRAL for both
        // directions ("colors are Card 3"). Card 3 delivers exactly that: under
        // directionAware the built-in look is the DIRECTIONAL base —
        // BRIGHT_GREEN (UP) / BRIGHT_RED (DOWN) fg + BOLD, bg kept. The law
        // that survives verbatim: bg stays the theme's, BOLD stays, anchors
        // never flip.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlight(window1000().directionAware(true).build()); // no style tiers
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));

        model.setCell(0, 1, "104.50"); // UP
        model.setCell(1, 1, "95.00");  // DOWN
        var buf = draw(table, 20, 5);
        var theme = ThemeManager.active();
        assertSame(TableFlashConfig.Direction.UP, table.updateDirectionForTesting(0, 1), "sanity: UP stored");
        assertSame(TableFlashConfig.Direction.DOWN, table.updateDirectionForTesting(1, 1), "sanity: DOWN stored");
        for (int r = 0; r < 2; r++) {
            var expectedFg = r == 0 ? AnsiColor.BRIGHT_GREEN : AnsiColor.BRIGHT_RED;
            var flashes = flashedCells(buf, r, 20);
            assertFalse(flashes.isEmpty(), "row " + r + " flashes");
            for (int[] xy : flashes) {
                var cell = buf.getCell(xy[0], xy[1]);
                assertEquals(expectedFg, cell.fg(),
                        "built-in directional base for " + (r == 0 ? "UP" : "DOWN"));
                assertTrue(cell.modifiers().contains(SGR.BOLD), "the directional base keeps BOLD");
                assertSame(theme.background(), cell.bg(),
                        "the background stays the theme's (no bg color rides on the direction)");
            }
        }
    }
}
