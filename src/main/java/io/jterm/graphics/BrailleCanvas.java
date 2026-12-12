package io.jterm.graphics;

import io.jterm.style.TextCell;

import java.util.ArrayList;
import java.util.List;

/**
 * Braille pixel canvas — one logical pixel per braille dot. Each terminal
 * cell (through the {@code U+2800–U+28FF} braille block) carries a 2 wide ×
 * 4 tall grid of dots, so a canvas of {@code pxW × pxH} pixels emits
 * {@code ceil(pxW/2)} columns × {@code ceil(pxH/4)} rows of glyphs at 8
 * sub-pixels per cell — 8× the resolution of one-char-per-cell art.
 *
 * <p><strong>Bit law:</strong> a cell's glyph is {@code 0x2800 | bits} with
 * the historic braille dot numbering — dots 1,2,3 run down the LEFT column
 * (bits 0x01, 0x02, 0x04), dots 4,5,6 the RIGHT (0x08, 0x10, 0x20), and
 * dots 7/8 (0x40, 0x80) bolted on as the bottom row. The blank cell
 * (U+2800) pads rows so every glyph stays one column wide — never a space,
 * which would break column alignment inside monospace rows.</p>
 *
 * <p><strong>Wire law:</strong> consumers only stamp braille glyphs when
 * {@code Terminal#brailleCapable()} — a CP437 wire has no braille byte and
 * {@code SocketTerminal#putCharacter} would degrade every glyph to a space.
 * Callers keep their legacy render for {@code terminal() == null}.</p>
 *
 * <p>(Joe, 2026-12-11 — replace the low res ANSI graphics with the dot-grid
 * characters when the terminal supports it.)</p>
 */
public final class BrailleCanvas {

    /** Cell = 2 px wide; the left/right sub-bit for each pixel row. */
    private static final int[][] BITS = {
        {0x01, 0x08}, // row 0: dots 1 (left), 4 (right)
        {0x02, 0x10}, // row 1: dots 2, 5
        {0x04, 0x20}, // row 2: dots 3, 6
        {0x40, 0x80}, // row 3: dots 7, 8
    };
    private static final char BLANK = '\u2800';

    private final int pxW;
    private final int pxH;
    private final int cols;
    private final int rows;
    private final byte[] buf; // per-cell dot bits
    private final int[] colorAtCell; // paint-order index of the LAST pixel stamped in the cell (color tiebreak)

    /**
     * Creates a canvas of the given pixel dimensions.
     *
     * @param pxW width in pixels (2 per cell column)
     * @param pxH height in pixels (4 per cell row)
     */
    public BrailleCanvas(int pxW, int pxH) {
        this.pxW = Math.max(0, pxW);
        this.pxH = Math.max(0, pxH);
        this.cols = (this.pxW + 1) / 2;
        this.rows = (this.pxH + 3) / 4;
        this.buf = new byte[this.cols * this.rows];
        this.colorAtCell = new int[this.cols * this.rows];
    }

    public int cellCols() {
        return cols;
    }

    public int cellRows() {
        return rows;
    }

    public int pxWidth() {
        return pxW;
    }

    public int pxHeight() {
        return pxH;
    }

    /** Paints one pixel; out-of-canvas coordinates are ignored (never throw). */
    public void dot(int x, int y, int paletteIndex) {
        final var p = clamp(x, y);
        if (p == null) return;
        int cx = p[0] / 2, cy = p[1] / 4;
        int idx = cy * cols + cx;
        buf[idx] |= (byte) BITS[p[1] % 4][p[0] % 2];
        colorAtCell[idx] = paletteIndex;
    }

    /** Convenience {@code dot(x, y, 0)}. */
    public void dot(int x, int y) {
        dot(x, y, 0);
    }

    /** Bresenham stroke; paints every pixel the ideal line passes, inclusive. */
    public void line(int x0, int y0, int x1, int y1, int paletteIndex) {
        x0 = Math.round(x0);
        y0 = Math.round(y0);
        x1 = Math.round(x1);
        y1 = Math.round(y1);
        int dx = Math.abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
        int dy = -Math.abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
        int err = dx + dy;
        while (true) {
            dot(x0, y0, paletteIndex);
            if (x0 == x1 && y0 == y1) break;
            int e2 = 2 * err;
            if (e2 >= dy) { err += dy; x0 += sx; }
            if (e2 <= dx) { err += dx; y0 += sy; }
        }
    }

    /** Convenience single-palette stroke. */
    public void line(int x0, int y0, int x1, int y1) {
        line(x0, y0, x1, y1, 0);
    }

    /** Clears every pixel. */
    public void clear() {
        java.util.Arrays.fill(buf, (byte) 0);
        java.util.Arrays.fill(colorAtCell, 0);
    }

    /** The glyph for cell (c, r) — U+2800 when unpainted. */
    public char cellChar(int c, int r) {
        if (c < 0 || r < 0 || c >= cols || r >= rows) return BLANK;
        return (char) (0x2800 + (buf[r * cols + c] & 0xFF));
    }

    /**
     * The glyph for cell (c, r), or null when the cell is unpainted (the
     * stamped consumer prints only painted cells so grid/ticks survive).
     */
    public Character paintedCell(int c, int r) {
        if (c < 0 || r < 0 || c >= cols || r >= rows) return null;
        int bits = buf[r * cols + c] & 0xFF;
        return bits == 0 ? null : (char) (0x2800 + bits);
    }

    /** Paint-order index of the last pixel stamped into a painted cell; 0 when none. */
    public int cellPalette(int c, int r) {
        if (c < 0 || r < 0 || c >= cols || r >= rows) return 0;
        return colorAtCell[r * cols + c];
    }

    /** Rows of glyph strings (blank cells = U+2800), {@code cellRows()} rows. */
    public List<String> rows() {
        var out = new ArrayList<String>(rows);
        for (int r = 0; r < rows; r++) {
            var sb = new StringBuilder(cols);
            for (int c = 0; c < cols; c++) sb.append(cellChar(c, r));
            out.add(sb.toString());
        }
        return out;
    }

    /**
     * Stamps every painted cell of this canvas into the graphics context —
     * ONLY painted cells are written, so whatever the caller drew beneath
     * (grid dots, axis ticks) survives where the canvas is blank.
     *
     * @param g    target graphics
     * @param colX plot origin column (cells)
     * @param rowY plot origin row (cells)
     * @param base the base TextCell whose fg/bg/modifiers carry through
     * @return the number of cells stamped
     */
    public int stamp(io.jterm.graphics.TextGraphics g, int colX, int rowY, TextCell base) {
        int painted = 0;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                Character ch = paintedCell(c, r);
                if (ch != null) {
                    g.setCell(colX + c, rowY + r,
                        new TextCell(String.valueOf(ch), base.fg(), base.bg(), base.modifiers()));
                    painted++;
                }
            }
        }
        return painted;
    }

    private int[] clamp(int x, int y) {
        if (x < 0 || y < 0 || x >= pxW || y >= pxH) return null;
        return new int[]{x, y};
    }
}
