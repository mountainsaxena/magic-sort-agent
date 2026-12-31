package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Bitmap
import magicsort.solver.Board
import magicsort.solver.Bottle
import magicsort.solver.Move
import magicsort.solver.SolveResult
import magicsort.solver.Solver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One-move-at-a-time loop. Layout shifts on reload and may shift mid-level,
 * so NOTHING is cached across moves:
 *   capture -> detect objects fresh -> rebuild solver state -> plan ->
 *   re-capture + re-detect -> verify source/destination identity by
 *   CONTENTS (layers/constraints), not just position -> tap pair ->
 *   wait for a NEW frame -> verify resulting contents -> repeat.
 *
 * v0.2 live-run fixes: the v1 run stopped on "contents diverged" where the
 * read board was exactly the PRE-pour board — the pour never took effect
 * (tap timing/duration) or verification read a stale frame, and bottle
 * indices had swapped between frames. Now: longer inter-tap waits, ~95ms
 * taps, fresh-frame wait, identity by contents with UNKNOWN-refinement
 * tolerance, and a no-change retry (up to 3 attempts, escalating waits)
 * before declaring divergence.
 *
 * v0.3 uncertainty handling: v0.2 demanded a full solution / proven-safe
 * reveal before moving; with covered sacks locked that proof is impossible
 * and it did nothing (Sonam: "a regression"). Now: exact solver only on
 * fully-known boards; otherwise Solver.planProgress picks ONE progress
 * move (complete > consolidate rack targets > preserve empty > reveal),
 * executor re-reads and replans after every pour/unlock. Stuck guards:
 * 200-move cap, exact-state loop, 30 moves without heuristic progress —
 * each stops with agent_stuck + frame to relay.
 *
 * Safety rules (hard):
 *  - Taps only at freshly detected tappable bottle centers, only while the
 *    game is foreground (re-checked in AgentAccessibilityService.tap).
 *  - Racks, covered sacks, ad/reward bottle, SALE/SPIN/shop UI: never
 *    tapped. Detection failure or content divergence stops execution
 *    instead of tapping blind.
 *  - BOTTOM BUTTONS NEVER TAPPED (v0.43, Sonam Dec 29 2026:
 *    "Do not use the 3 buttons on the bottom. Ask for human
 *    intervention or choice" — extreme rescue REVOKED
 *    entirely, superseding the Dec 28 authorization): undo /
 *    reshuffle / +bottle are never tapped, coin or inventory.
 *    Dead/stalled boards stop with agent_stuck naming the
 *    reason and Sonam's manual options (undo / reshuffle /
 *    add bottle / restart). Play On / ad / SALE / SPIN also
 *    NEVER tapped.
 *  - Destination-blocked trial (v0.37, relay 16356): before
 *    pouring a dying move (spends last empty non-completing,
 *    all-lines-die, proven-dead, no-legal-move), a relaxed-
 *    destination replan (Solver.relaxedDestinationTrial) may
 *    trial-pour into a bottle the model blocks by a possibly-
 *    misread tag/capacity, only if the relaxed line survives.
 *    The game arbitrates: rejection = no-change pour, suspect-
 *    pair learning + session trial exclusion prevent any loop.
 *  - Auto level transition (v0.52, Sonam Dec 29: "transition
 *    between levels without me interfering" + navigate PAST
 *    ads/sales/spin): win rewards popup -> tap ONLY green
 *    Continue (never orange Get/ad, never X); home -> tap
 *    Level button; ad/sale/spin interstitial -> tap ONLY its
 *    close X (never SALE/SPIN/Get/purchase/ad-watch); unknown
 *    interstitial during transition -> wait/re-read for a
 *    close X to appear, tap nothing else. Every transition
 *    tap is verified by the next read (screen must change);
 *    repeated same-screen taps stop for human choice. Start
 *    is the authorization; STOP/PAUSE still win instantly.
 *  - Relay commands (stop/pause/resume/retry-read/set-calibration/tap-pair)
 *    go through the same guardrails; local STOP latch always wins.
 */
class Executor(private val context: Context) {

    @Volatile private var stopRequested = false
    @Volatile var paused = false; private set
    /** Overlay RESTART (v0.15): reset run state at top of loop. */
    @Volatile private var restartRequested = false
    private var thread: Thread? = null
    @Volatile private var overrideMove: Pair<Int, Int>? = null
    @Volatile private var lastBoardHash: Int = 0
    private var identityFailStreak = 0
    // v0.3 partial-plan loop state: visited states (loop avoidance),
    // progress tracking (stuck detection), unlock observation.
    private val history = HashSet<String>()
    private val recentMoves = ArrayList<Triple<Int, Int, Int>>()
    private val stateVisits = HashMap<String, Int>()
    private var bestScore = Double.NEGATIVE_INFINITY
    private var movesSinceBest = 0
    private var prevCovered = -1
    // v0.13 known-total invariant: established board total (only
    // ever raised by an explained rack phase increase, NEVER
    // lowered by a short animation read), completed-bottle floor,
    // rack count at last accepted read, best full reading seen.
    // v0.17: stateful tracker — increases need 2 confirming reads,
    // phantom raises heal down to the modal complete count.
    private val totalGuard = BoardTotalGuard.Tracker()
    private val knownBottleTotal get() = totalGuard.knownTotal
    private val knownCompletedCount get() = totalGuard.knownCompleted
    private val knownRackCount get() = totalGuard.knownRacks
    private var lastFullReading: BoardReading? = null
    private var prevCompleted = -1
    private val stuckRecoveredStates = HashSet<String>()
    // v0.12 speed: post-pour verified reading is reused as the next
    // main-loop reading (it IS the current board, <2s old, identity
    // re-checked before tapping) instead of a fresh consensus read.
    // Suspect source (v0.20, relay 3191-3216): pour no-effect
    // twice = source is wood/unreadable, not a tap problem.
    // Excluded as source for the next planning cycles (matched
    // by position + layers across re-reads), then cleared.
    private data class SuspectSource(val x: Float, val y: Float,
        val layers: List<Int>, var cyclesLeft: Int)
    private var suspectSource: SuspectSource? = null
    // Suspect PAIR (v0.25, relay 6590-6633): orange x2 from the
    // orange-tagged bottle 3 into bottle 4 [orange] lifted but
    // never poured, across two full attempts. Geometry was
    // proven (bottle 4's center had just worked as a source),
    // capacity fit, so the game rejected that specific pour
    // (shade mismatch / tagged-bottle rule) — not a dead source:
    // bottle 3 may still pour elsewhere, bottle 4 may still
    // receive. Exclude only the exact (srcLayers -> dstLayers,
    // color) pair for several cycles; planner takes the
    // alternative line instead of re-planning the same pour
    // after one suspect-source cycle (which is what happened
    // at relay 6623).
    private data class SuspectPair(val srcLayers: List<Int>,
        val dstLayers: List<Int>, val color: Int, var cyclesLeft: Int)
    // v0.31: suspect pairs as a LIST (was single slot — a new
    // suspect overwrote the previous exclusion, so two bad
    // pairs alternated forever). Cap 6, oldest dropped.
    private val suspectPairs = ArrayList<SuspectPair>()
    // Canonical proven-dead boards already given one fresh
    // re-read before the human-intervention stop (v0.43).
    private val deadGateStates = HashSet<String>()
    // freshDeadRetries: canonical boards already given one
    // total-reset + settle re-read at zero moves (suspect
    // truncated establish) before stopping for Sonam.
    private val freshDeadRetries = HashSet<String>()
    // v0.37: relaxed-destination trials the game rejected this
    // Start session (srcLayers, dstLayers, color) — never
    // re-trialed, so a rejected trial cannot loop even after
    // suspect-pair exclusion expires.
    private val relaxedTrialRejected =
        HashSet<Triple<List<Int>, List<Int>, Int>>()
    private var lastPlanAllDie = false
    private var lastSolveProvenDead = false
    private var pendingReading: BoardReading? = null
    private var pendingReadingMs: Long = 0
    // Per-move timing breakdown (v0.12) logged to relay.
    private var cycleStartMs: Long = 0
    private var cycleReadMs: Long = 0
    private var cyclePlanMs: Long = 0
    private var lastMovesMade = 0
    // v0.52 auto level transition state.
    private var levelsCompleted = 0
    private var transitionPending = false
    private var winCounted = false
    private var winTapAttempts = 0
    private var homeTapAttempts = 0
    private var dismissAttempts = 0
    private var goalBoardWaits = 0
    private var contradictoryPopupWaits = 0

    val isRunning get() = thread?.isAlive == true && !stopRequested

    /** Reset per-run state (v0.15 restart): move/loop/progress
     *  guards, known total, pending reading. ColorRegistry is KEPT
     *  on overlay restart (stable color ids mid-level); only a
     *  fresh Start resets it. */
    private fun resetRunState(clearTransition: Boolean = true) {
        // v0.53: fresh Start/Restart clears transition state
        // (it leaked across stop/restart, relay 33721); the
        // home Level tap passes clearTransition=false so an
        // interstitial on the way into the next level still
        // gets the transition wait/re-read treatment.
        if (clearTransition) {
            transitionPending = false
            winCounted = false
            winTapAttempts = 0; homeTapAttempts = 0
            dismissAttempts = 0; goalBoardWaits = 0
            contradictoryPopupWaits = 0
        }
        history.clear()
        recentMoves.clear()
        stateVisits.clear()
        bestScore = Double.NEGATIVE_INFINITY
        movesSinceBest = 0
        prevCovered = -1
        prevCompleted = -1
        identityFailStreak = 0
        stuckRecoveredStates.clear()
        suspectSource = null
        suspectPairs.clear()
        overrideMove = null
        totalGuard.reset()
        lastFullReading = null
        pendingReading = null
        freshDeadRetries.clear()
    }

    fun start() {
        if (thread?.isAlive == true) return
        stopRequested = false
        paused = false
        restartRequested = false
        AgentBus.pausedListener?.invoke(false)
        ColorRegistry.reset() // stable color ids for this session
        deadGateStates.clear()
        relaxedTrialRejected.clear() // fresh Start = new attempt
        levelsCompleted = 0
        resetRunState()
        RelayClient.localStopLatch = false
        AgentBus.log("Capture source: " + (AgentBus.frameSource()?.description
            ?: "NONE (${AgentBus.captureFailureReason ?: "accessibility not connected"})"))
        AgentBus.running = true
        AgentBus.executor = this
        RelayClient.start()
        RelayClient.event("agent_started",
            "executor started, Magic Sort Agent v${RelayClient.appVersion}")
        thread = Thread({ runLoop() }, "magic-sort-executor").apply { start() }
    }

    fun stop(reason: String = "user stop") {
        stopRequested = true
        sendFrameForce("stop") // before running=false; game-foreground still checked
        AgentBus.running = false
        AgentBus.log("Executor stopping: $reason")
        val stuck = reason.contains("diverged") || reason.contains("no effect") ||
            reason.contains("identity") || reason.contains("not recognized") ||
            reason.contains("unsolvable") || reason.contains("no safe") ||
            reason.contains("stuck") || reason.contains("move cap") || reason.contains("game_no_moves")
        RelayClient.event(if (stuck) "agent_stuck" else "agent_stopped",
            "stopped: $reason")
    }

    /** Local STOP from Sonam: latch so relay cannot restart until Start. */
    fun localStop() {
        RelayClient.localStopLatch = true
        stop("user stop (local latch; relay commands ignored until Start)")
    }

    // ---------- overlay controls (v0.15) ----------

    /** Pause between moves: executor waits before reading/tapping;
     *  a pour already in flight finishes verifying first. */
    fun pause(source: String = "overlay") {
        if (paused) return
        paused = true
        AgentBus.pausedListener?.invoke(true)
        AgentBus.log("Paused ($source) — no taps while paused; RESUME to continue")
        RelayClient.event("agent_paused", "paused via $source")
    }

    fun resume(source: String = "overlay") {
        val wasPaused = paused
        paused = false
        AgentBus.pausedListener?.invoke(false)
        if (!isRunning && !RelayClient.localStopLatch) start()
        AgentBus.log("Resumed ($source) — replanning from fresh read")
        if (wasPaused) RelayClient.event("agent_resumed", "resumed via $source")
    }

    fun togglePause(source: String = "overlay") {
        if (paused) resume(source) else pause(source)
    }

    /** Restart the run in place: reset move count, loop/progress
     *  guards and known total, then fresh read/plan — without
     *  leaving the game. STOP latch still wins: after a local
     *  STOP, only Start (in the app) re-arms the agent. */
    fun restart(source: String = "overlay") {
        if (RelayClient.localStopLatch) {
            AgentBus.log("Restart ignored: STOP latch set — press Start in the app")
            return
        }
        paused = false
        AgentBus.pausedListener?.invoke(false)
        AgentBus.log("Restart ($source) — resetting run state, fresh read/plan")
        RelayClient.event("agent_restarted", "restarted via $source")
        if (isRunning) restartRequested = true else start()
    }

    /** Block while paused (checked at loop top and before taps). */
    private fun waitIfPaused() {
        while (paused && !stopRequested && !restartRequested) sleep(250)
    }

    // ---------- relay command handling ----------

    fun handleRelayCommand(cmd: RelayClient.Command): String {
        return when (cmd.type) {
            "stop" -> { stop("relay stop"); "stopped" }
            "pause" -> { pause("relay"); "paused" }
            "resume" -> { resume("relay"); "resumed" }
            "retry-read" -> {
                paused = false
                if (!isRunning) { start(); "executor restarted, re-reading board" }
                else "re-reading on next loop iteration"
            }
            "set-calibration" -> {
                val params = HashMap<String, Double>()
                val keys = cmd.params.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    params[k] = cmd.params.optDouble(k, Double.NaN)
                    if (params[k]!!.isNaN()) return "bad numeric value for $k"
                }
                val r = LiveCalibration.apply(params)
                AgentBus.log("Relay calibration: $r")
                r
            }
            "tap-pair" -> {
                val from = cmd.params.optInt("from", -1)
                val to = cmd.params.optInt("to", -1)
                if (from < 0 || to < 0 || from == to || from > 15 || to > 15)
                    return "rejected: tap-pair indices out of range"
                overrideMove = from to to
                paused = false
                if (!isRunning) start()
                AgentBus.log("Relay tap-pair override queued: $from->$to (identity checks still apply)")
                "tap-pair $from->$to queued"
            }
            else -> "rejected: not whitelisted"
        }
    }

    /** v0.33 false-complete guard (relay 14088): all visible
     *  bottles complete/empty is NOT a win while racks/covered
     *  remain (unlock phase) — isGoal alone fired level_complete
     *  in 1 move with racks=1 empty=4. */
    private fun isTrueGoal(r: BoardReading): Boolean {
        val b = r.board ?: return false
        if (!b.isGoal() || !r.complete) return false
        if (r.obstacles.any { it.kind == ObjectKind.RACK }) return false
        if (r.bottles.any { it.kind == ObjectKind.COVERED_BOTTLE }) return false
        if (b.bottles.any { it.locked }) return false
        return b.bottles.count { it.isComplete } >= 3
    }

    /** v0.43 (Sonam Dec 29 2026, revoking extreme rescue):
     *  dead/stalled board = stop and ask for human
     *  intervention/choice. The three bottom buttons (undo /
     *  reshuffle / +bottle) are NEVER tapped, coin or
     *  inventory. Relay agent_stuck carries the reason plus
     *  Sonam's manual options; frame sent for diagnosis. */
    private fun stopForHumanChoice(reason: String, frameTag: String) {
        sendFrameForce(frameTag)
        stop("stuck: $reason — HUMAN INTERVENTION NEEDED. " +
            "Options for Sonam: manual undo / reshuffle / " +
            "add bottle / restart. Agent will not tap the " +
            "bottom buttons (v0.43 revocation); frame sent to relay")
    }

    /** Game "No Available Moves" popup (v0.43): never tap
     *  Play On / coins / ad / bottom buttons, no BACK
     *  dismissal dance — stop and ask Sonam to choose
     *  (manual undo / reshuffle / add bottle / restart).
     *  Always returns false (execution stops). */
    /** v0.46: a No-Moves popup is contradictory when the last
     *  full board had legal moves/empties or was fully sorted
     *  (relay 20985: 2 empties + 3-move solution; 23980: all
     *  sorted) — likely a completion/transition popup misread.
     *  Behavior unchanged (stop, ask Sonam, tap nothing); only
     *  the label/diagnosis is honest. */
    private fun popupContradictsBoard(): String? {
        val r = lastFullReading ?: return null
        val b = r.board ?: return null
        if (isTrueGoal(r)) return "last board was fully sorted"
        val empties = b.bottles.count { it.isEmpty }
        val legal = Solver.legalMoves(b).size
        return if (empties > 0 && legal > 0)
            "last board had $empties empty bottle(s) and " +
                "$legal legal move(s)" else null
    }

    /** v0.46 home-screen win: HOME after moves with the last
     *  full board sorted (or goal) is a win the game already
     *  transitioned past (relay 24454 logged agent_stopped
     *  "on home screen" instead of level_complete). */
    private fun homeIsWin(): Boolean {
        if (lastMovesMade <= 0) return false
        val r = lastFullReading ?: return false
        val b = r.board ?: return false
        return isTrueGoal(r) || (b.bottles.all {
            it.isEmpty || it.isComplete } &&
            b.bottles.count { it.isComplete } >= 3 &&
            r.obstacles.none { it.kind == ObjectKind.RACK })
    }

    /** v0.52: count/log a win exactly once per level. */
    private fun noteLevelComplete(moves: Int, how: String) {
        if (winCounted) return
        winCounted = true
        levelsCompleted++
        transitionPending = true
        AgentBus.log("Level solved 🎉 ($moves moves, $how) — " +
            "auto level transition #$levelsCompleted")
        RelayClient.event("level_complete",
            "level solved in $moves moves ($how); auto-transitioning")
    }

    /** v0.52: tap a detected transition target (Continue /
     *  Level / close X fractions). Verification is the next
     *  loop read: if the same screen persists, attempt caps
     *  stop the run instead of tapping forever. */
    private fun tapTransition(reading: BoardReading, label: String): Boolean {
      // v0.60: transition must never kill the process (Sonam:
      // crashes after solving). Any Throwable -> relay log +
      // false -> caller safe-stops for human choice.
      try {
        RelayClient.event("transition_heartbeat",
            "tapTransition start: $label screen=${reading.screen}")
        val tap = reading.transitionTap ?: run {
            AgentBus.log("Auto-transition: $label target not located — not tapping blind")
            return false
        }
        val frame = AgentBus.frameSource()?.grabFrame() ?: run {
            AgentBus.log("Auto-transition: no frame for $label tap")
            return false
        }
        AgentBus.log("Auto level transition: tapping $label at " +
            "(${"%.2f".format(tap.first)},${"%.2f".format(tap.second)})")
        RelayClient.event("level_transition",
            "tapping $label (auto level transition)")
        val fw = frame.width; val fh = frame.height
        frame.recycle()
        if (!tapAndWait(tap.first * fw, tap.second * fh)) {
            AgentBus.log("Auto-transition: $label tap refused")
            return false
        }
        // v0.54: 900ms is past the 650ms screenshot cache;
        // the next loop read settles/re-reads if the screen
        // has not changed yet (attempt caps still guard).
        sleep(450) // v0.65: fresh grab next read, no cache to outlast
        RelayClient.event("transition_heartbeat",
            "tapTransition done: $label")
        return true
      } catch (e: Throwable) {
        val stack = e.stackTraceToString().take(2000)
        AgentBus.log("Transition error ($label): " +
            "${e.javaClass.simpleName}: ${e.message}\n$stack")
        RelayClient.event("agent_crash",
            "transition $label ${e.javaClass.simpleName}: ${e.message}\n$stack")
        return false
      }
    }

    private fun handleNoMoves(where: String): Boolean {
        popupContradictsBoard()?.let { why ->
            // v0.53 (relay 33712/34016): a contradictory popup
            // is a transition screen misread (win/home/event
            // interstitial), not a dead board — settle and
            // re-read so it can classify as win/home/dismissable
            // instead of stopping the run. Tapping nothing;
            // only a popup that persists through 8 re-reads
            // stops for human choice. Callers treat true as
            // continue/replan.
            if (++contradictoryPopupWaits <= 8) {
                AgentBus.log("Contradictory popup ($where): $why — " +
                    "likely completion/transition popup, not a dead " +
                    "board; settle + re-read " +
                    "$contradictoryPopupWaits/8, tapping nothing")
                sleep(1500)
                return true
            }
            AgentBus.log("Contradictory popup ($where): $why — " +
                "persisted through re-reads; stopping for human " +
                "choice, tapping nothing")
            RelayClient.event("popup_contradictory",
                "No-moves popup contradicts board ($where): $why; " +
                    "stopping for human intervention — options: " +
                    "manual undo / reshuffle / add bottle / restart; " +
                    "no bottom-button tap")
            stopForHumanChoice(
                "contradictory popup, not proven dead ($why)",
                "popup-contradictory")
            return false
        }
        AgentBus.log("game_no_moves popup detected ($where) — stopping " +
            "for human intervention; never tapping Play On/coins/ad/" +
            "bottom buttons (v0.43).")
        RelayClient.event("game_no_moves",
            "No Available Moves popup ($where); stopping for human " +
            "intervention — options: manual undo / reshuffle / " +
            "add bottle / restart; no bottom-button tap")
        stopForHumanChoice("game_no_moves dead board ($where)",
            "game-no-moves")
        return false
    }

    // ---------- main loop ----------

    private fun runLoop() {
        try {
            var movesMade = 0; lastMovesMade = 0
            while (!stopRequested) {
                waitIfPaused()
                if (stopRequested) break
                if (restartRequested) {
                    restartRequested = false
                    movesMade = 0
                    resetRunState()
                    AgentBus.log("Run state reset — fresh read/plan (move count 0)")
                }
                cycleStartMs = System.currentTimeMillis()
                val readT0 = cycleStartMs
                // Adaptive consensus (v0.12): reuse the verified
                // post-pour reading when fresh; otherwise single
                // frame first, extra frames only on low quality /
                // non-board screen / disagreement. Tolerant reading
                // is preserved where it matters (divergence, popup,
                // phase change all escalate to consensus).
                val pending = pendingReading
                var reading = if (pending != null &&
                    System.currentTimeMillis() - pendingReadingMs < 2000 &&
                    pending.screen == ScreenKind.BOARD && pending.complete &&
                    (knownBottleTotal <= 0 ||
                        pending.bottles.size == knownBottleTotal)) {
                    pendingReading = null
                    pending
                } else captureAndReadAdaptive() ?: run {
                    stop("board unreadable — no frame/screen not recognized after consensus reads. Debug dump saved."); return
                }
                cycleReadMs = System.currentTimeMillis() - readT0
                // Self-healing re-read (v0.9): unknown screen is a
                // settle/re-read, not a stop, until 3 consensus attempts.
                var healAttempts = 0
                // v0.52: unknown screen during a level transition
                // is usually an ad/sale/spin interstitial whose
                // close X appears after a delay — wait/re-read
                // (tap nothing) until it classifies dismissable.
                val healCap = if (transitionPending) 10 else 2
                while (reading.screen == ScreenKind.UNKNOWN_SCREEN &&
                    healAttempts < healCap && !stopRequested && !paused) {
                    healAttempts++
                    AgentBus.log("Unknown screen (${reading.note}) — " +
                        (if (transitionPending)
                            "transition interstitial? waiting for close X, tapping nothing"
                         else "settle + consensus re-read") +
                        " $healAttempts/$healCap")
                    sleep(if (transitionPending) 2000 else 700)
                    reading = captureAndReadAdaptive(forceConsensus = true) ?: break
                }
                // v0.13: NEVER plan or declare stuck on an incomplete
                // (count-drop) read. Settle + consensus re-read until
                // the known total is restored; only a persistent
                // failure to read the full board stops the run, as
                // unreadable — not as "no legal move".
                var incompleteAttempts = 0
                while (reading.screen == ScreenKind.BOARD && !reading.complete &&
                    incompleteAttempts < 3 && !stopRequested && !paused) {
                    incompleteAttempts++
                    AgentBus.log("Incomplete read (${reading.bottles.size}/" +
                        "$knownBottleTotal bottles) — settle + consensus " +
                        "re-read $incompleteAttempts/3, not planning on partial board")
                    sleep(700)
                    reading = captureAndReadAdaptive(forceConsensus = true) ?: break
                }
                if (paused) continue // waitIfPaused at loop top; fresh read on resume
                if (reading.screen == ScreenKind.BOARD && !reading.complete) {
                    sendFrameForce("incomplete-board-read")
                    stop("board unreadable — could not restore full " +
                        "$knownBottleTotal-bottle read (last ${reading.bottles.size}); " +
                        "not planning/stuck on a partial board")
                    return
                }
                when (reading.screen) {
                    ScreenKind.POPUP_WIN -> {
                        if (movesMade > 0 || lastMovesMade > 0)
                            noteLevelComplete(maxOf(movesMade, lastMovesMade),
                                "win rewards popup")
                        transitionPending = true
                        if (++winTapAttempts > 3) {
                            stopForHumanChoice(
                                "win popup persisted after Continue taps",
                                "win-popup-stuck")
                            return
                        }
                        if (!tapTransition(reading, "green Continue (never Get/ad)")) {
                            stopForHumanChoice("win Continue not tappable",
                                "win-popup-no-target")
                            return
                        }
                        continue
                    }
                    ScreenKind.POPUP_DISMISSABLE -> {
                        // Ad/sale/spin: navigate PAST it — close X
                        // only, never the offer itself.
                        if (++dismissAttempts > 6) {
                            stopForHumanChoice(
                                "dismissable popup persisted after close-X taps",
                                "dismiss-popup-stuck")
                            return
                        }
                        if (!tapTransition(reading, "close X (ad/sale/spin, never the offer)")) {
                            stopForHumanChoice("close X not tappable",
                                "dismiss-popup-no-target")
                            return
                        }
                        continue
                    }
                    ScreenKind.HOME -> {
                        if (homeIsWin())
                            noteLevelComplete(lastMovesMade,
                                "home-screen transition")
                        transitionPending = true
                        if (++homeTapAttempts > 3) {
                            stopForHumanChoice(
                                "home screen persisted after Level taps " +
                                    "(out of hearts?)",
                                "home-stuck")
                            return
                        }
                        if (!tapTransition(reading, "Level button")) {
                            stopForHumanChoice("Level button not tappable",
                                "home-no-target")
                            return
                        }
                        // Fresh level: reset per-level state; play
                        // resumes when a BOARD read appears. Keep
                        // transition state until that board is a
                        // non-goal board (v0.53).
                        resetRunState(clearTransition = false)
                        winCounted = false
                        homeTapAttempts = 0
                        movesMade = 0; lastMovesMade = 0
                        sleep(800)
                        continue
                    }
                    ScreenKind.POPUP_NO_MOVES -> { if (handleNoMoves("main loop")) continue else return }
                    ScreenKind.UNKNOWN_SCREEN -> {
                        stop("unknown screen: ${reading.note}"); return
                    }
                    ScreenKind.BOARD -> {
                        contradictoryPopupWaits = 0
                        // v0.53: a SORTED board is still mid-
                        // transition (win popup not yet shown) —
                        // clearing state here double-counted the
                        // win (relay 33703->33708) and dropped
                        // transition context before the popup.
                        // Only a non-goal board ends transition.
                        if (!isTrueGoal(reading)) {
                            if (transitionPending)
                                AgentBus.log("Auto level transition complete — " +
                                    "board detected, resuming play")
                            transitionPending = false
                            winCounted = false
                            winTapAttempts = 0; homeTapAttempts = 0
                            dismissAttempts = 0; goalBoardWaits = 0
                        }
                    }
                }
                val board = reading.board!!
                AgentBus.log("Board: ${reading.note}\n${Palette.describeBoard(board)}")
                sendStateEvent(reading)
                if (isTrueGoal(reading)) {
                    noteLevelComplete(movesMade, "sorted board")
                    if (++goalBoardWaits > 12) {
                        stopForHumanChoice(
                            "sorted board but no win popup/home appeared",
                            "goal-no-transition")
                        return
                    }
                    AgentBus.log("Sorted — waiting for win popup/home " +
                        "($goalBoardWaits/12), tapping nothing")
                    sleep(800)
                    continue
                }
                goalBoardWaits = 0
                if (movesMade >= 200) {
                    sendFrameForce("stuck-move-cap")
                    stop("move cap 200 reached — stuck guard; frame sent to relay")
                    return
                }

                // Unlock-hypothesis observation: completing a bottle may
                // unlock a covered sack tagged "1". Log what actually
                // happens and adapt (keep consolidating/completing) either
                // way; never assume.
                // Only high-confidence sacks count as covered (v0.10):
                // low-confidence "locked" bottles plan as revealed.
                val coveredNow = reading.bottles.count {
                    it.kind == ObjectKind.COVERED_BOTTLE && it.lockConfidence > 0.67 }
                val completedNow = board.bottles.count { !it.locked && it.isComplete }
                if (prevCovered >= 0 && coveredNow < prevCovered)
                    AgentBus.log("Unlock observed: covered $prevCovered -> $coveredNow " +
                        "(completed bottles=$completedNow) — replanning with revealed bottle")
                if (prevCompleted >= 0 && completedNow > prevCompleted && coveredNow == prevCovered && coveredNow > 0)
                    AgentBus.log("Completion did not unlock a sack (covered still $coveredNow) — " +
                        "unlock rule differs or needs more completions; continuing to consolidate")
                prevCovered = coveredNow; prevCompleted = completedNow

                // Stuck detection: exact-state loops + no heuristic progress.
                val canon = board.canonical()
                val visits = (stateVisits[canon] ?: 0) + 1
                stateVisits[canon] = visits
                if (visits >= 4) {
                    stopForHumanChoice(
                        "same board state seen $visits times — loop",
                        "stuck-state-loop")
                    return
                }
                // Confidence-aware planning (v0.9): low-confidence
                // consensus layers plan as UNKNOWN, not hard facts.
                var planBoard = BoardConsensus.planningBoard(reading)
                reading.bottles.forEachIndexed { i, o ->
                    if (o.kind == ObjectKind.COVERED_BOTTLE && o.lockConfidence in 0.0..0.67)
                        AgentBus.log("Low-confidence locked bottle[$i] " +
                            "(lockConf=${"%.2f".format(o.lockConfidence)} ${o.sackEvidence}) " +
                            "— planning as revealed ${planBoard.bottles.getOrNull(i)?.layers?.map { Palette.name(it) }}")
                }
                if (planBoard.hasUnknown && !board.hasUnknown)
                    AgentBus.log("Low-confidence layers treated as unknown for planning " +
                        "(read conf=${"%.2f".format(reading.confidence)})")
                val scoreNow = Solver.boardScore(planBoard, effectiveTargets(reading))
                if (scoreNow > bestScore + 1.0) { bestScore = scoreNow; movesSinceBest = 0 }
                else if (movesMade > 0) movesSinceBest++
                if (movesSinceBest > 30) {
                    stopForHumanChoice(
                        "no progress in $movesSinceBest moves " +
                            "(best score ${"%.0f".format(bestScore)})",
                        "stuck-no-progress")
                    return
                }
                // All visible bottles done but sacks still locked: nothing
                // legal to pour; unlock mechanic needs Sonam/HAL eyes.
                if (coveredNow > 0 && planBoard.bottles.all {
                        it.locked || it.isEmpty || it.isComplete }) {
                    sendFrameForce("stuck-visible-complete-sacks-locked")
                    stop("stuck: visible bottles complete but $coveredNow covered sack(s) " +
                        "still locked — unlock rule not observed; frame sent to relay")
                    return
                }

                // v0.37: accepted relaxed-destination trial move
                // this cycle (identity/tag checks let it tap).
                var trialMove: Move? = null
                val override = overrideMove
                lastPlanAllDie = false; lastSolveProvenDead = false
                val rackCount = reading.obstacles.count {
                    it.kind == ObjectKind.RACK }
                val planT0 = System.currentTimeMillis()
                var plan: List<Move>? = if (override != null) {
                    overrideMove = null
                    val (f, t) = override
                    if (f !in board.bottles.indices || t !in board.bottles.indices ||
                        !reading.bottles[f].tappable || !reading.bottles[t].tappable ||
                        board.bottles[f].isEmpty || board.bottles[t].locked ||
                        board.bottles[f].isComplete || board.bottles[t].isComplete ||
                        board.bottles[f].sinkOnly || // clay-base: pour-in only
                        board.bottles[f].frozen // ice: destination-only (v0.35)
                    ) {
                        AgentBus.log("Tap-pair override $f->$t invalid on current board — ignoring")
                        continue
                    }
                    // Ice (v0.35): frozen destination-only; a
                    // non-matching pour into a non-empty frozen
                    // bottle is not tappable either.
                    if (board.bottles[t].frozen && !board.bottles[t].isEmpty &&
                        board.bottles[t].top != board.bottles[f].top) {
                        AgentBus.log("Tap-pair override $f->$t: non-matching pour into iced bottle — ignoring")
                        continue
                    }
                    val amount = if (board.bottles[f].topGroup <= board.bottles[t].free) board.bottles[f].topGroup else 0
                    if (amount <= 0) {
                        AgentBus.log("Tap-pair override $f->$t: nothing pourable — ignoring")
                        continue
                    }
                    listOf(Move(f, t, amount, board.bottles[f].top ?: -1))
                } else if (planBoard.bottles.any { it.frozen && !it.isComplete }) {
                    // Ice cluster (v0.35, L200): partial planner
                    // first — frozen destination-only, it brings
                    // the completable iced partial's color from
                    // unfrozen bottles, completes it, cluster
                    // thaws, replans. Once thawed, exact resumes.
                    AgentBus.log("Ice cluster: ${planBoard.bottles.count { it.frozen }} frozen bottle(s) destination-only — " +
                        "partial planner prioritizing completing an iced bottle/thaw")
                    partialPlan(planBoard, reading)
                } else if (rackCount == 0 && coveredNow == 0 &&
                        Solver.canProveDead(planBoard, rackCount)) {
                    // Fully known board (v0.38: no racks/cabinets,
                    // covered, or hidden layers — L209 had 2
                    // cabinets whose contents are unknown, so a
                    // visible-model NoSolution proved nothing):
                    // exact solver first. If it cannot
                    // prove a solution (misread / cap), fall back to the
                    // partial planner instead of doing nothing — acting
                    // and re-reading resolves uncertainty.
                    // Exact solve capped ~400ms (v0.12 speed): on
                    // cap, partial planner moves now and replans;
                    // a proven full solution is nice, not required.
                    when (val r = Solver.solve(planBoard,
                        maxExpansions = 120_000, maxMillis = 220)) {
                        is SolveResult.Solved -> {
                            val first = r.moves.firstOrNull()
                            if (first != null && (first.from in suspectIndices(reading) ||
                                (first.from to first.to) in suspectPairMoves(planBoard))) {
                                AgentBus.log("Exact solution starts from suspect source/pair ${first.from}->${first.to} — partial planner excluding it")
                                partialPlan(planBoard, reading)
                            } else if (first != null &&
                                Solver.apply(planBoard, first).canonical() in history) {
                                AgentBus.log("Exact solution revisits a seen state — partial planner (anti-loop)")
                                partialPlan(planBoard, reading)
                            } else {
                                AgentBus.log("Solution: ${r.moves.size} moves (${r.expansions} expansions, ${r.millis}ms)")
                                r.moves
                            }
                        }
                        else -> {
                            // Proven NoSolution (not cap) on a
                            // fully-known board = dead board; the
                            // destination-blocked gate below fires
                            // before any dying pour. canProveDead
                            // was checked before exact routing.
                            if (r is SolveResult.NoSolution)
                                lastSolveProvenDead = true
                            AgentBus.log("Full solve unavailable ($r) — partial planner instead")
                            partialPlan(planBoard, reading)
                        }
                    }
                } else {
                    // Uncertainty (racks/cabinets, covered sacks,
                    // hidden layers): partial planner. One
                    // progress move, re-read, replan. Never
                    // demands proof of full solvability, and
                    // visible-model death is never proven death.
                    if (rackCount > 0)
                        AgentBus.log("Racks/cabinets=$rackCount with " +
                            "unknown contents — progress planner " +
                            "(key/target/mobility), no proven-dead stop")
                    partialPlan(planBoard, reading)
                }
                cyclePlanMs = System.currentTimeMillis() - planT0
                if (plan == null) {
                    // Stuck recovery: fresh-frame re-read once per state
                    // (tag misread can block the only legal move).
                    if (tryStuckRecovery(board, reading)) continue
                    // v0.37 destination-blocked trial BEFORE stopping:
                    // death may be a tag/capacity misread artifact
                    // (relay 16356). Accepted only if the relaxed
                    // line survives and pours into the blocked bottle.
                    val trial = relaxedDestinationFallback(
                        reading, planBoard, "no legal progress move")
                    if (trial != null) {
                        planBoard = trial.relaxedBoard; plan = trial.plan
                        trialMove = trial.move
                    } else if (movesMade == 0 && freshDeadRetries.add(canon)) {
                        AgentBus.log("No legal move at zero moves — suspect " +
                            "truncated establish; resetting known total, " +
                            "settling, re-reading")
                        totalGuard.reset()
                        sleep(1500)
                        continue
                    } else {
                        stopForHumanChoice("no legal progress move",
                            "stuck-no-progress-move")
                        return
                    }
                }
                // v0.37 destination-blocked gate, BEFORE pouring a
                // dying move (relay 16356: last empty spent on a
                // non-completing pour while both surviving lines
                // poured into model-blocked bottle 5; the old
                // soft-tag fallback never fired while dying moves
                // remained). Triggers: chosen move spends the last
                // empty without completing, planner all-lines-die,
                // or exact solver proved NoSolution. Trial first;
                // if no trial and the board is proven/all-lines
                // dead with no unlock escape, one fresh re-read,
                // then stop for Sonam WITHOUT pouring the dying
                // move (v0.38 restored). A last-
                // empty spend with no trial still pours (best hard
                // line); all-lines-die with an escape (completion/
                // reveal/locked/thaw) still pours. Explicit
                // override moves are never gated.
                if (override == null && trialMove == null && plan != null) {
                    val m0 = plan.first()
                    val spendsLast =
                        Solver.spendsLastEmptyNonCompleting(planBoard, m0)
                    // v0.39 (relay 17703-17714): a pour leaving zero
                    // known legal moves without completing/unlocking
                    // is terminal even when hidden layers make death
                    // "unproven" — the game showed No Available
                    // Moves right after hue162 6->10. Gate it like
                    // proven death: trial, fresh re-read, human stop
                    // WITHOUT pouring; Sonam can still tap the gamble
                    // himself after the stop.
                    val terminalPour =
                        Solver.isTerminalPour(planBoard, m0)
                    if (lastSolveProvenDead || lastPlanAllDie ||
                        spendsLast || terminalPour) {
                        val trigger = when {
                            lastSolveProvenDead -> "exact solver: no solution"
                            lastPlanAllDie -> "planner all-lines-die"
                            terminalPour -> "terminal pour: zero legal " +
                                "moves after, no completion/unlock"
                            else -> "chosen move spends last empty " +
                                "without completing"
                        }
                        val trial = relaxedDestinationFallback(
                            reading, planBoard, trigger)
                        if (trial != null) {
                            planBoard = trial.relaxedBoard
                            plan = trial.plan; trialMove = trial.move
                            lastSolveProvenDead = false
                            lastPlanAllDie = false
                        } else if (lastSolveProvenDead || lastPlanAllDie ||
                            terminalPour) {
                            val after0 = Solver.apply(planBoard, m0)
                            // A terminal pour has no escape by
                            // construction (zero legal moves, no
                            // completion/key/thaw) — hidden tops,
                            // racks and covered bottles cannot be
                            // reached without a legal move (v0.39).
                            // v0.40 exception (relay 19041): on a
                            // fresh board (zero moves, nothing
                            // completed) the terminal pour uncovers
                            // a hidden layer — the reveal is the
                            // level's opening move, and stopping
                            // (stopping at zero moves) gains
                            // nothing. Pour it and re-read.
                            val freshReveal = terminalPour &&
                                Solver.freshRevealEscape(
                                    planBoard, m0, movesMade)
                            if (freshReveal) AgentBus.log(
                                "Fresh-board reveal pour $m0: terminal " +
                                "in model only (hidden layer uncovers) " +
                                "— pouring, not stopping (v0.40)")
                            val escape = freshReveal || (!terminalPour &&
                                (after0.bottles[m0.to].isComplete ||
                                after0.bottles.any { !it.locked &&
                                    it.top == magicsort.solver.UNKNOWN } ||
                                planBoard.bottles.any { it.locked } ||
                                // Racks/cabinets: contents unknown,
                                // death unproven (v0.38 L209).
                                rackCount > 0 || coveredNow > 0 ||
                                // Ice thaw is an unlock transition (v0.34).
                                Solver.thawsIce(planBoard, m0)))
                            // v0.41: proven all-lines-die (incl.
                            // structural death) is proof even
                            // with locked sacks present — mere
                            // presence is not an escape when no
                            // line completes/reveals to reach
                            // them (relay 19065-19153).
                            if (lastSolveProvenDead || lastPlanAllDie ||
                                !escape) {
                                if (deadGateStates.add(canon)) {
                                    AgentBus.log("Proven-dead/all-die board " +
                                        "(solveDead=$lastSolveProvenDead " +
                                        "allDie=$lastPlanAllDie " +
                                        "terminalPour=$terminalPour) — fresh " +
                                        "re-read once before stopping")
                                    sleep(700)
                                    continue
                                } else if (movesMade == 0 &&
                                        freshDeadRetries.add(canon)) {
                                    // v0.36: proven-dead first board —
                                    // truncated establish; reset total,
                                    // settle re-read once.
                                    AgentBus.log("Proven-dead board at zero " +
                                        "moves — suspect truncated " +
                                        "establish; resetting known total, " +
                                        "settling, re-reading")
                                    totalGuard.reset()
                                    sleep(1500)
                                    continue
                                } else {
                                    // Proven dead: stop for Sonam's
                                    // choice, dying move NOT poured,
                                    // bottom buttons NOT tapped.
                                    stopForHumanChoice(
                                        "proven dead board; dying " +
                                            "move NOT poured",
                                        "stuck-proven-dead")
                                    return
                                }
                            }
                        }
                    }
                }
                if (plan!!.isEmpty()) { stop("empty plan"); return }
                history.add(board.canonical())
                val move = plan!!.first()
                // Expected identity from the PLANNING board (v0.10):
                // a low-confidence locked source is unlocked there
                // with sampled layers, matching its revealed form in
                // fresh reads (tappable via low lock confidence).
                if (move.from !in planBoard.bottles.indices ||
                        move.to !in planBoard.bottles.indices) {
                    AgentBus.log("Plan $move out of range for " +
                        "${planBoard.bottles.size}-bottle board — replanning, no tap")
                    continue
                }
                val expectedSrc = planBoard.bottles[move.from]
                val expectedDst = planBoard.bottles[move.to]
                // Corked-bottle guard (v0.11): a completed bottle is
                // never tapped as source or destination, whatever the
                // tag read says. Planner legalMoves already excludes
                // them; this is belt-and-braces before any tap.
                if (expectedSrc.isComplete || expectedDst.isComplete ||
                    expectedSrc.sinkOnly || expectedSrc.frozen) {
                    AgentBus.log("Plan $move touches a completed/corked or clay/ice source bottle — replanning, no tap")
                    continue
                }
                if (expectedDst.frozen && !expectedDst.isEmpty &&
                    expectedDst.top != move.color) {
                    AgentBus.log("Plan $move: non-matching pour into iced bottle — replanning, no tap")
                    continue
                }
                val expectedAfter = Solver.apply(planBoard, move)
                AgentBus.log("Move ${describeMoves(listOf(move))}: " +
                    "${Palette.name(move.color)} x${move.amount}" +
                    when {
                        Solver.thawsIce(planBoard, move) ->
                            " — completes iced bottle, expecting ice cluster to break/thaw"
                        expectedDst.frozen ->
                            " — pours INTO iced bottle ${move.to} toward completing it"
                        else -> ""
                    })

                // v0.66 pipelined pours (Sonam Dec 30: the game
                // queues a second pour while the first animates).
                // When move 2 is deterministic from this read
                // (Solver.pipelineEligible: disjoint bottles, no
                // reveal/key/completion/rack/ice/sack), tap both
                // pairs back-to-back and verify ONCE against the
                // combined prediction — saving a full verify
                // (~1.9s post-v0.65) per queued pair. Any
                // uncertainty falls back to single-move verify.
                var queuedMove: Move? = null
                var queuedExpected: Board? = null
                if (override == null && trialMove == null &&
                    rackCount == 0 && coveredNow == 0 &&
                    !transitionPending && reading.confidence >= 0.75 &&
                    !expectedDst.isEmpty &&
                    expectedSrc.layers.none { it == magicsort.solver.UNKNOWN } &&
                    expectedDst.layers.none { it == magicsort.solver.UNKNOWN } &&
                    !expectedSrc.hasKey && !expectedDst.hasKey &&
                    !expectedSrc.sinkOnly && !expectedDst.sinkOnly &&
                    !expectedAfter.bottles[move.to].isComplete) {
                    val candidate = plan!!.getOrNull(1) ?: run {
                        // Partial plan returns one move; derive
                        // move 2 by planning on the predicted
                        // board (plan ~60ms vs verify ~1.9s).
                        val pp2 = Solver.planProgress(expectedAfter,
                            effectiveTargets(reading),
                            history + expectedAfter.canonical(),
                            maxDepth = 8, beamWidth = 200,
                            maxMillis = 250, racks = 0,
                            lastMove = move)
                        if (pp2 == null || pp2.allDie ||
                            pp2.allLinesDie ||
                            Solver.spendsLastEmptyNonCompleting(
                                expectedAfter, pp2.move) ||
                            Solver.isTerminalPour(expectedAfter, pp2.move))
                            null else pp2.move
                    }
                    if (candidate != null &&
                        Solver.pipelineEligible(planBoard, move,
                            candidate, rackCount) &&
                        reading.bottles.getOrNull(candidate.from)
                            ?.tappable == true &&
                        reading.bottles.getOrNull(candidate.to)
                            ?.tappable == true &&
                        (reading.bottles[candidate.to].bottle
                            ?.onlyColor == null ||
                            reading.bottles[candidate.to].bottle
                                ?.onlyColor == candidate.color)) {
                        queuedMove = candidate
                        queuedExpected =
                            Solver.apply(expectedAfter, candidate)
                        AgentBus.log("Queued pour eligible: " +
                            "${move.from}->${move.to} then " +
                            "${candidate.from}->${candidate.to} " +
                            "${Palette.name(candidate.color)}" +
                            "x${candidate.amount} — tapping both, " +
                            "verifying combined prediction once")
                    }
                }
                var queuedExecuted = false

                // Attempt the pour; retry if board unchanged (tap didn't
                // register / stale frame), escalating waits each attempt.
                var outcome: String? = null // verified | unlock | divergence | identity
                var attempt = 0
                while (attempt < 3 && outcome == null && !stopRequested) {
                    // Pause pressed during planning: no tap until
                    // RESUME; restart abandons this plan entirely.
                    waitIfPaused()
                    if (restartRequested) { outcome = "identity"; break }
                    attempt++
                    // Inter-tap ~400ms (v0.12; was 750ms), retry
                    // escalates. Tap duration unchanged (~95ms) and
                    // no-change retry still guards registration.
                    val interTap = LiveCalibration.interTapMs + (attempt - 1) * 350L
                    val tapT0 = System.currentTimeMillis()
                    // v0.18 speed: attempt 1 reuses the loop-top
                    // reading (just captured; identity objects are
                    // its bottles) instead of a second capture that
                    // waits out the 650ms screenshot rate limit.
                    // Retries still take a fresh identity read.
                    val fresh = if (attempt == 1) reading
                        else captureAndReadSingle() ?: run { stop("board unreadable before tap"); return }
                    if (fresh.screen == ScreenKind.POPUP_NO_MOVES) {
                        if (handleNoMoves("before tap attempt $attempt")) {
                            outcome = "identity"; break
                        } else return
                    }
                    if (fresh.screen != ScreenKind.BOARD || fresh.board == null ||
                        !fresh.complete) {
                        AgentBus.log("Screen changed/incomplete before tap " +
                            "(${fresh.screen} complete=${fresh.complete}: ${fresh.note}) — replanning")
                        outcome = "identity"
                        break
                    }
                    val srcObj = BoardMatching.findByContents(fresh, expectedSrc, reading.bottles[move.from])
                    val dstObj = BoardMatching.findByContents(fresh, expectedDst, reading.bottles[move.to])
                    if (srcObj == null || dstObj == null || srcObj === dstObj) {
                        // v0.9: identity mismatch = re-read/replan from
                        // fresh consensus board, never a stop. Repeated
                        // identical state is caught by the loop guard.
                        identityFailStreak++
                        AgentBus.log("Identity check failed for $move (attempt $attempt, " +
                            "streak $identityFailStreak) — replanning from fresh read")
                        // v0.28 escape hatch (L186 relay 7401-7423):
                        // identity failure replanned the SAME move
                        // forever until the loop guard stopped the
                        // run. After 2 failures, suspect the pair so
                        // the planner takes an alternative line.
                        if (identityFailStreak >= 2) {
                            addSuspectPair(SuspectPair(
                                planBoard.bottles[move.from].layers,
                                planBoard.bottles[move.to].layers,
                                move.color, 6))
                            identityFailStreak = 0
                            AgentBus.log("Identity failed x2: pair ${move.from}->${move.to} " +
                                "marked suspect, excluded 6 cycles, replanning alternative")
                            RelayClient.event("suspect_pair",
                                "pair ${move.from}->${move.to} ${Palette.name(move.color)} identity-fail x2, excluded 6 cycles")
                        }
                        outcome = "identity"
                        break
                    }
                    // v0.30 (L189 watcher): 8->13 magenta no-effect
                    // repeatedly; bottle 13 later read tag=slate —
                    // a tag bottle rejects non-tag colors, tag was
                    // missed in the planning read. Fresh-read tag
                    // mismatch = replan, never tap.
                    if (dstObj.bottle?.onlyColor != null &&
                        dstObj.bottle.onlyColor != move.color) {
                        // v0.31: soft tag (inconsistent/low-conf)
                        // does not hard-block — trial pour, game
                        // rejects harmlessly if tag was real, pair
                        // learned/excluded on no-effect.
                        val softReason = BoardConsensus.tagSoftReason(dstObj)
                        if (softReason == null &&
                                !isTrialMove(move, trialMove)) {
                            AgentBus.log("Fresh read: destination ${move.to} is " +
                                "tag=${Palette.name(dstObj.bottle.onlyColor!!)} but pour is " +
                                "${Palette.name(move.color)} — replanning, no tap")
                            outcome = "identity"
                            break
                        }
                        AgentBus.log("Fresh read: destination ${move.to} " +
                            (if (isTrialMove(move, trialMove))
                                "hard tag=${Palette.name(dstObj.bottle.onlyColor!!)} " +
                                    "but v0.37 destination-blocked gate accepted " +
                                    "this trial pour of ${Palette.name(move.color)} " +
                                    "— game arbitrates"
                            else "$softReason — trial pour of " +
                                "${Palette.name(move.color)} (soft tag, L193 rule)"))
                    }
                    // v0.37: a capacity-misread destination (3/3)
                    // reads "complete" in the hard board — the
                    // accepted trial pour must still tap it; the
                    // game rejects harmlessly if truly corked.
                    if (srcObj.bottle?.isComplete == true ||
                        (dstObj.bottle?.isComplete == true &&
                            !isTrialMove(move, trialMove)) ||
                        srcObj.bottle?.sinkOnly == true ||
                        srcObj.bottle?.frozen == true) {
                        AgentBus.log("Fresh read: $move source/destination is " +
                            "completed/corked or clay/ice source — replanning, no tap")
                        outcome = "identity"
                        break
                    }
                    // Ice fresh-read guard (v0.35, like sinkOnly):
                    // frozen source never tapped (above); frozen
                    // destination must be empty or matching-top.
                    if (dstObj.bottle?.frozen == true &&
                        dstObj.bottle.isEmpty.not() &&
                        dstObj.bottle.top != move.color) {
                        AgentBus.log("Fresh read: destination ${move.to} is iced " +
                            "with top ${dstObj.bottle.top?.let { Palette.name(it) }} " +
                            "but pour is ${Palette.name(move.color)} — replanning, no tap")
                        outcome = "identity"
                        break
                    }
                    identityFailStreak = 0
                    // v0.25 retry choreography (relay 6590-6633):
                    // the old retry tapped the source first to
                    // "clear stale selection" — but Sonam could
                    // SEE the orange bottle lifted, i.e. selection
                    // was live, so that tap DESELECTED it and the
                    // destination tap merely selected bottle 4.
                    // Retry was guaranteed to fail. Now:
                    // attempt 2 = destination tap ONLY (source may
                    // still be lifted; if it pours, done).
                    // attempt 3 = fresh pair, long lift wait, no
                    // pre-deselect tap.
                    if (attempt == 2) {
                        // v0.30: don't assume source still lifted —
                        // verify/repair selection first (L189).
                        AgentBus.log("Retry attempt 2: lift check before destination tap")
                        if (!ensureSourceLifted(fresh, srcObj, dstObj, move.color) { tag ->
                                learnTagRejection(move, trialMove, planBoard,
                                    tag, "lift frame")
                            }) {
                            outcome = "identity"; break
                        }
                    } else {
                        // Tagged/full bottles lift slower (rope
                        // animation): give the lift time to settle
                        // before the destination tap lands.
                        val liftWait = if (expectedSrc.onlyColor != null ||
                            expectedSrc.layers.size >= expectedSrc.capacity)
                            maxOf(interTap, 650L) else interTap
                        AgentBus.log("Tap attempt $attempt/3: source ${move.from} " +
                            "at (${srcObj.centerX.toInt()},${srcObj.centerY.toInt()}), inter-tap ${liftWait}ms")
                        if (!tapAndWait(srcObj.centerX, srcObj.centerY)) {
                            stop("tap refused (game not foreground?)"); return
                        }
                        sleep(liftWait)
                        // v0.30: empty-destination pours were every
                        // L189 no-effect; confirm lift (and detect
                        // manual board change) before dest tap.
                        if (expectedDst.layers.isEmpty() &&
                            !ensureSourceLifted(fresh, srcObj, dstObj, move.color) { tag ->
                                learnTagRejection(move, trialMove, planBoard,
                                    tag, "lift frame")
                            }) {
                            outcome = "identity"; break
                        }
                    }
                    if (paused) {
                        // Paused mid-pour: do not tap destination.
                        // Selection may be stale on resume; replan.
                        AgentBus.log("Paused mid-pour — destination tap withheld, replanning on resume")
                        outcome = "identity"; break
                    }
                    // v0.12 speed: no selection re-read after the
                    // source tap. It cost a screenshot-rate-limit
                    // wait (~650ms) and usually returned the cached
                    // pre-tap frame anyway; destination identity was
                    // just verified by contents and layout does not
                    // move while a bottle is selected. Popup safety:
                    // the pre-tap identity read already checked for
                    // the popup, and a legal source tap cannot
                    // trigger "No Available Moves".
                    // v0.30: empty bottle centroid is air/glass —
                    // tap upper-third (neck/shoulder hitbox).
                    val dstTapY = if (expectedDst.layers.isEmpty())
                        dstObj.top + dstObj.height * 0.38f else dstObj.centerY
                    AgentBus.log("Tap attempt $attempt/3: destination ${move.to} " +
                        "at (${dstObj.centerX.toInt()},${dstTapY.toInt()})")
                    if (!tapAndWait(dstObj.centerX, dstTapY)) {
                        stop("tap refused (game not foreground?)"); return
                    }
                    // v0.66: queue move 2 while move 1 animates.
                    // Attempt 1 only; positions from the same
                    // verified reading (layout does not move
                    // during pours). No lift-check read — that is
                    // why empty destinations are ineligible.
                    val qm = queuedMove
                    if (qm != null && attempt == 1 && !paused &&
                        !stopRequested) {
                        val qSrc = reading.bottles[qm.from]
                        val qDst = reading.bottles[qm.to]
                        sleep(200)
                        AgentBus.log("Queued pour: source ${qm.from} " +
                            "at (${qSrc.centerX.toInt()}," +
                            "${qSrc.centerY.toInt()})")
                        if (!tapAndWait(qSrc.centerX, qSrc.centerY)) {
                            stop("tap refused (game not foreground?)")
                            return
                        }
                        sleep(maxOf(interTap, 300L))
                        if (!paused && !stopRequested) {
                            AgentBus.log("Queued pour: destination " +
                                "${qm.to} at (${qDst.centerX.toInt()}," +
                                "${qDst.centerY.toInt()})")
                            if (!tapAndWait(qDst.centerX, qDst.centerY)) {
                                stop("tap refused (game not foreground?)")
                                return
                            }
                            queuedExecuted = true
                            RelayClient.event("queued_pour",
                                "queued ${qm.from}->${qm.to} " +
                                    "${Palette.name(qm.color)}" +
                                    "x${qm.amount} after " +
                                    "${move.from}->${move.to}")
                        }
                    }
                    val tapMs = System.currentTimeMillis() - tapT0
                    // Post-pour poll (v0.12): instead of a fixed
                    // 1400ms animation sleep + consensus, poll at
                    // the screenshot rate limit (~650ms): read,
                    // assess, accept as soon as the pour verifies.
                    // No-change/animation-transient reads poll again
                    // (up to ~2.6s) before counting as a failed tap.
                    // Divergence/refinement/low-quality escalates to
                    // consensus before accepting (tolerant reading).
                    val verifyT0 = System.currentTimeMillis()
                    // v0.66: queued pair verifies against the
                    // combined prediction, assessed as move 2
                    // (disjoint bottles keep pour physics exact).
                    val effExpected = if (queuedExecuted)
                        queuedExpected!! else expectedAfter
                    val effMove = if (queuedExecuted)
                        queuedMove!! else move
                    val acceptJump = effExpected.bottles[effMove.to].isComplete ||
                        effMove.color in effectiveTargets(reading)
                    var after: BoardReading? = null
                    var decision: BoardMatching.AfterPour? = null
                    var reason = ""
                    var poll = 0
                    while (poll < 6 && !stopRequested && !paused) {
                        poll++
                        sleep(if (poll == 1) 450 else 250) // v0.65 fresh grab
                        val candidate = captureAndReadSingle(
                            acceptCountJump = acceptJump)
                        if (candidate == null) continue
                        if (candidate.screen == ScreenKind.POPUP_NO_MOVES ||
                            candidate.screen == ScreenKind.HOME) {
                            after = candidate; break
                        }
                        if (candidate.screen != ScreenKind.BOARD ||
                            candidate.board == null) {
                            after = candidate
                            if (poll >= 3) break else continue
                        }
                        // v0.13: verify accepts ONLY a full-total
                        // board (or explained phase increase, marked
                        // complete by the total guard). An incomplete
                        // animation frame never verifies/refines.
                        if (!candidate.complete) {
                            AgentBus.log("Verify poll $poll: incomplete read " +
                                "${candidate.bottles.size}/$knownBottleTotal " +
                                "bottles — polling again, not verifying")
                            after = candidate
                            continue
                        }
                        // v0.66 partial queue: settled read equals
                        // the move-1-only prediction — queued pour
                        // did not take. Accept move 1 as verified
                        // and replan; never re-tap blind.
                        if (queuedExecuted && poll >= 3 &&
                            BoardMatching.boardsMatchRefined(
                                expectedAfter, candidate.board)) {
                            AgentBus.log("Queued pour did not take — " +
                                "move 1 verified alone, replanning")
                            RelayClient.event("queued_pour",
                                "queued pour did not take; " +
                                    "move 1 verified alone")
                            queuedExecuted = false
                            after = candidate
                            decision = BoardMatching.AfterPour.VERIFIED
                            reason = "move 1 verified; queued pour " +
                                "did not take"
                            break
                        }
                        val (d, why) = BoardMatching.assessAfterPour(
                            planBoard, effExpected, candidate.board, effMove,
                            reading.obstacles.count { it.kind == ObjectKind.RACK },
                            candidate.obstacles.count { it.kind == ObjectKind.RACK })
                        after = candidate; decision = d; reason = why
                        when (d) {
                            BoardMatching.AfterPour.VERIFIED -> {
                                if (readQuality(candidate) >= 0.75) break
                                // Verified but shaky read: one consensus
                                // confirmation before trusting it as
                                // the next board.
                                val conf = captureAndReadAdaptive(
                                    forceConsensus = true)
                                if (conf?.board != null && conf.complete) {
                                    val (d2, why2) = BoardMatching.assessAfterPour(
                                        planBoard, effExpected, conf.board, effMove,
                                        reading.obstacles.count { it.kind == ObjectKind.RACK },
                                        conf.obstacles.count { it.kind == ObjectKind.RACK })
                                    after = conf; decision = d2; reason = why2
                                }
                                break
                            }
                            BoardMatching.AfterPour.REFINEMENT -> {
                                // Divergence tolerated. v0.18 speed:
                                // consensus-confirm only a shaky read;
                                // a complete high-quality refinement
                                // board is accepted single-frame (it
                                // already passed total/plausibility).
                                val conf = if (readQuality(candidate) >= 0.75) null
                                    else captureAndReadAdaptive(
                                        forceConsensus = true)
                                if (conf?.board != null && conf.complete) {
                                    val (d2, why2) = BoardMatching.assessAfterPour(
                                        planBoard, effExpected, conf.board, effMove,
                                        reading.obstacles.count { it.kind == ObjectKind.RACK },
                                        conf.obstacles.count { it.kind == ObjectKind.RACK })
                                    after = conf; decision = d2; reason = why2
                                }
                                break
                            }
                            BoardMatching.AfterPour.RETRY_NO_CHANGE -> {
                                // Pour animation may still be running;
                                // poll again before retrying taps.
                                if (poll >= 3) break
                            }
                            BoardMatching.AfterPour.RETRY_SETTLE -> {
                                // Physics-inconsistent animation
                                // read (v0.19): keep polling for
                                // the settled frame; never re-tap.
                                AgentBus.log("Verify poll $poll: $why")
                                if (poll >= 6) break
                            }
                            BoardMatching.AfterPour.STOP_UNREADABLE -> {
                                if (poll >= 2) break
                            }
                        }
                    }
                    val verifyMs = System.currentTimeMillis() - verifyT0
                    if (paused) { outcome = "identity"; break }
                    if (after == null) {
                        stop("board unreadable after $move after post-pour polls — stopping."); return
                    }
                    if (after.screen == ScreenKind.POPUP_NO_MOVES) {
                        // Fatal pour landed: dead board — stop
                        // with manual recommendation (v0.37, no
                        // booster tap).
                        if (handleNoMoves("after pour attempt $attempt")) {
                            outcome = "identity"; break
                        } else return
                    }
                    if (after.screen == ScreenKind.POPUP_WIN ||
                        after.screen == ScreenKind.POPUP_DISMISSABLE) {
                        // v0.52: winning pour landed on the rewards
                        // popup (or an interstitial) — main loop
                        // taps Continue / close X, never Get/ad.
                        movesMade += if (queuedExecuted) 2 else 1; lastMovesMade = movesMade
                        if (after.screen == ScreenKind.POPUP_WIN)
                            noteLevelComplete(movesMade, "win rewards popup")
                        transitionPending = true
                        pendingReading = null
                        outcome = "identity"
                        break
                    }
                    if (after.screen == ScreenKind.HOME) {
                        // v0.46/v0.52: sorted => win; main loop
                        // taps the Level button either way.
                        val sorted = expectedAfter.bottles.all {
                            it.isEmpty || it.isComplete } &&
                            expectedAfter.bottles.count {
                                it.isComplete } >= 3
                        movesMade += if (queuedExecuted) 2 else 1; lastMovesMade = movesMade
                        if (sorted || homeIsWin())
                            noteLevelComplete(movesMade,
                                "home-screen transition")
                        transitionPending = true
                        pendingReading = null
                        outcome = "identity"
                        break
                    }
                    if (after.screen != ScreenKind.BOARD || after.board == null ||
                        !after.complete) {
                        // v0.9/v0.13: unknown or incomplete post-pour
                        // read -> replan from fresh consensus read
                        // (main loop settles until full total), not a
                        // stop and never a verified/stuck verdict on a
                        // partial board. Popup/home handled above.
                        AgentBus.log("Unknown/incomplete screen after $move " +
                            "(complete=${after.complete}: ${after.note}) — replanning")
                        outcome = "identity"
                        break
                    }
                    // Divergence policy inversion (v0.9): mismatch is
                    // information, not a stop. Decision/reason come
                    // from the post-pour poll above. Popup handled
                    // above; repeated identical stuck state is the
                    // loop guard's job.
                    when (decision ?: BoardMatching.AfterPour.STOP_UNREADABLE) {
                        BoardMatching.AfterPour.VERIFIED,
                        BoardMatching.AfterPour.REFINEMENT -> {
                            movesMade += if (queuedExecuted) 2 else 1; lastMovesMade = movesMade
                            recentMoves.add(Triple(move.from, move.to, move.color))
                            if (queuedExecuted) queuedMove?.let {
                                recentMoves.add(Triple(it.from, it.to, it.color)) }
                            while (recentMoves.size > 24) recentMoves.removeAt(0)
                            // Refinement boards count toward loop
                            // detection exactly like verified ones.
                            history.add(after.board.canonical())
                            AgentBus.log(
                                if (decision == BoardMatching.AfterPour.VERIFIED)
                                    "Verified $move (move $movesMade, attempt $attempt): $reason"
                                else "Refinement accepted after $move " +
                                    "(move $movesMade, attempt $attempt): $reason\n" +
                                    "Expected:\n${Palette.describeBoard(expectedAfter)}\n" +
                                    "Read (new truth):\n${Palette.describeBoard(after.board)}")
                            // Reuse as next main-loop reading (v0.12).
                            pendingReading = after
                            pendingReadingMs = System.currentTimeMillis()
                            logMoveTiming(move, movesMade, attempt,
                                tapMs, verifyMs, poll)
                            if (queuedExecuted) RelayClient.event(
                                "queued_pour",
                                "queued pair verified together " +
                                    "tapMs=$tapMs verifyMs=$verifyMs " +
                                    "polls=$poll")
                            if (isTrueGoal(after)) {
                                noteLevelComplete(movesMade, "sorted board")
                                pendingReading = null
                            }
                            outcome = "verified"
                        }
                        BoardMatching.AfterPour.RETRY_SETTLE -> {
                            // Still inconsistent after polls: pour
                            // may have taken; replan from fresh
                            // main-loop read, do not re-tap.
                            AgentBus.log("Settle re-reads still physics-" +
                                "inconsistent after $move: $reason — " +
                                "replanning from fresh read, no re-tap")
                            outcome = "identity"
                        }
                        BoardMatching.AfterPour.RETRY_NO_CHANGE -> {
                            if (queuedExecuted) {
                                AgentBus.log("No change after queued " +
                                    "pair $move + $queuedMove: $reason " +
                                    "— replanning from fresh read, " +
                                    "no re-tap")
                                outcome = "identity"; break
                            }
                            AgentBus.log("No change after $move (attempt $attempt/3): $reason — " +
                                "tap may not have registered; retrying with longer waits")
                            logMoveTiming(move, movesMade + 1, attempt,
                                tapMs, verifyMs, poll)
                            if (attempt >= 3) {
                                // v0.25: three no-effect attempts
                                // (pair / dest-only / long-wait pair)
                                // = game rejects this specific pour
                                // (relay 6590: tagged orange into
                                // [orange], geometry proven, fit
                                // proven). Suspect the PAIR, not the
                                // source: exclude exact src->dst
                                // layers+color for 6 cycles and
                                // replan the alternative line.
                                // v0.31 learn/exclude: a soft-tag
                                // trial pour the game rejected x3
                                // proves the tag was real — exclude
                                // the pair for the session, not 6
                                // cycles, so soft-tag fallback does
                                // not retry it every dead board.
                                val dstReadTag = reading.bottles
                                    .getOrNull(move.to)?.bottle?.onlyColor
                                val learnedTagBlock = dstReadTag != null &&
                                    dstReadTag != move.color
                                addSuspectPair(SuspectPair(
                                    planBoard.bottles[move.from].layers,
                                    planBoard.bottles[move.to].layers,
                                    move.color,
                                    if (learnedTagBlock) 999 else 6))
                                if (learnedTagBlock) AgentBus.log(
                                    "Learned tag block: destination ${move.to} " +
                                    "tag=${Palette.name(dstReadTag!!)} rejects " +
                                    "${Palette.name(move.color)} — pair excluded " +
                                    "for session")
                                if (isTrialMove(move, trialMove)) {
                                    // v0.37: game rejected the trial —
                                    // tag/capacity was real. Never
                                    // re-trial this pair this session.
                                    Solver.learnTrialRejection(
                                        relaxedTrialRejected, planBoard, move)
                                    AgentBus.log("Relaxed-destination trial " +
                                        "${move.from}->${move.to} rejected by " +
                                        "game — excluded for session, " +
                                        "replanning alternative")
                                    RelayClient.event(
                                        "relaxed_destination_trial",
                                        "trial ${move.from}->${move.to} " +
                                            "${Palette.name(move.color)} " +
                                            "rejected by game; excluded " +
                                            "for session")
                                }
                                pendingReading = null
                                AgentBus.log("Pour no-effect x3: pair ${move.from}->${move.to} " +
                                    "${Palette.name(move.color)} marked suspect " +
                                    "(src=${planBoard.bottles[move.from].layers.map { Palette.name(it) }} " +
                                    "dst=${planBoard.bottles[move.to].layers.map { Palette.name(it) }}) " +
                                    "— excluded 6 cycles, replanning alternative")
                                RelayClient.event("suspect_pair",
                                    "pair ${move.from}->${move.to} ${Palette.name(move.color)} no-effect x3, excluded 6 cycles")
                                outcome = "identity"
                                break
                            }
                            sleep(350)
                        }
                        BoardMatching.AfterPour.STOP_UNREADABLE -> {
                            AgentBus.log("Unreadable board after $move: $reason\n" +
                                "Read:\n${Palette.describeBoard(after.board)}")
                            sendStateEvent(after)
                            sendFrameForce("unreadable")
                            stop("board unreadable after $move — stopping instead of tapping blind")
                            return
                        }
                    }
                }
                // outcome verified/unlock/identity -> loop replans from fresh read
            }
            // Loop exits only via stop/return paths above.
        } catch (e: Throwable) {
            // v0.58: was Exception-only — OOM/StackOverflow (Error)
            // killed the thread silently, app idle, no relay trace.
            val stack = e.stackTraceToString().take(3000)
            AgentBus.log("Executor error: ${e.javaClass.simpleName}: ${e.message}\n$stack")
            RelayClient.event("agent_crash", "executor ${e.javaClass.simpleName}: ${e.message}\n$stack")
        } finally {
            AgentBus.running = false
        }
    }

    /** v0.6 stuck recovery: a single misread tag color can make the
     *  only legal move illegal in the model (v0.5: red tag read slate,
     *  red-onto-red-tagged blocked, agent stopped). Before stopping,
     *  log every tag vote/confidence to relay and re-read a fresh
     *  frame once per distinct board state; the loop then replans on
     *  the new read. Never taps an illegal guess. */
    private fun tryStuckRecovery(board: Board, reading: BoardReading): Boolean {
        val canon = board.canonical()
        val tags = reading.bottles.mapIndexedNotNull { i, o ->
            if (o.tagConfidence >= 0) "bottle[$i] tag=${o.bottle?.onlyColor?.let { Palette.name(it) }} " +
                "conf=${"%.2f".format(o.tagConfidence)} votes=[${o.tagVotes}]" else null
        }
        AgentBus.log("No legal progress move — tag votes: " +
            (if (tags.isEmpty()) "(no tagged bottles)" else tags.joinToString("; ")))
        RelayClient.event("stuck_tag_votes", tags.joinToString("; ").ifEmpty { "none" })
        if (!stuckRecoveredStates.add(canon)) return false
        AgentBus.log("Stuck recovery: re-reading fresh frame and replanning once")
        sleep(700)
        return true
    }

    /** Indices matching the suspect source by position/layers. */
    private fun suspectIndices(reading: BoardReading): Set<Int> {
        val suspect = suspectSource ?: return emptySet()
        return reading.bottles.indices.filter { i ->
            val o = reading.bottles[i]
            val dx = (o.centerX - suspect.x).toDouble(); val dy = (o.centerY - suspect.y).toDouble()
            (dx * dx + dy * dy < 90.0 * 90.0) ||
                (o.bottle?.layers == suspect.layers &&
                    o.bottle?.layers?.isNotEmpty() == true)
        }.toSet()
    }

    /** v0.25: index pairs matching the suspect pour by exact
     *  src/dst layers + top color, for planner forbidden set. */
    private fun addSuspectPair(sp: SuspectPair) {
        suspectPairs.removeAll {
            it.srcLayers == sp.srcLayers && it.dstLayers == sp.dstLayers &&
                it.color == sp.color }
        suspectPairs.add(sp)
        while (suspectPairs.size > 6) suspectPairs.removeAt(0)
    }

    private fun suspectPairMoves(board: Board): Set<Pair<Int, Int>> {
        if (suspectPairs.isEmpty()) return emptySet()
        val out = mutableSetOf<Pair<Int, Int>>()
        for (sp in suspectPairs)
            for (i in board.bottles.indices) for (j in board.bottles.indices) {
                if (i != j && board.bottles[i].layers == sp.srcLayers &&
                    board.bottles[j].layers == sp.dstLayers &&
                    board.bottles[i].top == sp.color) out.add(i to j)
            }
        if (out.isNotEmpty())
            AgentBus.log("Planning excluding suspect pair(s) $out")
        return out
    }

    /** v0.44 (relay 22263-22310): learn a hard-tag rejection on
     *  EVERY path that discovers it. Before v0.44 only the
     *  no-effect-x3 path learned; the attempt-2 lift-frame check
     *  aborted to replan first, so the same relaxed trial
     *  (4->0 brown into tag=pink) was re-proposed 3x until the
     *  state-loop guard stopped the run. Suspect pair excluded
     *  for the session; a trial is never re-proposed. */
    private fun learnTagRejection(move: Move, trialMove: Move?,
            planBoard: Board, tagColor: Int, via: String) {
        addSuspectPair(SuspectPair(
            planBoard.bottles[move.from].layers,
            planBoard.bottles[move.to].layers, move.color, 999))
        AgentBus.log("Learned tag block ($via): destination ${move.to} " +
            "tag=${Palette.name(tagColor)} rejects " +
            "${Palette.name(move.color)} — pair excluded for session")
        if (isTrialMove(move, trialMove)) {
            Solver.learnTrialRejection(relaxedTrialRejected, planBoard, move)
            AgentBus.log("Relaxed-destination trial " +
                "${move.from}->${move.to} rejected ($via) — excluded " +
                "for session, replanning alternative")
            RelayClient.event("relaxed_destination_trial",
                "trial ${move.from}->${move.to} " +
                    "${Palette.name(move.color)} rejected ($via); " +
                    "excluded for session")
        }
    }

    /** v0.37 destination-blocked trial (relay 16356), replacing
     *  the v0.31 soft-tag fallback: replan on the relaxed-
     *  destination board (non-sink tags dropped, capacity <4
     *  restored to 4) via Solver.relaxedDestinationTrial, which
     *  accepts ONLY a surviving line whose first move pours into
     *  a hard-board-blocked bottle. Suspect pairs are forbidden,
     *  and a trial the game already rejected this session is
     *  never re-proposed. Trial pour is harmless if the tag/
     *  capacity was real: game rejects, suspect-pair learning
     *  excludes it. */
    private fun relaxedDestinationFallback(reading: BoardReading,
            hardBoard: Board, trigger: String): Solver.RelaxedTrial? {
        val trial = Solver.relaxedDestinationTrial(hardBoard,
            targetColors = effectiveTargets(reading),
            history = history,
            forbidden = recentCycleMoves() + suspectPairMoves(hardBoard),
            excludedSources = suspectIndices(reading),
            racks = reading.obstacles.count { it.kind == ObjectKind.RACK },
            lastMove = recentMoves.lastOrNull()?.let {
                Move(it.first, it.second, 0, it.third) }) ?: return null
        if (Solver.isTrialRejected(relaxedTrialRejected, hardBoard,
                trial.move)) {
            AgentBus.log("Relaxed-destination trial ${trial.move} was " +
                "already rejected by the game this session — no retry")
            return null
        }
        AgentBus.log("Relaxed-destination trial ($trigger): " +
            "${trial.move.from}->${trial.move.to} " +
            "${Palette.name(trial.move.color)}x${trial.move.amount} into " +
            "${trial.blockedReason} (exact=${trial.exact}) — trial pour, " +
            "game arbitrates; rejection is learned/excluded")
        RelayClient.event("relaxed_destination_trial",
            "trial pour ${trial.move.from}->${trial.move.to} " +
                "${Palette.name(trial.move.color)}x${trial.move.amount}; " +
                "${trial.blockedReason}; trigger=$trigger; exact=${trial.exact}",
            JSONObject().put("from", trial.move.from)
                .put("to", trial.move.to)
                .put("color", Palette.name(trial.move.color))
                .put("amount", trial.move.amount)
                .put("blockedBottle", trial.blockedBottle)
                .put("blockedReason", trial.blockedReason)
                .put("trigger", trigger)
                .put("exact", trial.exact))
        return trial
    }

    private fun isTrialMove(move: Move, trial: Move?): Boolean =
        trial != null && move.from == trial.from &&
            move.to == trial.to && move.color == trial.color

    /** v0.3 uncertainty-aware partial plan: log chosen move, heuristic
     *  scores and top alternatives with reasons; return single move. */
    private fun partialPlan(board: Board, reading: BoardReading): List<Move>? {
        val excluded = suspectIndices(reading)
        if (excluded.isNotEmpty())
            AgentBus.log("Planning excluding suspect source(s) $excluded")
        val pp = Solver.planProgress(board, effectiveTargets(reading), history,
            // v0.23: plan was 1-24ms live vs 2-3.3s verify; give
            // the deeper/diverse beam a real budget.
            maxDepth = 12, beamWidth = 300, maxMillis = 600,
            forbidden = recentCycleMoves() + suspectPairMoves(board),
            excludedSources = excluded,
            racks = reading.obstacles.count { it.kind == ObjectKind.RACK },
            // v0.22: last executed move — planner must not reverse
            // it or empty-swap twice (relay 4491-4503 ping-pong).
            lastMove = recentMoves.lastOrNull()?.let {
                Move(it.first, it.second, 0, it.third) })
        suspectSource?.let {
            it.cyclesLeft--
            if (it.cyclesLeft <= 0) suspectSource = null
        }
        suspectPairs.forEach { it.cyclesLeft-- }
        suspectPairs.removeAll { it.cyclesLeft <= 0 }
        // v0.38: only PROVEN all-lines-die (no racks/covered/
        // unknowns) gates/stops; visible lines dying under
        // cabinets is uncertainty — pour the progress move.
        lastPlanAllDie = pp?.provenAllLinesDie == true
        if (pp == null) return null
        val alt = pp.alternatives.take(3).joinToString(" | ") { sm ->
            "${sm.move.from}->${sm.move.to} ${Palette.name(sm.move.color)}x${sm.move.amount} " +
                "score=${"%.0f".format(sm.score)} [${sm.reasons.joinToString("; ")}]"
        }
        AgentBus.log("Partial plan (uncertainty): board score " +
            "${"%.0f".format(pp.boardScoreBefore)} -> ${"%.0f".format(pp.boardScoreAfter)} " +
            "immediate, best sequence ${"%.0f".format(pp.score)}" +
            (if (pp.completesBottle) ", COMPLETES a bottle (watch for sack unlock)" else "") +
            "\n  alternatives: $alt")
        RelayClient.event("partial_plan",
            "move ${pp.move.from}->${pp.move.to} ${Palette.name(pp.move.color)}x${pp.move.amount}",
            JSONObject()
                .put("boardScoreBefore", pp.boardScoreBefore)
                .put("boardScoreAfter", pp.boardScoreAfter)
                .put("sequenceScore", pp.score)
                .put("completesBottle", pp.completesBottle)
                .put("targetColors", JSONArray(reading.targetColors.map { Palette.name(it) }))
                .put("alternatives", alt))
        return listOf(pp.move)
    }

    /** Rack/cabinet targets + sack icon unlock colors (v0.18). */
    private fun effectiveTargets(reading: BoardReading): Set<Int> =
        (reading.targetColors + reading.sackTargets).toSet()

    /** Moves repeated in the last few pours (v0.18 cycle guard):
     *  same from/to/color twice within 6 moves = cycle signature;
     *  forbid that pair for the next plan if alternatives exist. */
    private fun recentCycleMoves(): Set<Pair<Int, Int>> {
        val recent = recentMoves.takeLast(6)
        return recent.groupingBy { it }.eachCount()
            .filter { it.value >= 2 }.keys
            .map { it.first to it.second }.toSet()
    }

    private fun describeMoves(moves: List<Move>): String =
        moves.joinToString(", ") { "${it.from}->${it.to} ${Palette.name(it.color)}x${it.amount}" }

    // ---------- telemetry ----------

    private fun sendStateEvent(reading: BoardReading) {
        val board = reading.board ?: return
        val hash = Palette.describeBoard(board).hashCode()
        val changed = hash != lastBoardHash
        lastBoardHash = hash
        val bottles = JSONArray()
        reading.bottles.forEachIndexed { i, o ->
            val b = JSONObject()
                .put("index", i).put("kind", o.kind.name)
                .put("bbox", JSONArray(listOf(o.left, o.top, o.right, o.bottom)))
                .put("layers", JSONArray(o.bottle?.layers?.map { Palette.name(it) } ?: emptyList<String>()))
                .put("samples", JSONArray(o.samples.map { it.describe() }))
            o.bottle?.onlyColor?.let { b.put("onlyColor", Palette.name(it)) }
            if (o.bottle?.locked == true) b.put("locked", true)
            bottles.put(b)
        }
        RelayClient.event("state", reading.note, JSONObject()
            .put("board", Palette.describeBoard(board))
            .put("bottles", bottles)
            .put("targetColors", JSONArray(reading.targetColors.map { Palette.name(it) }))
            .put("obstacles", JSONArray(reading.obstacles.map { it.kind.name })))
        // v0.12 speed: no forced frame grab per state change (it
        // could wait on the screenshot rate limit); periodic frames
        // + stuck/stop frames still give HAL eyes.
        if (changed) maybePeriodicFrame()
    }

    private fun gameForeground(): Boolean =
        AgentBus.accessibility?.gameInForeground() == true

    private fun sendFrameForce(reason: String) {
        if (!AgentBus.running || !gameForeground()) return
        AgentBus.frameSource()?.grabFrame()?.let { RelayClient.sendFrame(it, reason, force = true) }
    }

    private fun maybePeriodicFrame() {
        if (!AgentBus.running || !gameForeground()) return
        AgentBus.frameSource()?.grabFrame()?.let { RelayClient.sendFrame(it, "periodic", force = false) }
    }

    // ---------- capture / debug ----------

    /** Read quality 0..1 (v0.12): sample match quality + tag/lock
     *  confidence + ad-count sanity. High quality + consistent with
     *  expectation = single frame is enough; low quality escalates
     *  to consensus. Hidden "?" layers are normal, not low quality. */
    private fun readQuality(r: BoardReading): Double {
        if (r.screen != ScreenKind.BOARD || r.board == null) return 0.0
        // v0.13 quality gate: incomplete (count-drop) reads and
        // completed-count regressions are never high quality, so
        // they can never take the single-frame fast path.
        if (!r.complete) return 0.1
        if (knownBottleTotal > 0 && r.bottles.size < knownBottleTotal)
            return 0.1
        if (!BoardMatching.plausible(r.board)) return 0.2
        var q = 1.0
        val completed = r.board.bottles.count { !it.locked && it.isComplete }
        if (completed < knownCompletedCount) q *= 0.3
        // Empty count plausibility: empties are a subset of the
        // total and cannot exceed the bottles not completed/locked.
        val empty = r.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE }
        if (empty > r.bottles.size) q *= 0.3
        val samples = r.bottles.flatMap { it.samples }.filter { !it.gray }
        if (samples.isNotEmpty()) {
            val good = samples.count { it.matchScore in 0.0..40.0 }
            q *= 0.55 + 0.45 * good.toDouble() / samples.size
        }
        if (r.bottles.any { it.tagConfidence in 0.0..0.45 }) q *= 0.8
        if (r.bottles.any {
                it.kind == ObjectKind.COVERED_BOTTLE &&
                    it.lockConfidence in 0.0..0.67 }) q *= 0.85
        if (r.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } > 1) q *= 0.5
        return q
    }

    /** Adaptive consensus (v0.12 speed; v0.13 stricter gate):
     *  single frame ONLY when the read is complete, bottle count
     *  equals the known total, completed/empty counts plausible,
     *  and quality high. Establishing the total (first board of a
     *  session) always takes consensus, so a mid-animation first
     *  frame cannot set a short total. 2nd/3rd frames are spaced
     *  past the 650ms screenshot cache — v0.12's back-to-back reads
     *  could "agree" on the same cached incomplete frame. */
    private fun captureAndReadAdaptive(
        forceConsensus: Boolean = false
    ): BoardReading? {
        val first = captureAndReadSingle() ?: return null
        if (paused) return first
        // v0.54 transition fast-path (relay 37294-37303:
        // sorted->HOME took ~14s, much of it consensus on
        // non-board screens): a classified win/home/
        // dismissable screen with a located tap target is
        // already gated by BoardReader; consensus frames
        // only add 650ms sleeps. Single frame suffices —
        // if the tap does not change the screen, attempt
        // caps stop the run. Board reads unchanged.
        if (!forceConsensus && first.screen != ScreenKind.BOARD &&
            first.screen != ScreenKind.UNKNOWN_SCREEN &&
            first.screen != ScreenKind.POPUP_NO_MOVES &&
            first.transitionTap != null) return first
        if (!forceConsensus && first.screen == ScreenKind.BOARD &&
            first.complete && knownBottleTotal > 0 &&
            first.bottles.size == knownBottleTotal &&
            readQuality(first) >= 0.70) return first
        sleep(120) // v0.65 fresh-frame grab
        val second = captureAndReadSingle() ?: return first.also { noteAcceptedReading(it) }
        fun key(r: BoardReading) = r.screen to r.board?.canonical()
        if (key(first) == key(second) && first.complete == second.complete)
            return BoardConsensus.merge(listOf(first, second))
                .also { noteAcceptedReading(it) }
        if (paused) return BoardConsensus.merge(listOf(first, second))
            .also { noteAcceptedReading(it) }
        sleep(120) // v0.65 fresh-frame grab
        val third = captureAndReadSingle()
            ?: return BoardConsensus.merge(listOf(first, second))
                .also { noteAcceptedReading(it) }
        val merged = BoardConsensus.merge(listOf(first, second, third))
        AgentBus.log("Consensus read: frames disagreed, merged 3 " +
            "(screen=${merged.screen} complete=${merged.complete} " +
            "bottles=${merged.bottles.size}/$knownBottleTotal " +
            "conf=${"%.2f".format(merged.confidence)})")
        noteAcceptedReading(merged)
        return merged
    }

    /** Record an accepted (complete) reading into the known-total
     *  invariant: total only established/raised, completed floor
     *  only raised, rack count refreshed, best full read kept. */
    private fun noteAcceptedReading(r: BoardReading) {
        if (r.screen != ScreenKind.BOARD || r.board == null || !r.complete)
            return
        // v0.17: total/completed/racks are owned by totalGuard,
        // updated only inside captureAndReadSingle's assess() —
        // a merged/consensus reading here must never raise the
        // total on its own (cabinet-split animation read did).
        lastFullReading = r
    }

    /** Per-move timing breakdown to relay (v0.12): read/plan/tap/
     *  verify/total so the next iteration targets the real
     *  bottleneck instead of guessing. */
    private fun logMoveTiming(move: Move, moveNo: Int, attempt: Int,
                              tapMs: Long, verifyMs: Long, polls: Int) {
        val total = System.currentTimeMillis() - cycleStartMs
        val msg = "move_timing move=$moveNo ${move.from}->${move.to} " +
            "attempt=$attempt read=${cycleReadMs}ms plan=${cyclePlanMs}ms " +
            "tap=${tapMs}ms verify=${verifyMs}ms polls=$polls total=${total}ms"
        AgentBus.log(msg)
        RelayClient.event("move_timing", msg, JSONObject()
            .put("move", moveNo).put("from", move.from).put("to", move.to)
            .put("attempt", attempt).put("readMs", cycleReadMs)
            .put("planMs", cyclePlanMs).put("tapMs", tapMs)
            .put("verifyMs", verifyMs).put("polls", polls)
            .put("totalMs", total))
    }

    /** Single settled read (v0.13 known-total invariant).
     *  Normal path is ONE frame (speed kept): a complete read at
     *  the known total returns immediately. A count-drop /
     *  completed-regression / unexplained-increase read is an
     *  incomplete animation frame: settle past the 650ms
     *  screenshot cache (v0.12 slept 450ms and re-read the SAME
     *  cached frame, so short reads "agreed" and the total
     *  ratcheted down) and re-read, up to ~7 frames, until the
     *  total is restored. On timeout return the best incomplete
     *  read flagged complete=false — callers settle/replan/stop
     *  unreadable, never plan/verify/stuck on a partial board.
     *  [acceptCountJump] = pour just completed a bottle/rack
     *  target, so a capped increase is an explained phase change.
     *  [liftPlanned]/[liftSource] (v0.47): lift-check read — a
     *  frame that is exactly the planned board minus the raised
     *  source returns immediately WITHOUT touching the total
     *  guard (no heal-down, no 7-attempt settle burn). */
    private fun captureAndReadSingle(acceptCountJump: Boolean = false,
        liftPlanned: Board? = null, liftSource: Bottle? = null): BoardReading? {
        // Accessibility screenshots are taken only while the game is
        // foreground (never other apps). After Start, give Sonam time to
        // switch to Magic Sort instead of dying on the agent's own UI.
        if (AgentBus.accessibility != null && AgentBus.capture == null) {
            var waited = 0L
            while (!stopRequested && !paused && AgentBus.accessibility?.gameInForeground() != true &&
                waited < 20000) {
                if (waited == 0L) AgentBus.log("Waiting for Magic Sort foreground\u2026")
                sleep(500); waited += 500
            }
        }
        val capture = AgentBus.frameSource() ?: run {
            AgentBus.log("No frame source: " +
                (AgentBus.captureFailureReason ?: "accessibility service not connected"))
            return null }
        val reader = BitmapBoardReader(BoardReader(LiveCalibration.snapshot()))
        var bestIncomplete: BoardReading? = null
        var lastUnknown: BoardReading? = null
        repeat(7) { attempt ->
            // v0.17 prompt pause: abort settle/re-read loops within
            // one frame instead of spinning 7x while paused (live
            // Level 177 pause during 8/10 loops did nothing for ~20s).
            if (paused) return bestIncomplete ?: lastUnknown ?:
                BoardReading(ScreenKind.UNKNOWN_SCREEN, null,
                    emptyList(), emptyList(), "paused", complete = false)
            val frame = capture.grabFrame(fresh = true) // v0.65
            if (frame != null) {
                val reading = reader.read(frame)
                // v0.60: no full-size PNG debug dumps on known
                // transition screens (win/home/dismissable) —
                // heavy compress+copy exactly at level-complete.
                if ((reading.screen == ScreenKind.UNKNOWN_SCREEN ||
                    reading.screen == ScreenKind.POPUP_NO_MOVES) ||
                    (reading.screen == ScreenKind.BOARD &&
                    readQuality(reading) < 0.6)) saveDebug(frame, reading, reader)
                frame.recycle() // v0.59: ~10MB copy, was leaked per read
                when (reading.screen) {
                    ScreenKind.HOME, ScreenKind.POPUP_NO_MOVES,
                    ScreenKind.POPUP_WIN, ScreenKind.POPUP_DISMISSABLE ->
                        return reading
                    ScreenKind.BOARD -> {
                        val board = reading.board
                        if (board == null) {
                            lastUnknown = reading
                        } else if (liftPlanned != null && liftSource != null &&
                            Solver.isLiftSourceMissing(liftPlanned, board, liftSource)) {
                            // v0.47: raised source undetected, rest
                            // identical — source is lifted. Return
                            // before the total guard so the known
                            // total is never healed down by a lift
                            // frame, and skip noteAcceptedReading so
                            // lastFullReading keeps the full board.
                            AgentBus.log("Lift frame: source undetected while " +
                                "raised (${reading.bottles.size}/" +
                                "${liftPlanned.bottles.size} bottles, rest " +
                                "identical) — source lifted (v0.47)")
                            return reading.copy(complete = true)
                        } else {
                            val completed = board.bottles.count {
                                !it.locked && it.isComplete }
                            val racks = reading.obstacles.count {
                                it.kind == ObjectKind.RACK }
                            val prevTotal = knownBottleTotal
                            val verdict = totalGuard.assess(
                                reading.bottles.size, completed,
                                racks, acceptCountJump)
                            if (BoardTotalGuard.acceptable(verdict)) {
                                val full = reading.copy(complete = true)
                                if (verdict == BoardTotalGuard.Verdict.PHASE_INCREASE)
                                    AgentBus.log("Known bottle total $prevTotal -> " +
                                        "${reading.bottles.size} (confirmed phase increase)")
                                if (verdict == BoardTotalGuard.Verdict.HEALED_DOWN)
                                    AgentBus.log("Known bottle total healed $prevTotal -> " +
                                        "${reading.bottles.size} (phantom raise or new level; modal settled count)")
                                noteAcceptedReading(full)
                                return full
                            }
                            AgentBus.log("Incomplete read ${reading.bottles.size}/" +
                                "$knownBottleTotal bottles ($verdict, " +
                                "completed=$completed/$knownCompletedCount) " +
                                "attempt ${attempt + 1}/7 — settling past " +
                                "screenshot cache and re-reading")
                            val incomplete = reading.copy(complete = false)
                            if (bestIncomplete == null ||
                                incomplete.bottles.size >
                                    bestIncomplete!!.bottles.size)
                                bestIncomplete = incomplete
                        }
                    }
                    ScreenKind.UNKNOWN_SCREEN -> lastUnknown = reading
                }
            }
            if (attempt < 6) sleep(120) // v0.65: fresh grab waits exact rate-limit remainder; 700 was cache-outlasting
        }
        // Timeout: best full read is kept in lastFullReading for
        // logging; return the flagged incomplete read so callers
        // heal/replan instead of planning on partial state.
        bestIncomplete?.let {
            AgentBus.log("Could not restore full $knownBottleTotal-bottle " +
                "read after settle attempts (best ${it.bottles.size}); " +
                "returning flagged incomplete read")
            return it
        }
        val lu = lastUnknown
        return if (lu != null && lu.screen != ScreenKind.UNKNOWN_SCREEN) lu else lu
    }

    private fun saveDebug(frame: Bitmap, reading: BoardReading, reader: BitmapBoardReader) {
        try {
            val dir = File(context.getExternalFilesDir(null), "debug").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val overlay = reader.debugOverlay(frame, reading)
            try {
                FileOutputStream(File(dir, "frame-$stamp.png")).use {
                    overlay.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally { overlay.recycle() }
            FileOutputStream(File(dir, "raw-$stamp.png")).use {
                frame.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            val sb = StringBuilder()
            sb.append("${reading.screen} ${reading.note}\n")
            sb.append("frame ${frame.width}x${frame.height} seq=${AgentBus.frameSource()?.frameSeq} " +
                "calibration paletteMaxScore=${LiveCalibration.paletteMaxScore} " +
                "sampleShift=${LiveCalibration.sampleShiftFrac} " +
                "clusterMerge=${LiveCalibration.clusterMergeScore}\n")
            reading.board?.let { sb.append(Palette.describeBoard(it)).append("\n") }
            reading.bottles.forEachIndexed { i, o ->
                sb.append("bottle[$i] ${o.kind} bbox=${o.left},${o.top}..${o.right},${o.bottom} ${o.note}\n")
                o.samples.forEachIndexed { j, s ->
                    sb.append("  layer[$j] ${s.describe()}\n")
                }
            }
            reading.obstacles.forEach {
                sb.append("obstacle ${it.kind} bbox=${it.left},${it.top}..${it.right},${it.bottom} ${it.note}\n")
            }
            File(dir, "state-$stamp.txt").writeText(sb.toString())
            // Keep last ~20 dumps (3 files each).
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(60)?.forEach { it.delete() }
        } catch (e: Throwable) {
            AgentBus.log("Debug save failed: ${e.message}")
        }
    }

    /** v0.30 (L189 relay 9443-9571): every no-effect pour targeted
     *  an EMPTY bottle and retries assumed selection state instead
     *  of checking it. If the destination tap was ignored during
     *  the lift animation, the source stays lifted: attempt 2's
     *  destination-only tap then selects/deselects the empty, and
     *  attempt 3's source tap DESELECTS the still-lifted source —
     *  guaranteed no-effect x3. Fix: observe selection. A lifted
     *  bottle's bbox top sits >=14px above its baseline row slot.
     *  Returns the lifted object, or null if none/inconclusive. */
    private fun liftedBottle(baseline: BoardReading, frame: BoardReading): DetectedObject? {
        if (frame.board == null || !frame.complete) return null
        for (o in frame.bottles) {
            val base = baseline.bottles.minByOrNull {
                kotlin.math.abs(it.centerX - o.centerX) +
                    kotlin.math.abs(it.centerY - o.centerY) } ?: continue
            if (kotlin.math.abs(base.centerX - o.centerX) < 60 &&
                o.top < base.top - 14) return o
        }
        return null
    }

    /** Confirm the source is actually lifted before tapping the
     *  destination; repair selection state if not. Inconclusive
     *  frame = proceed (never stall on detection). */
    /** Returns false if the board changed under us (manual
     *  intervention): caller replans fresh, selection cleared. */
    private fun ensureSourceLifted(fresh: BoardReading, srcObj: DetectedObject,
        dstObj: DetectedObject, color: Int,
        onTagReject: ((Int) -> Unit)? = null): Boolean {
        val frame = captureAndReadSingle(liftPlanned = fresh.board,
            liftSource = srcObj.bottle) ?: return true
        if (frame.board == null || !frame.complete) {
            AgentBus.log("Lift check inconclusive — proceeding to destination")
            return true
        }
        // Tag-destination verification on the lift frame: a tag
        // missed in planning (L189 bottle13 tag=slate) rejects
        // the pour in-game; abort to replan instead of no-effect.
        val dstNow = frame.bottles.minByOrNull {
            kotlin.math.abs(it.centerX - dstObj.centerX) +
                kotlin.math.abs(it.centerY - dstObj.centerY) }
        if (dstNow?.bottle?.onlyColor != null &&
            dstNow.bottle.onlyColor != color &&
            BoardConsensus.tagSoftReason(dstNow) == null) {
            AgentBus.log("Lift frame: destination tag=" +
                "${Palette.name(dstNow.bottle.onlyColor!!)} rejects " +
                "${Palette.name(color)} — clearing selection, replanning")
            // v0.44: learn before replanning, or the planner
            // re-proposes the same rejected trial forever.
            onTagReject?.invoke(dstNow.bottle.onlyColor!!)
            liftedBottle(fresh, frame)?.let {
                tapAndWait(it.centerX, it.centerY); sleep(350)
            }
            pendingReading = frame
            pendingReadingMs = System.currentTimeMillis()
            return false
        }
        if (fresh.board != null &&
            frame.board.canonical() != fresh.board.canonical()) {
            // v0.42 (relay 20089-20128): lifted source reading
            // ±1 duplicate top layer with every other bottle
            // identical is a lift read artifact, not a manual
            // board change — aborting/replanning on the phantom
            // board oscillated into state-loop x4 and a 1500-coin
            // extreme rescue. Source is lifted; proceed straight
            // to the destination tap (verify still requires an
            // actual board change after the pour).
            val srcBottle = srcObj.bottle
            // v0.47: frame = planned minus the raised source —
            // lifted, not a manual change (belt-and-braces; the
            // lift read normally returns this before the guard).
            if (srcBottle != null &&
                Solver.isLiftSourceMissing(fresh.board, frame.board, srcBottle)) {
                AgentBus.log("Lift frame: source missing, rest identical " +
                    "— source lifted (v0.47), proceeding to destination")
                return true
            }
            if (srcBottle != null &&
                Solver.isLiftReadArtifact(fresh.board, frame.board, srcBottle)) {
                AgentBus.log("Lift frame: one bottle reads as a lift " +
                    "artifact (duplicate top layer / merged cabinet " +
                    "column / source vanished + tall phantom / " +
                    "key-layer color flip), rest identical — " +
                    "source lifted (v0.42/v0.51/v0.57/v0.67), " +
                    "proceeding to destination")
                return true
            }
            AgentBus.log("Board changed since plan (manual intervention?) — " +
                "clearing selection, replanning fresh")
            liftedBottle(fresh, frame)?.let {
                tapAndWait(it.centerX, it.centerY); sleep(350)
            }
            pendingReading = frame
            pendingReadingMs = System.currentTimeMillis()
            return false
        }
        val lifted = liftedBottle(fresh, frame)
        when {
            lifted != null &&
                kotlin.math.abs(lifted.centerX - srcObj.centerX) < 60 ->
                AgentBus.log("Lift check: source confirmed lifted")
            lifted != null -> {
                AgentBus.log("Lift check: WRONG bottle lifted at " +
                    "(${lifted.centerX.toInt()},${lifted.centerY.toInt()}) — " +
                    "deselecting it, then tapping source")
                tapAndWait(lifted.centerX, lifted.centerY); sleep(400)
                tapAndWait(srcObj.centerX, srcObj.centerY); sleep(550)
            }
            else -> {
                AgentBus.log("Lift check: source NOT lifted — re-tapping source")
                tapAndWait(srcObj.centerX, srcObj.centerY); sleep(550)
            }
        }
        return true
    }

    private fun tapAndWait(x: Float, y: Float): Boolean {
        // v0.62: never tap our own overlay (a transition
        // close-X tap landing on STOP hid the UX layer).
        // v0.63: but refusing stranded the run when the target
        // legitimately sits under the overlay (relay 46081:
        // popup close X at (988,412) under the top-right
        // overlay). Instead the overlay window goes
        // FLAG_NOT_TOUCHABLE for this one gesture, so the tap
        // reaches the game and still cannot hit STOP.
        val svc = AgentBus.accessibility ?: run { AgentBus.log("No accessibility service"); return false }
        if (Overlay.containsTap(x, y))
            AgentBus.log("Tap target (${x.toInt()},${y.toInt()}) under " +
                "agent overlay — tapping through (overlay " +
                "non-touchable for this gesture)")
        val result = Overlay.withTapThrough(x, y) {
            val latch = CountDownLatch(1)
            var ok = false
            svc.tap(x, y) { r -> ok = r; latch.countDown() }
            latch.await(3, TimeUnit.SECONDS)
            ok
        }
        if (result == null) {
            AgentBus.log("Tap refused: (${x.toInt()},${y.toInt()}) on " +
                "agent overlay and tap-through unavailable")
            RelayClient.event("tap_refused_overlay",
                "tap (${x.toInt()},${y.toInt()}) on overlay, tap-through failed")
            return false
        }
        return result
    }

    private fun sleep(ms: Long) {
        var left = ms
        while (left > 0 && !stopRequested) {
            val chunk = minOf(left, 100)
            Thread.sleep(chunk); left -= chunk
        }
    }
}
