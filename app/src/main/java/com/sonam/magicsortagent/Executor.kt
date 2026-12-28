package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Bitmap
import magicsort.solver.Board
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
 *  - Racks, covered sacks, ad/reward bottle, boosters, +bottle (900 coins),
 *    SALE/SPIN/shop UI: never tapped. Detection failure, popup, or content
 *    divergence stops execution instead of tapping blind.
 *  - Home screen: no tap unless Sonam explicitly armed start-from-home,
 *    in which case exactly one tap on the Level button, then re-detect.
 *  - Relay commands (stop/pause/resume/retry-read/set-calibration/tap-pair)
 *    go through the same guardrails; local STOP latch always wins.
 */
class Executor(private val context: Context) {

    @Volatile private var stopRequested = false
    @Volatile var paused = false; private set
    private var thread: Thread? = null
    @Volatile private var overrideMove: Pair<Int, Int>? = null
    @Volatile private var lastBoardHash: Int = 0
    private var identityFailStreak = 0
    // v0.3 partial-plan loop state: visited states (loop avoidance),
    // progress tracking (stuck detection), unlock observation.
    private val history = HashSet<String>()
    private val stateVisits = HashMap<String, Int>()
    private var bestScore = Double.NEGATIVE_INFINITY
    private var movesSinceBest = 0
    private var prevCovered = -1
    private var lastBottleCount = -1
    private var prevCompleted = -1
    private val stuckRecoveredStates = HashSet<String>()

    val isRunning get() = thread?.isAlive == true && !stopRequested

    fun start() {
        if (thread?.isAlive == true) return
        stopRequested = false
        paused = false
        ColorRegistry.reset() // stable color ids for this session
        lastBottleCount = -1
        RelayClient.localStopLatch = false
        AgentBus.log("Capture source: " + (AgentBus.frameSource()?.description
            ?: "NONE (${AgentBus.captureFailureReason ?: "accessibility not connected"})"))
        AgentBus.running = true
        AgentBus.executor = this
        RelayClient.start()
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

    // ---------- relay command handling ----------

    fun handleRelayCommand(cmd: RelayClient.Command): String {
        return when (cmd.type) {
            "stop" -> { stop("relay stop"); "stopped" }
            "pause" -> { paused = true; AgentBus.log("Paused by relay"); "paused" }
            "resume" -> {
                paused = false
                if (!isRunning) start()
                AgentBus.log("Resumed by relay"); "resumed"
            }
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

    /** v0.7: game "No Available Moves" popup. Stop immediately, log
     *  game_no_moves, NEVER tap Play On / 900 coins / ad. Sonam must
     *  dismiss/restart himself; agent resumes on a fresh board. */
    private fun stopNoMoves(where: String) {
        AgentBus.log("game_no_moves popup detected ($where) — stopping; " +
            "never tapping Play On/coins/ad. Dismiss or restart the level, then Start.")
        RelayClient.event("game_no_moves", "No Available Moves popup ($where); agent stopped, no tap")
        sendFrameForce("game-no-moves")
        stop("game_no_moves popup ($where) — Sonam to dismiss/restart; agent will not tap Play On")
    }

    // ---------- main loop ----------

    private fun runLoop() {
        try {
            var movesMade = 0
            while (!stopRequested && movesMade < 200) {
                while (paused && !stopRequested) sleep(300)
                if (stopRequested) break
                var reading = captureAndReadConsensus() ?: run {
                    stop("board unreadable — no frame/screen not recognized after consensus reads. Debug dump saved."); return
                }
                // Self-healing re-read (v0.9): unknown screen is a
                // settle/re-read, not a stop, until 3 consensus attempts.
                var healAttempts = 0
                while (reading.screen == ScreenKind.UNKNOWN_SCREEN && healAttempts < 2
                    && !stopRequested) {
                    healAttempts++
                    AgentBus.log("Unknown screen (${reading.note}) — settle + consensus re-read $healAttempts/2")
                    sleep(900)
                    reading = captureAndReadConsensus() ?: break
                }
                when (reading.screen) {
                    ScreenKind.HOME -> {
                        if (!AgentBus.armedStartFromHome) {
                            stop("on home screen, not in a level — not tapping (arm start-from-home to allow Level tap)")
                            return
                        }
                        val frame = AgentBus.frameSource()?.grabFrame()
                        if (frame == null) { stop("no frame for home tap"); return }
                        val (x, y) = BoardReader(LiveCalibration.snapshot())
                            .levelButtonCenter(frame.width, frame.height)
                        AgentBus.log("Armed: tapping Level button once")
                        if (!tapAndWait(x, y)) { stop("Level tap refused"); return }
                        AgentBus.armedStartFromHome = false // one tap only, re-arm required
                        sleep(2500)
                        continue
                    }
                    ScreenKind.POPUP_NO_MOVES -> { stopNoMoves("main loop"); return }
                    ScreenKind.UNKNOWN_SCREEN -> {
                        stop("unknown screen: ${reading.note}"); return
                    }
                    ScreenKind.BOARD -> { /* fall through */ }
                }
                val board = reading.board!!
                AgentBus.log("Board: ${reading.note}\n${Palette.describeBoard(board)}")
                sendStateEvent(reading)
                if (board.isGoal()) {
                    AgentBus.log("Level solved 🎉 ($movesMade moves)")
                    RelayClient.event("level_complete", "level solved in $movesMade moves")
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
                    sendFrameForce("stuck-state-loop")
                    stop("stuck: same board state seen $visits times — loop; frame sent to relay")
                    return
                }
                // Confidence-aware planning (v0.9): low-confidence
                // consensus layers plan as UNKNOWN, not hard facts.
                val planBoard = BoardConsensus.planningBoard(reading)
                reading.bottles.forEachIndexed { i, o ->
                    if (o.kind == ObjectKind.COVERED_BOTTLE && o.lockConfidence in 0.0..0.67)
                        AgentBus.log("Low-confidence locked bottle[$i] " +
                            "(lockConf=${"%.2f".format(o.lockConfidence)} ${o.sackEvidence}) " +
                            "— planning as revealed ${planBoard.bottles.getOrNull(i)?.layers?.map { Palette.name(it) }}")
                }
                if (planBoard.hasUnknown && !board.hasUnknown)
                    AgentBus.log("Low-confidence layers treated as unknown for planning " +
                        "(read conf=${"%.2f".format(reading.confidence)})")
                val scoreNow = Solver.boardScore(planBoard, reading.targetColors.toSet())
                if (scoreNow > bestScore + 1.0) { bestScore = scoreNow; movesSinceBest = 0 }
                else if (movesMade > 0) movesSinceBest++
                if (movesSinceBest > 30) {
                    sendFrameForce("stuck-no-progress")
                    stop("stuck: no progress in $movesSinceBest moves (best score " +
                        "${"%.0f".format(bestScore)}) — frame sent to relay")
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

                val override = overrideMove
                val plan: List<Move>? = if (override != null) {
                    overrideMove = null
                    val (f, t) = override
                    if (f !in board.bottles.indices || t !in board.bottles.indices ||
                        !reading.bottles[f].tappable || !reading.bottles[t].tappable ||
                        board.bottles[f].isEmpty || board.bottles[t].locked ||
                        board.bottles[f].isComplete || board.bottles[t].isComplete
                    ) {
                        AgentBus.log("Tap-pair override $f->$t invalid on current board — ignoring")
                        continue
                    }
                    val amount = if (board.bottles[f].topGroup <= board.bottles[t].free) board.bottles[f].topGroup else 0
                    if (amount <= 0) {
                        AgentBus.log("Tap-pair override $f->$t: nothing pourable — ignoring")
                        continue
                    }
                    listOf(Move(f, t, amount, board.bottles[f].top ?: -1))
                } else if (!planBoard.hasUnknown && planBoard.bottles.none { it.locked }) {
                    // Fully known board: exact solver first. If it cannot
                    // prove a solution (misread / cap), fall back to the
                    // partial planner instead of doing nothing — acting
                    // and re-reading resolves uncertainty.
                    when (val r = Solver.solve(planBoard)) {
                        is SolveResult.Solved -> {
                            AgentBus.log("Solution: ${r.moves.size} moves (${r.expansions} expansions, ${r.millis}ms)")
                            r.moves
                        }
                        else -> {
                            AgentBus.log("Full solve unavailable ($r) — partial planner instead")
                            partialPlan(planBoard, reading)
                        }
                    }
                } else {
                    // Uncertainty (covered sacks / hidden layers): v0.3
                    // partial planner. One progress move, re-read, replan.
                    // Never demands proof of full solvability.
                    partialPlan(planBoard, reading)
                }
                if (plan == null) {
                    // Stuck recovery: fresh-frame re-read once per state
                    // (tag misread can block the only legal move).
                    if (tryStuckRecovery(board, reading)) continue
                    sendFrameForce("stuck-no-progress-move")
                    stop("stuck: no legal progress move — frame sent to relay")
                    return
                }
                if (plan.isEmpty()) { stop("empty plan"); return }
                history.add(board.canonical())
                val move = plan.first()
                // Expected identity from the PLANNING board (v0.10):
                // a low-confidence locked source is unlocked there
                // with sampled layers, matching its revealed form in
                // fresh reads (tappable via low lock confidence).
                val expectedSrc = planBoard.bottles[move.from]
                val expectedDst = planBoard.bottles[move.to]
                // Corked-bottle guard (v0.11): a completed bottle is
                // never tapped as source or destination, whatever the
                // tag read says. Planner legalMoves already excludes
                // them; this is belt-and-braces before any tap.
                if (expectedSrc.isComplete || expectedDst.isComplete) {
                    AgentBus.log("Plan $move touches a completed/corked bottle — replanning, no tap")
                    continue
                }
                val expectedAfter = Solver.apply(planBoard, move)
                AgentBus.log("Move ${describeMoves(listOf(move))}: " +
                    "${Palette.name(move.color)} x${move.amount}")

                // Attempt the pour; retry if board unchanged (tap didn't
                // register / stale frame), escalating waits each attempt.
                var outcome: String? = null // verified | unlock | divergence | identity
                var attempt = 0
                while (attempt < 3 && outcome == null && !stopRequested) {
                    attempt++
                    val interTap = LiveCalibration.interTapMs + (attempt - 1) * 350L
                    sleep(250)
                    val fresh = captureAndReadSingle() ?: run { stop("board unreadable before tap"); return }
                    if (fresh.screen == ScreenKind.POPUP_NO_MOVES) {
                        stopNoMoves("before tap attempt $attempt"); return
                    }
                    if (fresh.screen != ScreenKind.BOARD || fresh.board == null) {
                        AgentBus.log("Screen changed before tap (${fresh.screen}: ${fresh.note}) — replanning")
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
                        outcome = "identity"
                        break
                    }
                    if (srcObj.bottle?.isComplete == true ||
                        dstObj.bottle?.isComplete == true) {
                        AgentBus.log("Fresh read: $move source/destination is " +
                            "completed/corked — replanning, no tap")
                        outcome = "identity"
                        break
                    }
                    identityFailStreak = 0
                    if (attempt > 1) {
                        // Retry after no-change: a stale selection may be
                        // active (source lifted). Tap source once to
                        // deselect, settle, then fresh pair below.
                        AgentBus.log("Retry attempt $attempt: tapping source to clear any stale selection")
                        tapAndWait(srcObj.centerX, srcObj.centerY)
                        sleep(700)
                    }
                    AgentBus.log("Tap attempt $attempt/3: source ${move.from} " +
                        "at (${srcObj.centerX.toInt()},${srcObj.centerY.toInt()}), inter-tap ${interTap}ms")
                    if (!tapAndWait(srcObj.centerX, srcObj.centerY)) {
                        stop("tap refused (game not foreground?)"); return
                    }
                    sleep(interTap)
                    // Selection check: re-read after source tap. Popup
                    // here means game already declared no moves — stop
                    // before tapping destination over it. (Lifted-bottle
                    // highlight is not reliably detectable; contents
                    // identity of destination is re-verified instead.)
                    val fresh2 = captureAndReadSingle()
                    if (fresh2?.screen == ScreenKind.POPUP_NO_MOVES) {
                        stopNoMoves("after source tap attempt $attempt"); return
                    }
                    val dst2 = fresh2?.let {
                        BoardMatching.findByContents(it, expectedDst, dstObj)
                    } ?: dstObj
                    AgentBus.log("Tap attempt $attempt/3: destination ${move.to} " +
                        "at (${dst2.centerX.toInt()},${dst2.centerY.toInt()})")
                    val seqBeforeDstTap = AgentBus.frameSource()?.frameSeq ?: 0
                    if (!tapAndWait(dst2.centerX, dst2.centerY)) {
                        stop("tap refused (game not foreground?)"); return
                    }
                    sleep(1400) // pour animation
                    val freshFrame = AgentBus.frameSource()?.waitForNewFrame(seqBeforeDstTap, 2500) ?: false
                    if (!freshFrame) AgentBus.log(
                        "Warning: no new capture frame after pour (static screen?) — verifying on latest")

                    var after = captureAndReadConsensus()
                    var afterHeal = 0
                    while (after == null && afterHeal < 2 && !stopRequested) {
                        afterHeal++
                        AgentBus.log("No board read after $move — settle + consensus re-read $afterHeal/2")
                        sleep(900)
                        after = captureAndReadConsensus()
                    }
                    if (after == null) {
                        stop("board unreadable after $move after consensus re-reads — stopping."); return
                    }
                    if (after.screen == ScreenKind.POPUP_NO_MOVES) {
                        stopNoMoves("after pour attempt $attempt"); return
                    }
                    if (after.screen == ScreenKind.HOME) {
                        AgentBus.log("Back on home screen after $move (level complete or exit) — stopping")
                        return
                    }
                    if (after.screen != ScreenKind.BOARD || after.board == null) {
                        // v0.9: unknown post-pour screen -> replan from
                        // fresh consensus read (main loop self-heals),
                        // not a stop. Popup/home handled above.
                        AgentBus.log("Unknown screen after $move (${after.note}) — replanning")
                        outcome = "identity"
                        break
                    }
                    // Divergence policy inversion (v0.9): mismatch is
                    // information, not a stop. assessAfterPour decides
                    // verified / refinement-accepted / retry-no-change /
                    // stop-unreadable. Popup handled above; repeated
                    // identical stuck state is the loop guard's job.
                    val (decision, reason) = BoardMatching.assessAfterPour(
                        planBoard, expectedAfter, after.board, move,
                        reading.obstacles.count { it.kind == ObjectKind.RACK },
                        after.obstacles.count { it.kind == ObjectKind.RACK })
                    when (decision) {
                        BoardMatching.AfterPour.VERIFIED,
                        BoardMatching.AfterPour.REFINEMENT -> {
                            movesMade++
                            AgentBus.log(
                                if (decision == BoardMatching.AfterPour.VERIFIED)
                                    "Verified $move (move $movesMade, attempt $attempt): $reason"
                                else "Refinement accepted after $move " +
                                    "(move $movesMade, attempt $attempt): $reason\n" +
                                    "Expected:\n${Palette.describeBoard(expectedAfter)}\n" +
                                    "Read (new truth):\n${Palette.describeBoard(after.board)}")
                            sendStateEvent(after)
                            if (after.board.isGoal()) {
                                AgentBus.log("Level solved \uD83C\uDF89 ($movesMade moves)")
                                RelayClient.event("level_complete", "level solved in $movesMade moves")
                                return
                            }
                            outcome = "verified"
                        }
                        BoardMatching.AfterPour.RETRY_NO_CHANGE -> {
                            AgentBus.log("No change after $move (attempt $attempt/3): $reason — " +
                                "tap may not have registered; retrying with longer waits")
                            if (attempt >= 3) {
                                sendFrameForce("no-change-after-3-attempts")
                                stop("stuck: pour had no effect after 3 attempts (repeated identical state) — frame sent to relay")
                                return
                            }
                            sleep(600)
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
            if (!stopRequested) {
                sendFrameForce("stuck-move-cap")
                stop("move cap 200 reached — stuck guard; frame sent to relay")
            }
        } catch (e: Exception) {
            AgentBus.log("Executor error: ${e.message}")
            RelayClient.event("agent_stuck", "executor error: ${e.message}")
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
        sleep(900)
        return true
    }

    /** v0.3 uncertainty-aware partial plan: log chosen move, heuristic
     *  scores and top alternatives with reasons; return single move. */
    private fun partialPlan(board: Board, reading: BoardReading): List<Move>? {
        val pp = Solver.planProgress(board, reading.targetColors.toSet(), history)
            ?: return null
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
        if (changed) sendFrameForce("state-change")
        else maybePeriodicFrame()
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

    /** Multi-frame consensus read (v0.9): 2 frames, third only if the
     *  first two disagree (screen or canonical board). Per-layer
     *  majority + confidence via BoardConsensus; single-frame outliers
     *  don't stop execution. Used for the main-loop board and
     *  post-pour verification; before-tap identity reads stay single
     *  (contents-tolerant, replan on mismatch). */
    private fun captureAndReadConsensus(): BoardReading? {
        val first = captureAndReadSingle() ?: return null
        sleep(350)
        val second = captureAndReadSingle() ?: return first
        fun key(r: BoardReading) = r.screen to r.board?.canonical()
        if (key(first) == key(second)) return BoardConsensus.merge(listOf(first, second))
        sleep(350)
        val third = captureAndReadSingle()
            ?: return BoardConsensus.merge(listOf(first, second))
        val merged = BoardConsensus.merge(listOf(first, second, third))
        AgentBus.log("Consensus read: frames disagreed, merged 3 " +
            "(screen=${merged.screen} conf=${"%.2f".format(merged.confidence)})")
        return merged
    }

    private fun captureAndReadSingle(): BoardReading? {
        // Accessibility screenshots are taken only while the game is
        // foreground (never other apps). After Start, give Sonam time to
        // switch to Magic Sort instead of dying on the agent's own UI.
        if (AgentBus.accessibility != null && AgentBus.capture == null) {
            var waited = 0L
            while (!stopRequested && AgentBus.accessibility?.gameInForeground() != true &&
                waited < 20000) {
                if (waited == 0L) AgentBus.log("Waiting for Magic Sort foreground…")
                sleep(500); waited += 500
            }
        }
        val capture = AgentBus.frameSource() ?: run {
            AgentBus.log("No frame source: " +
                (AgentBus.captureFailureReason ?: "accessibility service not connected"))
            return null }
        val reader = BitmapBoardReader(BoardReader(LiveCalibration.snapshot()))
        var lastReading: BoardReading? = null
        // Animation guard (v0.4): unlock/pour animations transiently
        // misread (live: bottles=6 covered=1 racks=3 mid-unlock). If the
        // bottle count jumps vs the last settled read, wait and re-read
        // until two consecutive reads agree on bottle+covered counts
        // (max 3 reads) before planning on it.
        repeat(6) { attempt ->
            val frame = capture.grabFrame()
            if (frame != null) {
                val reading = reader.read(frame)
                saveDebug(frame, reading, reader)
                if (reading.screen == ScreenKind.BOARD) {
                    val count = reading.bottles.size
                    val covered = reading.bottles.count {
                        it.kind == ObjectKind.COVERED_BOTTLE }
                    val prev = lastReading
                    val prevCoveredCount = prev?.bottles?.count {
                        it.kind == ObjectKind.COVERED_BOTTLE } ?: -1
                    val abrupt = lastBottleCount > 0 && count != lastBottleCount
                    val agreesWithPrev = prev != null && prev.bottles.size == count &&
                        prevCoveredCount == covered
                    if (!abrupt || agreesWithPrev || attempt == 5) {
                        if (abrupt && !agreesWithPrev)
                            AgentBus.log("Bottle count $lastBottleCount -> $count persisted " +
                                "after settle reads; accepting")
                        lastBottleCount = count
                        return reading
                    }
                    AgentBus.log("Bottle count jumped $lastBottleCount -> $count " +
                        "(animation?) — settling and re-reading")
                    lastReading = reading
                    sleep(900)
                } else if (reading.screen == ScreenKind.HOME ||
                    reading.screen == ScreenKind.POPUP_NO_MOVES) {
                    return reading
                } else {
                    lastReading = reading
                    if (attempt < 2) sleep(700) else return lastReading
                }
            } else if (attempt < 2) sleep(700)
        }
        val lr = lastReading
        return if (lr != null && lr.screen != ScreenKind.UNKNOWN_SCREEN) lr else null
    }

    private fun saveDebug(frame: Bitmap, reading: BoardReading, reader: BitmapBoardReader) {
        try {
            val dir = File(context.getExternalFilesDir(null), "debug").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            FileOutputStream(File(dir, "frame-$stamp.png")).use {
                reader.debugOverlay(frame, reading).compress(Bitmap.CompressFormat.PNG, 100, it)
            }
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
        } catch (e: Exception) {
            AgentBus.log("Debug save failed: ${e.message}")
        }
    }

    private fun tapAndWait(x: Float, y: Float): Boolean {
        val svc = AgentBus.accessibility ?: run { AgentBus.log("No accessibility service"); return false }
        val latch = CountDownLatch(1)
        var result = false
        svc.tap(x, y) { ok -> result = ok; latch.countDown() }
        latch.await(3, TimeUnit.SECONDS)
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
