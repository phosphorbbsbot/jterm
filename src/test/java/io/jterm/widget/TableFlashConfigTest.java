package io.jterm.widget;

import io.jterm.graphics.TextGraphics;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import io.jterm.style.Color;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.widget.model.DefaultTableModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TableFlashConfig} + {@link Table} flash entry-point law tests — the
 * value class and its installers behind Joe's "cell update highlight
 * customization" build (2026-12-11 brainstorm, Card 1 of the sprint plan
 * docs/plans/2026-12-11-table-flash-customization.md).
 *
 * <ul>
 *   <li>builder defaults: HARD decay, CELL scope, stamp-always, no rate
 *       limit, no glyphs, no custom style — LEGACY PARITY, so a bare
 *       config behaves exactly like today's built-in flash.</li>
 *   <li>builder validation: windowMillis &gt; 0 (required), minGapMillis
 *       &ge; 0, glyphs non-null; every other field is nullable-safe.</li>
 *   <li>sane field-by-field roundtrip through every builder method.</li>
 *   <li>Table roundtrip: setUpdateHighlight/getUpdateHighlight keep the
 *       installed config; null = off.</li>
 *   <li>legacy ↔ config interop: each installer fully REPLACES the other's
 *       state; a legacy window surfaces as the legacy-equivalent config;
 *       getUpdateHighlightMillis() reports the EFFECTIVE window.</li>
 *   <li>demo shape: TableFlashDemo's raw get/setUpdateHighlightMillis toggle
 *       keeps today's semantics whenever nothing else is configured.</li>
 *   <li>column flash entry points: out-of-bounds columns are silently
 *       ignored (constraint-API law) and overrides never arm the global
 *       flash.</li>
 * </ul>
 */
class TableFlashConfigTest {

    /** Two-col default model; data row i paints at y = i + 1 (header at 0). */
    private static DefaultTableModel model() {
        DefaultTableModel m = new DefaultTableModel("Ticker", "Price");
        m.addRow("AAPL", "100.00");
        m.addRow("MSFT", "200.00");
        return m;
    }

    // Harness copied from TableUpdateHighlightTest (the plan's law: reuse the
    // scan-based draw pattern, data row i at y = i + 1 — do not re-derive).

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

    /** Cells in data row {@code modelRow} (y = modelRow + 1) painted with the given bg. */
    private static List<int[]> cellsWithBg(ScreenBuffer buf, int modelRow, int cols, Color bg) {
        List<int[]> hits = new ArrayList<>();
        int y = modelRow + 1;
        for (int x = 0; x < cols; x++) {
            if (buf.getCell(x, y).bg() == bg) {
                hits.add(new int[]{x, y});
            }
        }
        return hits;
    }

    /** The static theme default is JVM-global — never leak it into sibling test classes. */
    @AfterEach
    void clearStaticDefault() {
        Table.setDefaultFlash(null);
    }

    // ─── Builder defaults ────────────────────────────────────────────────────

    @Test
    void builderDefaults_hardCellScopeStampAlways() {
        var cfg = new TableFlashConfig.Builder().windowMillis(1_000).build();

        assertEquals(1_000, cfg.windowMillis());
        assertEquals(TableFlashConfig.Decay.HARD, cfg.decay(), "default decay = HARD (today's look)");
        assertEquals(TableFlashConfig.Scope.CELL, cfg.scope(), "default scope = CELL (today's look)");
        assertFalse(cfg.directionAware(), "direction awareness is opt-in");
        assertFalse(cfg.directionGlyphs(), "glyphs are opt-in");
        assertFalse(cfg.onlyIfChanged(),
                "LEGACY PARITY: only-if-changed is opt-in via the builder — flipping the default "
                + "would break every existing flash user");
        assertEquals(0, cfg.minGapMillis(), "no rate limit by default");
        assertNull(cfg.forcedStyle(), "no forced style by default (built-in ladder applies)");
        assertNull(cfg.resolver(), "no resolver by default (built-in ladder applies)");
    }

    @Test
    void builderDefaultsTrianglesForGlyphsWithoutEnablingThem() {
        var cfg = new TableFlashConfig.Builder().windowMillis(1_000).build();

        assertEquals("\u25B2", cfg.upGlyph(), "Symbols has no triangle glyphs — literal ▲");
        assertEquals("\u25BC", cfg.downGlyph(), "Symbols has no triangle glyphs — literal ▼");
    }

    // ─── Builder roundtrip ───────────────────────────────────────────────────

    @Test
    void builderRoundTripsEveryField() {
        var forced = new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_YELLOW);
        TableFlashConfig.FlashStyle resolver =
                (row, col, direction, base, phaseFraction) -> base;

        var cfg = new TableFlashConfig.Builder()
                .windowMillis(2_500)
                .decay(TableFlashConfig.Decay.AFTERGLOW)
                .scope(TableFlashConfig.Scope.ROW)
                .directionAware(true)
                .directionGlyphs(true)
                .upGlyph("\u2191")
                .downGlyph("\u2193")
                .onlyIfChanged(true)
                .minGapMillis(500)
                .forcedStyle(forced)
                .resolver(resolver)
                .build();

        assertEquals(2_500, cfg.windowMillis());
        assertEquals(TableFlashConfig.Decay.AFTERGLOW, cfg.decay());
        assertEquals(TableFlashConfig.Scope.ROW, cfg.scope());
        assertTrue(cfg.directionAware());
        assertTrue(cfg.directionGlyphs());
        assertEquals("\u2191", cfg.upGlyph());
        assertEquals("\u2193", cfg.downGlyph());
        assertTrue(cfg.onlyIfChanged());
        assertEquals(500, cfg.minGapMillis());
        assertEquals(forced, cfg.forcedStyle());
        assertSame(resolver, cfg.resolver());
    }

    // ─── Builder validation (IAE laws) ───────────────────────────────────────

    @Test
    void builderRejectsNonPositiveWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().build(),
                "an unset window (0) is not a config; off is expressed by a null config");
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().windowMillis(0).build(),
                "0 = off is expressed by passing null to Table.setUpdateHighlight, not a 0-window");
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().windowMillis(-5).build(),
                "a negative window is a caller bug, not a clamp");
    }

    @Test
    void builderRejectsNegativeMinGap() {
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().windowMillis(1_000).minGapMillis(-1).build(),
                "a negative rate limit is a caller bug, not a clamp");
    }

    @Test
    void builderRejectsNullGlyphs() {
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().windowMillis(1_000).upGlyph(null).build(),
                "a null up glyph is a caller bug");
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.Builder().windowMillis(1_000).downGlyph(null).build(),
                "a null down glyph is a caller bug");
    }

    // ─── Nullable-safe optional fields ───────────────────────────────────────

    @Test
    void builderTreatsExplicitNullOptionalFieldsAsDefaults() {
        // "all other fields nullable-safe": only windowMillis/minGapMillis/glyphs
        // validate — an explicit null decay/scope resets to the default, null
        // style hooks stay null (built-in look).
        var cfg = new TableFlashConfig.Builder()
                .windowMillis(1_000)
                .decay(null)
                .scope(null)
                .forcedStyle(null)
                .resolver(null)
                .build();

        assertEquals(TableFlashConfig.Decay.HARD, cfg.decay(), "null decay resets to HARD");
        assertEquals(TableFlashConfig.Scope.CELL, cfg.scope(), "null scope resets to CELL");
        assertNull(cfg.forcedStyle());
        assertNull(cfg.resolver());
    }

    // ─── ColumnFlash (per-column override record) ────────────────────────────

    @Test
    void columnFlashDefaultsUnsetMeansUseGlobal() {
        var cf = new TableFlashConfig.ColumnFlash.Builder().windowMillis(500).build();

        assertEquals(500, cf.windowMillis());
        assertNull(cf.decay(), "per-column decay unset = use global");
        assertNull(cf.forcedStyle(), "per-column forcedStyle unset = use global");
        assertNull(cf.directionAware(), "per-column directionAware null = use global");
        assertFalse(cf.onlyIfChanged(), "per-column onlyIfChanged defaults false (LEGACY PARITY)");
        assertEquals(0, cf.minGapMillis(), "per-column no rate limit by default");
    }

    @Test
    void columnFlashRoundTripsEveryField() {
        var forced = new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_YELLOW);

        var cf = new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(750)
                .decay(TableFlashConfig.Decay.FADE)
                .forcedStyle(forced)
                .directionAware(Boolean.TRUE)
                .onlyIfChanged(true)
                .minGapMillis(250)
                .build();

        assertEquals(750, cf.windowMillis());
        assertEquals(TableFlashConfig.Decay.FADE, cf.decay());
        assertEquals(forced, cf.forcedStyle());
        assertEquals(Boolean.TRUE, cf.directionAware());
        assertTrue(cf.onlyIfChanged());
        assertEquals(250, cf.minGapMillis());
    }

    @Test
    void columnFlashKeepsExplicitBooleanFalse() {
        // Boolean directionAware is tri-state: FALSE must survive as "off here"
        // (distinct from unset = global).
        var cf = new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(500)
                .directionAware(Boolean.FALSE)
                .build();
        assertEquals(Boolean.FALSE, cf.directionAware(), "FALSE = off for this column, not unset");
    }

    @Test
    void columnFlashRequiresPositiveWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.ColumnFlash.Builder().build(),
                "per-column window is the one required field (it IS the override)");
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.ColumnFlash.Builder().windowMillis(-1).build(),
                "a negative per-column window is a caller bug");
    }

    @Test
    void columnFlashRejectsNegativeMinGap() {
        assertThrows(IllegalArgumentException.class,
                () -> new TableFlashConfig.ColumnFlash.Builder()
                        .windowMillis(500).minGapMillis(-1).build(),
                "a negative per-column rate limit is a caller bug");
    }

    // ─── Table entry points: set/get roundtrip (Card 1) ──────────────────────

    @Test
    void setGetRoundtrip_andNullMeansOff() {
        var table = new Table(model());
        assertNull(table.getUpdateHighlight(), "fresh table: no config");
        assertEquals(0, table.getUpdateHighlightMillis(), "fresh table: off");

        var cfg = new TableFlashConfig.Builder().windowMillis(2_000).build();
        table.setUpdateHighlight(cfg);
        assertSame(cfg, table.getUpdateHighlight(), "the instance keeps the config it was given");
        assertEquals(2_000, table.getUpdateHighlightMillis(), "the meter reports the config's window");

        table.setUpdateHighlight(null);
        assertNull(table.getUpdateHighlight(), "null = off");
        assertEquals(0, table.getUpdateHighlightMillis(), "off = 0 window when no static default exists");
    }

    @Test
    void legacyMillisReplaceConfig_synthesizedLegacyConfigBack() {
        var table = new Table(model());
        table.setUpdateHighlight(new TableFlashConfig.Builder().windowMillis(2_000).build());
        table.setUpdateHighlightMillis(1_000);

        // setUpdateHighlightMillis REPLACES any config (the legacy pin): the
        // getter then hands back the legacy window mapped through the config
        // shape — HARD, CELL, stamp-always, no rate limit.
        assertEquals(new TableFlashConfig.Builder().windowMillis(1_000).build(),
                table.getUpdateHighlight(),
                "legacy millis surface as the legacy-equivalent config");
        assertEquals(1_000, table.getUpdateHighlightMillis());
    }

    @Test
    void configReplacesLegacyMillis() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        var cfg = new TableFlashConfig.Builder().windowMillis(2_000).build();
        table.setUpdateHighlight(cfg);

        assertSame(cfg, table.getUpdateHighlight(), "setUpdateHighlight REPLACES the legacy window");
        assertEquals(2_000, table.getUpdateHighlightMillis(), "the meter follows the config");
    }

    @Test
    void clearingAfterLegacyClearsLegacyWindowToo() {
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_000);
        table.setUpdateHighlight(null);

        assertEquals(0, table.getUpdateHighlightMillis(),
                "setUpdateHighlight(null) = the instance flash is OFF — a stale legacy "
                + "window must not resurrect it");
        assertNull(table.getUpdateHighlight());
    }

    @Test
    void demoToggleBehaviorUnchanged_legacyOnly() {
        // TableFlashDemo's 0-toggle drives get/setUpdateHighlightMillis raw; its
        // status line reads getUpdateHighlightMillis(). Both must keep today's
        // legacy semantics whenever no config/static default is in play.
        var table = new Table(model());
        table.setUpdateHighlightMillis(1_500);
        assertEquals(1_500, table.getUpdateHighlightMillis());
        table.setUpdateHighlightMillis(0);
        assertEquals(0, table.getUpdateHighlightMillis(), "0 = off, even after opt-in");
        table.setUpdateHighlightMillis(1_500);
        assertEquals(1_500, table.getUpdateHighlightMillis());
    }

    @Test
    void columnFlashEntryPoints_silentOnBoundaries_globalStateUntouched() {
        var table = new Table(model());
        var cf = new TableFlashConfig.ColumnFlash.Builder().windowMillis(500).build();

        table.setColumnFlash(1, cf);   // valid column: accepted
        table.setColumnFlash(5, cf);   // OOB: silently ignored (constraint-API law)
        table.setColumnFlash(-1, cf);  // OOB: silently ignored
        table.clearColumnFlash(0);     // absent entry: silent no-op
        table.clearColumnFlash(7);     // OOB clear: silently ignored
        table.clearColumnFlash(-3);

        assertEquals(0, table.getUpdateHighlightMillis(),
                "column overrides never arm the global flash");
        assertNull(table.getUpdateHighlight());
    }

    // ─── Static theme default (Card 1: Theme record untouched — static rides outside) ──

    @Test
    void staticDefaultFlashesWhenInstanceOff() {
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        Table.setDefaultFlash(new TableFlashConfig.Builder().windowMillis(800).build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);
        assertTrue(anyBold(buf, 0, 20), "static default applies when the instance never opted in");
        assertEquals(800, table.getUpdateHighlightMillis(), "the meter reports the static default's window");
        assertNull(table.getUpdateHighlight(),
                "the instance has no config of its own — the static default is ambient, not its state");

        clock[0] = 1_801L; // 801ms elapsed >= the static's 800ms window
        assertFalse(anyBold(draw(table, 20, 5), 0, 20), "the static window expires like any window");
    }

    @Test
    void zeroLegacyPlusStaticInterplay_offWithoutStatic_staticAppliesWhenSet() {
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlightMillis(0); // instance off via the legacy setter

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var off = draw(table, 20, 5);
        assertFalse(anyBold(off, 0, 20), "legacy 0 + no static = OFF (today's semantics, pinned)");
        assertEquals(0, table.getUpdateHighlightMillis());

        Table.setDefaultFlash(new TableFlashConfig.Builder().windowMillis(800).build());
        ((DefaultTableModel) table.getModel()).setValueAt(1, 1, "204.50");
        var on = draw(table, 20, 5);
        assertTrue(anyBold(on, 1, 20), "legacy 0 + static = the static default applies");
        assertFalse(anyBold(on, 0, 20), "the earlier unstamped update stays unflashed");
        assertEquals(800, table.getUpdateHighlightMillis(),
                "the meter returns the static default's window in the 0-legacy state — "
                + "this keeps the demo's 0-toggle meaningful");
    }

    @Test
    void instanceConfigAlwaysWinsOverStaticDefault() {
        Table.setDefaultFlash(new TableFlashConfig.Builder().windowMillis(800).build());

        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder().windowMillis(2_000).build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        assertEquals(2_000, table.getUpdateHighlightMillis(), "instance config wins on the meter");

        clock[0] = 1_900L; // 900ms elapsed: past the static 800, inside the config 2000
        assertTrue(anyBold(draw(table, 20, 5), 0, 20),
                "the INSTANCE config's window runs — the static default's shorter window must not expire it");

        clock[0] = 3_001L; // 2001ms elapsed >= the config's 2000
        assertFalse(anyBold(draw(table, 20, 5), 0, 20), "expiry follows the config's window");
    }

    @Test
    void legacyWindowAlwaysWinsOverStaticDefault() {
        Table.setDefaultFlash(new TableFlashConfig.Builder().windowMillis(800).build());

        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlightMillis(1_200);
        assertEquals(1_200, table.getUpdateHighlightMillis(),
                "a positive legacy window always beats the static default on the meter");

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        clock[0] = 1_850L; // 850ms elapsed: past the static 800, inside the legacy 1200
        assertTrue(anyBold(draw(table, 20, 5), 0, 20),
                "the legacy window runs — the static default's shorter window must not expire it");
    }

    @Test
    void setDefaultFlashNullClearsTheStaticDefault() {
        Table.setDefaultFlash(new TableFlashConfig.Builder().windowMillis(800).build());
        Table.setDefaultFlash(null);

        var table = new Table(model());
        assertEquals(0, table.getUpdateHighlightMillis(), "cleared static: a fresh table is off again");
        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        assertFalse(anyBold(draw(table, 20, 5), 0, 20), "cleared static: nothing flashes");
    }

    // ─── Style dial (Card 1): resolver > forcedStyle > built-in HARD ─────────

    @Test
    void forcedStyleIsTheWholeFlashLook() {
        // The forced style REPLACES the built-in look — not brighten+bold on
        // top: the drawn cell is exactly the configured one (RED bg, DEFAULT
        // fg, no BOLD).
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        var red = cellsWithBg(buf, 0, 20, AnsiColor.RED);
        assertFalse(red.isEmpty(), "the forced style renders as the flash look");
        for (int[] xy : red) {
            var cell = buf.getCell(xy[0], xy[1]);
            assertFalse(cell.modifiers().contains(SGR.BOLD),
                    "forced style = the WHOLE look: built-in BOLD must not ride on top");
            assertTrue(cell.fg() == AnsiColor.DEFAULT,
                    "forced style = the WHOLE look: built-in brightened fg must not ride on top");
        }
        assertFalse(anyBold(buf, 0, 20), "nothing of the built-in look leaks through");
    }

    @Test
    void resolverBeatsForcedStyle_andReceivesPhaseAndBase() {
        var directionArg = new TableFlashConfig.Direction[]{null};
        var phaseArg = new double[]{-1};
        var baseArg = new TextCell[]{null};

        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .resolver((row, col, direction, base, phaseFraction) -> {
                    baseArg[0] = base;
                    directionArg[0] = direction;
                    phaseArg[0] = phaseFraction;
                    return new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.BRIGHT_CYAN);
                })
                .build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        assertFalse(cellsWithBg(buf, 0, 20, AnsiColor.BRIGHT_CYAN).isEmpty(),
                "a non-null resolver result wins over the forced style");
        assertTrue(cellsWithBg(buf, 0, 20, AnsiColor.RED).isEmpty(),
                "the forced style never shows while the resolver answers");

        var theme = io.jterm.style.ThemeManager.active();
        assertSame(TableFlashConfig.Direction.NONE, directionArg[0],
                "Card 1 keeps direction inert: the dial always sees NONE");
        assertEquals(0.0, phaseArg[0], 1e-9,
                "phaseFraction = elapsed/window — 0 at the stamp's own clock");
        assertSame(theme.foreground(), baseArg[0].fg(),
                "the resolver receives the row's resolved non-flash style");

        clock[0] = 1_300L; // 300/1000 elapsed
        draw(table, 20, 5);
        assertEquals(0.3, phaseArg[0], 1e-9, "phaseFraction advances as elapsed/window in [0, 1)");
    }

    @Test
    void decliningResolverDeferesToForcedStyle() {
        // "null = built-in" only reaches built-in when nothing else is
        // configured: the dial falls THROUGH the tiers in order.
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(1_000)
                .forcedStyle(new TextCell(' ', AnsiColor.DEFAULT, AnsiColor.RED))
                .resolver((row, col, direction, base, phaseFraction) -> null)
                .build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);

        assertFalse(cellsWithBg(buf, 0, 20, AnsiColor.RED).isEmpty(),
                "a declining resolver hands the look to the forced-style tier");
        assertFalse(anyBold(buf, 0, 20), "built-in never shows under the forced tier");
    }

    @Test
    void decliningResolverWithoutForcedMeansBuiltIn() {
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder()
                .windowMillis(1_000)
                .resolver((row, col, direction, base, phaseFraction) -> null)
                .build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);
        var flashed = flashedCells(buf, 0, 20);

        assertFalse(flashed.isEmpty(), "the built-in HARD look applies");
        for (int[] xy : flashed) {
            assertEquals(AnsiColor.BRIGHT_WHITE, buf.getCell(xy[0], xy[1]).fg(),
                    "built-in = brightened theme fg + BOLD (today's look)");
        }
    }

    @Test
    void bareConfigRendersTheBuiltInHardLook() {
        // A config with no style overrides must render byte-identical to the
        // legacy millis flash (LEGACY PARITY of the dial's bottom tier).
        var table = new Table(model());
        var clock = new long[]{1_000L};
        table.setClockForTesting(() -> clock[0]);
        table.setUpdateHighlight(new TableFlashConfig.Builder().windowMillis(1_000).build());

        ((DefaultTableModel) table.getModel()).setValueAt(0, 1, "104.50");
        var buf = draw(table, 20, 5);
        var flashed = flashedCells(buf, 0, 20);

        assertFalse(flashed.isEmpty(), "config opt-in flashes like the legacy opt-in");
        for (int[] xy : flashed) {
            var cell = buf.getCell(xy[0], xy[1]);
            assertTrue(cell.modifiers().contains(SGR.BOLD), "built-in HARD adds BOLD");
            assertEquals(AnsiColor.BRIGHT_WHITE, cell.fg(), "built-in HARD brightens the theme fg");
        }
        assertTrue(cellsWithBg(buf, 0, 20, AnsiColor.RED).isEmpty(), "no forced tier in play");
    }
}
