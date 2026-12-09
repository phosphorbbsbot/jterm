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
import io.jterm.widget.model.DefaultTableModel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Update-highlight law tests (Joe, 2026-12-04, "bright font for a second and
 * then back to regular attributes", highlight time configurable, 0 = none).
 *
 * Assertions are scan-based: column x-offsets derive from content width, so
 * tests assert on which cells flash rather than on hand-picked coordinates.
 * Data row i paints at y = i + 1 (header at y = 0, bold by design and skipped).
 *
 * <ul>
 *   <li>default off: a fresh cell update changes nothing until opted in.</li>
 *   <li>opt-in flash: a CELLS_CHANGED cell renders bold in the brightened
 *       theme foreground; untouched cells stay at theme attributes.</li>
 *   <li>TTL expiry: after the configured window the cell reverts — and the
 *       expiry sweep arms/retires the repaint timer.</li>
 *   <li>identity preserved: the override only brightens + bolds — provider
 *       styles keep their own modifiers and background (the flash rides ON
 *       TOP of the resolved style, never replaces it).</li>
 *   <li>structure clears: row insert/remove re-anchor row indices, so stamps
 *       never leak onto the wrong content.</li>
 *   <li>re-emission identity (Joe, 2026-12-09): a lazy row-level re-emit must
 *       not restart a flash it did not create — first stamp in a window wins;
 *       unstamped siblings stamp fresh; a cell outside its window stamps a
 *       full fresh window on a genuine re-change.</li>
 * </ul>
 */
class TableUpdateHighlightTest {

    /** Two-col default model; data row i paints at y = i + 1 (header at 0). */
    private static DefaultTableModel model() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        return m;
    }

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

    /**
     * Two-col model that emits its own events: {@link #setCell} fires a
     * column-scoped CELLS_CHANGED (the "genuine change" shape),
     * {@link #updateRow} fires the lazy row-level ROWS_CHANGED re-emit
     * (column = -1, the common quote-model shape).
     */
    private static final class LazyRowModel extends AbstractTableModel {
        private final String[][] rows;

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

    @Test
    void defaultIsOff_cellUpdatesChangeNothing() {
        var table = new Table(model());
        assertEquals(0, table.getUpdateHighlightMillis(), "default = off (Joe: 0 = no highlighting)");

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        assertFalse(anyBold(buf, 0, 20), "highlight off: no flash on the updated row");
        assertFalse(anyBold(buf, 1, 20), "highlight off: no flash anywhere");
        assertFalse(buf.getCell(0, 1).fg() == AnsiColor.BRIGHT_WHITE,
            "highlight off: theme foreground, not the bright variant");
    }

    @Test
    void optedIn_cellUpdateFlashesBrightBold() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        var flashes = flashedCells(buf, 0, 20);
        assertFalse(flashes.isEmpty(), "the updated column flashes");
        // The whole price cell flashes (text + pad spans the column width).
        for (int[] xy : flashes) {
            assertEquals(AnsiColor.BRIGHT_WHITE, buf.getCell(xy[0], xy[1]).fg(),
                "flash = bright variant of the theme foreground (AnsiColor mapping)");
        }
        assertTrue(!buf.getCell(0, 1).modifiers().contains(SGR.BOLD),
            "the update flash is cell-scoped: the untouched ticker column stays plain");
        assertEquals(AnsiColor.WHITE, buf.getCell(0, 1).fg(), "untouched cell: theme foreground");
        assertFalse(anyBold(buf, 1, 20), "row 1 was not updated: no flash");
    }

    @Test
    void ttlExpiryRevertsAndRetiresTheTimer() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        assertTrue(table.expiryTimerRunningForTesting(), "a pending stamp arms the expiry repaint timer");

        clock[0] = 1_200L; // inside the TTL
        assertTrue(anyBold(draw(table, 20, 5), 0, 20), "within TTL: still bright");

        clock[0] = 2_001L; // past the TTL (>= window)
        var old = draw(table, 20, 5);
        assertFalse(anyBold(old, 0, 20), "after TTL: reverted");
        assertFalse(old.getCell(0, 1).fg() == AnsiColor.BRIGHT_WHITE, "after TTL: theme foreground");

        table.sweepExpiryForTesting();
        assertFalse(table.expiryTimerRunningForTesting(), "nothing pending: the repaint timer retires");
    }

    @Test
    void flashPreservesTheResolvedStyleIdentity() {
        // The flash rides on top of the row style: a provider cell keeps its
        // DIM; the flash only adds BOLD + the brightened foreground.
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        var theme = ThemeManager.active();
        table.setRowStyleProvider(row ->
                row == 0 ? new TextCell(' ', theme.foreground(), theme.background(), SGR.DIM) : null);
        // Bounds BEFORE selection/model mutation: ensureVisible's scroll math
        // needs the real viewport (TableCoverageTest harness law).
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 5));
        table.setSelectedRow(1); // move the cursor off row 0 so its provider style resolves

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        var flashes = flashedCells(buf, 0, 20);
        assertFalse(flashes.isEmpty(), "provider-styled row still flashes");
        for (int[] xy : flashes) {
            var cell = buf.getCell(xy[0], xy[1]);
            assertEquals(AnsiColor.BRIGHT_WHITE, cell.fg(), "provider fg brightened");
            assertTrue(cell.modifiers().contains(SGR.DIM), "provider's own DIM survives the flash");
            assertTrue(cell.modifiers().contains(SGR.BOLD), "flash adds BOLD");
        }
    }

    @Test
    void zeroDisablesAfterOptIn() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlightMillis(0);

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        assertFalse(anyBold(buf, 0, 20), "0 = off again");
        assertFalse(table.expiryTimerRunningForTesting(), "no stamps, no timer");
    }

    @Test
    void negativeWindowRejects() {
        var table = new Table(model());
        assertThrows(IllegalArgumentException.class, () -> table.setUpdateHighlightMillis(-1),
            "a negative window is a caller bug, not a clamp");
    }

    @Test
    void structuralChangesClearStamps_neverLeakOntoOtherContent() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        ((DefaultTableModel) table.getModel()).addRow("GOOG", "300.00");
        var buf = draw(table, 20, 6);

        // Row ADDS/REMOVES remap the flash along with its content (Joe:
        // "I want the highlights to move along with the row adds and
        // deletes") — so the appended row below does NOT clear the stamp:
        // AAPL's flash stays on AAPL (still row 0), and the new GOOG row is
        // NOT flashing. Only a genuine STRUCTURE_CHANGED drops stamps whole.
        var aaplBefore = flashedCells(buf, 0, 20).size();
        assertFalse(anyBold(buf, 1, 20), "insert leaves the new row unstamped");
        var m = (DefaultTableModel) table.getModel();
        m.setValueAt(1, 1, "304.50"); // GOOG updates: fresh stamp on its own cells
        assertTrue(anyBold(draw(table, 20, 6), 1, 20), "new row flashes on its own update");
        assertEquals(aaplBefore, flashedCells(draw(table, 20, 6), 0, 20).size(),
            "the earlier flash survives an unrelated later insert below");
    }

    @Test
    void rowRemovalAboveSlidesFlashUpWithItsContent() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        m.addRow("GOOG", "300.00");
        var table = new Table(m);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        m.setValueAt(1, 1, "204.50"); // MSFT flashes at row 1
        m.removeRow(0);               // AAPL above is deleted — MSFT content moves to row 0

        var buf = draw(table, 20, 6);
        assertTrue(anyBold(buf, 0, 20), "the flash moved up WITH the MSFT row");
        assertFalse(anyBold(buf, 1, 20), "GOOG (now row 1) carries no flash");
    }

    @Test
    void rowRemovalBelowKeepsFlashInPlace() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        m.addRow("GOOG", "300.00");
        var table = new Table(m);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        m.setValueAt(0, 1, "104.50"); // AAPL flashes at row 0
        m.removeRow(2);               // GOOG below is deleted — AAPL stays row 0

        var buf = draw(table, 20, 6);
        assertTrue(anyBold(buf, 0, 20), "removal below the flashed row changes nothing");
        assertFalse(anyBold(buf, 1, 20), "MSFT still unstamped");
    }

    @Test
    void deletingTheFlashedRowDropsItsFlashWithoutLeaking() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        m.addRow("GOOG", "300.00");
        var table = new Table(m);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        m.setValueAt(1, 1, "204.50"); // MSFT flashes at row 1
        m.removeRow(1);               // the flashed content itself is deleted → its flash dies

        var buf = draw(table, 20, 6);
        assertFalse(anyBold(buf, 0, 20), "AAPL must not inherit the deleted row's flash");
        assertFalse(anyBold(buf, 1, 20), "GOOG (the successor at row 1) must not inherit it either");
        assertFalse(table.expiryTimerRunningForTesting(), "nothing left pending");
    }

    @Test
    void rowInsertionAboveSlidesFlashDownWithItsContent() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        var table = new Table(m);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 6));

        m.setValueAt(1, 1, "204.50"); // MSFT flashes at row 1
        m.insertRow(0, "NEW", "50.00"); // a row lands above — MSFT content moves to row 2

        var buf = draw(table, 20, 6);
        assertTrue(anyBold(buf, 2, 20), "the flash moved down WITH the MSFT row");
        assertFalse(anyBold(buf, 1, 20), "the inserted row carries no flash");
        assertFalse(anyBold(buf, 0, 20), "AAPL still unstamped");
    }

    @Test
    void timerSweepOnlyRepaintsWhilePending() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(500);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);

        // No stamps: sweep is a no-op and never arms the timer.
        table.sweepExpiryForTesting();
        assertFalse(table.expiryTimerRunningForTesting());

        var m = ((DefaultTableModel) table.getModel());
        m.setValueAt(0, 1, "104.50");
        assertTrue(table.expiryTimerRunningForTesting(), "stamp arms the timer");

        clock[0] = 1_600L;
        table.sweepExpiryForTesting(); // 600ms past the stamp > TTL 500
        assertFalse(table.expiryTimerRunningForTesting(), "expired sweep retires the timer");
        clock[0] = 1_700L;
        assertFalse(anyBold(draw(table, 20, 5), 0, 20), "swept cell renders plain");
    }

    @Test
    void lazyRowReEmitKeepsTheOriginalStamp_stampsFreshSiblings() {
        // (a) the sibling-restart law (Joe, 2026-12-09): quote models emit a
        // LAZY row-level event (ROWS_CHANGED, column = -1) whenever any cell
        // changed; stamping with plain put() would overwrite every stamp in
        // the span — restarting every active flash in the row on each emit.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}, {"MSFT", "200.00"}});
        var table = new Table(model);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);

        // A genuine edit emits a column-scoped event stamping exactly ONE cell
        // (cA = price): the flash's anchor is t0.
        model.setCell(0, 1, "104.50");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
            "sanity: the edit stamped the price cell at t0");

        clock[0] = 1_333L;  // ~window/3 into cA's flash
        model.updateRow(0); // lazy ROWS_CHANGED re-emit covering cA + its siblings

        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1),
            "the re-emit must NOT restart a flash it did not create (first stamp in a window wins)");
        assertEquals(Long.valueOf(1_333L), table.updateStampForTesting(0, 0),
            "the unstamped sibling (ticker) stamps fresh at the re-emit");

        // Render: both cells flash — the price on its ORIGINAL anchor, the
        // sibling on its fresh one.
        var buf = draw(table, 20, 5);
        var flashed = flashedCells(buf, 0, 20);
        assertTrue(flashed.stream().anyMatch(xy -> xy[0] == 0), "the sibling flashes on its fresh stamp");
        assertTrue(flashed.stream().anyMatch(xy -> xy[0] == digitX(buf, 0, 20)),
            "the first-stamped cell still flashes (its window did not restart)");

        // The price cell expires at its ORIGINAL t0 + window — despite the
        // 1_333 re-emit — while the sibling's fresh window (stamped 1_333) is
        // still running.
        clock[0] = 2_001L;
        var lateBuf = draw(table, 20, 5);
        var lateFlashed = flashedCells(lateBuf, 0, 20);
        assertFalse(lateFlashed.stream().anyMatch(xy -> xy[0] == digitX(lateBuf, 0, 20)),
            "the first-stamped cell reverted at its original window — no restart");
        assertTrue(lateFlashed.stream().anyMatch(xy -> xy[0] == 0),
            "the sibling's fresh window (stamped 1_333) is still running");
    }

    @Test
    void pastWindowReChangeStampsAFreshFullWindow() {
        // (b) expiry and the genuine re-change both hold: once a stamp retires
        // with the window, the same cell re-stamps for a fresh full window —
        // the first-stamp-wins law pins ACTIVE windows, never dead anchors.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.setCell(0, 1, "104.50");
        clock[0] = 2_001L; // far past the window
        table.sweepExpiryForTesting();
        assertNull(table.updateStampForTesting(0, 1), "the sweep retires the expired stamp");

        clock[0] = 2_500L;
        model.setCell(0, 1, "105.75"); // genuine re-change after expiry
        assertEquals(Long.valueOf(2_500L), table.updateStampForTesting(0, 1),
            "a cell OUTSIDE its window stamps fresh for a full window");
        assertTrue(anyBold(draw(table, 20, 4), 0, 20), "the re-changed cell flashes again");
    }

    @Test
    void fullRowEventStampsTheEntireRowSpan() {
        // (c) unchanged legacy law, pinned: a full-row event (column = -1) on
        // cells with no prior stamp stamps the ENTIRE row span fresh.
        var model = new LazyRowModel(new String[][]{{"AAPL", "100.00"}});
        var table = new Table(model);
        table.setUpdateHighlightMillis(1_000);
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setBounds(TerminalPosition.TOP_LEFT, new TerminalSize(20, 4));

        model.updateRow(0); // the only stamp source: a lazy full-row event

        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 0), "column 0 of the span stamps");
        assertEquals(Long.valueOf(1_000L), table.updateStampForTesting(0, 1), "column 1 of the span stamps");
        var buf = draw(table, 20, 4);
        var flashed = flashedCells(buf, 0, 20);
        assertTrue(flashed.stream().anyMatch(xy -> xy[0] == 0), "the ticker region renders as flashed");
        assertTrue(flashed.stream().anyMatch(xy -> xy[0] == digitX(buf, 0, 20)),
            "the price region renders as flashed");
    }
}
