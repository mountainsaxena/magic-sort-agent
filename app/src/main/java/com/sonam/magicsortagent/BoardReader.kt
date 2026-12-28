package com.sonam.magicsortagent

import magicsort.solver.Board
import magicsort.solver.Bottle
import magicsort.solver.UNKNOWN
import kotlin.math.abs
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
 * This file is pure pixel logic (no Android types) so the exact same code
 * runs in JVM fixture tests. Bitmap adaptation lives in BitmapBoardReader.
 */

enum class ScreenKind { HOME, BOARD, UNKNOWN_SCREEN }
enum class ObjectKind { LIQUID_BOTTLE, EMPTY_BOTTLE, COVERED_BOTTLE, RACK, AD_BOTTLE, OTHER }

data class DetectedObject(
    val kind: ObjectKind,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val bottle: Bottle? = null,          // non-null for bottle kinds
    val note: String = ""
) {
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
    val width get() = right - left
    val height get() = bottom - top
    val tappable get() = kind == ObjectKind.LIQUID_BOTTLE || kind == ObjectKind.EMPTY_BOTTLE
}

data class BoardReading(
    val screen: ScreenKind,
    val board: Board?,                    // bottles only, row-major order
    val bottles: List<DetectedObject>,    // aligned with board.bottles
    val obstacles: List<DetectedObject>,  // racks / ad bottle / other: never tap
    val note: String
)

/** Named palette calibrated from the Level 174 fixture. Ids are stable so
 *  bottle identity can be verified by contents across frames/reloads. */
object Palette {
    val names = listOf("brown", "yellow", "orange", "red", "blue", "purple")
    private val rgb = listOf(
        intArrayOf(113, 50, 43),   // brown
        intArrayOf(253, 191, 12),  // yellow
        intArrayOf(228, 88, 0),    // orange
        intArrayOf(194, 5, 3),     // red
        intArrayOf(21, 22, 190),   // blue
        intArrayOf(94, 30, 142)    // purple
    )
    const val PURPLE = 5
    /** Nearest palette id, or -2 if nothing is close (caller clusters it). */
    fun match(r: Int, g: Int, b: Int, maxDist: Double = 110.0): Int {
        var best = -2; var bestD = Double.MAX_VALUE
        for (i in rgb.indices) {
            val d = dist(r, g, b, rgb[i][0], rgb[i][1], rgb[i][2])
            if (d < bestD) { bestD = d; best = i }
        }
        return if (bestD <= maxDist) best else -2
    }
    fun dist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Double {
        val dr = r1 - r2; val dg = g1 - g2; val db = b1 - b2
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }
}

data class Calibration(
    val areaTopFrac: Float = 0.25f,       // below header/banner
    val areaBottomFrac: Float = 0.75f,    // above boosters/nav
    val capacity: Int = 4,
    val minBottles: Int = 3,
    val maxBottles: Int = 16
)

class BoardReader(private val cal: Calibration = Calibration()) {

    /** getPixel returns packed ARGB int. */
    fun read(width: Int, height: Int, getPixel: (Int, Int) -> Int): BoardReading {
        if (isHomeScreen(width, height, getPixel)) {
            return BoardReading(ScreenKind.HOME, null, emptyList(), emptyList(),
                "home screen (Level button + bottom nav); not in a level")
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
        val note = "bottles=${bottles.size} covered=${bottles.count { it.kind == ObjectKind.COVERED_BOTTLE }} " +
            "empty=${bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE }} " +
            "racks=${obstacles.count { it.kind == ObjectKind.RACK }} " +
            "ad=${obstacles.count { it.kind == ObjectKind.AD_BOTTLE }}"
        return BoardReading(ScreenKind.BOARD, board, bottles, obstacles, note)
    }

    /** Home: purple bottom nav bar + big purple Level button above it. */
    fun isHomeScreen(w: Int, h: Int, px: (Int, Int) -> Int): Boolean {
        fun purpleFrac(y0: Float, y1: Float, x0: Float, x1: Float): Float {
            var purple = 0; var total = 0
            var y = (h * y0).toInt()
            while (y < h * y1) {
                var x = (w * x0).toInt()
                while (x < w * x1) {
                    val c = px(x, y)
                    val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                    if (b > 140 && r in 60..190 && g < 110 && b > r) purple++
                    total++; x += 8
                }
                y += 8
            }
            return if (total == 0) 0f else purple.toFloat() / total
        }
        val nav = purpleFrac(0.90f, 0.99f, 0.05f, 0.95f)
        val levelButton = purpleFrac(0.75f, 0.85f, 0.30f, 0.70f)
        return nav > 0.45f && levelButton > 0.35f
    }

    /** Level-button center as fractions, for armed start-from-home only. */
    fun levelButtonCenter(w: Int, h: Int): Pair<Float, Float> = (w * 0.50f) to (h * 0.80f)

    // ---------- object detection ----------

    private data class Comp(val left: Int, val top: Int, val right: Int, val bottom: Int, val area: Int)

    private fun detectObjects(w: Int, h: Int, px: (Int, Int) -> Int): List<DetectedObject> {
        val step = 3
        val gw = w / step; val gh = h / step
        val mask = BooleanArray(gw * gh)
        val areaTop = (h * cal.areaTopFrac).toInt()
        val areaBottom = (h * cal.areaBottomFrac).toInt()
        for (gy in 0 until gh) {
            val y = gy * step
            if (y < areaTop || y > areaBottom) continue
            for (gx in 0 until gw) {
                mask[gy * gw + gx] = isForeground(px(gx * step, y))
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
            if (cw in (w * 0.05).toInt()..(w * 0.40).toInt() &&
                ch in (h * 0.05).toInt()..(h * 0.28).toInt() &&
                area > 200
            ) comps.add(comp)
        }
        if (comps.isEmpty()) return emptyList()

        // Reference bottle size from tall narrow components.
        val tall = comps.filter { (it.bottom - it.top) > h * 0.11 }
        val medianH = tall.map { it.bottom - it.top }.sorted()
            .let { if (it.isEmpty()) (h * 0.16).toInt() else it[it.size / 2] }
        val narrowW = tall.map { it.right - it.left }.sorted()
            .let { if (it.isEmpty()) (w * 0.12).toInt() else it[it.size / 4] }

        val objects = comps.map { classify(it, w, h, px, medianH, narrowW) }
            .filter { it.kind != ObjectKind.OTHER || it.height > medianH * 0.5 }

        // Row-major order: group by row (centerY within half bottle height), then x.
        return objects.sortedWith(compareBy<DetectedObject> {
            (it.centerY / max(1, medianH / 2)).toInt()
        }.thenBy { it.centerX })
    }

    private fun classify(c: Comp, w: Int, h: Int, px: (Int, Int) -> Int,
                         medianH: Int, narrowW: Int): DetectedObject {
        val cw = c.right - c.left; val ch = c.bottom - c.top
        // Rack: much wider than a bottle.
        if (cw > narrowW * 1.7 && cw > w * 0.17) {
            return DetectedObject(ObjectKind.RACK, c.left, c.top, c.right, c.bottom,
                note = "rack/medallions: never tap")
        }
        // Ad/reward mini bottle: much shorter than a real bottle.
        if (ch < medianH * 0.62) {
            return DetectedObject(ObjectKind.AD_BOTTLE, c.left, c.top, c.right, c.bottom,
                note = "small ad/reward bottle: NEVER tap")
        }
        if (cw > narrowW * 1.7) {
            return DetectedObject(ObjectKind.OTHER, c.left, c.top, c.right, c.bottom, note = "wide object")
        }
        // Interior statistics.
        var purple = 0; var gold = 0; var liquid = 0; var total = 0; var creamTag = 0; var tagPurple = 0
        var y = c.top + ch / 10
        while (y < c.bottom - ch / 20) {
            var x = c.left + cw / 5
            while (x < c.right - cw / 5) {
                val col = px(x, y)
                val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
                total++
                val id = Palette.match(r, g, b, 90.0)
                if (id == Palette.PURPLE) purple++
                if (id == 1) gold++ // yellow/gold tag
                if (saturation(r, g, b) > 0.35f && maxOf(r, g, b) > 70) liquid++
                x += 4
            }
            y += 4
        }
        // Cream tag at upper-right of neck (tagged bottle).
        var ty = c.top
        while (ty < c.top + ch / 4) {
            var tx = c.left + cw * 3 / 5
            while (tx < c.right) {
                val col = px(tx, ty)
                val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
                if (r > 195 && g > 170 && b > 130) creamTag++
                if (Palette.match(r, g, b, 90.0) == Palette.PURPLE) tagPurple++
                tx += 3
            }
            ty += 3
        }
        val purpleFrac = if (total == 0) 0f else purple.toFloat() / total
        val liquidFrac = if (total == 0) 0f else liquid.toFloat() / total

        // Covered sack: mostly purple fabric + gold "1" tag.
        if (purpleFrac > 0.38f && gold > 15) {
            return DetectedObject(ObjectKind.COVERED_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(List(cal.capacity) { UNKNOWN }, cal.capacity, locked = true),
                note = "covered sack (tag 1): locked until uncovered")
        }
        // Empty dark bottle.
        if (liquidFrac < 0.10f) {
            return DetectedObject(ObjectKind.EMPTY_BOTTLE, c.left, c.top, c.right, c.bottom,
                bottle = Bottle(emptyList(), cal.capacity), note = "empty")
        }
        val layers = sampleLayers(c, px)
        val tagged = creamTag > 25
        val onlyColor = if (tagged && tagPurple > 8) Palette.PURPLE else null
        return DetectedObject(ObjectKind.LIQUID_BOTTLE, c.left, c.top, c.right, c.bottom,
            bottle = Bottle(layers, cal.capacity, onlyColor = onlyColor),
            note = if (tagged) "tagged bottle onlyColor=$onlyColor" else "")
    }

    /** Sample layer colors bottom-to-top using per-row median RGB across the
     *  bottle interior (robust to the glossy highlight stripe). */
    private fun sampleLayers(c: Comp, px: (Int, Int) -> Int): List<Int> {
        val cw = c.right - c.left; val ch = c.bottom - c.top
        val x0 = c.left + cw / 4; val x1 = c.right - cw / 4
        // Liquid extent: rows whose median pixel is saturated liquid or gray "?".
        data class RowInfo(val y: Int, val r: Int, val g: Int, val b: Int, val kind: Int) // 0 none 1 liquid 2 gray
        val rows = ArrayList<RowInfo>()
        var y = c.top + ch / 12
        while (y < c.bottom - 4) {
            val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
            var x = x0
            while (x < x1) {
                val col = px(x, y)
                rs.add((col shr 16) and 0xFF); gs.add((col shr 8) and 0xFF); bs.add(col and 0xFF)
                x += 3
            }
            rs.sort(); gs.sort(); bs.sort()
            val r = rs[rs.size / 2]; val g = gs[gs.size / 2]; val b = bs[bs.size / 2]
            val sat = saturation(r, g, b); val v = maxOf(r, g, b)
            val kind = when {
                sat > 0.32f && v > 60 -> 1
                sat < 0.18f && v in 70..215 -> 2
                else -> 0
            }
            rows.add(RowInfo(y, r, g, b, kind))
            y += 3
        }
        val liquidRows = rows.filter { it.kind != 0 }
        if (liquidRows.isEmpty()) return emptyList()
        val topY = liquidRows.first().y; val bottomY = liquidRows.last().y
        val extent = max(1, bottomY - topY)
        // Full bottle extent ~ ch*0.82; layer count from extent ratio.
        val fullExtent = ch * 0.82f
        val count = max(1, min(cal.capacity,
            Math.round(cal.capacity * extent / fullExtent)))
        val layers = ArrayList<Int>()
        for (i in 0 until count) {
            // Band i from bottom.
            val bandTop = bottomY - extent * (i + 1) / count
            val bandBottom = bottomY - extent * i / count
            val band = liquidRows.filter { it.y in bandTop..bandBottom }
            if (band.isEmpty()) { layers.add(UNKNOWN); continue }
            val grayFrac = band.count { it.kind == 2 }.toFloat() / band.size
            if (grayFrac > 0.6f) { layers.add(UNKNOWN); continue }
            val rs = band.map { it.r }.sorted(); val gs = band.map { it.g }.sorted(); val bs = band.map { it.b }.sorted()
            val id = Palette.match(rs[rs.size / 2], gs[gs.size / 2], bs[bs.size / 2])
            layers.add(if (id == -2) UNKNOWN else id)
        }
        return layers
    }

    private fun isForeground(argb: Int): Boolean {
        val r = (argb shr 16) and 0xFF; val g = (argb shr 8) and 0xFF; val b = argb and 0xFF
        // Background is dark navy ~ (8,12,55). Foreground = far from it, or
        // saturated/bright enough to be liquid, glass outline, rack, sack.
        val d = Palette.dist(r, g, b, 8, 12, 55)
        return d > 65 || (saturation(r, g, b) > 0.35f && maxOf(r, g, b) > 60)
    }

    private fun saturation(r: Int, g: Int, b: Int): Float {
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        return if (mx == 0) 0f else (mx - mn).toFloat() / mx
    }

    companion object {
        private val DIRS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    }
}
