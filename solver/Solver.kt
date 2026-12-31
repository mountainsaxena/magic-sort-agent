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
    val locked: Boolean = false,              // covered / locked slot: unusable for now
    // Clay/stone-base bottle (v0.14, Sonam rule Dec 28 2026: "when
    // bottles have clay like structure below they can only be poured
    // in"): DESTINATION-ONLY, never a source. Contents are committed;
    // only the matching prefilled color may be poured in (onlyColor).
    val sinkOnly: Boolean = false,
    // Key layer (v0.16, Level 177): a key glyph sits inside one
    // layer; pouring that layer out presumably unlocks a padlocked
    // cabinet. keyLayer = index from bottom, -1 = no key read.
    val keyLayer: Int = -1,
    // Key glyph color (v0.19): padlock color it unlocks, if read.
    val keyColor: Int? = null,
    // Sack unlock target (v0.18, Level 179): covered sack's bottle
    // icon color; completing that color presumably unlocks it.
    val unlockColor: Int? = null,
    // Ice bottle (v0.34, Level 200): bottom row sits in a bright
    // cyan ice strip/base. Sonam: "One of them have to be solved
    // for the ice to break." v0.35 correction (relay 14167-14208):
    // iced bottles CANNOT be lifted/poured out — taps on frozen
    // sources no-op. Frozen = DESTINATION-ONLY (like clay sink,
    // normal capacity): solve one by pouring IN to complete a
    // partial single-color iced bottle (slate/orange on L200),
    // which thaws the whole cluster; then normal rules. Planner
    // strongly prioritizes completing an iced bottle.
    val frozen: Boolean = false
) {
    val hasKey get() = keyLayer in layers.indices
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
    // Frozen incomplete is not goal (isEmpty/isComplete already
    // exclude it); frozen complete counts complete, frozen empty
    // counts empty. Any frozen bottle left incomplete blocks goal.
    /** Canonical form for visited-set: bottle order (and empty-bottle identity) ignored. */
    fun canonical(): String = bottles.map {
        // v0.29 (relay 7612-7672): normalize read jitter that made
        // the SAME board hash differently across reads, defeating
        // history anti-loop: clay sink capacity jittered 15<->16
        // and its tag flip-flopped pink<->none (relay 7630), and
        // completed-bottle tag flips (v0.11) likewise. Sink
        // capacity/tag and completed tag carry no state identity.
        val cap = if (it.sinkOnly) 0 else it.capacity
        val only = when {
            it.sinkOnly -> it.layers.distinct().singleOrNull() ?: -9
            it.isComplete -> -9
            else -> it.onlyColor ?: -9
        }
        // Frozen is state identity (thaw changes the board), but a
        // COMPLETE bottle's frozen bit is jitter (corked either
        // way, v0.11 rule) — normalize it out like the tag.
        val frz = if (it.frozen && !it.isComplete) 1 else 0
        "${it.layers.joinToString(",")}|$cap|$only|${if (it.locked) 1 else 0}|${if (it.sinkOnly) 1 else 0}|${it.keyLayer}|${it.keyColor ?: -9}|${it.unlockColor ?: -9}|$frz"
    }.sorted().joinToString(";")
    override fun toString(): String = bottles.mapIndexed { i, b ->
        val tag = b.onlyColor?.let { " tag=$it" } ?: ""
        val lock = if (b.locked) " locked" else ""
        val clay = if (b.sinkOnly) " clay(cap=${b.capacity})" else ""
        val ice = if (b.frozen) " FROZEN" else ""
        "[$i] ${b.layers.joinToString(" ") { if (it == UNKNOWN) "?" else it.toString() }.ifEmpty { "(empty)" }}$tag$lock$clay$ice"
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
    fun legalMoves(board: Board, allowEmptySwap: Boolean = false): List<Move> {
        val out = ArrayList<Move>()
        val bs = board.bottles
        for (i in bs.indices) {
            val src = bs[i]
            if (src.locked || src.isEmpty || src.sinkOnly || src.frozen) continue // clay/ice: pour-in only, never source (v0.35 relay 14167-14208: frozen source taps no-op)
            val color = src.top ?: continue
            if (color == UNKNOWN) continue            // cannot pour a hidden layer
            if (src.isComplete) continue              // corked: never a source, whatever the tag read
            for (j in bs.indices) {
                if (i == j) continue
                val dst = bs[j]
                if (dst.locked || dst.isComplete || dst.free == 0) continue // corked: never a destination
                if (dst.onlyColor != null && dst.onlyColor != color) continue
                if (!dst.isEmpty && dst.top != color) continue  // includes unknown top
                // v0.35 ice: pouring into a MIXED frozen bottle can
                // never complete it and traps the group (frozen
                // cannot pour back out) — banned. Frozen destination
                // must be empty or single-color (completable).
                if (dst.frozen && !dst.isEmpty && !dst.isSingleColor) continue
                // Prune: moving a whole single-color bottle into an empty bottle
                // changes nothing (same canonical state) — except into a tagged
                // bottle, which can be real progress toward its required color.
                // v0.21 exception: with racks remaining (reveal
                // pending), pouring a whole single-color bottle
                // into the empty bottle is NOT a no-op in the game:
                // it preserves an empty (source becomes the new
                // empty) while the pour triggers the rack reveal.
                // Relay 4281/4409: planner instead parked a partial
                // group into the last empty, reveal added bottles
                // with empty=0, board died (game_no_moves 4304/4442).
                if (dst.isEmpty && dst.onlyColor == null && src.isSingleColor &&
                    !allowEmptySwap && !dst.frozen &&
                    !(src.onlyColor != null && src.top != src.onlyColor)) continue
                // v0.35 ice: frozen is destination-only. Pouring
                // into an empty FROZEN bottle commits that color
                // (cannot pour back out) but can complete it and
                // thaw — not a no-op swap; planner penalizes the
                // non-completing commit (transitionAdjustment).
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
        // Key travels with its layer (v0.16): if the poured group
        // includes the key layer, the key lands in the destination
        // at the same offset within the group.
        val keyPoured = src.hasKey &&
            src.keyLayer >= src.layers.size - move.amount
        bs[move.from] = src.copy(
            layers = src.layers.dropLast(move.amount),
            keyLayer = if (keyPoured) -1 else src.keyLayer,
            keyColor = if (keyPoured) null else src.keyColor)
        bs[move.to] = dst.copy(
            layers = dst.layers + List(move.amount) { move.color },
            keyLayer = if (keyPoured)
                dst.layers.size + (src.keyLayer - (src.layers.size - move.amount))
                else dst.keyLayer,
            keyColor = if (keyPoured) src.keyColor else dst.keyColor)
        // Ice thaw (v0.35, L200): completing ONE iced bottle by
        // pouring IN breaks the ice for the whole cluster.
        // Frozen bottles cannot pour out, so emptying is not a
        // thaw path. Completing a non-frozen bottle does NOT thaw.
        val dstAfter = bs[move.to]
        val thaws = dst.frozen && dstAfter.isComplete && !dst.isComplete
        if (thaws) {
            for (k in bs.indices)
                if (bs[k].frozen) bs[k] = bs[k].copy(frozen = false)
        }
        return Board(bs)
    }

    fun replay(board: Board, moves: List<Move>): Board = moves.fold(board) { b, m -> apply(b, m) }

    /** v0.66 pipelined pours (Sonam Dec 30: the game queues a
     *  second pour while the first animates). Two consecutive
     *  moves may be tapped back-to-back, verifying once against
     *  the combined prediction, ONLY when the outcome is fully
     *  deterministic from the current read:
     *  - disjoint source/destination bottles (no interaction);
     *  - no racks/cabinets, locked/covered, frozen, or clay-sink
     *    bottles anywhere involved (unlock/thaw/capacity-jitter
     *    transitions stay single-verified);
     *  - neither pour reveals a hidden layer (source remainder
     *    and destination contain no UNKNOWN), pours/exposes a
     *    key, or completes a bottle (completion may unlock a
     *    sack/rack or end the level — transition territory);
     *  - destinations non-empty (empty-destination pours keep
     *    the lift-check read, which cannot run mid-queue);
     *  - both moves exactly legal (amount/color) in sequence.
     *  Anything else falls back to single-move verify. */
    fun pipelineEligible(board: Board, m1: Move, m2: Move,
                         racks: Int = 0): Boolean {
        if (racks > 0) return false
        if (setOf(m1.from, m1.to, m2.from, m2.to).size != 4) return false
        if (board.bottles.any { it.locked || (it.frozen && !it.isComplete) })
            return false
        fun moveOk(b: Board, m: Move): Boolean {
            if (m.from !in b.bottles.indices || m.to !in b.bottles.indices)
                return false
            val src = b.bottles[m.from]; val dst = b.bottles[m.to]
            if (src.sinkOnly || dst.sinkOnly || src.frozen || dst.frozen)
                return false
            if (dst.isEmpty) return false // lift-check path stays single
            if (src.layers.any { it == UNKNOWN } ||
                dst.layers.any { it == UNKNOWN }) return false
            if (src.hasKey || dst.hasKey) return false
            // Exactly the legal move the planner would emit.
            if (legalMoves(b).none {
                    it.from == m.from && it.to == m.to &&
                    it.amount == m.amount && it.color == m.color })
                return false
            val after = apply(b, m)
            if (after.bottles[m.to].isComplete) return false
            if (after.isGoal()) return false
            return true
        }
        if (!moveOk(board, m1)) return false
        val after1 = apply(board, m1)
        if (!moveOk(after1, m2)) return false
        return true
    }

    /** v0.42 (relay 20089-20128, Dec 29): the lift-check frame
     *  after tapping the source sometimes reads the LIFTED bottle
     *  with one phantom extra top layer duplicating its top color
     *  (bottle0 [brown,red,red] -> [brown,red,red,red]; bottle2
     *  [light-blue,orange,light-blue] -> +light-blue on top).
     *  ensureSourceLifted called that "board changed since plan",
     *  cleared selection, and replanned on the phantom board —
     *  next tap lowered/read the real bottle, aborting again.
     *  The oscillation hit state-loop x4 and extreme rescue spent
     *  UNDO 300 + RESHUFFLE 300 + ADD_BOTTLE 900 on a progressing
     *  board. A real pour conserves layers: if the ONLY difference
     *  from the planned board is the source bottle gaining/losing
     *  exactly one duplicate top layer (every other bottle's layers
     *  identical as a multiset), no pour or manual move can explain
     *  it — it is a lift read artifact, and the source is lifted.
     *  [source] is the planned source bottle. */
    fun isLiftReadArtifact(planned: Board, frame: Board, source: Bottle): Boolean {
        if (planned.bottles.size != frame.bottles.size) return false
        // v0.67 (relay 51240-51315, Dec 31): bottle10
        // [slate,magenta,red,red] with a pink key glyph on the
        // magenta layer intermittently read as [slate,pink,red,red]
        // with NO key — the key glyph's color bled into the layer
        // classification and key detection dropped with it.
        // ensureSourceLifted aborted every pour as "board changed
        // (manual intervention?)", replanned on the flipped read,
        // flipped back on the next lift frame, and state-loop x4
        // stopped a progressing board (move 26 done, pink+blue
        // targets complete). A layer recoloring to exactly its own
        // key glyph color while the key vanishes (or the reverse)
        // cannot be a pour — pours conserve layers across two
        // bottles. Normalize every key bottle's key layer to its
        // keyColor before comparing, so a key flip alone — or a
        // key flip combined with the v0.42 duplicate-top artifact
        // on the source (relay 51252-51257: both at once) — reads
        // as the artifact it is. A recolor anywhere else, or to
        // any other color, still aborts.
        fun norm(b: Bottle): List<Int> =
            if (b.hasKey && b.keyColor != null)
                b.layers.mapIndexed { i, c ->
                    if (i == b.keyLayer) b.keyColor else c }
            else b.layers
        val normSource = norm(source)
        val plannedNorm = planned.bottles.map { norm(it) }
        val frameLayers = frame.bottles.map { norm(it) }
            .sortedWith(compareBy({ it.size }, { it.joinToString(",") }))
        // Key flip(s) only: normalized boards identical while the
        // raw layer multisets differ. (Truly identical boards stay
        // non-artifact, v0.42 control.)
        val sortLayers = compareBy<List<Int>>(
            { it.size }, { it.joinToString(",") })
        if (plannedNorm.sortedWith(sortLayers) == frameLayers &&
            planned.bottles.map { it.layers }.sortedWith(sortLayers) !=
                frame.bottles.map { it.layers }.sortedWith(sortLayers))
            return true
        fun matches(plannedBottle: List<Int>, replacement: List<Int>): Boolean {
            val keys = plannedNorm.toMutableList()
            if (!keys.remove(plannedBottle)) return false
            keys.add(replacement)
            return keys.sortedWith(compareBy({ it.size }, { it.joinToString(",") })) ==
                frameLayers
        }
        // v0.57 (relay 39968-40019, Dec 29, Level 254): tapping a
        // bottom-row source under the red scroll rack made the
        // source vanish from detection AND a phantom 9-layer
        // bottle appear in the scroll column ([?,?,?,?,?,hue336
        // x4], racks 2->3), shifting every index after it. That
        // is two multiset changes, so the v0.51 prefix rule below
        // missed it: "board changed" abort + pendingReading=
        // phantom oscillated real<->phantom (7->2, 3->2, 7->2...)
        // into state-loop x4 on a progressing board. A manual
        // pour cannot vanish the source and create a >=8-layer (observed 9)
        // bottle (normal capacity 4; a clay sink that tall would
        // already be in the planned board), and symmetrically a
        // planned board carrying such a phantom vs a real frame
        // (source a real bottle present in both) is the same
        // artifact read the other way round.
        fun onlyIn(a: List<List<Int>>, b: List<List<Int>>): List<List<Int>> {
            val rest = b.toMutableList()
            val out = mutableListOf<List<Int>>()
            for (x in a) if (!rest.remove(x)) out.add(x)
            return out
        }
        val plannedLayers = plannedNorm
        val plannedOnly = onlyIn(plannedLayers, frameLayers)
        val frameOnly = onlyIn(frameLayers, plannedLayers)
        if (plannedOnly.size == 1 && frameOnly.size == 1) {
            if (plannedOnly[0] == normSource &&
                frameOnly[0].size >= 8) return true
            if (plannedOnly[0].size >= 8 &&
                plannedOnly[0] != normSource &&
                frameLayers.contains(normSource)) return true
        }
        // v0.51 (relay 30853-30917, Dec 29): the lifted source
        // (bottle6 [yellow,red,red,red], bottom row under a rack
        // cabinet) read merged with the cabinet bottle above it:
        // [yellow,red,red,red,?,red,red,red,red], racks 2->3,
        // targets flipped. ensureSourceLifted aborted as "board
        // changed", set pendingReading to the phantom board, and
        // replanned on it; the next source tap read the real board
        // and aborted again — oscillation into state-loop x4 and a
        // stop on a progressing board (Sonam restarted manually).
        // A single bottle gaining/losing >=2 layers as a pure
        // prefix extension/truncation while every other bottle is
        // identical cannot be a pour (layers are conserved; the
        // other side of a pour would change too) or a rack reveal
        // (bottle count would change) — it is a merged-column read
        // artifact, whichever bottle it lands on. The >=2 floor
        // keeps the v0.42 wrong-color single-layer control strict.
        for (p in plannedNorm.distinct()) {
            for (f in frameLayers.distinct()) {
                if (kotlin.math.abs(f.size - p.size) < 2) continue
                val prefix = if (f.size > p.size)
                    f.subList(0, p.size) == p
                else p.subList(0, f.size) == f
                if (prefix && matches(p, f)) return true
            }
        }
        val top = source.top ?: return false
        if (top == UNKNOWN) return false
        // Phantom extra layer on the lifted bottle, or the planned
        // board itself carried the phantom and the frame reads real.
        return matches(normSource, normSource + top) ||
            (source.topGroup >= 2 &&
                matches(normSource, normSource.dropLast(1)))
    }

    /** v0.47 (relay 27512-27517, 27596-27605, 27648-27657,
     *  Dec 29): the raised source bottle sometimes drops out of
     *  detection entirely in the lift-check frame. The total guard
     *  then either burned all 7 settle attempts (~10s tap time,
     *  12/13 bottles) before "inconclusive", or HEALED the known
     *  total down (15->14, 9->8) and ensureSourceLifted aborted a
     *  good pour as "board changed (manual intervention?)",
     *  replanning on the truncated board. A frame that is exactly
     *  the planned board minus the source bottle (every other
     *  bottle's layers identical as a multiset) can only be the
     *  source raised out of its slot — it is lifted, proceed to
     *  the destination, and never let that frame move the known
     *  total. [source] is the planned source bottle. */
    fun isLiftSourceMissing(planned: Board, frame: Board, source: Bottle): Boolean {
        if (frame.bottles.size != planned.bottles.size - 1) return false
        val keys = planned.bottles.map { it.layers }.toMutableList()
        if (!keys.remove(source.layers)) return false
        val sort = compareBy<List<Int>>({ it.size }, { it.joinToString(",") })
        return keys.sortedWith(sort) ==
            frame.bottles.map { it.layers }.sortedWith(sort)
    }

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
        val alternatives: List<ScoredMove>, // best-first, includes chosen move
        /** Every first move was an immediate model dead end;
         *  chosen move is a dying fallback, not progress.
         *  Executor destination-blocked gate reads this. */
        val allDie: Boolean = false,
        /** Chosen move has NO surviving line within the beam
         *  horizon in the VISIBLE model, even if first moves
         *  were not immediate dead ends. This is not proof of
         *  death when racks/cabinets, covered bottles, or
         *  hidden layers remain: their contents are outside
         *  the model and a completion/key pour can reveal a
         *  different board (v0.38, L209 relay 17591-17610). */
        val allLinesDie: Boolean = false,
        /** [allLinesDie] proven: no racks/covered/hidden
         *  (canProveDead), or hidden/locked state unreachable
         *  in every legal line (isStructurallyDead, v0.41).
         *  Only then may the executor stop/rescue instead of
         *  pouring progress. */
        val provenAllLinesDie: Boolean = false
    )

    /** v0.38 (L209): exact/all-lines-die death can only be
     *  proven when every bottle's contents are in the model.
     *  Rack/cabinet contents, covered/locked bottles, and
     *  hidden "?" layers are unknown state; a visible-model
     *  NoSolution there proves nothing about the real board. */
    fun canProveDead(board: Board, racks: Int = 0): Boolean =
        racks == 0 && !board.hasUnknown &&
            board.bottles.none { it.locked }

    /** v0.41 (relay 19045-19153, Level 211): structural death.
     *  canProveDead is too strict when hidden layers / locked
     *  sacks exist but NO legal line can ever reach them: after
     *  the forced blue completion thawed the ice, every line was
     *  brown consolidations dying in 2 pours — the "?" layers
     *  sat under yellow/purple/red tops that never move, and no
     *  line completed a bottle to unlock a sack. The planner
     *  still called it "death unproven, progress pour", poured
     *  7->1, hit the terminal-pour gate, spent UNDO, replayed
     *  the identical 7->1, then RESHUFFLE + ADD_BOTTLE.
     *  Exhaustively explore the reachable graph: death is
     *  proven iff no transition completes a bottle, thaws ice,
     *  pours a key layer, or uncovers a hidden layer (unknown
     *  top), and no line reaches the goal. Racks/cabinets keep
     *  death unproven (contents outside the model, v0.38); a
     *  hidden layer already on top is a pending reveal, also
     *  unproven. Cap-exceeded = unproven (never guess death). */
    fun isStructurallyDead(board: Board, racks: Int = 0,
                           maxStates: Int = 5000): Boolean {
        if (racks > 0 || board.isGoal()) return false
        if (board.bottles.any { !it.locked && it.top == UNKNOWN })
            return false
        val seen = HashSet<String>()
        val stack = ArrayDeque<Board>()
        seen.add(board.canonical()); stack.add(board)
        while (stack.isNotEmpty()) {
            if (seen.size > maxStates) return false
            val b = stack.removeLast()
            for (m in legalMoves(b, allowEmptySwap = true)) {
                val after = apply(b, m)
                // Unlock/reveal transitions: real board changes
                // beyond the model — death unproven.
                if (after.bottles[m.to].isComplete &&
                    !b.bottles[m.to].isComplete) return false
                if (thawsIce(b, m)) return false
                val src = b.bottles[m.from]
                if (src.hasKey &&
                    src.keyLayer >= src.layers.size - m.amount)
                    return false
                if (after.bottles.any {
                        !it.locked && it.top == UNKNOWN })
                    return false
                if (after.isGoal()) return false
                if (seen.add(after.canonical())) stack.add(after)
            }
        }
        // Fully explored, no escape transition, unfinished:
        // every line dies with the unknowns/sacks unreached.
        return board.bottles.any {
            !it.locked && !it.isEmpty && !it.isComplete }
    }

    /** Color-count accounting (v0.18, Sonam: probability arms).
     *  Each normal color totals 4 layers; a clay sink color totals
     *  its capacity. Visible layers are counted; remaining =
     *  expected - visible is the hidden pool that unknown layers
     *  ("?", sack contents, rack contents) can still contain.
     *  A fully-accounted color (remaining 0) is NEVER assumed
     *  hidden. If unknown slots exceed total remaining, the excess
     *  is colors not yet seen at all (key NEW_COLOR). */
    const val NEW_COLOR = -2
    data class ColorAccounting(
        val visible: Map<Int, Int>,
        val remaining: Map<Int, Int>,
        val unknownSlots: Int,
        val distribution: Map<Int, Double> // over hidden slot colors
    )
    fun colorAccounting(board: Board): ColorAccounting {
        val visible = HashMap<Int, Int>()
        var unknownSlots = 0
        val clayCap = HashMap<Int, Int>()
        for (b in board.bottles) {
            if (b.locked) { unknownSlots += b.capacity; continue }
            for (c in b.layers) {
                if (c == UNKNOWN) unknownSlots++
                else visible[c] = (visible[c] ?: 0) + 1
            }
            if (b.sinkOnly) b.top?.takeIf { it != UNKNOWN }
                ?.let { clayCap[it] = maxOf(clayCap[it] ?: 0, b.capacity) }
        }
        val remaining = HashMap<Int, Int>()
        for ((c, v) in visible) {
            val unit = clayCap[c] ?: 4
            var expected = unit
            while (expected < v) expected += unit
            val rem = expected - v
            if (rem > 0) remaining[c] = rem
        }
        val knownRemaining = remaining.values.sum()
        val weights = HashMap<Int, Double>()
        for ((c, rem) in remaining) weights[c] = rem.toDouble()
        if (unknownSlots > knownRemaining)
            weights[NEW_COLOR] = (unknownSlots - knownRemaining).toDouble()
        val totalW = weights.values.sum()
        val dist = if (totalW <= 0) emptyMap()
            else weights.mapValues { it.value / totalW }
        return ColorAccounting(visible, remaining, unknownSlots, dist)
    }
    /** Normalized entropy 0..1 of hidden-color distribution:
     *  high = reveal is high-information. */
    fun hiddenEntropy(board: Board): Double {
        val dist = colorAccounting(board).distribution
        if (dist.size <= 1) return 0.0
        var h = 0.0
        for (p in dist.values) if (p > 0) h -= p * kotlin.math.ln(p)
        return h / kotlin.math.ln(dist.size.toDouble())
    }

    /** How close a frozen bottle is to being SOLVED (v0.35):
     *  destination-only, so the ONLY path is completing it by
     *  pouring in: single-color partial = layers/capacity.
     *  Mixed frozen = 0 (unsolvable until another iced bottle
     *  thaws the cluster); empty frozen = 0 (needs a full x4
     *  pour-in to complete). Complete = 1.0 (thaw trigger). */
    fun frozenSolveCloseness(b: Bottle): Double {
        if (!b.frozen) return 1.0
        if (b.isComplete) return 1.0
        if (!b.isSingleColor) return 0.0
        return b.layers.size.toDouble() / b.capacity
    }

    /** True if [move] on [before] solves an iced bottle and
     *  thaws the frozen cluster (v0.35: completing it pour-in). */
    fun thawsIce(before: Board, move: Move): Boolean {
        val src = before.bottles.getOrNull(move.from) ?: return false
        val dst = before.bottles.getOrNull(move.to) ?: return false
        if (src.frozen || !dst.frozen) return false // frozen never source
        val after = apply(before, move)
        return before.bottles.any { it.frozen } &&
            after.bottles.none { it.frozen }
    }

    /** Heuristic board quality. Higher is better. Locked bottles and
     *  unknown layers are neutral (unknown future), not penalized. */
    /** Effective mobility (v0.49 picking): raw legal-move count
     *  overstates options — pouring the same group into either of
     *  two empty bottles, or onto either of two identical matching
     *  tops, is ONE real option, and a whole single-color bottle
     *  into an empty (empty-swap) is zero progress. Counting those
     *  inflated mobility on fragile boards and let consolidations
     *  that strand tops score as "mobile". Dedupe by
     *  (color, amount, destination class); drop empty-swaps. */
    fun effectiveMobility(board: Board, moves: List<Move>): Int {
        val keys = HashSet<String>()
        for (m in moves) {
            val src = board.bottles[m.from]; val dst = board.bottles[m.to]
            if (dst.isEmpty && dst.onlyColor == null && !dst.frozen &&
                src.isSingleColor && m.amount == src.layers.size) continue
            val dstClass = when {
                dst.isEmpty -> "E${dst.onlyColor ?: -9}${if (dst.frozen) "F" else ""}"
                dst.sinkOnly -> "S${dst.top}"
                else -> "T${dst.top}/${minOf(dst.free, 2)}"
            }
            keys.add("${m.color}|${m.amount}|$dstClass")
        }
        return keys.size
    }

    fun boardScore(board: Board, targetColors: Set<Int> = emptySet()): Double =
        boardScore(board, targetColors, null)

    private fun boardScore(board: Board, targetColors: Set<Int>,
                           precomputedMoves: List<Move>?): Double {
        var score = 0.0
        val unlocked = board.bottles.filter { !it.locked }
        val completed = unlocked.count { it.isComplete }
        score += completed * 1000.0
        // Extra for completing a rack-medallion target color.
        score += unlocked.count { it.isComplete && it.top in targetColors } * 250.0
        // Sack unlock targets (v0.18): completing the icon color
        // presumably uncovers that sack — worth more than a rack
        // target because it reveals a whole bottle.
        val sackTargets = board.bottles.filter { it.locked }
            .mapNotNull { it.unlockColor }.toSet()
        score += unlocked.count { it.isComplete && it.top in sackTargets } * 600.0
        // Ice cluster (v0.35, L200): frozen = destination-only;
        // board improves as the CLOSEST completable iced bottle
        // (single-color partial) approaches complete, because
        // completing one thaws all. Price best closeness heavily
        // so lines bringing its color from unfrozen bottles beat
        // unrelated consolidations.
        val frozenBottles = unlocked.filter { it.frozen && !it.isComplete }
        if (frozenBottles.isNotEmpty()) {
            val bestClose = frozenBottles.maxOf { frozenSolveCloseness(it) }
            // v0.61: 900 let slate->empty beat slate->iced-partial
            // on the L200 board (test red on v0.60 HEAD) — thawing
            // unlocks the whole cluster, price it like a completion.
            score += bestClose * bestClose * 3000.0
            score += frozenBottles.sumOf {
                val c = frozenSolveCloseness(it); c * c * 120.0 }
            score -= frozenBottles.size * 60.0
        }

        // Per-color consolidation: reward gathering a color into one bottle.
        val colors = unlocked.flatMap { it.layers }.filter { it != UNKNOWN }.toSet()
        for (c in colors) {
            val best = unlocked.maxOfOrNull { b -> b.layers.count { it == c } } ?: 0
            val w = if (c in targetColors || c in sackTargets) 22.0 else 11.0
            score += best * best * w
            // Same-color adjacency anywhere (segments of c merged).
            var adj = 0
            for (b in unlocked) for (i in 1 until b.layers.size)
                if (b.layers[i] == c && b.layers[i - 1] == c) adj++
            score += adj * (if (c in targetColors || c in sackTargets) 14.0 else 7.0)
            // Color spread (v0.49): best-bottle consolidation alone
            // ignores how many OTHER bottles still hold stray layers
            // of c — each extra holder is a future pour that must
            // find space, and stray singles under other tops are
            // how boards strand. Price holders beyond the first
            // (complete/sink holders are finished business).
            val holders = unlocked.count { b ->
                !b.isComplete && !b.sinkOnly && c in b.layers }
            if (holders > 1) score -= (holders - 1) *
                if (c in targetColors || c in sackTargets) 55.0 else 35.0
        }
        val emptyCount = unlocked.count { it.isEmpty }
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
            // Key exposure (v0.16): fewer layers above the key layer
            // = closer to unlocking a padlocked cabinet.
            if (b.hasKey) {
                score -= (b.layers.size - 1 - b.keyLayer) * 130.0
                // Sealed key (v0.24, relay 6145-6288): a FULL
                // bottle with the key below its top group can only
                // reopen if the whole top group fits a matching
                // destination — pink x2 poured onto the green-key
                // bottle filled it, the key never poured, the
                // green-padlock cabinet never opened, and the
                // board died game_no_moves 6288. Same near-fatal
                // class as sealed unknowns.
                if (b.free == 0 &&
                    b.keyLayer < b.layers.size - b.topGroup)
                    score -= 900.0
            }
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
                // Burial depth (v0.12, relay 589-644): every known layer
                // poured ON TOP of a hidden layer makes that layer
                // harder to ever reveal. The old score only counted
                // unknowns, so consolidating INTO a "?" bottle scored
                // better than pouring OUT of it: on the fresh 10-bottle
                // board (all 3/4 full, five ??-bottles) the planner
                // filled ??-bottles (2->6 brown, 3->8 orange, 2->5
                // pink), sealing their unknowns under full bottles,
                // and reached a board with no whole-group move at all
                // (agent_stuck 644) while reveal moves (6->2, 8->3)
                // sat unused. Penalize burial per layer above each
                // unknown so the gradient always favors uncovering.
                for (i in b.layers.indices) {
                    if (b.layers[i] == UNKNOWN)
                        score -= (b.layers.size - 1 - i) * 45.0
                }
                if (b.top == UNKNOWN) {
                    // Probability arms (v0.18): value the pending
                    // reveal by the hidden-color distribution —
                    // entropy (information) + expected consolidation
                    // if it matches a color already gathered.
                    // Fully-accounted colors contribute 0 (excluded
                    // from the pool by colorAccounting).
                    val acct = colorAccounting(board)
                    var expectedBest = 0.0
                    for ((c, p) in acct.distribution) {
                        if (c == NEW_COLOR) continue
                        val best = unlocked.maxOfOrNull { bb ->
                            bb.layers.count { it == c } } ?: 0
                        expectedBest += p * best
                    }
                    score += expectedBest * 18.0
                    // Reveal-pending: the executor re-reads the real
                    // color before the next pour, so an unknown top is
                    // information about to arrive, not a defect. The
                    // old score gave it nothing (and removed the
                    // reveal-safest bonus below), taxing every reveal
                    // ~30 points vs sealing the same bottle.
                    score += 90.0
                } else {
                    // Reveal-safest-first: a buried unknown under a
                    // visible top is one pour from reveal; fewest
                    // unknowns = safest.
                    score += 60.0 / unknowns
                }
                // Sealed unknowns: a FULL bottle containing hidden
                // layers can only reopen if its whole top group fits
                // a matching destination — under the whole-group rule
                // that often never happens (relay 633: ??brown-brown
                // and ??orange-orange full, no legal move anywhere).
                // Near-fatal, but below a completion (1000) so a line
                // that seals to finish a color can still win.
                if (b.free == 0) score -= unknowns * 220.0
            }
            // Full MIXED bottle, visible buried colors (v0.31,
            // Stage192 relay 10790): the sealed-unknown penalty
            // above never fired when the buried layers were
            // VISIBLE — 12->5 light-blue filled bottle5
            // [orange,forest,LB,LB] on a no-empty board, sealing
            // forest+orange under a full bottle; death by move29
            // game_no_moves, though 5->6 / 12->6 (consolidate
            // onto the non-full LB bottle, escape space kept)
            // kept the board solvable under BOTH unknown
            // assignments. A full mixed bottle reopens only if
            // its whole top group fits a matching destination;
            // with no empty that space may never exist. Price
            // per buried distinct visible color, worse with no
            // empty. (Transition penalty in transitionAdjustment
            // is the heavy first-move pricing; this state term
            // also rewards lines that OPEN a sealed bottle.)
            if (b.free == 0 && !b.sinkOnly &&
                    b.topGroup in 1 until b.layers.size) {
                val buried = b.layers.dropLast(b.topGroup)
                    .filter { it != UNKNOWN }.distinct().size
                if (buried > 0)
                    // v0.48 (relay 26846): planner sealed mixed
                    // bottles twice (moves 1/7) because freeing
                    // outscored the seal; state price raised.
                    // Frozen boards keep old price: heavier
                    // price broke L200 thaw-first planning.
                    score -= if (board.bottles.any { it.frozen })
                        (260.0 + 150.0 * buried) *
                            if (emptyCount == 0) 1.7 else 1.0
                    else (420.0 + 220.0 * buried) *
                        if (emptyCount == 0) 2.0 else 1.0
            }
        }
        val empties = unlocked.count { it.isEmpty }
        val unfinished = unlocked.any { !it.isEmpty && !it.isComplete }
        // One legalMoves call feeds dead-end + mobility (v0.12 speed:
        // boardScore runs per beam state; it used to call it twice).
        val moves = if (!unfinished) emptyList()
            else precomputedMoves ?: legalMoves(board)
        if (unfinished) {
            score += minOf(empties, 2) * 70.0
            // No-empty boards (v0.12, Level 175): working space is
            // only the free layers in partial bottles, and the
            // whole-group rule makes every pour near-irreversible.
            // Price that danger properly so reveal/freeing lines
            // beat pretty consolidations that strand the board.
            if (empties == 0) score -= 520.0
            val partials = unlocked.filter { !it.isComplete && !it.isEmpty }
            val freeLayers = partials.sumOf { it.free }
            score += minOf(freeLayers, 8) * 10.0
            // A bottle with >=2 free layers can accept a whole group
            // and still leave room; single-free-layer bottles are
            // traps that fill and seal.
            score += partials.count { it.free >= 2 } * 55.0
            score -= partials.count { it.free == 1 } * 35.0
            if (freeLayers <= 2) score -= 250.0
        }
        // Dead end if no legal move AND no reveal pending: a bottle
        // with UNKNOWN top will change when read again (v0.4 sim found
        // the planner refusing to pour the layer covering a "?").
        // But no-moves + reveal pending is a GAMBLE, not safety
        // (v0.18, relay 1741-1752): forest into the sole empty left
        // zero legal moves hinging on the revealed "?" matching a
        // usable top; it didn't and the game showed No Available
        // Moves, while green into the empty exposed a known
        // light-blue with a guaranteed clay pour. Price the gamble
        // far below any line keeping a known legal move, far above
        // a proven dead end (sometimes it is the only move left).
        if (unfinished && moves.isEmpty()) {
            // v0.45: a completed sack-target color means a covered
            // bottle unlock is pending outside the model — the
            // visible no-moves board is a transition, not death
            // (relay 24783-24805). Price like reveal-pending.
            val sackUnlockPending = sackTargets.isNotEmpty() &&
                unlocked.any { it.isComplete && it.top in sackTargets }
            if (sackUnlockPending) score -= 1800.0
            else if (unlocked.none { it.top == UNKNOWN }) score -= 10000.0
            else score -= 1800.0
        }
        // Mobility: few legal moves = fragile (whole-group rule makes
        // space scarce); prefer sequences keeping options open.
        // Stronger when no empty bottle (v0.12).
        if (unfinished) {
            val mobility = effectiveMobility(board, moves)
            val w = if (empties == 0) 2.2 else 1.0
            score -= when (mobility) {
                0 -> 0.0 // dead-end term above (or reveal pending)
                1 -> 300.0 * w
                2 -> 130.0 * w
                3 -> 45.0 * w
                else -> 0.0
            }
            // Top-matching scarcity (v0.31): on a no-empty board
            // a top color with NO matching-top destination that
            // can take its whole group is stranded until some
            // other pour creates the match — each orphan top is
            // a color that cannot move at all. Price orphans so
            // lines preserving/creating top matches (and the
            // escape space in a non-full matching bottle) beat
            // consolidations that strand tops. Full bottles
            // count: their top group is equally stranded.
            // v0.49: one-empty boards too — the empty is one pour
            // from gone, and orphan tops are what the board looks
            // like right after it is spent. Half price there.
            if (empties <= 1) {
                val tops = unlocked.filter { !it.isEmpty && !it.isComplete }
                var orphans = 0
                for (i in tops.indices) {
                    val b = tops[i]; val c = b.top ?: continue
                    if (c == UNKNOWN || b.sinkOnly) continue
                    val hasMatch = tops.indices.any { j ->
                        j != i && tops[j].top == c &&
                            tops[j].free >= b.topGroup &&
                            (tops[j].onlyColor == null ||
                                tops[j].onlyColor == c)
                    }
                    if (!hasMatch) orphans++
                }
                score -= orphans * if (empties == 0) 85.0 else 40.0
            }
        }
        return score
    }

    /** Transition adjustment (v0.12): value of the POUR ITSELF beyond
     *  the resulting board score, accumulated along beam lines.
     *  No-empty boards: reveal-first (pour off a "?" bottle onto a
     *  known top) and freeing a bottle are the only ways to gain
     *  information/space; filling the last partial space with a
     *  non-revealing consolidation seals unknowns and strands the
     *  board (Level 175 relay 589-644). Sealing hidden layers under
     *  a full bottle is near-fatal at any empty count. */
    fun transitionAdjustment(before: Board, move: Move, after: Board): Double {
        val srcBefore = before.bottles[move.from]
        val dstBefore = before.bottles[move.to]
        val srcAfter = after.bottles[move.from]
        val dstAfter = after.bottles[move.to]
        val emptiesBefore = before.bottles.count { !it.locked && it.isEmpty }
        val reveals = srcAfter.top == UNKNOWN &&
            dstBefore.layers.none { it == UNKNOWN }
        val frees = srcAfter.isEmpty && !srcBefore.isEmpty
        val completes = dstAfter.isComplete && !dstBefore.isComplete
        val seals = dstAfter.free == 0 &&
            dstAfter.layers.any { it == UNKNOWN }
        var adj = 0.0
        // Clay-base sink (v0.14): contents committed forever, so a
        // matching pour in is real progress toward its only possible
        // completion; pouring a first color into an EMPTY clay bottle
        // commits that color irrevocably — avoid unless nothing else.
        if (dstBefore.sinkOnly) {
            adj += if (dstBefore.isEmpty) -350.0 else 140.0
        }
        // Completing now beats completing later via an empty-bottle
        // detour (beam peak alone preferred 0->empty over 0->purple x3
        // completing the rack target on the low-lock fixture).
        if (completes) adj += 800.0
        // Completion into a no-moves + reveal-pending board is NOT
        // the v0.18 reveal gamble: completing may unlock a sack /
        // rack phase (new bottles), and the executor replans after
        // the unlock — same exemption immediateDeadEnd already
        // grants. Cancel the boardScore gamble penalty exactly.
        if (completes && legalMoves(after).isEmpty() &&
            after.bottles.any { !it.locked && it.top == UNKNOWN })
            adj += 1800.0
        if (completes && before.bottles.any {
                it.locked && it.unlockColor == move.color }) adj += 600.0
        // Ice (v0.35, L200): thawing the cluster is an unlock
        // transition — price above plain completion. Frozen is
        // destination-only: pours INTO a single-color iced
        // partial earn closeness bonus (bring its color from
        // unfrozen); pour into EMPTY frozen without completing
        // commits/traps that color — penalized like empty clay.
        val thaws = dstBefore.frozen && completes
        if (thaws) adj += 2600.0
        else if (dstBefore.frozen && !dstBefore.isComplete) {
            if (dstBefore.isEmpty) adj -= 350.0
            else {
                val gain = frozenSolveCloseness(dstAfter.copy(frozen = true)) -
                    frozenSolveCloseness(dstBefore)
                adj += 2000.0 * gain + 60.0 * move.amount // v0.61: was 500, slate->empty beat slate->iced (timing-flaky)
            }
        }
        // Key progress (v0.16): pouring the key layer itself, or
        // uncovering it (key becomes top), likely opens a cabinet.
        if (srcBefore.hasKey &&
            srcBefore.keyLayer >= srcBefore.layers.size - move.amount)
            adj += 500.0
        else if (srcAfter.hasKey &&
            srcAfter.keyLayer == srcAfter.layers.size - 1 &&
            srcBefore.keyLayer < srcBefore.layers.size - 1)
            adj += 300.0
        if (seals && !completes) {
            adj -= 1150.0
            // Sealing unknowns whose hidden pool still holds many
            // unaccounted layers of gathered colors is worse: those
            // colors may be trapped under the seal (v0.18).
            val acct = colorAccounting(before)
            adj -= acct.remaining.values.sum() * 18.0 *
                hiddenEntropy(before)
            // Sealing on a no-empty board is worse: no working space
            // to reopen the sealed bottle (Level 175: red into
            // ??red frees a bottle but seals two unknowns; pouring
            // ??red onto red reveals first and must win).
            if (emptiesBefore == 0) adj -= 650.0
        }
        else if (dstBefore.layers.any { it == UNKNOWN } && !reveals)
            adj -= 180.0 // pours onto buried unknowns, burying deeper
        // Key sealing (v0.24, relay 6145-6288): pouring ONTO a
        // bottle whose key layer sits below its top buries the
        // key deeper; filling that bottle full seals it (pink
        // 9->2 over the green key, cabinet never opened, death
        // 6288). Price the full seal like sealing unknowns, and
        // any extra burial at all below a consolidation.
        if (dstBefore.hasKey &&
            dstBefore.keyLayer < dstBefore.layers.size - dstBefore.topGroup) {
            adj -= if (dstAfter.free == 0 && !completes) 2200.0 else 300.0
        }
        // Mixed-bottle sealing, VISIBLE buried colors (v0.31,
        // Stage192 relay 10790; extra bottle ~900 coins, so a
        // dead board is a ~900-coin event — price it that way).
        // Filling a mixed bottle full seals every buried color
        // under the top group; reopening needs a matching
        // destination with room for the WHOLE group, which a
        // no-empty board may never offer. The old pricing only
        // covered buried UNKNOWN layers (seals above) plus a
        // flat -240 for filling the last partial space, so
        // 12->5 LB filling [orange,forest,LB,LB] beat 12->6 /
        // 5->6 onto the non-full LB bottle by ~230 and the
        // board died at move29. Heavy penalty per buried
        // distinct visible color, ~1.8x with no empty.
        // Discounts only for a CLEAN reopen path: the pour
        // frees the source (new empty takes the top group), or
        // another same-top bottle can take the whole top group
        // without itself filling over buried layers (pouring
        // 5->6 after 12->5 would fill bottle6 over its "?",
        // transferring the seal — not clean, no discount).
        // A reveal on the source offsets part, never all.
        val buriedVisible = if (dstAfter.free == 0 && !completes &&
                !dstBefore.sinkOnly && dstAfter.topGroup in 1 until dstAfter.layers.size)
            dstAfter.layers.dropLast(dstAfter.topGroup)
                .filter { it != UNKNOWN }.distinct().size else 0
        if (buriedVisible > 0) {
            var p = 900.0 + 320.0 * buriedVisible
            if (emptiesBefore == 0) p *= 1.8
            val cleanReopen = frees || after.bottles.indices.any { i ->
                val o = after.bottles[i]
                i != move.to && !o.locked && !o.isComplete &&
                    o.free >= dstAfter.topGroup &&
                    (o.isEmpty || (o.top == move.color &&
                        (o.free > dstAfter.topGroup ||
                            o.layers.all { it == move.color })))
            }
            // v0.48: frees-discount was 0.35 flat — the freed
            // empty is the sole working space and gets spent
            // before the seal reopens, esp. with racks/locked
            // bottles still to unlock (relay 26846 moves 1/7).
            if (cleanReopen) p *= when {
                before.bottles.any { it.frozen } -> 0.35
                before.bottles.any { it.locked } -> 0.7
                else -> 0.5 }
            if (reveals) p *= 0.6
            adj -= p
        } else if (dstAfter.free == 1 && !completes && !dstBefore.sinkOnly &&
                (emptiesBefore == 0 ||
                    (emptiesBefore == 1 &&
                        before.bottles.none { it.frozen })) &&
                dstAfter.topGroup in 1 until dstAfter.layers.size) {
            // Near-seal (v0.31): leaving a mixed bottle one layer
            // from full on a no-empty board spends its escape
            // space; the next matching pour seals it. Smaller
            // than the full seal, still priced.
            val buried = dstAfter.layers.dropLast(dstAfter.topGroup)
                .filter { it != UNKNOWN }.distinct().size
            if (buried > 0) adj -= 240.0 + 110.0 * buried
        }
        // Prefer consolidation onto a NON-FULL same-top bottle
        // (v0.31): when another same-color destination would
        // fill a mixed bottle, choosing the destination that
        // stays non-full preserves escape space — bonus so the
        // class move (5->6 / 12->6 on Stage192) wins outright,
        // not just by the seal penalty on the alternative.
        if (emptiesBefore == 0 && !dstBefore.isEmpty &&
                dstBefore.top == move.color && dstAfter.free >= 1 &&
                before.bottles.indices.any { i ->
                    val o = before.bottles[i]
                    i != move.to && i != move.from && !o.locked &&
                        !o.isComplete && o.top == move.color &&
                        o.free == move.amount &&
                        o.layers.any { it != move.color }
                }) adj += 260.0
        // v0.23 expected reveal value: probability the revealed
        // color (color-count pool) matches a usable top / anchor
        // with free space, vs strands as a distinct top. Analytic
        // one-step Monte Carlo over the hidden pool.
        if (reveals) {
            val acct = colorAccounting(before)
            var matchP = 0.0
            // v0.49: an empty bottle is NOT a match — pouring the
            // revealed layer into it spends the empty, the exact
            // cost reveal EV is meant to weigh. Empty-only landing
            // earns a small fraction; a real matching top/tag/clay
            // destination earns full probability.
            val hasEmptyLanding = after.bottles.indices.any { i ->
                i != move.from && !after.bottles[i].locked &&
                    after.bottles[i].isEmpty }
            for ((c, p) in acct.distribution) {
                if (c == NEW_COLOR) continue
                val usable = after.bottles.indices.any { i ->
                    i != move.from && !after.bottles[i].locked &&
                        !after.bottles[i].isComplete &&
                        after.bottles[i].free > 0 &&
                        after.bottles[i].top == c &&
                        (after.bottles[i].onlyColor == null ||
                            after.bottles[i].onlyColor == c)
                }
                if (usable) matchP += p
                else if (hasEmptyLanding) matchP += p * 0.2
            }
            adj += (matchP - 0.45) * 700.0
        }
        // Exposed known top (v0.49 picking): pouring off a bottle
        // exposes a new top — previously priced only under racks
        // (v0.38). Exposing a color with a matching destination
        // (especially one it completes next pour) is real
        // progress; exposing a stranded distinct top on a
        // no-empty board is how distinct-tops deaths start.
        val exposed = srcAfter.top?.takeIf {
            it != UNKNOWN && srcBefore.layers.size > move.amount }
        if (exposed != null && !srcAfter.isEmpty) {
            val group = srcAfter.topGroup
            var matching = false; var completesNext = false
            var emptyLanding = false
            for (i in after.bottles.indices) {
                if (i == move.from) continue
                val o = after.bottles[i]
                if (o.locked || o.isComplete) continue
                if (o.isEmpty && (o.onlyColor == null ||
                        o.onlyColor == exposed)) emptyLanding = true
                if (o.top == exposed && o.free >= group &&
                    (o.onlyColor == null || o.onlyColor == exposed)) {
                    matching = true
                    if (o.isSingleColor &&
                        o.layers.size + group == o.capacity)
                        completesNext = true
                }
            }
            adj += when {
                completesNext -> 420.0
                matching -> 240.0
                emptyLanding -> 60.0
                else -> if (emptiesBefore == 0) -450.0 else -260.0
            }
        }
        if (emptiesBefore == 0) {
            if (reveals) adj += 280.0 + 160.0 * hiddenEntropy(before)
            if (frees) adj += 320.0
            if (!reveals && !frees && !completes) {
                adj -= 140.0 // non-revealing consolidation, no space gained
                if (dstAfter.free == 0) adj -= 240.0 // fills last partial space
                else if (dstAfter.free == 1) adj -= 120.0
            }
        } else {
            if (reveals) adj += 160.0 + 160.0 * hiddenEntropy(before)
            val emptiesAfter = after.bottles.count { !it.locked && it.isEmpty }
            // Spending the LAST empty (v0.31, ~900-coin dead-board
            // pricing): was a flat -180, far below the cost of
            // the death it risks. Now 900-class, discounted only
            // when the pour itself completes a bottle (unlock /
            // space transition) or reveals a hidden top (the
            // information may reopen the board) — and even then
            // it is priced, never free. Pouring a whole bottle
            // into the empty frees the source, so emptiesAfter
            // stays >=1 and this never fires on a swap.
            if (emptiesAfter == 0 && !frees)
                adj -= when {
                    completes -> 300.0
                    reveals -> 520.0
                    else -> 950.0
                }
        }
        return adj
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
        if (before.bottles[move.to].frozen && dstAfter.isComplete)
            r.add("COMPLETES iced bottle ${move.to} — solves it, ice cluster breaks/thaws")
        else if (before.bottles[move.to].frozen)
            r.add("pours INTO iced bottle ${move.to} toward completing it (destination-only; completing breaks ice)")
        if (before.bottles[move.to].sinkOnly)
            r.add("into clay-base bottle ${move.to} (pour-in only, matching color, committed)")
        else if (before.bottles[move.to].onlyColor == move.color)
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
        if (before.bottles.none { !it.locked && it.isEmpty } &&
            after.bottles[move.from].top == UNKNOWN &&
            before.bottles[move.to].layers.none { it == UNKNOWN })
            r.add("reveal-first on no-empty board")
        if (move.color in targetColors) r.add("rack target color")
        if (before.bottles[move.from].hasKey &&
            before.bottles[move.from].keyLayer >=
                before.bottles[move.from].layers.size - move.amount)
            r.add("pours the KEY layer (may unlock cabinet)")
        else if (after.bottles[move.from].hasKey &&
            after.bottles[move.from].keyLayer ==
                after.bottles[move.from].layers.size - 1)
            r.add("exposes the key layer on top")
        if (after.bottles.count { !it.locked && it.isEmpty } == 0 &&
            after.bottles.any { !it.locked && !it.isEmpty && !it.isComplete })
            r.add("WARNING: leaves no empty bottle")
        // v0.12: filling a bottle that still contains hidden layers
        // seals them under a full bottle (relay 644 stuck board).
        val sealedUnknowns = dstAfter.layers.count { it == UNKNOWN }
        if (dstAfter.free == 0 && sealedUnknowns > 0)
            r.add("WARNING: seals $sealedUnknowns hidden layer(s) in full bottle ${move.to}")
        else if (sealedUnknowns > 0)
            r.add("pours onto buried hidden layer(s) in bottle ${move.to}")
        // v0.31 Stage192: visible buried colors sealed by a
        // full mixed bottle — same warning class as hidden.
        if (dstAfter.free == 0 && !dstAfter.isComplete &&
                dstAfter.topGroup in 1 until dstAfter.layers.size) {
            val buried = dstAfter.layers.dropLast(dstAfter.topGroup)
                .filter { it != UNKNOWN }.distinct()
            if (buried.isNotEmpty())
                r.add("WARNING: fills MIXED bottle ${move.to} full, sealing " +
                    "visible color(s) ${buried.joinToString(",")} under the top group")
        }
        if (before.bottles[move.to].isEmpty &&
                before.bottles.count { !it.locked && it.isEmpty } == 1 &&
                after.bottles.none { !it.locked && it.isEmpty })
            r.add("WARNING: spends the LAST empty bottle (~900-coin dead-board risk)")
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
        maxMillis: Long = 250,
        forbidden: Set<Pair<Int, Int>> = emptySet(),
        excludedSources: Set<Int> = emptySet(),
        racks: Int = 0,
        lastMove: Move? = null
    ): PartialPlan? {
        // v0.21: racks remaining = a reveal may add bottles after
        // the next pour/completion; the last empty must survive it.
        val allowSwap = racks > 0
        // v0.22 (relay 4491-4503): the v0.21 exemption of the
        // current canonical state from history made empty-swap
        // ping-pong forever (4->1 purple, then 1->4 purple, same
        // score): a swap lands on the SAME canonical state, and
        // exempting it meant anti-loop never saw the revisit.
        // Executor history holds pre-move + verified post-move
        // canonical states, so a first swap (current state not
        // yet in history at plan time) stays legal exactly once;
        // the swap-back lands on a visited state and is excluded
        // whenever any alternative exists.
        val effHistory = history
        fun isEmptySwap(m: Move): Boolean {
            val src = board.bottles[m.from]; val dst = board.bottles[m.to]
            // v0.35: pouring into an empty ICED bottle commits
            // the color / can complete+thaw — never a swap.
            if (dst.frozen) return false
            return dst.isEmpty && dst.onlyColor == null &&
                src.isSingleColor && m.amount == src.layers.size
        }
        val t0 = System.currentTimeMillis()
        // Speed (v0.12, Sonam: "make it faster"): planning budget
        // ~300ms typical. 12+ bottle boards (3 rows / rack phase
        // transition) get a narrower, shallower beam; the executor
        // replans after every pour, so horizon beyond ~6 mostly
        // re-derives the same first move. Time cap is checked inside
        // expansion too, not just between depths.
        // v0.23: plan time was 1-24ms live (verify dominates at
        // 2-3.3s/move) — spend it. Deeper horizon when racks/key
        // transitions are in play, wider beam on small boards.
        // v0.31: no-empty boards are the ~900-coin death zone —
        // search them at full depth too, so all-lines-die is
        // detected earlier/deeper, before the fatal pour.
        val effDepth = minOf(maxDepth,
            if (racks > 0 || board.bottles.any { it.hasKey } ||
                board.bottles.any { it.frozen && !it.isComplete } ||
                board.bottles.none { !it.locked && it.isEmpty }) 12 else 10)
        val effBeam = if (board.bottles.size > 10) minOf(beamWidth, 100) // v0.59 memory cap
            else minOf(beamWidth, 220)
        // Suspect-source exclusion (v0.20): a source whose pour
        // had no effect twice (wood remnant/unreadable) is
        // excluded for one cycle — hard exclusion, unlike
        // forbidden pairs which yield when no alternative.
        val firstMoves = legalMoves(board, allowSwap)
            .filter { it.from !in excludedSources }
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
            val next = legalMoves(after, allowSwap)
            // Dead end: no moves, or the ONLY moves undo this pour
            // (oscillation the game treats as no progress).
            return next.isEmpty() || next.all { it.from == m.to && it.to == m.from }
        }
        var viable = firstMoves.filter { !immediateDeadEnd(board, it) }
        // Mobility reserve (v0.21, relay 3364 + 4441-4444: stage
        // failed twice the same way — planner spent the last empty
        // / consolidated into a distinct-tops no-empty board, game
        // showed No Available Moves; second time it KNEW all lines
        // died, score -7617, and poured anyway). Hard rules when a
        // mobility-safe alternative exists, exempting moves that
        // complete a bottle, pour/expose a key layer, or complete
        // a sack/rack target color (unlock transitions outside
        // the model):
        //  - never leave zero known legal moves (unknown top is a
        //    gamble, not mobility — v0.18 logic, now hard);
        //  - spending the LAST empty requires >=2 legal moves left;
        //  - exact 3-ply mobility: all lines dead within 3 plies
        //    loses to any alternative surviving 3 plies.
        // v0.23 post-mortem (relay 4584-4722, v0.22 death): unlock
        // transitions were EXEMPT from mobility, but they are the
        // most dangerous moves on the board — pouring the key
        // layer triggered the rack reveal (7->9 bottles) onto a
        // NO-EMPTY board because green->empty (key expose) had
        // consumed the last empty, exempt. Reveal lands full
        // bottles; without an empty or a pending completion to
        // free space, the board death-spirals (game_no_moves
        // 4720). Exemption now requires the transition to leave
        // an empty bottle (or free the source).
        fun poursKeyOn(b: Board, m: Move): Boolean {
            val src = b.bottles[m.from]
            return src.hasKey && src.keyLayer >= src.layers.size - m.amount
        }
        fun poursKey(m: Move): Boolean = poursKeyOn(board, m)
        fun exposesKey(m: Move): Boolean {
            val src = board.bottles[m.from]
            val afterSrc = apply(board, m).bottles[m.from]
            return afterSrc.hasKey &&
                afterSrc.keyLayer == afterSrc.layers.size - 1 &&
                src.keyLayer < src.layers.size - 1
        }
        fun triggersTransition(m: Move): Boolean =
            completes(board, m) || poursKey(m) || exposesKey(m) ||
                thawsIce(board, m) // v0.35 ice thaw = unlock transition
        // Sack-target completion (v0.45, relay 24783-24805): covered
        // sacks unlock when their icon color is completed, a
        // transition outside the visible model — exactly like a key
        // pour or ice thaw. The planner already priced completing a
        // sack target (boardScore/transition +600 each), but a line
        // completing one DEEPER than the first move got no surviving
        // credit: after 10->6 magenta exposed pink and 10->11 would
        // complete pink (sack target, pink x3 waiting), the visible
        // board has zero legal moves, so the line was scored
        // peak-3000 "all lines die" and lost to 13->6 green into the
        // last empty (-2502 vs -3329), whose green completion
        // unlocks nothing and died game_no_moves 24805. A sack
        // target already complete at plan time earns no credit (its
        // sack evidently did not unlock / is not this transition).
        val sackTargets = board.bottles.filter { it.locked }
            .mapNotNull { it.unlockColor }.toSet()
        val sackDoneAtStart = board.bottles.filter { it.isComplete }
            .mapNotNull { it.top }.toSet()
        fun sackCompletedIn(b: Board): Boolean = sackTargets.isNotEmpty() &&
            b.bottles.any { it.isComplete && it.top in sackTargets &&
                it.top !in sackDoneAtStart }
        // First move exposes a sack-target color whose completion is
        // the very next pour (relay 24783: magenta out, pink on top,
        // pink x3 waiting in bottle 11).
        fun sackCompletionNextPly(m: Move): Boolean {
            if (sackTargets.isEmpty()) return false
            val after = apply(board, m)
            return legalMoves(after, allowSwap).any {
                it.color in sackTargets && it.color !in sackDoneAtStart &&
                    completes(after, it) }
        }
        fun exempt(m: Move): Boolean {
            if (!triggersTransition(m)) return false
            val after = apply(board, m)
            return after.bottles.any { it.isEmpty && !it.locked }
        }
        fun legalAfter(b: Board, m: Move): List<Move> =
            legalMoves(apply(b, m), allowSwap).filter {
                !(it.from == m.to && it.to == m.from) }
        fun survivesPlies(b: Board, plies: Int, prev: Move?): Boolean {
            if (b.isGoal()) return true
            val moves = legalMoves(b, allowSwap).filter {
                prev == null || !(it.from == prev.to && it.to == prev.from) }
            if (moves.isEmpty()) return false
            if (plies <= 0) return true
            return moves.any { survivesPlies(apply(b, it), plies - 1, it) }
        }
        // Completion chain within N plies (v0.24 exemption,
        // hoisted v0.31 for the hard last-empty rule below).
        val completionMemo = HashMap<String, Boolean>()
        fun completionReachable(start: Board, plies: Int): Boolean {
            val memoKey = start.canonical() + "|" + plies
            completionMemo[memoKey]?.let { return it }
            val base = start.bottles.count { it.isComplete }
            var frontier = listOf(start)
            val seen = HashSet<String>()
            seen.add(start.canonical())
            var result = false
            var done = false
            for (step in 0 until plies) {
                if (done) break
                val next = ArrayList<Board>()
                for (st in frontier) {
                    if (done) break
                    for (mm in legalMoves(st, allowSwap)) {
                        val a = apply(st, mm)
                        if (a.bottles.count { it.isComplete } > base) {
                            result = true; done = true; break
                        }
                        if (seen.add(a.canonical())) next.add(a)
                        if (seen.size > 6000) { done = true; break }
                    }
                }
                frontier = next
                if (frontier.isEmpty()) break
            }
            completionMemo[memoKey] = result
            return result
        }
        // v0.54 (relay 37446-37492): exact key-pour reachability.
        // BFS from a board: can any legal line pour a key layer
        // within [plies]? Cap-exceeded = unknown = true (never
        // penalize on a guess). Memoized per canonical+plies.
        val keyReachMemo = HashMap<String, Boolean>()
        fun keyPourReachable(start: Board, plies: Int): Boolean {
            if (start.bottles.none { it.hasKey && !it.isComplete })
                return false
            val memoKey = start.canonical() + "|" + plies
            keyReachMemo[memoKey]?.let { return it }
            var frontier = listOf(start)
            val seen = HashSet<String>()
            seen.add(start.canonical())
            var result = false
            var capped = false
            for (step in 0 until plies) {
                if (result || capped) break
                val next = ArrayList<Board>()
                for (st in frontier) {
                    if (result || capped) break
                    for (mm in legalMoves(st, allowSwap)) {
                        if (poursKeyOn(st, mm)) {
                            result = true; break
                        }
                        val a = apply(st, mm)
                        if (seen.add(a.canonical())) next.add(a)
                        if (seen.size > 8000) { capped = true; break }
                    }
                }
                frontier = next
                if (frontier.isEmpty()) break
            }
            val out = result || capped
            keyReachMemo[memoKey] = out
            return out
        }
        fun mobilitySafe(m: Move): Boolean {
            if (exempt(m)) return true
            val after = apply(board, m)
            val legal = legalAfter(board, m)
            if (legal.isEmpty()) return false
            // v0.45: exposing a sack target that completes next ply
            // is an unlock transition in two pours — mobility rules
            // (last-empty spend, thin legal count, exact-ply death
            // in the visible model) must not filter it out in favor
            // of a prettier consolidation that unlocks nothing
            // (relay 24783-24805).
            if (sackCompletionNextPly(m)) return true
            // v0.24: filling a bottle full over a buried key
            // seals the key (relay 6147 pink 9->2 over the green
            // key; cabinet never opened, game_no_moves 6288).
            // Unsafe whenever a mobility-safe alternative exists.
            val dstB = board.bottles[m.to]
            val dstA = after.bottles[m.to]
            if (dstA.free == 0 && dstB.hasKey &&
                dstB.keyLayer < dstB.layers.size - dstB.topGroup &&
                !completes(board, m)) return false
            val spendsLastEmpty = board.bottles[m.to].isEmpty &&
                after.bottles.none { it.isEmpty && !it.locked }
            // v0.31 (~900-coin pricing): spending the last empty
            // needs rich mobility (>=3 known moves), not merely
            // >=2 — unless it reveals a hidden top (information
            // may reopen the board; still needs >=2, checked
            // here before the reveal exemption below).
            val revealsTop = after.bottles[m.from].top == UNKNOWN &&
                board.bottles[m.to].layers.none { it == UNKNOWN }
            if (spendsLastEmpty && legal.size < if (revealsTop) 2 else 3)
                return false
            // v0.31 hard rule (relay 12919 death: last empty
            // spent move8 on slate WITH the planner warning
            // attached, no-empty consolidation death spiral,
            // provably unsolvable by move19, zero legal moves;
            // restart solved in 9): spending the last empty is
            // mobility-UNSAFE whenever a safe alternative exists,
            // unless it reveals a hidden top or starts a
            // completion chain within 5 plies. Pricing alone
            // (even 900-class) still let the warned spend win
            // when its line scored prettiest. If every move
            // spends it, the safe filter yields and the best
            // spend is still chosen — never a stall.
            if (spendsLastEmpty && !revealsTop &&
                    !completionReachable(after, 5))
                return false
            // v0.23: a transition (key expose/pour, completion)
            // landing on a no-empty board with racks remaining is
            // unsafe unless mobility is rich (>=3 known moves):
            // the reveal adds full bottles, not space.
            if (racks > 0 && triggersTransition(m) &&
                after.bottles.none { it.isEmpty && !it.locked } &&
                legal.size < 3) return false
            // Reveal-pending exemption: a pour exposing a "?" top
            // changes the real board on re-read; exact-ply model
            // death (unknown tops unpourable in-model) must not
            // hard-exclude it in favor of sealing those unknowns
            // (level175 fixture: 10->2 reveal vs 2->10 seal).
            // Zero known legal moves above stays unsafe (gamble).
            val reveals = after.bottles[m.from].top == UNKNOWN &&
                board.bottles[m.to].layers.none { it == UNKNOWN }
            if (reveals) return true
            // v0.31: exact survival one ply deeper on no-empty
            // boards (branching there is small; death is not).
            val noEmpty = board.bottles.none { !it.locked && it.isEmpty }
            return survivesPlies(after, if (noEmpty) 3 else 2, m)
        }
        val safeMoves = viable.filter { mobilitySafe(it) }
        if (safeMoves.isNotEmpty()) viable = safeMoves
        // Anti-loop (v0.18, Level 179 red cycle 9->4, 4->3, 9->4...):
        // a first move landing on an already-visited canonical state
        // (history includes refinement-accepted boards) or explicitly
        // forbidden by the executor's cycle detector is excluded
        // whenever any alternative exists. The old -600 history
        // penalty was outweighed by completion bonuses, so the cycle
        // repeated until the 4-visit stop.
        val nonLooping = viable.filter {
            (it.from to it.to) !in forbidden &&
                apply(board, it).canonical() !in effHistory }
        if (nonLooping.isNotEmpty()) viable = nonLooping
        else {
            // v0.22: every mobility-safe move loops (e.g. only
            // empty-swaps survive the safe filter and the state
            // is already visited). Anti-loop outranks mobility:
            // a mobility-unsafe progress move beats shuffling.
            // No immediateDeadEnd filter: on a swap-or-die board
            // every progress move is a model dead end (rack/sack
            // unlock outside model) — all-die philosophy already
            // prefers a dying reveal trigger over stalling, and
            // over looping.
            val freshFirst = firstMoves.filter {
                (it.from to it.to) !in forbidden &&
                    apply(board, it).canonical() !in effHistory }
            if (freshFirst.isNotEmpty()) viable = freshFirst
        }
        // v0.22 anti-ping-pong: never reverse the last executed
        // move, and never empty-swap twice consecutively (a swap
        // makes zero canonical progress; a second one is pure
        // shuffle), whenever an alternative exists. Executor
        // cycle pairs needed 2 repeats within 6 moves — too slow.
        // v0.32 crash guard (relay 13300): lastMove indices come
        // from a previous board; after prompt reads the
        // bottle count can shrink (13 -> 7) and stale indices
        // (11) crashed the executor. Out-of-range = no last move.
        val lastMoveSafe = lastMove?.takeIf {
            it.from in board.bottles.indices && it.to in board.bottles.indices }
        if (lastMoveSafe != null) {
            // Amount may be 0 (executor passes indices only): a
            // swap leaves source empty + destination single-color.
            val lastWasSwap = board.bottles[lastMoveSafe.to].isSingleColor &&
                board.bottles[lastMoveSafe.from].isEmpty
            val noReverse = viable.filter {
                !(it.from == lastMoveSafe.to && it.to == lastMoveSafe.from) &&
                    !(lastWasSwap && isEmptySwap(it)) }
            if (noReverse.isNotEmpty()) viable = noReverse
        }
        // v0.22 swap gating: an empty-swap is a rack-reveal
        // trigger / empty-preservation device, not progress.
        // If any mobility-safe non-swap move exists (consolida-
        // tion, reveal, key), the swap is not needed — drop it.
        // It survives only when every safe alternative would
        // consume the last empty (v0.21 relay 4281/4409 boards).
        val safeNonSwap = viable.filter { !isEmptySwap(it) && mobilitySafe(it) }
        if (safeNonSwap.isNotEmpty())
            viable = viable.filter { !isEmptySwap(it) }
        // v0.29 (relay 7612-7672, L186): light-blue x3 ping-pong
        // 0->2, 2->0, 0->2. Every progress move (yellow/green/
        // purple into the empty) was mobility/history-filtered,
        // leaving ONLY the empty-swap viable; the reverse ban and
        // anti-loop filters above all "yield when no alternative",
        // resurrecting the swap-back forever. Hard bans now:
        // reverse of last move, second consecutive swap, swap
        // landing on a visited state, and any move landing on a
        // visited state when it is a swap/reverse — never chosen.
        // If that empties viable, all-die fresh progress is tried
        // below; if none, return null (stuck) rather than shuffle.
        // An empty-swap also must enable a NEW canonical move
        // (e.g. freeing a normal empty from behind a tagged one);
        // a swap whose reachable canonical results were already
        // reachable pre-swap is zero progress and banned outright
        // once the current state is in history (already swapped).
        fun swapEnablesNew(m: Move): Boolean {
            val beforeResults = legalMoves(board, allowSwap)
                .map { apply(board, it).canonical() }.toSet()
            val after = apply(board, m)
            return legalMoves(after, allowSwap)
                .any { apply(after, it).canonical() !in beforeResults &&
                    apply(after, it).canonical() != board.canonical() }
        }
        fun hardBanned(m: Move): Boolean {
            if (lastMoveSafe != null && m.from == lastMoveSafe.to &&
                m.to == lastMoveSafe.from) return true
            if (isEmptySwap(m)) {
                val lastWasSwap = lastMoveSafe != null &&
                    board.bottles[lastMoveSafe.to].isSingleColor &&
                    board.bottles[lastMoveSafe.from].isEmpty
                if (lastWasSwap) return true
                if (board.canonical() in effHistory) return true
                if (!swapEnablesNew(m) &&
                    apply(board, m).canonical() in effHistory) return true
            }
            return false
        }
        viable = viable.filter { !hardBanned(it) }
        // All-lines-die fallback (v0.19, Level 179 fresh): every
        // first move is an immediate dead end in the model (blue
        // consolidation reveals pink, but no pink destination
        // yet — sack/cabinet unlocks are outside the model).
        // Returning null stalled the agent; instead rank the
        // dying moves and prefer reveal/consolidation with the
        // highest transition (entropy) value. Anti-loop still
        // applies when an alternative exists.
        var allDie = false
        if (viable.isEmpty()) {
            allDie = true
            val fresh = firstMoves.filter {
                (it.from to it.to) !in forbidden &&
                    !hardBanned(it) && !isEmptySwap(it) &&
                    apply(board, it).canonical() !in effHistory }
            // v0.29: never resurrect a banned swap/reverse/history
            // move as a last resort — that was the ping-pong.
            // No fresh progress move = genuinely stuck; return
            // null so the executor stops with the board intact
            // (undo/manual) instead of shuffling until loop guard.
            if (fresh.isEmpty()) return null
            viable = fresh
        }

        data class State(val board: Board, val first: Move, val depth: Int,
                         val score: Double, val prev: Move?, val key: String,
                         val moves: List<Move>,
                         // v0.54: line already poured a key layer
                         // (unlock transition outside the model).
                         val keyPoured: Boolean = false)
        fun stateScore(b: Board, depth: Int, key: String, transitionBonus: Double,
                       moves: List<Move>): Double {
            // Depth discount (v0.10): completing sooner / preserving
            // mobility now beats the same peak reached later.
            // Transition bonus (v0.12) accumulates reveal/free/seal
            // value along the line; canonical key is cached in the
            // state instead of recomputed for history + dedup.
            var s = boardScore(b, targetColors, moves) - depth * 15.0 + transitionBonus
            if (key in effHistory) s -= 2500.0
            return s
        }
        // Survival-aware scoring (v0.10, watcher brute-force at relay
        // move 9): peak intermediate score let greedy consolidations
        // that die 3 moves later win. Track best SURVIVING line per
        // first move (reaches horizon, goal, or a reveal-pending
        // unknown top) separately from peak; a first move whose
        // lines all die inside the horizon is penalized, however
        // pretty the intermediate board looked.
        // Reveal-pending counts as surviving only if a KNOWN legal
        // move also remains (v0.18, relay 1741-1752): unknown top +
        // zero legal moves is a coin flip on the revealed color,
        // not survival — crediting it let forest->empty (dead unless
        // "?" matched) beat green->empty (known light-blue follow-up).
        // v0.61 (relay 45083-45093, Dec 30): reveal-pending credit
        // also requires a legal move that does not seal a hidden
        // layer in a full mixed bottle. That board's sole move
        // (blue 2->9) filled bottle 9 over its "?" bottom layer —
        // credited "surviving", executor then correctly stopped
        // on the terminal pour. A sealing-only move is a dying
        // line, not survival; ranking it as surviving masks
        // all-lines-die one ply earlier, where alternatives exist.
        fun survivingTerminal(b: Board, keyPoured: Boolean = false): Boolean =
            b.isGoal() || (b.bottles.any { !it.locked && it.top == UNKNOWN } &&
                legalMoves(b, allowSwap).any { m ->
                    val after = apply(b, m)
                    val dst = after.bottles[m.to]
                    completes(b, m) || dst.free > 0 ||
                        dst.layers.none { it == UNKNOWN }
                }) ||
                // v0.45: completing a sack-target color unlocks a
                // covered bottle outside the model — the line
                // survives the transition even if the visible board
                // momentarily has no legal move (relay 24783-24805:
                // pink completion was scored as death).
                sackCompletedIn(b) ||
                // v0.54: pouring a key layer is the same class of
                // unlock transition (padlocked cabinet opens
                // outside the model) — surviving credit, relay
                // 37446-37492.
                keyPoured
        val bestPeakByFirst = HashMap<Move, Double>()
        val bestSurvivingByFirst = HashMap<Move, Double>()
        // v0.49 robustness: best surviving line alone treats a
        // first move with ONE surviving thread the same as one
        // with twenty — under hidden layers the single thread is
        // a coin flip. Count distinct surviving states per first
        // move; breadth earns a capped bonus at ranking time.
        val survivingKeysByFirst = HashMap<Move, HashSet<String>>()
        fun record(state: State, surviving: Boolean) {
            if (state.score > (bestPeakByFirst[state.first]
                    ?: Double.NEGATIVE_INFINITY))
                bestPeakByFirst[state.first] = state.score
            if (surviving) {
                survivingKeysByFirst.getOrPut(state.first) { HashSet() }
                    .add(state.key)
                if (state.score > (bestSurvivingByFirst[state.first]
                        ?: Double.NEGATIVE_INFINITY))
                    bestSurvivingByFirst[state.first] = state.score
            }
        }
        val transitionBonus = java.util.IdentityHashMap<State, Double>()
        var frontier = viable.map { m ->
            val after = apply(board, m)
            val key = after.canonical()
            val moves = legalMoves(after, allowSwap)
            State(after, m, 1,
                stateScore(after, 1, key, transitionAdjustment(board, m, after), moves),
                m, key, moves, keyPoured = poursKey(m))
        }
        for (s in frontier) {
            transitionBonus[s] = transitionAdjustment(board, s.first, s.board)
            record(s, survivingTerminal(s.board, s.keyPoured) || effDepth <= 1)
        }
        var depth = 1
        while (depth < effDepth && frontier.isNotEmpty() &&
                System.currentTimeMillis() - t0 < maxMillis) {
            val next = ArrayList<State>()
            for (s in frontier) {
                if (System.currentTimeMillis() - t0 >= maxMillis) break
                var expanded = false
                for (m in s.moves) {
                    val prev = s.prev
                    if (prev != null && m.from == prev.to && m.to == prev.from) continue
                    if (immediateDeadEnd(s.board, m)) continue
                    expanded = true
                    val after = apply(s.board, m)
                    val key = after.canonical()
                    val childMoves = legalMoves(after, allowSwap)
                    val adj = transitionAdjustment(s.board, m, after)
                    // Positive transition value decays with depth so
                    // lines cannot farm reveal/free bonuses by
                    // emptying/refilling; seal penalties stay full.
                    val bonus = (transitionBonus[s] ?: 0.0) +
                        if (adj > 0) adj / (depth + 1) else adj
                    val child = State(after, s.first, depth + 1,
                        stateScore(after, depth + 1, key, bonus, childMoves),
                        m, key, childMoves,
                        keyPoured = s.keyPoured || poursKeyOn(s.board, m))
                    transitionBonus[child] = bonus
                    next.add(child)
                    record(child, survivingTerminal(after, child.keyPoured) ||
                        depth + 1 >= effDepth)
                }
                if (!expanded && survivingTerminal(s.board, s.keyPoured))
                    record(s, true)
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
                .filter { seen.add(it.key) }
            val kept = ArrayList<State>()
            val keptFirsts = HashSet<Move>()
            for (st in sorted) {
                if (keptFirsts.add(st.first)) kept.add(st)
            }
            // v0.23 diversity: cap states per first move so one
            // greedy line cannot crowd out structurally different
            // lines (key-first vs complete-first) before the
            // horizon where they pay off.
            val perFirstCap = maxOf(12, effBeam / maxOf(1, viable.size))
            val perFirst = HashMap<Move, Int>()
            for (st in kept) perFirst[st.first] = 1
            for (st in sorted) {
                if (kept.size >= effBeam) break
                if (st in kept) continue
                val n = perFirst[st.first] ?: 0
                if (n >= perFirstCap) continue
                perFirst[st.first] = n + 1
                kept.add(st)
            }
            frontier = kept
            depth++
        }
        // Time-cap / horizon frontier with legal moves left is not
        // proven dead: surviving credit at its (discounted) score.
        if (depth >= effDepth || System.currentTimeMillis() - t0 >= maxMillis) {
            for (s in frontier) {
                if (survivingTerminal(s.board, s.keyPoured) ||
                    s.moves.isNotEmpty())
                    record(s, true)
            }
        }
        // v0.41: structural death (unknowns/sacks unreachable in
        // every line) proves all-lines-die like canProveDead.
        val structuralDead by lazy { isStructurallyDead(board, racks) }
        // v0.54 (relay 37446-37492): with racks remaining and a
        // key still buried, a first move that makes the key pour
        // UNREACHABLE (exact BFS, 8 plies) while another first
        // move keeps it reachable is a board-killing pick, however
        // pretty its consolidation peak: orange 6->3 (5914) beat
        // light-blue 2->3 (2735) on the restart board, orange-first
        // has ZERO key-pour lines in the full graph, light-blue
        // pours the blue key in 2 — agent died terminal 2 moves
        // later. Price key-killing first moves below any
        // key-keeping alternative. No penalty when no first move
        // reaches the key (nothing to preserve) or racks are gone.
        val keyPendingBoard = racks > 0 &&
            board.bottles.any { it.hasKey && !it.isComplete }
        val keyReachByFirst: Map<Move, Boolean> = if (!keyPendingBoard)
            emptyMap() else viable.associateWith { m ->
                poursKey(m) || keyPourReachable(apply(board, m), 7) }
        val anyKeyReach = keyReachByFirst.values.any { it }
        val alternatives = viable.map { m ->
            val peak = bestPeakByFirst[m] ?: run {
                val after = apply(board, m)
                stateScore(after, 1, after.canonical(),
                    transitionAdjustment(board, m, after),
                    legalMoves(after, allowSwap))
            }
            val surviving = bestSurvivingByFirst[m]
            // All lines die inside horizon: heavy penalty vs any
            // surviving alternative; among dying lines, peak (with
            // depth discount = dies later / higher) still ranks.
            // A completing first move is exempt: it may unlock a
            // sack/rack phase, so its lines are not proven dead
            // (same rule as immediateDeadEnd).
            // Mobility reserve penalty (v0.21): leaving <2 legal
            // known moves, or distinct tops with no empty, is how
            // both relay 3364/4441 failures started — price it
            // below any mobility-preserving alternative even when
            // the hard filter could not exclude it (no safe move).
            val afterM = apply(board, m)
            val legalCnt = effectiveMobility(afterM, legalAfter(board, m))
            val tops = afterM.bottles.filter {
                !it.locked && !it.isEmpty && !it.isComplete }
                .mapNotNull { it.top }.filter { it != UNKNOWN }
            val distinctNoEmpty = afterM.bottles.none {
                it.isEmpty && !it.locked } &&
                tops.size == tops.distinct().size && tops.isNotEmpty()
            // v0.45: a sack-target completion next ply is an unlock
            // transition; thin visible mobility before it is the
            // price of the unlock, not a death spiral.
            val mobilityPenalty = if (exempt(m) ||
                    sackCompletionNextPly(m)) 0.0 else
                (if (legalCnt < 2) 2500.0 else 0.0) +
                (if (distinctNoEmpty) 1800.0 else 0.0) // v0.31: 900-coin class
            // Reveal-never-seal stays dominant over mobility
            // pricing: filling a bottle over hidden layers buries
            // them permanently (Level 175 fixture regression when
            // mobility filter removed the reveal alternatives).
            val sealedHidden = if (afterM.bottles[m.to].layers.size ==
                    afterM.bottles[m.to].capacity)
                afterM.bottles[m.to].layers.count { it == UNKNOWN }
                else 0
            // v0.24: sealing a buried key under a full bottle is
            // the same near-fatal class (relay 6147-6288).
            val dstBeforeM = board.bottles[m.to]
            val sealedKey = afterM.bottles[m.to].free == 0 &&
                dstBeforeM.hasKey &&
                dstBeforeM.keyLayer <
                    dstBeforeM.layers.size - dstBeforeM.topGroup &&
                !completes(board, m)
            val sealPenalty = sealedHidden * 6000.0 +
                if (sealedKey) 4000.0 else 0.0
            // v0.21 racks penalty: consuming the LAST empty while
            // racks remain (source not emptied, no completion) is
            // how relay 4281 (yellow 3->4) and 4409 (slate 5->3)
            // died — reveal then lands on a no-empty board.
            // Empty-preserving swaps/consolidations must win.
            val consumesLastEmpty = !exempt(m) &&
                board.bottles[m.to].isEmpty &&
                afterM.bottles.none { it.isEmpty && !it.locked }
            // v0.24 exemption (relay 6145-6288): the flat -4000
            // also buried brown 1->5 into the last empty, whose
            // forced chain completes slate then brown within
            // 4 plies (each completion unlocks a sack/cabinet
            // phase) — it outscored pink 9->2 before the penalty
            // (4285 vs 3551) and pink sealed the green key.
            // Spending the empty to START a short completion
            // chain is not parking a partial group in it
            // (v0.21 relay 4281/4409: no completion reachable
            // from those spends, penalty stands there).
            val emptySpendChain = consumesLastEmpty &&
                completionReachable(afterM, 5)
            // v0.31: last-empty spend priced even with no racks
            // (dead board ~900 coins either way); racks remaining
            // keeps the full 4000 (reveal lands full bottles),
            // no-racks spend with thin mobility (<3 legal) 1800.
            // A completion chain within 5 plies still exempts.
            val racksPenalty = when {
                !consumesLastEmpty || emptySpendChain -> 0.0
                racks > 0 -> 4000.0
                legalCnt < 3 -> 1800.0
                else -> 0.0
            }
            // v0.22: empty-swap = zero canonical progress. Price
            // it below any real consolidation/reveal, hardest in
            // the all-die fallback (relay 4491: swap scored 2314
            // and beat pink consolidation, then swapped back).
            // Still beats consuming the last empty under racks
            // (racksPenalty 4000 + mobility), preserving v0.21.
            val swapPenalty = if (!isEmptySwap(m)) 0.0
                else if (allDie || surviving == null) 3000.0 else 1500.0
            // v0.23 key-first sequencing (relay 4584-4722): with
            // racks remaining and a key still buried, completions
            // are post-reveal escape hatches — spending pink+purple
            // completions BEFORE the key reveal left nothing to
            // free space when the rack landed. Dig the key first
            // while completions remain; defer completions until
            // after the reveal (unless they free/leave an empty).
            val keyPending = board.bottles.any { it.hasKey && !it.isComplete }
            val keySeqBonus = if (racks > 0 && keyPending) {
                (if (exposesKey(m) || poursKey(m)) 1800.0 else 0.0) -
                (if (completes(board, m) &&
                    afterM.bottles.none { it.isEmpty && !it.locked })
                    900.0 else 0.0)
            } else 0.0
            // v0.54: key-killing first move (see keyReachByFirst).
            val keyKillPenalty = if (anyKeyReach &&
                keyReachByFirst[m] == false) 6000.0 else 0.0
            // v0.23 transition-into-no-empty penalty (see exempt):
            val transitionPenalty = if (racks > 0 &&
                triggersTransition(m) &&
                afterM.bottles.none { it.isEmpty && !it.locked } &&
                legalCnt < 3) 2500.0 else 0.0
            // v0.38 rack/cabinet uncertainty (L209 relay
            // 17591-17610): visible lines all die, but cabinet
            // contents are unknown, so rank by keeping the
            // unlock path alive — never seal a cabinet TARGET
            // color inside a full mixed bottle (red 7->4 and
            // 4->7 both sealed purple, the purple cabinet's
            // color, on a no-empty board), keep legal mobility,
            // and prefer exposing a color that can actually
            // pour next (lime 0->10 exposes orange, which the
            // orange-tagged bottle accepts). Key pour/expose
            // and target consolidation also count.
            val sealedTargets = if (racks > 0 &&
                    afterM.bottles[m.to].free == 0 &&
                    !completes(board, m) &&
                    afterM.bottles[m.to].topGroup in
                        1 until afterM.bottles[m.to].layers.size)
                afterM.bottles[m.to].layers
                    .dropLast(afterM.bottles[m.to].topGroup)
                    .distinct().filter { it in targetColors }
                else emptyList()
            val exposedTop = afterM.bottles[m.from].top
                ?.takeIf { it != UNKNOWN &&
                    board.bottles[m.from].layers.size > m.amount }
            val exposedUsable = exposedTop != null &&
                afterM.bottles.indices.any { i ->
                    val o = afterM.bottles[i]
                    i != m.from && !o.locked && !o.isComplete &&
                        o.free > 0 &&
                        (o.isEmpty || o.top == exposedTop) &&
                        (o.onlyColor == null ||
                            o.onlyColor == exposedTop) &&
                        afterM.bottles[m.from].topGroup <= o.free
                }
            val rackUncertaintyAdj = if (racks == 0) 0.0 else
                -9000.0 * sealedTargets.size +
                700.0 * legalCnt +
                // Exposing a cabinet target only helps if it
                // can pour somewhere; stranded on top with no
                // destination it is a distinct-top liability
                // (L209 red 7->4 exposes purple, nowhere to go).
                (if (exposedTop != null && exposedTop in targetColors)
                    if (exposedUsable) 2500.0 else -1500.0 else 0.0) +
                (if (exposedUsable) 1800.0 else 0.0) +
                (if (m.color in targetColors) 1200.0 else 0.0) +
                (if (poursKey(m) || exposesKey(m)) 1800.0 else 0.0)
            // v0.31: all lines die within horizon = dead board
            // = ~900 coins; penalty doubled so any surviving
            // alternative wins by a wide margin. With racks/
            // unknowns that death is unproven (v0.38), but the
            // relative ranking still applies.
            // v0.38: with racks remaining and NO surviving
            // visible line, peak intermediate score is a
            // mirage (every line dies in the visible model;
            // cabinets decide the real board) — rank primarily
            // by rack-uncertainty criteria (mobility, target/
            // key accessibility, usable exposure), peak only
            // as a tiebreak. L209: lime 0->10 (mobility 3,
            // exposes usable orange) beats red 7->4 (mobility
            // 1, strands purple) despite the prettier peak.
            val score = if (racks > 0 && surviving == null &&
                    !completes(board, m))
                // Class offset: any surviving visible line
                // outranks every all-die line, whatever the
                // peak scales (L209 lime line survives).
                -100000.0 + rackUncertaintyAdj + peak * 0.05 -
                    mobilityPenalty - sealPenalty - racksPenalty -
                    swapPenalty + keySeqBonus - transitionPenalty -
                    keyKillPenalty
            else (surviving ?:
                if (completes(board, m)) peak else (peak - 3000.0)) +
                // v0.49 surviving-breadth bonus (capped).
                minOf(survivingKeysByFirst[m]?.size ?: 0, 24) * 6.0 +
                (if (allDie) transitionAdjustment(board, m, apply(board, m)) * 2.0
                else 0.0) - mobilityPenalty - sealPenalty - racksPenalty -
                swapPenalty + keySeqBonus - transitionPenalty -
                keyKillPenalty + rackUncertaintyAdj
            ScoredMove(m, score,
                moveReasons(board, m, apply(board, m), targetColors) +
                    (if (surviving == null && !completes(board, m))
                        listOf(if (canProveDead(board, racks) ||
                                structuralDead)
                            "WARNING: all lines die within horizon"
                            else "visible all lines die within " +
                                "horizon but racks/unknowns remain " +
                                "— death unproven, progress pour")
                    else emptyList()) +
                    (if (keyKillPenalty > 0)
                        listOf("WARNING: kills key-pour path " +
                            "(another first move keeps it reachable, v0.54)")
                    else emptyList()) +
                    (if (sealedTargets.isNotEmpty())
                        listOf("WARNING: seals cabinet target " +
                            "color(s) $sealedTargets in full mixed " +
                            "bottle ${m.to}")
                    else emptyList()) +
                    (if (racks > 0 && exposedUsable)
                        listOf("exposes usable color $exposedTop " +
                            "with a matching/tag destination")
                    else emptyList()) +
                    (if (racksPenalty > 0)
                        listOf("WARNING: consumes last empty" +
                            if (racks > 0) " with racks=$racks remaining"
                            else " with thin mobility legal=$legalCnt")
                    else emptyList()) +
                    (if (emptySpendChain)
                        listOf("empty spend starts a completion chain (unlock trigger within 5 plies)")
                    else emptyList()) +
                    (if (sackCompletionNextPly(m))
                        listOf("exposes sack-target color " +
                            "${afterM.bottles[m.from].top} — completing " +
                            "it next pour may unlock a covered bottle (v0.45)")
                    else emptyList()) +
                    (if (sealedKey)
                        listOf("WARNING: seals buried key in full bottle ${m.to}")
                    else emptyList()) +
                    (if (mobilityPenalty > 0)
                        listOf("WARNING: mobility reserve legal=$legalCnt" +
                            if (distinctNoEmpty) " distinct-tops-no-empty" else "")
                    else emptyList()) +
                    (if (swapPenalty > 0)
                        listOf("WARNING: empty-swap, zero canonical progress")
                    else emptyList()) +
                    (if (allDie)
                        listOf("WARNING: all-die fallback, no mobility-safe alternative")
                    else emptyList()))
        }.sortedByDescending { it.score }
        val chosen = alternatives.first()
        val after = apply(board, chosen.move)
        return PartialPlan(
            move = chosen.move,
            score = chosen.score,
            boardScoreBefore = before,
            boardScoreAfter = boardScore(after, targetColors),
            completesBottle = completes(board, chosen.move),
            alternatives = alternatives,
            allDie = allDie,
            allLinesDie = allDie ||
                (bestSurvivingByFirst[chosen.move] == null &&
                    !completes(board, chosen.move)),
            provenAllLinesDie = (allDie ||
                (bestSurvivingByFirst[chosen.move] == null &&
                    !completes(board, chosen.move))) &&
                (canProveDead(board, racks) || structuralDead)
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

    // ---------- destination-blocked endgame rescue (v0.37) ----------
    //
    // Relay 16356 (Dec 28 2026): the planning board differed from
    // reality — bottle 5 was destination-blocked in the model
    // (tag misread with the tag color present in the contents, so
    // tagSoftReason never fired, and/or capacity read as 3/full).
    // Both surviving lines poured INTO bottle 5 (2->5, then 4->5);
    // the agent instead spent the LAST empty on a non-completing
    // pour (4->12 forest), then 5->4, landing on a proven-dead
    // board. The old softTagFallback only fired on no-legal-move
    // or proven-dead — by then the last empty was already spent.
    // It never fired while the planner still had (dying) moves.
    //
    // Fix: BEFORE pouring a dying move (spends the last empty
    // without completing, all-lines-die, proven-dead, or
    // no-legal-move), try a relaxed-destination board: drop
    // onlyColor tags on non-sink bottles, restore capacity to at
    // least 4 for non-sink bottles read with capacity < 4 (clay
    // sink pinning/capacity, tall capacities > 4, locked and
    // frozen rules all kept). Accept the relaxed plan ONLY if its
    // first move pours into a bottle that was destination-blocked
    // in the hard board AND the relaxed line survives (exact
    // Solved, or partial plan with allLinesDie=false). The trial
    // pour is then arbitrated by the game itself: rejection is a
    // no-change pour, suspect-pair learning excludes the pair,
    // and the executor never retries that trial in the session.

    /** Accepted relaxed-destination trial: pour [move] first
     *  (into hard-board-blocked bottle [blockedBottle],
     *  [blockedReason]); [plan] is the full exact solution when
     *  [exact], else just the trial move (replan after pour). */
    data class RelaxedTrial(
        val move: Move,
        val plan: List<Move>,
        val relaxedBoard: Board,
        val blockedBottle: Int,
        val blockedReason: String,
        val exact: Boolean
    )

    /** Relaxed-destination board: non-sink, non-locked bottles
     *  lose their tag and regain capacity 4 if read below it.
     *  Sink (clay) bottles keep pinned tag/capacity; tall
     *  capacities > 4 and locked bottles are untouched; frozen
     *  flags stay (destination-only rule unchanged). */
    fun relaxedDestinationBoard(hard: Board): Board =
        Board(hard.bottles.map { b ->
            if (b.sinkOnly || b.locked) b
            else b.copy(onlyColor = null,
                capacity = maxOf(b.capacity, 4))
        })

    /** Why [move]'s destination is blocked in the HARD board by
     *  a possibly-misread tag/capacity, or null if it is not
     *  destination-blocked. A genuinely full bottle (capacity
     *  >= 4, free < amount) is real fullness, not a misread. */
    fun destinationBlockedReason(hard: Board, move: Move): String? {
        val dst = hard.bottles.getOrNull(move.to) ?: return null
        if (dst.sinkOnly || dst.locked) return null
        val reasons = ArrayList<String>()
        if (dst.onlyColor != null && dst.onlyColor != move.color)
            reasons.add("tag=${dst.onlyColor} blocks color ${move.color}")
        if (dst.capacity < 4 && dst.free < move.amount)
            reasons.add("capacity=${dst.capacity} free=${dst.free} " +
                "< amount ${move.amount}")
        return if (reasons.isEmpty()) null
            else "bottle ${move.to} " + reasons.joinToString(" + ")
    }

    /** True if [move] spends the last empty bottle without
     *  completing a bottle — the relay-16356 fatal shape. */
    fun spendsLastEmptyNonCompleting(board: Board, move: Move): Boolean {
        val dst = board.bottles.getOrNull(move.to) ?: return false
        if (!dst.isEmpty || dst.locked) return false
        val after = apply(board, move)
        if (after.bottles.any { !it.locked && it.isEmpty }) return false
        return !after.bottles[move.to].isComplete
    }

    /** True if [move] leaves ZERO known legal moves on an
     *  unfinished board without completing a bottle, pouring a
     *  key layer, or thawing ice — relay 17703-17714 (v0.38):
     *  hue162 6->10 filled bottle 10, mobility legal=0, planner
     *  all-lines-die, but hidden "?" layers made death
     *  "unproven" (canProveDead=false) so the proven-dead gate
     *  never fired and the pour was made; the game immediately
     *  showed No Available Moves. A hidden top is a gamble, not
     *  mobility: with no known legal move after the pour there
     *  is nothing to continue with unless the pour itself
     *  triggers an unlock transition (completion / key pour /
     *  ice thaw). Empty-swaps count as legal here (the game
     *  allows them), so a swap-only board is not terminal. */
    fun isTerminalPour(board: Board, move: Move): Boolean {
        if (move.from !in board.bottles.indices ||
            move.to !in board.bottles.indices) return false
        val after = apply(board, move)
        if (after.bottles[move.to].isComplete &&
            !board.bottles[move.to].isComplete) return false
        val src = board.bottles[move.from]
        if (src.hasKey && src.keyLayer >= src.layers.size - move.amount)
            return false
        if (thawsIce(board, move)) return false
        val unfinished = after.bottles.any {
            !it.locked && !it.isEmpty && !it.isComplete }
        if (!unfinished) return false
        return legalMoves(after, allowEmptySwap = true).isEmpty()
    }

    /** v0.40 (relay 19002-19041): fresh-board reveal escape from
     *  the terminal-pour gate. A brand-new board (zero moves made,
     *  no completed bottle) whose ONLY legal move pours off a top
     *  group and uncovers a hidden "?" layer is not proven dead:
     *  the revealed color is unknown to the model (so the
     *  after-state shows zero known legal moves), but in the game
     *  it may match a waiting top — that reveal IS the opening
     *  move of the level. v0.39 gated it like proven death, rescue
     *  aborted on the fresh-board gate, and the agent stopped at
     *  zero moves without ever playing. Mid-level terminal pours
     *  (relay 17703: moves already made, a bottle completed) keep
     *  the v0.39 gate — there stopping preserves undo/rescue
     *  options instead of triggering No Available Moves. */
    fun freshRevealEscape(board: Board, move: Move,
                          movesMade: Int): Boolean {
        if (movesMade != 0) return false
        if (board.bottles.any { it.isComplete }) return false
        if (!isTerminalPour(board, move)) return false
        val after = apply(board, move)
        return after.bottles[move.from].top == UNKNOWN
    }

    /** v0.44 (relay 22263-22310): identity of a rejected
     *  relaxed-destination trial — exact src/dst layers + color.
     *  The executor learns this on EVERY rejection path (no-effect
     *  x3 AND lift-frame tag rejection); before v0.44 the lift
     *  path replanned without learning, so the same rejected
     *  trial was re-proposed until the state-loop guard stopped
     *  the run. */
    fun trialRejectionKey(board: Board, move: Move):
            Triple<List<Int>, List<Int>, Int> = Triple(
        board.bottles[move.from].layers,
        board.bottles[move.to].layers, move.color)

    fun learnTrialRejection(
            rejected: MutableSet<Triple<List<Int>, List<Int>, Int>>,
            board: Board, move: Move) {
        rejected.add(trialRejectionKey(board, move))
    }

    fun isTrialRejected(
            rejected: Set<Triple<List<Int>, List<Int>, Int>>,
            board: Board, move: Move): Boolean =
        trialRejectionKey(board, move) in rejected

    /** Replan on the relaxed-destination board and apply the
     *  acceptance gate above. Null = no trial (nothing was
     *  relaxed, relaxed line dies/proven dead, first move does
     *  not use a blocked destination, or the trial pair is
     *  forbidden/suspect). Pure logic; executor wires triggers,
     *  logging, and the trial tap. */
    fun relaxedDestinationTrial(
        hard: Board,
        targetColors: Set<Int> = emptySet(),
        history: Set<String> = emptySet(),
        forbidden: Set<Pair<Int, Int>> = emptySet(),
        excludedSources: Set<Int> = emptySet(),
        racks: Int = 0,
        lastMove: Move? = null,
        exactMaxExpansions: Int = 120_000,
        exactMaxMillis: Long = 220,
        planMaxMillis: Long = 600
    ): RelaxedTrial? {
        val relaxed = relaxedDestinationBoard(hard)
        if (relaxed == hard) return null
        fun accept(plan: List<Move>, exact: Boolean): RelaxedTrial? {
            val first = plan.firstOrNull() ?: return null
            if (first.from in excludedSources) return null
            if ((first.from to first.to) in forbidden) return null
            val reason = destinationBlockedReason(hard, first)
                ?: return null
            return RelaxedTrial(first, plan, relaxed, first.to,
                reason, exact)
        }
        if (!relaxed.hasUnknown && relaxed.bottles.none { it.locked }) {
            when (val r = solve(relaxed,
                    maxExpansions = exactMaxExpansions,
                    maxMillis = exactMaxMillis)) {
                is SolveResult.Solved ->
                    accept(r.moves, exact = true)?.let { return it }
                // Proven dead even relaxed: the tag/capacity was
                // real (or death is real) — never trial-pour.
                // v0.38: with racks/cabinets remaining the
                // visible-model NoSolution proves nothing;
                // fall through to the progress planner.
                is SolveResult.NoSolution ->
                    if (canProveDead(relaxed, racks)) return null
                else -> { /* cap: fall through to partial planner */ }
            }
        }
        val pp = planProgress(relaxed, targetColors, history,
            maxDepth = 12, beamWidth = 300, maxMillis = planMaxMillis,
            forbidden = forbidden, excludedSources = excludedSources,
            racks = racks, lastMove = lastMove) ?: return null
        // v0.38: only PROVEN all-lines-die rejects; visible
        // lines dying with cabinets/unknowns outstanding is
        // uncertainty, and the trial pour is progress.
        if (pp.provenAllLinesDie) return null
        return accept(listOf(pp.move), exact = false)
    }

}
