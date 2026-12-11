package io.jterm.demo;

import io.jterm.style.AnsiColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.widget.TableFlashConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Law tests for {@link TableFlashCustomDemo}'s pure decision logic (Card 4 of
 * the 2026-12-11 table-flash sprint): the preset-cycling (style modes, decay,
 * scope, min-gap, per-column presets, the D-key's auto-enable of direction
 * glyphs), the 0-key off / +-restore-with-last-preset state machine, each
 * preset's EXACT {@link TableFlashConfig} construction, and the status line.
 *
 * <p>The headless render loop itself is NOT unit-testable — it is verified by
 * the scripted pty smoke run (the 348b6ca method). No sleeps here: these are
 * pure statics on the demo class.
 */
class TableFlashCustomDemoTest {

    // ─── Cycle laws ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("S key: style-mode cycle = built-in → forced → pulse → built-in")
    void styleModeCycle_builtInForcedPulse() {
        assertEquals(1, TableFlashCustomDemo.nextStyleMode(0));
        assertEquals(2, TableFlashCustomDemo.nextStyleMode(1));
        assertEquals(0, TableFlashCustomDemo.nextStyleMode(2));
        assertEquals("builtin", TableFlashCustomDemo.styleModeName(0));
        assertEquals("forced", TableFlashCustomDemo.styleModeName(1));
        assertEquals("pulse", TableFlashCustomDemo.styleModeName(2));
    }

    @Test
    @DisplayName("F key: decay cycle = HARD → FADE → AFTERGLOW → HARD")
    void decayCycle_hardFadeAfterglow() {
        assertEquals(TableFlashConfig.Decay.FADE,
                TableFlashCustomDemo.nextDecay(TableFlashConfig.Decay.HARD));
        assertEquals(TableFlashConfig.Decay.AFTERGLOW,
                TableFlashCustomDemo.nextDecay(TableFlashConfig.Decay.FADE));
        assertEquals(TableFlashConfig.Decay.HARD,
                TableFlashCustomDemo.nextDecay(TableFlashConfig.Decay.AFTERGLOW));
    }

    @Test
    @DisplayName("R key: scope cycle = CELL → ROW → CELL")
    void scopeCycle_cellRow() {
        assertEquals(TableFlashConfig.Scope.ROW,
                TableFlashCustomDemo.nextScope(TableFlashConfig.Scope.CELL));
        assertEquals(TableFlashConfig.Scope.CELL,
                TableFlashCustomDemo.nextScope(TableFlashConfig.Scope.ROW));
    }

    @Test
    @DisplayName("L key: min-gap cycle = 0 → 500 → 1000 → 0 ms")
    void minGapCycle_zeroFiveHundredOneThousand() {
        assertEquals(500, TableFlashCustomDemo.nextMinGap(0));
        assertEquals(1000, TableFlashCustomDemo.nextMinGap(500));
        assertEquals(0, TableFlashCustomDemo.nextMinGap(1000));
    }

    @Test
    @DisplayName("C key: per-column preset cycle = UNIFORM → BID/ASK+LAST → CLEAR ALL → UNIFORM")
    void columnPresetCycle_andNames() {
        assertEquals(1, TableFlashCustomDemo.nextColumnPreset(0));
        assertEquals(2, TableFlashCustomDemo.nextColumnPreset(1));
        assertEquals(0, TableFlashCustomDemo.nextColumnPreset(2));
        assertEquals("UNIFORM", TableFlashCustomDemo.columnPresetName(0));
        assertEquals("BID/ASK 500ms+LAST 2500ms", TableFlashCustomDemo.columnPresetName(1));
        assertEquals("CLEAR ALL", TableFlashCustomDemo.columnPresetName(2));
    }

    // ─── Per-column preset construction (EXACT) ──────────────────────────────

    @Test
    @DisplayName("columnPreset(1): cols 1-3 overridden — bid/ask 500ms (decay = global), " +
            "last 2500ms with FADE; a 0 window cannot exist")
    void columnPreset_perColumnExact() {
        Map<Integer, TableFlashConfig.ColumnFlash> preset = TableFlashCustomDemo.columnPreset(1);
        assertEquals(java.util.Set.of(1, 2, 3), preset.keySet(), "bid+ask+last override only");
        TableFlashConfig.ColumnFlash bid = preset.get(1);
        TableFlashConfig.ColumnFlash ask = preset.get(2);
        TableFlashConfig.ColumnFlash last = preset.get(3);
        assertEquals(500, bid.windowMillis(), "bid gets the FAST window");
        assertEquals(500, ask.windowMillis(), "ask gets the FAST window");
        assertEquals(2500, last.windowMillis(), "last gets the SLOW window");
        assertNull(bid.decay(), "bid/ask decay = use global (nullable-safe ColumnFlash)");
        assertNull(ask.decay());
        assertEquals(TableFlashConfig.Decay.FADE, last.decay(), "last fades over its long window");
        assertNull(bid.directionAware());
        assertNull(bid.forcedStyle());
        assertFalse(bid.onlyIfChanged());
        assertEquals(0, bid.minGapMillis());
        assertTrue(bid.windowMillis() > 0, "validation law: a 0 column window cannot exist");
    }

    @Test
    @DisplayName("columnPreset(0) and columnPreset(2): UNIFORM and CLEAR ALL clear every column")
    void columnPreset_uniformAndClearAllAreEmpty() {
        assertTrue(TableFlashCustomDemo.columnPreset(0).isEmpty(), "UNIFORM = no per-column overrides");
        assertTrue(TableFlashCustomDemo.columnPreset(2).isEmpty(), "CLEAR ALL = no per-column overrides");
    }

    // ─── Direction-aware key laws ────────────────────────────────────────────

    @Test
    @DisplayName("D key: turning directionAware ON auto-enables directionGlyphs; " +
            "turning OFF preserves the glyphs dial")
    void directionKey_autoEnablesGlyphsOnlyOnEnable() {
        assertArrayEquals(new boolean[]{true, true},
                TableFlashCustomDemo.toggleDirectionAware(false, false),
                "off→on must auto-enable glyphs (▲/▼ appear)");
        assertArrayEquals(new boolean[]{true, true},
                TableFlashCustomDemo.toggleDirectionAware(false, true));
        assertArrayEquals(new boolean[]{false, true},
                TableFlashCustomDemo.toggleDirectionAware(true, true),
                "on→off keeps the glyphs dial as-is");
        assertArrayEquals(new boolean[]{false, false},
                TableFlashCustomDemo.toggleDirectionAware(true, false));
    }

    @Test
    @DisplayName("D key on a state: off→on arms BOTH awareness and glyphs; toggling back keeps glyphs")
    void directionKey_stateTransition() {
        var on = TableFlashCustomDemo.directionKey(TableFlashCustomDemo.FlashState.on(
                new TableFlashCustomDemo.Dials(1500, 0, TableFlashConfig.Decay.HARD,
                        TableFlashConfig.Scope.CELL, false, false, false, 0, 0)));
        assertTrue(on.flashOn());
        assertTrue(on.dials().directionAware());
        assertTrue(on.dials().directionGlyphs(), "auto-enabled glyphs ride the D key");
        assertEquals(1500, on.dials().windowMillis(), "other dials preserved");

        var backOff = TableFlashCustomDemo.directionKey(on);
        assertFalse(backOff.dials().directionAware());
        assertTrue(backOff.dials().directionGlyphs(),
                "glyphs dial is independent — D-off must not un-set it");
    }

    @Test
    @DisplayName("G and O keys: plain independent inversions")
    void glyphKey_changedKey_invertIndependently() {
        var dials = new TableFlashCustomDemo.Dials(1500, 0, TableFlashConfig.Decay.HARD,
                TableFlashConfig.Scope.CELL, false, false, false, 0, 0);
        var glyphed = TableFlashCustomDemo.glyphKey(TableFlashCustomDemo.FlashState.on(dials));
        assertTrue(glyphed.dials().directionGlyphs(), "G works independently of directionAware");
        assertFalse(glyphed.dials().directionAware());
        var unGlyphed = TableFlashCustomDemo.glyphKey(glyphed);
        assertFalse(unGlyphed.dials().directionGlyphs());

        var changed = TableFlashCustomDemo.changedKey(TableFlashCustomDemo.FlashState.on(dials));
        assertTrue(changed.dials().onlyIfChanged());
        var unChanged = TableFlashCustomDemo.changedKey(changed);
        assertFalse(unChanged.dials().onlyIfChanged());
    }

    // ─── Window edit laws ────────────────────────────────────────────────────

    @Test
    @DisplayName("+/- keys: widen/narrow the window by exactly ±250ms on the current dials")
    void windowKeys_step() {
        assertEquals(TableFlashCustomDemo.STEP_MS, 250);
        assertEquals(1750, TableFlashCustomDemo.widerWindow(1500));
        assertEquals(1250, TableFlashCustomDemo.narrowerWindow(1500));

        var state = TableFlashCustomDemo.FlashState.on(new TableFlashCustomDemo.Dials(1500, 0,
                TableFlashConfig.Decay.HARD, TableFlashConfig.Scope.CELL, false, false, false, 0, 0));
        var plus = TableFlashCustomDemo.plusKey(state);
        assertTrue(plus.flashOn());
        assertEquals(1750, plus.dials().windowMillis());
        var minus = TableFlashCustomDemo.minusKey(plus);
        assertEquals(1500, minus.dials().windowMillis());
    }

    @Test
    @DisplayName("− key: the window never goes below 250ms (a 0 window cannot exist — validation law)")
    void windowKeys_floorAt250() {
        assertEquals(TableFlashCustomDemo.MIN_WINDOW_MS, 250);
        assertEquals(250, TableFlashCustomDemo.narrowerWindow(250));
        assertEquals(250, TableFlashCustomDemo.narrowerWindow(300));
        var atFloor = TableFlashCustomDemo.minusKey(TableFlashCustomDemo.FlashState.on(
                new TableFlashCustomDemo.Dials(250, 0, TableFlashConfig.Decay.HARD,
                        TableFlashConfig.Scope.CELL, false, false, false, 0, 0)));
        assertEquals(250, atFloor.dials().windowMillis(), "floor holds through the − key");
    }

    // ─── 0-key off / +-restore laws ──────────────────────────────────────────

    @Test
    @DisplayName("0 key: OFF with the current dials preserved as the last preset; " +
            "+ restores ON with exactly those dials")
    void zeroKey_turnsOff_andPlusRestoresLastPreset() {
        var dials = new TableFlashCustomDemo.Dials(1250, 2, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, true, true, true, 500, 1);
        var running = TableFlashCustomDemo.FlashState.on(dials);

        var off = TableFlashCustomDemo.zeroKey(running);
        assertFalse(off.flashOn(), "0 = setUpdateHighlight(null)");
        assertEquals(dials, off.dials(), "the dials ARE the restore preset");

        var restored = TableFlashCustomDemo.plusKey(off);
        assertTrue(restored.flashOn(), "+ while off restores the last preset");
        assertEquals(dials, restored.dials(), "restore-with-last-preset: nothing else moved");
    }

    @Test
    @DisplayName("0 key when already off stays off; − while off does NOT restore (+ is the only restore)")
    void minusKey_whileOff_noRestore() {
        var dials = new TableFlashCustomDemo.Dials(1500, 0, TableFlashConfig.Decay.HARD,
                TableFlashConfig.Scope.CELL, false, false, false, 0, 0);
        var off = TableFlashCustomDemo.zeroKey(TableFlashCustomDemo.FlashState.on(dials));

        var stillOff = TableFlashCustomDemo.zeroKey(off);
        assertFalse(stillOff.flashOn());

        var afterMinus = TableFlashCustomDemo.minusKey(off);
        assertFalse(afterMinus.flashOn(), "− has no current config to narrow — stays off");
        assertEquals(dials, afterMinus.dials(), "presets unmoved");
    }

    // ─── Toggle keys rebuild from scratch, preserving other dials ────────────

    @Test
    @DisplayName("Every toggle key turns the flash back on and preserves all other dials")
    void toggleKeys_ensureOn_andPreserveOtherDials() {
        var dials = new TableFlashCustomDemo.Dials(1250, 1, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, false, false, true, 500, 2);
        var off = TableFlashCustomDemo.zeroKey(TableFlashCustomDemo.FlashState.on(dials));

        var styled = TableFlashCustomDemo.styleKey(off);
        assertTrue(styled.flashOn(), "toggling while off restores the flash");
        assertEquals(2, styled.dials().styleMode(), "cycles onto the next style mode");
        assertEquals(new TableFlashCustomDemo.Dials(1250, 2, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, false, false, true, 500, 2),
                styled.dials(), "every other dial preserved");

        var decayed = TableFlashCustomDemo.decayKey(TableFlashCustomDemo.FlashState.on(dials));
        assertEquals(TableFlashConfig.Decay.AFTERGLOW, decayed.dials().decay());
        assertEquals(1, decayed.dials().styleMode(), "style mode untouched by the decay cycle");
        assertEquals(1250, decayed.dials().windowMillis());

        var scoped = TableFlashCustomDemo.scopeKey(TableFlashCustomDemo.FlashState.on(dials));
        assertEquals(TableFlashConfig.Scope.CELL, scoped.dials().scope(), "ROW cycles back to CELL");
        assertEquals(TableFlashConfig.Decay.FADE, scoped.dials().decay());

        var gapped = TableFlashCustomDemo.gapKey(TableFlashCustomDemo.FlashState.on(dials));
        assertEquals(1000, gapped.dials().minGapMillis(), "500ms cycles ONWARD to 1000 (0→500→1000→0)");
        assertEquals(0, TableFlashCustomDemo.nextMinGap(1000), "and 1000 wraps to 0");

        var reColumned = TableFlashCustomDemo.columnKey(TableFlashCustomDemo.FlashState.on(dials));
        assertEquals(0, reColumned.dials().columnPreset(), "CLEAR ALL cycles back to UNIFORM");
    }

    // ─── EXACT config construction ───────────────────────────────────────────

    @Test
    @DisplayName("buildConfig (mode 0): built-in look — no forced style, no resolver, exact dials")
    void buildConfig_builtin_isBuiltInHardCell() {
        var cfg = TableFlashCustomDemo.buildConfig(TableFlashCustomDemo.initialDials());
        assertEquals(1500, cfg.windowMillis());
        assertEquals(TableFlashConfig.Decay.HARD, cfg.decay());
        assertEquals(TableFlashConfig.Scope.CELL, cfg.scope());
        assertFalse(cfg.directionAware());
        assertFalse(cfg.directionGlyphs());
        assertFalse(cfg.onlyIfChanged());
        assertEquals(0, cfg.minGapMillis());
        assertNull(cfg.forcedStyle());
        assertNull(cfg.resolver());
    }

    @Test
    @DisplayName("buildConfig (mode 1): forced style is EXACTLY black-on-yellow bold cell; " +
            "the other dials ride along verbatim")
    void buildConfig_forced_isExactYellowCell() {
        var dials = new TableFlashCustomDemo.Dials(1000, 1, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, true, true, false, 0, 0);
        var cfg = TableFlashCustomDemo.buildConfig(dials);
        assertEquals(new TextCell(' ', AnsiColor.BLACK, AnsiColor.YELLOW, SGR.BOLD), cfg.forcedStyle(),
                "new TextCell(' ', AnsiColor.BLACK, AnsiColor.YELLOW, SGR.BOLD), verbatim");
        assertNull(cfg.resolver(), "forced mode carries no resolver");
        assertEquals(1000, cfg.windowMillis());
        assertEquals(TableFlashConfig.Decay.FADE, cfg.decay());
        assertEquals(TableFlashConfig.Scope.ROW, cfg.scope());
        assertTrue(cfg.directionAware());
        assertTrue(cfg.directionGlyphs());
        assertEquals(0, cfg.minGapMillis());
    }

    @Test
    @DisplayName("buildConfig (mode 2): resolver installed, no forced style; " +
            "per-column presets never ride INSIDE the global config")
    void buildConfig_pulse_hasResolverOnly() {
        var dials = new TableFlashCustomDemo.Dials(1500, 2, TableFlashConfig.Decay.HARD,
                TableFlashConfig.Scope.CELL, false, false, false, 0, 1);
        var cfg = TableFlashCustomDemo.buildConfig(dials);
        assertNotNull(cfg.resolver());
        assertNull(cfg.forcedStyle());
        assertEquals(1500, cfg.windowMillis());
        assertEquals(0, cfg.minGapMillis());
        assertFalse(cfg.onlyIfChanged());
        // The column preset dial drives setColumnFlash/clearColumnFlash separately —
        // TableFlashConfig has no per-column concept:
        assertFalse(TableFlashCustomDemo.columnPreset(1).isEmpty(),
                "the column dial lives in the preset map applied via setColumnFlash");
    }

    @Test
    @DisplayName("pulseResolver: direction hues at phase 0 — UP bright green, DOWN bright red, " +
            "NONE bright yellow; base background kept; BOLD carried")
    void pulseResolver_directionHues() {
        var resolver = TableFlashCustomDemo.pulseResolver();
        var base = new TextCell('1', AnsiColor.DEFAULT, AnsiColor.BLUE);

        var up = resolver.apply(2, 3, TableFlashConfig.Direction.UP, base, 0.0);
        assertEquals(AnsiColor.BRIGHT_GREEN, up.fg(), "up pulses bright green");
        assertEquals(AnsiColor.BLUE, up.bg(), "background kept from base");
        assertTrue(up.modifiers().contains(SGR.BOLD));
        assertEquals("1", up.character(), "resolver styles the cell, never its text");

        var down = resolver.apply(2, 3, TableFlashConfig.Direction.DOWN, base, 0.0);
        assertEquals(AnsiColor.BRIGHT_RED, down.fg(), "down pulses bright red");
        assertTrue(down.modifiers().contains(SGR.BOLD));

        var none = resolver.apply(2, 3, TableFlashConfig.Direction.NONE, base, 0.0);
        assertEquals(AnsiColor.BRIGHT_YELLOW, none.fg(), "no direction: the yellow pulse");
        assertTrue(none.modifiers().contains(SGR.BOLD));
    }

    @Test
    @DisplayName("pulseResolver: the fg pulses with the flash phase and the tail drops BOLD")
    void pulseResolver_phaseShifts() {
        var resolver = TableFlashCustomDemo.pulseResolver();
        var base = new TextCell('1', AnsiColor.DEFAULT, AnsiColor.BLUE);

        var none = TableFlashConfig.Direction.NONE;
        assertEquals(AnsiColor.BRIGHT_YELLOW, resolver.apply(0, 0, none, base, 0.0).fg());
        assertEquals(AnsiColor.YELLOW, resolver.apply(0, 0, none, base, 0.34).fg(),
                "phase shift: hue steps down past 1/3");
        assertEquals(AnsiColor.WHITE, resolver.apply(0, 0, none, base, 0.67).fg(),
                "tail: plain white pulse");
        assertFalse(resolver.apply(0, 0, none, base, 0.67).modifiers().contains(SGR.BOLD),
                "the pulse dims in the tail (never BLINK — blink-visibility law)");
        assertFalse(resolver.apply(0, 0, none, base, 0.999).modifiers().contains(SGR.BOLD));

        assertTrue(resolver.apply(0, 0, none, base, 0.66).modifiers().contains(SGR.BOLD),
                "BOLD holds under 2/3");

        var up = TableFlashConfig.Direction.UP;
        assertEquals(AnsiColor.GREEN, resolver.apply(0, 0, up, base, 0.5).fg(), "UP hue after the pulse step");
        assertTrue(resolver.apply(0, 0, up, base, 0.5).modifiers().contains(SGR.BOLD));
        assertEquals(AnsiColor.GREEN, resolver.apply(0, 0, up, base, 0.8).fg());
        assertFalse(resolver.apply(0, 0, up, base, 0.8).modifiers().contains(SGR.BOLD));
        var down = TableFlashConfig.Direction.DOWN;
        assertEquals(AnsiColor.RED, resolver.apply(0, 0, down, base, 0.9).fg(), "DOWN hue keeps its color in the tail");

        for (double phase = 0.0; phase < 1.0; phase += 0.07) {
            assertNotNull(resolver.apply(1, 1, TableFlashConfig.Direction.UP, base, phase),
                    "every sampled phase resolves");
        }
    }

    @Test
    @DisplayName("buildConfig round-trips every dial exactly")
    void buildConfig_allDialsRoundtrip() {
        var dials = new TableFlashCustomDemo.Dials(1000, 0, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, true, true, true, 500, 0);
        var cfg = TableFlashCustomDemo.buildConfig(dials);
        assertEquals(1000, cfg.windowMillis());
        assertEquals(TableFlashConfig.Decay.FADE, cfg.decay());
        assertEquals(TableFlashConfig.Scope.ROW, cfg.scope());
        assertTrue(cfg.directionAware());
        assertTrue(cfg.directionGlyphs());
        assertTrue(cfg.onlyIfChanged());
        assertEquals(500, cfg.minGapMillis());
        assertNull(cfg.forcedStyle());
        assertNull(cfg.resolver());
    }

    // ─── Status line laws ────────────────────────────────────────────────────

    @Test
    @DisplayName("statusLine (boot state): exact string listing every key and mode")
    void statusLine_startState_exact() {
        var state = TableFlashCustomDemo.FlashState.on(TableFlashCustomDemo.initialDials());
        assertEquals("win:1500ms S:builtin D:off G:off F:HARD R:CELL O:off L:0ms C:UNIFORM"
                + " | SPACE=tick +/-:win 0:off Ctrl+P/N:move Q:quit",
                TableFlashCustomDemo.statusLine(state));
    }

    @Test
    @DisplayName("statusLine: OFF shows win:OFF; an every-dial-armed state names each current mode")
    void statusLine_offState_andEveryKeyListed() {
        var dials = new TableFlashCustomDemo.Dials(1000, 1, TableFlashConfig.Decay.FADE,
                TableFlashConfig.Scope.ROW, true, true, true, 500, 1);
        var off = TableFlashCustomDemo.zeroKey(TableFlashCustomDemo.FlashState.on(dials));
        String offLine = TableFlashCustomDemo.statusLine(off);
        assertTrue(offLine.startsWith("win:OFF"), "off state says so in the window slot");
        assertTrue(offLine.contains("S:forced"));
        assertTrue(offLine.contains("D:on"));
        assertTrue(offLine.contains("G:on"));
        assertTrue(offLine.contains("F:FADE"));
        assertTrue(offLine.contains("R:ROW"));
        assertTrue(offLine.contains("O:on"));
        assertTrue(offLine.contains("L:500ms"));
        assertTrue(offLine.contains("C:BID/ASK 500ms+LAST 2500ms"));
        assertTrue(offLine.contains("SPACE=tick"));
        assertTrue(offLine.contains("+/-:win"));
        assertTrue(offLine.contains("0:off"));
        assertTrue(offLine.contains("Ctrl+P/N"));
        assertTrue(offLine.contains("Q:quit"));
    }

    // ─── Tick model laws ─────────────────────────────────────────────────────

    @Test
    @DisplayName("20% of ticks re-emit the UNCHANGED text (onlyIfChanged dogfood band)")
    void isReemit_band() {
        assertEquals(0.20, TableFlashCustomDemo.REEMIT_FRACTION, 1e-9);
        assertTrue(TableFlashCustomDemo.isReemit(0.0));
        assertTrue(TableFlashCustomDemo.isReemit(0.199));
        assertFalse(TableFlashCustomDemo.isReemit(0.20));
        assertFalse(TableFlashCustomDemo.isReemit(0.999));
    }

    @Test
    @DisplayName("initialDials: the demo boots ON at 1500ms, built-in, HARD, CELL, everything else off")
    void initialDials_pinBootState() {
        assertEquals(new TableFlashCustomDemo.Dials(1500, 0, TableFlashConfig.Decay.HARD,
                        TableFlashConfig.Scope.CELL, false, false, false, 0, 0),
                TableFlashCustomDemo.initialDials());
    }
}
