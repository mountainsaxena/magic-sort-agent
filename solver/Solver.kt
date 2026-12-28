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
    fun isGoal(): Boolean = bottles.all { it.isEmpty || it.isFullSingleColor }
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
            if (src.isFullSingleColor) continue       // finished bottle: never touch
            for (j in bs.indices) {
                if (i == j) continue
                val dst = bs[j]
                if (dst.locked || dst.free == 0) continue
                if (dst.onlyColor != null && dst.onlyColor != color) continue
                if (!dst.isEmpty && dst.top != color) continue  // includes unknown top
                // Prune: moving a whole single-color bottle into an empty bottle
                // changes nothing (same canonical state) — except into a tagged
                // bottle, which can be real progress toward its required color.
                if (dst.isEmpty && dst.onlyColor == null && src.isSingleColor) continue
                val amount = minOf(src.topGroup, dst.free)
                if (amount <= 0) continue
                out.add(Move(i, j, amount, color))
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
                        next.bottles.any { !it.isEmpty && !it.isFullSingleColor && it.top != UNKNOWN }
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
