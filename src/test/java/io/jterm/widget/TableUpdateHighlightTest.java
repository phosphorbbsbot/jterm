package io.jterm.widget;

import io.jterm.graphics.TextGraphics;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.style.ThemeManager;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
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
}
