package magicsort.solver

import kotlin.random.Random
import kotlin.system.exitProcess

var failures = 0
fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name  $detail") else { println("FAIL  $name  $detail"); failures++ }
}

fun boardOf(vararg bottles: List<Int>): Board = Board(bottles.map { Bottle(it) })

fun expectSolved(name: String, board: Board, maxMoves: Int = 200) {
    val t0 = System.currentTimeMillis()
    when (val r = Solver.solve(board)) {
        is SolveResult.Solved -> {
            val end = Solver.replay(board, r.moves)
            check(name, end.isGoal() && r.moves.size <= maxMoves,
                "moves=${r.moves.size} expansions=${r.expansions} solverMs=${r.millis} wallMs=${System.currentTimeMillis()-t0}")
            if (!end.isGoal()) println(end)
        }
        else -> check(name, false, "result=$r")
    }
}

/** Solvable-by-construction scramble: reverse pours from a solved board.
 *  A reverse move splits a top group (or moves it whole into an empty bottle)
 *  so the forward pour back is always legal. */
fun scramble(colors: Int, empties: Int, reverseMoves: Int, seed: Int): Board {
    val rnd = Random(seed)
    var bottles = (0 until colors).map { c -> Bottle(List(4) { c }) } +
        List(empties) { Bottle() }
    var done = 0; var guard = 0
    while (done < reverseMoves && guard++ < 100_000) {
        val srcIdx = bottles.indices.filter { bottles[it].topGroup > 0 }
        if (srcIdx.isEmpty()) break
        val i = srcIdx.random(rnd); val src = bottles[i]
        val color = src.top!!
        val dstIdx = bottles.indices.filter { j ->
            j != i && bottles[j].free > 0 && bottles[j].top != color
        }
        if (dstIdx.isEmpty()) continue
        val j = dstIdx.random(rnd); val dst = bottles[j]
        val maxAmt = minOf(src.topGroup, dst.free)
        // Whole-group move only into an empty bottle (reverse pour then legal);
        // otherwise split the group so src keeps the color on top.
        val amt = if (dst.isEmpty) rnd.nextInt(1, maxAmt + 1)
                  else if (maxAmt >= 2 && src.topGroup >= 2) rnd.nextInt(1, minOf(maxAmt, src.topGroup - 1) + 1)
                  else continue
        val bs = bottles.toMutableList()
        bs[i] = src.copy(layers = src.layers.dropLast(amt))
        bs[j] = dst.copy(layers = dst.layers + List(amt) { color })
        bottles = bs; done++
    }
    return Board(bottles.shuffled(rnd))
}

fun liftArtifact57Tests() {
    // v0.57 (relay 39968-40019, Dec 29, Level 254): bottom-row
    // source7 [blue,red,orange,orange] tapped under the red
    // scroll rack — source vanished AND a phantom 9-layer
    // bottle [?,?,?,?,?,hue336x4] appeared at index5, shifting
    // indices. Two multiset changes, so v0.51 missed it and
    // real<->phantom oscillation hit state-loop x4.
    // Ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6
    // green7 light-blue8 magenta11 forest17 hue162 hue336.
    val planned57 = Board(listOf(
        Bottle(listOf(2, 5, 5)), Bottle(listOf(11, 11, 11)),
        Bottle(), Bottle(listOf(1, 17, 5, 4)),
        Bottle(listOf(7, 7, 7, 7)),
        Bottle(listOf(UNKNOWN, 162, UNKNOWN, 4)),
        Bottle(listOf(UNKNOWN, 6, UNKNOWN, 6)),
        Bottle(listOf(4, 3, 2, 2)), Bottle(listOf(0, 0, 0)),
        Bottle(listOf(3, 3, 3)), Bottle(listOf(0, 4, 8, 8))))
    val phantom57 = Board(listOf(
        planned57.bottles[0], planned57.bottles[1],
        planned57.bottles[2], planned57.bottles[3],
        planned57.bottles[4],
        Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN,
            UNKNOWN, 336, 336, 336, 336), capacity = 9),
        planned57.bottles[5], planned57.bottles[6],
        planned57.bottles[8], planned57.bottles[9],
        planned57.bottles[10]))
    check("v0.57 source vanished + tall phantom is artifact",
        Solver.isLiftReadArtifact(planned57, phantom57,
            planned57.bottles[7]))
    // Symmetric: phantom became the planned board, next tap
    // (source bottle3, a real bottle) reads the real board.
    check("v0.57 phantom planned vs real frame is artifact",
        Solver.isLiftReadArtifact(phantom57, planned57,
            phantom57.bottles[3]))
    // Control: source IS the phantom bottle — never proceed
    // to a destination tap off a phantom source.
    check("v0.57 phantom as source is not artifact",
        !Solver.isLiftReadArtifact(phantom57, planned57,
            phantom57.bottles[5]))
    // Control: real manual pour 7->2 orangex2 changes two
    // bottles, no tall phantom.
    val poured57 = Board(planned57.bottles.mapIndexed { i, b ->
        when (i) { 7 -> Bottle(listOf(4, 3))
            2 -> Bottle(listOf(2, 2)); else -> b } })
    check("v0.57 real pour is not artifact",
        !Solver.isLiftReadArtifact(planned57, poured57,
            planned57.bottles[7]))
    // Control: source replaced by a normal-height bottle
    // (rack reveal / manual swap) is not artifact.
    val swapped57 = Board(planned57.bottles.mapIndexed { i, b ->
        if (i == 7) Bottle(listOf(6, 6)) else b })
    check("v0.57 source swapped for normal bottle not artifact",
        !Solver.isLiftReadArtifact(planned57, swapped57,
            planned57.bottles[7]))
    // Control: tall phantom PLUS another bottle changed
    // (manual move during lift) must still abort.
    val phantomPlus57 = Board(phantom57.bottles.mapIndexed { i, b ->
        if (i == 8) Bottle(listOf(0, 0)) else b })
    check("v0.57 phantom plus other change is not artifact",
        !Solver.isLiftReadArtifact(planned57, phantomPlus57,
            planned57.bottles[7]))
}

fun liftArtifact67Tests() {
    // v0.67 (relay 51240-51315, Dec 31): bottle10
    // [slate,magenta,red,red] key@layer1(pink) intermittently
    // read [slate,pink,red,red] with no key — key glyph color
    // bled into the layer read. Every pour aborted as "board
    // changed (manual intervention?)", replans flipped back and
    // forth, state-loop x4 stopped a progressing board.
    // Ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6
    // green7 light-blue8 magenta11 slate16 forest17 hue162.
    val planned67 = Board(listOf(
        Bottle(listOf(1, 17, 17), keyLayer = 0, keyColor = 4),
        Bottle(), Bottle(listOf(16, 1, 3)), Bottle(listOf(7, 7)),
        Bottle(listOf(162, 162, 162, 162)),
        Bottle(listOf(2, 2, 2, 2)), Bottle(listOf(8, 8, 8, 8)),
        Bottle(listOf(5, 5, 5, 5), keyLayer = 3, keyColor = 6),
        Bottle(listOf(4, 4, 4, 4)), Bottle(listOf(0, 0, 0, 0)),
        Bottle(listOf(16, 11, 3, 3), keyLayer = 1, keyColor = 6),
        Bottle(listOf(6, 6, 6, 6)), Bottle(listOf(16, 1, 11, 11))))
    val flipped67 = Board(planned67.bottles.mapIndexed { i, b ->
        if (i == 10) Bottle(listOf(16, 6, 3, 3)) else b })
    check("v0.67 key-layer flip to key color is artifact",
        Solver.isLiftReadArtifact(planned67, flipped67,
            planned67.bottles[10]))
    check("v0.67 flipped planned vs keyed frame is artifact",
        Solver.isLiftReadArtifact(flipped67, planned67,
            flipped67.bottles[10]))
    // Relay 51252-51257: planned board carried the flip, source
    // bottle2 read with a phantom duplicate top AND bottle10
    // flipped back in the same lift frame.
    val combined67 = Board(planned67.bottles.mapIndexed { i, b ->
        if (i == 2) Bottle(listOf(16, 1, 3, 3)) else b })
    check("v0.67 key flip plus duplicate top is artifact",
        Solver.isLiftReadArtifact(flipped67, combined67,
            flipped67.bottles[2]))
    check("v0.67 identical keyed frame is not artifact",
        !Solver.isLiftReadArtifact(planned67, planned67,
            planned67.bottles[10]))
    // Control: recolor to a non-key color is not artifact.
    val recolor67 = Board(planned67.bottles.mapIndexed { i, b ->
        if (i == 10) Bottle(listOf(16, 7, 3, 3)) else b })
    check("v0.67 non-key recolor is not artifact",
        !Solver.isLiftReadArtifact(planned67, recolor67,
            planned67.bottles[10]))
    // Control: key flip PLUS a real manual pour 2->1 red.
    val flipPour67 = Board(flipped67.bottles.mapIndexed { i, b ->
        when (i) { 2 -> Bottle(listOf(16, 1))
            1 -> Bottle(listOf(3)); else -> b } })
    check("v0.67 key flip plus real pour is not artifact",
        !Solver.isLiftReadArtifact(planned67, flipPour67,
            planned67.bottles[2]))
}

fun pipelineTests() {
run {
    // v0.66 pipelined pours: eligibility is deterministic-only.
    // Board: 0:[1,2] 1:[3,2] 2:[4,5] 3:[6,5] 4:[] ...
    val b = boardOf(
        listOf(1, 2), listOf(3, 2), listOf(4, 5),
        listOf(6, 5), emptyList(), listOf(7, 7, 7, 7))
    check("v0.66 pipeline disjoint certain pours eligible",
        Solver.pipelineEligible(b, Move(0, 1, 1, 2), Move(2, 3, 1, 5)))
    check("v0.66 pipeline overlapping bottles rejected",
        !Solver.pipelineEligible(b, Move(0, 1, 1, 2), Move(1, 0, 2, 2)))
    check("v0.66 pipeline racks rejected",
        !Solver.pipelineEligible(b, Move(0, 1, 1, 2),
            Move(2, 3, 1, 5), racks = 1))
    check("v0.66 pipeline empty destination rejected (lift-check)",
        !Solver.pipelineEligible(b, Move(0, 4, 1, 2), Move(2, 3, 1, 5)))
    // Reveal: source remainder hides a "?" layer.
    val reveal = boardOf(
        listOf(UNKNOWN, 2), listOf(3, 2), listOf(4, 5),
        listOf(6, 5), emptyList())
    check("v0.66 pipeline reveal rejected",
        !Solver.pipelineEligible(reveal, Move(0, 1, 1, 2),
            Move(2, 3, 1, 5)))
    // Completion: destination completes -> unlock/transition.
    val completing = boardOf(
        listOf(1, 2, 2), listOf(2, 2), listOf(4, 5),
        listOf(6, 5), emptyList())
    check("v0.66 pipeline completing pour rejected",
        !Solver.pipelineEligible(completing, Move(0, 1, 2, 2),
            Move(2, 3, 1, 5)))
    // Key in source.
    val key = Board(listOf(
        Bottle(listOf(1, 2), keyLayer = 0), Bottle(listOf(3, 2)),
        Bottle(listOf(4, 5)), Bottle(listOf(6, 5)), Bottle()))
    check("v0.66 pipeline key bottle rejected",
        !Solver.pipelineEligible(key, Move(0, 1, 1, 2),
            Move(2, 3, 1, 5)))
    // Frozen cluster present.
    val ice = Board(listOf(
        Bottle(listOf(1, 2)), Bottle(listOf(3, 2)),
        Bottle(listOf(4, 5)), Bottle(listOf(6, 5)),
        Bottle(listOf(7, 7), frozen = true)))
    check("v0.66 pipeline frozen cluster rejected",
        !Solver.pipelineEligible(ice, Move(0, 1, 1, 2),
            Move(2, 3, 1, 5)))
    // Illegal second move (wrong amount).
    check("v0.66 pipeline illegal m2 rejected",
        !Solver.pipelineEligible(b, Move(0, 1, 1, 2), Move(2, 3, 2, 5)))
}

}

fun main() {
    // 1. Trivial
    expectSolved("trivial 3 bottles", boardOf(listOf(0,0,1,1), listOf(1,1,0,0), emptyList()))
    // 2. Classic 5-bottle
    expectSolved("classic 5 bottles", boardOf(
        listOf(0,1,2,1), listOf(2,0,1,2), listOf(1,2,0,0), emptyList(), emptyList()))
    // 3. Already solved
    expectSolved("already solved", boardOf(listOf(0,0,0,0), listOf(1,1,1,1), emptyList()))
    // 4. Medium scramble: 7 colors + 2 empty = 9 bottles
    expectSolved("scramble 9 bottles", scramble(7, 2, 40, seed = 42))
    // 5. Hard scramble: 10 colors + 2 empty = 12 bottles
    expectSolved("scramble 12 bottles", scramble(10, 2, 80, seed = 7))
    // 6. Harder: 12 colors + 2 empty = 14 bottles
    expectSolved("scramble 14 bottles", scramble(12, 2, 120, seed = 99))
    // 7. One empty bottle only (tighter)
    expectSolved("scramble 9 bottles 1 empty", scramble(8, 1, 50, seed = 1234))

    // 7b. Genuinely hard random boards (found by offline seed search):
    // 11 bottles / 9 colors and 13 bottles / 11 colors, 2 empties.
    expectSolved("hard random 11 bottles", boardOf(
        listOf(3,6,3,1), listOf(6,7,3,6), listOf(2,0,6,8), listOf(7,0,7,3),
        listOf(5,5,2,4), listOf(2,5,8,1), listOf(4,8,2,4), listOf(4,0,1,0),
        listOf(7,5,8,1), emptyList(), emptyList()))
    expectSolved("hard random 13 bottles", boardOf(
        listOf(4,7,10,2), listOf(2,3,1,0), listOf(9,3,6,5), listOf(3,5,8,1),
        listOf(9,8,6,8), listOf(10,9,9,7), listOf(4,6,5,1), listOf(2,10,6,0),
        listOf(3,0,4,8), listOf(7,1,4,0), listOf(7,10,2,5), emptyList(), emptyList()))

    // 8. Unsolvable: no empty bottle, nothing pourable
    run {
        val r = Solver.solve(boardOf(listOf(0,1,0,1), listOf(1,0,1,0)))
        check("unsolvable detected", r is SolveResult.NoSolution, "result=$r")
    }
    // 9. Cap respected on a hard board with a tiny cap
    run {
        val r = Solver.solve(scramble(12, 2, 120, seed = 99), maxExpansions = 5, maxMillis = 5_000)
        check("cap exceeded graceful", r is SolveResult.CapExceeded, "result=$r")
    }
    // 10. Tagged bottle: bottle 2 accepts only color 1
    run {
        val board = Board(listOf(
            Bottle(listOf(0,0,1,1)),
            Bottle(listOf(1,1,0,0)),
            Bottle(emptyList(), onlyColor = 1),
            Bottle(emptyList())
        ))
        val r = Solver.solve(board)
        val ok = r is SolveResult.Solved && Solver.replay(board, r.moves).let { end ->
            end.isGoal() && end.bottles[2].layers.all { it == 1 }
        }
        check("tagged bottle respected", ok, "result=$r")
    }
    // 11. Locked bottle is never used
    run {
        val board = Board(listOf(
            Bottle(listOf(0,0,1,1)),
            Bottle(listOf(1,1,0,0)),
            Bottle(emptyList(), locked = true),
            Bottle(emptyList())
        ))
        val r = Solver.solve(board)
        val ok = r is SolveResult.Solved && r.moves.none { it.from == 2 || it.to == 2 } &&
            Solver.replay(board, r.moves).isGoal()
        check("locked bottle untouched", ok, "result=$r")
    }
    // 12. Hidden layers: solve() refuses, planReveal reveals safely
    run {
        val board = boardOf(
            listOf(UNKNOWN, UNKNOWN, 0, 0),
            listOf(1, 1, 0, 0),
            listOf(UNKNOWN, 1, 1, 0),
            emptyList(), emptyList()
        )
        check("hidden board needs reveal", Solver.solve(board) is SolveResult.NeedsReveal)
        val plan = Solver.planReveal(board)
        val ok = plan != null && Solver.replay(board, plan).bottles.any { it.top == UNKNOWN }
        check("planReveal reveals a hidden layer", ok, "plan=$plan")
        if (plan != null) println("      reveal plan: $plan")
    }
    // 13. Hidden board with no safe reveal (no empty bottle, no matches)
    run {
        val board = boardOf(listOf(UNKNOWN, 0, 1, 0), listOf(1, 0, 1, 1))
        check("planReveal none when stuck", Solver.planReveal(board) == null)
    }
    // 14. Pour semantics (v0.7 WHOLE-GROUP rule): Magic Sort does not
    // split the top group to fit a smaller gap. Live Level 174: brown
    // x2 into 1 free layer was the only model-legal move; game showed
    // "No Available Moves" and the pour never took.
    run {
        val board = boardOf(listOf(1,0,0,0), listOf(1,1,0), emptyList())
        val moves = Solver.legalMoves(board)
        check("partial pour NOT legal (whole group must fit)",
            moves.none { it.from == 0 && it.to == 1 }, "moves=$moves")
        check("whole group into empty legal x3",
            moves.any { it.from == 0 && it.to == 2 && it.amount == 3 }, "moves=$moves")
    }

    // 15. v0.3 partial planner: locked/unknown board still moves.
    // Reload-board shape (ids: orange2 red3 blue4 purple5 pink6 green7 yellow1)
    run {
        val board = Board(listOf(
            Bottle(listOf(2, 7, 4, 6)),
            Bottle(listOf(6, 1, 5, 5)),
            Bottle(emptyList()),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(listOf(3, 4, 6, 5), onlyColor = 3),
            Bottle(listOf(4, 4, 5, 6)),
            Bottle(emptyList()),
            Bottle(List(4) { UNKNOWN }, locked = true)
        ))
        val targets = setOf(6, 4, 5)
        val pp = Solver.planProgress(board, targets)
        check("partial planner moves under uncertainty", pp != null,
            "move=${pp?.move} seqScore=${pp?.score} before=${pp?.boardScoreBefore}")
        if (pp != null) {
            val legal = Solver.legalMoves(board).any {
                it.from == pp.move.from && it.to == pp.move.to }
            check("partial first move legal, rack-target color, sequence improves",
                legal && pp.move.color in targets && pp.score > pp.boardScoreBefore,
                "move=${pp.move} alternatives=${pp.alternatives.take(3).map { "${it.move}:${"%.0f".format(it.score)}" }}")
            println("      partial alternatives: " + pp.alternatives.take(3).joinToString(" | ") {
                "${it.move} score=${"%.0f".format(it.score)} ${it.reasons}" })
        }
    }
    // 16. Simulated unlock: completion opens covered bottle, replan finishes.
    run {
        var board = Board(listOf(
            Bottle(listOf(0, 0, 1, 1)),
            Bottle(listOf(1, 1, 0, 0)),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(emptyList())
        ))
        val history = HashSet<String>()
        var unlocked = false; var moves = 0
        while (!board.isGoal() && moves < 60) {
            val move: Move? =
                if (board.bottles.none { it.locked } && !board.hasUnknown) {
                    (Solver.solve(board) as? SolveResult.Solved)?.moves?.firstOrNull()
                } else Solver.planProgress(board, history = history)?.move
            if (move == null) break
            history.add(board.canonical())
            val completedBefore = board.bottles.count { it.isFullSingleColor }
            board = Solver.apply(board, move); moves++
            val completedAfter = board.bottles.count { it.isFullSingleColor }
            if (!unlocked && completedAfter > completedBefore &&
                board.bottles.any { it.locked }) {
                // Sack "1" unlocks on first completion; contents revealed.
                board = Board(board.bottles.map {
                    if (it.locked) Bottle(listOf(2, 2, 2, 2)) else it })
                unlocked = true
                println("      simulated unlock after $moves moves")
            }
        }
        check("simulated unlock replans to goal", unlocked && board.isGoal(),
            "unlocked=$unlocked goal=${board.isGoal()} moves=$moves")
        if (!board.isGoal()) println(board)
    }
    // 17. Dead-end rules: completing move allowed even if board then has
    // no legal moves (completion may unlock a sack); no-move board null.
    run {
        val board = boardOf(listOf(0, 0, 0, 1), listOf(1, 1, 1))
        val pp = Solver.planProgress(board)
        check("completing dead-end move allowed (unlock hypothesis)",
            pp != null && pp.completesBottle, "plan=${pp?.move} completes=${pp?.completesBottle}")
        val stuck = boardOf(listOf(0, 1), listOf(1, 0))
        check("no legal move -> null", Solver.planProgress(stuck) == null)
    }
    // 18. Consolidation preferred over wasting an empty bottle.
    run {
        val board = Board(listOf(
            Bottle(listOf(2, 0, 0)),
            Bottle(listOf(1, 1, 0)),
            Bottle(listOf(0, 1, 2, 2)),
            Bottle(emptyList()),
            Bottle(List(4) { UNKNOWN }, locked = true)
        ))
        val pp = Solver.planProgress(board)
        check("consolidation preferred over empty-bottle waste",
            pp != null && !board.bottles[pp.move.to].isEmpty,
            "move=${pp?.move} alternatives=${pp?.alternatives?.take(3)?.map { "${it.move}:${"%.0f".format(it.score)}" }}")
    }
    // 19. Hidden-layer board: partial planner reveals instead of stopping.
    run {
        val board = boardOf(
            listOf(UNKNOWN, UNKNOWN, 0, 0),
            listOf(1, 1, 0, 0),
            listOf(UNKNOWN, 1, 1, 0),
            emptyList(), emptyList()
        )
        val pp = Solver.planProgress(board)
        check("partial planner acts on hidden layers", pp != null, "move=${pp?.move}")
    }


    // 20. Simulated full level: unlock + hidden ? reveal, replanning to goal.
    run {
        // Covered sack unlocks on first completion revealing a bottle with
        // hidden layers; pouring its top off reveals ? contents (simulated
        // by replacing UNKNOWN with true colors when it becomes top).
        val truth = mutableMapOf<Int, List<Int>>() // bottle index -> true layers
        var board = Board(listOf(
            Bottle(listOf(0, 0, 1, 1)),
            Bottle(listOf(1, 1, 0, 0)),
            Bottle(listOf(2, 2, 3, 3)),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(emptyList()), Bottle(emptyList())
        ))
        val history = HashSet<String>()
        var unlocked = false; var revealed = false; var moves = 0
        while (!board.isGoal() && moves < 80) {
            val move: Move? =
                if (board.bottles.none { it.locked } && !board.hasUnknown) {
                    (Solver.solve(board) as? SolveResult.Solved)?.moves?.firstOrNull()
                        ?: Solver.planProgress(board, history = history)?.move
                } else Solver.planProgress(board, history = history)?.move
            if (move == null) break
            history.add(board.canonical())
            val completedBefore = board.bottles.count { it.isFullSingleColor }
            board = Solver.apply(board, move); moves++
            val completedAfter = board.bottles.count { it.isFullSingleColor }
            if (!unlocked && completedAfter > completedBefore &&
                board.bottles.any { it.locked }) {
                board = Board(board.bottles.mapIndexed { i, b ->
                    if (b.locked) {
                        truth[i] = listOf(3, 3, 2, 2) // true bottom->top
                        Bottle(listOf(UNKNOWN, UNKNOWN, 2, 2))
                    } else b })
                unlocked = true
                println("      sim unlock+hidden after $moves moves")
            }
            // Reveal: any bottle whose top is UNKNOWN shows its true top
            // group color (game reveals ? when layer above poured off;
            // here also when it first becomes top after unlock pours).
            board = Board(board.bottles.mapIndexed { i, b ->
                val t = truth[i]
                if (t != null && b.top == UNKNOWN && b.layers.isNotEmpty()) {
                    revealed = true
                    val trueTop = t[b.layers.size - 1]
                    // Reveal contiguous true-color group from top down.
                    var layers = b.layers
                    var idx = layers.size - 1
                    while (idx >= 0 && layers[idx] == UNKNOWN && t[idx] == trueTop) {
                        layers = layers.toMutableList().also { it[idx] = trueTop }
                        idx--
                    }
                    b.copy(layers = layers)
                } else b })
            // Solver needs empties to finish 2/3 sorting; if board has a
            // completed bottle it stays. Continue loop.
            if (unlocked && board.bottles.all {
                    it.isEmpty || it.isFullSingleColor ||
                    (it.layers.all { l -> l == UNKNOWN } ) }) break
        }
        println("      sim unlock+hidden: unlocked=$unlocked revealed=$revealed moves=$moves goal=${board.isGoal()}")
        println(board)
        check("simulated unlock+hidden reveal completes level",
            unlocked && revealed && board.isGoal(),
            "unlocked=$unlocked revealed=$revealed moves=$moves goal=${board.isGoal()}")
    }
    // 21. v0.6 rope/tag bottles accept ONLY tag color (Sonam confirmed).
    run {
        // Wrong color into tagged bottle is illegal even onto matching
        // top / into empty tagged bottle; tag color is legal.
        val board = Board(listOf(
            Bottle(listOf(3)),                       // red single
            Bottle(listOf(1)),                       // yellow single
            Bottle(listOf(3), onlyColor = 3),        // red-tagged
            Bottle(emptyList(), onlyColor = 1)       // yellow-tagged empty
        ))
        val moves = Solver.legalMoves(board)
        check("tag bottle rejects wrong color onto matching top",
            moves.none { it.from == 1 && it.to == 2 }, "moves=$moves")
        check("tag bottle accepts tag color",
            moves.any { it.from == 0 && it.to == 2 && it.color == 3 }, "moves=$moves")
        check("empty tag bottle rejects wrong color, accepts tag color",
            moves.none { it.from == 0 && it.to == 3 } &&
                moves.any { it.from == 1 && it.to == 3 }, "moves=$moves")
        // v0.11: full single-color is complete/corked TAG-INDEPENDENT.
        // Live v0.10: slate x4 completed in its slate-tagged bottle,
        // tag then read "yellow"; counting it wrong-color incomplete
        // made the planner pour the corked bottle into empty x3.
        val wrongFull = Board(listOf(
            Bottle(listOf(1, 1, 1, 1), onlyColor = 3), Bottle(listOf(3, 3, 3, 3))))
        check("full single-color complete regardless of tag read",
            wrongFull.isGoal() && wrongFull.bottles[0].isComplete &&
                wrongFull.bottles[0].isFullSingleColor)
        val rightFull = Board(listOf(
            Bottle(listOf(3, 3, 3, 3), onlyColor = 3), Bottle(listOf(1, 1, 1, 1))))
        check("tagged full of tag color is goal", rightFull.isGoal())
        // Wrong contents must be pourable OUT of a tagged bottle.
        val mixed = Board(listOf(
            Bottle(listOf(3, 3, 1, 1), onlyColor = 3),
            Bottle(listOf(1, 1)), Bottle(emptyList())))
        check("wrong color pourable out of tagged bottle",
            Solver.legalMoves(mixed).any { it.from == 0 && it.color == 1 },
            "moves=${Solver.legalMoves(mixed)}")
        val fullWrong = Board(listOf(
            Bottle(listOf(1, 1, 1, 1), onlyColor = 3), Bottle(emptyList())))
        check("full single-color corked: never a source (tag flip safe)",
            Solver.legalMoves(fullWrong).none { it.from == 0 },
            "moves=${Solver.legalMoves(fullWrong)}")
    }
    // 22. v0.6 exact stuck state (relay events 137-140): only legal
    // progress move is red 10->6 into red-tagged bottle. With tag
    // misread as slate (16) planner returns null — the v0.5 bug.
    run {
        fun stuckBoard(tag6: Int) = Board(listOf(
            Bottle(listOf(2, 7)), Bottle(listOf(6, 6, 6, 6)),
            Bottle(listOf(5, 5, 5, 5)), Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)),
            Bottle(listOf(UNKNOWN, 3, 0)), Bottle(listOf(UNKNOWN, 16, UNKNOWN, 16)),
            Bottle(listOf(3), onlyColor = tag6), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(1, 1)), Bottle(listOf(0, 16, 2, 2)),
            Bottle(listOf(1, 1, 7, 3)), Bottle(listOf(16, 8, 0, 2), onlyColor = 16)
        ))
        val pp = Solver.planProgress(stuckBoard(3))
        check("stuck state planner chooses 10->6 red into red-tagged bottle",
            pp != null && pp.move.from == 10 && pp.move.to == 6 && pp.move.color == 3,
            "move=${pp?.move} reasons=${pp?.alternatives?.firstOrNull()?.reasons}")
        check("stuck state with tag misread slate has no move (v0.5 bug repro)",
            Solver.planProgress(stuckBoard(16)) == null)
    }
    // 23. v0.7 exact pre-move-9 state (relay 202-206): 5 colors done,
    // only model move was partial brown 4->5. Under whole-group rule
    // there are NO legal moves: planner must report stuck BEFORE
    // tapping (game popup state), not tap into the popup.
    run {
        val board = Board(listOf(
            Bottle(listOf(2,2,2,2)), Bottle(listOf(6,6,6,6)),
            Bottle(listOf(5,5,5,5)), Bottle(listOf(UNKNOWN,8,UNKNOWN,8)),
            Bottle(listOf(UNKNOWN,3,0,0)), Bottle(listOf(UNKNOWN,16,0)),
            Bottle(listOf(3,3), onlyColor = 3), Bottle(listOf(4,4,4,4)),
            Bottle(listOf(7,7)), Bottle(listOf(0,16,16)),
            Bottle(listOf(1,1,1,1)), Bottle(listOf(16,8), onlyColor = 16)))
        check("pre-move9 exact state: no legal moves (whole-group)",
            Solver.legalMoves(board).isEmpty(), "moves=${Solver.legalMoves(board)}")
        check("pre-move9 planner stuck before tapping",
            Solver.planProgress(board) == null)
        // Pre-move-8: only move 5->9 slate reveals brown, then dead.
        // Planner may take the reveal (unknown outcome) but must not
        // invent a partial pour afterwards.
        val b8 = Board(listOf(
            Bottle(listOf(2,2,2,2)), Bottle(listOf(6,6,6,6)),
            Bottle(listOf(5,5,5,5)), Bottle(listOf(UNKNOWN,8,UNKNOWN,8)),
            Bottle(listOf(UNKNOWN,3,0,0)), Bottle(listOf(UNKNOWN,16,UNKNOWN,16)),
            Bottle(listOf(3,3), onlyColor = 3), Bottle(listOf(4,4,4,4)),
            Bottle(listOf(7,7)), Bottle(listOf(0,16)),
            Bottle(listOf(1,1,1,1)), Bottle(listOf(16,8), onlyColor = 16)))
        val pp8 = Solver.planProgress(b8)
        check("pre-move8 planner only whole-group reveal move",
            pp8 != null && pp8.move.from == 5 && pp8.move.to == 9 && pp8.move.amount == 1,
            "move=${pp8?.move}")
    }

    // 24. v0.10 survival-aware scoring. Relay move-9 board (312, as
    // read with bottle[3] locked, empty bottle[5] present): watcher
    // brute-force — every line dies within 5 moves, no completion.
    // Planner must prefer the line preserving the empty bottle /
    // tagged consolidation (8->4 brown into brown-tagged) over
    // spending the empty on purple consolidation (0->5), and flag
    // dying lines instead of trusting peak intermediate score.
    run {
        val m9 = Board(listOf(
            Bottle(listOf(2, 5, 5)), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(7, 7, 7, 7)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true),
            Bottle(listOf(0), onlyColor = 0), Bottle(emptyList()),
            Bottle(listOf(3, 3, 3, 3)), Bottle(listOf(16, 8, 16, 1)),
            Bottle(listOf(16, 8, 5, 0)),
            Bottle(listOf(16, 1, 8, 2), onlyColor = 16)))
        val pp = Solver.planProgress(m9, setOf(5))
        check("move9 survival planner preserves empty (8->4 brown)",
            pp != null && pp.move.from == 8 && pp.move.to == 4 &&
                pp.move.color == 0,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("move9 dying lines flagged in reasons",
            pp != null && pp.alternatives.all { alt ->
                alt.reasons.any { it.contains("all lines die") } },
            "alts=${pp?.alternatives?.map { it.move to it.reasons }}")
        // v0.9 stuck board revealed: completing purple NOW beats
        // light-blue consolidation first (same peak, later).
        val stuck = Board(listOf(
            Bottle(listOf(2, 2)), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(7, 7, 7, 7)),
            Bottle(listOf(UNKNOWN, 1, UNKNOWN, 5)),
            Bottle(listOf(0, 0), onlyColor = 0), Bottle(listOf(5, 5, 5)),
            Bottle(listOf(3, 3, 3, 3)), Bottle(listOf(16, 8, 16, 1)),
            Bottle(listOf(16, 8)), Bottle(listOf(16, 1, 8), onlyColor = 16)))
        val pp2 = Solver.planProgress(stuck, setOf(5))
        check("survival planner completes purple first 3->5",
            pp2 != null && pp2.move.from == 3 && pp2.move.to == 5 &&
                pp2.completesBottle, "move=${pp2?.move}")
    }
    // 25. v0.11 exact v0.10 stuck board (relay 497): slate x4 done
    // in bottle[11] but tag read yellow; planner looped 11->10
    // slate x4 into empty (corked no-op taps, falsely "verified").
    // Completed = full single-color regardless of tag: slate is
    // immutable, score permanent, planner picks a yellow reveal.
    run {
        val board = Board(listOf(
            Bottle(listOf(2, 2, 2)),                    // orange x3
            Bottle(listOf(4, 4, 4, 4)),                 // blue done
            Bottle(listOf(7, 7, 7, 7)),                 // green done
            Bottle(listOf(UNKNOWN, 1, 1, 1)),           // ? yellow x3
            Bottle(listOf(UNKNOWN, 1)),                 // ? yellow
            Bottle(listOf(UNKNOWN, 6, 6, 6)),           // ? pink x3
            Bottle(listOf(0, 0, 0), onlyColor = 0),     // brown x3 tag=brown
            Bottle(listOf(5, 5, 5, 5)),                 // purple done
            Bottle(listOf(3, 3, 3, 3)),                 // red done
            Bottle(listOf(8, 8, 8, 8)),                 // light-blue done
            Bottle(emptyList()),
            Bottle(listOf(16, 16, 16, 16), onlyColor = 1) // slate done, tag misread yellow
        ))
        check("v10stuck slate complete despite tag=yellow",
            board.bottles[11].isComplete)
        check("v10stuck no legal move touches completed bottles",
            Solver.legalMoves(board).none { m ->
                board.bottles[m.from].isComplete || board.bottles[m.to].isComplete },
            "moves=${Solver.legalMoves(board)}")
        val pp = Solver.planProgress(board)
        check("v10stuck planner chooses yellow reveal, not slate",
            pp != null && pp.move.color == 1 && pp.move.to == 10 &&
                (pp.move.from == 3 || pp.move.from == 4),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        // Score permanence: completing slate (tag flipped) scores at
        // least the pre-completion board; no 9261->7505 drop/chase.
        val beforeSlate = Board(board.bottles.mapIndexed { i, b ->
            if (i == 10) Bottle(listOf(16)) else if (i == 11)
                Bottle(listOf(16, 16, 16), onlyColor = 1) else b })
        check("completed score permanent under tag flip",
            Solver.boardScore(board) >= Solver.boardScore(beforeSlate),
            "before=${Solver.boardScore(beforeSlate)} after=${Solver.boardScore(board)}")
    }
    // 26. v0.12 exact fresh-board + stuck board (relay 589-644).
    // v0.11 beat the previous level (level_complete 584), Sonam
    // opened the next: 10 bottles all 3/4 full, no empty, five
    // ??-bottles. Legal moves were three symmetric pairs
    // (brown 2<->6, orange 3<->8, pink 5<->7). The planner poured
    // INTO the ??-bottles every time (2->6, 2->5, 3->8), sealing
    // unknowns under full bottles, and hit agent_stuck 644 with no
    // whole-group move anywhere. Reveal moves (pour FROM a
    // ??-bottle onto a fully-known bottle) must win instead.
    run {
        // Colors: brown0 yellow1 orange2 red3 blue4 purple5 pink6
        // green7 light-blue8 slate16.
        val fresh = Board(listOf(
            Bottle(listOf(4, 16, 7)),          // blue slate green
            Bottle(listOf(8, 3, 8)),           // light-blue red light-blue
            Bottle(listOf(3, 6, 0)),           // red pink brown
            Bottle(listOf(1, 6, 2)),           // yellow pink orange
            Bottle(listOf(0, 4, 16)),          // brown blue slate
            Bottle(listOf(UNKNOWN, UNKNOWN, 6)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 0)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 6)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 2)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 5))))
        val pp = Solver.planProgress(fresh)
        check("fresh ??-board planner reveals, never seals (6->2 or 8->3)",
            pp != null && ((pp.move.from == 6 && pp.move.to == 2) ||
                (pp.move.from == 8 && pp.move.to == 3)),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("fresh ??-board chosen move uncovers a hidden layer",
            pp != null &&
                Solver.apply(fresh, pp.move).bottles[pp.move.from].top == UNKNOWN &&
                fresh.bottles[pp.move.to].layers.none { it == UNKNOWN },
            "move=${pp?.move}")
        check("sealing moves flagged in reasons",
            pp != null && pp.alternatives.filter {
                it.move.from == 2 || it.move.from == 3
            }.all { alt -> alt.reasons.any { it.contains("seals") } },
            "alts=${pp?.alternatives?.map { it.move to it.reasons }}")
        // Exact stuck board (relay 633): full ??brown-brown and
        // ??orange-orange, no empty, no whole-group move. The fix
        // is never entering it; planner must still report stuck
        // honestly rather than invent a partial pour.
        val stuck = Board(listOf(
            Bottle(listOf(4, 16, 7, 7)), Bottle(listOf(8, 3, 8)),
            Bottle(listOf(3)), Bottle(listOf(1, 6, 6, 6)),
            Bottle(listOf(0, 4, 16)), Bottle(listOf(1)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 0, 0)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 6)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 2, 2)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 5))))
        check("relay633 stuck board: no legal whole-group move",
            Solver.legalMoves(stuck).isEmpty(),
            "moves=${Solver.legalMoves(stuck)}")
        check("relay633 stuck board: planner reports stuck",
            Solver.planProgress(stuck) == null)
        // Sealed unknowns score far below the same bottle unsealed,
        // and a reveal-pending unknown top beats burying it deeper.
        val sealed = Board(listOf(
            Bottle(listOf(UNKNOWN, UNKNOWN, 0, 0)), Bottle(listOf(0))))
        val unsealed = Board(listOf(
            Bottle(listOf(UNKNOWN, UNKNOWN, 0)), Bottle(listOf(0, 0))))
        check("sealed unknowns penalized vs unsealed",
            Solver.boardScore(sealed) < Solver.boardScore(unsealed) - 300.0,
            "sealed=${Solver.boardScore(sealed)} unsealed=${Solver.boardScore(unsealed)}")
    }

    // 27. v0.12 no-empty transition weighting + planner speed.
    // Reveal/freeing pours beat filling the last partial space
    // with a non-revealing consolidation; sealing unknowns under
    // a full bottle is heavily penalized at any empty count.
    run {
        val board = Board(listOf(
            Bottle(listOf(3)),                              // red, frees if poured
            Bottle(listOf(UNKNOWN, UNKNOWN, 3)),            // ?? red
            Bottle(listOf(UNKNOWN, UNKNOWN, 5)),            // ?? purple
            Bottle(listOf(8, 2, 4, 5)),                     // ... purple top
            Bottle(listOf(1, 6, 6, 6))))                    // yellow pink x3
        val pp = Solver.planProgress(board)
        check("no-empty planner frees or reveals first",
            pp != null && run {
                val after = Solver.apply(board, pp.move)
                after.bottles[pp.move.from].isEmpty ||
                    (after.bottles[pp.move.from].top == UNKNOWN &&
                        board.bottles[pp.move.to].layers.none { it == UNKNOWN })
            },
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        val sealMove = Move(3, 2, 1, 5) // purple onto ??purple fills/seals
        val revealMove = Move(2, 3, 1, 5)
        check("transition adjustment: reveal >> seal on no-empty board",
            Solver.transitionAdjustment(board, revealMove,
                Solver.apply(board, revealMove)) >
                Solver.transitionAdjustment(board, sealMove,
                    Solver.apply(board, sealMove)) + 800.0,
            "reveal=${Solver.transitionAdjustment(board, revealMove, Solver.apply(board, revealMove))} " +
                "seal=${Solver.transitionAdjustment(board, sealMove, Solver.apply(board, sealMove))}")
        // Planner timing on a 13-bottle no-empty board (Level 175 shape).
        val big = Board(listOf(
            Bottle(listOf(4, 16, 7, 7)), Bottle(listOf(8, 3, 8)),
            Bottle(listOf(3)), Bottle(listOf(1, 6, 6, 6)),
            Bottle(listOf(0, 4, 16)), Bottle(listOf(1)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 0, 0)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 6)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 2, 2)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 5)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 3)),
            Bottle(listOf(8, 2, 4, 5)),
            Bottle(listOf(UNKNOWN, UNKNOWN, 5))))
        Solver.planProgress(big) // warm
        val t0 = System.currentTimeMillis()
        val ppBig = Solver.planProgress(big)
        val ms = System.currentTimeMillis() - t0
        println("13-bottle planProgress ms=$ms move=${ppBig?.move}")
        check("13-bottle planner legal move within time budget",
            ppBig != null && ms < 1000, "ms=$ms move=${ppBig?.move}")
    }

    // ---- v0.14 clay/stone-base tall bottle (Sonam rule) ----
    run {
        // Level 176 shape: tall cap-10 sink prefilled pink x4, normal
        // bottles with pink/purple tops. Clay is destination-only:
        // never a source, only matching color in, completion = full
        // capacity single color.
        val board = Board(listOf(
            Bottle(listOf(6, 0, 6, 5)),                    // pink brown pink purple
            Bottle(listOf(0, 6, 6, 5)),                    // brown pink pink purple
            Bottle(listOf(6, 6, 6, 6), capacity = 10,
                onlyColor = 6, sinkOnly = true),           // clay pink x4/10
            Bottle(listOf(5, 5, 5, 5), capacity = 10,
                onlyColor = 5, sinkOnly = true),           // clay purple x4/10
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, 3)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, 2))))
        val legal = Solver.legalMoves(board)
        check("clay bottles never sources",
            legal.none { board.bottles[it.from].sinkOnly }, "legal=$legal")
        check("only matching color into clay",
            legal.filter { board.bottles[it.to].sinkOnly }.all {
                it.color == board.bottles[it.to].onlyColor }, "legal=$legal")
        check("purple into purple clay is legal",
            legal.any { it.to == 3 && it.color == 5 }, "legal=$legal")
        val pp = Solver.planProgress(board, setOf(6, 0, 5))
        check("clay board planner moves (not stuck)",
            pp != null && !board.bottles[pp.move.from].sinkOnly,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move }}")
        val full = Bottle(List(10) { 6 }, capacity = 10,
            onlyColor = 6, sinkOnly = true)
        check("clay complete only at full capacity single color",
            full.isComplete &&
                !Bottle(List(9) { 6 }, capacity = 10, sinkOnly = true).isComplete &&
                !Bottle(List(4) { 6 }, capacity = 10, sinkOnly = true).isComplete)
        // Whole-group fit against tall free space: group x4 fits cap10 x4.
        val fit = Board(listOf(
            Bottle(listOf(0, 6, 6, 6)),
            Bottle(listOf(6, 6, 6, 6, 6, 6, 6), capacity = 10,
                onlyColor = 6, sinkOnly = true)))
        check("whole group fits tall free space",
            Solver.legalMoves(fit).any { it.from == 0 && it.to == 1 && it.amount == 3 },
            "legal=${Solver.legalMoves(fit)}")
    }

    // ---- v0.16 key layer (Level 177) ----
    run {
        val board = Board(listOf(
            Bottle(listOf(17, 0, 8, 0), keyLayer = 1), // dark-green brown(key) LB brown
            Bottle(listOf(0, 0, 0)),
            Bottle(listOf(8, 8)),
            Bottle(emptyList())))
        // Pouring brown top off exposes LB; key stays at layer1.
        val after1 = Solver.apply(board, Move(0, 1, 1, 0))
        check("key stays when layer above poured",
            after1.bottles[0].keyLayer == 1 && !after1.bottles[1].hasKey)
        // Pouring LB off exposes key layer on top.
        val after2 = Solver.apply(after1, Move(0, 2, 1, 8))
        check("key exposed on top after pours above it",
            after2.bottles[0].keyLayer == 1 &&
                after2.bottles[0].keyLayer == after2.bottles[0].layers.size - 1)
        // Pouring the key layer moves the key to destination.
        val after3 = Solver.apply(after2, Move(0, 1, 1, 0))
        check("key travels with its layer",
            !after3.bottles[0].hasKey && after3.bottles[1].hasKey &&
                after3.bottles[1].layers[after3.bottles[1].keyLayer] == 0,
            "after3=$after3")
        check("key transition bonus for pouring key layer",
            Solver.transitionAdjustment(after2, Move(0, 1, 1, 0), after3) >= 500.0)
        val pp = Solver.planProgress(board)
        check("key board planner moves toward exposure",
            pp != null && pp.move.from == 0, "move=${pp?.move}")
    }

    // ---- v0.18 reveal gamble (relay 1741-1752, game_no_moves) ----
    // Exact pre-fatal board: planner poured forest 0->1 into the
    // sole empty, leaving zero legal moves hinging on the revealed
    // "?" matching a usable top; it didn't -> No Available Moves.
    // Green 7->1 instead exposes known light-blue with a guaranteed
    // clay pour. Reveal-pending + no moves must not count as
    // surviving, and the gamble line must be flagged dying.
    run {
        val board = Board(listOf(
            Bottle(listOf(UNKNOWN, 8, UNKNOWN, 17)),       // ? LB ? forest
            Bottle(emptyList()),
            Bottle(listOf(1, 5, 4, 4)),                    // yellow purple blue blue
            Bottle(listOf(UNKNOWN, 16, 2, 2), keyLayer = 1), // ? slate(key) orange orange
            Bottle(listOf(3, 3, 3, 3, 3), capacity = 10,
                onlyColor = 3, sinkOnly = true),           // red clay
            Bottle(listOf(8, 8, 8, 8, 8, 8, 8), capacity = 10,
                onlyColor = 8, sinkOnly = true),           // light-blue clay
            Bottle(listOf(17, 1, 1, 7)),                   // forest yellow yellow green
            Bottle(listOf(3, 16, 8, 7))))                  // red slate LB green
        val pp = Solver.planProgress(board, setOf(5, 6))
        check("reveal gamble: planner does not spend empty on forest 0->1",
            pp != null && !(pp.move.from == 0 && pp.move.to == 1),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("reveal gamble: chosen move keeps a known legal move",
            pp != null && Solver.legalMoves(
                Solver.apply(board, pp.move)).isNotEmpty(),
            "move=${pp?.move}")
        val forestAlt = pp?.alternatives?.firstOrNull {
            it.move.from == 0 && it.move.to == 1 }
        // v0.21 mobility reserve hard-excludes the gamble move
        // outright when a safe alternative exists; absent from
        // alternatives is the stronger form of the old flag.
        check("reveal gamble: forest line excluded or flagged all-lines-die",
            forestAlt == null || forestAlt.reasons.any {
                it.contains("all lines die") },
            "forestAlt=$forestAlt")
    }

    // ---- v0.18 anti-loop + sack unlock target ----
    run {
        // Red cycle board: 9->4 then 4->3 completes red, yet the
        // read board repeats; history must exclude the looping move.
        val board = Board(listOf(
            Bottle(listOf(3, 3, 3)),          // 0 red x3
            Bottle(listOf(3)),                // 1 red x1
            Bottle(listOf(4, 4, 2)),          // 2 blue blue orange
            Bottle(listOf(2, 2, 4)),          // 3 orange orange blue
            Bottle(emptyList())))
        val loopAfter = Solver.apply(board, Move(1, 0, 1, 3)).canonical()
        val pp = Solver.planProgress(board, history = setOf(loopAfter))
        check("anti-loop: history state move excluded",
            pp != null && !(pp.move.from == 1 && pp.move.to == 0),
            "move=${pp?.move}")
        val ppF = Solver.planProgress(board, forbidden = setOf(1 to 0))
        check("anti-loop: forbidden pair excluded",
            ppF != null && !(ppF.move.from == 1 && ppF.move.to == 0),
            "move=${ppF?.move}")
        // Sack unlock: completing purple (icon color) beats red.
        val sackBoard = Board(listOf(
            Bottle(listOf(5, 5, 5)),
            Bottle(listOf(5)),
            Bottle(listOf(3, 3, 3)),
            Bottle(listOf(3)),
            Bottle(List(4) { UNKNOWN }, locked = true, unlockColor = 5),
            Bottle(emptyList())))
        val ppS = Solver.planProgress(sackBoard)
        check("sack unlock: completes icon color purple first",
            ppS != null && ppS.move.color == 5 && ppS.completesBottle,
            "move=${ppS?.move} alts=${ppS?.alternatives?.map { it.move to it.score }}")
    }

    // ---- v0.18 color-count probability accounting ----
    run {
        // Purple fully accounted (4 visible); red 2 visible (2 left);
        // blue 1 visible (3 left); 3 unknown slots.
        val board = Board(listOf(
            Bottle(listOf(5, 5, 5, 5)),
            Bottle(listOf(3, 3, UNKNOWN, UNKNOWN)),
            Bottle(listOf(4, UNKNOWN)),
            Bottle(emptyList())))
        val acct = Solver.colorAccounting(board)
        check("accounting: fully-accounted purple excluded from hidden pool",
            5 !in acct.remaining && 5 !in acct.distribution,
            "remaining=${acct.remaining} dist=${acct.distribution}")
        check("accounting: remaining red=2 blue=3",
            acct.remaining[3] == 2 && acct.remaining[4] == 3,
            "remaining=${acct.remaining}")
        check("accounting: distribution proportional + sums to 1",
            kotlin.math.abs((acct.distribution[3] ?: 0.0) - 0.4) < 1e-9 &&
                kotlin.math.abs((acct.distribution[4] ?: 0.0) - 0.6) < 1e-9 &&
                kotlin.math.abs(acct.distribution.values.sum() - 1.0) < 1e-9,
            "dist=${acct.distribution}")
        // Unknown slots beyond known remaining = unseen colors.
        val board2 = Board(listOf(
            Bottle(listOf(5, 5, 5, 5)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN)),
            Bottle(emptyList())))
        val acct2 = Solver.colorAccounting(board2)
        check("accounting: excess unknowns are NEW_COLOR, not purple",
            acct2.distribution.keys == setOf(Solver.NEW_COLOR),
            "dist=${acct2.distribution}")
        // Clay color totals capacity, not 4.
        val board3 = Board(listOf(
            Bottle(List(6) { 6 }, capacity = 10, onlyColor = 6, sinkOnly = true),
            Bottle(listOf(6, 6, UNKNOWN)),
            Bottle(emptyList())))
        val acct3 = Solver.colorAccounting(board3)
        check("accounting: clay pink remaining = 10-8 = 2",
            acct3.remaining[6] == 2, "remaining=${acct3.remaining}")
        // Reveal scoring uses distribution: revealing an unknown
        // whose pool matches a gathered color scores higher than
        // the same reveal when that color is fully accounted.
        val gathered = Board(listOf(
            Bottle(listOf(3, 3, 3)),
            Bottle(listOf(UNKNOWN, 4)),
            Bottle(emptyList())))
        val accounted = Board(listOf(
            Bottle(listOf(3, 3, 3, 3)),
            Bottle(listOf(UNKNOWN, 4)),
            Bottle(emptyList())))
        val revealMove = Move(1, 2, 1, 4)
        val adjGathered = Solver.transitionAdjustment(
            gathered, revealMove, Solver.apply(gathered, revealMove))
        val adjAccounted = Solver.transitionAdjustment(
            accounted, revealMove, Solver.apply(accounted, revealMove))
        check("accounting: reveal entropy differs by pool",
            Solver.hiddenEntropy(gathered) != Solver.hiddenEntropy(accounted) ||
                adjGathered != adjAccounted,
            "entropy g=${Solver.hiddenEntropy(gathered)} a=${Solver.hiddenEntropy(accounted)} adj g=$adjGathered a=$adjAccounted")
    }

    // v0.19 all-lines-die fallback: only move is immediate dead
    // end in model; planner must still return it, not null.
    run {
        val board = Board(listOf(
            Bottle(listOf(17, 6, 4)), Bottle(listOf(5, 5, 7)),
            Bottle(listOf(3, 0, 0, 0)), Bottle(listOf(7, 4),
                keyLayer = 0, keyColor = 4),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN),
                locked = true)))
        val plan = Solver.planProgress(board, setOf(1, 6, 4, 7, 3))
        check("all-die fallback returns blue consolidation",
            plan != null && plan.move.color == 4, "plan=${plan?.move}")
        val moved = Solver.apply(board, Move(3, 1, 1, 4))
        check("keyColor stays with key layer after uncover",
            moved.bottles[3].keyLayer == 0 && moved.bottles[3].keyColor == 4)
        val keyMoved = Solver.apply(moved, Move(3, 1, 1, 7))
        check("keyColor travels with poured key layer",
            keyMoved.bottles[1].keyColor == 4 &&
                keyMoved.bottles[3].keyColor == null)
    }

    // v0.20 relay 3191 regression: bottle8 wood remnant read
    // [brown pink brown brown] tag=orange key; excluding it as
    // suspect source, planner picks a legal alternative.
    run {
        val board = Board(listOf(
            Bottle(listOf(16, 16)), Bottle(List(4) { 5 }),
            Bottle(List(4) { 8 }), Bottle(listOf(6, 6, 6)),
            Bottle(emptyList()), Bottle(listOf(4, 1, 1, 1)),
            Bottle(listOf(16, 17, 2, 0)), Bottle(listOf(6, 0, 7)),
            Bottle(listOf(0, 6, 0, 0), onlyColor = 2,
                keyLayer = 2, keyColor = 6),
            Bottle(listOf(4, 17, 0, 0)), Bottle(listOf(3, 6, 2, 7)),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(listOf(3, 1, 3, 7))))
        val plan = Solver.planProgress(board, setOf(7),
            excludedSources = setOf(8))
        check("3191 suspect bottle8 excluded, alternative chosen",
            plan != null && plan.move.from != 8,
            "plan=${plan?.move} alt=${plan?.alternatives}")
        val onlySuspect = Board(listOf(
            Bottle(listOf(0, 0)), Bottle(emptyList()),
            Bottle(listOf(4, 4, 4, 4))))
        check("excluded only source returns null, no fallback tap",
            Solver.planProgress(onlySuspect,
                excludedSources = setOf(0)) == null)
    }

    // v0.21 mobility reserve, relay 3364 pattern: yellow x3 into
    // the only empty leaves distinct tops, no empty, zero legal;
    // red consolidation alternative keeps mobility.
    run {
        val board = Board(listOf(
            Bottle(listOf(2, 1, 1, 1)),   // orange yellow x3
            Bottle(emptyList()),
            Bottle(listOf(3, 3, 4)),      // red red blue
            Bottle(listOf(4, 3))))       // blue red
        val pp = Solver.planProgress(board)
        check("mobility: yellow into last empty excluded",
            pp != null && !(pp.move.from == 0 && pp.move.to == 1),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("mobility: chosen keeps >=1 legal move",
            pp != null && Solver.legalMoves(
                Solver.apply(board, pp.move)).isNotEmpty(),
            "move=${pp?.move}")
    }
    // v0.21 relay 4441 pattern: slate consolidation into
    // distinct-tops no-empty board, all lines die; planner must
    // pick a mobility-preserving alternative, not least-bad dying.
    run {
        val board = Board(listOf(
            Bottle(listOf(1, 16, 16)),    // yellow slate slate
            Bottle(listOf(2, 16)),        // orange slate
            Bottle(listOf(3, 3, 4)),      // red red blue
            Bottle(listOf(5, 4)),         // purple blue
            Bottle(listOf(5, 5, 6)),      // purple purple pink
            Bottle(listOf(6, 5))))        // pink purple
        val pp = Solver.planProgress(board)
        val legalAfter = pp?.let {
            Solver.legalMoves(Solver.apply(board, it.move)).size } ?: -1
        check("mobility: slate consolidation not chosen over alternatives",
            pp != null && pp.move.color != 16,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("mobility: chosen leaves >=2 legal or completes",
            pp != null && (legalAfter >= 2 || pp.completesBottle),
            "move=${pp?.move} legalAfter=$legalAfter")
    }


    // v0.21 racks empty-preservation, relay 4281 board (racks=3,
    // targets pink/yellow/orange): planner parked yellow 3->4 into
    // the last empty, reveal 7->9 bottles empty=0, game_no_moves
    // 4304. Empty-swap (red 1->4 / orange 5->4) must win instead.
    run {
        val board = Board(listOf(
            Bottle(listOf(3, 0, 8)),       // red brown light-blue
            Bottle(listOf(3, 3, 3)),       // red x3
            Bottle(listOf(5, 1, 5, 16)),   // purple yellow purple slate
            Bottle(listOf(4, 1, 1)),       // blue yellow yellow
            Bottle(emptyList()),
            Bottle(listOf(2, 2, 2)),       // orange x3
            Bottle(listOf(6, 6, 6, 6))))   // pink x4 complete
        val pp = Solver.planProgress(board, setOf(6, 1, 2), racks = 3)
        check("4281 racks: not yellow 3->4 consuming last empty",
            pp != null && !(pp.move.from == 3 && pp.move.to == 4),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("4281 racks: chosen move preserves an empty",
            pp != null && Solver.apply(board, pp.move).bottles
                .any { it.isEmpty },
            "move=${pp?.move}")
        // v0.22 semantics change (relay 4491-4503 ping-pong):
        // current state already in history means the swap was
        // already executed from this state — swapping again is
        // the loop, so anti-loop must now bury it and pick a
        // real (canonical-progress) move instead.
        val ppH = Solver.planProgress(board, setOf(6, 1, 2),
            history = setOf(board.canonical()), racks = 3)
        check("4281 racks+history: no second empty-swap",
            ppH != null && Solver.apply(board, ppH.move).canonical() !=
                board.canonical(),
            "move=${ppH?.move}")
        // Control racks=0: empty-swap stays pruned (unchanged).
        val pp0 = Solver.planProgress(board, setOf(6, 1, 2), racks = 0)
        check("4281 racks=0 control: no empty-swap move",
            pp0 != null && Solver.apply(board, pp0.move).bottles
                .none { it.isEmpty },
            "move=${pp0?.move}")
    }
    // v0.21 relay 4409 board (racks=2, targets pink/orange):
    // planner parked slate 5->3 into last empty, reveal 9->11
    // empty=0, game_no_moves 4442. Forest 7->3 swap must win.
    run {
        val board = Board(listOf(
            Bottle(listOf(UNKNOWN, 17, UNKNOWN, 3)),
            Bottle(listOf(4, 0, 5, 7)),    // blue brown purple green
            Bottle(listOf(6, 6, 6, 6)),    // pink x4 complete
            Bottle(emptyList()),
            Bottle(listOf(0, 7, 2)),       // brown green orange
            Bottle(listOf(3, 4, 3, 16)),   // red blue red slate
            Bottle(listOf(8, 8, 8, 8)),    // light-blue x4 complete
            Bottle(listOf(17)),            // forest
            Bottle(listOf(1, 0, 16, 16)))) // yellow brown slate slate
        val pp = Solver.planProgress(board, setOf(6, 2), racks = 2)
        check("4409 racks: not slate 5->3 consuming last empty",
            pp != null && !(pp.move.from == 5 && pp.move.to == 3),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("4409 racks: chosen move preserves an empty",
            pp != null && Solver.apply(board, pp.move).bottles
                .any { it.isEmpty },
            "move=${pp?.move}")
    }

    // v0.22 relay 4491-4503 empty-swap ping-pong: racks=3,
    // planner chose 4->1 purple x1 swap (all-lines-die, 2314),
    // then 1->4 purple x1 back, forever. Two consecutive
    // decisions with executor history + lastMove must not loop:
    // second move is neither the reverse nor another swap.
    run {
        val board = Board(listOf(
            Bottle(listOf(5, 5, 5, 6), capacity = 6),       // purple x3 pink
            Bottle(emptyList(), capacity = 6),
            Bottle(listOf(0, 16, 0, 7, 6), capacity = 6,   // brown slate brown green(key) pink
                keyLayer = 3),
            Bottle(listOf(2, 3, 2), capacity = 6),          // orange red orange
            Bottle(listOf(5), capacity = 6),                // purple
            Bottle(listOf(8, 6, 6, 6), capacity = 6),       // light-blue pink x3
            Bottle(listOf(1, 0, 8, 8), capacity = 6)))      // yellow brown light-blue x2
        val pp1 = Solver.planProgress(board, racks = 3)
        check("4491 ping-pong: first plan exists", pp1 != null)
        if (pp1 != null) {
            val after1 = Solver.apply(board, pp1.move)
            // Executor history: pre-move + verified post-move state.
            val history = setOf(board.canonical(), after1.canonical())
            val pp2 = Solver.planProgress(after1, history = history,
                racks = 3, lastMove = pp1.move)
            check("4491 ping-pong: second plan exists", pp2 != null,
                "first=${pp1.move}")
            check("4491 ping-pong: second move not reverse of first",
                pp2 != null && !(pp2.move.from == pp1.move.to &&
                    pp2.move.to == pp1.move.from),
                "first=${pp1.move} second=${pp2?.move} " +
                    "alts=${pp2?.alternatives?.map { it.move to it.score }}")
            check("4491 ping-pong: not swap-then-swap",
                pp2 != null && !(after1.canonical() == board.canonical() &&
                    Solver.apply(after1, pp2.move).canonical() ==
                        after1.canonical()),
                "first=${pp1.move} second=${pp2?.move}")
            // Direct: force the historical first swap 4->1, then
            // the next decision must not swap back 1->4.
            val swapped = Solver.apply(board, Move(4, 1, 1, 5))
            val ppB = Solver.planProgress(swapped,
                history = setOf(board.canonical(), swapped.canonical()),
                racks = 3, lastMove = Move(4, 1, 1, 5))
            check("4491 ping-pong: after 4->1 swap, not 1->4 back",
                ppB != null && !(ppB.move.from == 1 && ppB.move.to == 4),
                "move=${ppB?.move} alts=${ppB?.alternatives?.map { it.move to it.score }}")
            check("4491 ping-pong: after swap, real progress move",
                ppB != null && Solver.apply(swapped, ppB.move).canonical() !=
                    swapped.canonical(),
                "move=${ppB?.move}")
        }
    }

    // v0.23 relay 4584 v0.22 death board (cap 4, racks=3, key on
    // brown layer of bottle 2): v0.22 completed pink+purple first,
    // then green->empty exposed key consuming last empty, brown
    // key pour revealed rack onto no-empty board, died 4720.
    // Key-first: first move must dig toward key (green out of 2)
    // while completions remain as post-reveal escapes.
    run {
        val board = Board(listOf(
            Bottle(listOf(5, 5, 5, 6)),              // purple x3 pink
            Bottle(emptyList()),
            Bottle(listOf(0, 16, 0, 7), keyLayer = 2), // brown slate brown(key) green
            Bottle(listOf(2, 3, 2)),                 // orange red orange
            Bottle(listOf(5)),                       // purple
            Bottle(listOf(8, 6, 6, 6)),              // light-blue pink x3
            Bottle(listOf(1, 0, 8, 8))))             // yellow brown light-blue x2
        val pp = Solver.planProgress(board, setOf(6, 8, 2, 5), racks = 3,
            maxDepth = 12, beamWidth = 300, maxMillis = 600)
        // Analysis: green->empty first leaves zero legal moves
        // (brown key cannot pour onto light-blue top), so pink
        // completion sequence is forced first; planner must not
        // take the zero-mobility key expose.
        check("v23 death board: no zero-mobility key expose first",
            pp != null && pp.move.from != 2,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        // Synthetic key-first: key dig legal with mobility and a
        // completion available — dig key first under racks.
        val kb = Board(listOf(
            Bottle(listOf(5, 5, 5, 6)),
            Bottle(emptyList()),
            Bottle(listOf(0, 0, 7), keyLayer = 1),
            Bottle(listOf(6, 6, 6)),
            Bottle(listOf(7, 7)),
            Bottle(listOf(2, 3, 2))))
        val kpp = Solver.planProgress(kb, setOf(6), racks = 2,
            maxDepth = 12, beamWidth = 300, maxMillis = 600)
        check("v23 key-first synthetic: digs key before completion",
            kpp != null && kpp.move.from == 2,
            "move=${kpp?.move} alts=${kpp?.alternatives?.map { it.move to it.score }}")
    }
    // v0.23 self-play sim: hidden-layer scrambles, planner only
    // (no exact solver), reveal = replace UNKNOWN top with true
    // color on re-read. Reports solve rate; asserts floor.
    run {
        var solved = 0; var totalMoves = 0; val games = 24
        for (seed in 1..games) {
            val truth = scramble(6, 1, 36, seed = seed * 31)
            // Hide bottom layer of 3 non-empty bottles.
            var hidden = 0
            val masked = Board(truth.bottles.map { b ->
                if (hidden < 3 && b.layers.size >= 3) {
                    hidden++
                    b.copy(layers = listOf(UNKNOWN) + b.layers.drop(1))
                } else b
            })
            var board = masked
            val trueLayers = truth.bottles.map { it.layers }
            // Map masked bottle identity by index (no shuffling in sim).
            val history = HashSet<String>()
            var moves = 0
            while (!board.isGoal() && moves < 80) {
                // Reveal unknown tops from truth by matching multiset:
                // sim simplification — unknown top becomes the color
                // that keeps per-color totals at 4.
                if (board.bottles.any { it.top == UNKNOWN }) {
                    val counts = HashMap<Int, Int>()
                    for (b in board.bottles) for (c in b.layers)
                        if (c != UNKNOWN) counts[c] = (counts[c] ?: 0) + 1
                    val missing = (0 until 6).filter { (counts[it] ?: 0) < 4 }
                    var mi = 0
                    board = Board(board.bottles.map { b ->
                        if (b.top == UNKNOWN && mi < missing.size)
                            b.copy(layers = b.layers.dropLast(1) +
                                missing[mi++])
                        else b
                    })
                    if (board.bottles.any { it.top == UNKNOWN }) break
                }
                history.add(board.canonical())
                val pp = Solver.planProgress(board, history = history,
                    maxDepth = 12, beamWidth = 300, maxMillis = 600)
                    ?: break
                board = Solver.apply(board, pp.move)
                moves++
            }
            if (board.isGoal()) { solved++; totalMoves += moves }
        }
        println("v23 self-play hidden sim: solved $solved/$games" +
            if (solved > 0) " avgMoves=${totalMoves / solved}" else "")
        check("v23 self-play sim solve rate >= 50%", solved * 2 >= games,
            "solved=$solved/$games")
    }

    // v0.24 relay 6145 board (racks=1, covered=1, keys pink in
    // bottle 0 / green in bottle 2): v0.23 poured pink 9->2,
    // filling bottle 2 full over the buried green key; the
    // green-padlock cabinet never opened and the board died
    // game_no_moves 6288. Brown 1->5 into the last empty starts
    // a slate+brown completion chain (unlock triggers) but the
    // flat racks -4000 buried it. Planner must pick brown and
    // must not seal the key.
    run {
        val board = Board(listOf(
            Bottle(listOf(2, 5, 5), keyLayer = 1, keyColor = 6),
            Bottle(listOf(16, 0, 0, 0)),          // slate brown x3
            Bottle(listOf(5, 9, 6), keyLayer = 1, keyColor = 7),
            Bottle(listOf(4, 8, 2, 1)),           // forest lb orange yellow
            Bottle(listOf(1, 0, 16, 16)),         // yellow brown slate x2
            Bottle(emptyList()),
            Bottle(listOf(7, 7, 7)),              // green x3
            Bottle(listOf(3, 3, 3, 3)),           // red complete
            Bottle(listOf(5, 8, 16)),             // purple lb slate
            Bottle(listOf(4, 1, 9, 6)),           // forest yellow blue pink
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(listOf(9, 4, 7, 2)),           // blue forest green orange
            Bottle(listOf(11, 11, 11, 11))))      // magenta complete
        val pp = Solver.planProgress(board, racks = 1,
            maxDepth = 12, beamWidth = 300, maxMillis = 600)
        check("6145 key-seal: not pink 9->2 sealing green key",
            pp != null && !(pp.move.from == 9 && pp.move.to == 2),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("6145 key-seal: brown 1->5 completion chain wins",
            pp != null && pp.move.from == 1 && pp.move.to == 5,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
    }

    // v0.25 relay 6585 board: cabinet hallucinated as bottle 3
    // [orange,pink,orange,orange] tag=orange; pour 3->4 orange
    // x2 no-effect x3. With that pair forbidden (suspect pair),
    // planner must take the alternative 2->0 pink, not retry 3->4.
    run {
        val board = Board(listOf(
            Bottle(listOf(6, 6)),                       // pink x2
            Bottle(listOf(5, 5, 5, 5)),                 // purple done
            Bottle(listOf(1, 4, 6), keyLayer = 1, keyColor = 7),
            Bottle(listOf(2, 6, 2, 2), onlyColor = 2),  // cabinet fake
            Bottle(listOf(2)),                          // orange
            Bottle(listOf(16, 16, 16, 16)),
            Bottle(listOf(0, 0, 0, 0)),
            Bottle(listOf(3, 3, 3, 3)),
            Bottle(listOf(2, 17, 17, 17)),
            Bottle(listOf(2, 4, 7, 1)),
            Bottle(listOf(4, 7, 7), keyLayer = 0, keyColor = 6),
            Bottle(listOf(11, 11, 11)),
            Bottle(listOf(8, 8, 8, 8))))
        val pp = Solver.planProgress(board, racks = 1,
            forbidden = setOf(3 to 4),
            maxDepth = 12, beamWidth = 300, maxMillis = 600)
        check("6585 suspect-pair: alternative pink 2->0, not cabinet 3->4",
            pp != null && pp.move.from == 2 && pp.move.to == 0,
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
    }

    // v0.29 relay 7612-7672 L186 light-blue x3 ping-pong
    // 0->2, 2->0, 0->2: every progress move mobility/history
    // filtered, only empty-swap viable, reverse ban yielded.
    run {
        val board = Board(listOf(
            Bottle(listOf(8, 8, 8)),                    // light-blue x3
            Bottle(List(14) { 6 }, capacity = 15,
                onlyColor = 6, sinkOnly = true),        // pink sink
            Bottle(emptyList()),
            Bottle(listOf(5, 3, 6, 1)),                 // purple red pink yellow
            Bottle(listOf(6, 7, 7)),                    // pink green green
            Bottle(listOf(17, 1, 5, 5), keyLayer = 1, keyColor = 6),
            Bottle(listOf(4, 4, 4, 4))))                // blue done
        // Canonical jitter: sink cap16 + tag flip = same state.
        val jitter = Board(board.bottles.mapIndexed { i, b ->
            if (i == 1) b.copy(capacity = 16, onlyColor = null) else b })
        check("7672 canonical: sink cap/tag jitter same state",
            jitter.canonical() == board.canonical())
        // Simulate executor: history pre+post, lastMove passed.
        var cur = board; val hist = HashSet<String>()
        var last: Move? = null; val seq = ArrayList<Move>()
        repeat(3) {
            val pp = Solver.planProgress(cur, setOf(8, 5, 6, 4),
                history = hist, racks = 4, lastMove = last,
                maxDepth = 12, beamWidth = 300, maxMillis = 600)
            if (pp == null) return@repeat
            hist.add(cur.canonical()); seq.add(pp.move)
            cur = Solver.apply(cur, pp.move)
            hist.add(cur.canonical()); last = pp.move
        }
        check("7672 ping-pong: no reverse move in sequence",
            seq.zipWithNext().none { (a, b) ->
                b.from == a.to && b.to == a.from },
            "seq=$seq")
        check("7672 ping-pong: at most one empty-swap",
            seq.count { it.color == 8 && it.amount == 3 } <= 1,
            "seq=$seq")
    }


    // v0.31 Stage192 retrospective (relay 10790, before move25):
    // no-empty board, unknowns are magenta+slate by color totals
    // (actual 12=magenta, 6=slate). Agent chose 12->5 LB filling
    // bottle5 [orange,forest,LB,LB], sealing visible forest+
    // orange; death move29 game_no_moves. Exhaustive BFS: board
    // solvable under BOTH assignments; winning class is
    // consolidating LB onto the NON-FULL bottle6 (5->6 / 12->6),
    // preserving escape space. Colors: orange0 forest1 purple2
    // magenta3 brown4 green5 slate6 yellow7 light-blue8 red9
    // pink10 blue11. Bottle8 = purple clay cap10 x9.
    run {
        fun stage192(u6: Int, u12: Int) = Board(listOf(
            Bottle(listOf(0, 0, 4, 4)), Bottle(listOf(1, 1)),
            Bottle(listOf(2, 3, 4, 5)), Bottle(listOf(6, 6, 6)),
            Bottle(listOf(7, 7, 7, 7)), Bottle(listOf(0, 1, 8)),
            Bottle(listOf(u6, 8)), Bottle(listOf(9, 9, 9, 9)),
            Bottle(List(9) { 2 }, capacity = 10, onlyColor = 2,
                sinkOnly = true),
            Bottle(listOf(11, 11, 11, 11)),
            Bottle(listOf(10, 10, 10, 10)),
            Bottle(listOf(0, 5, 5, 5)), Bottle(listOf(u12, 1, 8)),
            Bottle(listOf(4, 8, 3, 3))))
        val unknown = stage192(UNKNOWN, UNKNOWN)
        val pp = Solver.planProgress(unknown,
            maxDepth = 12, beamWidth = 300, maxMillis = 2000)
        check("10790 Stage192 unknown: planner does NOT pick 12->5 (mixed seal)",
            pp != null && !(pp.move.from == 12 && pp.move.to == 5),
            "move=${pp?.move} alts=${pp?.alternatives?.map { it.move to it.score }}")
        check("10790 Stage192 unknown: picks 5->6 / 12->6 class (non-full LB)",
            pp != null && pp.move.to == 6 && pp.move.from in setOf(5, 12),
            "move=${pp?.move}")
        val sealAlt = pp?.alternatives?.firstOrNull {
            it.move.from == 12 && it.move.to == 5 }
        check("10790 Stage192: 12->5 priced far below chosen (900-coin class)",
            sealAlt == null || (pp != null && pp.score - sealAlt.score > 900),
            "chosen=${pp?.score} seal=${sealAlt?.score}")
        // Transition pricing unit: filling mixed bottle5 vs
        // consolidating onto non-full bottle6.
        val adjSeal = Solver.transitionAdjustment(unknown,
            Move(12, 5, 1, 8), Solver.apply(unknown, Move(12, 5, 1, 8)))
        val adjKeep = Solver.transitionAdjustment(unknown,
            Move(12, 6, 1, 8), Solver.apply(unknown, Move(12, 6, 1, 8)))
        check("10790 transition: mixed-fill seal << non-full consolidation",
            adjSeal < adjKeep - 1500, "seal=$adjSeal keep=$adjKeep")
        // Determinized variants: both assignments solvable, and
        // planner first move keeps the board solvable (exact
        // solver verifies the post-move board).
        for ((name, b) in listOf(
                "actual 6=slate 12=magenta" to stage192(6, 3),
                "swap 6=magenta 12=slate" to stage192(3, 6))) {
            val sol = Solver.solve(b, maxMillis = 10000)
            check("10790 determinized $name: board solvable",
                sol is SolveResult.Solved &&
                    Solver.replay(b, sol.moves).isGoal(),
                "result=$sol")
            val ppd = Solver.planProgress(b,
                maxDepth = 12, beamWidth = 300, maxMillis = 2000)
            val after = ppd?.let { Solver.apply(b, it.move) }
            val solAfter = after?.let { Solver.solve(it, maxMillis = 10000) }
            check("10790 determinized $name: planner first move keeps solvable",
                ppd != null && solAfter is SolveResult.Solved &&
                    Solver.replay(after, solAfter.moves).isGoal(),
                "move=${ppd?.move} after=$solAfter")
        }
        // Last-empty spend pricing unit (~900 coins): partial
        // group into the sole empty, no reveal/completion.
        val spendBoard = boardOf(listOf(0, 1), listOf(1, 1), emptyList())
        val spendMove = Move(0, 2, 1, 1)
        val adjSpend = Solver.transitionAdjustment(spendBoard,
            spendMove, Solver.apply(spendBoard, spendMove))
        check("v0.31 last-empty spend priced 900-class",
            adjSpend <= -800, "adj=$adjSpend")
        // relay12919 death: last empty spent move8 (slate,
        // warned), death spiral, unsolvable move19. Hard rule:
        // spending the last empty (no reveal, no completion
        // chain) loses to ANY safe alternative, however pretty.
        // Board: 0:[0,1] 1:[1] consolidate 0->1; 2:[2,3,3,3]
        // slate-class spend 2->3(empty); 4:[4,4,4,4] done.
        val hardBoard = Board(listOf(
            Bottle(listOf(0, 1)), Bottle(listOf(1)),
            Bottle(listOf(2, 3, 3, 3)), Bottle(emptyList()),
            Bottle(listOf(4, 4, 4, 4)), Bottle(listOf(0, 0, 2))))
        val ppHard = Solver.planProgress(hardBoard,
            maxDepth = 12, beamWidth = 300, maxMillis = 2000)
        check("12919 hard rule: planner does not spend last empty 2->3",
            ppHard != null && !(ppHard.move.from == 2 && ppHard.move.to == 3),
            "move=${ppHard?.move} alts=${ppHard?.alternatives?.map { it.move to it.score }}")

        // v0.32 crash guard: stale lastMove indices (11) on a
        // shrunk 7-bottle prompt board must not crash planning.
        val shrunk = Board(List(7) { Bottle(listOf(0, 1)) })
        val ppShrunk = Solver.planProgress(shrunk,
            lastMove = Move(11, 5, 0, 11),
            maxDepth = 8, beamWidth = 100, maxMillis = 1000)
        check("13300 stale lastMove indices: no crash",
            true, "plan=${ppShrunk?.move}")
    }


    // ---- v0.35 ice bottles (Level 200, relay 14167-14208) ----
    // Sonam: "One of them have to be solved for the ice to
    // break." v0.34 poured OUT of iced bottles (6->2 yellow,
    // 11->2 green): source never lifted, taps no-op. Frozen =
    // DESTINATION-ONLY; solve by pouring IN to complete a
    // partial single-color iced bottle -> cluster thaws.
    run {
        val ice = Board(listOf(
            Bottle(listOf(2, 7, 1, 1), frozen = true),   // 0 mixed full iced
            Bottle(listOf(16, 16), frozen = true),       // 1 slate x2 iced
            Bottle(listOf(2, 2), frozen = true),         // 2 orange x2 iced
            Bottle(listOf(16)),                          // 3 slate x1
            Bottle(listOf(3, 3, 3)),                     // 4
            Bottle(emptyList()),                         // 5 empty
            Bottle(emptyList(), frozen = true)))         // 6 empty iced
        val legal = Solver.legalMoves(ice)
        check("ice v0.35: frozen never source (relay 14167 pour-out banned)",
            legal.none { ice.bottles[it.from].frozen }, "legal=$legal")
        check("ice: matching pour into frozen partial allowed",
            legal.any { it.from == 3 && it.to == 1 }, "legal=$legal")
        check("ice: non-matching pour into frozen banned",
            legal.none { it.to == 1 && it.color != 16 } &&
                legal.none { it.to == 2 && it.color != 2 }, "legal=$legal")
        check("ice: pour into mixed frozen banned (traps group)",
            legal.none { it.to == 0 }, "legal=$legal")
        check("ice: pour into empty frozen allowed (commit/complete)",
            legal.any { it.from == 4 && it.to == 6 }, "legal=$legal")
        // Completing an iced bottle thaws all.
        val ice2 = Board(listOf(
            Bottle(listOf(16, 16, 16), frozen = true),
            Bottle(listOf(2, 7, 1, 1), frozen = true),
            Bottle(listOf(16)), Bottle(emptyList())))
        val thawed2 = Solver.apply(ice2, Move(2, 0, 1, 16))
        check("ice: completing iced bottle thaws all frozen",
            thawed2.bottles.none { it.frozen } &&
                thawed2.bottles[0].isComplete, "after=$thawed2")
        check("ice: thawsIce detects completing thaw only",
            Solver.thawsIce(ice2, Move(2, 0, 1, 16)) &&
                !Solver.thawsIce(ice, Move(3, 1, 1, 16)))
        // Completing a NON-frozen bottle does not thaw.
        val ice3 = Board(listOf(
            Bottle(listOf(16, 16), frozen = true),
            Bottle(listOf(3, 3, 3)), Bottle(listOf(3)),
            Bottle(emptyList())))
        val notThawed = Solver.apply(ice3, Move(2, 1, 1, 3))
        check("ice: completing non-frozen bottle does not thaw",
            notThawed.bottles[0].frozen && notThawed.bottles[1].isComplete)
        // Partial pour into frozen keeps cluster frozen.
        val partial = Solver.apply(ice, Move(3, 1, 1, 16))
        check("ice: partial pour in keeps frozen",
            partial.bottles.count { it.frozen } == 4 &&
                partial.bottles[1].layers == listOf(16, 16, 16))
        // Canonical / toString / goal semantics.
        check("ice: canonical includes frozen",
            Board(listOf(Bottle(listOf(1, 1), frozen = true))).canonical() !=
                Board(listOf(Bottle(listOf(1, 1)))).canonical())
        check("ice: canonical normalizes frozen on complete bottle",
            Board(listOf(Bottle(listOf(1, 1, 1, 1), frozen = true))).canonical() ==
                Board(listOf(Bottle(listOf(1, 1, 1, 1)))).canonical())
        check("ice: toString marks FROZEN",
            ice.toString().contains("FROZEN"), ice.toString())
        check("ice: frozen incomplete is not goal, frozen complete is",
            !Board(listOf(Bottle(listOf(1, 1), frozen = true),
                Bottle(emptyList()))).isGoal() &&
                Board(listOf(Bottle(listOf(1, 1, 1, 1), frozen = true),
                    Bottle(emptyList()))).isGoal())
        // Scoring: thaw >> non-thaw; closeness completion-only.
        check("ice: thaw transition bonus is unlock-class",
            Solver.transitionAdjustment(ice2, Move(2, 0, 1, 16), thawed2) > 2000.0,
            "adj=${Solver.transitionAdjustment(ice2, Move(2, 0, 1, 16), thawed2)}")
        check("ice: closeness x3 single > x2 single > mixed/empty=0",
            Solver.frozenSolveCloseness(Bottle(listOf(1, 1, 1), frozen = true)) >
                Solver.frozenSolveCloseness(Bottle(listOf(1, 1), frozen = true)) &&
                Solver.frozenSolveCloseness(Bottle(listOf(1, 1), frozen = true)) > 0.0 &&
                Solver.frozenSolveCloseness(
                    Bottle(listOf(2, 7, 1, 1), frozen = true)) == 0.0 &&
                Solver.frozenSolveCloseness(
                    Bottle(emptyList(), frozen = true)) == 0.0)
        // True L200 board: planner FIRST move pours INTO an iced
        // partial (slate 0->7), never out of frozen; thaws by
        // completing slate (uncover bottle4 slate via empties).
        var l200 = Board(listOf(
            Bottle(listOf(3, 1, 0, 16)), Bottle(listOf(0, 6, 0, 4)),
            Bottle(), Bottle(),
            Bottle(listOf(6, 16, 4, 6)), Bottle(listOf(4, 3, 5, 4)),
            Bottle(listOf(2, 7, 1, 1), frozen = true),
            Bottle(listOf(16, 16), frozen = true),
            Bottle(listOf(0, 5, 5, 2), frozen = true),
            Bottle(listOf(3, 7, 6, 7), frozen = true),
            Bottle(listOf(2, 2), frozen = true),
            Bottle(listOf(1, 3, 5, 7), frozen = true)))
        val hist200 = HashSet<String>(); var last200: Move? = null
        var thawMoveIdx = -1; var firstMove: Move? = null
        var everFrozenSource = false
        for (i in 0 until 8) {
            val pp = Solver.planProgress(l200, history = hist200,
                lastMove = last200) ?: break
            if (i == 0) firstMove = pp.move
            if (l200.bottles[pp.move.from].frozen) everFrozenSource = true
            hist200.add(l200.canonical())
            val wasFrozen = l200.bottles.any { it.frozen }
            l200 = Solver.apply(l200, pp.move); last200 = pp.move
            if (wasFrozen && l200.bottles.none { it.frozen }) {
                thawMoveIdx = i; break
            }
        }
        check("ice L200 v0.35: planner first move pours INTO iced partial",
            firstMove != null && firstMove.to in 6..11 &&
                !Board(listOf(Bottle(listOf(2, 7, 1, 1), frozen = true)))
                    .bottles[0].isSingleColor &&
                firstMove.color == 16,
            "first=$firstMove")
        check("ice L200 v0.35: never frozen source in thaw line",
            !everFrozenSource)
        check("ice L200 v0.35: planner thaws cluster within 8 moves",
            thawMoveIdx in 0..7, "thawMoveIdx=$thawMoveIdx board=$l200")
        // Exact solver: frozen source ban + thaw transition.
        expectSolved("ice: exact solve completes iced then normal", Board(listOf(
            Bottle(listOf(0, 0, 0), frozen = true),
            Bottle(listOf(1, 1, 1), frozen = true),
            Bottle(listOf(0)), Bottle(listOf(1)),
            Bottle(emptyList()))))
    }

    // v0.37 destination-blocked endgame rescue (relay 16356).
    // Colors: Y=0 R=1 B=2 O=3 Br=4 P=5 Sl=6 Pk=7 M=8 LB=9 F=10.
    // Final dead board (bottom->top); exact NoSolution.
    run {
        fun relayBoard(b4: Bottle, b5: Bottle, b12: Bottle) = Board(listOf(
            Bottle(listOf(0, 1, 1)), Bottle(listOf(2, 2, 2, 2)),
            Bottle(listOf(3, 4, 3, 5)), Bottle(listOf(5, 0, 6, 7)),
            b4, b5,
            Bottle(listOf(8, 8, 8, 8)), Bottle(listOf(0, 4, 4, 4)),
            Bottle(listOf(9, 9, 9)), Bottle(listOf(7, 7, 6, 6)),
            Bottle(listOf(7, 1, 1)), Bottle(listOf(9, 10, 0, 3)),
            b12))
        val dead = relayBoard(Bottle(listOf(5, 5)),
            Bottle(listOf(6, 3)), Bottle(listOf(10, 10, 10)))
        check("v0.37 relay16356 dead board: exact NoSolution",
            Solver.solve(dead) is SolveResult.NoSolution)
        // Board before move 20 (reverse 5->4 purple, 4->12 forest
        // x3): solvable, exact first move 2->5 purple into bottle5.
        val pre20 = relayBoard(Bottle(listOf(5, 10, 10, 10)),
            Bottle(listOf(6, 3, 5)), Bottle())
        val pre20Solve = Solver.solve(pre20)
        check("v0.37 pre-move20 board: exact Solved, first 2->5",
            pre20Solve is SolveResult.Solved &&
                pre20Solve.moves.firstOrNull() == Move(2, 5, 1, 5),
            "result=$pre20Solve")
        check("v0.37 spendsLastEmpty: 4->12 forest true, 2->5 false",
            Solver.spendsLastEmptyNonCompleting(pre20, Move(4, 12, 3, 10)) &&
                !Solver.spendsLastEmptyNonCompleting(pre20, Move(2, 5, 1, 5)))
        // Bottle 5 destination-blocked in the model, both variants:
        // (a) tag=slate misread (slate present in contents, so the
        // old tagSoftReason never fired); (b) capacity read as 3.
        val variants = listOf(
            "tag=slate" to relayBoard(Bottle(listOf(5, 10, 10, 10)),
                Bottle(listOf(6, 3, 5), onlyColor = 6), Bottle()),
            "capacity=3" to relayBoard(Bottle(listOf(5, 10, 10, 10)),
                Bottle(listOf(6, 3, 5), capacity = 3), Bottle()))
        for ((name, hard) in variants) {
            val pp = Solver.planProgress(hard)
            check("v0.37 hard planner ($name): chosen move is dying " +
                    "(last-empty spend or all-lines-die)",
                pp != null &&
                    (Solver.spendsLastEmptyNonCompleting(hard, pp.move) ||
                        pp.allLinesDie),
                "chosen=${pp?.move} allLinesDie=${pp?.allLinesDie}")
            val trial = Solver.relaxedDestinationTrial(hard)
            check("v0.37 relaxed trial ($name): accepts 2->5 into " +
                    "blocked bottle 5, exact surviving line",
                trial != null && trial.move == Move(2, 5, 1, 5) &&
                    trial.blockedBottle == 5 && trial.exact &&
                    trial.blockedReason.contains("bottle 5"),
                "trial=$trial")
            // A rejected trial is learned/excluded: with the pair
            // forbidden (suspect pair), no trial is re-proposed.
            check("v0.37 relaxed trial ($name): forbidden pair, no retry",
                Solver.relaxedDestinationTrial(hard,
                    forbidden = setOf(2 to 5)) == null)
        }
        // Genuinely dead board with a real tag: relaxed line also
        // dies (exact NoSolution), acceptance gate holds — no trial.
        val deadTagged = relayBoard(Bottle(listOf(5, 5)),
            Bottle(listOf(6, 3), onlyColor = 6), Bottle(listOf(10, 10, 10)))
        check("v0.37 dead+real tag: relaxed exact NoSolution",
            Solver.solve(Solver.relaxedDestinationBoard(deadTagged))
                is SolveResult.NoSolution)
        check("v0.37 dead+real tag: no relaxed trial",
            Solver.relaxedDestinationTrial(deadTagged) == null)
        // Irrelevant tag elsewhere: relaxed first move (2->5) does
        // not pour into a blocked bottle — no trial.
        val irrelevantTag = Board(pre20.bottles.mapIndexed { i, b ->
            if (i == 0) b.copy(onlyColor = 0) else b })
        check("v0.37 irrelevant tag: no relaxed trial",
            Solver.relaxedDestinationTrial(irrelevantTag) == null)
        // Relaxation scope: sink tag/capacity pinned, tall capacity
        // kept, locked untouched; normal tag dropped, cap<4 -> 4.
        val scope = Solver.relaxedDestinationBoard(Board(listOf(
            Bottle(listOf(1, 1), capacity = 16, onlyColor = 1,
                sinkOnly = true),
            Bottle(listOf(2, 2), capacity = 6),
            Bottle(listOf(3), capacity = 3, onlyColor = 4, locked = true),
            Bottle(listOf(5, 6, 5), capacity = 3, onlyColor = 6),
            Bottle(listOf(7), frozen = true))))
        check("v0.37 relaxed scope: sink/tall/locked kept, tag+cap relaxed",
            scope.bottles[0].onlyColor == 1 &&
                scope.bottles[0].capacity == 16 &&
                scope.bottles[1].capacity == 6 &&
                scope.bottles[2].onlyColor == 4 &&
                scope.bottles[2].capacity == 3 &&
                scope.bottles[3].onlyColor == null &&
                scope.bottles[3].capacity == 4 &&
                scope.bottles[4].frozen)
    }

    // ---- v0.44: lift-frame tag rejection must learn (relay
    // 22263-22310). Trial 4->0 brown into tag=pink bottle was
    // rejected, attempt-2 lift check replanned WITHOUT learning,
    // same trial re-proposed 3x, state-loop stop. Learning is
    // shared (Solver.learnTrialRejection) across both paths. ----
    run {
        // Board at relay 22259 (brown=0, pink=6, purple=5, red=3;
        // other ids arbitrary distinct, -1 = hidden).
        val board = Board(listOf(
            Bottle(listOf(6, 20, 0), onlyColor = 6),
            Bottle(listOf(-1, 3, 3, 3)),
            Bottle(listOf(21, 21)),
            Bottle(),
            Bottle(listOf(-1, -1, -1, 0)),
            Bottle(listOf(22, 22, 11, 23), onlyColor = 24),
            Bottle(listOf(25, 25, 11, 10)),
            Bottle(listOf(26, 26, 26, 26)),
            Bottle(listOf(-1, 24, 24)),
            Bottle(listOf(5, 11, 5, 5)),
            Bottle(listOf(10, 10, 25, 25)),
            Bottle(listOf(22, 23, 24, 6)),
            Bottle(listOf(0, 6, 24, 11), onlyColor = 0),
            Bottle(listOf(3, 22, 10, 6))))
        val trial = Move(4, 0, 1, 0)
        val rejected = HashSet<Triple<List<Int>, List<Int>, Int>>()
        check("v0.44 trial not rejected before learning",
            !Solver.isTrialRejected(rejected, board, trial))
        Solver.learnTrialRejection(rejected, board, trial)
        check("v0.44 lift-frame rejection learned: same trial excluded",
            Solver.isTrialRejected(rejected, board, trial))
        check("v0.44 learning is exact: other color/pair not excluded",
            !Solver.isTrialRejected(rejected, board, Move(4, 0, 1, 6)) &&
                !Solver.isTrialRejected(rejected, board, Move(12, 3, 1, 0)))
        // Executor fallback contract: a re-proposed rejected trial
        // is refused, and with the pair forbidden the solver does
        // not re-propose it either (v0.37 board).
        check("v0.44 forbidden pair: solver never re-proposes trial",
            Solver.relaxedDestinationTrial(board,
                forbidden = setOf(4 to 0))?.move != trial)
    }

    // ---- v0.38: L209 cabinets — visible death is unproven ----
    // Relay 17591 board: 11 bottles, racks=2 (purple/blue
    // cabinets), no empty, exact visible NoSolution. Planner
    // must pour progress (green 0->10 exposes orange for the
    // orange tag), never seal purple target (red 7->4/4->7),
    // and all-lines-die must not be "proven" with racks.
    run {
        val b209 = Board(listOf(
            Bottle(listOf(6, 17, 2, 7)), Bottle(listOf(5, 5, 17, 8)),
            Bottle(listOf(2, 4), onlyColor = 2),
            Bottle(listOf(16, 17, 4, 0)), Bottle(listOf(3, 7, 3)),
            Bottle(listOf(0, 16)),
            Bottle(listOf(127, 7, 0), keyLayer = 1, keyColor = 4),
            Bottle(listOf(3, 5, 3)), Bottle(listOf(11, 11, 11, 11)),
            Bottle(listOf(1, 4, 16, 17)), Bottle(listOf(127, 6, 7))))
        check("v0.38 L209 visible board exact NoSolution",
            Solver.solve(b209) is SolveResult.NoSolution)
        check("v0.38 canProveDead: racks/unknown/locked block proof",
            !Solver.canProveDead(b209, racks = 2) &&
                Solver.canProveDead(b209, racks = 0) &&
                !Solver.canProveDead(Board(listOf(
                    Bottle(listOf(UNKNOWN, 1))))) &&
                !Solver.canProveDead(Board(listOf(
                    Bottle(listOf(1), locked = true)))))
        val pp = Solver.planProgress(b209, setOf(5, 4), racks = 2)
        check("v0.38 L209 planner progress green 0->10, death unproven",
            pp != null && pp.move == Move(0, 10, 1, 7) &&
                !pp.provenAllLinesDie,
            "move=${pp?.move} all=${pp?.allLinesDie} " +
                "proven=${pp?.provenAllLinesDie} alts=${pp?.alternatives}")
        val pp0 = Solver.planProgress(b209, setOf(5, 4), racks = 0)
        check("v0.38 L209 racks=0 control: all-lines-die is proven",
            pp0 != null && pp0.provenAllLinesDie,
            "move=${pp0?.move} proven=${pp0?.provenAllLinesDie}")
    }

    // ---- v0.39: terminal pour gate (relay 17703-17714) ----
    // 15-bottle board, racks=0, hidden "?" layers, no empty.
    // Only legal moves: hue162 6->10 / 8->10, both fill bottle
    // 10 and leave zero known legal moves. v0.38 poured 6->10
    // (death "unproven" due to unknowns) and the game showed
    // No Available Moves. isTerminalPour must flag both.
    run {
        val b17703 = Board(listOf(
            Bottle(listOf(3, 17, 3, 1)), Bottle(listOf(2, 3, 4, 1)),
            Bottle(listOf(4, 4), onlyColor = 4),
            Bottle(listOf(0, 7, 16, 16)), Bottle(listOf(7, 8, 3, 11)),
            Bottle(listOf(UNKNOWN, 17, UNKNOWN, 11)),
            Bottle(listOf(UNKNOWN, 17, UNKNOWN, 127)),
            Bottle(listOf(UNKNOWN, 8)),
            Bottle(listOf(UNKNOWN, 0, UNKNOWN, 127)),
            Bottle(listOf(6, 11, 2)), Bottle(listOf(1, 1, 127)),
            Bottle(listOf(8, 0)), Bottle(listOf(5, 5, 5, 5)),
            Bottle(listOf(0, 2, 2, 17)), Bottle(listOf(7, 6, 6, 6))))
        check("v0.39 relay17703 hue162 6->10 is terminal pour",
            Solver.isTerminalPour(b17703, Move(6, 10, 1, 127)))
        check("v0.39 relay17703 hue162 8->10 is terminal pour",
            Solver.isTerminalPour(b17703, Move(8, 10, 1, 127)))
        // Completing pour is never terminal (unlock transition),
        // even with no legal move after it.
        val completing = Board(listOf(
            Bottle(listOf(5, 5, 5)), Bottle(listOf(5)),
            Bottle(listOf(1, 2))))
        check("v0.39 completing pour not terminal",
            !Solver.isTerminalPour(completing, Move(1, 0, 1, 5)))
        // Reveal pour leaving a known legal move is not terminal.
        val reveal = Board(listOf(
            Bottle(listOf(UNKNOWN, 6)), Bottle(listOf(7, 6, 6)),
            Bottle(listOf(2)), Bottle(listOf(3, 2))))
        check("v0.39 reveal with legal move after not terminal",
            !Solver.isTerminalPour(reveal, Move(0, 1, 1, 6)))
        // Empty-swap-only after-state is not terminal (game
        // allows the swap; no No-Moves popup).
        val swapOnly = Board(listOf(
            Bottle(listOf(2, 2)), Bottle(listOf(1, 1)), Bottle()))
        check("v0.39 empty-swap after-state not terminal",
            !Solver.isTerminalPour(swapOnly, Move(0, 2, 2, 2)))
    }

    // ---- v0.40: fresh-board reveal escape (relay 19002-19041) ----
    // Fresh 10-bottle board, 2 locked, 3 frozen, no empty, nothing
    // completed. Only legal move: orange 4->1, uncovering a hidden
    // layer in bottle 4. Model after-state has zero known legal
    // moves, so v0.39's terminal-pour gate stopped the agent at
    // zero moves (rescue aborted, agent_stuck 19041) without ever
    // playing the level's opening reveal.
    // Colors: pink0 slate1 green2 orange3 blue4 yellow5
    // light-blue6 purple7 forest8 brown9.
    run {
        val b19041 = Board(listOf(
            Bottle(listOf(0, UNKNOWN, 1)), Bottle(listOf(2, 3)),
            Bottle(listOf(3, 4, 5, 5)),
            Bottle(listOf(6, UNKNOWN, 7)),
            Bottle(listOf(8, UNKNOWN, UNKNOWN, 3)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN),
                locked = true),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN),
                locked = true),
            Bottle(listOf(7, 1, 7, 2), frozen = true),
            Bottle(listOf(4, 4, 4), frozen = true),
            Bottle(listOf(9, 6, 0, 8), frozen = true)))
        check("v0.40 relay19041 only legal move is orange 4->1",
            Solver.legalMoves(b19041) == listOf(Move(4, 1, 1, 3)),
            "moves=${Solver.legalMoves(b19041)}")
        check("v0.40 relay19041 pour is terminal in model",
            Solver.isTerminalPour(b19041, Move(4, 1, 1, 3)))
        check("v0.40 fresh board: reveal escape pours it",
            Solver.freshRevealEscape(b19041, Move(4, 1, 1, 3), 0))
        check("v0.40 mid-level control: no escape after moves made",
            !Solver.freshRevealEscape(b19041, Move(4, 1, 1, 3), 3))
        // Completed bottle present = not a fresh board (resumed
        // mid-level): v0.39 gate still applies.
        val resumed = Board(b19041.bottles.mapIndexed { i, b ->
            if (i == 8) Bottle(listOf(4, 4, 4, 4), frozen = true)
            else b })
        check("v0.40 resumed-board control: completed bottle, no escape",
            !Solver.freshRevealEscape(resumed, Move(4, 1, 1, 3), 0))
    }

    // v0.41 (relay 19045-19153, Level 211): structural death.
    // After forced blue completion thawed the ice, every line
    // was brown consolidations dying in 2 pours; "?" layers sat
    // under yellow/purple/red tops that never move and no line
    // completed a bottle to unlock a sack. Planner called it
    // "death unproven, progress pour", poured 7->1, terminal
    // gate spent UNDO, replayed 7->1, then RESHUFFLE/ADD_BOTTLE.
    // Colors: brown0 pink1 slate2 forest3 purple4 green5 red6
    // light-blue7 blue8 yellow9 orange10.
    run {
        val dead211 = Board(listOf(
            Bottle(listOf(1, UNKNOWN, UNKNOWN, 9)),
            Bottle(listOf(2, 0)),
            Bottle(listOf(3, 0)),
            Bottle(listOf(0, UNKNOWN, 4)),
            Bottle(listOf(5, UNKNOWN, UNKNOWN, 6)),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(listOf(1, 7, 1, 0)),
            Bottle(listOf(8, 8, 8, 8)),
            Bottle(listOf(9, 1, 10, 7))))
        check("v0.41 relay19065 board is structurally dead",
            Solver.isStructurallyDead(dead211))
        check("v0.41 racks keep death unproven (v0.38 control)",
            !Solver.isStructurallyDead(dead211, racks = 1))
        val pp = Solver.planProgress(dead211)
        check("v0.41 planner proves all-lines-die on dead211",
            pp?.provenAllLinesDie == true,
            "pp allLinesDie=${pp?.allLinesDie} proven=${pp?.provenAllLinesDie}")
        // Pre-completion board: blue line completes + thaws.
        val ice211 = Board(listOf(
            Bottle(listOf(1, UNKNOWN, UNKNOWN, 9)),
            Bottle(listOf(2, UNKNOWN, 8)),
            Bottle(listOf(3, 0, 8)),
            Bottle(listOf(0, UNKNOWN, 4)),
            Bottle(listOf(5, UNKNOWN, UNKNOWN, 6)),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(List(4) { UNKNOWN }, locked = true),
            Bottle(listOf(1, 7, 1, 0), frozen = true),
            Bottle(listOf(8, 8), frozen = true),
            Bottle(listOf(9, 1, 10, 7), frozen = true)))
        check("v0.41 ice board not structurally dead (thaw line)",
            !Solver.isStructurallyDead(ice211))
        // Reveal control: a line uncovers a hidden layer.
        val reveal = Board(listOf(
            Bottle(listOf(5, UNKNOWN, 7)),
            Bottle(listOf(7)),
            Bottle(listOf(8, 8, 8, 8))))
        check("v0.41 reveal line keeps death unproven",
            !Solver.isStructurallyDead(reveal))
        // Unknown already on top: pending reveal, unproven.
        val pending = Board(listOf(
            Bottle(listOf(5, UNKNOWN)),
            Bottle(listOf(7, 7, 7)),
            Bottle(listOf(8, 8, 8, 8))))
        check("v0.41 unknown top keeps death unproven",
            !Solver.isStructurallyDead(pending))
    }

    run {
        // v0.42 (relay 20083-20128, Dec 29): lift-check frame read
        // the lifted source bottle0 [brown,red,red] as
        // [brown,red,red,red] — phantom duplicate top layer, rest
        // identical. Aborting as "board changed" oscillated into
        // state-loop x4 + 1500-coin extreme rescue.
        // Ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6
        // green7 light-blue8 slate16 forest17.
        val planned42 = Board(listOf(
            Bottle(listOf(0, 3, 3)), Bottle(),
            Bottle(listOf(8, 2, 8, 2)), Bottle(listOf(17, 17, 17, 17)),
            Bottle(listOf(3, 3, 8, 8)), Bottle(listOf(UNKNOWN, 7, 7, 7)),
            Bottle(listOf(5, 5, 5)), Bottle(listOf(7, 5, 2, 2)),
            Bottle(listOf(0, 0)), Bottle(listOf(16, 16, 16, 16)),
            Bottle(listOf(1, 1, 1, 1)), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(6, 6, 6, 6))))
        val phantom42 = Board(planned42.bottles.mapIndexed { i, b ->
            if (i == 0) Bottle(listOf(0, 3, 3, 3)) else b })
        check("v0.42 phantom extra top layer is lift artifact",
            Solver.isLiftReadArtifact(planned42, phantom42, planned42.bottles[0]))
        check("v0.42 planned-phantom vs real frame is lift artifact",
            Solver.isLiftReadArtifact(phantom42, planned42, phantom42.bottles[0]))
        check("v0.42 identical frame is not artifact",
            !Solver.isLiftReadArtifact(planned42, planned42, planned42.bottles[0]))
        // Control: a real manual pour 0->1 redx2 changes two bottles.
        val poured42 = Board(planned42.bottles.mapIndexed { i, b ->
            when (i) { 0 -> Bottle(listOf(0)); 1 -> Bottle(listOf(3, 3)); else -> b } })
        check("v0.42 real pour is not artifact",
            !Solver.isLiftReadArtifact(planned42, poured42, planned42.bottles[0]))
        // Control: extra layer of a different color is not artifact.
        val wrongColor42 = Board(planned42.bottles.mapIndexed { i, b ->
            if (i == 0) Bottle(listOf(0, 3, 3, 2)) else b })
        check("v0.42 wrong-color extra layer is not artifact",
            !Solver.isLiftReadArtifact(planned42, wrongColor42, planned42.bottles[0]))
        // v0.47 (relay 27512-27517, 27596-27605, 27648-27657):
        // raised source undetected in lift frame — planned minus
        // source exactly. Previously heal-down + "board changed"
        // abort, or 7 settle attempts (~10s) then inconclusive.
        val missing47 = Board(planned42.bottles.drop(1))
        check("v0.47 source missing, rest identical, is lifted",
            Solver.isLiftSourceMissing(planned42, missing47, planned42.bottles[0]))
        check("v0.47 identical frame is not source-missing",
            !Solver.isLiftSourceMissing(planned42, planned42, planned42.bottles[0]))
        // Control: a different bottle missing is not source-missing.
        val otherMissing47 = Board(planned42.bottles.drop(1).dropLast(1) +
            planned42.bottles[0])
        check("v0.47 other bottle missing is not source-missing",
            !Solver.isLiftSourceMissing(planned42, otherMissing47,
                planned42.bottles[0]))
        // Control: source missing AND another bottle changed (real
        // manual pour while source raised) is not source-missing.
        val changed47 = Board(missing47.bottles.mapIndexed { i, b ->
            if (i == 0) Bottle(listOf(3, 3)) else b })
        check("v0.47 source missing plus change is not source-missing",
            !Solver.isLiftSourceMissing(planned42, changed47,
                planned42.bottles[0]))
        // v0.51 (relay 30853-30917, Dec 29): lifted source bottle6
        // [yellow,red,red,red] read merged with the rack-cabinet
        // bottle above it as 9 layers [yellow,red,red,red,?,
        // red,red,red,red], rest identical. "Board changed" abort
        // + pendingReading=phantom oscillated real<->phantom into
        // state-loop x4 and stopped a progressing board.
        // Board = relay 30866; phantom frame = relay 30874.
        val planned51 = Board(listOf(
            Bottle(listOf(11, 11, 11, 11)), Bottle(),
            Bottle(listOf(16, 16, 16, 16)),
            Bottle(listOf(2, UNKNOWN, UNKNOWN, 4)),
            Bottle(listOf(7, 7, 7, 7)), Bottle(listOf(3, 17)),
            Bottle(listOf(1, 3, 3, 3)), Bottle(listOf(8, 1)),
            Bottle(listOf(162, 2, 5, 4))))
        val phantom51 = Board(planned51.bottles.mapIndexed { i, b ->
            if (i == 6) Bottle(listOf(1, 3, 3, 3, UNKNOWN, 3, 3, 3, 3),
                capacity = 9) else b })
        check("v0.51 merged-cabinet lift frame is artifact",
            Solver.isLiftReadArtifact(planned51, phantom51,
                planned51.bottles[6]))
        // Symmetric: phantom became the planned board, next tap
        // (source bottle3, not the phantom bottle) reads real.
        check("v0.51 phantom planned vs real frame is artifact",
            Solver.isLiftReadArtifact(phantom51, planned51,
                phantom51.bottles[3]))
        // Control: real manual pour 6->1 redx3 changes two bottles.
        val poured51 = Board(planned51.bottles.mapIndexed { i, b ->
            when (i) { 6 -> Bottle(listOf(1))
                1 -> Bottle(listOf(3, 3, 3)); else -> b } })
        check("v0.51 real pour is not artifact",
            !Solver.isLiftReadArtifact(planned51, poured51,
                planned51.bottles[6]))
        // Control: merged read PLUS another bottle changed is not
        // artifact (manual move during lift must still abort).
        val mergedPlus51 = Board(phantom51.bottles.mapIndexed { i, b ->
            if (i == 7) Bottle(listOf(8)) else b })
        check("v0.51 merged plus other change is not artifact",
            !Solver.isLiftReadArtifact(planned51, mergedPlus51,
                planned51.bottles[6]))
        // Control: non-prefix rewrite of one bottle is not artifact.
        val rewritten51 = Board(planned51.bottles.mapIndexed { i, b ->
            if (i == 6) Bottle(listOf(1, 3, 4, 4, 4, 4),
                capacity = 9) else b })
        check("v0.51 non-prefix rewrite is not artifact",
            !Solver.isLiftReadArtifact(planned51, rewritten51,
                planned51.bottles[6]))
        liftArtifact57Tests()
        liftArtifact67Tests()
        // v0.48 (relay 26846): sealing a mixed bottle while
        // freeing the source must price far below consolidating
        // onto a non-full same-top bottle, racks still locked.
        // green7 yellow1 pink6; dst0 [7,1,7] top7 free1,
        // src1 [7] frees, alt2 [7,7] non-full, locked sack.
        val seal48 = Board(listOf(
            Bottle(listOf(7, 1, 7)), Bottle(listOf(7)),
            Bottle(listOf(7, 7)), Bottle(listOf(6, 6, 6)),
            Bottle(listOf(-1, -1, -1, -1), locked = true,
                unlockColor = 6)))
        val sealMove48 = Move(1, 0, 1, 7)
        val altMove48 = Move(1, 2, 1, 7)
        val sealAdj48 = Solver.transitionAdjustment(seal48,
            sealMove48, Solver.apply(seal48, sealMove48))
        val altAdj48 = Solver.transitionAdjustment(seal48,
            altMove48, Solver.apply(seal48, altMove48))
        check("v0.48 seal+free << non-full consolidation (racks)",
            sealAdj48 < altAdj48 - 700.0,
            "seal=$sealAdj48 alt=$altAdj48")
        check("v0.48 full mixed state priced heavily",
            Solver.boardScore(Solver.apply(seal48, sealMove48)) <
                Solver.boardScore(Solver.apply(seal48, altMove48)) - 300.0)
    }

    run {
        // v0.45 (relay 24783-24805, Dec 29): sack-target completion
        // deeper than the first move got no surviving credit. Board
        // after hue completion: one empty (6), pink x3 in 11, last
        // pink under magenta in red-tag bottle 10, covered sacks
        // with unlock targets red/orange/pink. Winning pour is
        // 10->6 magenta, exposing pink; 10->11 then completes pink
        // and presumably unlocks a sack — but the visible board
        // then has zero legal moves, so the line scored peak-3000
        // "all lines die" (-3329) and lost to 13->6 green into the
        // last empty (-2502), which completed green (unlocks
        // nothing) and died game_no_moves 24805.
        // Ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6
        // green7 light-blue8 magenta9 slate16 forest17 hue127.
        val sackBoard = Board(listOf(
            Bottle(listOf(0, 0)),
            Bottle(listOf(8, 7, 7, 7)),
            Bottle(listOf(5, 5, 5, 5)),
            Bottle(List(4) { UNKNOWN }, locked = true, unlockColor = 3),
            Bottle(List(4) { UNKNOWN }, locked = true, unlockColor = 2),
            Bottle(List(4) { UNKNOWN }, locked = true, unlockColor = 6),
            Bottle(),
            Bottle(listOf(16, 16, 16, 16)),
            Bottle(listOf(17, 17, 17, 17)),
            Bottle(listOf(127, 127, 127, 127)),
            Bottle(listOf(3, 6, 9), onlyColor = 3),
            Bottle(listOf(6, 6, 6)),
            Bottle(listOf(1, 2, 2, 2)),
            Bottle(listOf(9, 9, 1, 7), onlyColor = 9),
            Bottle(listOf(4, 4, 4, 4))))
        val pp45 = Solver.planProgress(sackBoard)
        check("v0.45 relay24783 planner exposes sack-target pink 10->6",
            pp45?.move?.from == 10 && pp45.move.to == 6,
            "move=${pp45?.move} score=${pp45?.score}")
        check("v0.45 sack-completion line is not all-lines-die",
            pp45?.allLinesDie == false,
            "allLinesDie=${pp45?.allLinesDie}")
        check("v0.45 reason names sack-target exposure",
            pp45?.alternatives?.firstOrNull()?.reasons
                ?.any { it.contains("sack-target") } == true,
            "reasons=${pp45?.alternatives?.firstOrNull()?.reasons}")
        // Control: same board with NO sack unlock targets read —
        // the pink completion unlocks nothing, so the old green
        // consolidation choice stands (no blanket magenta bias).
        val noSack = Board(sackBoard.bottles.map {
            if (it.locked) it.copy(unlockColor = null) else it })
        val pp45c = Solver.planProgress(noSack)
        check("v0.45 control: no sack targets, green 13->6 still wins",
            pp45c?.move?.from == 13 && pp45c.move.to == 6,
            "move=${pp45c?.move} score=${pp45c?.score}")
    }

    run {
        // v0.49 picking improvements.
        // Effective mobility: same group into 2 empties = 1 option;
        // whole single-color into empty (swap) = 0.
        val mob = boardOf(listOf(0, 1), listOf(2, 2), emptyList(), emptyList())
        check("v0.49 effectiveMobility dedupes empties, drops swap",
            Solver.effectiveMobility(mob, Solver.legalMoves(mob, true)) == 1,
            "eff=${Solver.effectiveMobility(mob, Solver.legalMoves(mob, true))} raw=${Solver.legalMoves(mob, true).size}")
        // Exposed top: pouring 0 off [2,0,0] onto [0] exposes 2 with
        // a matching [2,2] destination; pouring 1 off [3,1,1] onto
        // [1] exposes stranded 3 (no empty, no 3-top). Usable
        // exposure must outscore stranded by a wide margin.
        val exp = boardOf(listOf(2, 0, 0), listOf(0, 0), listOf(2, 2),
            listOf(3, 1, 1), listOf(1, 1), listOf(4, 4, 4, 4))
        val adjUsable = Solver.transitionAdjustment(exp, Move(0, 1, 2, 0),
            Solver.apply(exp, Move(0, 1, 2, 0)))
        val adjStranded = Solver.transitionAdjustment(exp, Move(3, 4, 2, 1),
            Solver.apply(exp, Move(3, 4, 2, 1)))
        check("v0.49 exposed usable >> exposed stranded",
            adjUsable > adjStranded + 400.0,
            "usable=$adjUsable stranded=$adjStranded")
        val ppExp = Solver.planProgress(exp)
        check("v0.49 planner picks usable-exposure pour 0->1",
            ppExp?.move?.from == 0 && ppExp.move.to == 1,
            "move=${ppExp?.move}")
        // Reveal EV: empty landing is not a match. Same reveal pour,
        // board with matching tops for the hidden pool vs empty-only.
        val revMatch = Board(listOf(
            Bottle(listOf(UNKNOWN, 0)), Bottle(listOf(0, 0)),
            Bottle(listOf(1, 1)), Bottle(listOf(2, 2)), Bottle()))
        val revEmpty = Board(listOf(
            Bottle(listOf(UNKNOWN, 0)), Bottle(listOf(0, 0)),
            Bottle(listOf(1, 1, 1, 1)), Bottle(listOf(2, 2, 2, 2)), Bottle()))
        val adjMatch = Solver.transitionAdjustment(revMatch, Move(0, 1, 1, 0),
            Solver.apply(revMatch, Move(0, 1, 1, 0)))
        val adjEmpty = Solver.transitionAdjustment(revEmpty, Move(0, 1, 1, 0),
            Solver.apply(revEmpty, Move(0, 1, 1, 0)))
        check("v0.49 reveal EV: matching tops > empty-only landing",
            adjMatch > adjEmpty + 100.0, "match=$adjMatch empty=$adjEmpty")
        // Color spread + orphan pricing are live in boardScore:
        // gathered board outscores spread/orphan board.
        val gathered = boardOf(listOf(0, 0, 1), listOf(1, 1, 0), listOf(2, 2), emptyList())
        val spread = boardOf(listOf(0, 1, 0), listOf(1, 0, 1), listOf(2, 2), emptyList())
        check("v0.49 gathered board outscores spread board",
            Solver.boardScore(gathered) > Solver.boardScore(spread),
            "gathered=${Solver.boardScore(gathered)} spread=${Solver.boardScore(spread)}")
    }

    run {
        // v0.54 (relay 37446-37492): restart board, racks=3,
        // targets blue(4)/pink(6), blue key in bottle2 layer0.
        // Orange consolidation 6->3 scored 5914 vs light-blue
        // 2->3 2735 live, but orange-first has zero key-pour
        // lines; light-blue pours the key in 2. Planner must
        // dig the key, not consolidate orange.
        val keyBoard = Board(listOf(
            Bottle(listOf(1, 1, 6, 6)),
            Bottle(listOf(19, 0, 7, 5), onlyColor = 8),
            Bottle(listOf(0, 0, 8, 8), keyLayer = 0, keyColor = 4),
            Bottle(), Bottle(),
            Bottle(listOf(3, 3, 3, 2)),
            Bottle(listOf(4, 4, 4, 2)),
            Bottle(listOf(16, 16, 16, 16))))
        val pp = Solver.planProgress(keyBoard, setOf(4, 6),
            maxDepth = 12, beamWidth = 300, maxMillis = 600, racks = 3)
        check("v0.54 planner digs key (2->empty light-blue), not orange",
            pp?.move?.from == 2 && pp.move.color == 8,
            "move=${pp?.move} score=${pp?.score} " +
                "alts=${pp?.alternatives?.take(3)}")
        // Control: no racks -> no key-kill penalty class; planner
        // still returns a legal progress move.
        val ppNoRacks = Solver.planProgress(keyBoard, setOf(4, 6),
            maxDepth = 12, beamWidth = 300, maxMillis = 600, racks = 0)
        check("v0.54 control racks=0 still plans",
            ppNoRacks != null, "move=${ppNoRacks?.move}")
    }

    run {
        // v0.55 (relay 37493-37535): Level 249 restart board,
        // racks=3, targets blue(4)/pink(6). Blue key in bottle0
        // forest layer1, pink key in bottle2 magenta layer0 —
        // both keys were misread live (same-hue glyphs), agent
        // sealed the blue key completing light-blue in place
        // (2->0) and died. With keys read, planner must dig a
        // key (0->empty exposes forest key layer, then key pour
        // 0->5 forest) instead of sealing it.
        val keyBoard249 = Board(listOf(
            Bottle(listOf(8, 17, 8), keyLayer = 1, keyColor = 4),
            Bottle(listOf(11, 6, 6, 1), onlyColor = 11),
            Bottle(listOf(11, 7, 8), keyLayer = 0, keyColor = 6),
            Bottle(),
            Bottle(listOf(3, 4, 4, 4)),
            Bottle(listOf(16, 7, 17)),
            Bottle(listOf(4, 127, 5, 5)),
            Bottle(listOf(6, 16, 2))))
        val pp249 = Solver.planProgress(keyBoard249, setOf(4, 6),
            maxDepth = 12, beamWidth = 300, maxMillis = 600, racks = 3)
        check("v0.55 planner digs key, does not seal it (not 2->0)",
            pp249 != null &&
                !(pp249.move.from == 2 && pp249.move.to == 0),
            "move=${pp249?.move} score=${pp249?.score} " +
                "alts=${pp249?.alternatives?.take(3)}")
    }

    run {
        // v0.61 (relay 45083-45093): unknown top + sole legal move
        // sealing a hidden layer in a full mixed bottle is NOT
        // surviving. Bottle0 top "?", bottle1 [?,blue,blue],
        // bottle2 top blue: only move 2->1 fills bottle1 over
        // its hidden bottom layer.
        val sealBoard = boardOf(
            listOf(11, UNKNOWN), listOf(UNKNOWN, 4, 4),
            listOf(3, 3, 3, 4), listOf(6, 6, 6, 6))
        val pp = Solver.planProgress(sealBoard, emptySet(),
            maxDepth = 12, beamWidth = 300, maxMillis = 600, racks = 0)
        check("v0.61 sealing-only reveal board all-lines-die",
            pp != null && pp.allLinesDie,
            "move=${pp?.move} allLinesDie=${pp?.allLinesDie}")
    }

    pipelineTests()

    println(if (failures == 0) "\nALL TESTS PASSED" else "\n$failures FAILURE(S)")
    if (failures > 0) exitProcess(1)
}
