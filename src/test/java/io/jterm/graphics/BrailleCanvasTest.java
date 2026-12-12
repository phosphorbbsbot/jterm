package io.jterm.graphics;

import io.jterm.core.Terminal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BrailleCanvas law tests (Joe, 2026-12-11 — "replace the low res ANSI
 * graphics with the dot-grid characters in jterm when the terminal supports
 * it"). One canvas pixel = one braille dot; a 2×4 dot grid lives in each
 * terminal cell (U+2800–U+28FF, 8 sub-pixels), 2 px wide × 4 px tall.
 *
 * <ul>
 *   <li>bit law: the canvas cell char is 0x2800 + the OR of the sub-bit of
 *       every painted pixel (historic braille dot numbering: 1,2,3 down the
 *       left column, 7/8 bolted on underneath).</li>
 *   <li>blank law: unpainted cells render U+2800 (a 1-column invisible
 *       cell) — never a space, so braille rows stay column-aligned.</li>
 *   <li>line law: Bresenham strokes paint every pixel they pass.</li>
 *   <li>bounds law: out-of-canvas pixels are ignored, never throw.</li>
 * </ul>
 */
class BrailleCanvasTest {

    @Test
    void dotAtTopLeftIsFirstBrailleGlyph() {
        var cv = new BrailleCanvas(4, 4);
        cv.dot(0, 0);
        assertEquals("\u2801", cv.rows().get(0).substring(0, 1),
            "px (0,0) = the bit-0 dot = U+2801 ⠁");
        assertEquals("\u2800", cv.rows().get(0).substring(1, 2),
            "the neighboring blank cell renders the blank braille cell U+2800");
    }

    @Test
    void allEightBitsMergeIntoTheFullDot() {
        var cv = new BrailleCanvas(2, 4);
        for (int y = 0; y < 4; y++) for (int x = 0; x < 2; x++) cv.dot(x, y);
        assertEquals("\u28FF", cv.rows().get(0),
            "all 8 dots painted in one cell = U+28FF ⣿");
    }

    @Test
    void dotBitLayoutFollowsHistoricBrailleOrdering() {
        var cv = new BrailleCanvas(2, 4);
        cv.dot(1, 0); // right column, first row → historic dot 4 → bit 0x08
        assertEquals("\u2808", cv.rows().get(0).substring(0, 1));
        cv.clear();
        cv.dot(0, 3); // left column, bottom row → historic dot 7 → bit 0x40
        assertEquals("\u2840", cv.rows().get(0).substring(0, 1));
    }

    @Test
    void horizontalLinePaintsBothColumnDots() {
        var cv = new BrailleCanvas(4, 4);
        cv.line(0, 0, 3, 0);
        // px (0,0)+(1,0) merge into cell 0 (bits 0x01|0x08 = 0x09 ⠉); same for cell 1
        assertEquals("\u2809\u2809", cv.rows().get(0).substring(0, 2));
    }

    @Test
    void blankCellIsWidthSafePadding() {
        var cv = new BrailleCanvas(6, 4);
        assertEquals(3, cv.rows().get(0).length(), "6 px = 3 cells → 3 glyphs of one column each");
        assertEquals("\u2800\u2800\u2800", cv.rows().get(0));
    }

    @Test
    void outOfBoundsPixelsAreIgnored() {
        var cv = new BrailleCanvas(2, 4);
        assertDoesNotThrow(() -> {
            cv.dot(-1, -1);
            cv.dot(5, 9);
        });
        assertEquals("\u2800", cv.rows().get(0), "purely out-of-bounds dots paint nothing");
        // A clamped line still paints its in-canvas pixels: (-3,-3)→(30,30)
        // passes (0,0) and (1,1) → one cell carrying both dots (0x01|0x10).
        var cv2 = new BrailleCanvas(2, 4);
        cv2.line(-3, -3, 30, 30);
        assertEquals("\u2811", cv2.rows().get(0));
    }

    @Test
    void diagonalLinePaintsEveryPixelItPasses() {
        var cv = new BrailleCanvas(4, 4);
        cv.line(0, 0, 3, 3);
        int painted = 0;
        for (String row : cv.rows()) {
            for (int i = 0; i < row.length(); i++) {
                if (row.charAt(i) != '\u2800') painted++;
            }
        }
        assertEquals(2, painted,
            "a 4-px diagonal touches exactly one pixel per cell column (4 cells … deduped by cell)");
    }

    @Test
    void zeroSizedCanvasIsSafe() {
        assertDoesNotThrow(() -> {
            var cv = new BrailleCanvas(0, 0);
            cv.dot(0, 0);
            assertTrue(cv.rows().isEmpty());
        });
    }
}
