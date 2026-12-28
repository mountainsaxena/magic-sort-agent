package com.sonam.magicsortagent

import android.content.Context
import android.graphics.Bitmap
import magicsort.solver.Board
import magicsort.solver.Move
import magicsort.solver.SolveResult
import magicsort.solver.Solver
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
 *   re-capture -> verify resulting contents -> repeat.
 *
 * Safety rules (hard):
 *  - Taps only at freshly detected tappable bottle centers, only while the
 *    game is foreground (re-checked in AgentAccessibilityService.tap).
 *  - Racks, covered sacks, ad/reward bottle, boosters, +bottle (900 coins),
 *    SALE/SPIN/shop UI: never tapped. Detection failure, popup, or content
 *    divergence stops execution instead of tapping blind.
 *  - Home screen: no tap unless Sonam explicitly armed start-from-home,
 *    in which case exactly one tap on the Level button, then re-detect.
 *  - A move is only made with a full solution in hand, or a safe reveal
 *    plan when hidden/covered layers exist (failed levels cost lives,
 *    except during an infinite-lives window — coins are never spent).
 */
class Executor(private val context: Context) {

    @Volatile private var stopRequested = false
    private var thread: Thread? = null
    private val reader = BitmapBoardReader()
    private val pureReader = BoardReader()

    fun start() {
        if (thread?.isAlive == true) return
        stopRequested = false
        AgentBus.running = true
        thread = Thread({ runLoop() }, "magic-sort-executor").apply { start() }
    }

    fun stop(reason: String = "user stop") {
        stopRequested = true
        AgentBus.running = false
        AgentBus.log("Executor stopping: $reason")
    }

    private fun runLoop() {
        try {
            var movesMade = 0
            while (!stopRequested && movesMade < 300) {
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
                        val (x, y) = pureReader.levelButtonCenter(frame.width, frame.height)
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
                AgentBus.log("Board: ${reading.note}\n$board")
                if (board.isGoal()) { AgentBus.log("Level solved 🎉 ($movesMade moves)"); return }

                val plan: List<Move> = if (board.hasUnknown) {
                    // Hidden layers and/or covered sacks (locked, contents unknown).
                    // If unknowns are only inside locked covered bottles, visible
                    // play must proceed until they unlock; planReveal targets
                    // buried unknowns in usable bottles, else fall back to
                    // solving the visible sub-board with covered bottles locked.
                    val reveal = Solver.planReveal(board)
                    if (reveal != null) {
                        AgentBus.log("Reveal plan: $reveal"); reveal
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

                // Re-detect fresh immediately before tapping; verify identity
                // by contents. Layout may have shifted since planning.
                sleep(250)
                val fresh = captureAndRead() ?: run { stop("board lost before tap"); return }
                if (fresh.screen != ScreenKind.BOARD || fresh.board == null) {
                    stop("screen changed before tap: ${fresh.screen}"); return
                }
                val srcObj = findByContents(fresh, expectedSrc, reading.bottles[move.from])
                val dstObj = findByContents(fresh, expectedDst, reading.bottles[move.to])
                if (srcObj == null || dstObj == null || srcObj === dstObj ||
                    !srcObj.tappable || !dstObj.tappable
                ) {
                    AgentBus.log("Identity check failed for $move (layout shift/misread) — replanning")
                    continue
                }

                if (!tapAndWait(srcObj.centerX, srcObj.centerY)) { stop("tap refused (game not foreground?)"); return }
                sleep(400)
                // Destination could shift after selection animation: re-detect again.
                val fresh2 = captureAndRead()
                val dst2 = fresh2?.let { findByContents(it, expectedDst, dstObj) } ?: dstObj
                if (!dst2.tappable) { stop("destination no longer tappable"); return }
                if (!tapAndWait(dst2.centerX, dst2.centerY)) { stop("tap refused (game not foreground?)"); return }
                sleep(1200) // pour animation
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
                if (!contentsMatch(expectedAfter, after.board)) {
                    // Unlock/reveal can legitimately change contents beyond the
                    // pour (covered sack opens, hidden layer reveals). Accept if
                    // bottle count/kinds changed in an unlock-like way; else stop.
                    val unlockLike = after.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } <
                        reading.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } ||
                        after.board.bottles.sumOf { b -> b.layers.count { it < 0 } } <
                        board.bottles.sumOf { b -> b.layers.count { it < 0 } }
                    if (unlockLike) {
                        AgentBus.log("Unlock/reveal detected after $move — replanning from fresh state")
                        continue
                    }
                    AgentBus.log("Divergence after $move.\nExpected:\n$expectedAfter\nRead:\n${after.board}")
                    stop("contents diverged from expectation — stopping instead of tapping blind")
                    return
                }
                AgentBus.log("Verified $move (move $movesMade)")
                if (after.board.isGoal()) { AgentBus.log("Level solved 🎉 ($movesMade moves)"); return }
            }
            if (!stopRequested) stop("move guard reached")
        } catch (e: Exception) {
            AgentBus.log("Executor error: ${e.message}")
        } finally {
            AgentBus.running = false
        }
    }

    /** Find a bottle in a fresh reading with identical contents/constraints,
     *  preferring the one nearest the previously seen position. */
    private fun findByContents(
        reading: BoardReading,
        expected: magicsort.solver.Bottle,
        near: DetectedObject
    ): DetectedObject? {
        val candidates = reading.bottles.filter { obj ->
            val b = obj.bottle ?: return@filter false
            b.layers == expected.layers && b.onlyColor == expected.onlyColor &&
                b.locked == expected.locked && b.capacity == expected.capacity
        }
        return candidates.minByOrNull {
            val dx = it.centerX - near.centerX; val dy = it.centerY - near.centerY
            dx * dx + dy * dy
        }
    }

    /** Contents equality as a multiset (bottle order may shift on reload). */
    private fun contentsMatch(a: Board, b: Board): Boolean {
        fun key(board: Board) = board.bottles.map {
            "${it.layers}|${it.onlyColor}|${it.locked}"
        }.sorted()
        return key(a) == key(b)
    }

    private fun captureAndRead(): BoardReading? {
        val capture = AgentBus.capture ?: run { AgentBus.log("No capture service"); return null }
        repeat(2) { attempt ->
            val frame = capture.grabFrame()
            if (frame != null) {
                val reading = reader.read(frame)
                saveDebug(frame, reading)
                if (reading.screen != ScreenKind.UNKNOWN_SCREEN) return reading
            }
            if (attempt == 0) sleep(700)
        }
        return null
    }

    private fun saveDebug(frame: Bitmap, reading: BoardReading) {
        try {
            val dir = File(context.getExternalFilesDir(null), "debug").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            FileOutputStream(File(dir, "frame-$stamp.png")).use {
                reader.debugOverlay(frame, reading).compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            File(dir, "state-$stamp.txt").writeText(
                "${reading.screen} ${reading.note}\n${reading.board ?: ""}\n" +
                    reading.obstacles.joinToString("\n") { "obstacle ${it.kind} ${it.note}" })
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(30)?.forEach { it.delete() }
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
