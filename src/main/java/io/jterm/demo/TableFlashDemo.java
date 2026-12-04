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
import io.jterm.widget.model.DefaultTableModel;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Table update-highlight demo (Joe, 2026-12-04 review build; feature shipped
 * in Table 5117848). A live market-data table rendered DIRECTLY on the screen
 * (no window machinery): prices tick automatically and every updated cell
 * flashes bold-bright for the configured window, then reverts.
 *
 * <p>RENDER LAW (Joe, 2026-12-04, "doesn't show any data"): the WindowImpl
 * decoration path renders an EMPTY box outside the BBS (contents never laid
 * out), so this demo draws components straight into a ScreenBuffer and copies
 * it to the DefaultScreen every frame — the same shape DefaultTextGUI's
 * updateScreen uses. Main thread does the BLOCKING key read; a 20fps virtual
 * thread renders; the flash-expiry sweeps land via Table's own timer.</p>
 *
 * <ul>
 *   <li>SPACE — burst: tick every price once (whole columns flash)</li>
 *   <li>+ / - — widen / narrow the highlight window by 250ms</li>
 *   <li>0 — toggle the highlight off and back (what "0 = none" looks like)</li>
 *   <li>Q — quit</li>
 *   <li>Ctrl+P / Ctrl+N — move the table cursor (selection identity is
 *       preserved under the flash)</li>
 * </ul>
 *
 * Optional args: [tick-period-ms] [highlight-window-ms].
 */
public class TableFlashDemo {

    private static final long STEP_MS = 250;      // +/- window step
    private static final long DEFAULT_WINDOW = 1500;
    private static final long TICK_PERIOD_MS = 600;
    private static final long REFRESH_FPS_MS = 50; // 20fps render

    private static final String[] TICKERS = {
            "AAPL", "MSFT", "GOOG", "AMZN", "TSLA", "NVDA", "META", "JPM", "V", "AMD"
    };
    private static final double[] BASE = {
            224.10, 412.78, 172.34, 178.22, 248.91, 875.30, 502.66, 198.77, 276.54, 158.90
    };

    /** Prevents instantiation; run the demo via {@link #main(String[])} instead. */
    private TableFlashDemo() {}

    private static String fmt(double price) {
        return String.format("%,10.2f", price);
    }

    private static String statusLine(Table table) {
        long w = table.getUpdateHighlightMillis();
        String window = w == 0 ? "OFF (0)" : w + "ms";
        return " window: " + window + "   |   SPACE=tick   +/- window \u00b1250ms   0=off/on   Ctrl+P/N=move   Q=quit";
    }

    /**
     * Runs the demo.
     *
     * @param args optional [tick-period-ms] [highlight-window-ms]
     * @throws IOException if the terminal cannot be initialized
     */
    public static void main(String[] args) throws IOException {
        long tickPeriodMs = args.length > 0 ? Long.parseLong(args[0]) : TICK_PERIOD_MS;
        long windowMs = args.length > 1 ? Long.parseLong(args[1]) : DEFAULT_WINDOW;

        var terminal = new AnsiTerminal();
        var screen = new DefaultScreen(terminal);
        screen.startScreen();

        var model = new DefaultTableModel("Ticker", "Bid", "Ask", "Last");
        for (int i = 0; i < TICKERS.length; i++) {
            model.addRow(TICKERS[i], fmt(BASE[i]), fmt(BASE[i] + 0.02), fmt(BASE[i]));
        }
        var table = new Table(model);
        table.setUpdateHighlightMillis(windowMs);
        table.setColumnAlignment(1, Table.Alignment.RIGHT);
        table.setColumnAlignment(2, Table.Alignment.RIGHT);
        table.setColumnAlignment(3, Table.Alignment.RIGHT);
        table.setFocused(true); // selection colors + Ctrl+P/N belong to the table

        var statusText = new String[]{statusLine(table)};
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
                    g.drawString(1, 0, " Table Update Highlight Demo ",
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
                switch (ks.character()) {
                    case ' ' -> burstTick(model);
                    case '+' -> {
                        long w = table.getUpdateHighlightMillis() == 0 ? DEFAULT_WINDOW
                                : table.getUpdateHighlightMillis() + STEP_MS;
                        table.setUpdateHighlightMillis(w);
                        statusText[0] = statusLine(table);
                    }
                    case '-', '_' -> {
                        long w = table.getUpdateHighlightMillis() == 0 ? 0
                                : table.getUpdateHighlightMillis() - STEP_MS;
                        table.setUpdateHighlightMillis(w);
                        statusText[0] = statusLine(table);
                    }
                    case '0' -> {
                        long w = table.getUpdateHighlightMillis() == 0 ? DEFAULT_WINDOW : 0;
                        table.setUpdateHighlightMillis(w);
                        statusText[0] = statusLine(table);
                    }
                    case 'q', 'Q' -> run[0] = false;
                    default -> { /* ignore */ }
                }
            }
        } finally {
            run[0] = false;
            screen.stopScreen();
        }
    }

    /** One price moves on one row (the market-data pattern). */
    private static void tickRandom(DefaultTableModel model) {
        var rng = ThreadLocalRandom.current();
        int row = rng.nextInt(model.getRowCount());
        int col = 1 + rng.nextInt(3); // Bid / Ask / Last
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
}
