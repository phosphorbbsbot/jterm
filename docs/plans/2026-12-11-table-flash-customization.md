# Table Flash Customization Sprint — 2026-12-11

Zero-recon plan for Joe's "cell update highlight customization" build in the
**jterm** repo (~/Projects/jterm). Works on branch
`feature/table-flash-customization` (task branches per card). Joe, 2026-12-11:
"Please implement them, make sure to use TDD and the developer agent. Also
implement a demo app." — the features are exactly the 12/11 brainstorm: custom
flash style, direction-aware colors, glyphs, stepped fades, afterglow, per-column
config, row scope, only-if-changed + rate limit, config bundler, theme default,
live-tuned demo.

Every card: strict TDD (RED evidence BEFORE GREEN — quote the failing test run),
commit with bare `git commit` (repo-local identity "Phosphor BBS" is configured —
do NOT pass -c user.name/-c user.email), stage ONLY your allowlisted files,
NEVER push, NEVER touch `analysis/` (pre-existing untracked dir). Build law:
`export JAVA_HOME=/opt/homebrew/opt/openjdk` first (bare `java` on PATH is a
broken stub; JEP-512 pitfall). Test command is module-root maven:
`mvn test -Dtest='<YourTestClassName>'` — NEVER run the full suite inside a card
(the dispatcher runs it). No sleeps in tests — use the existing clock seam.

## Current flash machinery (verified facts)

- `src/main/java/io/jterm/widget/Table.java` (1,137 lines at plan time):
  - `recentUpdates` `ConcurrentHashMap<Long,Long>` cellKey→stamp (L164);
    `updateHighlightMillis` volatile (L167); `clock` LongSupplier seam (L170);
    `expiryTimer` AnimationTimer **10fps → sweepExpired** (L333-341).
  - `setUpdateHighlightMillis(long)` (L182): <0 throws IAE; 0 = off (default);
    `getUpdateHighlightMillis()` (L195) — the demo reads it; signature must stay.
  - Stamps: `stampRecentUpdates` (L224) putIfAbsent **first-stamp-wins** law
    (Joe 2026-12-09, commit aa9f5c9): a lazy re-emit must not restart a flash;
    column -1 stamps the whole row span; a genuinely re-changed cell re-flashes
    only after its CURRENT window expires.
  - Remaps: `remapStampsAfterRowInsert` (L263) / `...RowRemoval` (L287):
    stamps MOVE with row adds/removes (Joe 12/04); STRUCTURE_CHANGED drops whole.
  - `tableChanged` (L351): CELLS_CHANGED/ROWS_CHANGED stamp; selection slide laws.
  - Draw: `drawRow` (L877) — `cellOverrides` map col→TextCell, text AND padding
    flash; separators keep row style; `freshCellOverrides` (L918) lazily expires
    + returns null fast when nothing pending; `flashedCell` (L949) = brighten(fg)
    + BOLD, bg + other modifiers intact; `brighten` (L963) ANSI→BRIGHT_*,
    RGB ×1.4, DEFAULT/BRIGHT passthrough.
  - Test hooks: `setClockForTesting(LongSupplier)`, `sweepExpiryForTesting()`,
    `expiryTimerRunningForTesting()`, `updateStampForTesting(row,col)`.
- `src/test/java/io/jterm/widget/TableUpdateHighlightTest.java` — the harness
  pattern to COPY: `draw()` renders via `table.setBounds(...)` + `ScreenBuffer` +
  `table.draw(new TextGraphics(buf))`; assertions are scan-based (data row i at
  y=i+1, header y=0 skipped); `LazyRowModel extends AbstractTableModel` fires
  `fireCellsChanged(row,row,col)` (genuine change shape) vs
  `fireRowsChanged(row,row)` (lazy row re-emit shape). Data row y-offset and
  scan approach are LAWS — reuse, don't re-derive.
- `io.jterm.demo.TableFlashDemo` (run: `mvn -q compile && java -cp
  target/classes io.jterm.demo.TableFlashDemo`, optional args
  [tick-period-ms] [highlight-window-ms]). RENDER LAW (commit 348b6ca): direct
  ScreenBuffer path — NO WindowImpl; 20fps copy loop + one BLOCKING
  `terminal.readInput()` on main; table gets first refusal (Ctrl+P/N).
- Model API: `TableModelEvent(type, firstRow, lastRow, column)` — carries NO
  values; column < 0 = all columns. `DefaultTableModel.setValueAt(int row,
  int col, String value)` fires column-scoped CELLS_CHANGED.
- `io.jterm.style.Theme` is a 12-component record — DO NOT add components
  (constructor churn across 10 built-in themes). Theme default rides on a static.
- `io.jterm.util.Symbols` has NO triangle glyphs — use literal strings.
- mvn = /opt/homebrew/bin/mvn. Full suite ≈ 3,466 tests (commit aa9f5c9).
- Backward-compat law: every existing table renders TODAY exactly as today when
  nothing is opted in; `TableUpdateHighlightTest` stays green unmodified.

## Public API contract (all cards, final shape)

```java
// NEW src/main/java/io/jterm/widget/TableFlashConfig.java
public final class TableFlashConfig {
    public enum Decay { HARD, FADE, AFTERGLOW }   // default HARD
    public enum Scope { CELL, ROW }               // default CELL
    public enum Direction { UP, DOWN, NONE }

    /** Custom flash style. Return a finished style or a transform of base; null = built-in. */
    public interface FlashStyle {
        TextCell apply(int row, int col, Direction direction, TextCell base, double phaseFraction);
    }

    public static final class Builder { /* windowMillis(long); decay(Scope/Decay); scope(Scope);
        directionAware(boolean); directionGlyphs(boolean); upGlyph(String); downGlyph(String);
        onlyIfChanged(boolean); minGapMillis(long); forcedStyle(TextCell); resolver(FlashStyle);
        build() → validate: windowMillis > 0 else IAE; minGapMillis >= 0;
        glyphs non-null; all other fields nullable-safe */ }

    public static final class ColumnFlash { /* per-column override: windowMillis(long > 0,
        required), decay/forcedStyle nullable (= use global), Boolean directionAware (null =
        global), boolean onlyIfChanged, long minGapMillis; builder same shape */ }
}
```

Table additions:
```java
public void setUpdateHighlight(TableFlashConfig cfg);   // null = off
public TableFlashConfig getUpdateHighlight();            // current, or null when legacy-only/off
public void setColumnFlash(int col, TableFlashConfig.ColumnFlash cf); // OOB col: silently ignored (constraint-API law)
public void clearColumnFlash(int col);
// static theme-default (Theme record untouched — deviation noted):
public static void setDefaultFlash(TableFlashConfig cfg); // null clears
// instance with cfg==null && updateHighlightMillis==0 consults the static default;
// instance config / legacy millis > 0 always win over the static default.
```

Legacy semantics (pin, Card 1): `setUpdateHighlightMillis(0)` == `setUpdateHighlight(null)`
UNLESS the static default is set (legacy 0 = "instance off" → static default applies;
pass a 0-window… no — pin hard: legacy 0 + no static = off; legacy 0 + static =
static applies — this makes `getUpdateHighlightMillis()` return the static default's
window in that state, keeping the demo's 0-toggle meaningful). Legacy `n>0` maps to
`config{windowMillis=n, decay=HARD, scope=CELL, directionAware=false, onlyIfChanged=false,
minGapMillis=0}` — stamp-always, exactly today's behavior. `setUpdateHighlightMillis`
REPLACES any config (getUpdateHighlight() then returns the synthesized legacy config or null).
`getUpdateHighlightMillis()` returns the EFFECTIVE window (config / legacy / static default).

Stamping semantics (Card 2, per cell): window = columnFlash.window override else global;
`onlyIfChanged` same resolution, default false (LEGACY PARITY — Joe's change-only feature
is opt-in via the builder; flipping the default would break every existing flash user);
`minGapMillis` compares against the cell's PREVIOUS stamp creation time (kept in the stamp
record even after expiry) — skip the stamp when `now - prev < gap` and leave the cell
unstamped. onlyIfChanged: compare model text vs the per-cell text mirror; equal → skip
stamp entirely; mirror updates for every event cell REGARDLESS of stamp decision (never
drift). `Direction` decided at stamp time and STORED with the stamp (creationMillis +
direction): numeric compare of old vs new (strip `$`, `,`, whitespace; both parse →
UP/DOWN/=; parse failure → NONE). putIfAbsent miss on an ACTIVE window does not refresh
stamp or direction (first-stamp-wins law unchanged); a re-stamp after expiry evaluates fresh.
Mirror: second CHM cellKey→String; remapped with the SAME insert/remove mapping as stamps;
STRUCTURE_CHANGED + setModel + flash-off drop it whole.

Presentation (Card 3) — ladders over the base (NEUTRAL base = today's brighten+bold;
DIRECTIONAL base = BRIGHT_GREEN/BRIGHT_RED fg + BOLD, bg kept), fraction of window:
| shape | step 1 | step 2 | step 3 |
|---|---|---|---|
| HARD | [0,1) bright+bold | — | — |
| FADE | [0,1/3) bright+bold | [1/3,2/3) bright only (bold dropped) | [2/3,1) bold only, fg plain (neutral) / directional fg kept (color survives the tail) |
| AFTERGLOW | [0,2/5) bright+bold | [2/5,1) SGR.DIM replaces bold, fg plain (neutral) / directional fg kept | — |

- Custom `forcedStyle` / `resolver`: the configured TextCell/function is the WHOLE flash
  look — the ladder applies only to built-in styles. Precedence at draw:
  resolver(non-null result) > forcedStyle > directional > built-in ladder.
- `Scope.ROW`: any stamped cell in the row → every cell of that row (text + padding)
  flashes; separators keep row style; header never flashes (header is bold by design).
- Glyphs: directionKnown + directionGlyphs → displayed text = glyph + ' ' + text
  (truncation applies; RIGHT-aligned cells keep padding intact). Only the actually
  updated (stamped) column carries the glyph when Scope.ROW.
- phaseFraction passed to resolver = elapsed/window in [0,1).
- NO SGR.BLINK anywhere (blink-visibility law, MenuPanel 10/20: clients coalesce
  bracketed blink against frame floods).

## Card 2 (stamp intelligence) — verifier notes

- Stamp record becomes (creationMillis, Direction) per cell; a SECOND map keeps the
  previous stamp creation AFTER expiry (minGap compares against it — gap law holds vs
  expired stamps too). Mirror map remaps WITH stamps; cleared on STRUCTURE_CHANGED /
  setModel / flash-off.
- Direction is decided at STAMP time; an active-window putIfAbsent miss never refreshes
  stamp or direction (first-stamp-wins); a gap-blocked attempt does nothing except mirror
  update. Built-in style stays neutral bright+bold in Card 2 — the dial receives the real
  Direction (resolver tests assert UP/DOWN/NONE delivery); directional COLORS + ladders
  are Card 3.

## Card 3 (presentation) — verifier notes
- Per-column override resolution goes LIVE: window/decay/directionAware/onlyIfChanged/
  minGap/forcedStyle — column value when set, else global. This REPLACES the Card 2
  "column overrides inert" pin — amending THAT ONE pin in TableFlashStampingTest is
  sanctioned (the inertness law was card-2-scoped); no other StampingTest law changes.
- Direction facts (Card 2 landed): record = (creationMillis, Direction); dial receives
  real UP/DOWN/NONE only under directionAware=true (non-direction-aware configs still
  deliver NONE, so card-1 pins held verbatim); mirror seeded at INSTALL time and
  re-seeded when found empty; gap history survives expiry + flash-off and rides the
  shared remap; glyphs are DRAW-TIME prefixes on the stamped column (cell scope).
- Ladder pin (exact): DIRECTIONAL FADE step 3 = directional fg KEPT without bold (the
  color is the signal); NEUTRAL FADE step 3 = plain fg + bold (weight is the signal).
  AFTERGLOW phase 2 = SGR.DIM replaces bold; directional phase 2 = DIM + directional fg.

## Dispatcher ratifications (Card 1 @ 6b9f4ef — binding for cards 2–4)
1. `getUpdateHighlight()` after `setUpdateHighlightMillis(n>0)` returns the SYNTHESIZED
   legacy config; null only when OFF.
2. A resolver returning null falls through to forcedStyle, then built-in (declining
   resolver defers — "null = built-in" is the dial's bottom tier, per-tier).
3. `decay(null)`/`scope(null)` reset to defaults; `setColumnFlash(col, null)` clears
   (nullable-safe law).
4. Custom tiers render exactly as configured — the built-in look never rides on top.
5. Static default is process-wide: every test class clears it in @AfterEach (cards 2+
   copy this hygiene).

## Dispatcher notes (Card 3 — sweep nuance)
`sweepExpired`'s map-level `removeIf` must not prematurely drop a stamp whose COLUMN
window exceeds the global one — prune with the max effective window (config/columns) or
per-key window checks. Per-column window is also the expiry driver in `freshCellOverrides`.

## Cards (dispatched ONE AT A TIME, dispatcher verified each before stacking)

> SPRINT CLOSED 2026-12-11 (dispatcher): all four cards landed and verified —
> 1 flash-config @ 6b9f4ef (28 laws), 2 flash-stamp @ 0675b53 (21 laws),
> 3 flash-draw @ 89f55b2 (19 laws; sanctioned amendment = the card-2-scoped
> neutral-for-both pin), 4 flash-demo @ fe77f84 (25 laws over the extracted
> preset core; pty smoke = pyte-decoded frames, all 10 tickers + BOLD flash
> cells + clean Q exit). Whole-repo gate: 3,559/0/0 (baseline 3,466 + 93 new).
> Card 4 worktree had been cut one commit early (from 89f55b2, missing the
> plan patch); rebase onto 5b45472 resolved it — final demo commit carried
> only its two files. Merged feature/table-flash-customization → main
> fast-forward. Push + v0.1.11 release pending Joseph.


### Card 1 — flash-config: TableFlashConfig + Table entry points + style dial
Files: NEW `TableFlashConfig.java` (full field set per contract; ColumnFlash nested),
`Table.java` (entry points + effective-window resolution ONLY — stamping/draw behavior
gains the style dial: resolver > forcedStyle > built-in HARD; direction/decay/scope
fields compile but stay inert), NEW `TableFlashConfigTest.java`.
RED-then-GREEN laws: builder validation (windowMillis<=0 or minGap<0 or null glyph → IAE);
set/get roundtrip; legacy ↔ config interop (setUpdateHighlightMillis replaces config;
getUpdateHighlightMillis effective-window; 0-legacy + static-default interplay);
static default fallback when instance off; resolver wins over forcedStyle wins over
built-in bright+bold (draw-scanned like TableUpdateHighlightTest); untouched TableUpdateHighlightTest stays green; demo's get/set behavior unchanged.

### Card 2 — flash-stamp: mirror, only-if-changed, rate limit, direction, glyphs
Files: `Table.java` (stamp record creationMillis+direction + prevStamp map for gap
law; onlyIfChanged/minGap filtering; mirror CHM + remap sharing; glyph prefix at
draw), NEW `TableFlashStampingTest.java`.
Laws (all RED-first): onlyIfChanged=true skips same-text stamps (mirror never drifts:
later real change still stamps); minGap blocks a fresh stamp inside the gap and the
blocked attempt does NOT move the window (first-stamp-wins interplay); gap vs EXPIRED
prev stamp still throttles; direction UP/DOWN/NONE from numeric old-vs-new (with
$,commas,spaces junk tolerated; non-numeric → NONE); direction stored at stamp time —
lazy re-emit does NOT flip an active stamp's direction; glyphs prefix the flashed cell's
text (▲/▼ + space; off by default; only when direction known; ROW scope: glyph only
on the stamped column); stamp remap laws from aa9f5c9/d8c2f9b stay green; mirror dies
on STRUCTURE_CHANGED/setModel/off.

### Card 3 — flash-draw: FADE/AFTERGLOW ladders, ROW scope, per-column overrides
Files: `Table.java` (freshCellOverrides → phase ladder + ROW expansion + per-column
window/decay/direction/style resolution; prevStamp handling for per-column windows
stays with card 2's record), NEW `TableFlashPresentationTest.java`.
Laws (RED-first): FADE steps at 1/3 + 2/3 window (clock-stepped, exact style per
step table above, both neutral and directional bases); AFTERGLOW step at 2/5 (DIM
phase); HARD == today (TableUpdateHighlightTest must stay green unchanged);
Scope.ROW lights the whole row on one stamped cell (separators plain, header never);
per-column window/decay/direction/forcedStyle override the global at both stamp and
draw (unset → global); resolver phaseFraction monotone; expiry sweep retires the timer
exactly as today; `TableUpdateHighlightTest` + `TableFlashConfigTest` +
`TableFlashStampingTest` all stay green.

### Card 4 — flash-demo: TableFlashCustomDemo (Joe's "see it in action")
Dispatcher facts after cards 1–3 landed @ 89f55b2: ALL knobs are live — decay
ladders, directional base (BRIGHT_GREEN/BRIGHT_RED only under directionAware +
UP/DOWN), Scope.ROW, per-column window/decay/directionAware/onlyIfChanged/minGap/
forcedStyle (column beats global; glyphs stay global-flag), dial precedence
resolver > forced(column else global) > built-in ladder, real phaseFraction to
resolver. TDD carve-out for this card ONLY: extract the demo's preset-cycling and
config-building into package-private static logic and law-test THAT in a NEW
`src/test/java/io/jterm/demo/TableFlashCustomDemoTest.java` (RED-first; compile-fail
= RED for new symbols) — the render loop itself is headless and is verified by the
smoke run instead of unit tests. File allowlist: NEW
`src/main/java/io/jterm/demo/TableFlashCustomDemo.java` + NEW
`src/test/java/io/jterm/demo/TableFlashCustomDemoTest.java` (+ reading
TableFlashDemo.java as the render-law reference). Gate:
`mvn test -Dtest='TableFlashCustomDemoTest,TableFlashPresentationTest,TableFlashStampingTest,TableFlashConfigTest,TableUpdateHighlightTest'`
+ whole-tree test-compile. The per-column C preset cycles UNIFORM → BID/ASK 500ms +
LAST 2500ms → CLEAR ALL columns (`clearColumnFlash` — a 0 window cannot exist, the
validation law forbids it). Keys: S style modes (built-in → forced yellow-bg →
resolver-with-phase-pulse), D toggles directionAware (auto-enables glyphs), G
toggles glyphs, F decay HARD→FADE→AFTERGLOW, R scope CELL/ROW, O onlyIfChanged, L
min-gap 0/500/1000ms, C per-column presets, +/-/0 window ±250ms / off-on
(`0` = `setUpdateHighlight(null)`, '+' restores the last preset), Ctrl+P/N move, Q
quit; status line lists them all. Smoke: spawn under a pty for ~4s, capture bytes;
pyte is on this machine (348b6ca used it — check `python3 -c "import pyte"`, else
raw-scan captured bytes for the 10 ticker strings + SGR-bold escape prefixes);
assert ≥1 frame shows all tickers + bold flash cells; then QUIT cleanly.

Files: NEW `io/jterm/demo/TableFlashCustomDemo.java` ONLY (copy TableFlashDemo's
direct-screen render law: ScreenBuffer copy path, 20fps, blocking key read, table
first-refusal; NO window machinery). Market table (reuse the 10-ticker shape) ticking
on a virtual thread. Keys: S cycles style mode (built-in → forced yellow-bg → custom
resolver with pulsing phase), D toggles directionAware (+ auto-enables glyphs), G
toggles glyphs, F cycles decay HARD→FADE→AFTERGLOW, R toggles CELL/ROW scope, O
toggles onlyIfChanged, L cycles min-gap 0/500/1000ms, C cycles per-column presets
(uniform → bid/ask 500ms + last 2500ms → 0=off column demo), +/-/0 window ±250ms /
off-on, Ctrl+P/N move, Q quit — status line lists them all. Every rebuild goes through
`TableFlashConfig.Builder` (dogfoods the API). Javadoc carries the run command.
Verification: compile + a scripted smoke run (spawn under `script`/pty for ~4s, capture
bytes, pyte-decode ≥1 frame with all 10 tickers + bold flash cells present — the
348b6ca method), then QUIT cleanly.

## Dispatcher verification gate (between every card)
1. `git log --oneline -2` + `git show --stat HEAD` in the card worktree — commit exists,
   only allowlisted files.
2. Re-run the card's test class(es) + `mvn test-compile` whole-tree — trust on-disk
   surefire totals, not the worker's prose.
3. Rebase task branch on feature branch → `git merge --ff-only` into feature →
   `git worktree remove --force` + `git branch -D`.
4. `git status --short` clean (modulo the pre-existing `analysis/`).

## Final gate (dispatcher)
Full suite in a BACKGROUND terminal with notify (`export JAVA_HOME=/opt/homebrew/
opt/openjdk && mvn test`) ≈ 10 min; expect 3,4xx/0/0. Demo smoke replay. Then
(feature → main) ff-merge stays PENDING Joe's word to push (bot-account policy;
v0.1.11 release sequencing per aa9f5c9 requires Joseph's go-ahead per docs/RELEASE.md).
