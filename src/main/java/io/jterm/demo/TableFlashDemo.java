package io.jterm.demo;

import io.jterm.core.AnsiTerminal;
import io.jterm.core.input.KeyStroke;
import io.jterm.core.input.KeyType;
import io.jterm.screen.DefaultScreen;
import io.jterm.layout.BorderLayout;
import io.jterm.layout.LinearLayout;
import io.jterm.style.AnsiColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.widget.Label;
import io.jterm.widget.Panel;
import io.jterm.widget.Separator;
import io.jterm.widget.Table;
import io.jterm.widget.model.DefaultTableModel;
import io.jterm.window.DefaultTextGUI;
import io.jterm.window.WindowHint;
import io.jterm.window.WindowImpl;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Table update-highlight demo (Joe, 2026-12-04 review build; feature shipped
 * in Table 5117848). A live market-data table: prices tick automatically and
 * every updated cell flashes bold-bright for the configured window, then
 * reverts. Watch the Bid/Ask/Last columns pop and settle.
 *
 * <ul>
 *   <li>SPACE — burst: tick every price once (see whole columns flash)</li>
 *   <li>+ / - — widen / narrow the highlight window by 250ms</li>
 *   <li>0 — toggle the highlight off and back (what "0 = none" looks like)</li>
 *   <li>Q — quit</li>
 *   <li>Ctrl+P / Ctrl+N — move the table cursor (selection identity is
 *       preserved under the flash: the highlighted cell keeps its selection
 *       background)</li>
 * </ul>
 *
 * Optional args: [tick-period-ms] [highlight-window-ms].
 */
public class TableFlashDemo {

    private static final long STEP_MS = 250;      // +/- window step
    private static final long DEFAULT_WINDOW = 1500;
    private static final long TICK_PERIOD_MS = 600;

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
        var gui = new DefaultTextGUI(screen);
        gui.getScreen().startScreen();

        var model = new DefaultTableModel("Ticker", "Bid", "Ask", "Last");
        for (int i = 0; i < TICKERS.length; i++) {
            model.addRow(TICKERS[i], fmt(BASE[i]), fmt(BASE[i] + 0.02), fmt(BASE[i]));
        }
        var table = new Table(model);
        table.setUpdateHighlightMillis(windowMs);
        table.setColumnAlignment(1, Table.Alignment.RIGHT);
        table.setColumnAlignment(2, Table.Alignment.RIGHT);
        table.setColumnAlignment(3, Table.Alignment.RIGHT);
        var status = new Label(statusLine(table));
        var run = new boolean[]{true};

        var window = new WindowImpl("Table Update Highlight Demo") {
            @Override
            public boolean handleKeyStroke(KeyStroke ks) {
                if (ks.type() == KeyType.CHARACTER) {
                    switch (ks.character()) {
                        case ' ' -> {
                            burstTick(model);
                            return true;
                        }
                        case '+' -> {
                            long w = table.getUpdateHighlightMillis() == 0 ? DEFAULT_WINDOW
                                    : table.getUpdateHighlightMillis() + STEP_MS;
                            table.setUpdateHighlightMillis(w);
                            status.setText(statusLine(table));
                            return true;
                        }
                        case '-', '_' -> {
                            long w = table.getUpdateHighlightMillis() == 0 ? 0
                                    : table.getUpdateHighlightMillis() - STEP_MS;
                            table.setUpdateHighlightMillis(w);
                            status.setText(statusLine(table));
                            return true;
                        }
                        case '0' -> {
                            long w = table.getUpdateHighlightMillis() == 0 ? DEFAULT_WINDOW : 0;
                            table.setUpdateHighlightMillis(w);
                            status.setText(statusLine(table));
                            return true;
                        }
                        case 'q', 'Q' -> {
                            run[0] = false;
                            gui.stopRunning(); // exits runEventLoop BELOW
                            return true;
                        }
                        default -> { /* fall through: not consumed */ }
                    }
                }
                return super.handleKeyStroke(ks);
            }
        };

        var content = window.getContents();
        content.setLayoutManager(new BorderLayout());

        var title = new Label(" Table Update Highlight Demo ",
                new TextCell(' ', AnsiColor.WHITE, AnsiColor.BLUE, SGR.BOLD));
        content.addComponent(title, new BorderLayout.BorderLayoutData(BorderLayout.Region.NORTH));

        var center = new Panel(new LinearLayout(LinearLayout.Direction.VERTICAL));
        center.addComponent(new Label(" Updated cells flash bold-bright for the window, then revert."));
        center.addComponent(table);
        center.addComponent(new Separator(false));
        center.addComponent(status);
        content.addComponent(center, new BorderLayout.BorderLayoutData(BorderLayout.Region.CENTER));

        gui.addWindow(window);
        window.setFocusedComponent(table);
        gui.updateScreen();

        // Background price ticker: mutates one price per tick; each setValueAt
        // fires CELLS_CHANGED and stamps the flash. No structural changes —
        // single-cell String swaps racing the draw loop only ever hand the
        // renderer a fresh or stale string (no iterators involved). Daemon so
        // a terminal teardown cannot strand the JVM.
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

        try {
            // THE full-screen-app entry point (do NOT hand-pump): processInput()
            // is a POLL — a false return means "no key pending", never "quit".
            // A while(processInput()) pump therefore exits the instant the user
            // touches nothing (HelloWorld's loop carries the same latent bug).
            // runEventLoop drains input with frame coalescing, renders once per
            // iteration, and repaints on component invalidation — which is how
            // the ticker thread's model mutations and the flash expiry sweeps
            // reach the screen without any input.
            gui.runEventLoop();
        } finally {
            run[0] = false;
            gui.close();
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
