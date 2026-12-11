package io.jterm.widget;

import io.jterm.style.TextCell;

/**
 * Customization knobs for a {@link Table}'s update flash (Joe's
 * "cell update highlight customization" build, 2026-12-11): how long a
 * freshly changed cell flashes, the decay shape of the flash, whether the
 * flash is cell- or row-scoped, direction-aware styling and glyphs, a
 * change-only/rate-limited stamping policy, and a fully custom flash look.
 *
 * <p>Configs are immutable and built via {@link Builder}. The flash stays
 * off until a table opts in — either the legacy
 * {@link Table#setUpdateHighlightMillis(long)} window (which behaves exactly
 * as before) or a full config via {@link Table#setUpdateHighlight(TableFlashConfig)}.
 * A config with no style overrides ({@code forcedStyle == null && resolver == null})
 * renders the built-in look: today's brightened fg + BOLD, "hard" (one
 * un-stepped flash for the whole window).
 *
 * <p>A config must always be a real flash: {@link Builder#windowMillis(long)}
 * is required and positive. "Off" is expressed by {@code null} (never set a
 * config, or {@link Table#setUpdateHighlight(TableFlashConfig) setUpdateHighlight(null)})
 * — never by a zero window.
 *
 * @param windowMillis    flash window in milliseconds (required, > 0)
 * @param decay           decay shape after the initial flash (default HARD —
 *                        one un-stepped flash for the whole window)
 * @param scope           what lights on an update (default CELL — just the
 *                        touched cells; ROW lights the whole row)
 * @param directionAware  whether stamp decisions record a value direction
 *                        (numeric old-vs-new compare) and recolor the flash
 * @param directionGlyphs whether ▲/▼ prefixes draw on directionally-known
 *                        flashing cells (requires directionAware)
 * @param upGlyph         glyph prefix for UP moves (default "▲" + space)
 * @param downGlyph       glyph prefix for DOWN moves (default "▼" + space)
 * @param onlyIfChanged   skip stamps when the model text didn't actually
 *                        change (false = stamp every emitted event, legacy parity)
 * @param minGapMillis    minimum gap between stamps on one cell (0 = unlimited)
 * @param forcedStyle    the whole flash look when set — overrides the built-in
 *                        ladder (resolver wins over forcedStyle)
 * @param resolver       custom style hook receiving row/col/direction/base/phase;
 *                        a non-null result IS the flash look, null falls through
 *                        to forcedStyle, then the built-in ladder
 */
public record TableFlashConfig(
        long windowMillis,
        Decay decay,
        Scope scope,
        boolean directionAware,
        boolean directionGlyphs,
        String upGlyph,
        String downGlyph,
        boolean onlyIfChanged,
        long minGapMillis,
        TextCell forcedStyle,
        FlashStyle resolver) {

    /** How the flash decays across its window. Default {@link #HARD}. */
    public enum Decay {
        /** One un-stepped bright+bold flash for the whole window (today's look). */
        HARD,
        /** Bright+bold → bright → bold-only tail, stepped at 1/3 and 2/3 of the window. */
        FADE,
        /** Bright+bold → dim afterglow, stepping at 2/5 of the window. */
        AFTERGLOW
    }

    /** How widely a stamped update flashes. Default {@link #CELL}. */
    public enum Scope {
        /** Only the updated cell flashes (today's look). */
        CELL,
        /** Any stamped cell lights the whole row (separators keep the row style; header never flashes). */
        ROW
    }

    /** Direction of a value change, decided at stamp time. */
    public enum Direction {
        /** Value increased. */
        UP,
        /** Value decreased. */
        DOWN,
        /** No direction derivable (non-numeric change, or direction awareness off). */
        NONE
    }

    /**
     * Custom flash style. Return a finished style or a transform of
     * {@code base}; a {@code null} result defers to the next tier of the
     * style dial (the configured forced style, then the built-in ladder).
     *
     * <p>The returned cell is the WHOLE flash look for that cell at that
     * moment — the built-in ladder (brighten/bold, FADE/AFTERGLOW steps)
     * applies only when no custom style resolves. {@code phaseFraction} is
     * elapsed/window in {@code [0, 1)}.
     */
    public interface FlashStyle {
        /**
         * Styles one flashing cell.
         *
         * @param row           the flashing row index (model coordinates)
         * @param col           the flashing column index (model coordinates)
         * @param direction     the stored direction of the change
         * @param base          the cell's resolved non-flash style (transform it,
         *                      or ignore it and return a finished style)
         * @param phaseFraction elapsed/window, in {@code [0, 1)}
         * @return the styled flash cell, or {@code null} to defer to the next
         *         style-dial tier (forced style, then the built-in ladder)
         */
        TextCell apply(int row, int col, Direction direction, TextCell base, double phaseFraction);
    }

    /** Triangle glyphs the built-in defaults use ({@code Symbols} has none). */
    static final String DEFAULT_UP_GLYPH = "▲";
    static final String DEFAULT_DOWN_GLYPH = "▼";

    /**
     * Builds a {@link TableFlashConfig}. Only three things validate —
     * {@code windowMillis > 0} (required), {@code minGapMillis >= 0}, and
     * non-null glyphs. Everything else is nullable-safe: unset or explicitly
     * nulled optional fields fall back to their defaults (built-in look,
     * stamp-always, no rate limit).
     */
    public static final class Builder {
        /** Constructs a fresh builder — equivalently, use a table's fluent helpers. */
        public Builder() {}

        private long windowMillis = 0;
        private Decay decay = Decay.HARD;
        private Scope scope = Scope.CELL;
        private boolean directionAware = false;
        private boolean directionGlyphs = false;
        private String upGlyph = TableFlashConfig.DEFAULT_UP_GLYPH;
        private String downGlyph = TableFlashConfig.DEFAULT_DOWN_GLYPH;
        private boolean onlyIfChanged = false;
        private long minGapMillis = 0;
        private TextCell forcedStyle;
        private FlashStyle resolver;

        /**
         * Sets the flash window (required, positive).
         *
         * @param millis how long a fresh stamp flashes, in milliseconds
         * @return this builder
         */
        public Builder windowMillis(long millis) {
            this.windowMillis = millis;
            return this;
        }

        /**
         * Sets the decay shape. {@code null} resets to {@link Decay#HARD}.
         *
         * @param decay the decay shape, or {@code null} for the default
         * @return this builder
         */
        public Builder decay(Decay decay) {
            this.decay = decay != null ? decay : Decay.HARD;
            return this;
        }

        /**
         * Sets the flash scope. {@code null} resets to {@link Scope#CELL}.
         *
         * @param scope the scope, or {@code null} for the default
         * @return this builder
         */
        public Builder scope(Scope scope) {
            this.scope = scope != null ? scope : Scope.CELL;
            return this;
        }

        /**
         * Enables direction-aware flash colors (up/down derived from the
         * old-vs-new value at stamp time). Off by default.
         *
         * @param directionAware whether upward/downward changes style differently
         * @return this builder
         */
        public Builder directionAware(boolean directionAware) {
            this.directionAware = directionAware;
            return this;
        }

        /**
         * Enables the direction glyph prefix (▲/▼ + space) on flashed cell
         * text. Off by default; only applies when a direction is known.
         *
         * @param directionGlyphs whether flashed text carries the direction glyph
         * @return this builder
         */
        public Builder directionGlyphs(boolean directionGlyphs) {
            this.directionGlyphs = directionGlyphs;
            return this;
        }

        /**
         * Overrides the up glyph.
         *
         * @param glyph the glyph for increasing values (must be non-null)
         * @return this builder
         */
        public Builder upGlyph(String glyph) {
            this.upGlyph = glyph;
            return this;
        }

        /**
         * Overrides the down glyph.
         *
         * @param glyph the glyph for decreasing values (must be non-null)
         * @return this builder
         */
        public Builder downGlyph(String glyph) {
            this.downGlyph = glyph;
            return this;
        }

        /**
         * Stamps a cell only when its model text actually changed since the
         * last event that touched it. Off by default (LEGACY PARITY: the
         * built-in behavior stamps every event the model emits, and quote
         * models emit lazy row-level re-emits — flipping the default would
         * break every existing flash user).
         *
         * @param onlyIfChanged whether unchanged text skips stamping
         * @return this builder
         */
        public Builder onlyIfChanged(boolean onlyIfChanged) {
            this.onlyIfChanged = onlyIfChanged;
            return this;
        }

        /**
         * Rate-limits stamps per cell: a change landing less than this many
         * milliseconds after the cell's previous stamp creation is skipped.
         * 0 (the default) rate-limits nothing.
         *
         * @param millis minimum gap between a cell's stamps, in milliseconds
         * @return this builder
         */
        public Builder minGapMillis(long millis) {
            this.minGapMillis = millis;
            return this;
        }

        /**
         * Forces a fixed flash look: the configured cell is the WHOLE flash
         * style (fg, bg, modifiers as-is), replacing the built-in ladder.
         *
         * @param forcedStyle the flash look, or {@code null} for built-in
         * @return this builder
         */
        public Builder forcedStyle(TextCell forcedStyle) {
            this.forcedStyle = forcedStyle;
            return this;
        }

        /**
         * Installs a per-cell flash-style resolver, the highest tier of the
         * style dial (resolver result &gt; forced style &gt; built-in ladder).
         *
         * @param resolver the style source, or {@code null} for built-in
         * @return this builder
         */
        public Builder resolver(FlashStyle resolver) {
            this.resolver = resolver;
            return this;
        }

        /**
         * Validates and builds the config.
         *
         * @return the immutable config
         * @throws IllegalArgumentException if {@code windowMillis <= 0},
         *         {@code minGapMillis < 0}, or a glyph is {@code null}
         */
        public TableFlashConfig build() {
            if (windowMillis <= 0) {
                throw new IllegalArgumentException(
                        "windowMillis must be > 0 (\"off\" is a null config passed to Table.setUpdateHighlight, not a 0 window)");
            }
            if (minGapMillis < 0) {
                throw new IllegalArgumentException("minGapMillis must be >= 0 (0 = no rate limit)");
            }
            if (upGlyph == null) {
                throw new IllegalArgumentException("upGlyph must be non-null (configure a real glyph)");
            }
            if (downGlyph == null) {
                throw new IllegalArgumentException("downGlyph must be non-null (configure a real glyph)");
            }
            return new TableFlashConfig(windowMillis, decay, scope, directionAware, directionGlyphs,
                    upGlyph, downGlyph, onlyIfChanged, minGapMillis, forcedStyle, resolver);
        }
    }

    /**
     * Per-column override of a flash config (bid/ask fast, last slow — the
     * market-data pattern). Unset fields mean "use the table's global
     * config" for that column; the per-column window is the one required
     * field (it IS the override) and must be positive.
     *
     * @param windowMillis   the column's flash window in milliseconds (required,
     *                       &gt; 0)
     * @param decay          the column's decay shape, or {@code null} = use global
     * @param forcedStyle    the column's forced flash look, or {@code null} = use global
     * @param directionAware tri-state direction awareness: {@code null} = use global,
     *                       {@code TRUE}/{@code FALSE} = force for this column
     * @param onlyIfChanged  whether unchanged text skips stamping for this column
     * @param minGapMillis   the column's rate limit between stamps (0 = none)
     */
    public record ColumnFlash(
            long windowMillis,
            Decay decay,
            TextCell forcedStyle,
            Boolean directionAware,
            boolean onlyIfChanged,
            long minGapMillis) {

        /**
         * Builds a {@link ColumnFlash}. Unlike the global builder, decay and
         * forced style stay {@code null} when unset ("use global") — null is
         * meaningful here, so those setters never substitute a default.
         */
        public static final class Builder {
            /** Constructs a fresh per-column builder; unset stays "use global". */
            public Builder() {}

            private long windowMillis = 0;
            private Decay decay;
            private TextCell forcedStyle;
            private Boolean directionAware;
            private boolean onlyIfChanged = false;
            private long minGapMillis = 0;

            /**
             * Sets the column's flash window (required, positive).
             *
             * @param millis the column's flash window in milliseconds
             * @return this builder
             */
            public Builder windowMillis(long millis) {
                this.windowMillis = millis;
                return this;
            }

            /**
             * Sets the column's decay shape; {@code null} = use the global config's.
             *
             * @param decay the column's decay shape, or {@code null} for global
             * @return this builder
             */
            public Builder decay(Decay decay) {
                this.decay = decay;
                return this;
            }

            /**
             * Sets the column's forced flash look; {@code null} = use the global
             * config's.
             *
             * @param forcedStyle the column's flash look, or {@code null} for global
             * @return this builder
             */
            public Builder forcedStyle(TextCell forcedStyle) {
                this.forcedStyle = forcedStyle;
                return this;
            }

            /**
             * Sets the column's tri-state direction awareness; {@code null} = use
             * the global config's, {@code TRUE}/{@code FALSE} = force.
             *
             * @param directionAware the column's direction awareness, or {@code null} for global
             * @return this builder
             */
            public Builder directionAware(Boolean directionAware) {
                this.directionAware = directionAware;
                return this;
            }

            /**
             * Sets whether unchanged text skips stamping for this column.
             *
             * @param onlyIfChanged whether unchanged text skips stamping
             * @return this builder
             */
            public Builder onlyIfChanged(boolean onlyIfChanged) {
                this.onlyIfChanged = onlyIfChanged;
                return this;
            }

            /**
             * Sets the column's rate limit between stamps.
             *
             * @param millis minimum gap between the column cell's stamps in milliseconds
             * @return this builder
             */
            public Builder minGapMillis(long millis) {
                this.minGapMillis = millis;
                return this;
            }

            /**
             * Validates and builds the per-column override.
             *
             * @return the immutable per-column override
             * @throws IllegalArgumentException if {@code windowMillis <= 0}
             *         or {@code minGapMillis < 0}
             */
            public ColumnFlash build() {
                if (windowMillis <= 0) {
                    throw new IllegalArgumentException(
                            "column windowMillis must be > 0 (it IS the per-column override)");
                }
                if (minGapMillis < 0) {
                    throw new IllegalArgumentException("minGapMillis must be >= 0 (0 = no rate limit)");
                }
                return new ColumnFlash(windowMillis, decay, forcedStyle, directionAware,
                        onlyIfChanged, minGapMillis);
            }
        }
    }
}
