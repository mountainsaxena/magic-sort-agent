# Magic Sort Agent (v1)

Mini-agent-style plugin for Sonam's Pixel 11 Pro Fold that plays
**Magic Sort!** (`com.grandgames.magicsort`, Grand Games) — water-sort
puzzle: tap a bottle, tap another, pour the top color group onto a matching
top color or into an empty bottle; win when every bottle is single-color.

Approved by Sonam Dec 28, 2026 ("Build it — start with solver + app shell").
Current state at build time: Level 174 (HARD), 2,720 coins, infinite lives
with ~1h14m remaining — an ideal first-test window because failed attempts
cost no lives. **The agent still never spends coins.**

## Hard requirements baked in

- **Layout shifts on reload** (Sonam): no hardcoded bottle coordinates or
  assumed layout anywhere. Every frame is detected from scratch; solver
  state is rebuilt each attempt and after every pour/unlock. Before each
  tap pair the executor re-captures, re-detects, and verifies
  source/destination identity **by contents**, not position.
- **Never tap**: racks/medallions, covered sacks, the small ad/reward
  bottle, boosters (Undo/Shuffle), **+bottle (900 coins)**, SALE/SPIN/shop,
  or anything outside freshly detected tappable bottles.
- **Home screen**: recognized (Level button + bottom nav) and not tapped,
  unless Sonam explicitly arms one Level-button tap in the agent app.
- **Lives**: a move is made only with a full solution in hand, or a safe
  reveal plan for hidden layers. Unsolvable-as-read => stop, don't burn a life.
- **Divergence stops**: popup/ad/misread/content mismatch => stop and
  report with a debug dump, never tap blind. Unlock/reveal changes are
  detected and replanned from fresh state.

## Architecture

```
solver/Solver.kt        Pure Kotlin, no Android deps. Board/bottle model
                        (capacity 4, UNKNOWN=-1 hidden layers, onlyColor
                        tagged bottles, locked covered bottles), legal-move
                        generation with pruning, weighted A* solver with
                        node/time caps, planReveal for hidden layers.
solver/SolverTest.kt    JVM tests (see below).
solver/FixtureTest.kt   JVM tests running the exact on-device BoardReader
                        against Sonam's screenshots in fixtures/.
app/.../BoardReader.kt  Pure pixel logic: home-screen detection, connected-
                        component object detection, classification
                        (liquid/empty/covered/rack/ad), layer sampling with
                        per-row median RGB, named color palette calibrated
                        from the Level 174 fixture.
app/.../BitmapBoardReader.kt  Android Bitmap adapter + debug overlay.
app/.../Executor.kt     One-move loop: capture -> detect -> plan ->
                        re-detect + identity-by-contents -> tap pair ->
                        verify contents -> repeat.
app/.../AgentAccessibilityService.kt
                        Gesture taps; config limited to the game package,
                        foreground package re-checked before every tap.
app/.../CaptureService.kt   MediaProjection frame capture (foreground svc).
app/.../Overlay.kt      Floating STOP kill switch.
app/.../MainActivity.kt Setup checklist: Accessibility, overlay, capture,
                        arm-Level-tap, Start/Stop, live log.
```

## Mechanics modeled / flagged (Level 174 fixture)

Parsed exactly from `fixtures/board-level174.png` (944x2047, fold closed):

| # | Object | Layers bottom->top |
|---|--------|--------------------|
| 0 | bottle | brown, orange, yellow, brown |
| 1 | bottle | purple, blue, red, yellow |
| 2 | empty dark bottle | — |
| 3 | purple covered sack, gold tag "1" | locked, contents unknown |
| 4 | tagged bottle (purple tag) | purple, brown, yellow, orange; only-purple |
| 5 | bottle | orange, orange, brown, yellow |
| 6 | empty | — |
| 7 | purple covered sack, tag "1" | locked, contents unknown |
| — | 2 red/gold medallion racks | obstacles, never tap |
| — | small dark ad/reward bottle | NEVER tap |

Covered sacks likely unlock after completing a bottle/medallion; racks
likely collect/require completed colors. v1 treats covered as locked until
visually uncovered, racks as non-tappable obstacles, tagged as
only-accepts-tag-color. With only 2 empties and colors sequestered in
covered/rack mechanics, the visible board alone may be unsolvable until
unlocks — hence reveal/unlock replanning after every move. Exact unlock
rules need observation on-device; the executor logs unlock-like transitions.

## Install (sideload)

1. Copy `magic-sort-agent.apk` to the Pixel, tap to install (allow
   install-from-unknown-apps for your file manager if prompted).
2. Open **Magic Sort Agent**, grant in order:
   1. Accessibility — enable "Magic Sort Agent tap service"
      (Settings > Accessibility > Installed apps).
   2. Overlay — allow display over other apps (STOP kill switch).
   3. Screen capture — approve the MediaProjection consent.
3. Open Magic Sort. Either open a level yourself, or press
   "Arm one Level tap from home screen" in the agent app first.
4. Press **Start solving**, switch to Magic Sort within 4 seconds.
   Floating ■ STOP stops instantly. Log is in the agent app; debug dumps
   (annotated frame + parsed state) land in
   `Android/data/com.sonam.magicsortagent/files/debug/`.

## Calibration

All thresholds/geometry live in `BoardReader.kt` (`Calibration`, `Palette`).
Fixture screenshots calibrate color/shape only — positions are never reused.
If detection misreads on-device, send one debug dump (frame + state txt)
and calibration is a one-iteration fix. Fold-open layout is uncalibrated;
v1 targets fold-closed portrait (944x2047).

## Tests

```sh
export JAVA_HOME=~/jdk17 PATH=~/jdk17/bin:$PATH
KOTLINC=~/workspace/tools/kotlinc/bin/kotlinc
$KOTLINC solver/Solver.kt solver/SolverTest.kt -include-runtime -d /tmp/solver-test.jar
java -jar /tmp/solver-test.jar
$KOTLINC solver/Solver.kt app/src/main/java/com/sonam/magicsortagent/BoardReader.kt \
  solver/FixtureTest.kt -include-runtime -d /tmp/fixture-test.jar
java -jar /tmp/fixture-test.jar fixtures
```

Solver tests: trivial/classic, scrambles 9/12/14 bottles, genuinely hard
random boards (11 bottles/9 colors: 32 moves; 13 bottles/11 colors:
38 moves, ~1.2k expansions weighted A*), unsolvable, cap-exceeded,
tagged, locked, hidden-layer reveal + no-reveal, partial-pour semantics.
Every solution is replay-verified to goal. Fixture tests assert home
detection and the exact Level 174 parse above.

## Build

`./build-manual.sh` — manual pipeline (Gradle daemon broken in sandbox):
aapt2 compile/link -> kotlinc -> d8 -> zipalign -> apksigner (persistent
debug keystore in project, gitignored). Framework-only UI, no
AppCompat/Material. Requires `~/jdk17`, `~/android-sdk` (build-tools
34.0.0, platform 34), kotlinc at `~/workspace/tools/kotlinc`.

## Known v1 limits (honest)

- **Untested on-device**: gesture timing, capture on the Fold, animation
  waits, and detection under real rendering (screenshot fixture ≠ live
  frame; status bar / cutout may shift geometry).
- Unlock rules for covered sacks/racks are inferred, not confirmed;
  executor replans on unlock-like transitions and stops if stuck.
- Short/refill tubes, curtains, ice, locked slots beyond covered sacks:
  not yet modeled; unknown objects classify as obstacles and the agent
  stops rather than guessing.
- Color palette covers the 6 fixture colors; new colors read as UNKNOWN
  until added to `Palette` (safe failure, stops instead of misplaying).
- Level-complete / reward / ad screens: agent stops; Sonam dismisses.
  It never taps ads or purchases, by design.
