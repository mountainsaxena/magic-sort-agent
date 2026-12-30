package com.sonam.magicsortagent

import magicsort.solver.Board
import magicsort.solver.Bottle
import magicsort.solver.Move
import magicsort.solver.UNKNOWN
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Dynamic board detection — NO hardcoded bottle coordinates or layout.
 * Sonam: "It will shift when I reload." Every frame is parsed from scratch:
 * objects are located by connected components in the board area, classified
 * (liquid bottle / empty / covered sack / rack / ad bottle), and only then
 * are layers sampled. Fixture screenshots calibrate colors/shapes only.
 *
 * v0.2 (live-run fix): v1 matched layer colors by Euclidean RGB distance to
 * a fixed palette (threshold 110). Live rendering (brightness/HDR/gradient/
 * highlight stripe) pushed real colors past that threshold -> many "?"
 * layers. v0.2 samples several columns avoiding the glossy highlight,
 * clusters the frame's layer colors adaptively, and matches cluster
 * centroids to the palette by chromaticity+hue (brightness-invariant).
 * Bottle row ordering uses centerY clustering instead of fixed buckets
 * (bucket boundaries flipped bottle indices between frames).
 *
 * This file is pure pixel logic (no Android types) so the exact same code
 * runs in JVM fixture tests. Bitmap adaptation lives in BitmapBoardReader.
 */

enum class ScreenKind { HOME, BOARD, POPUP_NO_MOVES, POPUP_WIN, POPUP_DISMISSABLE, UNKNOWN_SCREEN }
enum class ObjectKind { LIQUID_BOTTLE, EMPTY_BOTTLE, COVERED_BOTTLE, RACK, AD_BOTTLE, OTHER }

/** One sampled layer: raw median RGB + resolved color id (bottom->top order
 *  in DetectedObject.samples). gray=true means a hidden "?" layer. */
data class LayerSample(
    val r: Int, val g: Int, val b: Int,
    val gray: Boolean,
    var colorId: Int = UNKNOWN,
    var matchScore: Double = -1.0,
    /** Key glyph detected inside this layer (v0.16, Level 177). */
    val hasKey: Boolean = false,
    val keyColor: Int? = null
) {
    fun describe(): String =
        "rgb($r,$g,$b)" + if (gray) " gray?" else " -> ${Palette.name(colorId)} score=${"%.0f".format(matchScore)}"
}

data class DetectedObject(
    val kind: ObjectKind,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val bottle: Bottle? = null,          // non-null for bottle kinds
    val note: String = "",
    val samples: List<LayerSample> = emptyList(),
    /** Rack medallion target colors (RACK only). */
    val targetColors: List<Int> = emptyList(),
    /** Rope/tag color vote confidence 0..1 (tagged bottles; -1 = n/a). */
    val tagConfidence: Double = -1.0,
    /** Human-readable tag vote breakdown for relay/debug logs. */
    val tagVotes: String = "",
    /** Confidence this object is truly a covered/locked sack 0..1
     *  (v0.10; -1 = n/a). Low-confidence locked bottles plan as
     *  revealed so one sack misclassification cannot stall a move. */
    val lockConfidence: Double = -1.0,
    /** Sack-evidence breakdown for relay/debug logs (v0.10). */
    val sackEvidence: String = "",
    /** Ad-bottle evidence 0..1 (v0.12; -1 = n/a): play-icon magenta +
     *  short/dark shape. Used to keep exactly one ad candidate when
     *  several short objects are detected. */
    val adEvidence: Double = -1.0,
    /** Positive bottle-silhouette evidence 0..1 (v0.27): fraction of
     *  top rows with a narrow centered neck run. -1 = n/a. Objects
     *  without it are obstacles by default, never tappable. */
    val bottleEvidence: Double = -1.0,
    /** Ice-base fraction (v0.34, Level 200): share of ice-cyan
     *  pixels in the bottom band of the bbox. -1 = n/a. Frozen
     *  bottles sit in a bright cyan ice strip/base; the flag
     *  itself lives on Bottle.frozen. */
    val iceFrac: Double = -1.0
) {
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
    val width get() = right - left
    val height get() = bottom - top
    val tappable get() = kind == ObjectKind.LIQUID_BOTTLE ||
        kind == ObjectKind.EMPTY_BOTTLE ||
        // Ambiguous sack (v0.10): low lock confidence = probably a
        // revealed bottle; planner may pour from it, executor verifies.
        (kind == ObjectKind.COVERED_BOTTLE && lockConfidence in 0.0..0.67)
}

data class BoardReading(
    val screen: ScreenKind,
    val board: Board?,                    // bottles only, row-major order
    val bottles: List<DetectedObject>,    // aligned with board.bottles
    val obstacles: List<DetectedObject>,  // racks / ad bottle / other: never tap
    val note: String,
    /** Rack medallion colors (planner targets), empty if unreadable. */
    val targetColors: List<Int> = emptyList(),
    /** Covered-sack icon unlock colors (v0.18). */
    val sackTargets: List<Int> = emptyList(),
    /** Per-bottle per-layer confidence 0..1 (v0.9 consensus agreement;
     *  empty = single-frame read, treat as confident). Low-confidence
     *  layers are handed to the planner as UNKNOWN, not hard facts. */
    val layerConfidence: List<List<Double>> = emptyList(),
    /** Overall read confidence 0..1 (mean layer agreement). */
    val confidence: Double = 1.0,
    /** v0.13 known-total invariant: false = incomplete/animation
     *  read (bottle count below the established board total, or a
     *  completed bottle vanished). Incomplete reads are NEVER
     *  planned on, verified against, or declared stuck on — the
     *  executor settles and re-reads until the total is restored. */
    val complete: Boolean = true,
    /** v0.52 auto-transition tap target as screen fractions
     *  (win Continue / home Level button / popup close X).
     *  Null = nothing safe to tap on this screen. */
    val transitionTap: Pair<Float, Float>? = null
)

/** Named palette calibrated from the Level 174 fixture. Ids are stable so
 *  bottle identity can be verified by contents across frames/reloads.
 *  Matching is chromaticity+hue based (brightness/gamma tolerant), NOT raw
 *  Euclidean RGB distance — that was the v1 live failure. Colors far from
 *  every palette entry get a deterministic synthetic id from their hue
 *  bucket (100+hue/6) so the same new color reads identically frame to
 *  frame and the solver can still reason about it. */
object Palette {
    // Ids 0-5 are the original fixture colors (stable); 6+ added v0.3 from
    // the reload board (pink/green read as hue312/hue78 in v0.2) plus
    // likely game colors. Achromatic ids (gray/white/black) are named for
    // logging but excluded from match(): matching them would turn empty
    // glass / hidden "?" layers into "liquid".
    val names = listOf(
        "brown", "yellow", "orange", "red", "blue", "purple",
        "pink", "green", "light-blue", "teal", "lime", "magenta", "gold",
        "gray", "white", "black", "slate", "forest", "beige"
    )
    private val rgb = listOf(
        intArrayOf(113, 50, 43),   // 0 brown
        intArrayOf(253, 191, 12),  // 1 yellow
        intArrayOf(228, 88, 0),    // 2 orange
        intArrayOf(194, 5, 3),     // 3 red
        intArrayOf(21, 22, 190),   // 4 blue
        intArrayOf(94, 30, 142),   // 5 purple
        intArrayOf(254, 112, 216), // 6 pink
        intArrayOf(113, 165, 2),   // 7 green
        intArrayOf(5, 155, 220),   // 8 light-blue (v0.4: actual game rgb; pale entry flipped vs teal)
        intArrayOf(0, 160, 160),   // 9 teal
        intArrayOf(175, 225, 55),  // 10 lime
        intArrayOf(215, 0, 175),   // 11 magenta
        intArrayOf(195, 145, 35),  // 12 gold
        intArrayOf(140, 140, 145), // 13 gray (named only)
        intArrayOf(245, 245, 245), // 14 white (named only)
        intArrayOf(25, 25, 30),    // 15 black (named only)
        intArrayOf(95, 100, 160),  // 16 slate (v0.4: real liquid, mid-level bottle[7])
        intArrayOf(11, 61, 2),     // 17 forest (dark-green) (v0.16, Level 177 clay + layers;
                                   // v=61, far in chromaticity from lime-green 7,
                                   // read hue120/unknown and clay read all-?)
        intArrayOf(177, 175, 127)  // 18 beige (v0.33, Level 199 relay 14009: desaturated
                                   // khaki liquid rgb(176,171,131)/(178,179,123),
                                   // sat ~0.28 — read gray/? before this entry)
    )
    // Gold (12) also named-only: it steals desaturated yellow/orange
    // cluster centroids (fixture desat variant) and gold is trim/tag
    // color, not a liquid color in observed levels.
    // v0.4: teal (9) excluded from matching and aliased to light-blue (8).
    // Live run: the game's light-blue (~rgb 2,153,216) scored within ~5
    // points of BOTH palette entries, so the name flipped light-blue<->
    // teal between frames and the executor stopped on a benign rename.
    private val matchable = (0..11).filter { it != 9 } + 16 + 17 + 18
    const val BEIGE = 18
    const val BROWN = 0
    const val RED = 3
    const val PURPLE = 5
    const val YELLOW = 1
    const val PINK = 6
    const val GREEN = 7
    const val DARK_GREEN = 17

    /** Canonical id: aliases collapse to one identity everywhere. */
    fun canonical(id: Int): Int = if (id == 9) 8 else id

    fun name(id: Int): String = when {
        id == UNKNOWN -> "?"
        canonical(id) in names.indices -> names[canonical(id)]
        id >= 100 -> "hue${(id - 100) * 6}"
        else -> "color$id"
    }

    fun describeBoard(board: Board): String = board.bottles.mapIndexed { i, b ->
        val tag = b.onlyColor?.let { " tag=${name(it)}" } ?: ""
        val lock = if (b.locked) " locked" else ""
        val clay = if (b.sinkOnly) " clay(cap=${b.capacity},pour-in-only)" else ""
        val ice = if (b.frozen) " FROZEN(ice)" else ""
        val key = if (b.hasKey) " key@layer${b.keyLayer}" +
            (b.keyColor?.let { "(${name(it)})" } ?: "") else ""
        val unlock = b.unlockColor?.let { " unlock=${name(it)}" } ?: ""
        "[$i] ${b.layers.joinToString(" ") { name(it) }.ifEmpty { "(empty)" }}$tag$lock$clay$ice$key"
    }.joinToString("\n")

    /** Hue in degrees 0..360, saturation/value 0..1. */
    fun hsv(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
        val mx = maxOf(r, g, b).toDouble(); val mn = minOf(r, g, b).toDouble()
        val d = mx - mn
        val hue = when {
            d == 0.0 -> 0.0
            mx == r.toDouble() -> (60 * ((g - b) / d) + 360) % 360
            mx == g.toDouble() -> 60 * ((b - r) / d) + 120
            else -> 60 * ((r - g) / d) + 240
        }
        return Triple(hue, if (mx == 0.0) 0.0 else d / mx, mx / 255.0)
    }

    fun hueDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360
        return min(d, 360 - d)
    }

    /** Brightness-tolerant color distance: chromaticity (normalized RGB)
     *  dominates, hue refines, log-value ratio weakly separates brown/red. */
    fun colorScore(r: Int, g: Int, b: Int, pr: Int, pg: Int, pb: Int): Double {
        val s = max(1, r + g + b).toDouble(); val ps = max(1, pr + pg + pb).toDouble()
        val dr = r / s - pr / ps; val dg = g / s - pg / ps; val db = b / s - pb / ps
        val chroma = sqrt(dr * dr + dg * dg + db * db)
        val hue = hueDiff(hsv(r, g, b).first, hsv(pr, pg, pb).first)
        val valueRatio = abs(ln(max(1, maxOf(r, g, b)).toDouble() / max(1, maxOf(pr, pg, pb))))
        return chroma * 300 + hue * 0.4 + valueRatio * 35
    }

    /** Cabinet wood tan (v0.20, Level 179 relay 3191): bright
     *  tan planks rgb(227,146,98)/(198,115,78)/(229,152,104)
     *  matched brown (chromaticity close, value ignored) and a
     *  cabinet remnant entered the model as a brown bottle with
     *  spurious tag/key; tapping wood pours nothing. Brown
     *  LIQUID is dark rgb(112,50,43) value 0.44, hue ~7; wood
     *  is bright value >=0.75, hue 15-42, blue channel >=25%
     *  of red (orange/yellow liquid blue ~0). Cream tag cards
     *  excluded by g/r (cream ~0.85, wood ~0.58-0.66). */
    fun isWoodTan(r: Int, g: Int, b: Int): Boolean {
        // Shaded plank variants rgb(154,87,61)/(184,93,66)
        // included; brown liquid r=112 stays below the floor.
        if (r < 145 || b < 40) return false
        val (hue, sat, value) = hsv(r, g, b)
        return hue in 15.0..42.0 && sat in 0.32..0.80 && value >= 0.58 &&
            b.toDouble() / r >= 0.25 && g.toDouble() / r in 0.42..0.74 &&
            r > g + 30 && g > b + 12
    }

    /** Beige liquid (v0.33, Level 199): sat ~0.28 falls under the
     *  liquid-row saturation floor (0.30) and into the gray "?"
     *  row class, so bottle0 [blue,beige,beige,yellow] read
     *  [blue,?,?,yellow]. Hue 45..75 separates beige (hue ~53-60)
     *  from cream tag card (hue ~40, also pixel-masked upstream)
     *  and the gray-lavender "?" glyph (hue ~255). NOT used in tag
     *  voting: cream card pixels match beige closely and would
     *  make every tagged bottle read tag=beige. */
    fun isBeigeLiquid(r: Int, g: Int, b: Int): Boolean {
        val (hue, sat, _) = hsv(r, g, b)
        if (hue !in 45.0..75.0 || sat !in 0.15..0.40) return false
        if (maxOf(r, g, b) !in 120..215) return false
        return colorScore(r, g, b, rgb[BEIGE][0], rgb[BEIGE][1], rgb[BEIGE][2]) <= 45.0
    }

    data class Match(val id: Int, val score: Double, val secondScore: Double)

    /** Best palette match; id is synthetic hue-bucket if nothing is close
     *  or the best match is ambiguous. [maxScore] is live-calibratable. */
    fun match(r: Int, g: Int, b: Int, maxScore: Double = 85.0): Match {
        // Bright-red guard (v0.19, relay 2928): animation red
        // rgb(249,38,36) scored closer to orange (72.7) than red
        // (78.4) on chromaticity+value, but its hue is ~1deg vs
        // orange ~23deg. Hue decides red vs orange.
        if (isWoodTan(r, g, b)) return Match(UNKNOWN, 999.0, 999.0)
        val (hue0, sat0, _) = hsv(r, g, b)
        if (sat0 > 0.5 && (hue0 <= 8.0 || hue0 >= 352.0) && r >= 170 && r > g * 2)
            return Match(RED, colorScore(r, g, b, rgb[RED][0], rgb[RED][1], rgb[RED][2]), 999.0)
        var best = -1; var bestS = Double.MAX_VALUE; var secondS = Double.MAX_VALUE
        for (i in matchable) {
            val s = colorScore(r, g, b, rgb[i][0], rgb[i][1], rgb[i][2])
            if (s < bestS) { secondS = bestS; bestS = s; best = i }
            else if (s < secondS) secondS = s
        }
        // No ambiguity rejection: cluster centroids are stable, and a
        // synthetic id for a known color is worse than best-match.
        return if (bestS <= maxScore) Match(canonical(best), bestS, secondS)
        else Match(100 + (hsv(r, g, b).first / 6).toInt().coerceIn(0, 59), bestS, secondS)
    }

    /** Sample-to-sample distance for adaptive clustering (same metric). */
    fun sampleScore(a: LayerSample, b: LayerSample): Double =
        colorScore(a.r, a.g, a.b, b.r, b.g, b.b)

    /** Representative RGB for an id (synthetic ids approximated by hue). */
    fun rgbOf(id: Int): IntArray {
        val c = canonical(id)
        if (c in rgb.indices) return rgb[c]
        if (id >= 100) {
            val hue = (id - 100) * 6.0
            val x = 1 - abs((hue / 60) % 2 - 1)
            val (r, g, b) = when {
                hue < 60 -> Triple(1.0, x, 0.0); hue < 120 -> Triple(x, 1.0, 0.0)
                hue < 180 -> Triple(0.0, 1.0, x); hue < 240 -> Triple(0.0, x, 1.0)
                hue < 300 -> Triple(x, 0.0, 1.0); else -> Triple(1.0, 0.0, x)
            }
            return intArrayOf((r * 200).toInt(), (g * 200).toInt(), (b * 200).toInt())
        }
        return intArrayOf(128, 128, 128)
    }

    /** Two ids plausibly the same physical color (rename tolerance):
     *  canonical-equal, or palette representatives close in colorScore.
     *  Threshold 95: light-blue/teal representatives score ~55; distinct
     *  game colors (blue vs purple ~110+, pink vs purple ~97) stay apart
     *  or borderline — renameMatch additionally requires a consistent
     *  bijection across the whole board, so borderline pairs cannot
     *  silently merge two real colors present at once. */
    fun idsClose(a: Int, b: Int): Boolean {
        if (a == UNKNOWN || b == UNKNOWN) return false
        if (canonical(a) == canonical(b)) return true
        val ra = rgbOf(a); val rb = rgbOf(b)
        return colorScore(ra[0], ra[1], ra[2], rb[0], rb[1], rb[2]) <= 95.0
    }

    fun dist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Double {
        val dr = r1 - r2; val dg = g1 - g2; val db = b1 - b2
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }
}

/** Persistent per-session color cluster registry (v0.4): a physical color
 *  keeps its id across frames even if per-frame clustering/palette
 *  matching would rename it (light-blue<->teal flip stopped v0.3).
 *  Clusters are matched to registry centroids by colorScore; centroids
 *  drift slowly (EMA) with rendering. Reset at executor start. */
object ColorRegistry {
    private data class Entry(var r: Double, var g: Double, var b: Double, val id: Int)
    private val entries = ArrayList<Entry>()
    @Volatile var mergeScore: Double = 55.0

    @Synchronized fun reset() { entries.clear() }

    @Synchronized fun assign(r: Int, g: Int, b: Int, paletteId: Int, paletteScore: Double = 999.0): Int {
        var best: Entry? = null; var bestScore = Double.MAX_VALUE
        for (e in entries) {
            var sc = Palette.colorScore(r, g, b, e.r.toInt(), e.g.toInt(), e.b.toInt())
            val h1 = Palette.hsv(r, g, b)
            val h2 = Palette.hsv(e.r.toInt(), e.g.toInt(), e.b.toInt())
            if (h1.second > 0.45 && h2.second > 0.45 &&
                ((h1.first <= 8.0 && h2.first in 15.0..35.0) ||
                    (h2.first <= 8.0 && h1.first in 15.0..35.0)))
                sc += 200.0
            if (sc < bestScore) { bestScore = sc; best = e }
        }
        if (best != null && bestScore <= mergeScore) {
            best.r = best.r * 0.7 + r * 0.3
            best.g = best.g * 0.7 + g * 0.3
            best.b = best.b * 0.7 + b * 0.3
            return best.id
        }
        // Strong palette match wins even if lighting shifted the centroid
        // far from the registered one (desat variant): adopt + adapt.
        if (paletteId < 100 && paletteScore <= 85.0) {
            val existing = entries.firstOrNull { it.id == Palette.canonical(paletteId) }
            if (existing != null) {
                existing.r = existing.r * 0.5 + r * 0.5
                existing.g = existing.g * 0.5 + g * 0.5
                existing.b = existing.b * 0.5 + b * 0.5
                return existing.id
            }
        }
        // New cluster: use palette id unless another far-away entry already
        // owns it (two distinct colors matching one palette entry) — then
        // a synthetic hue id keeps them distinct.
        val conflict = entries.any { it.id == Palette.canonical(paletteId) }
        val id = if (conflict && paletteId < 100)
            100 + (Palette.hsv(r, g, b).first / 6).toInt().coerceIn(0, 59)
        else Palette.canonical(paletteId)
        entries.add(Entry(r.toDouble(), g.toDouble(), b.toDouble(), id))
        return id
    }
}

/** Pure black-frame check (unit-testable): >98% near-black samples. */
fun isMostlyBlack(width: Int, height: Int, getPixel: (Int, Int) -> Int): Boolean {
    if (width <= 0 || height <= 0) return true
    var black = 0; var total = 0
    var y = height / 20
    while (y < height) {
        var x = width / 20
        while (x < width) {
            val c = getPixel(x, y)
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            if (maxOf(r, g, b) < 12) black++
            total++; x += maxOf(8, width / 40)
        }
        y += maxOf(8, height / 40)
    }
    return total > 0 && black.toFloat() / total > 0.98f
}


data class Calibration(
    val areaTopFrac: Float = 0.25f,       // below header/banner
    // v0.12: 3-row boards (Level 175, 5/5/3) put the bottom row at
    // y~0.64..0.82 of the frame. The old 0.75 bottom clipped that row
    // to ~0.61x bottle height, so all three real bottles classified
    // as ad bottles and vanished from the solver model. 0.85 covers
    // the bottom row + ad bottle; the booster panel below is one wide
    // connected component and is size-filtered out.
    val areaBottomFrac: Float = 0.85f,    // bottom row + ad, above booster buttons
    val capacity: Int = 4,
    val minBottles: Int = 3,
    // v0.33: Level 199 phase board is 17 bottles (5/6/6 + sack,
    // relay 14009-14015) — cap 16 read it UNKNOWN_SCREEN and the
    // agent stopped on a perfectly readable board. 20 leaves room
    // for a +bottle purchase on top of a 17-18 bottle phase board.
    val maxBottles: Int = 20,
    /** Palette match acceptance (colorScore units); relay-calibratable. */
    val paletteMaxScore: Double = 85.0,
    /** Shift layer-sample columns left/right (fraction of bottle width). */
    val sampleShiftFrac: Float = 0.0f,
    /** Cluster merge distance for adaptive per-frame color clustering. */
    val clusterMergeScore: Double = 55.0
)

/** Live calibration mutated by relay set-calibration commands; executor
 *  snapshots it into a Calibration for every read, no reinstall needed. */
object LiveCalibration {
    @Volatile var paletteMaxScore: Double = 85.0
    @Volatile var sampleShiftFrac: Float = 0.0f
    @Volatile var clusterMergeScore: Double = 55.0
    @Volatile var interTapMs: Long = 250
    @Volatile var tapDurationMs: Long = 95
    @Volatile var frameEverySec: Long = 15

    fun snapshot(): Calibration = Calibration(
        paletteMaxScore = paletteMaxScore,
        sampleShiftFrac = sampleShiftFrac,
        clusterMergeScore = clusterMergeScore
    )

    /** Whitelisted, range-checked. Returns applied keys or error string. */
    fun apply(params: Map<String, Double>): String {
        val applied = ArrayList<String>()
        for ((k, v) in params) {
            when (k) {
                "paletteMaxScore" -> { if (v !in 30.0..160.0) return "paletteMaxScore out of range 30..160"
                    paletteMaxScore = v }
                "sampleShiftFrac" -> { if (v !in -0.2..0.2) return "sampleShiftFrac out of range -0.2..0.2"
                    sampleShiftFrac = v.toFloat() }
                "clusterMergeScore" -> { if (v !in 15.0..90.0) return "clusterMergeScore out of range 15..90"
                    clusterMergeScore = v }
                "interTapMs" -> { if (v !in 200.0..3000.0) return "interTapMs out of range 200..3000"
                    interTapMs = v.toLong() }
                "tapDurationMs" -> { if (v !in 40.0..400.0) return "tapDurationMs out of range 40..400"
                    tapDurationMs = v.toLong() }
                "frameEverySec" -> { if (v !in 3.0..300.0) return "frameEverySec out of range 3..300"
                    frameEverySec = v.toLong() }
                else -> return "unknown calibration key: $k"
            }
            applied.add("$k=$v")
        }
        return "applied " + applied.joinToString(", ")
    }
}

/** Ice-base detection (v0.34, Level 200 fixture). The bottom
 *  row sits in a bright cyan-blue ice strip: pointed bottle
 *  bottoms inside a connected faceted ice base occupying the
 *  bottom ~20-25% of the bottle, edge-to-edge and merging
 *  adjacent bottles into one wide component.
 *
 *  Pixel class: bright cyan (b>=205, g>=135, r<=115, g>r+65,
 *  b>=g+5; measured ice rgb (70,235,255)/(1,145,244)/
 *  (88,227,250)). Slate liquid rgb(92,100,165) fails every
 *  term. Light-blue LIQUID rgb(5,155,220) passes the pixel
 *  test — pixels alone cannot separate ice from light-blue,
 *  so the bottle test is positional + brightness: ice fills
 *  the bottom band across the full width (measured overall
 *  0.55-0.61 of the bottom 14% on L200 slices vs ~0.00 on the
 *  top row) AND contains a bright cyan ridge (g>=185,
 *  b>=225; measured 0.17-0.26 of the bottom 22%) that
 *  light-blue liquid (g~155) and slate never reach. Edge
 *  fraction is logged but NOT gated: in a merged cluster the
 *  slice edges are inter-bottle ice valleys (darker, edge
 *  0.26-0.39) while the bright ridge sits at bottle centers.
 *  Conservative thresholds (overall>=0.40 AND bright>=0.08)
 *  keep every pre-L200 fixture at zero frozen. */
object IceDetector {
    const val OVERALL_THRESHOLD = 0.40
    const val BRIGHT_THRESHOLD = 0.08

    fun isIcePixel(r: Int, g: Int, b: Int): Boolean =
        b >= 205 && g >= 135 && r <= 115 && g > r + 65 && b >= g + 5

    /** Broader mask class for frozen bottom-band sampling:
     *  includes deep-blue ice facets rgb(1,104,209) below the
     *  bright ridge. Blue LIQUID rgb(21,22,190) has g~22 and
     *  slate rgb(92,100,165) b<190, so both survive the mask;
     *  only light-blue tips are ambiguous (see sampleLayers). */
    fun isIceMaskPixel(r: Int, g: Int, b: Int): Boolean =
        isIcePixel(r, g, b) ||
            (b >= 190 && g >= 80 && r <= 80 && g > r + 60)

    /** Bright cyan ridge facet: g>=185 separates ice from
     *  light-blue liquid (g~155) and slate (g~100). */
    fun isBrightIcePixel(r: Int, g: Int, b: Int): Boolean =
        g >= 185 && b >= 225 && r <= 120 && g > r + 80

    data class IceStats(val overallFrac: Double, val edgeFrac: Double,
                        val brightFrac: Double = 0.0) {
        val frozen get() = overallFrac >= OVERALL_THRESHOLD &&
            brightFrac >= BRIGHT_THRESHOLD
    }

    /** Ice fractions: overall/edge over the bottom 14% band,
     *  bright-ridge over the bottom 22% band. */
    fun stats(left: Int, top: Int, right: Int, bottom: Int,
              px: (Int, Int) -> Int): IceStats {
        val cw = right - left; val ch = bottom - top
        if (cw <= 0 || ch <= 0) return IceStats(0.0, 0.0, 0.0)
        val yBright = bottom - maxOf(4, ch * 22 / 100)
        val yOverall = bottom - maxOf(4, ch * 14 / 100)
        var ice = 0; var total = 0; var edgeIce = 0; var edgeTotal = 0
        var bright = 0; var brightTotal = 0
        var y = yBright
        while (y < bottom) {
            var x = left
            while (x < right) {
                val c = px(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF; val b = c and 0xFF
                brightTotal++; if (isBrightIcePixel(r, g, b)) bright++
                if (y >= yOverall) {
                    val isIce = isIcePixel(r, g, b)
                    total++; if (isIce) ice++
                    val edge = x < left + cw * 22 / 100 ||
                        x >= right - cw * 22 / 100
                    if (edge) { edgeTotal++; if (isIce) edgeIce++ }
                }
                x += 3
            }
            y += 3
        }
        return IceStats(
            if (total == 0) 0.0 else ice.toDouble() / total,
            if (edgeTotal == 0) 0.0 else edgeIce.toDouble() / edgeTotal,
            if (brightTotal == 0) 0.0 else bright.toDouble() / brightTotal)
    }
}

/** Pure cross-frame identity / divergence logic (unit-tested offline). */
object BoardMatching {

    /** Compatible if same shape/constraints and every layer either equal or
     *  UNKNOWN on one side (hidden layer revealed / misread refined).
     *  Layer-count change (empty<->1 layer) is a REAL change, never refined. */
    fun bottleCompatible(a: Bottle, b: Bottle): Boolean {
        if (a.locked && b.locked) return true
        if (a.locked != b.locked) return false
        if (a.capacity != b.capacity || a.sinkOnly != b.sinkOnly) return false
        if (a.onlyColor != null && b.onlyColor != null && a.onlyColor != b.onlyColor) return false
        if (a.layers.size != b.layers.size) return false
        return a.layers.zip(b.layers).all { (x, y) -> x == y || x == UNKNOWN || y == UNKNOWN || Palette.idsClose(x, y) }
    }

    fun exactBottle(a: Bottle, b: Bottle): Boolean =
        a.layers == b.layers && a.onlyColor == b.onlyColor &&
            a.locked == b.locked && a.capacity == b.capacity &&
            a.sinkOnly == b.sinkOnly && a.frozen == b.frozen
    // bottleCompatible deliberately ignores frozen (v0.34):
    // contents are identity; a frozen flip between frames is
    // detection jitter or a thaw, not a different bottle.
    // Consensus majority + canonical() carry the frozen state.

    /** Multiset match tolerant to UNKNOWN refinement (order may shift). */
    fun boardsMatchRefined(a: Board, b: Board): Boolean {
        if (a.bottles.size != b.bottles.size) return false
        val used = BooleanArray(b.bottles.size)
        fun assign(i: Int): Boolean {
            if (i == a.bottles.size) return true
            // Prefer exact matches first to avoid greedy dead ends.
            val order = b.bottles.indices.sortedByDescending {
                if (exactBottle(a.bottles[i], b.bottles[it])) 1 else 0
            }
            for (j in order) {
                if (!used[j] && bottleCompatible(a.bottles[i], b.bottles[j])) {
                    used[j] = true
                    if (assign(i + 1)) return true
                    used[j] = false
                }
            }
            return false
        }
        return assign(0)
    }

    /** Benign-rename board match (v0.4): [read] equals [expected] under a
     *  consistent color-id bijection where every renamed pair is
     *  Palette.idsClose (e.g. light-blue->teal), UNKNOWN refinement
     *  allowed, layer counts/tags/locked exact. Returns the rename map
     *  (expected id -> read id, only differing pairs) or null on any real
     *  content change. Executor uses this to continue after a verified
     *  pour instead of stopping on a rename. */
    fun renameMatch(expected: Board, read: Board): Map<Int, Int>? {
        if (expected.bottles.size != read.bottles.size) return null
        val used = BooleanArray(read.bottles.size)
        fun bottleRename(e: Bottle, r: Bottle, map: MutableMap<Int, Int>): Boolean {
            if (e.locked != r.locked || e.capacity != r.capacity) return false
            if (e.layers.size != r.layers.size) return false
            if (e.onlyColor != null && r.onlyColor != null &&
                e.onlyColor != r.onlyColor && !Palette.idsClose(e.onlyColor, r.onlyColor))
                return false
            val local = HashMap(map)
            for ((x, y) in e.layers.zip(r.layers)) {
                if (x == UNKNOWN || y == UNKNOWN || x == y) continue
                if (!Palette.idsClose(x, y)) return false
                val prev = local[x]
                if (prev != null && prev != y) return false
                if (local.entries.any { it.key != x && it.value == y }) return false
                local[x] = y
            }
            map.clear(); map.putAll(local)
            return true
        }
        fun assign(i: Int, map: MutableMap<Int, Int>): MutableMap<Int, Int>? {
            if (i == expected.bottles.size) return map
            for (j in read.bottles.indices) {
                if (used[j]) continue
                val trial = HashMap(map)
                if (bottleRename(expected.bottles[i], read.bottles[j], trial)) {
                    used[j] = true
                    val res = assign(i + 1, trial)
                    if (res != null) return res
                    used[j] = false
                }
            }
            return null
        }
        val map = assign(0, HashMap()) ?: return null
        return map.filter { it.key != it.value }
    }

    data class PhaseTransition(
        val extras: Int,                 // read bottles beyond expected count
        val revealedLocked: Int,         // locked expected bottles now revealed
        val rename: Map<Int, Int>        // benign color renames, if any
    )

    /** Board phase-transition acceptance (v0.5): completing rack-target
     *  colors can transform the board — racks disappear and reveal extra
     *  bottles behind them (live Level 174: bottles 8->12, racks 2->0,
     *  layout reflowed 4->6 per row, indices shifted). The pour itself
     *  succeeded and every expected bottle is present in the read board
     *  (contents+tag, rename/UNKNOWN-refinement tolerant) as a multiset
     *  subset; extra bottles / vanished racks / revealed covered bottles
     *  explain the remainder. Returns null on any real divergence (an
     *  expected bottle missing or changed), or when there is no phase
     *  evidence at all (same counts — renameMatch/boardsMatchRefined
     *  already cover that). Identity is by contents multiset, never index. */
    fun phaseTransition(
        expected: Board, read: Board, racksBefore: Int, racksAfter: Int
    ): PhaseTransition? {
        if (read.bottles.size < expected.bottles.size) return null
        val coveredBefore = expected.bottles.count { it.locked }
        val coveredAfter = read.bottles.count { it.locked }
        val extras = read.bottles.size - expected.bottles.size
        if (extras == 0 && racksAfter >= racksBefore && coveredAfter >= coveredBefore)
            return null // no phase evidence
        val used = BooleanArray(read.bottles.size)
        fun bottleMatch(e: Bottle, r: Bottle, map: MutableMap<Int, Int>): Boolean {
            if (e.capacity != r.capacity || e.layers.size != r.layers.size) return false
            // Tag: null->known is refinement (detection improved); a known
            // tag vanishing or changing is a real change — stop.
            if (e.onlyColor != null) {
                if (r.onlyColor == null) return false
                if (e.onlyColor != r.onlyColor &&
                    !Palette.idsClose(e.onlyColor, r.onlyColor)) return false
            }
            val local = HashMap(map)
            if (e.onlyColor != null && r.onlyColor != null && e.onlyColor != r.onlyColor) {
                val prev = local[e.onlyColor]
                if (prev != null && prev != r.onlyColor) return false
                local[e.onlyColor] = r.onlyColor
            }
            for ((x, y) in e.layers.zip(r.layers)) {
                if (x == UNKNOWN || y == UNKNOWN || x == y) continue
                if (!Palette.idsClose(x, y)) return false
                val prev = local[x]
                if (prev != null && prev != y) return false
                if (local.entries.any { it.key != x && it.value == y }) return false
                local[x] = y
            }
            map.clear(); map.putAll(local)
            return true
        }
        // Non-locked expected first (exact-preferring), locked last: a
        // locked bottle may match a still-locked read bottle, or consume
        // an unmatched read bottle as its revealed form when covered
        // count dropped.
        val order = expected.bottles.indices.sortedBy {
            if (expected.bottles[it].locked) 1 else 0 }
        fun assign(k: Int, map: MutableMap<Int, Int>, revealed: Int):
                Pair<Map<Int, Int>, Int>? {
            if (k == order.size) return map to revealed
            val e = expected.bottles[order[k]]
            val candidates = read.bottles.indices
                .filter { !used[it] }
                .sortedByDescending {
                    if (exactBottle(e, read.bottles[it])) 1 else 0 }
            for (j in candidates) {
                val r = read.bottles[j]
                if (!e.locked && !r.locked) {
                    val trial = HashMap(map)
                    if (bottleMatch(e, r, trial)) {
                        used[j] = true
                        val res = assign(k + 1, trial, revealed)
                        if (res != null) return res
                        used[j] = false
                    }
                } else if (e.locked && r.locked) {
                    used[j] = true
                    val res = assign(k + 1, map, revealed)
                    if (res != null) return res
                    used[j] = false
                } else if (e.locked && !r.locked && coveredAfter < coveredBefore &&
                    revealed < coveredBefore - coveredAfter) {
                    used[j] = true
                    val res = assign(k + 1, map, revealed + 1)
                    if (res != null) return res
                    used[j] = false
                }
            }
            return null
        }
        val (map, revealed) = assign(0, HashMap(), 0) ?: return null
        if (extras == 0 && racksAfter >= racksBefore && revealed == 0) return null
        return PhaseTransition(extras, revealed, map.filter { it.key != it.value })
    }

    /** Positional bottle match: same index, refinement-tolerant. */
    fun bottleAtMatches(board: Board, read: Board, idx: Int): Boolean {
        val want = board.bottles.getOrNull(idx) ?: return false
        val got = read.bottles.getOrNull(idx) ?: return false
        return bottleCompatible(want, got)
    }

    /** Whole board unchanged AT THE SAME POSITIONS (v0.11). */
    fun boardsMatchPositional(board: Board, read: Board): Boolean =
        board.bottles.size == read.bottles.size &&
            board.bottles.indices.all { bottleAtMatches(board, read, it) }

    /** No-change pour check: pre-move source AND destination still
     *  hold their pre-move contents AT THEIR OWN POSITIONS, bottle
     *  count unchanged — the pour never took. Positional since
     *  v0.11: the old order-insensitive set version could not tell
     *  {empty@10, full@11} (unchanged) from {full@10, empty@11}
     *  (expected after pouring the full bottle into the empty), so
     *  no-op taps on a corked bottle "verified" three times live.
     *  Caller must check POPUP first: never retry taps over a popup. */
    fun pourUnchanged(before: Board, after: Board, move: Move): Boolean {
        if (before.bottles.size != after.bottles.size) return false
        return bottleAtMatches(before, after, move.from) &&
            bottleAtMatches(before, after, move.to)
    }

    /** Actual pour change at the tapped positions: source lost the
     *  group AND destination gained it (expected post-pour contents
     *  at move.from / move.to). Required when the pour only swaps
     *  bottle identities in the contents multiset (full -> empty),
     *  where set matching alone cannot distinguish pour from no-op. */
    fun pourChangedPositional(expectedAfter: Board, read: Board, move: Move): Boolean =
        bottleAtMatches(expectedAfter, read, move.from) &&
            bottleAtMatches(expectedAfter, read, move.to)

    /** Benign tagged-bottle top-layer refinement (v0.8): [read] equals
     *  [expected] except ONE bottle — neither pour source nor
     *  destination — differs only in its TOP layer, and that bottle is
     *  rope/tagged (cream tag contaminating the top-band sample, live
     *  fresh board: expected brown, read green, pour itself verified).
     *  Returns "bottle[i] top expected->read" description or null on
     *  any real change (two bottles, non-top layer, untagged bottle,
     *  src/dst top, layer-count/tag change). Executor replans instead
     *  of stopping; the fresh read becomes the new truth. */
    fun benignTagRefinement(expected: Board, read: Board, move: Move): String? {
        if (expected.bottles.size != read.bottles.size) return null
        val used = BooleanArray(read.bottles.size)
        // Returns refinement description ("" = none yet) or null = fail.
        fun assign(i: Int, refined: String?): String? {
            if (i == expected.bottles.size) return refined
            val e = expected.bottles[i]
            for (j in read.bottles.indices) {
                if (used[j]) continue
                val r = read.bottles[j]
                if (bottleCompatible(e, r)) {
                    used[j] = true
                    val res = assign(i + 1, refined)
                    if (res != null) return res
                    used[j] = false
                    continue
                }
                // Candidate refinement pair: strict shape checks.
                if (refined != null) continue
                if (i == move.from || i == move.to) continue
                if (e.locked || r.locked || e.capacity != r.capacity) continue
                if (e.onlyColor == null && r.onlyColor == null) continue
                if (e.onlyColor != null && r.onlyColor != null &&
                    e.onlyColor != r.onlyColor &&
                    !Palette.idsClose(e.onlyColor, r.onlyColor)) continue
                if (e.layers.size != r.layers.size || e.layers.isEmpty()) continue
                val lowerOk = e.layers.dropLast(1).zip(r.layers.dropLast(1))
                    .all { (x, y) -> x == y || x == UNKNOWN || y == UNKNOWN ||
                        Palette.idsClose(x, y) }
                if (!lowerOk) continue
                val et = e.layers.last(); val rt = r.layers.last()
                if (et == rt || et == UNKNOWN || rt == UNKNOWN) continue
                used[j] = true
                val res = assign(i + 1,
                    "bottle[$i] top ${Palette.name(et)}->${Palette.name(rt)}")
                if (res != null) return res
                used[j] = false
            }
            return null
        }
        val res = assign(0, null) ?: return null
        return res.ifEmpty { null }
    }

    /** Structural plausibility (v0.9): a read board that could be a
     *  real game state. Bottle count in range, layers within capacity,
     *  no color absurdly over-represented. Dead boards are plausible;
     *  stuck handling is separate from divergence. */
    fun plausible(board: Board): Boolean {
        if (board.bottles.size !in 3..20) return false
        if (board.bottles.any { it.layers.size > it.capacity || it.capacity !in 1..20 })
            return false
        val counts = HashMap<Int, Int>()
        for (b in board.bottles) for (c in b.layers)
            if (c != UNKNOWN) counts[c] = (counts[c] ?: 0) + 1
        // One color fills at most ~2 bottles in observed levels, but a
        // tall clay bottle holds ~10 of one color (Level 176 pink x10
        // across board) — cap at 20, not 12.
        if (counts.values.any { it > 20 }) return false
        return true
    }

    /** Pour verified in [read]: expected post-pour source AND
     *  destination bottles are both present (contents multiset,
     *  refinement-tolerant), whatever else changed/misread. */
    fun pourVerified(expectedAfter: Board, read: Board, move: Move): Boolean {
        val used = BooleanArray(read.bottles.size)
        for (idx in listOf(move.from, move.to)) {
            val want = expectedAfter.bottles.getOrNull(idx) ?: return false
            val j = read.bottles.indices.firstOrNull {
                !used[it] && bottleCompatible(want, read.bottles[it]) } ?: return false
            used[j] = true
        }
        return true
    }

    /** Pour physics (v0.19): a real pour conserves total layers
     *  and per-color counts (UNKNOWN may refine to a color, a
     *  color may refine to UNKNOWN, close renames allowed), and
     *  source/destination layer counts change by exactly the
     *  moved group size. Phase transitions/unlocks are handled
     *  before this gate in assessAfterPour. */
    fun pourPhysicsConsistent(before: Board, read: Board, move: Move): Boolean {
        if (before.bottles.size != read.bottles.size) return false
        val srcBefore = before.bottles.getOrNull(move.from) ?: return false
        val dstBefore = before.bottles.getOrNull(move.to) ?: return false
        val srcRead = read.bottles.getOrNull(move.from) ?: return false
        val dstRead = read.bottles.getOrNull(move.to) ?: return false
        if (srcRead.layers.size != srcBefore.layers.size - move.amount)
            return false
        if (dstRead.layers.size != dstBefore.layers.size + move.amount)
            return false
        if (before.bottles.sumOf { it.layers.size } !=
            read.bottles.sumOf { it.layers.size }) return false
        fun counts(b: Board): Map<Int, Int> =
            b.bottles.flatMap { it.layers }.filter { it != UNKNOWN }
                .groupingBy { it }.eachCount()
        val cb = counts(before); val cr = counts(read)
        val unknownBefore = before.bottles.sumOf { b ->
            b.layers.count { it == UNKNOWN } }
        val unknownRead = read.bottles.sumOf { b ->
            b.layers.count { it == UNKNOWN } }
        // Known-color loss must be explained by new unknowns;
        // known-color gain by refined unknowns. A color swapping
        // to a non-close color (red->orange) is neither.
        var loss = 0; var gain = 0
        for (c in cb.keys + cr.keys) {
            val d = (cr[c] ?: 0) - (cb[c] ?: 0)
            if (d < 0) loss -= d else gain += d
        }
        if (loss > maxOf(0, unknownRead - unknownBefore) &&
            gain > maxOf(0, unknownBefore - unknownRead)) return false
        if (loss > 0 && gain > 0 &&
            unknownBefore == unknownRead) return false
        return true
    }

    enum class AfterPour {
        VERIFIED,           // exact/refined/rename/tag/phase: continue
        REFINEMENT,         // divergence tolerated: accept read as truth
        RETRY_NO_CHANGE,    // pour didn't take: retry tap pair
        RETRY_SETTLE,       // physics-inconsistent (animation): re-read settled, no tap
        STOP_UNREADABLE     // implausible board: stop
    }

    /** Divergence policy inversion (v0.9, Sonam: "reading needs to be
     *  a lot more flexible vs stalling"). A mismatch is information,
     *  not a stop condition: if the pour verified OR the latest board
     *  is plausible, accept the latest read as truth, log the
     *  refinement, replan, continue. Unknown/refined/renamed layers
     *  never stop. Stops live elsewhere: popup/no-moves screen,
     *  unreadable board (impossible bottle count -> UNKNOWN_SCREEN /
     *  implausible here), repeated identical stuck state, user STOP.
     *  Returns decision to human-readable reason. */
    fun assessAfterPour(
        before: Board, expectedAfter: Board, read: Board, move: Move,
        racksBefore: Int, racksAfter: Int
    ): Pair<AfterPour, String> {
        // v0.11: UNCHANGED / POSITIONS FIRST, before any
        // order-insensitive set match. Pouring a full bottle into an
        // empty one only swaps identities in the contents multiset
        // ({empty@10, full@11} -> {full@10, empty@11}); set matching
        // expectedAfter against the UNCHANGED board succeeded and
        // no-op taps on the corked slate bottle "verified" x3 live.
        // A pour is verified by actual change: source lost the group
        // and destination gained it at their positions.
        if (boardsMatchPositional(before, read) ||
            pourUnchanged(before, read, move))
            return AfterPour.RETRY_NO_CHANGE to
                "no change after pour (source/destination unchanged at their positions)"
        // Identity-swap pour (full -> empty): layers multiset is
        // identical before/after (tags may differ), so set matching
        // cannot distinguish pour from no-op in EITHER direction —
        // only positions can. Positional expected = verified;
        // anything else = no-change retry.
        val identitySwap = before.bottles.map { it.layers }.sortedBy { it.toString() } ==
            expectedAfter.bottles.map { it.layers }.sortedBy { it.toString() }
        if (identitySwap && read.bottles.size == before.bottles.size) {
            return if (pourChangedPositional(expectedAfter, read, move))
                AfterPour.VERIFIED to
                    "verified (identity-swap pour confirmed at source/destination positions)"
            else AfterPour.RETRY_NO_CHANGE to
                "identity-swap pour not confirmed at source/destination positions"
        }
        if (boardsMatchRefined(before, read))
            return AfterPour.RETRY_NO_CHANGE to "no change after pour"
        if (renameMatch(before, read) != null)
            return AfterPour.RETRY_NO_CHANGE to "no change except color rename"
        if (boardsMatchRefined(expectedAfter, read))
            return AfterPour.VERIFIED to "verified"
        renameMatch(expectedAfter, read)?.let { rename ->
            return AfterPour.VERIFIED to "benign color rename (" +
                rename.entries.joinToString {
                    "${Palette.name(it.key)}->${Palette.name(it.value)}" } + ")"
        }
        benignTagRefinement(expectedAfter, read, move)?.let {
            return AfterPour.VERIFIED to "benign tagged-bottle top-layer refinement ($it)"
        }
        phaseTransition(expectedAfter, read, racksBefore, racksAfter)?.let { phase ->
            return AfterPour.VERIFIED to "board phase transition " +
                "(bottles ${expectedAfter.bottles.size}->${read.bottles.size}, " +
                "racks $racksBefore->$racksAfter, extras=${phase.extras} " +
                "revealedLocked=${phase.revealedLocked})"
        }
        // Unlock/reveal: covered or hidden count dropped.
        val unlockLike = read.bottles.count { it.locked } <
            before.bottles.count { it.locked } ||
            read.bottles.sumOf { b -> b.layers.count { it == UNKNOWN } } <
            before.bottles.sumOf { b -> b.layers.count { it == UNKNOWN } }
        if (unlockLike)
            return AfterPour.VERIFIED to "unlock/reveal detected"
        if (pourVerified(expectedAfter, read, move))
            return AfterPour.REFINEMENT to
                "pour verified; other bottles refined/misread — accepting latest read as truth"
        if (!plausible(read))
            return AfterPour.STOP_UNREADABLE to "board implausible/unreadable"
        // Pour-physics gate (v0.19, relay 2928): refinement must
        // not accept a partial-pour/animation read — only 1 of 3
        // red layers had moved, bright red read orange, color
        // counts not conserved. Reject and re-read settled;
        // never re-tap (the pour may have fully taken).
        if (!pourPhysicsConsistent(before, read, move))
            return AfterPour.RETRY_SETTLE to
                "read inconsistent with pour physics (layer/color " +
                "counts not conserved or moved group size wrong) — " +
                "animation/partial pour, re-reading settled frame"
        if (plausible(read))
            return AfterPour.REFINEMENT to
                "read diverged from expectation but board is plausible — " +
                "accepting latest read as truth and replanning"
        return AfterPour.STOP_UNREADABLE to "board implausible/unreadable"
    }

    /** Greedy nearest-neighbor assignment prev->fresh by position, with a
     *  large penalty for content-incompatible pairs. Stable identity even
     *  when row-major indices shuffle between frames. */
    fun matchAssignment(
        prev: List<DetectedObject>,
        fresh: List<DetectedObject>
    ): Map<Int, Int> {
        data class PairCost(val i: Int, val j: Int, val cost: Double)
        val pairs = ArrayList<PairCost>()
        for (i in prev.indices) for (j in fresh.indices) {
            val dx = (prev[i].centerX - fresh[j].centerX).toDouble()
            val dy = (prev[i].centerY - fresh[j].centerY).toDouble()
            var cost = sqrt(dx * dx + dy * dy)
            val pb = prev[i].bottle; val fb = fresh[j].bottle
            if (pb == null || fb == null || !bottleCompatible(pb, fb)) cost += 100000.0
            if (prev[i].kind != fresh[j].kind) cost += 5000.0
            pairs.add(PairCost(i, j, cost))
        }
        val out = HashMap<Int, Int>()
        val usedJ = HashSet<Int>()
        for (p in pairs.sortedBy { it.cost }) {
            if (p.i in out || p.j in usedJ) continue
            out[p.i] = p.j; usedJ.add(p.j)
        }
        return out
    }

    /** Identity compatibility for pre-tap matching (v0.28, L186
     *  relay 7401-7423): the PLANNING board is not the raw read —
     *  planningBoard reconciles sink capacity to the visible color
     *  total (orange sink cap15 read -> cap16 planned, visible
     *  orange = 16), pins sink onlyColor, and unknowns low-conf
     *  layers. bottleCompatible demands exact capacity, so the
     *  destination sink NEVER matched its own fresh read: identity
     *  check failed, replan picked the same move, loop guard
     *  stopped the run with zero taps. Identity must tolerate
     *  planning transforms + read jitter: sink capacity/layer-count
     *  jitter (same single color), while normal bottles keep exact
     *  capacity/layers. This is identity only — pour verification
     *  keeps strict bottleCompatible. */
    fun identityCompatible(fresh: Bottle, expected: Bottle): Boolean {
        if (fresh.locked != expected.locked) return false
        if (fresh.sinkOnly != expected.sinkOnly) return false
        // frozen ignored (v0.34 jitter/thaw tolerance, see above):
        // an iced bottle is tappable either way, contents decide.
        if (fresh.onlyColor != null && expected.onlyColor != null &&
            fresh.onlyColor != expected.onlyColor) return false
        if (fresh.sinkOnly) {
            // Sink = single committed color; capacity is a
            // fill-height estimate and planning may reconcile it
            // upward. Match on color, tolerate cap/layer jitter.
            val fc = fresh.layers.lastOrNull { it != UNKNOWN }
            val ec = expected.layers.lastOrNull { it != UNKNOWN }
            if (fc != null && ec != null && fc != ec &&
                !Palette.idsClose(fc, ec)) return false
            if (kotlin.math.abs(fresh.capacity - expected.capacity) > 4)
                return false
            if (kotlin.math.abs(fresh.layers.size - expected.layers.size) > 2)
                return false
            return true
        }
        return bottleCompatible(fresh, expected)
    }

    /** Find [expected] in a fresh reading: identity-compatible
     *  candidates, nearest to [near] first. Fallback (v0.28): the
     *  nearest tappable object at [near]'s position with matching
     *  top color / sink flag — position is identity when contents
     *  jitter; layout does not move between plan and tap. Null if
     *  none (caller replans, never guesses across the board). */
    fun findByContents(
        reading: BoardReading,
        expected: Bottle,
        near: DetectedObject
    ): DetectedObject? {
        fun dist2(o: DetectedObject): Float {
            val dx = o.centerX - near.centerX; val dy = o.centerY - near.centerY
            return dx * dx + dy * dy
        }
        val candidates = reading.bottles.filter { obj ->
            val b = obj.bottle ?: return@filter false
            identityCompatible(b, expected) && obj.tappable
        }
        candidates.minByOrNull { dist2(it) }?.let { return it }
        // Position fallback: same spot (within ~half bottle width),
        // same top color (or both empty), same sink flag.
        val tol = maxOf(near.width, 60) * 0.75f
        return reading.bottles.filter { obj ->
            val b = obj.bottle ?: return@filter false
            obj.tappable && b.sinkOnly == expected.sinkOnly &&
                b.locked == expected.locked &&
                (b.top == expected.top ||
                    (b.top != null && expected.top != null &&
                        Palette.idsClose(b.top!!, expected.top!!))) &&
                dist2(obj) <= tol * tol
        }.minByOrNull { dist2(it) }
    }

    /** Row-major ordering by centerY clustering (anchor tolerance), then x.
     *  Replaces v1 fixed buckets whose boundaries flipped indices. */
    fun orderRowMajor(objects: List<DetectedObject>, medianH: Int): List<DetectedObject> {
        if (objects.isEmpty()) return objects
        val tol = max(20f, medianH * 0.45f)
        val rows = ArrayList<MutableList<DetectedObject>>()
        val anchors = ArrayList<Float>()
        for (o in objects.sortedBy { it.centerY }) {
            val idx = anchors.indices.minByOrNull { abs(anchors[it] - o.centerY) }
            if (idx != null && abs(anchors[idx] - o.centerY) <= tol) {
                rows[idx].add(o)
                anchors[idx] = rows[idx].map { it.centerY }.average().toFloat()
            } else {
                rows.add(mutableListOf(o)); anchors.add(o.centerY)
            }
        }
        return rows.indices.sortedBy { anchors[it] }
            .flatMap { r -> rows[r].sortedBy { it.centerX } }
    }
}

/** Multi-frame consensus (v0.9): merge 2-3 readings of (nominally) the
 *  same board into one, per-bottle/per-layer majority with confidence.
 *  Single-frame outliers (tag cream in a sample, animation transient,
 *  rename flip) lose the vote instead of stopping execution. Screen
 *  kind by majority — a popup needs a majority, so one corrupted
 *  frame can't stop the run, and a real popup (persistent) wins 2-3
 *  frames and stops before any tap. Bottle identity by row-major
 *  index within the modal bottle count (layout is stable across a
 *  settle window; count changes are phase transitions handled by
 *  re-reading, not merging across counts). */
/** Layer-stack invariant (v0.15). Hidden "?" layers are always a
 *  contiguous run at the BOTTOM of a bottle, under every revealed
 *  layer. An UNKNOWN above a known layer is physically impossible:
 *  it is a phantom band from fill-height rounding (surface highlight
 *  / glyph-like glass rows above the liquid made topY round a
 *  3-layer bottle up to 4; live Level 176 bottle[2] read
 *  [purple brown pink ?], top unknown blocked the pink->clay
 *  completion and the agent stuck with a legal move on screen).
 *  Trim unknown layers above the highest known layer. Clay sink
 *  bottles are single-color by construction, so an UNKNOWN anywhere
 *  in a sink (stone-shadow bottom band read "?") fills with the
 *  known sink color. Pure logic for JVM tests. */
object LayerSanitizer {
    fun sanitize(layers: List<Int>, sinkOnly: Boolean = false): List<Int> {
        val known = layers.lastOrNull { it != UNKNOWN } ?: return layers
        if (sinkOnly) {
            // v0.48 (relay 28675-28723): a clay sink is single-color
            // by construction (prefilled one color, pour-in only,
            // matching top only), yet the orange sink read
            // [orange x12, yellow] — a phantom amber band above the
            // surface (rgb 251,147,20, score 33 vs 0 for every real
            // layer) classified yellow. The planner then tapped
            // illegal yellow pours into it (2->10 x3, 8->10, all
            // no-change) until a re-read dropped the phantom.
            // Enforce the invariant: when one known color is the
            // strict majority of known layers, every layer reads as
            // that color. A tie (no majority) is left untouched —
            // genuine ambiguity, not a phantom band.
            val knownLayers = layers.filter { it != UNKNOWN }
            val (modal, modalCount) = knownLayers.groupingBy { it }
                .eachCount().maxByOrNull { it.value }!!
            return if (modalCount * 2 > knownLayers.size)
                List(layers.size) { modal }
            else layers.map { if (it == UNKNOWN) known else it }
        }
        val highestKnown = layers.indexOfLast { it != UNKNOWN }
        return layers.take(highestKnown + 1)
    }
}

object BoardConsensus {

    fun merge(readings: List<BoardReading>): BoardReading {
        require(readings.isNotEmpty()) { "consensus needs >=1 reading" }
        if (readings.size == 1) return readings[0]
        val screenVotes = readings.groupingBy { it.screen }.eachCount()
        val screen = screenVotes.maxByOrNull { it.value }!!.key
        if (screen != ScreenKind.BOARD) {
            // Majority non-board screen (popup/home/unknown): return a
            // representative reading of that kind.
            return readings.first { it.screen == screen }
        }
        val allBoardReadings = readings.filter {
            it.screen == ScreenKind.BOARD && it.board != null }
        if (allBoardReadings.isEmpty()) return readings.first()
        // v0.13: incomplete/animation reads (count below the known
        // total) never outvote a complete read. Live v0.12: counts
        // fluctuated 13->9->13->11->13->7 and a 7-bottle partial
        // model dead-ended the planner. If any complete read is in
        // the set, merge only complete reads.
        val completeReadings = allBoardReadings.filter { it.complete }
        val boardReadings = completeReadings.ifEmpty { allBoardReadings }
        if (boardReadings.size == 1) return boardReadings[0]
        // Modal bottle count; merge only readings with that count.
        val modalCount = boardReadings.groupingBy { it.bottles.size }
            .eachCount().maxByOrNull { it.value }!!.key
        val group = boardReadings.filter { it.bottles.size == modalCount }
        if (group.size == 1) return group[0]
        val n = group.size
        val bottles = ArrayList<DetectedObject>()
        val layerConf = ArrayList<List<Double>>()
        for (i in 0 until modalCount) {
            val objs = group.map { it.bottles[i] }
            val kind = objs.groupingBy { it.kind }.eachCount()
                .maxByOrNull { it.value }!!.key
            val lockedVotes = objs.count { it.bottle?.locked == true }
            val locked = lockedVotes * 2 > n
            // Lock confidence (v0.10): consensus share, tempered by
            // per-frame sack-evidence confidence when available.
            val frameLockConf = objs.filter { it.bottle?.locked == true }
                .map { it.lockConfidence }.filter { it >= 0.0 }
            val lockConfidence = if (!locked) -1.0 else {
                val share = lockedVotes.toDouble() / n
                if (frameLockConf.isEmpty()) share
                else minOf(share, frameLockConf.average().coerceAtLeast(share * 0.5))
            }
            // Tag: majority non-null color if at least half saw a tag.
            val tagVotes = objs.mapNotNull { it.bottle?.onlyColor }
                .groupingBy { it }.eachCount()
            val tag = tagVotes.maxByOrNull { it.value }
                ?.takeIf { it.value * 2 >= n }?.key
            val layerCount = objs.map { it.bottle?.layers?.size ?: 0 }
                .groupingBy { it }.eachCount()
                .maxByOrNull { it.value }!!.key
            val layers = ArrayList<Int>()
            val confs = ArrayList<Double>()
            for (j in 0 until layerCount) {
                val votes = objs.mapNotNull {
                    it.bottle?.layers?.getOrNull(j) }
                if (votes.isEmpty()) { layers.add(UNKNOWN); confs.add(0.0); continue }
                val winner = votes.groupingBy { it }.eachCount()
                    .maxByOrNull { it.value }!!
                layers.add(winner.key)
                confs.add(winner.value.toDouble() / n)
            }
            // Representative object (bbox/samples) = reading whose bottle
            // best matches consensus; contents replaced by consensus.
            val rep = objs.maxByOrNull { o ->
                val b = o.bottle
                if (b == null) -1 else b.layers.zip(layers).count { it.first == it.second } +
                    if (b.onlyColor == tag) 2 else 0
            } ?: objs[0]
            val sinkVotes = objs.count { it.bottle?.sinkOnly == true }
            val sinkOnly = sinkVotes * 2 > n
            // Frozen majority (v0.34): one frame's ice misread
            // cannot freeze/thaw a bottle in the merged board.
            val frozenVotes = objs.count { it.bottle?.frozen == true }
            val frozen = frozenVotes * 2 > n
            val iceFrac = objs.map { it.iceFrac }.filter { it >= 0.0 }
                .average().takeIf { !it.isNaN() } ?: -1.0
            val capacity = objs.mapNotNull { it.bottle?.capacity }
                .groupingBy { it }.eachCount()
                .maxByOrNull { it.value }?.key ?: 4
            bottles.add(rep.copy(
                kind = if (!locked && kind == ObjectKind.COVERED_BOTTLE)
                    ObjectKind.LIQUID_BOTTLE else kind,
                bottle = Bottle(
                    LayerSanitizer.sanitize(layers, sinkOnly).toMutableList(),
                    capacity, onlyColor = tag, locked = locked,
                    sinkOnly = sinkOnly,
                    unlockColor = objs.mapNotNull { it.bottle?.unlockColor }
                        .groupingBy { it }.eachCount()
                        .maxByOrNull { it.value }?.key,
                    keyLayer = objs.mapNotNull {
                        it.bottle?.keyLayer?.takeIf { k -> k >= 0 } }
                        .groupingBy { it }.eachCount()
                        .maxByOrNull { it.value }
                        ?.takeIf { it.value * 2 >= n }?.key ?: -1,
                    keyColor = objs.mapNotNull { it.bottle?.keyColor }
                        .groupingBy { it }.eachCount()
                        .maxByOrNull { it.value }
                        ?.takeIf { it.value * 2 >= n }?.key,
                    frozen = frozen),
                note = (rep.note + " consensus$n").trim(),
                lockConfidence = lockConfidence, iceFrac = iceFrac))
            layerConf.add(confs)
        }
        val targets = group.flatMap { it.targetColors }
            .groupingBy { it }.eachCount()
            .filter { it.value * 2 >= n }.keys.toList()
        val sackTargets = bottles.mapNotNull { it.bottle?.unlockColor }.distinct()
        val obstacles = group.maxByOrNull { it.obstacles.size }!!.obstacles
        val allConf = layerConf.flatten()
        val confidence = if (allConf.isEmpty()) 1.0 else allConf.average()
        val board = Board(bottles.map { it.bottle!! })
        val note = "consensus of $n frames conf=${"%.2f".format(confidence)} " +
            "bottles=$modalCount covered=${bottles.count { it.kind == ObjectKind.COVERED_BOTTLE }} " +
            "empty=${bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE }} " +
            "racks=${obstacles.count { it.kind == ObjectKind.RACK }} " +
            "ad=${obstacles.count { it.kind == ObjectKind.AD_BOTTLE }} " +
            "frozen=${bottles.count { it.bottle?.frozen == true }}" +
            (if (targets.isNotEmpty())
                " targets=${targets.joinToString(",") { Palette.name(it) }}" else "") +
            if (sackTargets.isNotEmpty())
                " sackTargets=${sackTargets.joinToString(",") { Palette.name(it) }}" else ""
        return BoardReading(ScreenKind.BOARD, board, bottles, obstacles,
            note, targets, sackTargets, layerConf, confidence,
            complete = group.all { it.complete })
    }

    /** Confidence-aware planning board (v0.9): layers the consensus
     *  didn't agree on (confidence <= 2/3) become UNKNOWN for the
     *  planner — uncertainty to reveal/re-read, not hard facts that
     *  block legal moves or force wrong pours. Identity/expected
     *  boards keep the consensus colors. */
    /** Why a read tag should not hard-block pours (v0.31 L193):
     *  - INCONSISTENT: contents majority is another color and
     *    the tag color is absent (blue x2-3 bottle read
     *    tag=slate conf0.99 from neck glass). A tagged bottle
     *    can hold wrong colors, but majority-other + tag-absent
     *    is a misread signature, not a fill state.
     *  - LOW-CONFIDENCE: vote share <=0.45 (L193 bottle1 red
     *    conf0.15-0.28, slate glass votes dominant).
     *  Returns reason or null for a trustworthy tag. */
    fun tagSoftReason(obj: DetectedObject?): String? {
        val b = obj?.bottle ?: return null
        val tag = b.onlyColor ?: return null
        if (b.sinkOnly) return null
        val known = b.layers.filter { it != UNKNOWN }
        if (known.isNotEmpty() && tag !in known) {
            val majority = known.groupingBy { it }.eachCount()
                .maxByOrNull { it.value }
            if (majority != null && majority.value >= 2 &&
                    majority.value * 2 > known.size)
                return "inconsistent tag=${Palette.name(tag)} vs contents " +
                    "majority ${Palette.name(majority.key)}x${majority.value}"
        }
        if (obj.tagConfidence in 0.0..0.45)
            return "low-confidence tag=${Palette.name(tag)} " +
                "conf=${"%.2f".format(obj.tagConfidence)}"
        return null
    }

    /** [softTags] (v0.31): also drop low-confidence tags.
     *  Inconsistent tags are ALWAYS softened (misread signature
     *  above); low-confidence-but-consistent tags stay hard in
     *  normal planning. v0.37: the executor's fallback is the
     *  relaxed-destination trial (Solver.relaxedDestinationTrial);
     *  [softTags] is retained for fixture tests. */
    fun planningBoard(reading: BoardReading, softTags: Boolean = false): Board {
        val board = reading.board ?: return Board(emptyList())
        // Sink capacity reconciliation (v0.27, L185 endgame relay
        // 7299): tall-sink capacity is estimated from fill height
        // and jitters frame to frame (13/cap16, then 12/cap15);
        // visible light-blue total was 16 > cap15, so whole-group
        // x4 was blocked by space=3 and the agent stuck with the
        // winning pour on screen. The visible total of the sink
        // color is ground truth the capacity estimate must fit:
        // raise capacity to the visible total, which also makes
        // sink space >= the largest matching top group outside.
        val visibleTotals = HashMap<Int, Int>()
        for (b in board.bottles) for (c in b.layers)
            if (c != UNKNOWN) visibleTotals[c] =
                (visibleTotals[c] ?: 0) + 1
        return Board(board.bottles.mapIndexed { i, b ->
            val confs = reading.layerConfidence.getOrNull(i)
            // NOTE: no LayerSanitizer here — a low-confidence TOP
            // layer becoming UNKNOWN is a real layer of uncertain
            // color, not a phantom band. Phantom unknowns are
            // trimmed in the reader/consensus merge, where the
            // unknown came from sampling, not from confidence.
            val layers = if (confs == null) b.layers else b.layers.mapIndexed { j, c ->
                if ((confs.getOrNull(j) ?: 1.0) <= 0.67) UNKNOWN else c
            }
            // Low-confidence locked (v0.10): a "sack" without positive
            // sack evidence is probably a revealed ?-layer bottle
            // (live v0.9: [?,yellow,?,purple] read locked, purple
            // completion move invisible, agent stuck). Plan it as
            // revealed with its sampled layers (UNKNOWN where the
            // read has no sample); executor verifies by contents and
            // re-reads after the pour. High-confidence sacks stay
            // locked and are never tapped.
            // Clay-base sink (v0.14): only the matching prefilled
            // color may be poured in — pin onlyColor to the known
            // top color so even an UNKNOWN-top misread cannot let a
            // wrong color commit into the sink.
            val sinkColor = if (b.sinkOnly)
                layers.lastOrNull { it != UNKNOWN } else null
            val lockConf = reading.bottles.getOrNull(i)?.lockConfidence ?: -1.0
            // v0.31 tag sanity vs contents (see tagSoftReason).
            val softReason = tagSoftReason(reading.bottles.getOrNull(i))
            val effectiveTag = when {
                sinkColor != null -> sinkColor
                softReason != null &&
                    (softTags || softReason.startsWith("inconsistent")) -> null
                else -> b.onlyColor
            }
            val reconciledCap = if (b.sinkOnly && sinkColor != null)
                max(b.capacity, visibleTotals[sinkColor] ?: b.capacity)
            else b.capacity
            if (b.locked && lockConf in 0.0..0.67) {
                val sampled = if (layers.isEmpty() || layers.all { it == UNKNOWN } &&
                    reading.bottles.getOrNull(i)?.samples?.isNotEmpty() == true)
                    reading.bottles[i].samples.map {
                        if (it.gray) UNKNOWN else it.colorId }
                else layers
                b.copy(layers = sampled, locked = false, capacity = reconciledCap, onlyColor = effectiveTag)
            } else b.copy(layers = layers, capacity = reconciledCap, onlyColor = effectiveTag)
        })
    }
}

/** Known-total invariant (v0.13). Once a board total is established
 *  (e.g. 13 on Level 175), a read with FEWER bottles is an incomplete
 *  animation frame, not a new board: bottles never leave the board.
 *  v0.12's adaptive single-frame/poll accepted such frames (two
 *  consecutive short reads "agreed" — partly the same cached frame
 *  inside the 650ms screenshot rate limit — and the known total
 *  ratcheted down 13->...->7), so the planner dead-ended in a
 *  partial model missing the empty/completed/orange/green bottles
 *  still visible on screen. Likewise completed (corked) bottles
 *  never un-complete: a completed-count regression is a misread.
 *  The only legitimate total change is UP, when a rack phase
 *  transition reveals extra bottles (racks drop, or the pour just
 *  completed a rack target). Pure logic for JVM tests. */
object BoardTotalGuard {
    enum class Verdict {
        ESTABLISH,              // no known total yet: accept, set total
        FULL,                   // count == known total: accept
        PHASE_INCREASE,         // explained increase: accept, raise total
        INCOMPLETE_DROP,        // count < known total: animation frame
        UNEXPLAINED_INCREASE,   // count > known, no rack/completion cause
        PENDING_INCREASE,       // explained increase, awaiting confirmation
        HEALED_DOWN,            // total was phantom-raised; healed to modal
        COMPLETED_REGRESSION    // a corked bottle vanished from the read
    }

    fun acceptable(v: Verdict): Boolean =
        v == Verdict.ESTABLISH || v == Verdict.FULL ||
            v == Verdict.PHASE_INCREASE || v == Verdict.HEALED_DOWN


    /** Stateful known-total tracker (v0.17). Live Level 177: the
     *  wooden cabinets split into fake wood "bottles" during the
     *  pour animation, one read showed bottles=10 racks=1 (was
     *  8/2), the old guard called it a rack phase increase and
     *  ratcheted the total to 10 — then every real 8-bottle read
     *  was "incomplete 8/10", settle loops spun 7x per read, one
     *  verify took 23s, and pause could not halt the loops.
     *  Rules now:
     *  - An increase is only PENDING on first sight; it raises the
     *    total only when a SECOND consecutive read confirms the
     *    same higher count with racks still dropped (or the pour
     *    explained it). One animation/popup frame never raises.
     *  - If complete reads then consistently show a lower count
     *    with racks unchanged, the total heals DOWN to that modal
     *    count after 3 consistent reads (phantom raise recovery).
     *  - Heal UP (v0.18, relay 1878-1908): racks dropped 2->0 on an
     *    accepted 8-bottle read, THEN the unlocked 11-bottle board
     *    appeared with racks already 0 — no longer "dropped", pour
     *    had not completed a bottle, so every read was
     *    UNEXPLAINED_INCREASE and settle loops spun until Sonam
     *    restarted by hand (fresh read then accepted 11). An
     *    unexplained increase at the SAME count for 4 consecutive
     *    reads (~2s of settled frames) is a real unlock whose
     *    cause the guard missed, not an animation phantom; accept
     *    it as PHASE_INCREASE. Heal-down still repairs it if wrong.
     *  Pure logic for JVM tests; Executor owns one instance. */
    class Tracker {
        var knownTotal = -1; private set
        var knownCompleted = 0; private set
        var knownRacks = -1; private set
        private var pendingCount = -1
        private var pendingReads = 0
        private var lowerCount = -1
        private var lowerReads = 0
        private var lowerRacks = -1
        private var racksBeforeIncrease = -1
        private var unexplainedCount = -1
        private var unexplainedReads = 0
        // v0.46 oscillation damping (relay 25323): reads toggled
        // 14 bottles/racks=1 <-> 15/racks=0; each FULL read reset
        // the pending streak and each higher read reset the
        // heal-down streak, so neither side ever confirmed and
        // every plan aborted "board changed" into the loop guard.
        // Sightings now accumulate across interleaved reads of
        // the other count, but interleaving raises the bar
        // (pending 2->3, heal-down 3->4) so a single phantom
        // frame still cannot flip the total.
        private var pendingInterleaved = false
        private var lowerInterleaved = false

        fun reset() {
            knownTotal = -1; knownCompleted = 0; knownRacks = -1
            pendingCount = -1; pendingReads = 0
            lowerCount = -1; lowerReads = 0; lowerRacks = -1
            racksBeforeIncrease = -1
            unexplainedCount = -1; unexplainedReads = 0
            pendingInterleaved = false; lowerInterleaved = false
        }

        /** Feed one BOARD read; returns verdict. Acceptable
         *  verdicts update the invariant; others change nothing
         *  except pending/heal streaks. */
        fun assess(count: Int, completed: Int, racksRead: Int,
                   explainedIncrease: Boolean): Verdict {
            if (knownTotal <= 0) {
                // Establish needs 3 consistent reads (v0.36, relay
                // 14516-14547): after overlay Restart two reads
                // ~700ms apart both saw only the top row (6 of 11
                // bottles), established 6, solver proved that
                // truncated board dead and extreme rescue tapped
                // UNDO + the ~900-coin ADD_BOTTLE before stopping.
                // A third settled read gives a still-animating /
                // partially occluded row time to appear; a count
                // change mid-establish restarts the streak.
                if (count == pendingCount) pendingReads++
                else { pendingCount = count; pendingReads = 1 }
                if (pendingReads < 3) return Verdict.PENDING_INCREASE
                knownTotal = count; knownCompleted = completed
                knownRacks = racksRead
                pendingCount = -1; pendingReads = 0
                return Verdict.ESTABLISH
            }
            if (count < knownTotal) {
                if (pendingCount <= knownTotal) {
                    pendingCount = -1; pendingReads = 0
                    pendingInterleaved = false
                }
                unexplainedCount = -1; unexplainedReads = 0
                // Heal-down: consistent lower count, racks unchanged
                // from the accepted state => the raise was phantom
                // (cabinet/animation split), real total is modal.
                // New-level heal (v0.56, Level 250 carpet, relay
                // 38245-38302): transition went sorted board ->
                // dismissable popup -> next level WITHOUT a HOME
                // tap, so totalGuard was never reset: known
                // 17 bottles/13 completed/racks0, new board a
                // consistent 8/0 completed/racks1 (red carpet
                // hiding bottles, read as RACK). Racks CHANGED,
                // so heal-down reset every read and the agent
                // looped incomplete 8/17 until unreadable stop.
                // A settled smaller board whose completed count
                // collapsed to 0 from >=3 is a new level, not an
                // animation frame (corked bottles never vanish
                // mid-level): same count+racks for 4 reads heals.
                val newLevel = knownCompleted >= 3 && completed == 0
                if (racksRead == knownRacks ||
                    racksRead == racksBeforeIncrease || newLevel) {
                    if (count == lowerCount && racksRead == lowerRacks)
                        lowerReads++
                    else { lowerCount = count; lowerReads = 1
                        lowerRacks = racksRead
                        lowerInterleaved = false }
                    val need = when {
                        lowerInterleaved -> 4
                        newLevel && racksRead != knownRacks &&
                            racksRead != racksBeforeIncrease -> 4
                        else -> 3
                    }
                    if (lowerReads >= need) {
                        knownTotal = count
                        knownRacks = racksRead
                        racksBeforeIncrease = -1
                        knownCompleted = if (newLevel) completed
                            else minOf(knownCompleted, completed)
                        lowerCount = -1; lowerReads = 0; lowerRacks = -1
                        lowerInterleaved = false
                        return Verdict.HEALED_DOWN
                    }
                } else { lowerCount = -1; lowerReads = 0; lowerRacks = -1 }
                return Verdict.INCOMPLETE_DROP
            }
            if (completed < knownCompleted)
                return Verdict.COMPLETED_REGRESSION
            if (count == knownTotal) {
                if (pendingCount > knownTotal) pendingInterleaved = true
                else { pendingCount = -1; pendingReads = 0 }
                if (lowerCount in 0 until knownTotal)
                    lowerInterleaved = true
                else { lowerCount = -1; lowerReads = 0 }
                unexplainedCount = -1; unexplainedReads = 0
                knownCompleted = maxOf(knownCompleted, completed)
                knownRacks = racksRead
                return Verdict.FULL
            }
            // count > knownTotal
            val racksDropped = knownRacks >= 0 && racksRead < knownRacks
            if (!(racksDropped || explainedIncrease) ||
                count - knownTotal > 6) {
                pendingCount = -1; pendingReads = 0
                // Heal-up consensus (v0.18): same unexplained count
                // 4 reads running = real unlock, missed cause.
                if (count - knownTotal > 6) {
                    unexplainedCount = -1; unexplainedReads = 0
                    return Verdict.UNEXPLAINED_INCREASE
                }
                if (count == unexplainedCount) unexplainedReads++
                else { unexplainedCount = count; unexplainedReads = 1 }
                if (unexplainedReads < 4)
                    return Verdict.UNEXPLAINED_INCREASE
                racksBeforeIncrease = knownRacks
                knownTotal = count
                knownCompleted = maxOf(knownCompleted, completed)
                knownRacks = racksRead
                unexplainedCount = -1; unexplainedReads = 0
                return Verdict.PHASE_INCREASE
            }
            unexplainedCount = -1; unexplainedReads = 0
            if (count == pendingCount) pendingReads++
            else { pendingCount = count; pendingReads = 1
                pendingInterleaved = false }
            if (pendingReads < if (pendingInterleaved) 3 else 2)
                return Verdict.PENDING_INCREASE
            racksBeforeIncrease = knownRacks
            knownTotal = count
            knownCompleted = maxOf(knownCompleted, completed)
            knownRacks = racksRead
            pendingCount = -1; pendingReads = 0
            pendingInterleaved = false
            return Verdict.PHASE_INCREASE
        }
    }

    fun assess(
        knownTotal: Int,
        knownCompleted: Int,
        count: Int,
        completed: Int,
        racksKnown: Int,
        racksRead: Int,
        explainedIncrease: Boolean
    ): Verdict {
        if (knownTotal <= 0) return Verdict.ESTABLISH
        if (count < knownTotal) return Verdict.INCOMPLETE_DROP
        if (completed < knownCompleted) return Verdict.COMPLETED_REGRESSION
        if (count == knownTotal) return Verdict.FULL
        // count > knownTotal: rack phase transition reveals bottles.
        // Cap the jump (observed +2/+4) so animation duplicates of
        // many bottles do not become the new total.
        val racksDropped = racksKnown >= 0 && racksRead < racksKnown
        return if ((racksDropped || explainedIncrease) &&
            count - knownTotal <= 6) Verdict.PHASE_INCREASE
        else Verdict.UNEXPLAINED_INCREASE
    }
}

class BoardReader(private val cal: Calibration = Calibration()) {

    /** getPixel returns packed ARGB int. */
    fun read(width: Int, height: Int, getPixel: (Int, Int) -> Int): BoardReading {
        // v0.53: win/home are checked BEFORE No-Moves. Relay
        // 34016: home Level 241 has a huge GREEN Level button;
        // green-left + purple-background-right in the lower band
        // matched the No-Moves Play-On signature, so the agent
        // stopped on the home screen after tapping Continue.
        // Relay 33712: same stop after a sorted board. Specific
        // transition screens win; No-Moves is the fallback popup.
        // v0.52 (Sonam Dec 29: transition between levels without
        // interfering; navigate PAST ads/sales/spin): win rewards
        // popup -> tap ONLY the big green Continue (never the
        // orange Get/ad button below it, never the X).
        winContinueTap(width, height, getPixel)?.let { tap ->
            return BoardReading(ScreenKind.POPUP_WIN, null, emptyList(), emptyList(),
                "win/rewards popup — green Continue at " +
                    "(${"%.2f".format(tap.first)},${"%.2f".format(tap.second)}); " +
                    "never tap Get/ad/X",
                transitionTap = tap)
        }
        if (isHomeScreen(width, height, getPixel)) {
            val tap = levelButtonTap(width, height, getPixel)
            return BoardReading(ScreenKind.HOME, null, emptyList(), emptyList(),
                "home screen (Level button + bottom nav); Level tap " +
                    (tap?.let { "(${"%.2f".format(it.first)},${"%.2f".format(it.second)})" }
                        ?: "not located"),
                transitionTap = tap)
        }
        if (isNoMovesPopup(width, height, getPixel)) {
            return BoardReading(ScreenKind.POPUP_NO_MOVES, null, emptyList(), emptyList(),
                "game_no_moves popup (No Available Moves / Play On) — never tap Play On/coins/ad")
        }
        // v0.52 dismissable interstitial (ad/sale/spin/reward):
        // a red close-X disc on a popup panel. Tap ONLY the X —
        // never SALE/SPIN/Get/purchase/ad-watch content.
        closeXTap(width, height, getPixel)?.let { tap ->
            return BoardReading(ScreenKind.POPUP_DISMISSABLE, null,
                emptyList(), emptyList(),
                "dismissable popup (ad/sale/spin) — close X at " +
                    "(${"%.2f".format(tap.first)},${"%.2f".format(tap.second)}); " +
                    "tap X only, never the offer",
                transitionTap = tap)
        }
        val objects = detectObjects(width, height, getPixel)
        val bottles = objects.filter {
            it.kind == ObjectKind.LIQUID_BOTTLE || it.kind == ObjectKind.EMPTY_BOTTLE ||
                it.kind == ObjectKind.COVERED_BOTTLE
        }
        val obstacles = objects.filter { it !in bottles }
        if (bottles.size < cal.minBottles || bottles.size > cal.maxBottles) {
            return BoardReading(ScreenKind.UNKNOWN_SCREEN, null, bottles, obstacles,
                "bottle count ${bottles.size} outside ${cal.minBottles}..${cal.maxBottles}; objects=${objects.map { it.kind }}")
        }
        val board = Board(bottles.map { it.bottle!! })
        val targets = obstacles.flatMap { it.targetColors }.distinct()
        val sackTargets = bottles.mapNotNull { it.bottle?.unlockColor }.distinct()
        val note = "bottles=${bottles.size} covered=${bottles.count { it.kind == ObjectKind.COVERED_BOTTLE }} " +
            "empty=${bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE }} " +
            "racks=${obstacles.count { it.kind == ObjectKind.RACK }} " +
            "ad=${obstacles.count { it.kind == ObjectKind.AD_BOTTLE }} " +
            "frozen=${bottles.count { it.bottle?.frozen == true }}" +
            (if (targets.isNotEmpty()) " targets=${targets.joinToString(",") { Palette.name(it) }}" else "") +
            if (sackTargets.isNotEmpty()) " sackTargets=${sackTargets.joinToString(",") { Palette.name(it) }}" else ""
        return BoardReading(ScreenKind.BOARD, board, bottles, obstacles, note, targets,
            sackTargets = sackTargets)
    }

    // ---------- v0.52 auto level transition ----------
    // Pure shape/color detection, no hardcoded coordinates:
    // buttons are located as large filled components and the
    // tap point is the component center. Every target is
    // verified by the executor (screen must change after tap).

    private fun colorFrac(w: Int, h: Int, px: (Int, Int) -> Int,
        x0: Float, x1: Float, y0: Float, y1: Float,
        pred: (Int, Int, Int) -> Boolean): Float {
        var n = 0; var t = 0
        var y = (h * y0).toInt()
        while (y < h * y1) {
            var x = (w * x0).toInt()
            while (x < w * x1) {
                val c = px(x, y)
                if (pred((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) n++
                t++; x += 4
            }
            y += 4
        }
        return if (t == 0) 0f else n.toFloat() / t
    }

    private fun isPurplePx(r: Int, g: Int, b: Int) =
        b > 140 && r in 60..190 && g < 110 && b > r
    private fun isGreenBtnPx(r: Int, g: Int, b: Int) =
        g > 150 && r < 170 && b < 120 && g > r + 30
    private fun isRedBtnPx(r: Int, g: Int, b: Int) =
        r > 170 && g < 115 && b < 115
    private fun isOrangeBtnPx(r: Int, g: Int, b: Int) =
        r > 200 && g in 80..190 && b < 100
    private fun isWhitePx(r: Int, g: Int, b: Int) =
        r > 215 && g > 215 && b > 215

    /** Largest filled component of [pred] inside a fractional
     *  region; returns bbox fractions + fill ratio, or null. */
    private fun largestComponent(w: Int, h: Int, px: (Int, Int) -> Int,
        x0: Float, x1: Float, y0: Float, y1: Float,
        pred: (Int, Int, Int) -> Boolean): FloatArray? =
        components(w, h, px, x0, x1, y0, y1, pred).firstOrNull()

    /** All filled components of [pred] in a fractional region,
     *  largest first; each is bbox fractions + fill ratio.
     *  v0.53: close-X must scan every red component — the
     *  agent's own red STOP overlay bar is the largest red
     *  component in the upper-right region on live frames, so
     *  largest-only rejected it and never saw the popup's X
     *  disc below it (relay 33712 Boat Rush popup). */
    private fun components(w: Int, h: Int, px: (Int, Int) -> Int,
        x0: Float, x1: Float, y0: Float, y1: Float,
        pred: (Int, Int, Int) -> Boolean): List<FloatArray> {
        val step = 4
        val gx0 = (w * x0).toInt() / step; val gx1 = (w * x1).toInt() / step
        val gy0 = (h * y0).toInt() / step; val gy1 = (h * y1).toInt() / step
        val gw = gx1 - gx0; val gh = gy1 - gy0
        if (gw <= 0 || gh <= 0) return emptyList()
        val mask = BooleanArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val c = px((gx0 + gx) * step, (gy0 + gy) * step)
            mask[gy * gw + gx] = pred((c shr 16) and 0xFF,
                (c shr 8) and 0xFF, c and 0xFF)
        }
        val seen = BooleanArray(gw * gh)
        val found = ArrayList<Pair<Int, FloatArray>>()
        val stack = ArrayDeque<Int>()
        for (i in mask.indices) {
            if (!mask[i] || seen[i]) continue
            var minX = gw; var maxX = 0; var minY = gh; var maxY = 0; var area = 0
            stack.clear(); stack.add(i); seen[i] = true
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast(); val cx = cur % gw; val cy = cur / gw
                area++
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                for ((dx, dy) in DIRS) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx !in 0 until gw || ny !in 0 until gh) continue
                    val ni = ny * gw + nx
                    if (mask[ni] && !seen[ni]) { seen[ni] = true; stack.add(ni) }
                }
            }
            val bw = (maxX - minX + 1).toFloat(); val bh = (maxY - minY + 1).toFloat()
            found.add(area to floatArrayOf(
                (gx0 + minX) * step / w.toFloat(),
                (gy0 + minY) * step / h.toFloat(),
                (gx0 + maxX + 1) * step / w.toFloat(),
                (gy0 + maxY + 1) * step / h.toFloat(),
                area / (bw * bh)))
        }
        return found.sortedByDescending { it.first }.map { it.second }
    }

    /** Win/rewards popup (Level 238 fixture): purple panel +
     *  huge green Continue button, orange Get/ad below it.
     *  Returns Continue center fractions. The green component
     *  must be button-scale and centered; boards (green liquid
     *  is narrow bottles) and the No-Moves popup (handled
     *  first, green Play-On is lower-left) never match. */
    fun winContinueTap(w: Int, h: Int, px: (Int, Int) -> Int): Pair<Float, Float>? {
        val panel = colorFrac(w, h, px, 0.12f, 0.88f, 0.20f, 0.80f,
            ::isPurplePx)
        if (panel < 0.28f) return null
        val btn = largestComponent(w, h, px, 0.08f, 0.92f, 0.42f, 0.76f,
            ::isGreenBtnPx) ?: return null
        val bw = btn[2] - btn[0]; val bh = btn[3] - btn[1]
        val cx = (btn[0] + btn[2]) / 2; val cy = (btn[1] + btn[3]) / 2
        if (bw < 0.42f || bh !in 0.045f..0.16f || btn[4] < 0.45f) return null
        if (cx !in 0.36f..0.64f) return null
        // White "Continue" lettering inside the button.
        val white = colorFrac(w, h, px, btn[0], btn[2], btn[1], btn[3],
            ::isWhitePx)
        if (white !in 0.015f..0.40f) return null
        // Rewards context: orange Get/ad button below, or the
        // red close X at the panel corner. Either confirms a
        // win popup rather than some other green CTA.
        val orangeBelow = colorFrac(w, h, px, 0.20f, 0.80f,
            btn[3], min(0.85f, btn[3] + 0.16f), ::isOrangeBtnPx)
        if (orangeBelow < 0.08f && closeXTap(w, h, px) == null) return null
        return cx to cy
    }

    /** Red close-X disc (win popup corner / ad / sale / spin
     *  interstitials): near-square red component in the upper
     *  right with white X lettering. Center must sit below
     *  the agent overlay row (STOP button, y~0.05-0.11h) so
     *  the agent can never tap its own STOP. */
    fun closeXTap(w: Int, h: Int, px: (Int, Int) -> Int): Pair<Float, Float>? {
        // Popup context first: purple panel or a dimmed
        // surround — a red disc alone on a live board is not
        // a close X. v0.53: dark threshold 0.25 -> 0.15; the
        // Boat Rush event popup (blue/gold panel, relay 33712)
        // measures panel=0.01 dark=0.20. Boards measure
        // dark>=0.47 already, home screens dark~0.06, so the
        // disc shape/white-X checks remain the board guard.
        val panel = colorFrac(w, h, px, 0.10f, 0.90f, 0.15f, 0.85f,
            ::isPurplePx)
        val dark = colorFrac(w, h, px, 0.02f, 0.98f, 0.05f, 0.95f) { r, g, b ->
            maxOf(r, g, b) < 70 }
        if (panel < 0.15f && dark < 0.15f) return null
        // Scan EVERY red component (v0.53): the overlay STOP
        // bar is larger than the X disc on live frames and
        // must be skipped by shape, not end the search.
        for (disc in components(w, h, px, 0.68f, 1.0f, 0.08f, 0.42f,
                ::isRedBtnPx)) {
            val bwPx = (disc[2] - disc[0]) * w; val bhPx = (disc[3] - disc[1]) * h
            val cx = (disc[0] + disc[2]) / 2; val cy = (disc[1] + disc[3]) / 2
            if (bwPx !in w * 0.055f..w * 0.20f) continue
            if (bhPx !in w * 0.055f..w * 0.20f) continue
            if (bwPx / bhPx !in 0.65f..1.55f || disc[4] < 0.40f) continue
            if (cy < 0.13f || cx < 0.76f) continue
            val white = colorFrac(w, h, px, disc[0], disc[2], disc[1], disc[3],
                ::isWhitePx)
            if (white !in 0.03f..0.45f) continue
            return cx to cy
        }
        return null
    }

    /** Home: purple bottom nav + big Level button above it.
     *  Button is purple, RED on Super Hard levels (Level 239
     *  fixture), or GREEN (Level 241, relay 34016 — green
     *  button + purple surround matched No-Moves Play-On). */
    fun isHomeScreen(w: Int, h: Int, px: (Int, Int) -> Int): Boolean {
        val nav = colorFrac(w, h, px, 0.05f, 0.95f, 0.90f, 0.99f, ::isPurplePx)
        if (nav < 0.45f) return false
        return levelButtonTap(w, h, px) != null
    }

    /** Level-button center fractions: largest purple/red/green
     *  button component above the nav, centered. SALE/SPIN
     *  side icons are small/off-center and never match. Only
     *  called behind the purple-nav gate in isHomeScreen, so
     *  green liquid on a board can never reach this. */
    fun levelButtonTap(w: Int, h: Int, px: (Int, Int) -> Int): Pair<Float, Float>? {
        for (pred in listOf(::isPurplePx, ::isRedBtnPx, ::isGreenBtnPx)) {
            val btn = largestComponent(w, h, px, 0.12f, 0.88f, 0.66f, 0.90f,
                pred) ?: continue
            val bw = btn[2] - btn[0]; val bh = btn[3] - btn[1]
            val cx = (btn[0] + btn[2]) / 2; val cy = (btn[1] + btn[3]) / 2
            if (bw >= 0.38f && bh in 0.05f..0.20f && btn[4] >= 0.40f &&
                cx in 0.36f..0.64f) return cx to cy
        }
        return null
    }

    /** "No Available Moves" popup (v0.7, live Level 174): two huge
     *  Play On buttons fill the lower screen — bright green left
     *  (900 coins), magenta right (ad). Measured on fixture: green
     *  22% of lower-left, magenta 21% of lower-right; normal boards
     *  ~0%/1% (small boosters only). Both must be present. The agent
     *  stops on this screen and NEVER taps Play On/coins/ad. */
    fun isNoMovesPopup(w: Int, h: Int, px: (Int, Int) -> Int): Boolean {
        fun frac(x0: Float, x1: Float, pred: (Int, Int, Int) -> Boolean): Float {
            var n = 0; var t = 0
            var y = (h * 0.72f).toInt()
            while (y < h * 0.93f) {
                var x = (w * x0).toInt()
                while (x < w * x1) {
                    val c = px(x, y)
                    if (pred((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) n++
                    t++; x += 4
                }
                y += 4
            }
            return if (t == 0) 0f else n.toFloat() / t
        }
        val greenLeft = frac(0f, 0.5f) { r, g, b -> g > 150 && r < 170 && b < 120 && g > r + 30 }
        val magentaRight = frac(0.5f, 1f) { r, g, b -> r > 150 && b > 120 && g < 130 }
        // v0.17 stricter: real popup measures 22%/21%; boards with
        // wooden cabinets, clay bottles and the overlay's green
        // RESTART / red STOP buttons measure <=4% magenta and ~0%
        // green in this lower band. Both huge Play On buttons must
        // be present at popup scale — cabinet wood/overlay colors
        // alone never classify as the popup.
        return greenLeft > 0.12f && magentaRight > 0.12f
    }


    // Bottom buttons (undo/reshuffle/+bottle) are NEVER
    // detected for tapping: v0.43 Sonam revoked extreme
    // rescue entirely; dead boards stop for human choice.

    // ---------- object detection ----------

    private data class Comp(val left: Int, val top: Int, val right: Int, val bottom: Int, val area: Int)

    /** Adaptive background reference: median of board-area edge columns.
     *  Live rendering may shift the navy; v1 hardcoded (8,12,55). */
    private fun backgroundColor(w: Int, h: Int, px: (Int, Int) -> Int): IntArray {
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        var y = (h * cal.areaTopFrac).toInt()
        while (y < h * cal.areaBottomFrac) {
            for (x in listOf(2, 6, w - 7, w - 3)) {
                val c = px(x.coerceIn(0, w - 1), y)
                rs.add((c shr 16) and 0xFF); gs.add((c shr 8) and 0xFF); bs.add(c and 0xFF)
            }
            y += 16
        }
        if (rs.isEmpty()) return intArrayOf(8, 12, 55)
        rs.sort(); gs.sort(); bs.sort()
        val bg = intArrayOf(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
        // Sanity: background must be dark; else fall back to fixture navy.
        return if (maxOf(bg[0], bg[1], bg[2]) < 175 && bg[2] >= bg[0] && bg[2] >= bg[1]) bg else intArrayOf(8, 12, 55)
    }

    private fun detectObjects(w: Int, h: Int, px: (Int, Int) -> Int): List<DetectedObject> {
        val bg = backgroundColor(w, h, px)
        val step = 3
        val gw = w / step; val gh = h / step
        val mask = BooleanArray(gw * gh)
        val areaTop = (h * cal.areaTopFrac).toInt()
        val areaBottom = (h * cal.areaBottomFrac).toInt()
        for (gy in 0 until gh) {
            val y = gy * step
            if (y < areaTop || y > areaBottom) continue
            for (gx in 0 until gw) {
                mask[gy * gw + gx] = isForeground(px(gx * step, y), bg)
            }
        }
        val seen = BooleanArray(gw * gh)
        val comps = ArrayList<Comp>()
        val stack = ArrayDeque<Int>()
        for (i in mask.indices) {
            if (!mask[i] || seen[i]) continue
            var minX = gw; var maxX = 0; var minY = gh; var maxY = 0; var area = 0
            stack.clear(); stack.add(i); seen[i] = true
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                val cx = cur % gw; val cy = cur / gw
                area++
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                for ((dx, dy) in DIRS) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val ni = ny * gw + nx
                    if (mask[ni] && !seen[ni]) { seen[ni] = true; stack.add(ni) }
                }
            }
            val comp = Comp(minX * step, minY * step, (maxX + 1) * step, (maxY + 1) * step, area)
            val cw = comp.right - comp.left; val ch = comp.bottom - comp.top
            // v0.14: tall clay bottles are ~2.3x normal height and
            // merge with neighbours (stone bases/glow bridges) into
            // one wide+tall component (Level 176: both tall bottles
            // + bottom orange bottle = one 399x837 comp, excluded by
            // the old 0.28h height cap, agent read 6 of 8 bottles and
            // stuck with no legal move). Keep oversized comps for
            // splitting below; booster panel is wider still.
            // v0.26 Level 185: super-tall clay sinks span all three
            // rows (~1119px = 0.55h at 944x2047) and were excluded
            // by the 0.46h cap — reader saw 12 bottles, no sinks,
            // no empty, planner stuck twice (relay 6888-6915).
            // Board area is 0.25h..0.85h, so 0.62h still excludes
            // header/booster merges while admitting row-spanning
            // sinks; classify() tall path handles capacity/clay.
            // v0.49 Level 232 (relay 29333-29378): a FIVE-bottle
            // ice row merges into one ~0.75w component, wider
            // than the old 0.48w cap, so the whole frozen row was
            // discarded before the ice-cluster split below ever
            // saw it (read bottles=6 frozen=0, planner stopped
            // proven-dead on a board whose thaw line was in the
            // missing row). L200's cluster was 3 bottles/0.42w
            // and passed. Admit wide comps up to 0.85w for
            // splitting/classify: non-ice wide comps classify
            // RACK/OTHER (never tappable), and the booster panel
            // sits below areaBottom, so nothing tappable is
            // admitted by width alone.
            if (cw in (w * 0.05).toInt()..(w * 0.85).toInt() &&
                ch in (h * 0.05).toInt()..(h * 0.62).toInt() &&
                area > 200
            ) comps.add(comp)
        }
        if (comps.isEmpty()) return emptyList()

        // Reference NORMAL bottle size: narrow comps of normal height
        // (racks are wide, tall clay bottles are >1.45x normal height;
        // neither may skew the reference).
        val normalish = comps.filter {
            (it.right - it.left) < w * 0.17 &&
                (it.bottom - it.top) in (h * 0.11).toInt()..(h * 0.25).toInt() }
        val tall = comps.filter { (it.bottom - it.top) > h * 0.11 }
        val medianH = normalish.map { it.bottom - it.top }.sorted()
            .let { if (it.isEmpty()) tall.map { c -> c.bottom - c.top }.sorted()
                .let { t -> if (t.isEmpty()) (h * 0.16).toInt() else t[t.size / 2] }
                else it[it.size / 2] }
        val narrowW = normalish.map { it.right - it.left }.sorted()
            .let { if (it.isEmpty()) (w * 0.12).toInt() else it[it.size / 4] }

        // Split merged oversized components (v0.14 tall clay bottles
        // touching neighbours) into bottle-width vertical slices at
        // foreground column minima near equal divisions, recomputing
        // each slice's bbox from the mask. Racks (normal height,
        // wide) are NOT split.
        val splitComps = ArrayList<Comp>()
        for (c in comps) {
            val cw = c.right - c.left; val ch = c.bottom - c.top
            // Ice cluster (v0.34, L200): the connected cyan ice
            // strip merges a whole row of normal-height bottles
            // into one wide component (measured 399x360 = 3
            // bottles, classified RACK pre-v0.34, bottom row lost).
            // Split wide NORMAL-height comps only with positive
            // ice evidence in the bottom band — racks/cabinets
            // have no bright-cyan base and are never split.
            val iceCluster = cw > narrowW * 1.7 &&
                ch <= medianH * 1.45 &&
                IceDetector.stats(c.left, c.top, c.right, c.bottom, px)
                    .let { it.overallFrac >= IceDetector.OVERALL_THRESHOLD }
            if ((ch > medianH * 1.45 || iceCluster) && cw > narrowW * 1.7) {
                val n = max(2, Math.round(cw.toDouble() / (narrowW * 1.18)).toInt())
                    .coerceAtMost(6)
                val bounds = ArrayList<Int>(); bounds.add(c.left)
                for (k in 1 until n) {
                    val target = c.left + cw * k / n
                    var bestX = target; var bestCount = Int.MAX_VALUE
                    var x = target - narrowW / 3
                    while (x <= target + narrowW / 3) {
                        var cnt = 0
                        var y = c.top
                        while (y < c.bottom) {
                            val gx = x / step; val gy = y / step
                            if (gx in 0 until gw && gy in 0 until gh &&
                                mask[gy * gw + gx]) cnt++
                            y += step * 2
                        }
                        if (cnt < bestCount) { bestCount = cnt; bestX = x }
                        x += step
                    }
                    bounds.add(bestX)
                }
                bounds.add(c.right)
                for (k in 0 until n) {
                    var minX = Int.MAX_VALUE; var maxX = 0
                    var minY = Int.MAX_VALUE; var maxY = 0; var area = 0
                    var gy = c.top / step
                    while (gy * step < c.bottom && gy < gh) {
                        var gx = bounds[k] / step
                        while (gx * step < bounds[k + 1] && gx < gw) {
                            if (mask[gy * gw + gx]) {
                                area++
                                if (gx * step < minX) minX = gx * step
                                if ((gx + 1) * step > maxX) maxX = (gx + 1) * step
                                if (gy * step < minY) minY = gy * step
                                if ((gy + 1) * step > maxY) maxY = (gy + 1) * step
                            }
                            gx++
                        }
                        gy++
                    }
                    if (area > 200 && maxX > minX && maxY > minY)
                        splitComps.add(Comp(minX, minY, maxX, maxY, area))
                }
            } else splitComps.add(c)
        }
        comps.clear(); comps.addAll(splitComps)

        var objects = comps.map { classify(it, w, h, px, medianH, narrowW, bg) }
        // Ad-count sanity (v0.12): the game shows ONE small ad/reward
        // bottle. More than one ad candidate means real bottles were
        // clipped/short (3-row board bottom row) or mis-shaped: keep
        // the best-evidence ad (play icon, shortest, rightmost) and
        // reclassify the tallest remaining candidates as liquid
        // bottles. One misclassification must not delete a whole row
        // from the solver model again.
        while (objects.count { it.kind == ObjectKind.AD_BOTTLE } > 1) {
            val ads = objects.indices.filter { objects[it].kind == ObjectKind.AD_BOTTLE }
            val keeper = ads.maxWithOrNull(compareBy<Int>(
                { objects[it].adEvidence }, { -objects[it].height },
                { objects[it].centerX }))!!
            val tallest = ads.filter { it != keeper }
                .maxByOrNull { objects[it].height }!!
            val reclassified = classify(comps[tallest], w, h, px, medianH,
                narrowW, bg, forceLiquid = true)
            objects = objects.mapIndexed { i, o -> if (i == tallest) reclassified else o }
        }
        objects = objects
            .filter { it.kind != ObjectKind.OTHER || it.height > medianH * 0.5 }

        resolveColors(objects)
        objects = validateInvariants(objects, narrowW)
        return BoardMatching.orderRowMajor(objects, medianH)
    }

    /** Adaptive per-frame clustering: group all non-gray layer samples by
     *  color similarity, match each cluster centroid to the palette once.
     *  A color rendered brighter in one bottle still lands in one cluster,
     *  and the centroid match is far more stable than per-layer matching. */
    private fun resolveColors(objects: List<DetectedObject>) {
        val samples = objects.flatMap { it.samples }.filter { !it.gray }
        if (samples.isEmpty()) return
        val clusters = ArrayList<MutableList<LayerSample>>()
        for (s in samples) {
            var best: MutableList<LayerSample>? = null; var bestScore = Double.MAX_VALUE
            for (cl in clusters) {
                val cr = cl.map { it.r }.average().toInt()
                val cg = cl.map { it.g }.average().toInt()
                val cb = cl.map { it.b }.average().toInt()
                var score = Palette.colorScore(s.r, s.g, s.b, cr, cg, cb)
                // Hue guard: saturated samples >14deg apart never
                // merge (bright red hue~1 vs orange hue~23 merged
                // under mergeScore 55 live, relay 2928).
                val hs = Palette.hsv(s.r, s.g, s.b); val hc = Palette.hsv(cr, cg, cb)
                if (hs.second > 0.45 && hc.second > 0.45 &&
                    ((hs.first <= 8.0 && hc.first in 15.0..35.0) ||
                        (hc.first <= 8.0 && hs.first in 15.0..35.0)))
                    score += 200.0
                if (score < bestScore) { bestScore = score; best = cl }
            }
            if (best != null && bestScore <= cal.clusterMergeScore) best.add(s)
            else clusters.add(mutableListOf(s))
        }
        for (cl in clusters) {
            val rs = cl.map { it.r }.sorted(); val gs = cl.map { it.g }.sorted(); val bs = cl.map { it.b }.sorted()
            val m = Palette.match(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2], cal.paletteMaxScore)
            ColorRegistry.mergeScore = cal.clusterMergeScore
            val stableId = ColorRegistry.assign(
                rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2], m.id, m.score)
            for (s in cl) {
                s.colorId = stableId
                s.matchScore = Palette.colorScore(s.r, s.g, s.b,
                    rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
            }
        }
        // Rebuild bottle layers from resolved samples (objects are data
        // classes; executor/tests read bottle.layers, so mutate via copy
        // replacement is impossible here — instead samples were attached
        // before bottle construction in classify via placeholder, see below).
        for (o in objects) {
            val b = o.bottle ?: continue
            if (o.samples.isEmpty()) continue
            val layers = LayerSanitizer.sanitize(
                o.samples.map { if (it.gray) UNKNOWN else it.colorId },
                sinkOnly = b.sinkOnly)
            // Bottle is immutable; DetectedObject holds it by val. We stored
            // a MutableBottleLayers-backed copy trick: layers list instance
            // is shared and filled in classify. Update it in place.
            @Suppress("UNCHECKED_CAST")
            (b.layers as? MutableList<Int>)?.let { ml ->
                ml.clear(); ml.addAll(layers)
            }
        }
    }

    /** Rack medallion target colors: each medallion is a colored ring
     *  around a cream disc. Find cream components inside the rack, then
     *  vote palette colors on an annulus around each disc centroid.
     *  Best-effort: unreadable racks return empty and planning proceeds
     *  without targets. Racks themselves are never tapped. */
    private fun readRackTargets(c: Comp, px: (Int, Int) -> Int): List<Int> {
        val step = 3
        val gw = (c.right - c.left) / step; val gh = (c.bottom - c.top) / step
        if (gw <= 0 || gh <= 0) return emptyList()
        val cream = BooleanArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val col = px(c.left + gx * step, c.top + gy * step)
            val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
            cream[gy * gw + gx] = r > 200 && g > 185 && b > 150 &&
                saturation(r, g, b) < 0.35f
        }
        val seen = BooleanArray(gw * gh)
        val targets = ArrayList<Int>()
        val stack = ArrayDeque<Int>()
        for (i in cream.indices) {
            if (!cream[i] || seen[i]) continue
            var area = 0; var sumX = 0.0; var sumY = 0.0
            var minX = gw; var maxX = 0; var minY = gh; var maxY = 0
            stack.clear(); stack.add(i); seen[i] = true
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                val cx = cur % gw; val cy = cur / gw
                area++; sumX += cx; sumY += cy
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                for ((dx, dy) in DIRS) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val ni = ny * gw + nx
                    if (cream[ni] && !seen[ni]) { seen[ni] = true; stack.add(ni) }
                }
            }
            val discW = (maxX - minX + 1) * step; val discH = (maxY - minY + 1) * step
            // Medallion cream disc: roughly round, tens of px across.
            if (area < 60 || discW < 35 || discH < 35) continue
            if (discW > (c.right - c.left) * 0.55 || discH > (c.bottom - c.top) * 0.45) continue
            val centerX = c.left + (sumX / area) * step
            val centerY = c.top + (sumY / area) * step
            val discR = max(discW, discH) / 2.0
            val votes = HashMap<Int, Int>()
            for (ring in listOf(1.25, 1.45, 1.65)) {
                val radius = discR * ring
                for (deg in 0 until 360 step 6) {
                    val rad = Math.toRadians(deg.toDouble())
                    val x = (centerX + radius * Math.cos(rad)).toInt()
                    val y = (centerY + radius * Math.sin(rad)).toInt()
                    if (x !in c.left until c.right || y !in c.top until c.bottom) continue
                    val col = px(x, y)
                    val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
                    if (saturation(r, g, b) < 0.35f) continue
                    val m = Palette.match(r, g, b, 70.0)
                    if (m.id < 100 && m.score <= 70.0)
                        votes[m.id] = (votes[m.id] ?: 0) + 1
                }
            }
            val best = votes.maxByOrNull { it.value }
            if (best != null && best.value >= 18) targets.add(best.key)
        }
        if (targets.isEmpty()) {
            // Padlocked wooden cabinet (v0.16, Level 177): no cream
            // medallion; a colored padlock (purple/pink) hangs center.
            // Vote by hue over the cabinet interior: purple padlock
            // hue ~255-295, pink ~300-345; wood/gold are hue <60.
            var purpleVotes = 0; var pinkVotes = 0; var yellowVotes = 0; var blueVotes = 0
            var yy = c.top + (c.bottom - c.top) / 4
            while (yy < c.bottom - (c.bottom - c.top) / 8) {
                var xx = c.left + (c.right - c.left) / 5
                while (xx < c.right - (c.right - c.left) / 5) {
                    val col = px(xx, yy)
                    val r = (col shr 16) and 0xFF
                    val g = (col shr 8) and 0xFF
                    val b = col and 0xFF
                    val (hue, sat, _) = Palette.hsv(r, g, b)
                    if (sat > 0.35 && maxOf(r, g, b) > 80) {
                        if (hue in 250.0..298.0 && b > r) purpleVotes++
                        else if (hue in 300.0..348.0 && r > g + 30) pinkVotes++
                        else if (hue in 32.0..62.0 && r > 170 && g > 120 && b < 110)
                            yellowVotes++
                        // Blue padlock (v0.19, Level 179 fresh):
                        // light-blue lock rgb~32,160,224 hue~200;
                        // wood has no blue-dominant pixels.
                        else if (hue in 185.0..232.0 && b > g && g > r)
                            blueVotes++
                    }
                    xx += 3
                }
                yy += 3
            }
            val padlockVotes = listOf(
                Palette.PURPLE to purpleVotes, Palette.PINK to pinkVotes,
                Palette.YELLOW to yellowVotes, 4 to blueVotes).sortedByDescending { it.second }
            if (padlockVotes[0].second > 80 &&
                padlockVotes[0].second > padlockVotes[1].second * 1.4)
                targets.add(padlockVotes[0].first)
        }
        return targets.distinct()
    }

    /** Positive bottle silhouette (v0.27 universal obstacle fix).
     *  Freak-out pattern: cabinet read as orange/pink bottle (L184),
     *  super-tall sinks excluded (L185), rack frames/medallions +
     *  cabinets read as bottles/empties/completions (L186). Special
     *  cases per obstacle type don't scale; instead a component is
     *  a bottle ONLY with positive silhouette evidence: a narrow
     *  centered neck/cap run in the top rows (measured fixtures:
     *  bottle/sack/sink/ad neck run <=0.57 of bbox width; cabinet
     *  and rack frames are full-width rectangles >=0.84 from the
     *  very top row). A cream tag adds a second run at the right —
     *  the centered neck run still counts. Anything without a
     *  neck is an OBSTACLE by default: never tappable, never
     *  source/destination, targets extracted from medallion /
     *  padlock / sack icon where present. Fail-safe direction:
     *  an unknown component is furniture until proven bottle. */
    private data class Silhouette(val neckEvidence: Double, val neckRunFrac: Double)

    private fun silhouette(c: Comp, px: (Int, Int) -> Int, bg: IntArray,
                           medianH: Int): Silhouette {
        val cw = c.right - c.left
        val neckZone = min(c.bottom - c.top, medianH)
        var rows = 0; var neckRows = 0; var runFracSum = 0.0
        for (frac in listOf(0.01, 0.03, 0.05, 0.08, 0.11)) {
            val y = c.top + (neckZone * frac).toInt()
            if (y >= c.bottom) continue
            // Foreground runs in this row (gap >6px breaks a run).
            val runs = ArrayList<Pair<Int, Int>>()
            var runStart = -1; var lastFg = -1
            var x = c.left
            while (x < c.right) {
                if (isForeground(px(x, y), bg)) {
                    if (runStart < 0) runStart = x
                    else if (x - lastFg > 6) { runs.add(runStart to lastFg); runStart = x }
                    lastFg = x
                }
                x += 2
            }
            if (runStart >= 0) runs.add(runStart to lastFg)
            rows++
            val neck = runs.firstOrNull { (l, r) ->
                val runW = (r - l).toDouble() / cw
                val center = ((l + r) / 2.0 - c.left) / cw
                runW in 0.08..0.64 && center in 0.30..0.70
            }
            if (neck != null) {
                neckRows++
                runFracSum += (neck.second - neck.first).toDouble() / cw
            }
        }
        return Silhouette(
            if (rows == 0) 0.0 else neckRows.toDouble() / rows,
            if (neckRows == 0) 1.0 else runFracSum / neckRows)
    }

    /** Invariant guards (v0.27): after color resolution, a read
     *  that violates game invariants means some "bottle" is really
     *  furniture. Normal color total <=8 (two completions; usually
     *  4), sink color total <= sink capacity, empties <=4, bottle
     *  width within grid cluster. On violation, reclassify the
     *  weakest-silhouette suspect contributor as an obstacle and
     *  re-check — never plan on fake bottles. */
    private fun validateInvariants(objects: List<DetectedObject>,
                                   narrowW: Int): List<DetectedObject> {
        var objs = objects
        repeat(8) {
            val bottles = objs.filter {
                it.kind == ObjectKind.LIQUID_BOTTLE ||
                    it.kind == ObjectKind.EMPTY_BOTTLE }
            val sinkCap = HashMap<Int, Int>()
            for (o in bottles) {
                val b = o.bottle ?: continue
                if (b.sinkOnly) b.layers.firstOrNull { it != UNKNOWN }
                    ?.let { sinkCap[it] = max(sinkCap[it] ?: 0, b.capacity) }
            }
            val counts = HashMap<Int, Int>()
            for (o in bottles) o.bottle?.layers?.forEach {
                if (it != UNKNOWN) counts[it] = (counts[it] ?: 0) + 1 }
            // Sink capacity read jitter (v0.27, L185 relay 7299 +
            // L186): cap read 15 vs visible total 16. Allow +4
            // jitter before calling a sink color excess; planning
            // reconciles the exact capacity (planningBoard).
            val excess = counts.entries.firstOrNull { (color, n) ->
                n > (sinkCap[color]?.plus(4) ?: 8) }
            val empties = bottles.filter { it.kind == ObjectKind.EMPTY_BOTTLE }
            val wide = bottles.firstOrNull {
                it.width > narrowW * 1.6 && it.bottle?.sinkOnly != true }
            val suspect: DetectedObject? = when {
                excess != null -> bottles
                    .filter { excess.key in (it.bottle?.layers ?: emptyList()) &&
                        it.bottle?.sinkOnly != true }
                    .minByOrNull { it.bottleEvidence }
                empties.size > 4 -> empties.minByOrNull { it.bottleEvidence }
                wide != null -> wide
                else -> null
            } ?: return objs
            objs = objs.map { o ->
                if (o === suspect) o.copy(
                    kind = ObjectKind.OTHER, bottle = null,
                    note = "invariant-guard obstacle (was ${o.kind}, " +
                        "excess=${excess?.let { Palette.name(it.key) + "x" + it.value }} " +
                        "empties=${empties.size} wide=${wide != null} " +
                        "evidence=${"%.2f".format(o.bottleEvidence)}): never tap")
                else o
            }
        }
        return objs
    }

    private fun classify(c: Comp, w: Int, h: Int, px: (Int, Int) -> Int,
                         medianH: Int, narrowW: Int, bg: IntArray,
                         forceLiquid: Boolean = false): DetectedObject {
        val cw = c.right - c.left; val ch = c.bottom - c.top
        // Rack: much wider than a bottle.
        if (cw > narrowW * 1.7 && cw > w * 0.17) {
            val targets = readRackTargets(c, px)
            return DetectedObject(ObjectKind.RACK, c.left, c.top, c.right, c.bottom,
                note = "rack/medallions targets=${targets.joinToString(",") { Palette.name(it) }}: never tap",
                targetColors = targets)
        }
        // Universal positive-ID gate (v0.27): no neck silhouette =
        // obstacle (cabinet/rack frame/unknown furniture), whatever
        // its colors look like. Targets still extracted so unlock
        // sequencing knows what the obstacle wants.
        val sil = silhouette(c, px, bg, medianH)
        // Ad/reward mini bottle (v0.12 positive evidence): much
        // shorter than a real bottle AND squat (aspect ~1.4 vs real
        // ~2.9) with a magenta video-play icon on a dark body,
        // usually alone at bottom-right. Height alone is NOT enough:
        // a clipped bottom row of a 3-row board reads ~0.61x median
        // height at full bottle width/aspect ~1.9 with liquid layers
        // and no play icon — those are real bottles (Level 175:
        // entire bottom row was excluded as "ad=3", planner dead-
        // ended in a 10-bottle model missing red/purple sources).
        if (!forceLiquid && ch < medianH * 0.62) {
            var play = 0; var darkPx = 0; var sampled = 0
            var yy = c.top + ch / 5
            while (yy < c.bottom - ch / 10) {
                var xx = c.left + cw / 5
                while (xx < c.right - cw / 5) {
                    val col = px(xx, yy)
                    val r = (col shr 16) and 0xFF
                    val g = (col shr 8) and 0xFF
                    val b = col and 0xFF
                    sampled++
                    // Magenta play disc: vivid pink/purple, low green.
                    if (r > 140 && b > 110 && g < 130 && r > g + 50) play++
                    if (maxOf(r, g, b) < 80) darkPx++
                    xx += 3
                }
                yy += 3
            }
            val playFrac = if (sampled == 0) 0.0 else play.toDouble() / sampled
            val darkFracAd = if (sampled == 0) 0.0 else darkPx.toDouble() / sampled
            val aspect = ch.toDouble() / maxOf(1, cw)
            val shortness = 1.0 - ch.toDouble() / maxOf(1, medianH)
            val evidence = (playFrac * 4.0).coerceAtMost(0.55) +
                shortness.coerceIn(0.0, 0.6) * 0.45 +
                if (aspect < 1.65) 0.18 else 0.0 +
                if (darkFracAd > 0.35) 0.10 else 0.0
            val isAd = playFrac > 0.025 || (aspect < 1.65 && ch < medianH * 0.52)
            if (isAd) {
                return DetectedObject(ObjectKind.AD_BOTTLE, c.left, c.top, c.right, c.bottom,
                    note = "small ad/reward bottle: NEVER tap " +
                        "[adEvidence=${"%.2f".format(evidence)} play=${"%.3f".format(playFrac)} " +
                        "aspect=${"%.2f".format(aspect)} h=$ch medianH=$medianH]",
                    adEvidence = evidence, bottleEvidence = sil.neckEvidence)
            }
            // Short but bottle-shaped with no play icon: fall through
            // to liquid classification (clipped real bottle).
        }
        if (cw > narrowW * 1.7) {
            return DetectedObject(ObjectKind.OTHER, c.left, c.top, c.right, c.bottom, note = "wide object")
        }
        // Ice base (v0.34, L200): bright cyan strip in the
        // bottom band, edge-to-edge. Computed before interior
        // stats so ice pixels are not counted as liquid (cyan
        // is saturated and palette-matches light-blue).
        val iceStats = IceDetector.stats(c.left, c.top, c.right, c.bottom, px)
        val frozen = iceStats.frozen
        val iceNote = if (frozen)
            " FROZEN iceFrac=${"%.2f".format(iceStats.overallFrac)}" +
            " bright=${"%.2f".format(iceStats.brightFrac)}" +
            " edge=${"%.2f".format(iceStats.edgeFrac)}" else ""
        // Interior statistics, incl. purple fraction in the BOTTOM third.
        // v0.3: a liquid bottle with purple top layers + a yellow layer
        // (reload board bottle[1]: pink/yellow/purple/purple) passed the
        // old purpleFrac>0.38 + gold test and was misread as a covered
        // sack (covered=3). Sack fabric is purple full-height, incl. the
        // bottom third (~1.0); that bottle's bottom third is pink/yellow
        // (~0.0). Bottom-third purple is the discriminator.
        var purple = 0; var gold = 0; var liquid = 0; var total = 0
        var bottomPurple = 0; var bottomTotal = 0
        // v0.10 sack-evidence stats by vertical third: BRIGHT purple
        // fabric (sack cloth / purple liquid, max>=85), gold position
        // (medallion = middle third; yellow liquid layer = a full band,
        // often bottom), and near-black fraction (hidden "?" layers).
        val thirdTotal = IntArray(3); val thirdBrightPurple = IntArray(3)
        val thirdGold = IntArray(3); val thirdDark = IntArray(3)
        var brightPurple = 0; var dark = 0; var palePink = 0; var wood = 0
        var cabinetOrange = 0; var padlockPink = 0
        var y = c.top + ch / 8
        while (y < c.bottom - ch / 20) {
            val third = when {
                y < c.top + ch / 3 -> 0
                y < c.top + ch * 2 / 3 -> 1
                else -> 2
            }
            var x = c.left + cw * 28 / 100
            while (x < c.right - cw * 28 / 100) {
                val col = px(x, y)
                val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
                total++; thirdTotal[third]++
                val (hue, sat, _) = Palette.hsv(r, g, b)
                val isPurple = hue in 245.0..305.0 && sat > 0.30 && b > r && b > g
                if (isPurple) purple++
                if (isPurple && maxOf(r, g, b) >= 85) {
                    brightPurple++; thirdBrightPurple[third]++
                }
                if (maxOf(r, g, b) < 60) { dark++; thirdDark[third]++ }
                if (y >= c.top + ch * 2 / 3) {
                    bottomTotal++
                    if (isPurple) bottomPurple++
                }
                if (hue in 32.0..58.0 && sat > 0.50 && r > 115) {
                    gold++; thirdGold[third]++ // yellow/gold tag or medallion
                }
                // Pale-pink sack fabric (v0.18, Level 179): rgb
                // ~245,200,205, low saturation, r>=b>g. Pink LIQUID
                // is saturated (254,112,216) and never matches.
                if (r > 205 && g > 160 && b > 165 && r >= b && b >= g - 12 &&
                    sat < 0.28) palePink++
                // Cabinet wood: strict tan (v0.20) — old test also
                // matched orange/yellow liquid (blue ~0).
                if (Palette.isWoodTan(r, g, b)) wood++
                // Saturated-orange cabinet doors (v0.25, Level 184
                // relay 6590): wood rgb ~(214,92,5), blue ~0, so
                // strict tan test (b>=40) misses; doors + pink
                // padlock read as [orange,pink,orange,orange]
                // bottle. Per-pixel this overlaps orange liquid;
                // only used with padlock-pink + oversize geometry.
                if (r in 175..245 && g in 60..130 && b < 40 &&
                    hue in 16.0..36.0 && sat > 0.65) cabinetOrange++
                if (r > 200 && g in 70..170 && b > 170 &&
                    hue in 295.0..345.0) padlockPink++
                // Liquid-ish pixel (v0.12 speed): saturated + far from
                // background. The old per-pixel Palette.match over
                // every interior sample was a major read cost and
                // only fed this empty-vs-liquid fraction; exact color
                // identity still comes from layer sampling/clustering.
                if (!Palette.isWoodTan(r, g, b) &&
                    // Ice pixels in the bottom band are not liquid
                    // (v0.34; only when frozen, so a real light-blue
                    // bottom layer in a normal bottle still counts).
                    !(frozen && y >= c.bottom - ch * 22 / 100 &&
                        IceDetector.isIcePixel(r, g, b)) &&
                    sat > 0.30 && maxOf(r, g, b) > 55 &&
                    Palette.dist(r, g, b, bg[0], bg[1], bg[2]) > 55) liquid++
                x += 4
            }
            y += 4
        }
        // Cream tag at upper-right of neck (tagged bottle). v0.3: pink top
        // layers produced cream=38-40 false positives at threshold 25;
        // a real tag reads ~70 (step-3 samples). Tag COLOR is read from
        // the saturated icon pixels inside the cream tag's bbox (red on
        // the reload board, purple on the first fixture) — v0.2 hardcoded
        // purple whenever any purple was near the neck.
        var creamTag = 0
        var creamMinX = Int.MAX_VALUE; var creamMaxX = 0
        var creamMinY = Int.MAX_VALUE; var creamMaxY = 0
        var creamSumX = 0L; var creamSumY = 0L
        var ty = c.top
        while (ty < c.top + ch / 4) {
            var tx = c.left + cw * 3 / 5
            while (tx < c.right) {
                val col = px(tx, ty)
                val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
                if (r > 195 && g > 170 && b > 130) {
                    creamTag++
                    creamSumX += tx; creamSumY += ty
                    if (tx < creamMinX) creamMinX = tx; if (tx > creamMaxX) creamMaxX = tx
                    if (ty < creamMinY) creamMinY = ty; if (ty > creamMaxY) creamMaxY = ty
                }
                tx += 3
            }
            ty += 3
        }
        val purpleFrac = if (total == 0) 0f else purple.toFloat() / total
        val bottomPurpleFrac =
            if (bottomTotal == 0) 0f else bottomPurple.toFloat() / bottomTotal
        val liquidFrac = if (total == 0) 0f else liquid.toFloat() / total

        val palePinkFrac = if (total == 0) 0f else palePink.toFloat() / total
        val woodFrac = if (total == 0) 0f else wood.toFloat() / total
        // Narrow padlocked cabinet (v0.18, Level 179): one cabinet
        // is bottle-width, so the wide-rack test missed it and it
        // entered the model as a bottle (11 bottles, racks=1).
        // Wood planks full-height + padlock vote = rack, never tap.
        // v0.20: height condition dropped — a cabinet REMNANT
        // after unlock is normal bottle height (relay 3191
        // bottle[8] wood read as brown/tag/key, pour no-effect).
        // Strict wood pixels never occur in liquid, so >0.18
        // wood interior is cabinet at any height.
        val cabinetOrangeFrac =
            if (total == 0) 0f else cabinetOrange.toFloat() / total
        val padlockPinkFrac =
            if (total == 0) 0f else padlockPink.toFloat() / total
        // v0.25: Level 184 cabinet sat exactly at wood=0.10 in
        // Sonam's screenshot and below it live (racks=0, cabinet
        // planned as source). Strict tan never occurs in liquid,
        // so 0.07 is safe (0.05 broke desaturated-orange fixture). Saturated-orange doors need the full
        // pattern: orange-dominant interior + pink padlock +
        // oversize vs median bottle (cabinet 129x393 vs bottle
        // 117x357) — a real orange/pink bottle is median-sized.
        val saturatedCabinet = cabinetOrangeFrac > 0.28f &&
            padlockPinkFrac in 0.03f..0.32f &&
            ch > medianH * 1.05 && cw > narrowW * 1.04
        if (!forceLiquid && (woodFrac > 0.10f || saturatedCabinet)) {
            val targets = readRackTargets(c, px)
            return DetectedObject(ObjectKind.RACK, c.left, c.top, c.right, c.bottom,
                note = "cabinet/wood remnant wood=${"%.2f".format(woodFrac)} " +
                    "cabOrange=${"%.2f".format(cabinetOrangeFrac)} " +
                    "padPink=${"%.2f".format(padlockPinkFrac)} " +
                    "targets=${targets.joinToString(",") { Palette.name(it) }}: never tap",
                targetColors = targets)
        }
        // Pale-pink covered sack (v0.18, Level 179): fabric sack
        // with a colored bottle icon center; liquid peeks at the
        // base. Old purple-fabric sack test missed it entirely
        // (covered=0), so the planner poured FROM the sack base
        // peek in a red cycle. Icon color = unlock target.
        if (!forceLiquid && palePinkFrac > 0.40f) {
            val iconVotes = HashMap<Int, Double>()
            var iy = c.top + ch * 34 / 100
            while (iy < c.top + ch * 66 / 100) {
                var ix = c.left + cw * 30 / 100
                while (ix < c.right - cw * 30 / 100) {
                    val col = px(ix, iy)
                    val r = (col shr 16) and 0xFF
                    val g = (col shr 8) and 0xFF
                    val b = col and 0xFF
                    val satI = saturation(r, g, b)
                    if (satI > 0.30f && maxOf(r, g, b) > 60) {
                        val m = Palette.match(r, g, b, 80.0)
                        if (m.id < 100 && m.id != 12 && m.score <= 80.0)
                            iconVotes[m.id] = (iconVotes[m.id] ?: 0.0) +
                                satI * (1.0 - m.score / 160.0)
                    }
                    ix += 3
                }
                iy += 3
            }
            val unlock = iconVotes.maxByOrNull { it.value }
                ?.takeIf { it.value > 3.0 }?.key
            val ev = "palePink=${"%.2f".format(palePinkFrac)} " +
                "iconVotes=${iconVotes.entries.sortedByDescending { it.value }
                    .joinToString(",") { Palette.name(it.key) + "=" + "%.1f".format(it.value) }}"
            return DetectedObject(ObjectKind.COVERED_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(List(cal.capacity) { UNKNOWN }, cal.capacity,
                    locked = true, unlockColor = unlock),
                note = "pale covered sack unlock=${Palette.name(unlock ?: UNKNOWN)}: " +
                    "locked, never source/destination [$ev]",
                lockConfidence = 0.95, sackEvidence = ev, bottleEvidence = sil.neckEvidence)
        }
        // Covered sack (v0.10 positive evidence): purple+dark+gold is
        // NOT enough — live v0.9 bottle [?,yellow,?,purple] passed the
        // old test (dark "?" layers count purple-hue, yellow layer
        // counts gold) and was read locked, hiding the purple
        // completion move; agent stuck with no legal move. A real
        // sack is BRIGHT purple fabric full-height (measured fixture:
        // bright-purple thirds 0.78/0.35/1.00, dark 0.03, gold
        // medallion in the MIDDLE third) vs revealed ?-bottle
        // (bright thirds 0.85/0.15/0.01, dark 0.38, gold = yellow
        // band in bottom third 0.56). Require fabric + medallion
        // position + low dark; clear revealed evidence (dark ? layers
        // / non-purple bottom / gold band low) classifies liquid;
        // anything borderline is a LOW-CONFIDENCE locked bottle that
        // planning treats as revealed (see BoardConsensus).
        fun thirdFrac(counts: IntArray, i: Int): Float =
            if (thirdTotal[i] == 0) 0f else counts[i].toFloat() / thirdTotal[i]
        val brightFrac = if (total == 0) 0f else brightPurple.toFloat() / total
        val darkFrac = if (total == 0) 0f else dark.toFloat() / total
        val brightThirds = (0..2).map { thirdFrac(thirdBrightPurple, it) }
        val goldThirds = (0..2).map { thirdFrac(thirdGold, it) }
        val sackEvidence = "brightPurple=${"%.2f".format(brightFrac)} " +
            "thirds=${brightThirds.joinToString("/") { "%.2f".format(it) }} " +
            "goldThirds=${goldThirds.joinToString("/") { "%.2f".format(it) }} " +
            "dark=${"%.2f".format(darkFrac)} purple=${"%.2f".format(purpleFrac)}"
        val sackCandidate = purpleFrac > 0.50f && bottomPurpleFrac > 0.50f && gold > 15
        val strongSack = sackCandidate && brightFrac > 0.52f &&
            brightThirds[2] > 0.60f && brightThirds[1] > 0.18f &&
            goldThirds[1] > 0.05f && goldThirds[2] < 0.18f && darkFrac < 0.16f
        val revealedEvidence = darkFrac > 0.18f || brightThirds[2] < 0.25f ||
            goldThirds[2] > 0.20f
        val ambiguousSack = sackCandidate && !strongSack && !revealedEvidence
        if (strongSack) {
            return DetectedObject(ObjectKind.COVERED_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(List(cal.capacity) { UNKNOWN }, cal.capacity, locked = true),
                note = "covered sack (tag 1): locked until uncovered [$sackEvidence]",
                lockConfidence = 0.95, sackEvidence = sackEvidence, bottleEvidence = sil.neckEvidence)
        }
        // Deferred silhouette gate (v0.27): covered sacks have a
        // wide fabric knot instead of a neck, so positive sack
        // evidence above may claim the component first (locked,
        // never tappable). Everything else without a neck is
        // furniture/unknown -> obstacle, whatever its colors.
        if (!forceLiquid && sil.neckEvidence < 0.34) {
            val targets = readRackTargets(c, px)
            return DetectedObject(ObjectKind.RACK, c.left, c.top, c.right, c.bottom,
                note = "obstacle: no bottle neck silhouette " +
                    "(evidence=${"%.2f".format(sil.neckEvidence)} " +
                    "neckRun=${"%.2f".format(sil.neckRunFrac)}) " +
                    "targets=${targets.joinToString(",") { Palette.name(it) }}: never tap",
                targetColors = targets, bottleEvidence = sil.neckEvidence)
        }
        // Cream count scales with capture resolution (1080 live vs 944
        // fixture gave a false tag on a corked pink bottle): normalize.
        val tagged = creamTag > 55.0 * (cw * ch) / (130.0 * 340.0)
        // Rope/tag color vote (v0.6). v0.5 live failure: red-tagged
        // bottle (mostly empty, dark glass) read tag=slate, which made
        // the only legal move (red onto red-tagged bottle) illegal in
        // the model and the agent stopped stuck. The screenshot fixture
        // parsed red; the live 1080x2342 capture blurred the small red
        // icon, strong-tier votes fell below min/margin, and weak slate
        // votes from dark neck glass (slate palette ~rgb 95,100,160)
        // won by count. Fixes: (a) vote only near the cream-tag
        // centroid, not the whole stray-pixel bbox; (b) weight votes by
        // saturation x match quality instead of raw counts, so a few
        // vivid red icon pixels outrank many dull glass pixels;
        // (c) the ROPE around the neck is the same color signal (red
        // rope vs slate/purple rope) — vote it too, lower weight;
        // (d) slate (low saturation) only wins if no saturated color
        // has meaningful weight. Confidence + breakdown are exposed
        // for relay logging on stuck recovery.
        var tagConfidence = -1.0
        var tagVotes = ""
        val onlyColor = if (tagged) {
            val votes = HashMap<Int, Double>()
            val iconVotes = HashMap<Int, Double>()
            fun vote(r: Int, g: Int, b: Int, weight: Double,
                     allowBlue: Boolean = false,
                     into: HashMap<Int, Double>? = null) {
                if (Palette.isWoodTan(r, g, b)) return
                val sat = saturation(r, g, b)
                if (maxOf(r, g, b) <= 70 || sat <= 0.30f) return
                val m = Palette.match(r, g, b, 70.0)
                // Exclude blue + light-blue (neck glass), gold (tag
                // trim) artifacts — EXCEPT inside the cream tag
                // card (v0.31 L193): the tag icon is a mini bottle
                // filled with the tag color, and blue/light-blue
                // tags exist. Excluding blue everywhere made a
                // blue tag UNREADABLE: L193 bottle8 (blue rope,
                // blue contents) read tag=slate conf0.99 votes119
                // from neck glass, blocking the blue completion
                // pour; agent_stuck x2, Sonam poured manually.
                // Inside the cream card there is no neck glass —
                // blue pixels there are the swatch. Brown is
                // ALLOWED (v0.8): brown rope/tag is a real tag
                // color; saturation weighting keeps shadow from
                // outvoting a vivid icon/rope.
                if (m.id >= 100 || m.id == 12) return
                if (!allowBlue && (m.id == 4 || m.id == 8)) return
                if (m.score > 70.0) return
                val w = weight * sat * (1.0 - m.score / 140.0)
                votes[m.id] = (votes[m.id] ?: 0.0) + w
                if (into != null) into[m.id] = (into[m.id] ?: 0.0) + w
            }
            // Icon swatch (v0.31): vote ONLY inside the cream
            // card bbox — the mini-bottle liquid swatch is the
            // tag color signal; rope/frame/glass outside the
            // card are noise (slate glass outvoted red icon
            // 64.8 vs 15.5 on L193 bottle1). High weight.
            var vy = max(c.top, creamMinY + 2)
            while (vy <= min(c.bottom - 1, creamMaxY - 2)) {
                var vx = max(c.left, creamMinX + 2)
                while (vx <= min(c.right - 1, creamMaxX - 2)) {
                    val col = px(vx, vy)
                    vote((col shr 16) and 0xFF, (col shr 8) and 0xFF,
                        col and 0xFF, 2.2, allowBlue = true, into = iconVotes)
                    vx += 2
                }
                vy += 2
            }
            // Rope: neck band above the liquid (top ~11% of
            // bottle). Rope color matches the tag, but the band
            // is mostly neck glass (slate votes) — low weight,
            // blue still excluded here.
            var ry2 = c.top
            while (ry2 < c.top + ch * 11 / 100) {
                var rx2 = c.left + cw / 10
                while (rx2 < c.right - cw / 10) {
                    val col = px(rx2, ry2)
                    vote((col shr 16) and 0xFF, (col shr 8) and 0xFF, col and 0xFF, 0.3)
                    rx2 += 2
                }
                ry2 += 2
            }
            val ranked = votes.entries.sortedByDescending { it.value }
            val total = votes.values.sum()
            tagVotes = ranked.joinToString(",") {
                "${Palette.name(it.key)}=${"%.1f".format(it.value)}" } +
                " icon:[" + iconVotes.entries.sortedByDescending { it.value }
                    .joinToString(",") {
                        "${Palette.name(it.key)}=${"%.1f".format(it.value)}" } + "]" 
            // Brown dominance rule (v0.9): allowing brown votes (real
            // brown rope/tag, fresh board brown=65.0 vs slate glass
            // noise 65.7, other saturated <=1.1) also let shadow brown
            // win red/slate tags (stuck board: red tag brown=35.0 vs
            // red=18.3/slate=61.0; slate tag brown=3.2 vs slate=115.9).
            // Brown only counts as a tag candidate when it dominates:
            // comparable to slate noise AND >=3x any other saturated
            // color. Otherwise it's shadow and excluded from winning.
            val slateVotes = votes[16] ?: 0.0
            val brownVotes = votes[Palette.BROWN] ?: 0.0
            val bestOtherSaturated = ranked
                .filter { it.key != 16 && it.key != Palette.BROWN }
                .maxOfOrNull { it.value } ?: 0.0
            val brownDominant = brownVotes >= 20.0 &&
                brownVotes >= 0.75 * slateVotes &&
                brownVotes >= 3.0 * bestOtherSaturated
            val saturated = ranked.filter {
                it.key != 16 && (it.key != Palette.BROWN || brownDominant)
            }
            val winner = when {
                saturated.isNotEmpty() && saturated[0].value >= 2.0 -> saturated[0]
                ranked.isNotEmpty() && ranked[0].value >= 2.0 -> ranked[0]
                else -> null
            }
            if (winner != null && total > 0) {
                tagConfidence = winner.value / total
                winner.key
            } else null
        } else null
        // Tall bottle (v0.14, Level 176): ~2.3x normal height, often
        // clay/stone base. Sonam rule: "when bottles have clay like
        // structure below they can only be poured in" — clay-base
        // bottles are DESTINATION-ONLY (sinkOnly, never a source),
        // contents committed, only the matching prefilled color may
        // be poured in. Capacity from interior height in normal
        // layer units (Level 176: interior ~712px / ~72px = 10;
        // prefilled 4 pink / 4 purple; pink needs exactly the 6
        // visible pink elsewhere, purple 5 visible + 1 hidden —
        // color counts reconcile only at capacity 10).
        if (ch > medianH * 1.45) {
            // Clay/stone base: cream/gray rocky pixels in bottom band.
            var clayPx = 0; var clayTotal = 0
            var cy2 = c.bottom - ch * 12 / 100
            while (cy2 < c.bottom) {
                var cx2 = c.left + cw / 10
                while (cx2 < c.right - cw / 10) {
                    val col = px(cx2, cy2)
                    val r = (col shr 16) and 0xFF
                    val g = (col shr 8) and 0xFF
                    val b = col and 0xFF
                    clayTotal++
                    if (r > 150 && g > 130 && b > 105 &&
                        saturation(r, g, b) < 0.42f) clayPx++
                    cx2 += 3
                }
                cy2 += 3
            }
            val clayFrac = if (clayTotal == 0) 0.0
                else clayPx.toDouble() / clayTotal
            val clay = clayFrac > 0.06
            val layerHNormal = max(1.0, medianH * 0.81 / cal.capacity)
            val interiorTop = c.top + (medianH * 0.17).toInt()
            // Stone/clay base wraps the OUTSIDE of the bottle bottom;
            // liquid extends down into it (fixture liquid bottom
            // y~1684 = comp bottom). Subtracting the base height
            // undercounted capacity 9 vs true 10, prefilled 3 vs 4.
            val interiorBottom = c.bottom - (medianH * 0.02).toInt()
            val capacity = Math.round(
                (interiorBottom - interiorTop) / layerHNormal)
                .toInt().coerceIn(cal.capacity + 1, 20)
            val tallSamples = if (liquidFrac < 0.05f) emptyList()
                else sampleLayers(c, px, bg, tagged = false,
                    capacity = capacity,
                    interiorTopOverride = interiorTop,
                    interiorBottomOverride = interiorBottom,
                    frozen = frozen)
            val tallLayers = tallSamples.map { UNKNOWN }.toMutableList()
            // Matching-color-only is enforced by legalMoves' top-color
            // rule (prefilled top = the color); onlyColor stays null
            // because the resolved color is unknown until clustering.
            return DetectedObject(
                if (tallSamples.isEmpty()) ObjectKind.EMPTY_BOTTLE
                else ObjectKind.LIQUID_BOTTLE,
                c.left, c.top, c.right, c.bottom,
                bottle = Bottle(tallLayers, capacity,
                    onlyColor = null, sinkOnly = clay, frozen = frozen),
                note = "tall bottle cap=$capacity clay=$clay " +
                    "clayFrac=${"%.2f".format(clayFrac)} " +
                    (if (clay) "(pour-in only, matching color)" else "") + iceNote,
                samples = tallSamples, bottleEvidence = sil.neckEvidence,
                iceFrac = iceStats.overallFrac)
        }
        // Empty dark bottle — but a rope/tag bottle emptied of wrong
        // colors keeps its tag (it still only accepts the tag color).
        if (liquidFrac < 0.12f) {
            return DetectedObject(ObjectKind.EMPTY_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(emptyList(), cal.capacity, onlyColor = onlyColor,
                    frozen = frozen),
                note = (if (tagged) "empty tagged bottle onlyColor=" +
                    "${Palette.name(onlyColor ?: UNKNOWN)} tagConf=${"%.2f".format(tagConfidence)}" +
                    " votes=[$tagVotes]" else "empty") + iceNote,
                tagConfidence = tagConfidence, tagVotes = tagVotes,
                bottleEvidence = sil.neckEvidence,
                iceFrac = iceStats.overallFrac)
        }
        val samples = sampleLayers(c, px, bg, tagged, medianH = medianH,
            frozen = frozen)
        // Layers list is mutable and filled by resolveColors after adaptive
        // clustering across the whole frame.
        val layers = samples.map { UNKNOWN }.toMutableList()
        if (ambiguousSack) {
            // Borderline sack evidence: keep sampled layers, mark
            // locked with LOW confidence — planningBoard treats it as
            // revealed so it cannot stall a completion move.
            return DetectedObject(ObjectKind.COVERED_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(layers, cal.capacity, onlyColor = onlyColor, locked = true,
                    keyLayer = samples.indexOfFirst { it.hasKey },
                    keyColor = samples.firstOrNull { it.hasKey }?.keyColor,
                    frozen = frozen),
                note = "ambiguous sack (low lock confidence, plans as revealed) [$sackEvidence]" + iceNote,
                samples = samples,
                tagConfidence = tagConfidence, tagVotes = tagVotes,
                lockConfidence = 0.45, sackEvidence = sackEvidence,
                bottleEvidence = sil.neckEvidence,
                iceFrac = iceStats.overallFrac)
        }
        return DetectedObject(ObjectKind.LIQUID_BOTTLE, c.left, c.top, c.right, c.bottom,
            bottle = Bottle(layers, cal.capacity, onlyColor = onlyColor,
                keyLayer = samples.indexOfFirst { it.hasKey },
                keyColor = samples.firstOrNull { it.hasKey }?.keyColor,
                frozen = frozen),
            note = (if (tagged) "tagged bottle onlyColor=${Palette.name(onlyColor ?: UNKNOWN)}" +
                " tagConf=${"%.2f".format(tagConfidence)} votes=[$tagVotes]" else "") +
                (if (sackCandidate) " revealed-not-sack [$sackEvidence]" else "") + iceNote,
            samples = samples,
            tagConfidence = tagConfidence,
            tagVotes = tagVotes,
            lockConfidence = if (sackCandidate) 0.05 else -1.0,
            sackEvidence = if (sackCandidate) sackEvidence else "",
            bottleEvidence = sil.neckEvidence,
            iceFrac = iceStats.overallFrac)
    }

    /** Sample layer colors bottom-to-top. Multiple columns avoiding the
     *  glossy highlight stripe (right side) and glass edges; per-row median,
     *  then band-middle median (avoids layer boundaries/gradients).
     *
     *  v0.8 tagged bottles: the cream tag hangs at the upper-right of
     *  the neck and widens the component bbox, so the standard columns
     *  (up to 0.58 of bbox) sampled cream tag pixels in the top band —
     *  live fresh board bottle[4] top layer read rgb(207,165,128)
     *  "brown" (tag cream) instead of green, and the executor stopped
     *  on divergence after a successful pour. Fixes: sample columns
     *  shift left (bottle interior, clear of tag/rope icon region) for
     *  tagged bottles, and cream-tag pixels are masked out of every
     *  row sample (no liquid color is cream: yellow b~12, pink g~112). */
    private fun sampleLayers(c: Comp, px: (Int, Int) -> Int, bg: IntArray,
                             tagged: Boolean = false,
                             capacity: Int = cal.capacity,
                             interiorTopOverride: Int? = null,
                             interiorBottomOverride: Int? = null,
                             medianH: Int = 0,
                             frozen: Boolean = false): List<LayerSample> {
        val cw = c.right - c.left; val ch = c.bottom - c.top
        val baseCols = if (tagged)
            listOf(0.16f, 0.21f, 0.26f, 0.31f, 0.36f, 0.41f)
        else listOf(0.28f, 0.34f, 0.40f, 0.46f, 0.52f, 0.58f)
        val colFracs = baseCols
            .map { (it + cal.sampleShiftFrac).coerceIn(0.12f, 0.88f) }
        val xs = colFracs.map { c.left + (cw * it).toInt() }
        data class RowInfo(val y: Int, val r: Int, val g: Int, val b: Int, val kind: Int,
                           val keyPx: Int = 0,
                           val liquidFrac: Float = 0f) // 0 none 1 liquid 2 gray
        val rows = ArrayList<RowInfo>()
        var y = interiorTopOverride ?: (c.top + ch * 16 / 100)
        while (y < c.bottom - 4) {
            val pixels = ArrayList<Triple<Int, Int, Int>>()
            val frozenLbPixels = ArrayList<Triple<Int, Int, Int>>()
            var keyPx = 0
            for (x in xs) {
                val col = px(x, y)
                val pr = (col shr 16) and 0xFF
                val pg = (col shr 8) and 0xFF
                val pb = col and 0xFF
                // Mask cream tag pixels (tag card + medallion discs).
                if (pr > 195 && pg > 170 && pb > 130) continue
                // Mask ice cyan in the frozen bottom band (v0.34):
                // the pointed tip tapers inside the ice, flank
                // columns are ice and outvoted the tip color
                // (L200 orange/brown/red/yellow tips read
                // light-blue). Remaining pixels are the tip
                // liquid.
                // v0.49 Level 232 (relay 29333-29378): the thaw
                // bottle is light-blue x2 frozen; its bottom tip
                // is exact light-blue liquid rgb(0,153,213),
                // which isIceMaskPixel also matches, so the
                // bottom layer read "?" and the bottle looked
                // mixed — mixed frozen is a banned destination,
                // so no thaw line existed. Exact light-blue
                // liquid (r<=20, g 135..185, b 195..235) is
                // exempt from the mask: ice facets are brighter
                // (g>=185 ridge, b>=240) or deeper (g~104), so
                // they stay masked and only real liquid survives.
                // A single flank column can still hit the exact
                // shade (L232 bottle[4] hidden bottom), so exempt
                // pixels are held aside and only admitted when
                // >=3 sample columns in the row agree — real
                // light-blue liquid fills the tip width, flank
                // ice touches one column.
                val exactLightBlue = pr <= 20 && pg in 135..185 &&
                    pb in 195..235
                if (frozen && y >= c.bottom - ch * 22 / 100 &&
                    IceDetector.isIceMaskPixel(pr, pg, pb)) {
                    if (exactLightBlue)
                        frozenLbPixels.add(Triple(pr, pg, pb))
                    continue
                }
                // Mask cabinet wood (v0.20): never a liquid layer.
                if (Palette.isWoodTan(pr, pg, pb)) continue
                // Mask key-glyph pixels (v0.16, Level 177): light
                // purple key inside a brown layer (rgb ~138,109,215;
                // purple LIQUID is rgb 94,30,142, g<=45). Unmasked,
                // the key contaminated the layer sample to slate.
                val (kh, ksat, _) = Palette.hsv(pr, pg, pb)
                if (kh in 245.0..305.0 && ksat > 0.25 && pg > 55 && pb > 150 && pg > pr * 0.6) {
                    keyPx++; continue
                }
                pixels.add(Triple(pr, pg, pb))
            }
            if (frozenLbPixels.size >= 3) pixels.addAll(frozenLbPixels)
            if (pixels.size < 2) {
                if (keyPx > 0) rows.add(RowInfo(y, 0, 0, 0, 0, keyPx))
                y += 3; continue
            }
            // Column clustering (v0.16): largest color cluster wins,
            // so minority contaminated columns (highlight, overlay
            // icon, neighbour glow — live orange top read greenish
            // rgb 93,160,99) cannot drag the median off the liquid.
            val colClusters = ArrayList<MutableList<Triple<Int, Int, Int>>>()
            for (pxl in pixels) {
                val cl = colClusters.firstOrNull {
                    Palette.colorScore(pxl.first, pxl.second, pxl.third,
                        it[0].first, it[0].second, it[0].third) <= 45 }
                if (cl != null) cl.add(pxl) else colClusters.add(mutableListOf(pxl))
            }
            val mainCols = colClusters.maxByOrNull { it.size } ?: pixels
            val rs = mainCols.map { it.first }.sorted()
            val gs = mainCols.map { it.second }.sorted()
            val bs = mainCols.map { it.third }.sorted()
            val r = rs[rs.size / 2]; val g = gs[gs.size / 2]; val b = bs[bs.size / 2]
            val sat = saturation(r, g, b); val v = maxOf(r, g, b)
            // Glass tint above the surface (rgb ~5,10,48) is
            // saturated and palette-matches blue/slate, so value
            // must clear 90 — except dark-green liquid (11,61,2).
            val liquidCols = pixels.count { (pr, pg, pb) ->
                Palette.isBeigeLiquid(pr, pg, pb) ||
                    (saturation(pr, pg, pb) > 0.30f &&
                        (maxOf(pr, pg, pb) > 90 ||
                            (pg > 45 && pg > pr * 2 && pg > pb * 2)) &&
                        Palette.match(pr, pg, pb, 100.0).score <= 100.0) }
            val rowLiquidFrac = if (pixels.isEmpty()) 0f
                else liquidCols.toFloat() / pixels.size
            val kind = when {
                // Beige liquid (v0.33): sat ~0.28, below the liquid
                // floor — without this it falls into gray kind 2.
                Palette.isBeigeLiquid(r, g, b) -> 1
                sat > 0.30f && v > 55 &&
                    Palette.dist(r, g, b, bg[0], bg[1], bg[2]) > 55 &&
                    Palette.match(r, g, b, 100.0).score <= 100.0 -> 1
                // "?" glyph: gray-lavender, low saturation, mid value.
                // v0.4: sat threshold widened (glyph rgb ~101,95,129,
                // sat 0.26) — v0.3 required <0.18 so glyph rows fell
                // through and the dark layer matched purple.
                sat < 0.40f && v in 55..200 &&
                    Palette.dist(r, g, b, bg[0], bg[1], bg[2]) > 40 -> 2
                else -> 0
            }
            rows.add(RowInfo(y, r, g, b, kind, keyPx, rowLiquidFrac))
            y += 3
        }
        val liquidRows = rows.filter { it.kind != 0 }
        if (liquidRows.isEmpty()) return emptyList()
        // Fill-height layer count (v0.16): surface = first row
        // where most sample columns are liquid, sustained over the
        // next rows. Phantom rows above the surface (dark glass
        // matching slate, cabinet glow matching orange — live
        // Level 177 2-layer [brown pink] read 4 layers) have only
        // a minority of liquid columns. Hidden "?" bands below the
        // surface don't matter: count comes from surface height.
        var topY = liquidRows.first().y
        run {
            val cand = rows.indices.firstOrNull { i ->
                rows[i].liquidFrac >= 0.5f &&
                    rows.drop(i).take(6).count { it.liquidFrac >= 0.5f } >= 4
            }
            if (cand != null) topY = rows[cand].y
        }
        // v0.4: band geometry from bottle INTERIOR, not visible extent.
        // A hidden dark bottom layer is invisible to extent (mid-level
        // ? bottle counted 3 layers, bottom ? merged away). Liquid fills
        // from interiorBottom up; layer count from topY position.
        val interiorTop = interiorTopOverride ?: (c.top + ch * 17 / 100)
        val interiorBottom = interiorBottomOverride ?: (c.bottom - ch * 2 / 100)
        val layerH = max(1, (interiorBottom - interiorTop) / capacity)
        // Fill-height snap (v0.19): surface within 0.45 layer of
        // the interior top is a FULL bottle (live full brown read
        // 3 when surface highlight rows shifted topY down).
        val count = if (capacity == cal.capacity &&
            topY <= interiorTop + layerH * 45 / 100) capacity
        else max(1, min(capacity,
            Math.round((interiorBottom - topY).toFloat() / layerH)))
        val samples = ArrayList<LayerSample>()
        for (i in 0 until count) {
            // Band i from bottom; sample only the middle 55% of the band.
            val bandBottom = interiorBottom - i * layerH
            val bandTop = bandBottom - layerH
            val bandH = max(1, bandBottom - bandTop)
            // Frozen bottom band starts higher (see midBottom):
            // pointed tip color lives in the band's upper part.
            val midTop = if (frozen && i == 0)
                bandTop + bandH * 8 / 100
            else bandTop + bandH * 22 / 100
            // Tall clay bottle bottom band (v0.14): stone base wraps
            // the lower part of the bottom layer (cream rows masked,
            // shadow rows dark -> read "?"). Sample the upper slice
            // of the bottom band, above the stone.
            // Frozen bottom band (v0.34): the pointed bottom
            // layer tapers into the ice; below its tip the center
            // columns are ice cyan (reads light-blue). Sample the
            // upper slice of the bottom band, where the pointed
            // tip color still fills the center columns.
            val midBottom = when {
                frozen && i == 0 -> bandTop + bandH * 42 / 100
                capacity > cal.capacity && i == 0 ->
                    bandTop + bandH * 55 / 100
                else -> bandBottom - bandH * 22 / 100
            }
            val band = liquidRows.filter { it.y in midTop..midBottom }
                .ifEmpty { liquidRows.filter { it.y in bandTop..bandBottom } }
            if (band.isEmpty()) {
                samples.add(LayerSample(0, 0, 0, gray = true)); continue
            }
            val grayFrac = band.count { it.kind == 2 }.toFloat() / band.size
            // Hidden "?" layer (v0.4): near-black base (v<60; darkest real
            // liquid observed v>100) with a light glyph. Judge over ALL
            // rows in the band middle, not just liquid/glyph rows: the
            // dark base rows are kind 0. A uniform slate/gray liquid
            // (v~125) has darkFrac ~0 and stays a real color.
            val allBand = rows.filter { it.y in midTop..midBottom }
            val darkFrac = if (allBand.isEmpty()) 0f
                else allBand.count { maxOf(it.r, it.g, it.b) < 60 }.toFloat() / allBand.size
            val hidden = darkFrac > 0.45f
            // Key band (v0.16): dark purple key outline rows remain
            // after light-key masking and outvote the brown liquid;
            // if a key glyph is in this band, purple rows are the
            // key, not the liquid.
            val bandHasKey = rows.filter { it.y in midTop..midBottom }
                .count { it.keyPx >= 1 } >= 2
            val liquidBand0 = band.filter { it.kind == 1 }.ifEmpty { band }
            val liquidBand = if (bandHasKey) liquidBand0.filter {
                Palette.hsv(it.r, it.g, it.b).first !in 245.0..305.0
            }.ifEmpty { liquidBand0 } else liquidBand0
            val rowClusters = ArrayList<MutableList<RowInfo>>()
            for (row in liquidBand) {
                val cl = rowClusters.firstOrNull {
                    Palette.colorScore(row.r, row.g, row.b, it[0].r, it[0].g, it[0].b) <= 40
                }
                if (cl != null) cl.add(row) else rowClusters.add(mutableListOf(row))
            }
            val main = rowClusters.maxByOrNull { it.size } ?: liquidBand
            val rs = main.map { it.r }.sorted(); val gs = main.map { it.g }.sorted(); val bs = main.map { it.b }.sorted()
            var sampleR = rs[rs.size / 2]; var sampleG = gs[gs.size / 2]; var sampleB = bs[bs.size / 2]
            // Generalized key glyph (v0.19, Level 179 fresh):
            // yellow key in red layer read as yellow liquid, blue
            // key in green layer as light-blue. Scan the band
            // interior: dominant saturated cluster = liquid,
            // secondary saturated cluster (4-45% of classified
            // pixels, bright) = key glyph of ANY color
            // (yellow/blue/pink/lime/purple). Liquid sample comes
            // from the dominant cluster, key pixels masked out.
            var keyColor: Int? = null
            // Frozen bottles: cyan glass tint over purple layers
            // reads as a slate/purple key glyph (L200 bottles
            // 8/11 false key@layer2). Ice+key combo unobserved;
            // suppress key detection while frozen rather than
            // distort planning with a phantom key.
            if (!hidden && capacity == cal.capacity && !frozen) {
                val byId = HashMap<Int, MutableList<Triple<Int, Int, Int>>>()
                val edgeById = HashMap<Int, MutableList<Triple<Int, Int, Int>>>()
                val centerCounts = HashMap<Int, Int>()
                var classified = 0
                var sy = midTop
                while (sy <= midBottom) {
                    var sx = c.left + cw * 8 / 100
                    while (sx <= c.left + cw * 92 / 100) {
                        val col = px(sx, sy)
                        val pr = (col shr 16) and 0xFF
                        val pg = (col shr 8) and 0xFF
                        val pb = col and 0xFF
                        if (!(pr > 195 && pg > 170 && pb > 130) &&
                            !Palette.isWoodTan(pr, pg, pb) &&
                            // Ice cyan in the bottom band is not a
                            // key glyph / liquid cluster (v0.34).
                            !(frozen && sy >= c.bottom - ch * 22 / 100 &&
                                IceDetector.isIceMaskPixel(pr, pg, pb)) &&
                            saturation(pr, pg, pb) > 0.40f &&
                            maxOf(pr, pg, pb) > 35) {
                            val m = Palette.match(pr, pg, pb, 75.0)
                            // Dark liquid shades (v0.55, Level 249
                            // relay 37493-37535): forest layer
                            // rgb ~(11,61,2) fell under the old
                            // max>70 floor, so the bright blue key
                            // glyph was the only classified cluster
                            // and the layer read light-blue, key
                            // unseen. Admit dark pixels only when
                            // tightly palette-matched to a dark
                            // liquid id; dark glass tint matches
                            // loosely and stays out.
                            val darkOk = maxOf(pr, pg, pb) > 70 ||
                                (m.score <= 60.0 &&
                                    m.id in setOf(0, 4, 5, 11, 17))
                            if (m.id < 100 && m.score <= 75.0 && darkOk) {
                                byId.getOrPut(m.id) { ArrayList() }
                                    .add(Triple(pr, pg, pb))
                                // Edge zones vote liquid; the key
                                // glyph sits center and can out-area
                                // the liquid in the band middle.
                                if (sx < c.left + cw * 26 / 100 ||
                                    sx > c.left + cw * 74 / 100)
                                    edgeById.getOrPut(m.id) { ArrayList() }
                                        .add(Triple(pr, pg, pb))
                                else centerCounts[m.id] =
                                    (centerCounts[m.id] ?: 0) + 1
                                classified++
                            }
                        }
                        sx += 3
                    }
                    sy += 3
                }
                val edgeRanked = edgeById.entries
                    .sortedByDescending { it.value.size }
                val ranked = byId.entries.sortedByDescending { it.value.size }
                if (edgeRanked.isNotEmpty() && classified > 0) {
                    val liquidId = edgeRanked[0].key
                    val dom = byId[liquidId] ?: edgeRanked[0].value
                    val drs = dom.map { it.first }.sorted()
                    val dgs = dom.map { it.second }.sorted()
                    val dbs = dom.map { it.third }.sorted()
                    val liquidR = drs[drs.size / 2]
                    val liquidG = dgs[dgs.size / 2]
                    val liquidB = dbs[dbs.size / 2]
                    // Key candidate: center-concentrated secondary
                    // (glyph sits center; edge glass/highlight
                    // secondaries in normal layers are rejected,
                    // and the row sample is left untouched then).
                    val secondary = ranked.filter { it.key != liquidId }
                        .firstOrNull { e ->
                        val frac = e.value.size.toFloat() / classified
                        val med = e.value[e.value.size / 2]
                        val centerFrac = (centerCounts[e.key] ?: 0)
                            .toFloat() / maxOf(1, e.value.size)
                        // Same-hue key (v0.55, Level 249): pink
                        // key in dark magenta liquid and blue
                        // key in forest share the liquid hue
                        // family, so hueDiff>25 rejected both
                        // and the glyph won the row sample.
                        // A bright saturated center glyph on a
                        // dark liquid is a key even at matching
                        // hue; plain shading highlights are pale
                        // (low saturation, filtered above) or
                        // sit on bright liquid.
                        // Glyph area measured 0.46-0.50 of
                        // classified on Level 249 (dark liquid
                        // pixels partly filtered, glyph large),
                        // above the 0.45 hue-path cap.
                        // Liquid brightness from the EDGE cluster
                        // (away from the glyph): the full magenta
                        // cluster median is dragged bright by
                        // glyph-adjacent shades. Pink key
                        // saturation measured 0.47, so the floor
                        // is the classified filter's 0.40.
                        val edgeDom = edgeRanked[0].value
                        val edgeMedMax = maxOf(
                            edgeDom.map { it.first }.sorted()[edgeDom.size / 2],
                            edgeDom.map { it.second }.sorted()[edgeDom.size / 2],
                            edgeDom.map { it.third }.sorted()[edgeDom.size / 2])
                        val brightOnDark =
                            maxOf(med.first, med.second, med.third) >= 170 &&
                            edgeMedMax <= 150 &&
                            saturation(med.first, med.second, med.third) > 0.40f &&
                            frac in 0.06f..0.55f && centerFrac > 0.55f
                        frac in 0.04f..0.55f && e.value.size >= 15 &&
                            dom.size.toFloat() / classified > 0.25f &&
                            maxOf(med.first, med.second, med.third) > 110 &&
                            ((centerFrac > 0.65f && Palette.hueDiff(
                                Palette.hsv(med.first, med.second, med.third).first,
                                Palette.hsv(liquidR, liquidG, liquidB).first) > 25.0) ||
                                brightOnDark)
                    }
                    if (secondary != null) {
                        sampleR = liquidR; sampleG = liquidG; sampleB = liquidB
                        // Glyph shades map to padlock colors:
                        // light-blue key -> blue lock, slate-ish
                        // light-purple key -> purple lock.
                        keyColor = when (secondary.key) {
                            8 -> 4
                            16 -> Palette.PURPLE
                            else -> secondary.key
                        }
                    }
                }
            }
            val keyRows = allBand.count { it.keyPx >= 1 }
            val legacyKey = allBand.isNotEmpty() &&
                keyRows.toFloat() / allBand.size > 0.25f
            samples.add(LayerSample(
                sampleR, sampleG, sampleB,
                gray = hidden || grayFrac > 0.6f,
                hasKey = !frozen && (keyColor != null || legacyKey),
                keyColor = if (frozen) null
                    else keyColor ?: if (legacyKey) Palette.PURPLE else null))
        }
        return samples
    }

    private fun isForeground(argb: Int, bg: IntArray): Boolean {
        val r = (argb shr 16) and 0xFF; val g = (argb shr 8) and 0xFF; val b = argb and 0xFF
        val d = Palette.dist(r, g, b, bg[0], bg[1], bg[2])
        if (d > 42) return true
        val (hue, sat, _) = Palette.hsv(r, g, b)
        val bgHue = Palette.hsv(bg[0], bg[1], bg[2]).first
        return sat > 0.32 && maxOf(r, g, b) > 70 &&
            Palette.hueDiff(hue, bgHue) > 25
    }

    private fun saturation(r: Int, g: Int, b: Int): Float {
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        return if (mx == 0) 0f else (mx - mn).toFloat() / mx
    }

    companion object {
        private val DIRS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    }
}
