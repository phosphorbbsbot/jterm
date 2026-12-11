package io.jterm.demo;

import io.jterm.core.AnsiTerminal;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.core.input.KeyStroke;
import io.jterm.core.input.KeyType;
import io.jterm.graphics.TextGraphics;
import io.jterm.screen.DefaultScreen;
import io.jterm.screen.ScreenBuffer;
import io.jterm.style.AnsiColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.style.ThemeManager;
import io.jterm.widget.Table;
import io.jterm.widget.TableFlashConfig;
import io.jterm.widget.model.DefaultTableModel;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * LIVE-TUNABLE table flash showcase (Card 4 of the 2026-12-11 table-flash
 * sprint — Joe: "see it in action"). The same 10-ticker Bid/Ask/Last market
 * table as {@link TableFlashDemo}, rendered DIRECTLY on the screen, but every
 * flash customization from {@link TableFlashConfig} is tunable while it runs:
 * style modes (built-in ladder → forced black-on-yellow → a phase-pulsing
 * resolver), direction awareness + glyphs, decay shapes, cell/row scope,
 * change-only stamping, a rate limit, per-column window presets, and the
 * window itself.
 *
 * <p>RENDER LAW (commit 348b6ca, Joe 2026-12-04 "doesn't show any data"): NO
 * WindowImpl machinery — the demo draws components straight into a
 * {@link ScreenBuffer} and copies it to the {@link DefaultScreen} every frame
 * (20fps, same shape as DefaultTextGUI's updateScreen copy path); the main
 * thread does the BLOCKING key read and the table gets first refusal
 * (Ctrl+P/N navigation).</p>
 *
 * <p>Keys (the bottom status line lists them all, with the current mode of
 * each):</p>
 *
 * <table border="1">
 *   <caption>Live keys</caption>
 *   <tr><th>Key</th><th>Action</th></tr>
 *   <tr><td>SPACE</td><td>burst: tick a coin-flip subset of every price</td></tr>
 *   <tr><td>S</td><td>cycle STYLE MODE: built-in ladder → forced yellow-bg TextCell
 *       (new {@code TextCell(' ', AnsiColor.BLACK, AnsiColor.YELLOW, SGR.BOLD)}) →
 *       custom resolver pulsing the fg with the flash phase (direction-aware hues)</td></tr>
 *   <tr><td>D</td><td>toggle directionAware ON/OFF — turning it ON auto-enables
 *       directionGlyphs so ▲/▼ appear</td></tr>
 *   <tr><td>G</td><td>toggle directionGlyphs independently</td></tr>
 *   <tr><td>F</td><td>cycle decay HARD → FADE → AFTERGLOW → HARD</td></tr>
 *   <tr><td>R</td><td>toggle scope CELL ↔ ROW</td></tr>
 *   <tr><td>O</td><td>toggle onlyIfChanged — ~20% of ticks re-emit the UNCHANGED
 *       text (a quote feed's lazy re-emits), so stamp-through vs skip is visible</td></tr>
 *   <tr><td>L</td><td>cycle min-gap 0 → 500 → 1000 → 0 ms</td></tr>
 *   <tr><td>C</td><td>cycle per-column presets: UNIFORM (clear cols 1-3) →
 *       BID/ASK 500ms + LAST 2500ms (per-column Builders) → CLEAR ALL → UNIFORM</td></tr>
 *   <tr><td>+ / -</td><td>widen/narrow the window ±250ms (never below 250);
 *       while off, + restores the last preset</td></tr>
 *   <tr><td>0</td><td>flash OFF ({@code setUpdateHighlight(null)}); + brings it back</td></tr>
 *   <tr><td>Ctrl+P / Ctrl+N</td><td>move the table cursor (table first refusal)</td></tr>
 *   <tr><td>Q</td><td>quit</td></tr>
 * </table>
 *
 * <p>Every key rebuilds the instance config THROUGH
 * {@link TableFlashConfig.Builder} from scratch (other dials preserved) and
 * re-installs it via {@link Table#setUpdateHighlight(TableFlashConfig)} — the
 * demo dogfoods the live API. Optional args: [tick-period-ms]
 * [highlight-window-ms]. Run:</p>
 *
 * <pre>
 *   mvn -q compile &amp;&amp; java -cp target/classes io.jterm.demo.TableFlashCustomDemo [tick-period-ms] [highlight-window-ms]
 * </pre>
 */
public class TableFlashCustomDemo {

    static final long STEP_MS = 250;              // +/- window step
    static final long MIN_WINDOW_MS = 250;        // the window never goes below this
    static final long DEFAULT_WINDOW_MS = 1500;
    static final long TICK_PERIOD_MS = 600;
    static final long REFRESH_FPS_MS = 50;        // 20fps render
    static final double REEMIT_FRACTION = 0.20;   // ~20% of ticks re-emit unchanged text

    /** Phase breakpoints of the pulse resolver (plan ladder steps: 1/3 + 2/3). */
    private static final double PULSE_STEP1 = 1.0 / 3;
    private static final double PULSE_STEP2 = 2.0 / 3;

    /** Forced style for mode 1 (the plan's exact cell). */
    private static final TextCell FORCED_STYLE = new TextCell(' ', AnsiColor.BLACK, AnsiColor.YELLOW, SGR.BOLD);

    private static final String[] TICKERS = {
            "AAPL", "MSFT", "GOOG", "AMZN", "TSLA", "NVDA", "META", "JPM", "V", "AMD"
    };
    private static final double[] BASE = {
            224.10, 412.78, 172.34, 178.22, 248.91, 875.30, 502.66, 198.77, 276.54, 158.90
    };

    /** Prevents instantiation; run the demo via {@link #main(String[])} instead. */
    private TableFlashCustomDemo() {}

    // ─── Pure decision state (package-private for the law tests) ────────────

    /** One immutable snapshot of every live dial. While the flash is off,
     * the dials ARE the last preset that + restores. */
    record Dials(long windowMillis, int styleMode, TableFlashConfig.Decay decay,
                 TableFlashConfig.Scope scope, boolean directionAware,
                 boolean directionGlyphs, boolean onlyIfChanged,
                 long minGapMillis, int columnPreset) {}

    /** Flash on/off plus the dials. */
    record FlashState(boolean flashOn, Dials dials) {
        static FlashState on(Dials dials) {
            return new FlashState(true, dials);
        }
    }

    /** The demo boots ON: 1500ms window, built-in look, HARD, CELL, everything else off. */
    static Dials initialDials() {
        return new Dials(DEFAULT_WINDOW_MS, 0, TableFlashConfig.Decay.HARD,
                TableFlashConfig.Scope.CELL, false, false, false, 0, 0);
    }

    // ── Cycle decision functions ────────────────────────────────────────────

    /** S key: built-in → forced → pulse → built-in. */
    static int nextStyleMode(int mode) {
        return (mode + 1) % 3;
    }

    static String styleModeName(int mode) {
        return switch (mode) {
            case 1 -> "forced";
            case 2 -> "pulse";
            default -> "builtin";
        };
    }

    /** F key: HARD → FADE → AFTERGLOW → HARD. */
    static TableFlashConfig.Decay nextDecay(TableFlashConfig.Decay decay) {
        return switch (decay) {
            case HARD -> TableFlashConfig.Decay.FADE;
            case FADE -> TableFlashConfig.Decay.AFTERGLOW;
            case AFTERGLOW -> TableFlashConfig.Decay.HARD;
        };
    }

    /** R key: CELL ↔ ROW. */
    static TableFlashConfig.Scope nextScope(TableFlashConfig.Scope scope) {
        return scope == TableFlashConfig.Scope.CELL
                ? TableFlashConfig.Scope.ROW : TableFlashConfig.Scope.CELL;
    }

    /** L key: 0 → 500 → 1000 → 0 ms. */
    static long nextMinGap(long gapMillis) {
        return gapMillis == 0 ? 500 : gapMillis == 500 ? 1000 : 0;
    }

    /** C key: UNIFORM → BID/ASK+LAST → CLEAR ALL → UNIFORM. */
    static int nextColumnPreset(int which) {
        return (which + 1) % 3;
    }

    static String columnPresetName(int which) {
        return switch (which) {
            case 1 -> "BID/ASK 500ms+LAST 2500ms";
            case 2 -> "CLEAR ALL";
            default -> "UNIFORM";
        };
    }

    /**
     * The per-column override map for a preset: bid/ask get the FAST 500ms
     * window, last the SLOW 2500ms window with the FADE decay (a market-data
     * quote ages into a slow fade). UNIFORM and CLEAR ALL clear every column.
     * A 0 window cannot exist — the validation law — so presets only carry
     * real positive windows.
     */
    static Map<Integer, TableFlashConfig.ColumnFlash> columnPreset(int which) {
        if (which != 1) {
            return Map.of(); // UNIFORM and CLEAR ALL: no per-column overrides
        }
        var fast = new TableFlashConfig.ColumnFlash.Builder().windowMillis(500).build();
        var slow = new TableFlashConfig.ColumnFlash.Builder()
                .windowMillis(2500).decay(TableFlashConfig.Decay.FADE).build();
        return Map.of(1, fast, 2, fast, 3, slow);
    }

    // ── Toggle decision functions ───────────────────────────────────────────

    /**
     * D key: flips directionAware; turning it ON auto-enables directionGlyphs
     * (so ▲/▼ appear at once). Turning OFF leaves the glyphs dial alone —
     * glyphs are an independent knob (G).
     */
    static boolean[] toggleDirectionAware(boolean awareOn, boolean glyphsOn) {
        boolean nowOn = !awareOn;
        return new boolean[]{nowOn, nowOn || glyphsOn};
    }

    /** G key: glyphs flip independently of direction awareness. */
    static boolean toggleGlyphs(boolean glyphsOn) {
        return !glyphsOn;
    }

    /** O key: change-only stamping flips. */
    static boolean toggleOnlyIfChanged(boolean onlyIfChanged) {
        return !onlyIfChanged;
    }

    // ── Window edit decision functions ──────────────────────────────────────

    /** + key: widen the window by 250ms. */
    static long widerWindow(long windowMillis) {
        return windowMillis + STEP_MS;
    }

    /** − key: narrow the window by 250ms, never below 250 (a 0 window cannot
     * exist — the validation law — so OFF is expressed by the 0 key, never
     * by narrowing to zero). */
    static long narrowerWindow(long windowMillis) {
        return Math.max(MIN_WINDOW_MS, windowMillis - STEP_MS);
    }

    // ── Key state transitions ───────────────────────────────────────────────

    /** Toggle keys turn the flash back on when off (the dials are the last preset). */
    private static FlashState ensureOn(FlashState state) {
        return state.flashOn() ? state : FlashState.on(state.dials());
    }

    static FlashState styleKey(FlashState state) {
        return FlashState.on(withStyleMode(ensureOn(state).dials(),
                nextStyleMode(state.dials().styleMode())));
    }

    static FlashState directionKey(FlashState state) {
        var dials = ensureOn(state).dials();
        boolean[] awareGlyphs = toggleDirectionAware(dials.directionAware(), dials.directionGlyphs());
        return FlashState.on(withDirection(dials, awareGlyphs[0], awareGlyphs[1]));
    }

    static FlashState glyphKey(FlashState state) {
        return FlashState.on(withGlyphs(ensureOn(state).dials(),
                toggleGlyphs(state.dials().directionGlyphs())));
    }

    static FlashState decayKey(FlashState state) {
        return FlashState.on(withDecay(ensureOn(state).dials(),
                nextDecay(state.dials().decay())));
    }

    static FlashState scopeKey(FlashState state) {
        return FlashState.on(withScope(ensureOn(state).dials(),
                nextScope(state.dials().scope())));
    }

    static FlashState changedKey(FlashState state) {
        return FlashState.on(withOnlyIfChanged(ensureOn(state).dials(),
                toggleOnlyIfChanged(state.dials().onlyIfChanged())));
    }

    static FlashState gapKey(FlashState state) {
        return FlashState.on(withMinGap(ensureOn(state).dials(),
                nextMinGap(state.dials().minGapMillis())));
    }

    static FlashState columnKey(FlashState state) {
        return FlashState.on(withColumnPreset(ensureOn(state).dials(),
                nextColumnPreset(state.dials().columnPreset())));
    }

    /** + key: while ON widen the window; while OFF restore the last preset. */
    static FlashState plusKey(FlashState state) {
        if (!state.flashOn()) {
            return FlashState.on(state.dials());
        }
        return FlashState.on(withWindow(state.dials(), widerWindow(state.dials().windowMillis())));
    }

    /** − key: while ON narrow to the 250ms floor; while OFF a no-op (+ is the
     * only restore path). */
    static FlashState minusKey(FlashState state) {
        if (!state.flashOn()) {
            return state;
        }
        return FlashState.on(withWindow(state.dials(), narrowerWindow(state.dials().windowMillis())));
    }

    /** 0 key: OFF — the current dials become the last preset + restores. */
    static FlashState zeroKey(FlashState state) {
        return new FlashState(false, state.dials());
    }

    private static Dials withWindow(Dials d, long windowMillis) {
        return new Dials(windowMillis, d.styleMode(), d.decay(), d.scope(),
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withStyleMode(Dials d, int styleMode) {
        return new Dials(d.windowMillis(), styleMode, d.decay(), d.scope(),
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withDecay(Dials d, TableFlashConfig.Decay decay) {
        return new Dials(d.windowMillis(), d.styleMode(), decay, d.scope(),
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withScope(Dials d, TableFlashConfig.Scope scope) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), scope,
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withDirection(Dials d, boolean directionAware, boolean directionGlyphs) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), d.scope(),
                directionAware, directionGlyphs, d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withGlyphs(Dials d, boolean directionGlyphs) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), d.scope(),
                d.directionAware(), directionGlyphs, d.onlyIfChanged(),
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withOnlyIfChanged(Dials d, boolean onlyIfChanged) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), d.scope(),
                d.directionAware(), d.directionGlyphs(), onlyIfChanged,
                d.minGapMillis(), d.columnPreset());
    }

    private static Dials withMinGap(Dials d, long minGapMillis) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), d.scope(),
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                minGapMillis, d.columnPreset());
    }

    private static Dials withColumnPreset(Dials d, int columnPreset) {
        return new Dials(d.windowMillis(), d.styleMode(), d.decay(), d.scope(),
                d.directionAware(), d.directionGlyphs(), d.onlyIfChanged(),
                d.minGapMillis(), columnPreset);
    }

    // ── EXACT config construction (every key rebuilds from scratch) ─────────

    /**
     * Builds the EXACT flash config for a dial snapshot, through the real
     * {@link TableFlashConfig.Builder} (the demo dogfoods the API). Style
     * mode 1 forces the plan's black-on-yellow bold cell; mode 2 installs the
     * phase-pulsing resolver; mode 0 leaves both unset (the built-in ladder).
     * Per-column presets are NOT part of the global config — they go through
     * {@link Table#setColumnFlash(int, TableFlashConfig.ColumnFlash)}.
     */
    static TableFlashConfig buildConfig(Dials dials) {
        var builder = new TableFlashConfig.Builder()
                .windowMillis(dials.windowMillis())
                .decay(dials.decay())
                .scope(dials.scope())
                .directionAware(dials.directionAware())
                .directionGlyphs(dials.directionGlyphs())
                .onlyIfChanged(dials.onlyIfChanged())
                .minGapMillis(dials.minGapMillis());
        switch (dials.styleMode()) {
            case 1 -> builder.forcedStyle(FORCED_STYLE);
            case 2 -> builder.resolver(pulseResolver());
            default -> { /* built-in ladder */ }
        }
        return builder.build();
    }

    /**
     * Mode 2's custom resolver: a pulsing fg that SHIFTS with the flash phase
     * (bright 1/3 → mid hue → plain tail). Direction-aware hues: UP pulses
     * green, DOWN pulses red, NONE pulses yellow; the tail (post 2/3) drops
     * BOLD, dimming the pulse (never BLINK — blink-visibility law). The base
     * cell's background and text ride along untouched.
     */
    static TableFlashConfig.FlashStyle pulseResolver() {
        return (row, col, direction, base, phase) -> {
            AnsiColor fg = switch (direction) {
                case UP -> phase < PULSE_STEP1 ? AnsiColor.BRIGHT_GREEN : AnsiColor.GREEN;
                case DOWN -> phase < PULSE_STEP1 ? AnsiColor.BRIGHT_RED : AnsiColor.RED;
                default -> phase >= PULSE_STEP2 ? AnsiColor.WHITE
                        : phase >= PULSE_STEP1 ? AnsiColor.YELLOW
                        : AnsiColor.BRIGHT_YELLOW;
            };
            TextCell styled = base.withForeground(fg);
            return phase >= PULSE_STEP2
                    ? styled.withoutModifier(SGR.BOLD)
                    : styled.withModifier(SGR.BOLD);
        };
    }

    // ── Status line ─────────────────────────────────────────────────────────

    /** The bottom line: every key and the current mode of each. */
    static String statusLine(FlashState state) {
        var d = state.dials();
        return "win:" + (state.flashOn() ? d.windowMillis() + "ms" : "OFF")
                + " S:" + styleModeName(d.styleMode())
                + " D:" + (d.directionAware() ? "on" : "off")
                + " G:" + (d.directionGlyphs() ? "on" : "off")
                + " F:" + d.decay()
                + " R:" + d.scope()
                + " O:" + (d.onlyIfChanged() ? "on" : "off")
                + " L:" + d.minGapMillis() + "ms"
                + " C:" + columnPresetName(d.columnPreset())
                + " | SPACE=tick +/-:win 0:off Ctrl+P/N:move Q:quit";
    }

    // ── Tick model ──────────────────────────────────────────────────────────

    /**
     * The onlyIfChanged dogfood: ~20% of ticks RE-EMIT the cell's unchanged
     * text (a quote feed's lazy re-emits — {@code setValueAt} fires
     * CELLS_CHANGED regardless), while 80% step a real price. With O off, the
     * re-emits stamp and flash like everything else; with O on, they skip.
     */
    static boolean isReemit(double roll) {
        return roll < REEMIT_FRACTION;
    }

    /** One cell moves on one row (the market-data pattern), sometimes as a lazy re-emit. */
    private static void tickRandom(DefaultTableModel model) {
        var rng = ThreadLocalRandom.current();
        int row = rng.nextInt(model.getRowCount());
        int col = 1 + rng.nextInt(3); // Bid / Ask / Last
        if (isReemit(rng.nextDouble())) {
            model.setValueAt(row, col, model.getValueAt(row, col)); // unchanged text, event still fires
            return;
        }
        step(model, row, col, rng.nextDouble(-0.45, 0.45));
    }

    /** Every price steps a coin-flip subset — a burst across the columns. */
    private static void burstTick(DefaultTableModel model) {
        var rng = ThreadLocalRandom.current();
        for (int row = 0; row < model.getRowCount(); row++) {
            for (int col = 1; col <= 3; col++) {
                if (rng.nextBoolean()) {
                    step(model, row, col, rng.nextDouble(-0.3, 0.3));
                }
            }
        }
    }

    /** Applies a price delta to one cell (col 0 is the ticker, never moves). */
    private static void step(DefaultTableModel model, int row, int col, double delta) {
        String text = model.getValueAt(row, col).replace(",", "").trim();
        double price;
        try {
            price = Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return;
        }
        price = Math.max(1.0, price + delta);
        model.setValueAt(row, col, fmt(price));
    }

    private static String fmt(double price) {
        return String.format("%,10.2f", price);
    }

    /** Installs the preset's per-column overrides (absent columns clear). */
    private static void applyColumnPreset(Table table, int which) {
        var preset = columnPreset(which);
        for (int col = 1; col <= 3; col++) {
            var cf = preset.get(col);
            if (cf != null) {
                table.setColumnFlash(col, cf);
            } else {
                table.clearColumnFlash(col);
            }
        }
    }

    // ── The demo proper (348b6ca render law: direct ScreenBuffer, no windows) ──

    /**
     * Runs the demo.
     *
     * @param args optional [tick-period-ms] [highlight-window-ms]
     * @throws IOException if the terminal cannot be initialized
     */
    public static void main(String[] args) throws IOException {
        long tickPeriodMs = args.length > 0 ? Long.parseLong(args[0]) : TICK_PERIOD_MS;
        long windowMs = args.length > 1 && Long.parseLong(args[1]) >= MIN_WINDOW_MS
                ? Long.parseLong(args[1]) : DEFAULT_WINDOW_MS;

        var terminal = new AnsiTerminal();
        var screen = new DefaultScreen(terminal);
        screen.startScreen();

        var model = new DefaultTableModel("Ticker", "Bid", "Ask", "Last");
        for (int i = 0; i < TICKERS.length; i++) {
            model.addRow(TICKERS[i], fmt(BASE[i]), fmt(BASE[i] + 0.02), fmt(BASE[i]));
        }
        var table = new Table(model);
        var flashState = new FlashState[]{FlashState.on(withWindow(initialDials(), windowMs))};
        table.setUpdateHighlight(buildConfig(flashState[0].dials()));
        applyColumnPreset(table, flashState[0].dials().columnPreset());
        table.setColumnAlignment(1, Table.Alignment.RIGHT);
        table.setColumnAlignment(2, Table.Alignment.RIGHT);
        table.setColumnAlignment(3, Table.Alignment.RIGHT);
        table.setFocused(true); // selection colors + Ctrl+P/N belong to the table

        var statusText = new String[]{statusLine(flashState[0])};
        var run = new boolean[]{true};

        // ── Render thread: full frame every refresh tick ────────────────────
        Thread renderer = Thread.ofVirtual().name("frame-renderer").unstarted(() -> {
            try {
                while (run[0]) {
                    var size = screen.getTerminalSize();
                    var theme = ThemeManager.active();
                    var buf = new ScreenBuffer(size,
                            new TextCell(' ', theme.foreground(), theme.background()));
                    var g = new TextGraphics(buf);
                    // Title bar
                    g.fillRectangle(0, 0, size.columns(), 1,
                            new TextCell(' ', AnsiColor.WHITE, AnsiColor.BLUE, SGR.BOLD));
                    g.drawString(1, 0, " Table Flash Customization Demo ",
                            new TextCell(' ', AnsiColor.WHITE, AnsiColor.BLUE, SGR.BOLD));
                    // Status line
                    g.drawString(0, size.rows() - 1, statusText[0],
                            new TextCell(' ', AnsiColor.BRIGHT_GREEN, theme.background()));
                    // The table fills the rest of the viewport — drawn through a
                    // sub-graphics at its bounds, exactly how updateScreen wraps
                    // window draws (a direct draw ignores the component position).
                    var tableBounds = new TerminalSize(size.columns(), size.rows() - 2);
                    table.setBounds(TerminalPosition.TOP_LEFT, tableBounds);
                    var tableG = io.jterm.graphics.TextGraphicsExtensions.subGraphics(
                            g, new TerminalPosition(0, 1), tableBounds);
                    table.draw(tableG);
                    // Push the frame (updateScreen's copy path, minus windows)
                    if (screen instanceof DefaultScreen ds) {
                        ds.getBackBuffer().copyFrom(buf);
                    } else {
                        for (int r = 0; r < size.rows(); r++) {
                            for (int c = 0; c < size.columns(); c++) {
                                screen.setCell(c, r, buf.getCell(c, r));
                            }
                        }
                    }
                    screen.refresh();
                    Thread.sleep(REFRESH_FPS_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // Dead terminal (window closed): drop out; main's finally stops.
                run[0] = false;
            }
        });
        renderer.setDaemon(true);
        renderer.start();

        // ── Price ticker thread ─────────────────────────────────────────────
        Thread ticker = Thread.ofVirtual().name("price-ticker").unstarted(() -> {
            try {
                while (run[0]) {
                    Thread.sleep(tickPeriodMs);
                    tickRandom(model);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        ticker.setDaemon(true);
        ticker.start();

        // ── Main thread: blocking key read (raw-mode tty) ───────────────────
        try {
            while (run[0]) {
                KeyStroke ks = terminal.readInput();
                if (ks == null) {
                    continue;
                }
                // Table gets first refusal (Ctrl+P/N navigation), then demo keys.
                if (table.handleKeyStroke(ks)) {
                    continue;
                }
                if (ks.type() != KeyType.CHARACTER) {
                    continue;
                }
                boolean rewire = false;
                switch (ks.character()) {
                    case ' ' -> burstTick(model);
                    case 'S', 's' -> {
                        flashState[0] = styleKey(flashState[0]);
                        rewire = true;
                    }
                    case 'D', 'd' -> {
                        flashState[0] = directionKey(flashState[0]);
                        rewire = true;
                    }
                    case 'G', 'g' -> {
                        flashState[0] = glyphKey(flashState[0]);
                        rewire = true;
                    }
                    case 'F', 'f' -> {
                        flashState[0] = decayKey(flashState[0]);
                        rewire = true;
                    }
                    case 'R', 'r' -> {
                        flashState[0] = scopeKey(flashState[0]);
                        rewire = true;
                    }
                    case 'O', 'o' -> {
                        flashState[0] = changedKey(flashState[0]);
                        rewire = true;
                    }
                    case 'L', 'l' -> {
                        flashState[0] = gapKey(flashState[0]);
                        rewire = true;
                    }
                    case 'C', 'c' -> {
                        flashState[0] = columnKey(flashState[0]);
                        rewire = true;
                    }
                    case '+' -> {
                        flashState[0] = plusKey(flashState[0]);
                        rewire = true;
                    }
                    case '-', '_' -> {
                        flashState[0] = minusKey(flashState[0]);
                        rewire = true;
                    }
                    case '0' -> {
                        flashState[0] = zeroKey(flashState[0]);
                        rewire = true;
                    }
                    case 'q', 'Q' -> run[0] = false;
                    default -> { /* ignore */ }
                }
                // Every toggle rebuilds the instance config from scratch
                // (other dials preserved) and re-installs it through the
                // real API — the demo dogfoods TableFlashConfig end to end.
                if (rewire) {
                    table.setUpdateHighlight(flashState[0].flashOn()
                            ? buildConfig(flashState[0].dials()) : null);
                    if (flashState[0].flashOn()) {
                        applyColumnPreset(table, flashState[0].dials().columnPreset());
                    }
                    statusText[0] = statusLine(flashState[0]);
                }
            }
        } finally {
            run[0] = false;
            screen.stopScreen();
        }
    }
}
