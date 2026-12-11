package io.jterm.widget;

import io.jterm.animation.AnimationTimer;
import io.jterm.core.TerminalPosition;
import io.jterm.core.TerminalSize;
import io.jterm.core.input.KeyType;
import io.jterm.graphics.TextGraphics;
import io.jterm.style.AnsiColor;
import io.jterm.style.Color;
import io.jterm.style.RgbColor;
import io.jterm.style.SGR;
import io.jterm.style.TextCell;
import io.jterm.style.ThemeManager;
import io.jterm.util.Symbols;
import io.jterm.util.TerminalTextUtils;
import io.jterm.widget.model.DefaultTableModel;
import io.jterm.widget.model.TableModel;
import io.jterm.widget.model.TableModelEvent;
import io.jterm.widget.model.TableModelEventType;
import io.jterm.widget.model.TableModelListener;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Column/row table with headers and scrolling. */
public class Table extends AbstractComponent implements TableModelListener {

    /**
     * Per-row style override, evaluated at draw time. Return a TextCell whose
     * character/fg/bg are placeholder values — only its SGR modifiers are used
     * (colors stay theme-driven). The selected+focused row ignores the provider
     * so selection styling always wins. Null entries fall back to theme style.
     */
    public interface RowStyle {
        /** Styles one table row.
         *
         * @param row the row index being rendered
         * @return the styled cell (any unstyled cells keep theme defaults),
         *         or {@code null} to fall back to the theme style entirely
         */
        io.jterm.style.TextCell apply(int row);
    }

    private RowStyle rowStyleProvider;

    /**
     * Installs a per-row style provider (e.g. bold for unread BBS threads,
     * dim for old ones) or clears it with null.
     *
     * @param provider per-row style source, or {@code null} to clear
     */
    public void setRowStyleProvider(RowStyle provider) {
        this.rowStyleProvider = provider;
        invalidate();
    }
    private TableModel model;
    private volatile int selectedRow = 0;
    private volatile int scrollOffset = 0;
    private volatile int[] columnWidths;

    /**
     * Per-column width constraints. All fields optional ({@code null} = unset);
     * when set they override the content-based auto-sizing for that column.
     *
     * @param pct    exact width as percent of usable width (0 exclusive, 100 inclusive)
     * @param minChars absolute minimum width in characters
     * @param minPct   minimum width as percent of usable width
     * @param maxChars absolute maximum width in characters
     * @param maxPct   maximum width as percent of usable width
     */
    private record WidthConstraint(Double pct, Integer minChars, Double minPct,
                                   Integer maxChars, Double maxPct) {
        boolean isEmpty() {
            return pct == null && minChars == null && minPct == null
                    && maxChars == null && maxPct == null;
        }
    }

    /** Per-column width constraints; null entries or null array = auto-sizing. */
    private volatile WidthConstraint[] columnWidthConstraints;

    /** Per-column alignment array; defaults to {@code LEFT} for all columns. */
    private Alignment[] columnAlignments;

    /** Character drawn between columns. Defaults to {@code "│"}. Use {@code " "} for no visible separator. */
    private String columnSeparatorChar = "│";

    /**
     * Per-column text alignment for table cells.
     * <ul>
     *   <li>{@link #LEFT} — text starts at the left edge of the column (default)</li>
     *   <li>{@link #RIGHT} — text ends at the right edge of the column, padded on the left</li>
     * </ul>
     */
    public enum Alignment {
        /** Left-aligned: text at the left edge, padding on the right. */
        LEFT,
        /** Right-aligned: text at the right edge, padding on the left. */
        RIGHT
    }

    /**
     * Creates a table backed by the provided model.
     *
     * @param model the backing table model
     */
    public Table(TableModel model) {
        setModel(model);
    }

    /**
     * Creates a table with the given headers backed by a {@link DefaultTableModel}.
     *
     * @param headers the column headers
     */
    public Table(String... headers) {
        this(new DefaultTableModel(headers));
    }

    /**
     * Sets the backing model and attaches this table as a listener.
     *
     * @param model the new backing model
     */
    public void setModel(TableModel model) {
        if (this.model != null) {
            this.model.removeTableModelListener(this);
        }
        this.model = model;
        if (model != null) {
            model.addTableModelListener(this);
        }
        selectedRow = 0;
        scrollOffset = 0;
        // A new model is a new content universe: the text mirror and the gap
        // history die with the old one (the mirror must never drift across a
        // model swap; stale rate limits must not throttle the new content).
        textMirror.clear();
        previousStamps.clear();
        invalidate();
    }

    /**
     * Returns the backing model.
     *
     * @return the current model
     */
    public TableModel getModel() {
        return model;
    }

    // ─── Update highlight (Joe, 2026-12-04) ─────────────────────────────────
    // "when an entry gets updated that its shown as a bright font for a second
    // or so and then after that it goes back to the regular attributes" — a
    // market-data table opts in via setUpdateHighlightMillis; 0 (the default)
    // means no highlighting, so every existing table renders unchanged.
    // Row adds/removes REMAP the stamps with their rows (Joe, 2026-12-04:
    // "I want the highlights to move along with the row adds and deletes");
    // only STRUCTURE_CHANGED drops stamps whole.

    /**
     * Per-cell flash stamp (Card 2): the window anchor PLUS the Direction
     * decided at stamp time (numeric compare of the cell's old-vs-new text).
     */
    private record Stamp(long creationMillis, TableFlashConfig.Direction direction) {}

    /** Cells recently updated by CELLS_CHANGED / ROWS_CHANGED events: cellKey(row, col) → stamp. */
    private final ConcurrentHashMap<Long, Stamp> recentUpdates = new ConcurrentHashMap<>();

    /** Previous stamp creation per cell — OUTLIVES expiry: a min-gap config rate-limits against EXPIRED stamps too. */
    private final ConcurrentHashMap<Long, Long> previousStamps = new ConcurrentHashMap<>();

    /** Last-seen model text per cell: the onlyIfChanged baseline and the direction's old side; updated for EVERY event cell so it never drifts. */
    private final ConcurrentHashMap<Long, String> textMirror = new ConcurrentHashMap<>();

    /** Per-column flash overrides: column index → override (consulted by stamping/draw). */
    private final ConcurrentHashMap<Integer, TableFlashConfig.ColumnFlash> columnFlashes =
            new ConcurrentHashMap<>();

    /** The installed flash customization, or null when the instance's flash state is legacy-only/off. */
    private volatile TableFlashConfig flashConfig;

    /** Legacy opt-in window (see {@link #setUpdateHighlightMillis(long)}); positive = flash without a config. */
    private volatile long legacyUpdateHighlightMillis = 0;

    /** Injectable clock for TTL tests; production reads wall-clock. */
    private LongSupplier clock = System::currentTimeMillis;

    /** Repaint driver while any stamp is pending, so the revert happens ON SCREEN, not just on the next repaint. */
    private AnimationTimer expiryTimer;

    /**
     * Sets how long freshly updated cells flash, in milliseconds.
     * {@code 0} disables the highlight entirely (the default); a negative
     * window is a caller bug and throws.
     *
     * <p>This is the LEGACY opt-in: it REPLACES any config installed via
     * {@link #setUpdateHighlight(TableFlashConfig)} (and vice versa) — each
     * installer fully defines the instance's flash state. A positive window
     * behaves exactly as before: no custom styles, every emitted change
     * stamps, cell scope. "Off" ({@code 0}) means the INSTANCE is off; the
     * static theme default (see {@link #setDefaultFlash(TableFlashConfig)})
     * still applies in that state.
     *
     * @param millis highlight window in milliseconds, 0 to disable
     */
    public void setUpdateHighlightMillis(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("updateHighlightMillis must be >= 0 (0 = off)");
        }
        this.legacyUpdateHighlightMillis = millis;
        this.flashConfig = null;
        seedTextMirrorAtInstall();
        sweepExpired();
    }

    /**
     * Returns the EFFECTIVE highlight window in milliseconds: the flash
     * config's window when one is installed, else the legacy window set via
     * {@link #setUpdateHighlightMillis(long)} when positive, else the static
     * theme default's window (once configured), else 0 (off).
     *
     * @return the effective highlight window in milliseconds (0 = off)
     */
    public long getUpdateHighlightMillis() {
        return effectiveWindowMillis();
    }

    /**
     * Installs the flash customization (or clears it with {@code null}).
     * REPLACES the legacy {@link #setUpdateHighlightMillis(long)} window —
     * no stale legacy window resurrects itself when the config is later
     * cleared.
     *
     * <p>{@code null} does NOT mean "nothing flashes ever": it means the
     * INSTANCE is off, and the static theme default still applies in that
     * state.
     *
     * @param cfg the flash customization, or {@code null} to turn the
     *            instance's flash off
     */
    public void setUpdateHighlight(TableFlashConfig cfg) {
        this.flashConfig = cfg;
        this.legacyUpdateHighlightMillis = 0;
        seedTextMirrorAtInstall();
        sweepExpired();
    }

    /**
     * Returns the instance's current flash customization.
     *
     * @return the config installed via {@link #setUpdateHighlight(TableFlashConfig)};
     *         after a legacy {@code setUpdateHighlightMillis(n > 0)} the
     *         legacy window mapped into the config shape (HARD, CELL,
     *         stamp-always, no rate limit); or {@code null} when the instance
     *         is off. The static theme default is never reported here — an
     *         off instance has no config of its own.
     */
    public TableFlashConfig getUpdateHighlight() {
        TableFlashConfig c = flashConfig;
        if (c != null) {
            return c;
        }
        long legacy = legacyUpdateHighlightMillis;
        return legacy > 0
                ? new TableFlashConfig.Builder().windowMillis(legacy).build()
                : null;
    }

    /**
     * Sets a per-column flash override (e.g. bid/ask fast, last slow).
     * Unset fields of the override fall back to the table's global config at
     * stamp/draw time. Out-of-bounds columns are silently ignored (the
     * constraint-API law); {@code null} clears the column's override.
     *
     * @param col the column index (0-based)
     * @param cf  the per-column override, or {@code null} to clear it
     */
    public void setColumnFlash(int col, TableFlashConfig.ColumnFlash cf) {
        int columnCount = model == null ? 0 : model.getColumnCount();
        if (col < 0 || col >= columnCount) {
            return; // silently ignore out-of-bounds (constraint-API law)
        }
        if (cf == null) {
            columnFlashes.remove(col);
        } else {
            columnFlashes.put(col, cf);
        }
        invalidate();
    }

    /**
     * Clears a column's flash override. Absent or out-of-bounds columns are
     * silently ignored.
     *
     * @param col the column index (0-based)
     */
    public void clearColumnFlash(int col) {
        if (columnFlashes.remove(col) != null) {
            invalidate();
        }
    }

    /** Effective flash window: the config's, else the legacy window, else the static default's, else 0. */
    private long effectiveWindowMillis() {
        TableFlashConfig c = flashConfig;
        if (c != null) {
            return c.windowMillis();
        }
        long legacy = legacyUpdateHighlightMillis;
        if (legacy > 0) {
            return legacy;
        }
        TableFlashConfig d = defaultFlash;
        return d != null ? d.windowMillis() : 0;
    }

    // ─── Static theme default (Joe, 2026-12-11) ──────────────────────────────
    // Theme is a 12-component record — DO NOT add components (constructor
    // churn across 10 built-in themes). The theme-default flash therefore
    // rides on a static here, NOT inside Theme: tables whose instance state
    // is fully off (config null, legacy window 0) consult it. An instance
    // config or a positive legacy window ALWAYS wins over the default.

    /** Process-wide flash default for tables whose instance state is fully off. */
    private static volatile TableFlashConfig defaultFlash;

    /**
     * Sets the process-wide flash default (or clears it with {@code null}).
     * A table consults the default only when its instance state is fully
     * off: no config installed AND no positive legacy window set. An
     * instance config or a positive legacy window always wins over the
     * default.
     *
     * @param cfg the default flash config, or {@code null} to clear
     */
    public static void setDefaultFlash(TableFlashConfig cfg) {
        defaultFlash = cfg;
    }

    /** Test hook: replaces the wall clock (TTL determinism). Not part of the public API. */
    void setClockForTesting(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    /** Test hook: whether the expiry repaint timer is currently armed. */
    boolean expiryTimerRunningForTesting() {
        return expiryTimer != null && expiryTimer.isRunning();
    }

    /** Test hook: runs one expiry sweep synchronously. */
    void sweepExpiryForTesting() {
        sweepExpired();
    }

    /** Test hook: the raw stamp time for a cell, or {@code null} when no stamp exists. Not part of the public API. */
    Long updateStampForTesting(int row, int col) {
        Stamp stamp = recentUpdates.get(cellKey(row, col));
        return stamp == null ? null : stamp.creationMillis();
    }

    /** Test hook: the direction recorded at stamp time, or {@code null} when no stamp exists. Not part of the public API. */
    TableFlashConfig.Direction updateDirectionForTesting(int row, int col) {
        Stamp stamp = recentUpdates.get(cellKey(row, col));
        return stamp == null ? null : stamp.direction();
    }

    private static long cellKey(int row, int col) {
        return ((long) row << 32) | (col & 0xFFFFFFFFL);
    }

    /** Stamps the event's cells as freshly updated (opt-in only). */
    private void stampRecentUpdates(TableModelEvent e) {
        long window = effectiveWindowMillis();
        if (window <= 0 || model == null) {
            return;
        }
        long now = clock.getAsLong();
        int columnCount = model.getColumnCount();
        // First stamping pass after any whole-clear seeds the text mirror from
        // the model: onlyIfChanged and the direction both compare against the
        // LAST OBSERVED text, and without a baseline the very first lazy
        // re-emit (old text unknown) would stamp every quiet cell. The seeded
        // baseline is "the model as it stands", so only real text changes
        // stamp after that.
        if (textMirror.isEmpty()) {
            seedTextMirror();
        }
        // Stamp policy — Card 3 lives the per-column resolution: these are the
        // GLOBAL defaults; a ColumnFlash on the event's column overrides each
        // of them per cell (window/onlyIfChanged/minGap/directionAware). A
        // legacy window runs the stamp-always defaults; a config opts into
        // change-only filtering, rate limiting and direction capture.
        TableFlashConfig policy = flashStyleSource();
        boolean onlyIfChanged = policy != null && policy.onlyIfChanged();
        long minGap = policy != null ? policy.minGapMillis() : 0;
        boolean directionAware = policy != null && policy.directionAware();
        // The event carries ONE column (negative = all columns) — stamp exactly
        // what changed, never a sweep from column 0 (that would flash the whole
        // row and read as a row-scoped update).
        //
        // FIRST STAMP IN A WINDOW WINS (Joe, 2026-12-09, aa9f5c9): a
        // re-emitted — possibly LAZY row-level ROWS_CHANGED covering the whole
        // span (the common quote-model shape) — event must not restart a flash
        // it did not create; nor flip an active stamp's direction. A genuinely
        // re-changed cell re-flashes once its current window expires — and a
        // stamp OUTSIDE its window (absent, or expired-but-present) re-anchors
        // a FULL fresh window with a freshly evaluated direction (past-window
        // law; distinguishing a real change from a lazy re-emit is the MODEL's
        // job — models wanting per-change re-flash emit column-scoped
        // CELLS_CHANGED, as setValueAt does).
        int fromCol = e.column() >= 0 ? e.column() : 0;
        int toCol = e.column() >= 0 ? e.column() : columnCount - 1;
        for (int r = Math.max(0, e.firstRow()); r <= e.lastRow() && r < model.getRowCount(); r++) {
            for (int c = fromCol; c <= toCol && c < columnCount; c++) {
                if (c < 0) {
                    continue;
                }
                long key = cellKey(r, c);
                // Per-column override resolution (Card 3 GOES LIVE): the
                // column's own values when a ColumnFlash is installed on this
                // column, else the global policy's. The window override is the
                // expiry driver everywhere (validity, sweep, lazy draw).
                TableFlashConfig.ColumnFlash cf = columnFlashes.get(c);
                long winC = cf != null ? cf.windowMillis() : window;
                boolean oicC = cf != null ? cf.onlyIfChanged() : onlyIfChanged;
                long gapC = cf != null ? cf.minGapMillis() : minGap;
                boolean awareC = cf != null && cf.directionAware() != null
                        ? cf.directionAware() : directionAware;
                String newText = safeText(model.getValueAt(r, c));
                String oldText = textMirror.get(key);
                Stamp existing = recentUpdates.get(key);
                boolean attemptStamp = true;
                if (existing != null && now - existing.creationMillis() < winC) {
                    attemptStamp = false; // first stamp in the CELL's window wins: anchor AND direction never refresh
                } else if (oicC && newText.equals(oldText == null ? "" : oldText)) {
                    attemptStamp = false; // change-only policy: identical text stamps nothing
                } else if (gapC > 0) {
                    Long prev = previousStamps.get(key); // the PREVIOUS creation — kept even after expiry
                    if (prev != null && now - prev < gapC) {
                        attemptStamp = false; // rate-limited: no stamp, no window move; the mirror still tracks
                    }
                }
                if (attemptStamp) {
                    // Direction is decided AT STAMP TIME: the mirror's old text
                    // vs the model's new text (per-column-resolved awareness
                    // only; neutral columns store NONE).
                    TableFlashConfig.Direction direction = awareC
                            ? numericDirection(oldText, newText)
                            : TableFlashConfig.Direction.NONE;
                    Stamp candidate = new Stamp(now, direction);
                    // compute() keeps an ACTIVE existing record under
                    // concurrent emits (first-stamp-wins stays atomic) and
                    // re-anchors an EXPIRED leftover fresh — the cell's OWN
                    // window decides what "active" means.
                    Stamp kept = recentUpdates.compute(key, (k, cur) ->
                            cur != null && now - cur.creationMillis() < winC ? cur : candidate);
                    if (kept == candidate) {
                        previousStamps.put(key, now); // the gap history outlives expiry
                    }
                }
                // The mirror tracks EVERY event cell regardless of the stamp
                // decision — it must never drift from the model's last-seen
                // text, or a later genuine change could be misjudged.
                textMirror.put(key, newText);
            }
        }
        ensureExpiryTimerArmed();
    }

    /** Snapshots the whole model into the text mirror — the baseline for onlyIfChanged and direction. */
    private void seedTextMirror() {
        int columnCount = model.getColumnCount();
        int rowCount = model.getRowCount();
        for (int r = 0; r < rowCount; r++) {
            for (int c = 0; c < columnCount; c++) {
                textMirror.put(cellKey(r, c), safeText(model.getValueAt(r, c)));
            }
        }
    }

    /**
     * Captures the PRE-EVENT baseline when a flash is installed: models fire
     * events AFTER mutating their values, so a mirror seeded at event time
     * would hold the NEW text — swallowing the first genuine change (no stamp
     * under onlyIfChanged, direction NONE). Seeding while the model still
     * stands as-installed lets the first change stamp and carry a real
     * direction. The static theme default has no install hook: a table that
     * consults only the static default falls back to event-time seeding, so
     * its first event sets the baseline instead of flashing.
     */
    private void seedTextMirrorAtInstall() {
        if (model != null && effectiveWindowMillis() > 0) {
            textMirror.clear();
            seedTextMirror();
        }
    }

    /**
     * Direction of a text change: numeric compare of the mirror's old text vs
     * the model's new text after stripping {@code '$'}, {@code ','} and
     * whitespace; {@code UP}/{@code DOWN} when both parse and differ,
     * {@code NONE} when equal — or when EITHER side fails to parse.
     */
    private static TableFlashConfig.Direction numericDirection(String oldText, String newText) {
        Double before = parseNumeric(oldText);
        Double after = parseNumeric(newText);
        if (before == null || after == null) {
            return TableFlashConfig.Direction.NONE;
        }
        int cmp = Double.compare(before, after);
        return cmp < 0 ? TableFlashConfig.Direction.UP      // old < new: the value increased
                : cmp > 0 ? TableFlashConfig.Direction.DOWN // old > new: the value decreased
                : TableFlashConfig.Direction.NONE;          // numerically equal
    }

    /** Parses market junk ("$1,234.56", padded) to a number, or {@code null} when the text is not numeric. */
    private static Double parseNumeric(String text) {
        if (text == null) {
            return null;
        }
        String cleaned = text.replace("$", "").replace(",", "").replaceAll("\\s", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(cleaned);
        } catch (NumberFormatException ignored) {
            return null; // non-numeric text carries no direction
        }
    }

    private static String safeText(String s) {
        return s == null ? "" : s;
    }

    /**
     * Remaps flash state after {@code block} rows landed AT/AFTER
     * {@code insertRow} (indexing: post-change). Stamps with their
     * directions — plus the text mirror and the gap history — move with
     * their rows: everything at/below the insertion point slides down by
     * the block, everything above keeps its index. A stamp can only exist
     * at a pre-change row &lt; old row count, so no stamp ever lands beyond
     * the model.
     */
    private void remapStampsAfterRowInsert(int insertRow, int block) {
        if (recentUpdates.isEmpty() && textMirror.isEmpty() && previousStamps.isEmpty()) {
            return;
        }
        java.util.function.LongUnaryOperator slideDown = key -> {
            int r = (int) (key >> 32);
            int c = (int) (key & 0xFFFFFFFFL);
            return r >= insertRow ? cellKey(r + block, c) : key;
        };
        remapFlashValues(recentUpdates, slideDown, null);
        remapFlashValues(textMirror, slideDown, null);
        remapFlashValues(previousStamps, slideDown, null);
        // The rows that just landed have no observed text yet: seed their
        // mirror entries so a lazy re-emit over the new content compares
        // against the text that actually arrived (not against nothing).
        if (model != null && effectiveWindowMillis() > 0) {
            int columnCount = model.getColumnCount();
            for (int r = insertRow, end = Math.min(insertRow + block, model.getRowCount()); r < end; r++) {
                for (int c = 0; c < columnCount; c++) {
                    textMirror.putIfAbsent(cellKey(r, c), safeText(model.getValueAt(r, c)));
                }
            }
        }
        ensureExpiryTimerArmed();
    }

    /**
     * Remaps flash state after rows {@code [removedFirst..removedLast]} were
     * deleted: everything above keeps its index, everything below slides up
     * by the block size, and the stamps, directions, mirror entries AND gap
     * history of the removed rows DIE with their content (the successor slot
     * must not inherit a flash — or a rate limit — it didn't earn).
     */
    private void remapStampsAfterRowRemoval(int removedFirst, int removedLast) {
        if (recentUpdates.isEmpty() && textMirror.isEmpty() && previousStamps.isEmpty()) {
            return;
        }
        int block = removedLast - removedFirst + 1;
        java.util.function.LongUnaryOperator slideUp = key -> {
            int r = (int) (key >> 32);
            int c = (int) (key & 0xFFFFFFFFL);
            return r > removedLast ? cellKey(r - block, c) : key;
        };
        java.util.function.LongPredicate insideRemovedBlock = key -> {
            int r = (int) (key >> 32);
            return r >= removedFirst && r <= removedLast;
        };
        remapFlashValues(recentUpdates, slideUp, insideRemovedBlock);
        remapFlashValues(textMirror, slideUp, insideRemovedBlock);
        remapFlashValues(previousStamps, slideUp, insideRemovedBlock);
        if (recentUpdates.isEmpty()) {
            stopExpiryTimer();
        } else {
            ensureExpiryTimerArmed();
        }
    }

    /** Applies one row-index mapping to one cellKey→V map (stamps, mirror and gap history share the same mapping). */
    private static <V> void remapFlashValues(ConcurrentHashMap<Long, V> map,
                                             java.util.function.LongUnaryOperator rowKeyFn,
                                             java.util.function.LongPredicate drop) {
        if (map.isEmpty()) {
            return;
        }
        var remapped = new java.util.HashMap<Long, V>(map.size() * 2);
        map.forEach((key, value) -> {
            if (drop != null && drop.test(key)) {
                return; // the content is gone — its flash state dies
            }
            remapped.put(rowKeyFn.applyAsLong(key), value);
        });
        map.clear();
        map.putAll(remapped);
    }

    /**
     * Retires expired stamps and repaints. Runs on the expiry timer thread
     * AND inline from setUpdateHighlightMillis/tableChanged — the CHM keeps
     * the concurrent sweeps safe.
     */
    private void sweepExpired() {
        long window = effectiveWindowMillis();
        if (window <= 0) {
            if (!recentUpdates.isEmpty()) {
                recentUpdates.clear();
            }
            // Flash-off drops the text mirror whole: its content universe ends
            // with the flash. The gap HISTORY deliberately survives — the rate
            // limit holds across off/on cycles just as it holds across expiry.
            if (!textMirror.isEmpty()) {
                textMirror.clear();
            }
        } else {
            long now = clock.getAsLong();
            // Per-column windows (Card 3): a stamp retires by ITS column's
            // resolved window — the map-level sweep must NOT drop a stamp
            // whose column window exceeds the global one (plan sweep nuance).
            recentUpdates.entrySet().removeIf(entry -> {
                int col = (int) (entry.getKey() & 0xFFFFFFFFL);
                TableFlashConfig.ColumnFlash cf = columnFlashes.get(col);
                long win = cf != null ? cf.windowMillis() : window;
                return now - entry.getValue().creationMillis() >= win;
            });
        }
        invalidate();
        if (recentUpdates.isEmpty()) {
            stopExpiryTimer();
        }
    }

    private void ensureExpiryTimerArmed() {
        if (recentUpdates.isEmpty() || (expiryTimer != null && expiryTimer.isRunning())) {
            return;
        }
        // 10fps sweep: cheap while pending (buffer diffing makes repainting an
        // unchanged cell free), and it retires itself as soon as none remain.
        expiryTimer = new AnimationTimer(10, this::sweepExpired);
        expiryTimer.start();
    }

    private void stopExpiryTimer() {
        if (expiryTimer != null) {
            expiryTimer.stop();
        }
    }

    /** {@inheritDoc} — selection anchors to its content; clamps on model changes. */
    @Override
    public void tableChanged(TableModelEvent e) {
        int count = model == null ? 0 : model.getRowCount();
        if (e.type() == TableModelEventType.ROWS_ADDED) {
            // Keep the selection on the SAME row content it pointed at: rows
            // inserted at or above the selected index slide the selected row
            // (and the highlight) down by the number of inserted rows. A plain
            // append below the selection changes nothing. Without this, a
            // mid-table insert leaves the highlight on whichever row now
            // occupies the old index — a different row than the user selected.
            //
            // A selection beyond the pre-change last row anchors VIRTUAL
            // content (nothing, e.g. on an empty table): it must not shift.
            // Block events carry the final count, so the pre-change count is
            // recoverable from the block size.
            int block = e.lastRow() - e.firstRow() + 1;
            int oldCount = count - block;
            if (e.firstRow() >= 0 && e.firstRow() <= selectedRow && selectedRow < oldCount) {
                selectedRow += block;
            }
        } else if (e.type() == TableModelEventType.ROWS_REMOVED) {
            // Symmetric anchor: rows removed above the selected index slide the
            // selection up; a removal covering the selected index anchors it to
            // the removed block's start (the slot holding the successor row).
            // A virtual selection (at/beyond the pre-change end) does not move.
            int block = e.lastRow() - e.firstRow() + 1;
            int oldCount = count + block;
            if (selectedRow > e.lastRow() && selectedRow < oldCount) {
                selectedRow -= block;
            } else if (selectedRow >= e.firstRow() && selectedRow < oldCount) {
                selectedRow = e.firstRow();
            }
        }
        // Update-highlight stamping (Joe, 2026-12-04): content changes flash the
        // touched cells. Row ADDS/REMOVES remap the stamps ALONG with the rows
        // (Joe: "I want the highlights to move along with the row adds and
        // deletes") — above-shifted content keeps its flash, the flashed
        // content itself moving up/down carries the flash to its new index, and
        // a deleted flashed row's stamp dies with it (a successor slot never
        // inherits a flash it didn't earn). Only STRUCTURE_CHANGED drops whole:
        // a wholesale re-layout cannot be mapped index-to-index.
        if (e.type() == TableModelEventType.CELLS_CHANGED || e.type() == TableModelEventType.ROWS_CHANGED) {
            stampRecentUpdates(e);
        } else if (e.type() == TableModelEventType.ROWS_ADDED) {
            remapStampsAfterRowInsert(e.firstRow(), e.lastRow() - e.firstRow() + 1);
        } else if (e.type() == TableModelEventType.ROWS_REMOVED) {
            remapStampsAfterRowRemoval(e.firstRow(), e.lastRow());
        } else if (!(recentUpdates.isEmpty() && textMirror.isEmpty() && previousStamps.isEmpty())) {
            // Only STRUCTURE_CHANGED drops whole: a wholesale re-layout cannot
            // be mapped index-to-index, so stamps, mirror and gap history all
            // lose their meaning at once.
            recentUpdates.clear();
            textMirror.clear();
            previousStamps.clear();
            stopExpiryTimer();
        }
        // Clamp selection to the valid range after any structural change
        // (e.g. removals or a clear() that shrank the table).
        if (model != null && selectedRow >= model.getRowCount()) {
            selectedRow = Math.max(0, model.getRowCount() - 1);
        }
        if (e.type() == TableModelEventType.STRUCTURE_CHANGED) {
            // Do NOT reset selectedRow to 0 — that discards the user's selection
            // on every model refresh. Only fix scroll if selection is now above
            // the viewport.
            if (scrollOffset > selectedRow) {
                scrollOffset = selectedRow;
            }
        }
        ensureVisible();
        invalidate();
    }

    /**
     * Convenience: appends a row if the backing model is a {@link DefaultTableModel}.
     *
     * @param cells the row cell values
     * @throws IllegalStateException if the model is not a DefaultTableModel
     */
    public void addRow(String... cells) {
        if (model instanceof DefaultTableModel dtm) {
            dtm.addRow(cells);
        } else {
            throw new IllegalStateException("Table was not created with a DefaultTableModel; add rows via the model");
        }
    }

    /**
     * Removes all rows from the backing model (if it is a {@link DefaultTableModel}).
     *
     * <p>This is the correct way to clear a table's rows. Calling
     * {@code getTableModelRows().clear()} does <strong>not</strong> work because
     * {@link #getTableModelRows()} returns a defensive copy of the row data.</p>
     */
    public void clearRows() {
        if (model instanceof DefaultTableModel dtm) {
            dtm.clear();
        } else {
            throw new IllegalStateException("Table was not created with a DefaultTableModel; clear rows via the model");
        }
    }

    /**
     * Sets the selected row, clamped to the valid range.
     *
     * @param index the desired row index
     */
    public void setSelectedRow(int index) {
        int count = model == null ? 0 : model.getRowCount();
        this.selectedRow = Math.max(0, Math.min(count - 1, index));
        ensureVisible();
        invalidate();
    }

    /**
     * Returns the index of the currently selected row.
     *
     * @return the selected row index
     */
    public int getSelectedRow() {
        return selectedRow;
    }

    /**
     * Computes the preferred size based on column widths and row count.
     *
     * @return the preferred terminal size
     */
    @Override
    protected TerminalSize calculatePreferredSize() {
        int totalWidth = model == null ? 1 : model.getColumnCount() + 1;
        if (model != null) {
            for (int i = 0; i < model.getColumnCount(); i++) {
                int max = TerminalTextUtils.getTrueWidth(model.getColumnName(i));
                int rowCount = model.getRowCount();
                for (int r = 0; r < rowCount; r++) {
                    max = Math.max(max, TerminalTextUtils.getTrueWidth(model.getValueAt(r, i)));
                }
                totalWidth += max;
            }
        }
        int rowCount = model == null ? 0 : model.getRowCount();
        return new TerminalSize(totalWidth, Math.max(3, Math.min(rowCount + 1, 12)));
    }

    /**
     * Renders the header row and the visible data rows with separators.
     *
     * @param graphics the text-graphics target
     */
    @Override
    protected void drawComponent(TextGraphics graphics) {
        var size = getSize();
        var theme = ThemeManager.active();
        updateColumnWidths(size.columns());
        int y = 0;
        int columnCount = model == null ? 0 : model.getColumnCount();
        // Header
        List<String> headerCells = new ArrayList<>();
        for (int i = 0; i < columnCount; i++) {
            headerCells.add(model.getColumnName(i));
        }
        drawRow(graphics, y++, headerCells, new TextCell(' ', theme.headerFg(), theme.headerBg(), SGR.BOLD), true, null);
        // Rows
        int rowCount = model == null ? 0 : model.getRowCount();
        for (int i = scrollOffset; i < rowCount && y < size.rows(); i++) {
            boolean selected = i == selectedRow;
            io.jterm.style.TextCell style;
            if (selected) {
                // Selection always wins over the row-style provider (focused →
                // selection colors; unfocused → theme row colors), so a provider
                // like "bold unread" never restyles the cursor row.
                style = (selected && isFocused())
                        ? new TextCell(' ', theme.selectionFg(), theme.selectionBg())
                        : new TextCell(' ', theme.foreground(), theme.background());
            } else if (rowStyleProvider != null) {
                var custom = rowStyleProvider.apply(i);
                style = custom != null ? custom
                        : new TextCell(' ', theme.foreground(), theme.background());
            } else {
                style = new TextCell(' ', theme.foreground(), theme.background());
            }
            List<String> rowCells = new ArrayList<>();
            for (int c = 0; c < columnCount; c++) {
                rowCells.add(model.getValueAt(i, c));
            }
            drawRow(graphics, y++, rowCells, style, false, freshCellOverrides(i, style));
        }
        // Clear remaining rows
        while (y < size.rows()) {
            graphics.fillRectangle(0, y++, size.columns(), 1, new TextCell(' ', theme.foreground(), theme.background()));
        }
    }

    private void updateColumnWidths(int availableWidth) {
        int columnCount = model == null ? 0 : model.getColumnCount();
        if (columnWidths == null || columnWidths.length != columnCount) {
            columnWidths = new int[columnCount];
        }
        if (columnCount == 0) {
            return;
        }
        // Usable width for text = terminal width minus separators. Percentages
        // are relative to this usable width, so "50%" + "50%" fills the table.
        int sepTotal = 0;
        for (int i = 0; i < columnCount - 1; i++) {
            sepTotal += TerminalTextUtils.getTrueWidth(columnSeparatorChar);
        }
        int usable = Math.max(columnCount, availableWidth - sepTotal);

        // Natural (content-based) width per column, as before.
        int[] natural = new int[columnCount];
        for (int i = 0; i < columnCount; i++) {
            int max = TerminalTextUtils.getTrueWidth(model.getColumnName(i));
            int rowCount = model.getRowCount();
            for (int r = 0; r < rowCount; r++) {
                max = Math.max(max, TerminalTextUtils.getTrueWidth(model.getValueAt(r, i)));
            }
            natural[i] = max;
        }

        // Constraint targets per column (null = no constraint).
        WidthConstraint[] cons = effectiveConstraints(columnCount);
        int[] width = new int[columnCount];
        int pinnedCount = 0;
        for (int i = 0; i < columnCount; i++) {
            WidthConstraint c = cons[i];
            if (c != null && c.pct() != null) {
                double target = usable * c.pct() / 100.0;
                width[i] = clampConstraint((int) Math.round(target), c, usable);
                pinnedCount++;
            } else {
                width[i] = -1;   // unresolved
            }
        }
        // Unconstrained columns. If NO column is pct-pinned, keep the legacy
        // even-share auto-sizing (min = available/columns, cap = content and
        // terminal share) so existing screens look identical. If any column
        // IS pct-pinned, unconstrained columns size to content (clamped by
        // their min/max) and the spread phase fills leftovers.
        boolean anyPct = false;
        for (int i = 0; i < columnCount; i++) {
            if (cons[i] != null && cons[i].pct() != null) {
                anyPct = true;
                break;
            }
        }
        // Legacy math used the RAW available width (separators included in
        // the division), so reproduce it exactly for byte-identical layouts.
        int legacyFloor = Math.max(3, availableWidth / columnCount - 1);
        int legacyCap = Math.max(1, availableWidth / columnCount);
        for (int i = 0; i < columnCount; i++) {
            if (width[i] == -1) {
                WidthConstraint c = cons[i];
                int w = anyPct ? natural[i]
                        : Math.max(legacyFloor, Math.min(natural[i], legacyCap));
                if (c != null) {
                    if (c.minChars() != null) {
                        w = Math.max(w, c.minChars());
                    }
                    if (c.minPct() != null) {
                        w = Math.max(w, (int) Math.floor(usable * c.minPct() / 100.0));
                    }
                    if (c.maxChars() != null) {
                        w = Math.min(w, c.maxChars());
                    }
                    if (c.maxPct() != null) {
                        w = Math.min(w, (int) Math.ceil(usable * c.maxPct() / 100.0));
                    }
                }
                width[i] = Math.max(1, w);
            }
        }
        // Pure legacy case (no constraints anywhere): widths already honor
        // usable/nCols, nothing to fit or spread — done.
        boolean anyConstraint = false;
        for (WidthConstraint c : cons) {
            if (c != null) {
                anyConstraint = true;
                break;
            }
        }
        if (!anyConstraint) {
            columnWidths = width;
            return;
        }
        // Fit phase: shrink until total (with separators) fits availableWidth.
        // Pass 1: shrink unconstrained columns proportionally to excess.
        int total = totalWithSeparators(width, sepTotal);
        for (int i = 0; i < columnCount && total > availableWidth; i++) {
            if (cons[i] == null || cons[i].pct() == null) {
                int floor = minWidthOf(cons[i], usable, 1);
                int excess = total - availableWidth;
                int cut = Math.min(excess, Math.max(0, width[i] - floor));
                width[i] -= cut;
                total -= cut;
            }
        }
        // Pass 2: shrink pct columns proportionally, respecting their mins.
        while (total > availableWidth) {
            int before = total;
            for (int i = 0; i < columnCount && total > availableWidth; i++) {
                if (cons[i] != null && cons[i].pct() != null && width[i] > 1) {
                    int floor = minWidthOf(cons[i], usable, 1);
                    int cut = Math.max(1, (total - availableWidth) / Math.max(1, pinnedCount));
                    cut = Math.min(cut, width[i] - Math.max(floor, 1));
                    if (cut > 0) {
                        width[i] -= cut;
                        total -= cut;
                    }
                }
            }
            if (total == before) {
                break;   // everything at floor; hard clip below
            }
        }
        // Grow phase: if pct columns under-filled and room remains, expand
        // unconstrained columns up to their natural width first, then evenly.
        total = totalWithSeparators(width, sepTotal);
        if (total < availableWidth) {
            for (int i = 0; i < columnCount && total < availableWidth; i++) {
                if (cons[i] == null || cons[i].pct() == null) {
                    int maxW = Math.min(natural[i], maxWidthOf(cons[i], usable, Integer.MAX_VALUE));
                    if (width[i] < maxW) {
                        int add = Math.min(availableWidth - total, maxW - width[i]);
                        width[i] += add;
                        total += add;
                    }
                }
            }
            // Spread remaining space over non-pct columns only, respecting
            // both maxes and natural width (unconstrained columns never grow
            // past their content; leftover space stays blank, matching the
            // old auto-sizing look).
            while (total < availableWidth) {
                boolean grew = false;
                for (int i = 0; i < columnCount && total < availableWidth; i++) {
                    if (cons[i] != null && cons[i].pct() != null) {
                        continue;   // pct columns keep their exact share
                    }
                    int maxW = Math.min(natural[i], maxWidthOf(cons[i], usable, Integer.MAX_VALUE));
                    if (width[i] < maxW) {
                        width[i]++;
                        total++;
                        grew = true;
                    }
                }
                if (!grew) {
                    break;   // every column at natural/max
                }
            }
        }
        // Final clamp: never exceed availableWidth. Hard-clip widest columns.
        while (totalWithSeparators(width, sepTotal) > availableWidth) {
            int widest = 0;
            for (int i = 1; i < columnCount; i++) {
                if (width[i] > width[widest]) {
                    widest = i;
                }
            }
            if (width[widest] <= 1) {
                break;
            }
            width[widest]--;
        }
        columnWidths = width;
    }

    /** Sum of all column widths plus separator widths. */
    private int totalWithSeparators(int[] width, int sepTotal) {
        int total = sepTotal;
        for (int w : width) {
            total += w;
        }
        return total;
    }

    /** Effective minimum for column i: minChars/minPct, floor of {@code fallback}. */
    private int minWidthOf(WidthConstraint c, int usable, int fallback) {
        if (c == null) {
            return fallback;
        }
        int m = fallback;
        if (c.minChars() != null) {
            m = Math.max(m, c.minChars());
        }
        if (c.minPct() != null) {
            m = Math.max(m, (int) Math.floor(usable * c.minPct() / 100.0));
        }
        return m;
    }

    /** Effective maximum for column i: minChars/minPct, cap of {@code cap}. */
    private int maxWidthOf(WidthConstraint c, int usable, int cap) {
        if (c == null) {
            return cap;
        }
        int m = cap;
        if (c.maxChars() != null) {
            m = Math.min(m, c.maxChars());
        }
        if (c.maxPct() != null) {
            m = Math.min(m, (int) Math.ceil(usable * c.maxPct() / 100.0));
        }
        return m;
    }

    /** Clamp a pct-driven width with the constraint's min/max (chars and pct). */
    private int clampConstraint(int raw, WidthConstraint c, int usable) {
        int w = raw;
        if (c.minChars() != null) {
            w = Math.max(w, c.minChars());
        }
        if (c.minPct() != null) {
            w = Math.max(w, (int) Math.floor(usable * c.minPct() / 100.0));
        }
        if (c.maxChars() != null) {
            w = Math.min(w, c.maxChars());
        }
        if (c.maxPct() != null) {
            w = Math.min(w, (int) Math.ceil(usable * c.maxPct() / 100.0));
        }
        return Math.max(1, w);
    }

    /** Constraint array sized to columnCount, or all-null if none set. */
    private WidthConstraint[] effectiveConstraints(int columnCount) {
        if (columnWidthConstraints == null || columnWidthConstraints.length != columnCount) {
            return new WidthConstraint[columnCount];
        }
        return columnWidthConstraints;
    }

    /**
     * Sets an exact width for a column as a percentage of the usable width
     * (terminal width minus column separators). Valid range is (0, 100].
     * Invalid or out-of-bounds values are silently ignored.
     *
     * @param col the column index (0-based)
     * @param pct percentage of usable width (e.g. 50.0 = half the table width)
     */
    public void setColumnWidthPct(int col, double pct) {
        setConstraintField(col, c -> new WidthConstraint(pct, c.minChars(), c.minPct(),
                c.maxChars(), c.maxPct()));
    }

    /**
     * Sets an absolute minimum width in characters for a column.
     * Negative values are ignored; zero resets the constraint.
     *
     * @param col the column index (0-based)
     * @param chars minimum width in terminal characters (0 = unset)
     */
    public void setColumnMinWidth(int col, int chars) {
        setConstraintField(col, c -> new WidthConstraint(c == null ? null : c.pct(),
                chars > 0 ? chars : null, c == null ? null : c.minPct(),
                c == null ? null : c.maxChars(), c == null ? null : c.maxPct()));
    }

    /**
     * Sets a minimum width for a column as a percentage of usable width.
     * Valid range is [0, 100); 0 resets the constraint.
     *
     * @param col the column index (0-based)
     * @param pct minimum percentage of usable width (0 = unset)
     */
    public void setColumnMinWidthPct(int col, double pct) {
        setConstraintField(col, c -> new WidthConstraint(c == null ? null : c.pct(),
                c == null ? null : c.minChars(), pct > 0 ? pct : null,
                c == null ? null : c.maxChars(), c == null ? null : c.maxPct()));
    }

    /**
     * Sets an absolute maximum width in characters for a column.
     * Negative values are ignored; zero resets the constraint.
     *
     * @param col the column index (0-based)
     * @param chars maximum width in terminal characters (0 = unset)
     */
    public void setColumnMaxWidth(int col, int chars) {
        setConstraintField(col, c -> new WidthConstraint(c == null ? null : c.pct(),
                c == null ? null : c.minChars(), c == null ? null : c.minPct(),
                chars > 0 ? chars : null, c == null ? null : c.maxPct()));
    }

    /**
     * Sets a maximum width for a column as a percentage of usable width.
     * Valid range is (0, 100]; 0 resets the constraint.
     *
     * @param col the column index (0-based)
     * @param pct maximum percentage of usable width (0 = unset)
     */
    public void setColumnMaxWidthPct(int col, double pct) {
        setConstraintField(col, c -> new WidthConstraint(c == null ? null : c.pct(),
                c == null ? null : c.minChars(), c == null ? null : c.minPct(),
                c == null ? null : c.maxChars(), pct > 0 ? pct : null));
    }

    /**
     * Removes all width constraints from a column, restoring auto-sizing.
     *
     * @param col the column index (0-based); out-of-bounds is silently ignored
     */
    public void clearColumnWidthConstraints(int col) {
        if (columnWidthConstraints == null || col < 0
                || col >= columnWidthConstraints.length) {
            return;
        }
        columnWidthConstraints[col] = null;
        invalidate();
    }

    /** Functional mutation of one column's constraint record. */
    private interface ConstraintMutator {
        WidthConstraint apply(WidthConstraint existing);
    }

    private void setConstraintField(int col, ConstraintMutator mutator) {
        int columnCount = model == null ? 0 : model.getColumnCount();
        if (col < 0 || col >= columnCount) {
            return;
        }
        if (columnWidthConstraints == null || columnWidthConstraints.length != columnCount) {
            columnWidthConstraints = new WidthConstraint[columnCount];
        }
        WidthConstraint existing = columnWidthConstraints[col] != null
                ? columnWidthConstraints[col] : new WidthConstraint(null, null, null, null, null);
        WidthConstraint updated = mutator.apply(existing);
        columnWidthConstraints[col] = (updated == null || updated.isEmpty()) ? null : updated;
        invalidate();
    }

    private void drawRow(TextGraphics graphics, int y, List<String> cells, TextCell style, boolean isHeader,
                         RowFlash flash) {
        int x = 0;
        int columnCount = model == null ? 0 : model.getColumnCount();
        for (int i = 0; i < columnCount; i++) {
            String text;
            if (flash != null && flash.glyphTexts() != null && flash.glyphTexts().containsKey(i)) {
                text = flash.glyphTexts().get(i); // glyph-prefixed displayed text (draw-time only)
            } else {
                text = i < cells.size() ? cells.get(i) : "";
            }
            String truncated = TerminalTextUtils.truncate(text, columnWidths[i]);
            int textWidth = TerminalTextUtils.getTrueWidth(truncated);
            Alignment alignment = getColumnAlignment(i);
            // Per-cell update flash (Joe, 2026-12-04): a freshly updated column
            // draws in its flashed style (text AND its padding, so the flash
            // covers the whole cell); separators keep the row style.
            TextCell cellStyle = flash == null ? style
                    : flash.styles().getOrDefault(i, style);
            if (alignment == Alignment.RIGHT) {
                int pad = columnWidths[i] - textWidth;
                if (pad > 0) {
                    graphics.fillRectangle(x, y, pad, 1, cellStyle);
                }
                graphics.drawString(x + pad, y, truncated, cellStyle);
            } else {
                graphics.drawString(x, y, truncated, cellStyle);
                int pad = columnWidths[i] - textWidth;
                if (pad > 0) {
                    graphics.fillRectangle(x + textWidth, y, pad, 1, cellStyle);
                }
            }
            x += columnWidths[i];
            if (i < columnCount - 1) {
                graphics.drawString(x, y, columnSeparatorChar, style);
                x += TerminalTextUtils.getTrueWidth(columnSeparatorChar);
            }
        }
    }

    /** Per-row flash state at draw: the flashed styles, plus any glyph-prefixed display texts (Card 2). */
    private record RowFlash(Map<Integer, TextCell> styles, Map<Integer, String> glyphTexts) {}

    /**
     * Flash state for one row: columns with a fresh update stamp (outside
     * their own column window = lazily expired and dropped) map to the flashed
     * style; a stamped column whose direction is known, under a config that
     * opts into glyphs, ALSO maps to its glyph-prefixed DISPLAY text. Under
     * {@code Scope.ROW} every cell of the row takes the flash (the ROW driver
     * is the first live stamped column). Returns null when nothing is pending
     * — the common case pays nothing but a volatile read.
     */
    private RowFlash freshCellOverrides(int row, TextCell style) {
        long globalWindow = effectiveWindowMillis();
        if (globalWindow <= 0 || recentUpdates.isEmpty()) {
            return null;
        }
        TableFlashConfig cfg = flashStyleSource();
        // Scope is a GLOBAL config knob (ColumnFlash carries none): ROW
        // expands each live stamp's flash to the whole row; CELL (and legacy)
        // keeps the stamped cells only.
        boolean rowScope = cfg != null && cfg.scope() == TableFlashConfig.Scope.ROW;
        Map<Integer, TextCell> styles = null;
        Map<Integer, String> glyphTexts = null;
        long now = clock.getAsLong();
        int columnCount = model == null ? 0 : model.getColumnCount();
        // ROW driver: the FIRST live stamped column of the row. Its stamp
        // state (phase, direction, decay, forced style) paints the row's
        // remaining cells — "any stamped cell in the row lights the whole row".
        int driverCol = -1;
        Stamp driverStamp = null;
        long driverElapsed = 0;
        long driverWindow = 0;
        double driverPhase = 0;
        TableFlashConfig.Decay driverDecay = TableFlashConfig.Decay.HARD;
        TextCell driverForced = null;
        boolean driverAware = false;
        for (int c = 0; c < columnCount; c++) {
            long key = cellKey(row, c);
            Stamp stamp = recentUpdates.get(key);
            if (stamp == null) {
                continue;
            }
            // Per-column window resolution goes LIVE (Card 3): lazy expiry AND
            // the phase both run on the cell's OWN resolved window — a column
            // override outliving the global window keeps flashing here.
            TableFlashConfig.ColumnFlash cf = columnFlashes.get(c);
            long winC = cf != null ? cf.windowMillis() : globalWindow;
            if (now - stamp.creationMillis() >= winC) {
                recentUpdates.remove(key); // lazy expiry at the CELL's window (covers a stopped timer)
                continue;
            }
            long elapsed = Math.max(0, now - stamp.creationMillis());
            // phaseFraction contract: elapsed/window in [0, 1) — of the cell's
            // OWN window. A clock rewound below its stamp clamps to 0.
            double phaseFraction = Math.max(0.0, (double) elapsed / winC);
            TableFlashConfig.Decay decay = decayForColumn(cf, cfg);
            TextCell forced = forcedForColumn(cf, cfg);
            boolean aware = directionAwareForColumn(cf, cfg);
            if (styles == null) {
                styles = new HashMap<>();
            }
            styles.put(c, flashStyle(cfg, row, c, style, elapsed, winC, phaseFraction,
                    stamp.direction(), decay, forced, aware));
            // Glyphs are GLOBAL-flag knobs (directionGlyphs/up/down — the
            // ColumnFlash carries none): a known stored direction under the
            // glyph flag prefixes the STAMPED column's displayed text.
            if (cfg != null && cfg.directionGlyphs()
                    && stamp.direction() != TableFlashConfig.Direction.NONE) {
                boolean up = stamp.direction() == TableFlashConfig.Direction.UP;
                String glyph = up ? cfg.upGlyph() : cfg.downGlyph();
                String fallback = up ? TableFlashConfig.DEFAULT_UP_GLYPH : TableFlashConfig.DEFAULT_DOWN_GLYPH;
                if (glyphTexts == null) {
                    glyphTexts = new HashMap<>();
                }
                // Draw-time prefix ONLY: the glyph never enters the stamp or
                // the text mirror; truncation applies downstream.
                glyphTexts.put(c, (glyph != null ? glyph : fallback) + " " + safeText(model.getValueAt(row, c)));
            }
            if (rowScope && driverCol < 0) {
                driverCol = c;
                driverStamp = stamp;
                driverElapsed = elapsed;
                driverWindow = winC;
                driverPhase = phaseFraction;
                driverDecay = decay;
                driverForced = forced;
                driverAware = aware;
            }
        }
        if (styles == null) {
            return null;
        }
        if (rowScope && driverCol >= 0) {
            for (int c = 0; c < columnCount; c++) {
                if (styles.containsKey(c)) {
                    continue; // stamped cells keep their OWN resolution
                }
                // Every other cell of the row takes the stamped cell's flash:
                // the resolver is consulted per column (row, col, the DRIVER's
                // direction/phase, this column's base), then the driver's
                // forced tier, then the built-in ladder of the driver's decay
                // over this cell's base. Glyphs stay column-scoped (above).
                styles.put(c, flashStyle(cfg, row, c, style, driverElapsed, driverWindow,
                        driverPhase, driverStamp.direction(), driverDecay, driverForced, driverAware));
            }
        }
        return new RowFlash(styles, glyphTexts);
    }

    /** Per-column decay: the column's own when set, else the global config's (HARD when none). */
    private static TableFlashConfig.Decay decayForColumn(TableFlashConfig.ColumnFlash cf,
                                                        TableFlashConfig cfg) {
        if (cf != null && cf.decay() != null) {
            return cf.decay();
        }
        return cfg != null ? cfg.decay() : TableFlashConfig.Decay.HARD;
    }

    /** Per-column forced style: the column's own when set, else the global config's (none when legacy). */
    private static TextCell forcedForColumn(TableFlashConfig.ColumnFlash cf, TableFlashConfig cfg) {
        if (cf != null && cf.forcedStyle() != null) {
            return cf.forcedStyle();
        }
        return cfg != null ? cfg.forcedStyle() : null;
    }

    /** Per-column tri-state direction awareness: the column's own when set, else the global config's. */
    private static boolean directionAwareForColumn(TableFlashConfig.ColumnFlash cf,
                                                  TableFlashConfig cfg) {
        if (cf != null && cf.directionAware() != null) {
            return cf.directionAware();
        }
        return cfg != null && cfg.directionAware();
    }

    /**
     * Resolves the flash look for one stamped cell — the style dial
     * (Joe, 2026-12-11): a resolver result &gt; the effective forced style
     * (the column's own when set, else the global) &gt; the built-in DECAY
     * LADDER. Each configured tier is the WHOLE flash look; the built-in
     * ladder applies only when no custom tier answers.
     *
     * <p>Card 3: the built-in tier is the plan's ladder table, phase = elapsed
     * over the cell's resolved window. The DIRECTIONAL base (direction-aware
     * config + a stored UP/DOWN) recolors the foreground BRIGHT_GREEN /
     * BRIGHT_RED at EVERY ladder step; the background and unrelated modifiers
     * always stay the base's own. NO SGR.BLINK anywhere (blink-visibility law).
     */
    private TextCell flashStyle(TableFlashConfig cfg, int row, int col, TextCell base,
                                long elapsed, long window, double phaseFraction,
                                TableFlashConfig.Direction direction,
                                TableFlashConfig.Decay decay, TextCell forced,
                                boolean directionAware) {
        if (cfg != null) {
            TableFlashConfig.FlashStyle resolver = cfg.resolver();
            if (resolver != null) {
                TextCell custom = resolver.apply(row, col, direction, base, phaseFraction);
                if (custom != null) {
                    return custom;
                }
            }
        }
        if (forced != null) {
            return forced;
        }
        Color dirFg = directionAware && direction != TableFlashConfig.Direction.NONE
                ? directionalFg(direction) : null;
        return builtInLadder(base, decay, dirFg, elapsed, window);
    }

    /**
     * The built-in decay ladder, phase = elapsed/window (step boundaries in
     * exact long arithmetic). HARD: one un-stepped bright+BOLD step — byte-for-
     * byte today's look. FADE: [0,1/3) bright+BOLD; [1/3,2/3) bright (BOLD
     * dropped); [2/3,1) NEUTRAL keeps BOLD on the plain fg (weight is the
     * signal) while DIRECTIONAL keeps the fg color without BOLD (the color is
     * the signal). AFTERGLOW: [0,2/5) bright+BOLD; [2/5,1) SGR.DIM replaces
     * BOLD, fg plain (neutral) or directional kept. The background and the
     * base's unrelated modifiers always survive; a flash is a transform of
     * the base (SUN/NE shape).
     */
    private static TextCell builtInLadder(TextCell base, TableFlashConfig.Decay decay,
                                          Color dirFg, long elapsed, long window) {
        boolean bright;
        boolean bold;
        boolean dim;
        switch (decay) {
            case FADE -> {
                if (3 * elapsed < window) {
                    bright = true; bold = true; dim = false;   // [0, 1/3): bright + BOLD
                } else if (3 * elapsed < 2 * window) {
                    bright = true; bold = false; dim = false;  // [1/3, 2/3): bright, BOLD dropped
                } else {
                    bold = dirFg == null;                      // [2/3, 1): the asymmetry pin
                    bright = false; dim = false;
                }
            }
            case AFTERGLOW -> {
                if (5 * elapsed < 2 * window) {
                    bright = true; bold = true; dim = false;   // [0, 2/5): bright + BOLD
                } else {
                    bright = false; bold = false; dim = true;  // [2/5, 1): SGR.DIM replaces BOLD
                }
            }
            default -> {
                bright = true; bold = true; dim = false;       // HARD: the whole window is step 1
            }
        }
        Color fg = dirFg != null ? dirFg : bright ? brighten(base.fg()) : base.fg();
        var mods = base.modifiers().isEmpty()
                ? EnumSet.noneOf(SGR.class)
                : EnumSet.copyOf(base.modifiers());
        if (bold) {
            mods.add(SGR.BOLD);
        } else {
            mods.remove(SGR.BOLD);
        }
        if (dim) {
            mods.add(SGR.DIM); // never BLINK (blink-visibility law, MenuPanel 10/20)
        }
        return new TextCell(' ', fg, base.bg(), mods.toArray(new SGR[0]));
    }

    /** The built-in directional base color: BRIGHT_GREEN for UP, BRIGHT_RED for DOWN. */
    private static Color directionalFg(TableFlashConfig.Direction direction) {
        return direction == TableFlashConfig.Direction.UP
                ? AnsiColor.BRIGHT_GREEN : AnsiColor.BRIGHT_RED;
    }

    /**
     * The config driving the flash LOOK: the instance config, else null
     * (built-in ladder) while a positive legacy window is installed — the
     * legacy look never goes custom — else the static theme default.
     */
    private TableFlashConfig flashStyleSource() {
        TableFlashConfig c = flashConfig;
        if (c != null) {
            return c;
        }
        if (legacyUpdateHighlightMillis > 0) {
            return null; // legacy opt-in: the look is always the built-in ladder
        }
        return defaultFlash;
    }

    /**
     * Returns the bright variant of a foreground color for update emphasis
     * (Joe 2026-12-04, same mapping as {@link MenuPanel}'s brighten — ANSI
     * colors to their BRIGHT_* variants, DEFAULT and already-bright pass
     * through unchanged, RGB scales each channel toward 255 by ×1.4 clamped).
     */
    private static Color brighten(Color c) {
        if (c instanceof AnsiColor a) {
            return switch (a) {
                case BLACK -> AnsiColor.BRIGHT_BLACK;
                case RED -> AnsiColor.BRIGHT_RED;
                case GREEN -> AnsiColor.BRIGHT_GREEN;
                case YELLOW -> AnsiColor.BRIGHT_YELLOW;
                case BLUE -> AnsiColor.BRIGHT_BLUE;
                case MAGENTA -> AnsiColor.BRIGHT_MAGENTA;
                case CYAN -> AnsiColor.BRIGHT_CYAN;
                case WHITE -> AnsiColor.BRIGHT_WHITE;
                default -> a; // DEFAULT and BRIGHT_* pass through unchanged
            };
        }
        if (c instanceof RgbColor rgb) {
            return new RgbColor(
                    (int) Math.min(255, Math.round(rgb.r() * 1.4)),
                    (int) Math.min(255, Math.round(rgb.g() * 1.4)),
                    (int) Math.min(255, Math.round(rgb.b() * 1.4)));
        }
        return c;
    }

    /**
     * Handles arrow, page, home/end, and Emacs-style row navigation keys.
     *
     * @param keyStroke the keystroke to handle
     * @return {@code true} if the keystroke was consumed
     */
    @Override
    public boolean handleKeyStroke(io.jterm.core.input.KeyStroke keyStroke) {
        // Emacs-style key bindings (Ctrl+letter arrives as CHARACTER with ctrl=true)
        if (keyStroke.type() == KeyType.CHARACTER && keyStroke.ctrl()) {
            switch (keyStroke.character()) {
                case 'P', 'p' -> { setSelectedRow(selectedRow - 1); return true; }
                case 'N', 'n' -> { setSelectedRow(selectedRow + 1); return true; }
                case 'V', 'v' -> { pageDown(); return true; }
                default -> { return false; }  // Ignore other Ctrl+letter combos
            }
        }
        switch (keyStroke.type()) {
            case ARROW_UP -> { setSelectedRow(selectedRow - 1); return true; }
            case ARROW_DOWN -> { setSelectedRow(selectedRow + 1); return true; }
            case PAGE_UP -> { pageUp(); return true; }
            case PAGE_DOWN -> { pageDown(); return true; }
            case HOME -> { setSelectedRow(0); return true; }
            case END -> { if (model != null) setSelectedRow(model.getRowCount() - 1); return true; }
            default -> { return false; }
        }
    }

    private void ensureVisible() {
        var visibleRows = Math.max(1, getSize().rows() - 1);
        if (selectedRow < scrollOffset) scrollOffset = selectedRow;
        if (selectedRow >= scrollOffset + visibleRows) scrollOffset = selectedRow - visibleRows + 1;
        if (scrollOffset < 0) scrollOffset = 0;
    }

    /** Scroll down by one viewport height (page down). */
    public void pageDown() {
        int visibleRows = Math.max(1, getSize().rows() - 1);
        int rowCount = model == null ? 0 : model.getRowCount();
        scrollOffset = Math.min(scrollOffset + visibleRows, Math.max(0, rowCount - visibleRows));
        setSelectedRow(scrollOffset);
    }

    /** Scroll up by one viewport height (page up). */
    public void pageUp() {
        int visibleRows = Math.max(1, getSize().rows() - 1);
        scrollOffset = Math.max(0, scrollOffset - visibleRows);
        setSelectedRow(scrollOffset);
    }

    /**
     * Updates bounds and re-ensures the selected row is visible.
     *
     * @param position the new position
     * @param size     the new size
     */
    @Override
    public void setBounds(TerminalPosition position, TerminalSize size) {
        super.setBounds(position, size);
        ensureVisible();
    }

    /**
     * Sets the alignment for a specific column. Out-of-bounds column indices
     * are silently ignored (no exception thrown).
     *
     * @param col       the column index (0-based)
     * @param alignment the alignment to set; if {@code null}, defaults to {@link Alignment#LEFT}
     */
    public void setColumnAlignment(int col, Alignment alignment) {
        int columnCount = model == null ? 0 : model.getColumnCount();
        if (col < 0 || col >= columnCount) {
            return; // silently ignore out-of-bounds
        }
        if (columnAlignments == null || columnAlignments.length != columnCount) {
            columnAlignments = new Alignment[columnCount];
            Arrays.fill(columnAlignments, Alignment.LEFT);
        }
        columnAlignments[col] = (alignment == null) ? Alignment.LEFT : alignment;
        invalidate();
    }

    /**
     * Returns the alignment for the given column. Returns {@link Alignment#LEFT}
     * for out-of-bounds indices or unset columns.
     *
     * @param col the column index (0-based)
     * @return the alignment, or {@code LEFT} if not set or out of bounds
     */
    public Alignment getColumnAlignment(int col) {
        if (columnAlignments == null || col < 0 || col >= columnAlignments.length) {
            return Alignment.LEFT;
        }
        Alignment a = columnAlignments[col];
        return a == null ? Alignment.LEFT : a;
    }

    /**
     * Returns the computed width of the given column (in terminal columns).
     * This is the actual width used during rendering, which may differ from
     * the preferred width depending on available space.
     *
     * @param col the column index (0-based)
     * @return the column width in terminal columns, or 0 if not yet computed or out of bounds
     */
    public int getColumnWidth(int col) {
        if (columnWidths == null || col < 0 || col >= columnWidths.length) {
            return 0;
        }
        return columnWidths[col];
    }

    /**
     * Sets the character drawn between columns. Defaults to {@code "│"}.
     * Use {@code ":"} for label-value config screens, or {@code " "} for
     * no visible separator.
     *
     * @param separator the separator character to draw between columns
     */
    public void setColumnSeparatorChar(String separator) {
        this.columnSeparatorChar = separator != null ? separator : "│";
        invalidate();
    }

    /**
     * Returns the current column separator character.
     *
     * @return the separator character drawn between columns
     */
    public String getColumnSeparatorChar() {
        return columnSeparatorChar;
    }

    /**
     * Returns a defensive copy of all rows currently in the backing model.
     *
     * @return list of rows; each row is a list of cell strings
     */
    public List<List<String>> getTableModelRows() {
        int rowCount = model == null ? 0 : model.getRowCount();
        int columnCount = model == null ? 0 : model.getColumnCount();
        List<List<String>> result = new ArrayList<>();
        for (int r = 0; r < rowCount; r++) {
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < columnCount; c++) {
                cells.add(model.getValueAt(r, c));
            }
            result.add(cells);
        }
        return result;
    }
}
