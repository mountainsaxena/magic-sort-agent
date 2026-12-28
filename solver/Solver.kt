package magicsort.solver

/** Pure-Kotlin Magic Sort (water sort) solver. No Android dependencies.
 *
 * Board model: bottles hold [Bottle.layers] bottom-to-top, capacity 4 by default.
 * Color ids are arbitrary non-negative ints; UNKNOWN (-1) is a hidden "?" layer.
 * A pour moves the top color group of the source onto a matching top color or
 * into an empty bottle, limited by free space: amount = min(topGroup, free).
 */

const val UNKNOWN = -1

data class Bottle(
    val layers: List<Int> = emptyList(),      // bottom -> top
    val capacity: Int = 4,
    val onlyColor: Int? = null,               // tagged bottle: accepts only this color
    val locked: Boolean = false               // covered / locked slot: unusable for now
) {
    val isEmpty get() = layers.isEmpty()
    val free get() = capacity - layers.size
    val top: Int? get() = layers.lastOrNull()
    val isFullSingleColor get() = layers.size == capacity && layers.distinct().size == 1 && top != UNKNOWN
    /** Truly finished / corked / immutable: full of one known color,
     *  TAG-INDEPENDENT (v0.11). Rope/tag bottles accept only their
     *  tag color while filling, but once full single-color the game
     *  corks the bottle and taps no-op — even if the tag is misread
     *  (v0.10 live: slate x4 completed in slate-tagged bottle, tag
     *  then read "yellow", solver counted it wrong-color incomplete
     *  and repeatedly tried to pour the corked bottle into empty).
     *  A tag-read flip must never resurrect a completed bottle. */
    val isComplete get() = isFullSingleColor
    val isSingleColor get() = layers.isNotEmpty() && layers.distinct().size == 1 && top != UNKNOWN
    /** Size of the contiguous same-color group on top (0 if empty/unknown top). */
    val topGroup: Int get() {
        val t = top ?: return 0
        if (t == UNKNOWN) return 0
        var n = 0
        for (i in layers.indices.reversed()) { if (layers[i] == t) n++ else break }
        return n
    }
    val segments: Int get() {
        if (layers.isEmpty()) return 0
        var s = 1
        for (i in 1 until layers.size) if (layers[i] != layers[i - 1]) s++
        return s
    }
}

data class Board(val bottles: List<Bottle>) {
    val hasUnknown get() = bottles.any { b -> b.layers.any { it == UNKNOWN } }
    fun isGoal(): Boolean = bottles.all { it.isEmpty || it.isComplete }
    /** Canonical form for visited-set: bottle order (and empty-bottle identity) ignored. */
    fun canonical(): String = bottles.map {
        "${it.layers.joinToString(",")}|${it.capacity}|${it.onlyColor ?: -9}|${if (it.locked) 1 else 0}"
    }.sorted().joinToString(";")
    override fun toString(): String = bottles.mapIndexed { i, b ->
        val tag = b.onlyColor?.let { " tag=$it" } ?: ""
        val lock = if (b.locked) " locked" else ""
        "[$i] ${b.layers.joinToString(" ") { if (it == UNKNOWN) "?" else it.toString() }.ifEmpty { "(empty)" }}$tag$lock"
    }.joinToString("\n")
}

data class Move(val from: Int, val to: Int, val amount: Int, val color: Int) {
    override fun toString() = "$from->$to x$amount (color $color)"
}

sealed class SolveResult {
    data class Solved(val moves: List<Move>, val expansions: Int, val millis: Long) : SolveResult()
    data class NoSolution(val expansions: Int, val millis: Long) : SolveResult()
    data class CapExceeded(val expansions: Int, val millis: Long) : SolveResult()
    /** Board contains hidden layers; use planReveal, re-read, then solve again. */
    object NeedsReveal : SolveResult()
}

object Solver {

    /** All legal pours from [board], with pointless-move pruning. */
    fun legalMoves(board: Board): List<Move> {
        val out = ArrayList<Move>()
        val bs = board.bottles
        for (i in bs.indices) {
            val src = bs[i]
            if (src.locked || src.isEmpty) continue
            val color = src.top ?: continue
            if (color == UNKNOWN) continue            // cannot pour a hidden layer
            if (src.isComplete) continue              // corked: never a source, whatever the tag read
            for (j in bs.indices) {
                if (i == j) continue
                val dst = bs[j]
                if (dst.locked || dst.isComplete || dst.free == 0) continue // corked: never a destination
                if (dst.onlyColor != null && dst.onlyColor != color) continue
                if (!dst.isEmpty && dst.top != color) continue  // includes unknown top
                // Prune: moving a whole single-color bottle into an empty bottle
                // changes nothing (same canonical state) — except into a tagged
                // bottle, which can be real progress toward its required color.
                if (dst.isEmpty && dst.onlyColor == null && src.isSingleColor &&
                    !(src.onlyColor != null && src.top != src.onlyColor)) continue
                // WHOLE-GROUP rule (v0.7, live Level 174): Magic Sort
                // does NOT split the top group to fit a smaller gap.
                // Evidence: after move 8 the only model-legal pour was
                // brown x2 (top group) into 1 free layer; the game
                // showed "No Available Moves" and the pour never took.
                // Every verified pour in v0.3-v0.6 moved a whole group
                // that fit. Destination must hold the ENTIRE top group.
                if (src.topGroup > dst.free) continue
                out.add(Move(i, j, src.topGroup, color))
            }
        }
        return out
    }

    fun apply(board: Board, move: Move): Board {
        val bs = board.bottles.toMutableList()
        val src = bs[move.from]; val dst = bs[move.to]
        bs[move.from] = src.copy(layers = src.layers.dropLast(move.amount))
        bs[move.to] = dst.copy(layers = dst.layers + List(move.amount) { move.color })
        return Board(bs)
    }

    fun replay(board: Board, moves: List<Move>): Board = moves.fold(board) { b, m -> apply(b, m) }

    /**
     * Admissible heuristic: excess color segments. Goal has one segment per
     * color; a single pour can reduce total segments by at most one.
     */
    private fun heuristic(board: Board): Int {
        val colors = HashSet<Int>()
        var segments = 0
        for (b in board.bottles) {
            segments += b.segments
            for (c in b.layers) if (c != UNKNOWN) colors.add(c)
        }
        return maxOf(0, segments - colors.size)
    }

    private class Node(val board: Board, val g: Int, val parent: Node?, val move: Move?)

    /**
     * Weighted A* search (weight >1 trades move-optimality for speed;
     * finishing the level matters, shortest path doesn't).
     * [maxExpansions] and [maxMillis] bound the search; exceeding
     * either returns CapExceeded rather than hanging (lives are precious:
     * the app must not start a level it cannot finish).
     */
    fun solve(board: Board, maxExpansions: Int = 2_000_000, maxMillis: Long = 20_000, heuristicWeight: Double = 2.0): SolveResult {
        if (board.hasUnknown) return SolveResult.NeedsReveal
        val t0 = System.currentTimeMillis()
        if (board.isGoal()) return SolveResult.Solved(emptyList(), 0, 0)

        val open = java.util.PriorityQueue<Node>(compareBy<Node> { it.g + heuristicWeight * heuristic(it.board) }
            .thenBy { heuristic(it.board) }.thenBy { -it.g })
        val bestG = HashMap<String, Int>()
        open.add(Node(board, 0, null, null))
        bestG[board.canonical()] = 0
        var expansions = 0

        while (open.isNotEmpty()) {
            val node = open.poll()
            expansions++
            if (expansions > maxExpansions || (expansions and 0x3FF == 0 &&
                    System.currentTimeMillis() - t0 > maxMillis)) {
                return SolveResult.CapExceeded(expansions, System.currentTimeMillis() - t0)
            }
            if (node.board.isGoal()) {
                val moves = ArrayList<Move>()
                var n: Node? = node
                while (n?.move != null) { moves.add(n.move!!); n = n.parent }
                moves.reverse()
                return SolveResult.Solved(moves, expansions, System.currentTimeMillis() - t0)
            }
            for (move in legalMoves(node.board)) {
                // Avoid immediate reversal of the previous pour.
                val prev = node.move
                if (prev != null && move.from == prev.to && move.to == prev.from) continue
                val next = apply(node.board, move)
                val key = next.canonical()
                val g = node.g + 1
                if ((bestG[key] ?: Int.MAX_VALUE) <= g) continue
                bestG[key] = g
                open.add(Node(next, g, node, move))
            }
        }
        return SolveResult.NoSolution(expansions, System.currentTimeMillis() - t0)
    }

    // ---------- uncertainty-aware partial planner (v0.3) ----------
    //
    // v0.2 demanded a full solution (or a proven-safe reveal) before moving.
    // With covered sacks locked and their contents unknown that proof is
    // impossible, so the agent did nothing on Level 174 — a regression vs
    // human play, which pours to consolidate, completes a color (which
    // presumably unlocks a sack tagged "1"), and replans after each reveal.
    //
    // planProgress instead beam-searches a short horizon for the best
    // *progress* sequence under a heuristic and returns its FIRST move
    // (plus scored alternatives for logging). The executor executes one
    // move, re-reads the real board, and replans — uncertainty is resolved
    // by acting, not by proof. It returns null only when no legal move
    // exists or every legal move is an immediate dead end that does not
    // complete a bottle (a completion may unlock a sack, changing the
    // board, so it is never a "proven" dead end).

    data class ScoredMove(val move: Move, val score: Double, val reasons: List<String>)
    data class PartialPlan(
        val move: Move,
        val score: Double,                 // best sequence score starting with move
        val boardScoreBefore: Double,
        val boardScoreAfter: Double,       // immediate score after move
        val completesBottle: Boolean,
        val alternatives: List<ScoredMove> // best-first, includes chosen move
    )

    /** Heuristic board quality. Higher is better. Locked bottles and
     *  unknown layers are neutral (unknown future), not penalized. */
    fun boardScore(board: Board, targetColors: Set<Int> = emptySet()): Double {
        var score = 0.0
        val unlocked = board.bottles.filter { !it.locked }
        val completed = unlocked.count { it.isComplete }
        score += completed * 1000.0
        // Extra for completing a rack-medallion target color.
        score += unlocked.count { it.isComplete && it.top in targetColors } * 250.0

        // Per-color consolidation: reward gathering a color into one bottle.
        val colors = unlocked.flatMap { it.layers }.filter { it != UNKNOWN }.toSet()
        for (c in colors) {
            val best = unlocked.maxOfOrNull { b -> b.layers.count { it == c } } ?: 0
            val w = if (c in targetColors) 22.0 else 11.0
            score += best * best * w
            // Same-color adjacency anywhere (segments of c merged).
            var adj = 0
            for (b in unlocked) for (i in 1 until b.layers.size)
                if (b.layers[i] == c && b.layers[i - 1] == c) adj++
            score += adj * (if (c in targetColors) 14.0 else 7.0)
        }
        // Strategy heuristics (v0.6, from guides + Sonam's tag rule):
        // finish one color before touching another; keep an empty bottle
        // (or count free layers in half-filled bottles when none);
        // reveal the bottle with only one unknown first; uncover "?"
        // layers in several bottles before committing; rope/tag bottles
        // accept ONLY their tag color and must finish full of it.
        for (b in unlocked) {
            // Completed bottles are permanent score (v0.11): no
            // fragmentation/tag-wrong penalties can make the total
            // drop after a completion or reward re-completing the
            // same color elsewhere (v0.10: 9261 -> 7505 after slate
            // completed under a flipped tag read).
            if (b.isComplete) continue
            if (b.isSingleColor) {
                score += b.layers.size * b.layers.size * 9.0  // building a bottle
                // Finish-one-color commitment: near-complete single-color
                // bottles are worth finishing before starting another.
                if (b.layers.size == b.capacity - 1) score += 180.0
                else if (b.layers.size == b.capacity - 2) score += 60.0
            }
            score -= (b.segments - 1).coerceAtLeast(0) * 13.0 // fragmentation
            if (b.onlyColor != null) {
                val right = b.layers.count { it == b.onlyColor }
                val wrong = b.layers.count { it != UNKNOWN && it != b.onlyColor }
                // Consolidating tag color into its own bottle is progress
                // no other bottle can substitute for; wrong colors inside
                // must be poured out before it can ever finish.
                score += right * 45.0 + right * right * 20.0
                score -= wrong * 90.0
                if (wrong == 0 && right > 0) score += 40.0 // clean tagged bottle
            }
            val unknowns = b.layers.count { it == UNKNOWN }
            if (unknowns > 0) {
                // Uncover-before-commit: each revealed layer is information.
                score -= unknowns * 8.0
                // Reveal-safest-first: a buried unknown under a visible
                // top is one pour from reveal; fewest unknowns = safest.
                if (b.top != UNKNOWN) score += 60.0 / unknowns
            }
        }
        val empties = unlocked.count { it.isEmpty }
        val unfinished = unlocked.any { !it.isEmpty && !it.isComplete }
        if (unfinished) {
            score += minOf(empties, 2) * 45.0
            if (empties == 0) score -= 320.0  // no working space: danger
            // Free-layer accounting: with no empty bottle, the free
            // layers in half-filled bottles ARE the working space.
            val freeLayers = unlocked.filter { !it.isComplete }.sumOf { it.free }
            score += minOf(freeLayers, 8) * 6.0
            if (freeLayers <= 2) score -= 150.0
        }
        // Dead end only if no legal move AND no reveal pending: a bottle
        // with UNKNOWN top will change when read again (v0.4 sim found
        // the planner refusing to pour the layer covering a "?").
        if (unfinished && legalMoves(board).isEmpty() &&
            unlocked.none { it.top == UNKNOWN }) score -= 10000.0
        // Mobility: few legal moves = fragile (whole-group rule makes
        // space scarce); prefer sequences keeping options open.
        if (unfinished) {
            val mobility = legalMoves(board).size
            if (mobility == 1) score -= 120.0
            else if (mobility == 2) score -= 40.0
        }
        return score
    }

    private fun moveReasons(before: Board, move: Move, after: Board,
                            targetColors: Set<Int>): List<String> {
        val r = ArrayList<String>()
        val dstAfter = after.bottles[move.to]
        if (dstAfter.isComplete && !before.bottles[move.to].isComplete)
            r.add("completes bottle ${move.to}" +
                if (move.color in targetColors) " (rack target)" else " (may unlock sack)")
        if (before.bottles[move.to].isEmpty) r.add("uses an empty bottle")
        else r.add("consolidates color ${move.color} x${move.amount} onto matching top")
        if (before.bottles[move.to].onlyColor == move.color)
            r.add("into its rope/tag bottle (only accepts this color)")
        if (before.bottles[move.from].onlyColor != null &&
            move.color != before.bottles[move.from].onlyColor)
            r.add("empties wrong color out of rope/tag bottle ${move.from}")
        if (after.bottles[move.from].top == UNKNOWN) {
            val unknowns = before.bottles[move.from].layers.count { it == UNKNOWN }
            r.add("reveals hidden layer (bottle had $unknowns unknown" +
                (if (unknowns == 1) " — safest reveal)" else "s)"))
        }
        if (after.bottles[move.from].isEmpty && !before.bottles[move.from].isEmpty)
            r.add("frees bottle ${move.from}")
        if (move.color in targetColors) r.add("rack target color")
        if (after.bottles.count { !it.locked && it.isEmpty } == 0 &&
            after.bottles.any { !it.locked && !it.isEmpty && !it.isComplete })
            r.add("WARNING: leaves no empty bottle")
        return r
    }

    /**
     * Best progress move under uncertainty. Beam search [maxDepth] pours
     * deep; [history] holds canonical() states already visited this level
     * (loop avoidance). Null only if no legal move, or every legal move
     * is an immediate dead end without completing a bottle.
     */
    fun planProgress(
        board: Board,
        targetColors: Set<Int> = emptySet(),
        history: Set<String> = emptySet(),
        maxDepth: Int = 8,
        beamWidth: Int = 300,
        maxMillis: Long = 3500
    ): PartialPlan? {
        val t0 = System.currentTimeMillis()
        // 12+ bottle boards (rack phase transition reveals extras):
        // narrower/shallower beam + hard time cap keep planning snappy;
        // executor replans after every pour anyway.
        val effDepth = if (board.bottles.size > 10) minOf(maxDepth, 7) else maxDepth
        val effBeam = if (board.bottles.size > 10) minOf(beamWidth, 200) else beamWidth
        val firstMoves = legalMoves(board)
        if (firstMoves.isEmpty()) return null
        val before = boardScore(board, targetColors)

        fun completes(b: Board, m: Move): Boolean =
            apply(b, m).bottles[m.to].isComplete && !b.bottles[m.to].isComplete
        fun immediateDeadEnd(b: Board, m: Move): Boolean {
            val after = apply(b, m)
            // A hidden "?" layer on ANY top changes the board on
            // re-read (revealed color may unlock moves); never a
            // proven dead end (same logic as sack-unlock completion).
            // v0.10: source-only check asymmetrically killed the
            // purple-completion-first line on the v0.9 stuck board.
            if (after.bottles.any { !it.locked && it.top == UNKNOWN }) return false
            val unfinished = after.bottles.any {
                !it.locked && !it.isEmpty && !it.isComplete }
            if (!unfinished || completes(b, m)) return false
            val next = legalMoves(after)
            // Dead end: no moves, or the ONLY moves undo this pour
            // (oscillation the game treats as no progress).
            return next.isEmpty() || next.all { it.from == m.to && it.to == m.from }
        }
        val viable = firstMoves.filter { !immediateDeadEnd(board, it) }
        if (viable.isEmpty()) return null

        data class State(val board: Board, val first: Move, val depth: Int,
                         val score: Double, val prev: Move?)
        fun stateScore(b: Board, depth: Int): Double {
            // Depth discount (v0.10): completing sooner / preserving
            // mobility now beats the same peak reached later.
            var s = boardScore(b, targetColors) - depth * 15.0
            if (b.canonical() in history) s -= 600.0
            return s
        }
        // Survival-aware scoring (v0.10, watcher brute-force at relay
        // move 9): peak intermediate score let greedy consolidations
        // that die 3 moves later win. Track best SURVIVING line per
        // first move (reaches horizon, goal, or a reveal-pending
        // unknown top) separately from peak; a first move whose
        // lines all die inside the horizon is penalized, however
        // pretty the intermediate board looked.
        fun survivingTerminal(b: Board): Boolean =
            b.isGoal() || b.bottles.any { !it.locked && it.top == UNKNOWN }
        val bestPeakByFirst = HashMap<Move, Double>()
        val bestSurvivingByFirst = HashMap<Move, Double>()
        fun record(state: State, surviving: Boolean) {
            if (state.score > (bestPeakByFirst[state.first]
                    ?: Double.NEGATIVE_INFINITY))
                bestPeakByFirst[state.first] = state.score
            if (surviving && state.score > (bestSurvivingByFirst[state.first]
                    ?: Double.NEGATIVE_INFINITY))
                bestSurvivingByFirst[state.first] = state.score
        }
        var frontier = viable.map { m ->
            val after = apply(board, m)
            State(after, m, 1, stateScore(after, 1), m)
        }
        for (s in frontier) record(s, survivingTerminal(s.board) || effDepth <= 1)
        var depth = 1
        while (depth < effDepth && frontier.isNotEmpty() &&
                System.currentTimeMillis() - t0 < maxMillis) {
            val next = ArrayList<State>()
            for (s in frontier) {
                var expanded = false
                for (m in legalMoves(s.board)) {
                    val prev = s.prev
                    if (prev != null && m.from == prev.to && m.to == prev.from) continue
                    if (immediateDeadEnd(s.board, m)) continue
                    expanded = true
                    val after = apply(s.board, m)
                    val child = State(after, s.first, depth + 1,
                        stateScore(after, depth + 1), m)
                    next.add(child)
                    record(child, survivingTerminal(after) || depth + 1 >= effDepth)
                }
                if (!expanded && survivingTerminal(s.board)) record(s, true)
                // !expanded && !survivingTerminal: line died inside
                // the horizon — peak stands, no surviving credit.
            }
            if (next.isEmpty()) break
            // Beam: best states, deduped by canonical form. Keep the
            // best state per first move regardless of beam cut so a
            // surviving line is not pruned by another first move's
            // peak states.
            val seen = HashSet<String>()
            val sorted = next.sortedByDescending { it.score }
                .filter { seen.add(it.board.canonical()) }
            val kept = ArrayList<State>()
            val keptFirsts = HashSet<Move>()
            for (st in sorted) {
                if (keptFirsts.add(st.first)) kept.add(st)
            }
            for (st in sorted) {
                if (kept.size >= effBeam) break
                if (st !in kept) kept.add(st)
            }
            frontier = kept
            depth++
        }
        // Time-cap / horizon frontier with legal moves left is not
        // proven dead: surviving credit at its (discounted) score.
        if (depth >= effDepth || System.currentTimeMillis() - t0 >= maxMillis) {
            for (s in frontier) {
                if (survivingTerminal(s.board) || legalMoves(s.board).isNotEmpty())
                    record(s, true)
            }
        }
        val alternatives = viable.map { m ->
            val peak = bestPeakByFirst[m] ?: stateScore(apply(board, m), 1)
            val surviving = bestSurvivingByFirst[m]
            // All lines die inside horizon: heavy penalty vs any
            // surviving alternative; among dying lines, peak (with
            // depth discount = dies later / higher) still ranks.
            val score = surviving ?: (peak - 1500.0)
            ScoredMove(m, score,
                moveReasons(board, m, apply(board, m), targetColors) +
                    if (surviving == null)
                        listOf("WARNING: all lines die within horizon")
                    else emptyList())
        }.sortedByDescending { it.score }
        val chosen = alternatives.first()
        val after = apply(board, chosen.move)
        return PartialPlan(
            move = chosen.move,
            score = chosen.score,
            boardScoreBefore = before,
            boardScoreAfter = boardScore(after, targetColors),
            completesBottle = completes(board, chosen.move),
            alternatives = alternatives
        )
    }

    /**
     * Hidden-layer handling: find a shortest legal sequence after which a
     * previously hidden layer becomes the top of its bottle (i.e. gets
     * revealed in the real game), without landing in a dead end (the
     * resulting board must still have a legal move or be a goal once
     * unknowns are ignored). Returns null if no such sequence exists
     * within the cap. App flow: execute plan -> re-capture -> replan.
     */
    fun planReveal(board: Board, maxExpansions: Int = 500_000, maxMillis: Long = 10_000): List<Move>? {
        if (!board.hasUnknown) return null
        val t0 = System.currentTimeMillis()
        // Bottles whose unknown is currently buried under a visible layer.
        fun buriedUnknowns(b: Board): Set<Int> = b.bottles.indices.filter { i ->
            val layers = b.bottles[i].layers
            layers.any { it == UNKNOWN } && layers.last() != UNKNOWN
        }.toSet()
        val initiallyBuried = buriedUnknowns(board)
        if (initiallyBuried.isEmpty()) return null

        val queue = ArrayDeque<Node>()
        val seen = HashSet<String>()
        queue.add(Node(board, 0, null, null)); seen.add(board.canonical())
        var expansions = 0
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            expansions++
            if (expansions > maxExpansions ||
                (expansions and 0x3FF == 0 && System.currentTimeMillis() - t0 > maxMillis)) return null
            for (move in legalMoves(node.board)) {
                val prev = node.move
                if (prev != null && move.from == prev.to && move.to == prev.from) continue
                val next = apply(node.board, move)
                val revealed = next.bottles.indices.any { i ->
                    i in initiallyBuried && next.bottles[i].top == UNKNOWN
                }
                if (revealed) {
                    // Dead-end guard: after the reveal the board (unknown now
                    // treated as visible-but-unpourable) must not be stuck,
                    // unless every non-unknown bottle is already complete.
                    val stuck = legalMoves(next).isEmpty() &&
                        next.bottles.any { !it.isEmpty && !it.isComplete && it.top != UNKNOWN }
                    if (!stuck) {
                        val moves = ArrayList<Move>()
                        var n: Node? = Node(next, node.g + 1, node, move)
                        while (n?.move != null) { moves.add(n.move!!); n = n.parent }
                        moves.reverse()
                        return moves
                    }
                    continue
                }
                val key = next.canonical()
                if (seen.add(key)) queue.add(Node(next, node.g + 1, node, move))
            }
        }
        return null
    }
}
