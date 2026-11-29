package io.jterm.ansifilm;

import io.jterm.core.MockTerminal;
import io.jterm.core.TerminalSize;
import io.jterm.core.input.KeyStroke;
import io.jterm.core.input.KeyType;
import io.jterm.screen.DefaultScreen;
import io.jterm.window.DefaultTextGUI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AnsiFilmScreen seek-at-open laws (BBS films watch/resume card t_81745453):
 * the player's init path accepts an arbitrary frame index so a resume starts
 * AT the saved frame, and the playhead is readable at the exit for the BBS's
 * quit-event progress write.
 *
 * <ul>
 *   <li><b>SEEK-AT-OPEN</b> — the 4-arg ctor sets the playhead at the init
 *       path: the first emitted frame is the START frame's body, emitted as a
 *       FULL repaint (the previousFrame==null law holds at any index — the
 *       resume's first paint repaints from scratch, deltas only after).</li>
 *   <li><b>3-ARG COMPAT</b> — the legacy 3-arg ctor starts at frame 0 exactly
 *       as before (byte-identical to the existing full-repaint law).</li>
 *   <li><b>SEED CLAMP</b> — a start index outside {@code [0, frameCount-1]}
 *       (a stale bigger pack on disk, a negative mark) clamps into range at
 *       init: the player never starts past the last frame and never throws
 *       from the ctor.</li>
 *   <li><b>PLAYHEAD ACCESSORS</b> — {@code playedFrame()} is the index of the
 *       last fully-emitted frame (the frame the user LEFT OFF ON; -1 before
 *       any frame); {@code playedToEnd()} is true only after the final frame
 *       has been emitted. These are the values the BBS stores at the single
 *       quit/end event — no new transport, no per-frame calls.</li>
 * </ul>
 */
class AnsiFilmScreenResumeTest {

    /** Four frames, one row of two chars each, every body distinct by index. */
    private static final String FILM_4 = String.join("\n",
            "FORMAT pfilm1",
            "COUNT 4",
            "COLS 2 ROWS 1",
            "FRAME 100",
            "A0",
            "END",
            "FRAME 100",
            "B1",
            "END",
            "FRAME 100",
            "C2",
            "END",
            "FRAME 100",
            "D3",
            "END");

    private record Rig(MockTerminal terminal, DefaultTextGUI gui) {
        AnsiFilmScreen screen(AnsiFilm film, Runnable onExit, int startFrame) {
            return new AnsiFilmScreen(film, gui, onExit, startFrame);
        }
    }

    private static Rig rig() {
        var terminal = new MockTerminal(new TerminalSize(4, 3));
        var gui = new DefaultTextGUI(new DefaultScreen(terminal));
        return new Rig(terminal, gui);
    }

    private static AnsiFilm film(String src) {
        return AnsiFilm.parse(src);
    }

    /** Reads escapes readably in failure messages. */
    private static String repr(String s) {
        return s.replace("\u001B", "<ESC>");
    }

    private static AnsiFilmScreen resume(Rig r, int startFrame, ScriptedInput input) throws java.io.IOException {
        var screen = r.screen(film(FILM_4), () -> { }, startFrame);
        screen.playback(new ScriptedClock(), input);
        return screen;
    }

    @Test
    @DisplayName("SEEK-AT-OPEN: the first emitted frame is the start frame, emitted as a FULL repaint")
    void seekAtOpenEmitsTheStartFrameAsFullRepaint() throws Exception {
        var r = rig();
        var screen = r.screen(film(FILM_4), () -> { }, 2);
        screen.tick(); // the only emission so far

        // Full repaint shape at ANY starting index: autowrap off, cursor home,
        // one SGR reset, every cell of every row, autowrap on — and the body
        // is frame 2's ("C2"), not frame 1's.
        assertEquals("\u001B[?7l"
                        + "\u001B[1;1H\u001B[0mC2"
                        + "\u001B[?7h",
                r.terminal().getOutput(), repr(r.terminal().getOutput()));

        r.terminal().clearOutput();
        screen.tick();
        // The NEXT frame is a tracker delta against frame 2 — unchanged cells
        // drop out, so only frame 3's body rides the delta.
        assertEquals("\u001B[1;1HD3",
                r.terminal().getOutput(), repr(r.terminal().getOutput()));
    }

    @Test
    @DisplayName("3-ARG COMPAT: the legacy ctor starts at frame 0 (the unchanged full-repaint first frame)")
    void legacyCtorStartsAtFrameZero() throws Exception {
        var r = rig();
        var screen = new AnsiFilmScreen(film(FILM_4), r.gui(), () -> { });
        screen.tick();
        assertEquals("\u001B[?7l"
                        + "\u001B[1;1H\u001B[0mA0"
                        + "\u001B[?7h",
                r.terminal().getOutput(), repr(r.terminal().getOutput()));
    }

    @Test
    @DisplayName("PLAYHEAD: a mid-film quit reports the last fully-emitted frame; playedToEnd is false")
    void quitMidFilmReportsTheLastFullyEmittedFrame() throws Exception {
        var r = rig();
        var input = new ScriptedInput(() -> { });
        // space skips frame 0 (frame 1 emits at once), space skips frame 1
        // (frame 2 emits at once), ESC quits during frame 2's wait: frames
        // 0, 1, 2 were fully emitted — the frame fully on screen at the
        // quit-ack is frame 2, so that is the mark the BBS saves.
        input.queue.addAll(List.of(
                new KeyStroke(KeyType.CHARACTER, ' ', false, false, false),
                new KeyStroke(KeyType.CHARACTER, ' ', false, false, false),
                new KeyStroke(KeyType.ESCAPE)));

        var screen = resume(r, 0, input);

        assertEquals(2, screen.playedFrame(),
                "the last fully-emitted frame is index 2 (frames 0, 1, 2 emitted)");
        assertFalse(screen.playedToEnd(), "a mid-film quit is not a played-to-end");
        assertEquals(3, input.timeouts.size(), "playback stopped at the quit");
    }

    @Test
    @DisplayName("PLAYHEAD: the natural end reports the final frame and playedToEnd true; fresh player reports -1")
    void naturalEndReportsFinalFrameAndPlayedToEnd() throws Exception {
        var r = rig();
        var input = new ScriptedInput(() -> { }); // waits burn fully; no keys
        var screen = resume(r, 0, input);

        assertTrue(screen.playedToEnd(), "the film played to its end");
        assertEquals(3, screen.playedFrame(), "the final frame was fully emitted");
        assertEquals(4, input.timeouts.size(), "every frame's wait opened once");
    }

    @Test
    @DisplayName("PLAYHEAD: -1 before any frame is emitted, whatever the start index")
    void freshPlayerReportsNoFramesYet() throws Exception {
        var r = rig();
        var screen = r.screen(film(FILM_4), () -> { }, 3);
        assertEquals(-1, screen.playedFrame(), "no frame has been emitted");
        assertFalse(screen.playedToEnd(), "nothing has played yet");
    }

    @Test
    @DisplayName("SEED CLAMP: negative and out-of-range start indices clamp into [0, frameCount-1]")
    void startFrameClampsIntoRange() throws Exception {
        for (int seed : new int[] {-1, -100, 4, 999}) {
            var r = rig();
            var screen = r.screen(film(FILM_4), () -> { }, seed);
            screen.tick();
            String out = r.terminal().getOutput();
            assertTrue(!out.contains("IllegalStateException")
                            && (out.contains("A0") || out.contains("D3")),
                    "a clamped seed plays from frame 0 or the last frame: seed " + seed
                            + " -> " + repr(out));
            int expected = seed < 0 ? 0 : 3;
            assertTrue(expected == 0 ? out.contains("A0") : out.contains("D3"),
                    "seed " + seed + " clamps to frame " + expected + ": " + repr(out));
        }
    }
}
