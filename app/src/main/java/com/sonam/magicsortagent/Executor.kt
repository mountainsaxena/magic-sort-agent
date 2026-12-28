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

    val isRunning get() = thread?.isAlive == true && !stopRequested

    fun start() {
        if (thread?.isAlive == true) return
        stopRequested = false
        paused = false
        RelayClient.localStopLatch = false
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
            reason.contains("unsolvable") || reason.contains("no safe")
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

    // ---------- main loop ----------

    private fun runLoop() {
        try {
            var movesMade = 0
            while (!stopRequested && movesMade < 300) {
                while (paused && !stopRequested) sleep(300)
                if (stopRequested) break
                val reading = captureAndRead() ?: run {
                    stop("screen not recognized — popup/ad/calibration? Debug dump saved."); return
                }
                when (reading.screen) {
                    ScreenKind.HOME -> {
                        if (!AgentBus.armedStartFromHome) {
                            stop("on home screen, not in a level — not tapping (arm start-from-home to allow Level tap)")
                            return
                        }
                        val frame = AgentBus.capture?.grabFrame()
                        if (frame == null) { stop("no frame for home tap"); return }
                        val (x, y) = BoardReader(LiveCalibration.snapshot())
                            .levelButtonCenter(frame.width, frame.height)
                        AgentBus.log("Armed: tapping Level button once")
                        if (!tapAndWait(x, y)) { stop("Level tap refused"); return }
                        AgentBus.armedStartFromHome = false // one tap only, re-arm required
                        sleep(2500)
                        continue
                    }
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

                val override = overrideMove
                val plan: List<Move> = if (override != null) {
                    overrideMove = null
                    val (f, t) = override
                    if (f !in board.bottles.indices || t !in board.bottles.indices ||
                        !reading.bottles[f].tappable || !reading.bottles[t].tappable ||
                        board.bottles[f].isEmpty || board.bottles[t].locked
                    ) {
                        AgentBus.log("Tap-pair override $f->$t invalid on current board — ignoring")
                        continue
                    }
                    val amount = minOf(board.bottles[f].topGroup, board.bottles[t].free)
                    if (amount <= 0) {
                        AgentBus.log("Tap-pair override $f->$t: nothing pourable — ignoring")
                        continue
                    }
                    listOf(Move(f, t, amount, board.bottles[f].top ?: -1))
                } else if (board.hasUnknown) {
                    val reveal = Solver.planReveal(board)
                    if (reveal != null) {
                        AgentBus.log("Reveal plan: ${describeMoves(reveal)}"); reveal
                    } else {
                        val visible = Board(board.bottles.map {
                            if (it.locked) it.copy(layers = emptyList()) else it
                        })
                        when (val r = Solver.solve(visible)) {
                            is SolveResult.Solved -> {
                                if (r.moves.isEmpty()) {
                                    stop("visible board done but covered bottles remain locked — unlock mechanic not yet modeled")
                                    return
                                }
                                AgentBus.log("Visible-board plan (covered locked): ${r.moves.size} moves")
                                r.moves
                            }
                            else -> {
                                stop("no safe reveal/unlock plan as read ($r) — not wasting a life")
                                return
                            }
                        }
                    }
                } else {
                    when (val r = Solver.solve(board)) {
                        is SolveResult.Solved -> {
                            AgentBus.log("Solution: ${r.moves.size} moves (${r.expansions} expansions, ${r.millis}ms)")
                            r.moves
                        }
                        is SolveResult.NoSolution -> { stop("board unsolvable as read — likely misread; not wasting a life"); return }
                        is SolveResult.CapExceeded -> { stop("solver cap exceeded — not starting moves I can't finish"); return }
                        SolveResult.NeedsReveal -> { stop("unexpected NeedsReveal"); return }
                    }
                }
                if (plan.isEmpty()) { stop("empty plan"); return }
                val move = plan.first()
                val expectedSrc = board.bottles[move.from]
                val expectedDst = board.bottles[move.to]
                val expectedAfter = Solver.apply(board, move)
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
                    val fresh = captureAndRead() ?: run { stop("board lost before tap"); return }
                    if (fresh.screen != ScreenKind.BOARD || fresh.board == null) {
                        stop("screen changed before tap: ${fresh.screen}"); return
                    }
                    val srcObj = BoardMatching.findByContents(fresh, expectedSrc, reading.bottles[move.from])
                    val dstObj = BoardMatching.findByContents(fresh, expectedDst, reading.bottles[move.to])
                    if (srcObj == null || dstObj == null || srcObj === dstObj) {
                        identityFailStreak++
                        AgentBus.log("Identity check failed for $move (attempt $attempt, " +
                            "streak $identityFailStreak) — ${if (identityFailStreak >= 3) "stopping" else "replanning"}")
                        if (identityFailStreak >= 3) {
                            stop("identity check failed 3x — misread/layout; debug dump saved")
                            return
                        }
                        outcome = "identity"
                        break
                    }
                    identityFailStreak = 0
                    if (!tapAndWait(srcObj.centerX, srcObj.centerY)) {
                        stop("tap refused (game not foreground?)"); return
                    }
                    sleep(interTap)
                    // Destination could shift after selection animation.
                    val fresh2 = captureAndRead()
                    val dst2 = fresh2?.let {
                        BoardMatching.findByContents(it, expectedDst, dstObj)
                    } ?: dstObj
                    val seqBeforeDstTap = AgentBus.capture?.frameSeq ?: 0
                    if (!tapAndWait(dst2.centerX, dst2.centerY)) {
                        stop("tap refused (game not foreground?)"); return
                    }
                    sleep(1400) // pour animation
                    val freshFrame = AgentBus.capture?.waitForNewFrame(seqBeforeDstTap, 2500) ?: false
                    if (!freshFrame) AgentBus.log(
                        "Warning: no new capture frame after pour (static screen?) — verifying on latest")
                    movesMade++

                    val after = captureAndRead() ?: run {
                        stop("board lost after $move — popup/ad/level-complete? Stopping."); return
                    }
                    if (after.screen == ScreenKind.HOME) {
                        AgentBus.log("Back on home screen after $move (level complete or exit) — stopping")
                        return
                    }
                    if (after.screen != ScreenKind.BOARD || after.board == null) {
                        stop("unknown screen after $move: ${after.note}"); return
                    }
                    when {
                        BoardMatching.boardsMatchRefined(expectedAfter, after.board) -> {
                            AgentBus.log("Verified $move (move $movesMade, attempt $attempt)")
                            sendStateEvent(after)
                            if (after.board.isGoal()) {
                                AgentBus.log("Level solved 🎉 ($movesMade moves)")
                                RelayClient.event("level_complete", "level solved in $movesMade moves")
                                return
                            }
                            outcome = "verified"
                        }
                        BoardMatching.boardsMatchRefined(board, after.board) -> {
                            // Exactly the pre-pour board: tap pair didn't
                            // register (or frame stale). Retry, don't die.
                            AgentBus.log("No change after $move (attempt $attempt/3) — " +
                                "tap may not have registered; retrying with longer waits")
                            if (attempt >= 3) {
                                sendFrameForce("no-change-after-3-attempts")
                                stop("pour had no effect after 3 attempts — tap timing/coords? Debug dump saved")
                                return
                            }
                            sleep(600)
                        }
                        else -> {
                            val unlockLike = after.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } <
                                reading.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } ||
                                after.board.bottles.sumOf { b -> b.layers.count { it < 0 } } <
                                board.bottles.sumOf { b -> b.layers.count { it < 0 } }
                            if (unlockLike) {
                                AgentBus.log("Unlock/reveal detected after $move — replanning from fresh state")
                                outcome = "unlock"
                            } else {
                                AgentBus.log("Divergence after $move.\nExpected:\n" +
                                    "${Palette.describeBoard(expectedAfter)}\nRead:\n" +
                                    Palette.describeBoard(after.board))
                                sendStateEvent(after)
                                sendFrameForce("divergence")
                                stop("contents diverged from expectation — stopping instead of tapping blind")
                                return
                            }
                        }
                    }
                }
                // outcome verified/unlock/identity -> loop replans from fresh read
            }
            if (!stopRequested) stop("move guard reached")
        } catch (e: Exception) {
            AgentBus.log("Executor error: ${e.message}")
            RelayClient.event("agent_stuck", "executor error: ${e.message}")
        } finally {
            AgentBus.running = false
        }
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
            .put("obstacles", JSONArray(reading.obstacles.map { it.kind.name })))
        if (changed) sendFrameForce("state-change")
        else maybePeriodicFrame()
    }

    private fun gameForeground(): Boolean =
        AgentBus.accessibility?.gameInForeground() == true

    private fun sendFrameForce(reason: String) {
        if (!AgentBus.running || !gameForeground()) return
        AgentBus.capture?.grabFrame()?.let { RelayClient.sendFrame(it, reason, force = true) }
    }

    private fun maybePeriodicFrame() {
        if (!AgentBus.running || !gameForeground()) return
        AgentBus.capture?.grabFrame()?.let { RelayClient.sendFrame(it, "periodic", force = false) }
    }

    // ---------- capture / debug ----------

    private fun captureAndRead(): BoardReading? {
        val capture = AgentBus.capture ?: run { AgentBus.log("No capture service"); return null }
        val reader = BitmapBoardReader(BoardReader(LiveCalibration.snapshot()))
        repeat(2) { attempt ->
            val frame = capture.grabFrame()
            if (frame != null) {
                val reading = reader.read(frame)
                saveDebug(frame, reading, reader)
                if (reading.screen != ScreenKind.UNKNOWN_SCREEN) return reading
            }
            if (attempt == 0) sleep(700)
        }
        return null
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
            sb.append("frame ${frame.width}x${frame.height} seq=${AgentBus.capture?.frameSeq} " +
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
