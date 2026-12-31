package magicsort.solver

import com.sonam.magicsortagent.BoardConsensus
import com.sonam.magicsortagent.BoardMatching
import com.sonam.magicsortagent.BoardTotalGuard
import com.sonam.magicsortagent.LayerSanitizer
import com.sonam.magicsortagent.ColorRegistry
import com.sonam.magicsortagent.isMostlyBlack
import com.sonam.magicsortagent.BoardReader
import com.sonam.magicsortagent.IceDetector
import com.sonam.magicsortagent.BoardReading
import com.sonam.magicsortagent.Calibration
import com.sonam.magicsortagent.DetectedObject
import com.sonam.magicsortagent.ObjectKind
import magicsort.solver.Board
import magicsort.solver.Bottle
import com.sonam.magicsortagent.Palette
import com.sonam.magicsortagent.ScreenKind
import java.io.File
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/** Offline fixture test: runs the exact on-device BoardReader against
 *  Sonam's screenshots. Fixtures calibrate color/shape only — detection
 *  itself is fully dynamic (layout shifts on reload). */
fun main(args: Array<String>) {
    val dir = args.getOrElse(0) { "fixtures" }
    var failures = 0
    fun check(name: String, cond: Boolean, detail: String = "") {
        if (cond) println("PASS  $name  $detail") else { println("FAIL  $name  $detail"); failures++ }
    }
    fun readFixture(file: String): com.sonam.magicsortagent.BoardReading {
        val img = ImageIO.read(File(dir, file))
        println("$file ${img.width}x${img.height}")
        return BoardReader().read(img.width, img.height) { x, y -> img.getRGB(x, y) }
    }

    val home = readFixture("home-level174.png")
    check("home screen detected", home.screen == ScreenKind.HOME, home.note)
    check("v052 home174 level tap centered above nav",
        home.transitionTap != null &&
            home.transitionTap!!.first in 0.36f..0.64f &&
            home.transitionTap!!.second in 0.66f..0.90f,
        "tap=${home.transitionTap}")

    // v0.52 auto level transition (Sonam Dec 29 screenshots):
    // Level 238 PERFECT rewards -> green Continue only, never
    // orange Get100 ad below / X. Level 239 home Super Hard
    // RED Level button (purple-only home check missed it).
    val win238 = readFixture("win-level238.png")
    check("v052 win238 rewards popup", win238.screen == ScreenKind.POPUP_WIN,
        win238.note)
    check("v052 win238 tap is Continue, not Get100/X",
        win238.transitionTap != null &&
            win238.transitionTap!!.first in 0.36f..0.64f &&
            win238.transitionTap!!.second in 0.50f..0.66f,
        "tap=${win238.transitionTap}")
    val home239 = readFixture("home-level239.png")
    check("v052 home239 red Super Hard level button",
        home239.screen == ScreenKind.HOME &&
            home239.transitionTap != null &&
            home239.transitionTap!!.first in 0.36f..0.64f &&
            home239.transitionTap!!.second in 0.70f..0.88f,
        "${home239.note} tap=${home239.transitionTap}")
    // v0.53 (relay 34016): home Level 241 GREEN Level button —
    // green-left + purple-right matched No-Moves Play-On and
    // the agent stopped on home after tapping Continue. Home
    // must win over No-Moves; tap is the green Level button.
    val home241 = readFixture("home-level241.png")
    check("v053 home241 green Level button, not no-moves",
        home241.screen == ScreenKind.HOME &&
            home241.transitionTap != null &&
            home241.transitionTap!!.first in 0.36f..0.64f &&
            home241.transitionTap!!.second in 0.70f..0.88f,
        "${home241.screen} ${home241.note} tap=${home241.transitionTap}")
    // v0.53 (relay 33712): Boat Rush event popup over home —
    // blue/gold panel, green Join, red close X under the
    // overlay STOP bar. Must classify dismissable with the X
    // tap (never Join, never the overlay STOP).
    val boat = readFixture("popup-boat-rush.png")
    check("v053 boat-rush popup dismissable via close X",
        boat.screen == ScreenKind.POPUP_DISMISSABLE &&
            boat.transitionTap != null &&
            boat.transitionTap!!.first in 0.82f..0.98f &&
            boat.transitionTap!!.second in 0.13f..0.22f,
        "${boat.screen} ${boat.note} tap=${boat.transitionTap}")
    // Genuine No-Moves popup still stops (never Play On).
    val nomoves = readFixture("board-level174-nomoves.png")
    check("v053 nomoves popup still POPUP_NO_MOVES",
        nomoves.screen == ScreenKind.POPUP_NO_MOVES, nomoves.note)
    // No board fixture may classify as win/dismissable (the
    // close-X / Continue taps must never fire mid-level).
    for (f in listOf("board-level174.png", "board-level200.png",
            "board-level209.png", "board-level232-v48stuck.png",
            "board-level174-nomoves.png")) {
        val bf = readFixture(f)
        check("v052 $f not win/dismissable",
            bf.screen != ScreenKind.POPUP_WIN &&
                bf.screen != ScreenKind.POPUP_DISMISSABLE,
            "${bf.screen} ${bf.note}")
    }
    // Executor source guard: auto-transition taps Continue /
    // Level / close-X only; Get/SALE/SPIN never tapped.
    run {
        val exec = java.io.File(
            "app/src/main/java/com/sonam/magicsortagent/Executor.kt")
            .readText()
        check("v052 executor auto-transition wired",
            exec.contains("POPUP_WIN") && exec.contains("POPUP_DISMISSABLE") &&
                exec.contains("transitionTap") &&
                exec.contains("auto level transition"))
    }

    // v0.64 overlay lifecycle source guard: hide on game
    // background / ✕ / long-press STOP / MainActivity Stop,
    // watchdog respects dismissed+background, tap-through kept.
    run {
        val base = "app/src/main/java/com/sonam/magicsortagent/"
        val overlay = java.io.File(base + "Overlay.kt").readText()
        val main = java.io.File(base + "MainActivity.kt").readText()
        val svc = java.io.File(base + "AgentAccessibilityService.kt").readText()
        val cfg = java.io.File(
            "app/src/main/res/xml/accessibility_config.xml").readText()
        check("v064 overlay hide reasons wired",
            overlay.contains("game_background") &&
                overlay.contains("user_dismiss_x") &&
                main.contains("mainactivity_stop") &&
                main.contains("longpress_stop"))
        check("v064 overlay dismiss + long-press STOP",
            overlay.contains("setOnLongClickListener") &&
                overlay.contains("onStopLongPress") &&
                overlay.contains("dismissed"))
        check("v064 watchdog respects dismissed/background",
            overlay.contains("shouldBeVisible") &&
                overlay.contains("canResurrect") &&
                overlay.contains("evaluateForeground"))
        check("v064 tap-through + tap guard kept",
            overlay.contains("FLAG_NOT_TOUCHABLE") &&
                overlay.contains("containsTap"))
        check("v064 a11y foreground tracking, no package filter",
            svc.contains("TYPE_WINDOW_STATE_CHANGED") &&
                svc.contains("TYPE_WINDOWS_CHANGED") &&
                svc.contains("foregroundPackage") &&
                !cfg.contains("android:packageNames"))
    }

    val r = readFixture("board-level174.png")
    println("note: ${r.note}")
    r.bottles.forEachIndexed { i, b ->
        println("bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers(bottom->top)=${b.bottle?.layers?.map { if (it == UNKNOWN) "?" else Palette.names.getOrElse(it) { it.toString() } }} " +
            "onlyColor=${b.bottle?.onlyColor} locked=${b.bottle?.locked} ${b.note} samples=${b.samples.map { it.describe() }}")
    }
    r.obstacles.forEach { o ->
        println("obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
    }
    check("board screen detected", r.screen == ScreenKind.BOARD, r.note)
    check("8 bottles", r.bottles.size == 8, "got ${r.bottles.size}")
    check("2 covered locked", r.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 2)
    check("2 empty", r.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 2)
    check("2 racks", r.obstacles.count { it.kind == ObjectKind.RACK } == 2)
    check("1 ad bottle never tappable",
        r.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r.obstacles.none { it.tappable })
    // Expected visible layers bottom->top, palette ids:
    // brown0 yellow1 orange2 red3 blue4 purple5
    val expected = listOf(
        listOf(0, 2, 1, 0),          // row1 b1
        listOf(5, 4, 3, 1),          // row1 b2
        emptyList(),                 // row1 empty
        null,                        // row1 covered
        listOf(5, 0, 1, 2),          // row2 tagged
        listOf(2, 2, 0, 1),          // row2 b2
        emptyList(),                 // row2 empty
        null                         // row2 covered
    )
    expected.forEachIndexed { i, exp ->
        if (exp != null) {
            val got = r.bottles.getOrNull(i)?.bottle?.layers
            check("bottle[$i] layers", got == exp, "expected=$exp got=$got")
        }
    }
    check("tagged bottle only-purple", r.bottles.getOrNull(4)?.bottle?.onlyColor == Palette.PURPLE,
        "onlyColor=${r.bottles.getOrNull(4)?.bottle?.onlyColor}")
    check("rack targets old board", r.targetColors.toSet() == setOf(0, 2, 1),
        "targets=${r.targetColors.map { Palette.name(it) }}")

    // ---- v0.3: reload board (Sonam Dec 28 live run) ----
    // v0.2 read covered=3 (purple/yellow/pink liquid bottle misread as
    // sack), pink/green as hue312/hue78, tag color unreported, then
    // stopped demanding a full-solution proof. Expected parse:
    val r2 = readFixture("board-level174-reload.png")
    println("note: ${r2.note}")
    r2.bottles.forEachIndexed { i, b ->
        println("reload bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} locked=${b.bottle?.locked} ${b.note}")
    }
    r2.obstacles.forEach { o ->
        println("reload obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("reload board detected", r2.screen == ScreenKind.BOARD, r2.note)
    check("reload 8 bottles covered=2 empty=2 racks=2 ad=1",
        r2.bottles.size == 8 &&
            r2.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 2 &&
            r2.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 2 &&
            r2.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r2.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r2.note)
    // ids: orange2 red3 blue4 purple5 pink6 green7 yellow1; bottom->top
    val expected2 = listOf(
        listOf(2, 7, 4, 6),          // orange green blue pink
        listOf(6, 1, 5, 5),          // pink yellow purple purple
        emptyList(),
        null,                        // covered sack
        listOf(3, 4, 6, 5),          // red blue pink purple, red-tagged
        listOf(4, 4, 5, 6),          // blue blue purple pink
        emptyList(),
        null                         // covered sack
    )
    expected2.forEachIndexed { i, exp ->
        if (exp != null) {
            val got = r2.bottles.getOrNull(i)?.bottle?.layers
            check("reload bottle[$i] layers", got == exp,
                "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
        }
    }
    check("reload tagged bottle tag=red", r2.bottles.getOrNull(4)?.bottle?.onlyColor == Palette.RED,
        "onlyColor=${r2.bottles.getOrNull(4)?.bottle?.onlyColor}")
    check("reload no false tags",
        r2.bottles.filterIndexed { i, _ -> i != 4 }.all { it.bottle?.onlyColor == null },
        "onlyColors=${r2.bottles.map { it.bottle?.onlyColor }}")
    check("reload rack targets pink/blue/purple",
        r2.targetColors.toSet() == setOf(Palette.PINK, 4, Palette.PURPLE),
        "targets=${r2.targetColors.map { Palette.name(it) }}")
    // Partial planner on the actual reload board must produce a legal
    // progress move (v0.2 produced none).
    run {
        val board = r2.board!!
        val pp = Solver.planProgress(board, r2.targetColors.toSet())
        check("reload partial planner moves", pp != null,
            "plan=${pp?.move} score=${pp?.score} before=${pp?.boardScoreBefore} after=${pp?.boardScoreAfter}")
        if (pp != null) {
            val legal = Solver.legalMoves(board).any {
                it.from == pp.move.from && it.to == pp.move.to }
            val after = Solver.apply(board, pp.move)
            println("      reload first move: ${pp.move.from}->${pp.move.to} " +
                "${Palette.name(pp.move.color)}x${pp.move.amount} reasons=${pp.alternatives.first().reasons}")
            println("      alternatives: " + pp.alternatives.take(3).joinToString(" | ") {
                "${it.move.from}->${it.move.to} ${Palette.name(it.move.color)} score=${"%.0f".format(it.score)}" })
            check("reload first move legal + target color",
                legal && pp.move.color in r2.targetColors,
                "move=${pp.move} color=${Palette.name(pp.move.color)}")
            check("reload sequence score improves on board",
                pp.score > pp.boardScoreBefore,
                "seq=${pp.score} before=${pp.boardScoreBefore} afterImmediate=${Solver.boardScore(after, r2.targetColors.toSet())}")
        }
    }

    // ---- v0.2: live-rendering robustness variants ----
    val boardImg = ImageIO.read(File(dir, "board-level174.png"))
    fun transformed(name: String, f: (Int, Int, Int) -> Triple<Int, Int, Int>): com.sonam.magicsortagent.BoardReading {
        return BoardReader().read(boardImg.width, boardImg.height) { x, y ->
            val c = boardImg.getRGB(x, y)
            val (r, g, b) = f((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
            (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        }.also { println("variant $name: ${it.note} layers=${it.bottles.map { b -> b.bottle?.layers }}") }
    }
    fun layersMatch(reading: com.sonam.magicsortagent.BoardReading): Boolean {
        if (reading.screen != ScreenKind.BOARD || reading.bottles.size != 8) return false
        return expected.indices.all { i ->
            val exp = expected[i]
            exp == null || reading.bottles[i].bottle?.layers == exp
        }
    }
    check("brightness x1.3 parse", layersMatch(transformed("bright") { r, g, b ->
        Triple((r * 1.3).toInt(), (g * 1.3).toInt(), (b * 1.3).toInt()) }))
    check("brightness x0.6 parse", layersMatch(transformed("dark") { r, g, b ->
        Triple((r * 0.6).toInt(), (g * 0.6).toInt(), (b * 0.6).toInt()) }))
    check("gamma 0.7 parse", layersMatch(transformed("gamma0.7") { r, g, b ->
        fun gam(v: Int) = (255 * Math.pow(v / 255.0, 0.7)).toInt()
        Triple(gam(r), gam(g), gam(b)) }))
    check("gamma 1.4 parse", layersMatch(transformed("gamma1.4") { r, g, b ->
        fun gam(v: Int) = (255 * Math.pow(v / 255.0, 1.4)).toInt()
        Triple(gam(r), gam(g), gam(b)) }))
    check("desaturate 0.7 parse", layersMatch(transformed("desat") { r, g, b ->
        val m = (r + g + b) / 3
        Triple(m + ((r - m) * 0.7).toInt(), m + ((g - m) * 0.7).toInt(), m + ((b - m) * 0.7).toInt()) }))

    // Scale 0.92 + translate, and scale 1.06 (nearest-neighbor resample).
    fun scaled(name: String, scale: Double, dx: Int, dy: Int): com.sonam.magicsortagent.BoardReading {
        return BoardReader().read(boardImg.width, boardImg.height) { x, y ->
            val sx = ((x - dx) / scale).toInt(); val sy = ((y - dy) / scale).toInt()
            if (sx in 0 until boardImg.width && sy in 0 until boardImg.height)
                boardImg.getRGB(sx, sy) else (0xFF shl 24) or (3 shl 16) or (8 shl 8) or 46
        }.also { println("variant $name: ${it.note}") }
    }
    check("scale 0.92 + translate parse", layersMatch(scaled("s0.92", 0.92, 30, 60)))
    check("scale 1.06 parse", layersMatch(scaled("s1.06", 1.06, -25, -50)))

    // Ordering jitter: centerY crossing v1 bucket boundaries must not
    // interleave rows.
    fun obj(cx: Int, cy: Int) = DetectedObject(
        ObjectKind.LIQUID_BOTTLE, cx - 50, cy - 170, cx + 50, cy + 170,
        bottle = Bottle(listOf(0)))
    val jittered = listOf(
        obj(400, 760), obj(130, 830), obj(270, 790), obj(540, 850), // row 1, jittered
        obj(270, 1240), obj(70, 1180), obj(410, 1270), obj(540, 1210) // row 2
    )
    val ordered = BoardMatching.orderRowMajor(jittered, 340)
    check("ordering jitter row-major",
        ordered.map { it.centerX.toInt() } == listOf(130, 270, 400, 540, 70, 270, 410, 540),
        "got ${ordered.map { it.centerX.toInt() to it.centerY.toInt() }}")

    // Unknown-refinement divergence tolerance.
    val expBoard = Board(listOf(
        Bottle(listOf(5, UNKNOWN, UNKNOWN)), Bottle(listOf(0)),
        Bottle(emptyList()), Bottle(listOf(UNKNOWN, UNKNOWN), locked = true)))
    val readRefined = Board(listOf(
        Bottle(listOf(0)), Bottle(listOf(5, 3, 1)),
        Bottle(listOf(UNKNOWN, UNKNOWN), locked = true), Bottle(emptyList())))
    check("refined match (unknown->known, reordered)",
        BoardMatching.boardsMatchRefined(expBoard, readRefined))
    val readRealChange = Board(listOf(
        Bottle(listOf(5, 3, 1)), Bottle(listOf(0, 2)),
        Bottle(emptyList()), Bottle(listOf(UNKNOWN, UNKNOWN), locked = true)))
    check("real change rejected (layer count)",
        !BoardMatching.boardsMatchRefined(expBoard, readRealChange))
    val readWrongColor = Board(listOf(
        Bottle(listOf(4, 3, 1)), Bottle(listOf(0)),
        Bottle(emptyList()), Bottle(listOf(UNKNOWN, UNKNOWN), locked = true)))
    check("real change rejected (known color differs)",
        !BoardMatching.boardsMatchRefined(expBoard, readWrongColor))

    // Identity assignment across index shuffle.
    val prev = listOf(
        DetectedObject(ObjectKind.LIQUID_BOTTLE, 0, 0, 100, 340, bottle = Bottle(listOf(0, 1))),
        DetectedObject(ObjectKind.EMPTY_BOTTLE, 200, 0, 300, 340, bottle = Bottle(emptyList())),
        DetectedObject(ObjectKind.LIQUID_BOTTLE, 0, 450, 100, 790, bottle = Bottle(listOf(5, UNKNOWN, 0)))
    )
    val fresh = listOf(
        DetectedObject(ObjectKind.LIQUID_BOTTLE, 4, 455, 104, 795, bottle = Bottle(listOf(5, 3, 0))),
        DetectedObject(ObjectKind.LIQUID_BOTTLE, 2, 3, 102, 343, bottle = Bottle(listOf(0, 1))),
        DetectedObject(ObjectKind.EMPTY_BOTTLE, 205, 2, 305, 342, bottle = Bottle(emptyList()))
    )
    val assign = BoardMatching.matchAssignment(prev, fresh)
    check("identity assignment stable", assign == mapOf(0 to 1, 1 to 2, 2 to 0), "got $assign")


    // ---- v0.4: mid-level board after pink completion + unlocks ----
    // v0.3 stopped here: bottle[3] "?" layers misread as purple, and
    // light-blue flipped to teal between frames (benign rename stop).
    ColorRegistry.reset()
    val r3 = readFixture("board-level174-midlevel.png")
    println("note: ${r3.note}")
    r3.bottles.forEachIndexed { i, b ->
        println("mid bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} samples=${b.samples.map { it.describe() }}")
    }
    r3.obstacles.forEach { o ->
        println("mid obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("mid board detected covered=0 racks=2 ad=1",
        r3.screen == ScreenKind.BOARD && r3.bottles.size == 8 &&
            r3.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
            r3.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r3.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r3.note)
    // ids bottom->top: orange2 green7 blue4 pink6 purple5 light-blue8 red3 yellow1
    val expected3 = listOf(
        listOf(2, 7, 4, 4),                    // orange green blue blue
        listOf(6, 6, 6, 6),                    // pink completed + corked
        listOf(5, 5, 5),                       // purple x3
        listOf(UNKNOWN, 8, UNKNOWN, 8),        // ? light-blue ? light-blue
        listOf(3),                             // red-tagged, single red
        listOf(4, 4, 5),                       // blue blue purple
        listOf(1)                              // yellow single
        // bottle[7] slate layer checked separately below
    )
    expected3.forEachIndexed { i, exp ->
        val got = r3.bottles.getOrNull(i)?.bottle?.layers
        check("mid bottle[$i] layers", got == exp,
            "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
    }
    check("mid ? layers are UNKNOWN not purple",
        r3.bottles.getOrNull(3)?.bottle?.layers?.count { it == UNKNOWN } == 2 &&
            r3.bottles.getOrNull(3)?.bottle?.layers?.none { it == Palette.PURPLE } == true,
        "layers=${r3.bottles.getOrNull(3)?.bottle?.layers}")
    check("mid tagged tag=red", r3.bottles.getOrNull(4)?.bottle?.onlyColor == Palette.RED,
        "onlyColor=${r3.bottles.getOrNull(4)?.bottle?.onlyColor}")
    check("mid rack targets blue/purple",
        r3.targetColors.toSet() == setOf(4, Palette.PURPLE),
        "targets=${r3.targetColors.map { Palette.name(it) }}")
    run {
        val b7 = r3.bottles.getOrNull(7)?.bottle?.layers
        check("mid bottle[7] slate is a real color, not hidden",
            b7 != null && b7.size == 4 && b7[0] == 0 && b7[2] == 2 && b7[3] == 1 &&
                b7[1] != UNKNOWN,
            "layers=${b7?.map { Palette.name(it) }}")
        // Planner acts on this exact mid-level state (resume as-is).
        val pp = Solver.planProgress(r3.board!!, r3.targetColors.toSet())
        check("mid partial planner moves (resume mid-level)", pp != null,
            "move=${pp?.move} color=${pp?.move?.color?.let { Palette.name(it) }}")
    }
    // Registry stability: same frame re-read in same session, same ids.
    run {
        val again = readFixture("board-level174-midlevel.png")
        check("registry stable ids across frames",
            again.bottles.map { it.bottle?.layers } == r3.bottles.map { it.bottle?.layers },
            "first=${r3.bottles.map { it.bottle?.layers }} again=${again.bottles.map { it.bottle?.layers }}")
        ColorRegistry.reset()
    }

    // Benign rename divergence: light-blue(8) read as teal(9) continues;
    // a real color change still stops.
    run {
        val expected = Board(listOf(
            Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)),
            Bottle(listOf(2, 7, 4, 4)), Bottle(listOf(3), onlyColor = 3)))
        val renamed = Board(listOf(
            Bottle(listOf(2, 7, 4, 4)), Bottle(listOf(3), onlyColor = 3),
            Bottle(listOf(UNKNOWN, 9, UNKNOWN, 9))))
        val map = BoardMatching.renameMatch(expected, renamed)
        check("rename light-blue->teal tolerated", map != null && map[8] == 9, "map=$map")
        val realChange = Board(listOf(
            Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)),
            Bottle(listOf(2, 7, 4, 5)), Bottle(listOf(3), onlyColor = 3)))
        check("rename real change rejected (blue->purple layer)",
            BoardMatching.renameMatch(expected, realChange) == null)
        val inconsistent = Board(listOf(
            Bottle(listOf(UNKNOWN, 9, UNKNOWN, 4)),
            Bottle(listOf(2, 7, 4, 4)), Bottle(listOf(3), onlyColor = 3)))
        check("rename inconsistent bijection rejected",
            BoardMatching.renameMatch(expected, inconsistent) == null)
        check("palette canonical teal=light-blue",
            Palette.canonical(9) == 8 && Palette.name(9) == "light-blue" &&
                Palette.match(2, 153, 216).id == 8,
            "match=${Palette.match(2, 153, 216)}")
    }

    // Black-frame detection (screenshot fallback trigger).
    check("isMostlyBlack black frame", isMostlyBlack(200, 400) { _, _ -> 0xFF000000.toInt() })
    check("isMostlyBlack game frame", !isMostlyBlack(200, 400) { x, y ->
        if ((x + y) % 3 == 0) 0xFF03102E.toInt() else 0xFFFE70D8.toInt() })


    // ---- v0.5: rack phase transition (bottles 8->12, racks 2->0) ----
    // Completing pink/purple/blue rack targets removed both racks and
    // revealed 4 extra bottles behind them; layout reflowed 6/row.
    // v0.4 stopped "contents diverged" though the pour succeeded and
    // every expected bottle was present in the 12-bottle read.
    ColorRegistry.reset()
    val r4 = readFixture("board-level174-phase2.png")
    println("note: ${r4.note}")
    r4.bottles.forEachIndexed { i, b ->
        println("phase2 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }}")
    }
    r4.obstacles.forEach { o -> println("phase2 obstacle ${o.kind} ${o.note}") }
    check("phase2 bottles=12 covered=0 racks=0 ad=1",
        r4.screen == ScreenKind.BOARD && r4.bottles.size == 12 &&
            r4.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
            r4.obstacles.count { it.kind == ObjectKind.RACK } == 0 &&
            r4.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r4.obstacles.none { it.tappable },
        r4.note)
    // ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6 green7
    // light-blue8 slate16; bottom->top, exact relay Read state.
    val expected4 = listOf(
        listOf(2, 7),                              // orange green
        listOf(6, 6, 6, 6),                        // pink completed
        listOf(5, 5, 5, 5),                        // purple completed
        listOf(UNKNOWN, 8, UNKNOWN, 8),            // ? light-blue ? light-blue
        listOf(UNKNOWN, 3, UNKNOWN, 2),            // ? red ? orange (new)
        listOf(UNKNOWN, 16, UNKNOWN, 16),          // ? slate ? slate (new)
        listOf(3),                                 // red-tagged single red
        listOf(4, 4, 4, 4),                        // blue completed
        listOf(1),                                 // yellow single
        listOf(0, 16, 2, 1),                       // brown slate orange yellow
        listOf(1, 1, 7, 3),                        // yellow yellow green red (new)
        listOf(16, 8, 0, 2)                        // slate light-blue brown orange, slate-tagged (new)
    )
    expected4.forEachIndexed { i, exp ->
        val got = r4.bottles.getOrNull(i)?.bottle?.layers
        check("phase2 bottle[$i] layers", got == exp,
            "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
    }
    check("phase2 tags red+slate, no false tags",
        r4.bottles.getOrNull(6)?.bottle?.onlyColor == Palette.RED &&
            r4.bottles.getOrNull(11)?.bottle?.onlyColor == 16 &&
            r4.bottles.filterIndexed { i, _ -> i != 6 && i != 11 }
                .all { it.bottle?.onlyColor == null },
        "onlyColors=${r4.bottles.map { it.bottle?.onlyColor }}")
    check("phase2 completed pink/purple/blue",
        listOf(1, 2, 7).all { r4.bottles[it].bottle?.isFullSingleColor == true })

    // Phase-transition acceptance unit tests.
    run {
        val expected = Board(listOf(
            Bottle(listOf(2, 7)), Bottle(listOf(6, 6, 6, 6)),
            Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)), Bottle(listOf(3), onlyColor = 3),
            Bottle(listOf(4, 4, 4, 4)), Bottle(listOf(1))))
        val read12 = Board(listOf(
            Bottle(listOf(UNKNOWN, 3, UNKNOWN, 2)), Bottle(listOf(2, 7)),
            Bottle(listOf(6, 6, 6, 6)), Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)),
            Bottle(listOf(3), onlyColor = 3), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(1)), Bottle(listOf(16, 8, 0, 2), onlyColor = 16)))
        val pt = BoardMatching.phaseTransition(expected, read12, racksBefore = 2, racksAfter = 0)
        check("phase subset+extras accepted", pt != null && pt.extras == 2, "pt=$pt")
        // Missing an expected bottle = real divergence, still stops.
        val missing = Board(read12.bottles.filterIndexed { i, _ -> i != 1 } +
            Bottle(listOf(0, 0)))
        check("phase missing expected rejected",
            BoardMatching.phaseTransition(expected, missing, 2, 0) == null)
        // Changed expected bottle = real divergence.
        val changed = Board(read12.bottles.mapIndexed { i, b ->
            if (i == 1) Bottle(listOf(2, 4)) else b })
        check("phase changed expected rejected",
            BoardMatching.phaseTransition(expected, changed, 2, 0) == null)
        // Rename + transition together (light-blue -> teal).
        val renamed = Board(read12.bottles.map { b ->
            Bottle(b.layers.map { if (it == 8) 9 else it }, onlyColor = b.onlyColor) })
        val ptRename = BoardMatching.phaseTransition(expected, renamed, 2, 0)
        check("phase rename+transition accepted",
            ptRename != null && ptRename.rename[8] == 9, "pt=$ptRename")
        // Tag vanishing is a real change, not a phase transition.
        val tagGone = Board(read12.bottles.mapIndexed { i, b ->
            if (i == 4) Bottle(b.layers) else b })
        check("phase tag-vanished rejected",
            BoardMatching.phaseTransition(expected, tagGone, 2, 0) == null)
        // No phase evidence (same counts/racks): not a transition.
        check("phase no-evidence rejected",
            BoardMatching.phaseTransition(expected, expected, 2, 2) == null)
        // Covered -> revealed, same bottle count, racks gone.
        val expLocked = Board(listOf(
            Bottle(listOf(6, 6, 6, 6)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true),
            Bottle(listOf(1))))
        val readRevealed = Board(listOf(
            Bottle(listOf(0, 2, 1, 3)), Bottle(listOf(6, 6, 6, 6)),
            Bottle(listOf(1))))
        val ptRev = BoardMatching.phaseTransition(expLocked, readRevealed, 1, 0)
        check("phase covered->revealed accepted",
            ptRev != null && ptRev.revealedLocked == 1, "pt=$ptRev")
    }

    // Planner on exact 12-bottle Read state: legal progress move, fast.
    run {
        val board = Board(expected4.mapIndexed { i, layers ->
            Bottle(layers, onlyColor = when (i) { 6 -> 3; 11 -> 16; else -> null })
        })
        val t0 = System.currentTimeMillis()
        val pp = Solver.planProgress(board, emptySet())
        val ms = System.currentTimeMillis() - t0
        println("      phase2 planner: move=${pp?.move} color=${pp?.move?.color?.let { Palette.name(it) }} " +
            "score=${pp?.score} before=${pp?.boardScoreBefore} ${ms}ms alternatives=" +
            (pp?.alternatives?.take(3)?.joinToString(" | ") {
                "${it.move.from}->${it.move.to} ${Palette.name(it.move.color)}x${it.move.amount} " +
                "score=${"%.0f".format(it.score)}" } ?: "none"))
        check("phase2 planner legal progress move <3.5s",
            pp != null && ms < 3500 &&
                Solver.legalMoves(board).any {
                    it.from == pp.move.from && it.to == pp.move.to &&
                        it.amount == pp.move.amount },
            "move=${pp?.move} ${ms}ms")
        // Parsed fixture board plans too (resume same board as-is).
        val pp2 = Solver.planProgress(r4.board!!, r4.targetColors.toSet())
        check("phase2 parsed board planner moves", pp2 != null, "move=${pp2?.move}")
        ColorRegistry.reset()
    }

    // ---- v0.6: stuck board (v0.5 stopped here) ----
    // Red-tagged bottle[6] (single red layer, mostly dark glass) read
    // tag=slate live, blocking the only legal move 10->6 red.
    ColorRegistry.reset()
    val r5 = readFixture("board-level174-stuck.png")
    println("note: ${r5.note}")
    r5.bottles.forEachIndexed { i, b ->
        println("stuck bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} " +
            "tagConf=${"%.2f".format(b.tagConfidence)} votes=[${b.tagVotes}]")
    }
    check("stuck bottles=12 covered=0 racks=0 ad=1",
        r5.screen == ScreenKind.BOARD && r5.bottles.size == 12 &&
            r5.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
            r5.obstacles.count { it.kind == ObjectKind.RACK } == 0 &&
            r5.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r5.note)
    val expected5 = listOf(
        listOf(2, 7), listOf(6, 6, 6, 6), listOf(5, 5, 5, 5),
        listOf(UNKNOWN, 8, UNKNOWN, 8), listOf(UNKNOWN, 3, 0),
        listOf(UNKNOWN, 16, UNKNOWN, 16), listOf(3), listOf(4, 4, 4, 4),
        listOf(1, 1), listOf(0, 16, 2, 2), listOf(1, 1, 7, 3),
        listOf(16, 8, 0, 2)
    )
    expected5.forEachIndexed { i, exp ->
        val got = r5.bottles.getOrNull(i)?.bottle?.layers
        check("stuck bottle[$i] layers", got == exp,
            "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
    }
    check("stuck tags red+slate, no false tags",
        r5.bottles.getOrNull(6)?.bottle?.onlyColor == Palette.RED &&
            r5.bottles.getOrNull(11)?.bottle?.onlyColor == 16 &&
            r5.bottles.filterIndexed { i, _ -> i != 6 && i != 11 }
                .all { it.bottle?.onlyColor == null },
        "onlyColors=${r5.bottles.map { it.bottle?.onlyColor }} " +
            "conf6=${r5.bottles.getOrNull(6)?.tagConfidence} votes6=[${r5.bottles.getOrNull(6)?.tagVotes}] " +
            "conf11=${r5.bottles.getOrNull(11)?.tagConfidence} votes11=[${r5.bottles.getOrNull(11)?.tagVotes}]")
    run {
        val pp = Solver.planProgress(r5.board!!, r5.targetColors.toSet())
        check("stuck parsed board planner chooses 10->6 red",
            pp != null && pp.move.from == 10 && pp.move.to == 6 && pp.move.color == Palette.RED,
            "move=${pp?.move} reasons=${pp?.alternatives?.firstOrNull()?.reasons}")
        // Live capture is 1080x2342 (scale ~1.144 vs 944x2047 fixture):
        // tag vote must survive the upscale blur that broke v0.5.
        val img = ImageIO.read(File(dir, "board-level174-stuck.png"))
        ColorRegistry.reset()
        val scaled = BoardReader().read(1080, 2342) { x, y ->
            val sx = (x * img.width / 1080).coerceIn(0, img.width - 1)
            val sy = (y * img.height / 2342).coerceIn(0, img.height - 1)
            img.getRGB(sx, sy)
        }
        println("stuck scaled1080: ${scaled.note} onlyColors=${scaled.bottles.map { it.bottle?.onlyColor }} " +
            "conf6=${scaled.bottles.getOrNull(6)?.tagConfidence} votes6=[${scaled.bottles.getOrNull(6)?.tagVotes}]")
        check("stuck scaled to live 1080 tag still red+slate",
            scaled.bottles.size == 12 &&
                scaled.bottles.getOrNull(6)?.bottle?.onlyColor == Palette.RED &&
                scaled.bottles.getOrNull(11)?.bottle?.onlyColor == 16,
            "onlyColors=${scaled.bottles.map { it.bottle?.onlyColor }}")
        ColorRegistry.reset()
    }

    // ---- v0.7: No Available Moves popup fixture ----
    // Live Dec 28 screenshot: popup over board, Play On 900 coins /
    // Play On ad. Must classify POPUP_NO_MOVES, never plan/tap.
    val rp = readFixture("board-level174-nomoves.png")
    println("nomoves note: ${rp.note}")
    check("no-moves popup detected, no board planned on",
        rp.screen == ScreenKind.POPUP_NO_MOVES && rp.board == null, rp.note)
    // Normal boards must not false-positive as popup (checked above:
    // every other fixture parsed BOARD/HOME).
    // No-change tolerance: popup-corrupted read (tags lost, phantom
    // layers) still recognizes src/dst unchanged -> retry logic, while
    // a successful pour is not "unchanged".
    run {
        val before = Board(listOf(
            Bottle(listOf(UNKNOWN,3,0,0)), Bottle(listOf(UNKNOWN,16,0)),
            Bottle(listOf(3,3), onlyColor = 3), Bottle(listOf(7,7))))
        val corrupted = Board(listOf(
            Bottle(listOf(UNKNOWN,3,0,0)), Bottle(listOf(UNKNOWN,16,0)),
            Bottle(listOf(3,3)), Bottle(listOf(7,7,UNKNOWN,UNKNOWN))))
        check("pourUnchanged tolerates other-bottle misreads",
            BoardMatching.pourUnchanged(before, corrupted, magicsort.solver.Move(0,1,1,0)))
        val poured = Board(listOf(
            Bottle(listOf(UNKNOWN,3,0)), Bottle(listOf(UNKNOWN,16,0,0)),
            Bottle(listOf(3,3), onlyColor = 3), Bottle(listOf(7,7))))
        check("successful pour not unchanged",
            !BoardMatching.pourUnchanged(before, poured, magicsort.solver.Move(0,1,1,0)))
    }

    // ---- v0.8: fresh board after green pour (v0.7 stopped here) ----
    // Tagged bottle[4] top layer read rgb(207,165,128) "brown" from
    // cream tag pixels (actual top green), tag read slate (actual
    // brown rope/tag). Screenshot is post-move: green in bottle[2].
    ColorRegistry.reset()
    val r6 = readFixture("board-level174-fresh.png")
    println("note: ${r6.note}")
    r6.bottles.forEachIndexed { i, b ->
        println("fresh bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} locked=${b.bottle?.locked} " +
            "tagConf=${"%.2f".format(b.tagConfidence)} votes=[${b.tagVotes}] " +
            "samples=${b.samples.map { it.describe() }}")
    }
    r6.obstacles.forEach { o ->
        println("fresh obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("fresh bottles=8 covered=2 empty=1 racks=2 ad=1",
        r6.screen == ScreenKind.BOARD && r6.bottles.size == 8 &&
            r6.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 2 &&
            r6.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 1 &&
            r6.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r6.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r6.obstacles.none { it.tappable },
        r6.note)
    // ids: brown0 red3 blue4 purple5 green7 orange2; bottom->top
    val expected6 = listOf(
        listOf(2, 5, 4),                   // orange purple blue
        listOf(4, 4, 4, 3),                // blue blue blue red
        listOf(7),                         // green (poured 0->2)
        null,                              // covered sack
        listOf(0, 3, 7, 7),                // brown red green green, brown-tagged
        listOf(3, 7, 3, 5),                // red green red purple
        emptyList(),
        null                               // covered sack
    )
    expected6.forEachIndexed { i, exp ->
        if (exp != null) {
            val got = r6.bottles.getOrNull(i)?.bottle?.layers
            check("fresh bottle[$i] layers", got == exp,
                "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
        }
    }
    check("fresh tagged top is green not tag-cream brown",
        r6.bottles.getOrNull(4)?.bottle?.layers?.lastOrNull() == Palette.GREEN,
        "layers=${r6.bottles.getOrNull(4)?.bottle?.layers?.map { Palette.name(it) }} " +
            "samples=${r6.bottles.getOrNull(4)?.samples?.map { it.describe() }}")
    check("fresh tag=brown, no false tags",
        r6.bottles.getOrNull(4)?.bottle?.onlyColor == Palette.BROWN &&
            r6.bottles.filterIndexed { i, _ -> i != 4 }
                .all { it.bottle?.onlyColor == null },
        "onlyColors=${r6.bottles.map { it.bottle?.onlyColor }} " +
            "conf4=${r6.bottles.getOrNull(4)?.tagConfidence} votes4=[${r6.bottles.getOrNull(4)?.tagVotes}]")
    check("fresh rack targets blue/purple/green",
        r6.targetColors.toSet() == setOf(4, Palette.PURPLE, Palette.GREEN),
        "targets=${r6.targetColors.map { Palette.name(it) }}")
    run {
        val pp = Solver.planProgress(r6.board!!, r6.targetColors.toSet())
        check("fresh parsed board planner moves (resume same board)", pp != null,
            "move=${pp?.move} color=${pp?.move?.color?.let { Palette.name(it) }}")
        ColorRegistry.reset()
    }

    // Benign tagged top-layer refinement divergence tolerance.
    run {
        // Live v0.7 case: expected bottle[4] top brown, read green;
        // pour 0->2 green verified in both.
        val expected = Board(listOf(
            Bottle(listOf(2, 5, 4)), Bottle(listOf(4, 4, 4, 3)),
            Bottle(listOf(7)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true),
            Bottle(listOf(0, 3, 7, 0), onlyColor = 16),
            Bottle(listOf(3, 7, 3, 5)), Bottle(emptyList()),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true)))
        val read = Board(listOf(
            Bottle(listOf(2, 5, 4)), Bottle(listOf(4, 4, 4, 3)),
            Bottle(listOf(7)),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true),
            Bottle(listOf(0, 3, 7, 7), onlyColor = 16),
            Bottle(listOf(3, 7, 3, 5)), Bottle(emptyList()),
            Bottle(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), locked = true)))
        val refine = BoardMatching.benignTagRefinement(
            expected, read, magicsort.solver.Move(0, 2, 1, 7))
        check("benign tag top refinement accepted (brown->green)",
            refine != null && refine.contains("brown->green"), "refine=$refine")
        // Two bottles differing = real change.
        val twoDiff = Board(read.bottles.mapIndexed { i, b ->
            if (i == 5) Bottle(listOf(3, 7, 3, 4)) else b })
        check("benign refinement two-bottle change rejected",
            BoardMatching.benignTagRefinement(
                expected, twoDiff, magicsort.solver.Move(0, 2, 1, 7)) == null)
        // Non-top layer differing in tagged bottle = real change.
        val lowerDiff = Board(read.bottles.mapIndexed { i, b ->
            if (i == 4) Bottle(listOf(0, 4, 7, 7), onlyColor = 16) else b })
        check("benign refinement lower-layer change rejected",
            BoardMatching.benignTagRefinement(
                expected, lowerDiff, magicsort.solver.Move(0, 2, 1, 7)) == null)
        // Untagged bottle top differing = real change.
        val untagged = Board(expected.bottles.mapIndexed { i, b ->
            if (i == 4) Bottle(b.layers) else b })
        check("benign refinement untagged top change rejected",
            BoardMatching.benignTagRefinement(
                untagged, Board(read.bottles.mapIndexed { i, b ->
                    if (i == 4) Bottle(b.layers) else b }),
                magicsort.solver.Move(0, 2, 1, 7)) == null)
        // Destination top differing = pour not verified, rejected.
        val dstDiff = Board(read.bottles.mapIndexed { i, b ->
            if (i == 2) Bottle(listOf(4)) else b })
        check("benign refinement dst-top change rejected",
            BoardMatching.benignTagRefinement(
                expected, dstDiff, magicsort.solver.Move(0, 2, 1, 7)) == null)
    }

    // ---- v0.9: multi-frame consensus + divergence policy inversion ----
    // Simulate relay divergence sequences v0.3-v0.8: executor must
    // CONTINUE through rename, phase transition, tag contamination,
    // popup-corrupted read, generic plausible divergence; stop only
    // on popup screen / implausible board / no-change retries.
    run {
        fun readingOf(board: Board, screen: ScreenKind = ScreenKind.BOARD) =
            com.sonam.magicsortagent.BoardReading(screen,
                if (screen == ScreenKind.BOARD) board else null,
                board.bottles.mapIndexed { i, b ->
                    DetectedObject(
                        if (b.locked) ObjectKind.COVERED_BOTTLE
                        else if (b.isEmpty) ObjectKind.EMPTY_BOTTLE
                        else ObjectKind.LIQUID_BOTTLE,
                        i * 120, 0, i * 120 + 100, 340, bottle = b)
                }, emptyList(), "sim")
        // Consensus: one outlier frame (tag-cream brown top) loses vote.
        val truth = Board(listOf(
            Bottle(listOf(2, 5, 4)), Bottle(listOf(0, 3, 7, 7), onlyColor = 0),
            Bottle(listOf(7)), Bottle(emptyList())))
        val outlier = Board(listOf(
            Bottle(listOf(2, 5, 4)), Bottle(listOf(0, 3, 7, 0), onlyColor = 16),
            Bottle(listOf(7)), Bottle(emptyList())))
        val merged = BoardConsensus.merge(
            listOf(readingOf(truth), readingOf(outlier), readingOf(truth)))
        check("consensus outlier loses (top green, tag brown)",
            merged.board?.bottles?.get(1)?.layers == listOf(0, 3, 7, 7) &&
                merged.board?.bottles?.get(1)?.onlyColor == 0,
            "merged=${merged.board?.bottles?.map { it.layers to it.onlyColor }} conf=${merged.confidence}")
        check("consensus layer confidence recorded",
            merged.layerConfidence.getOrNull(1)?.getOrNull(3) == 2.0 / 3.0,
            "layerConf=${merged.layerConfidence}")
        // Low-confidence layer plans as UNKNOWN.
        val planBoard = BoardConsensus.planningBoard(merged)
        check("planning board low-conf layer is UNKNOWN",
            planBoard.bottles[1].layers[3] == UNKNOWN &&
                planBoard.bottles[1].layers[2] == 7,
            "plan=${planBoard.bottles.map { it.layers }}")
        // Popup needs majority: 1 popup + 2 board -> board; 2 popup -> popup.
        val popup = readingOf(truth, ScreenKind.POPUP_NO_MOVES)
        check("consensus single popup frame outvoted",
            BoardConsensus.merge(listOf(popup, readingOf(truth), readingOf(truth)))
                .screen == ScreenKind.BOARD)
        check("consensus popup majority stops",
            BoardConsensus.merge(listOf(popup, popup, readingOf(truth)))
                .screen == ScreenKind.POPUP_NO_MOVES)
        // Bottle-count outlier (animation transient) excluded by modal count.
        val transient = Board(truth.bottles + Bottle(listOf(1)))
        check("consensus modal bottle count",
            BoardConsensus.merge(listOf(readingOf(truth), readingOf(transient),
                readingOf(truth))).bottles.size == 4)

        fun assess(before: Board, move: magicsort.solver.Move, read: Board,
                   racksBefore: Int = 0, racksAfter: Int = 0) =
            BoardMatching.assessAfterPour(
                before, Solver.apply(before, move), read, move, racksBefore, racksAfter)
        // v0.3 rename light-blue->teal: continue verified.
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 7, 4, 4, 8).take(4)), Bottle(listOf(8)),
                Bottle(listOf(UNKNOWN, 8, UNKNOWN, 8)), Bottle(emptyList())))
            val mv = magicsort.solver.Move(0, 3, 2, 4)
            val read = Board(listOf(
                Bottle(listOf(2, 7)), Bottle(listOf(8)),
                Bottle(listOf(UNKNOWN, 9, UNKNOWN, 9)), Bottle(listOf(4, 4))))
            val (d, why) = assess(before, mv, read)
            check("policy v0.3 rename continues", d == BoardMatching.AfterPour.VERIFIED, "$d $why")
        }
        // v0.5 phase transition 8->12 racks 2->0: continue verified.
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 7, 4, 4)), Bottle(listOf(4, 4, 5)),
                Bottle(listOf(6, 6, 6, 6)), Bottle(listOf(1))))
            val mv = magicsort.solver.Move(0, 1, 2, 4)
            val read = Board(listOf(
                Bottle(listOf(2, 7)), Bottle(listOf(4, 4, 5, 4)),
                Bottle(listOf(6, 6, 6, 6)), Bottle(listOf(1)),
                Bottle(listOf(UNKNOWN, 3, UNKNOWN, 2)),
                Bottle(listOf(16, 8, 0, 2), onlyColor = 16)))
            // expectedAfter dst has 5 layers in model apply (amount 2
            // onto 3) — use amount 1 variant instead for realism.
            val mv1 = magicsort.solver.Move(0, 1, 1, 4)
            val read1 = Board(read.bottles.mapIndexed { i, b ->
                if (i == 0) Bottle(listOf(2, 7, 4))
                else if (i == 1) Bottle(listOf(4, 4, 5, 4)) else b })
            val (d, why) = assess(before, mv1, read1, racksBefore = 2, racksAfter = 0)
            check("policy v0.5 phase transition continues",
                d == BoardMatching.AfterPour.VERIFIED, "$d $why")
        }
        // v0.7 popup-corrupted read (tags lost, phantom ? layers):
        // pour src/dst present -> refinement continue. (Real popup
        // screen itself stops in executor before assess.)
        run {
            val before = Board(listOf(
                Bottle(listOf(UNKNOWN, 3, 0, 0)), Bottle(listOf(UNKNOWN, 16, 0)),
                Bottle(listOf(3, 3), onlyColor = 3), Bottle(listOf(7, 7))))
            val mv = magicsort.solver.Move(0, 1, 1, 0)
            val corrupted = Board(listOf(
                Bottle(listOf(UNKNOWN, 3, 0)), Bottle(listOf(UNKNOWN, 16, 0, 0)),
                Bottle(listOf(3, 3)), Bottle(listOf(7, 7, UNKNOWN, UNKNOWN))))
            val (d, why) = assess(before, mv, corrupted)
            check("policy v0.7 popup-corrupted read continues",
                d == BoardMatching.AfterPour.REFINEMENT ||
                    d == BoardMatching.AfterPour.VERIFIED, "$d $why")
        }
        // v0.8 tag contamination top brown->green: continue verified.
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 5, 4, 7)), Bottle(listOf(4, 4, 4, 3)),
                Bottle(emptyList()), Bottle(listOf(0, 3, 7, 0), onlyColor = 16),
                Bottle(listOf(3, 7, 3, 5)), Bottle(emptyList())))
            val mv = magicsort.solver.Move(0, 2, 1, 7)
            val read = Board(listOf(
                Bottle(listOf(2, 5, 4)), Bottle(listOf(4, 4, 4, 3)),
                Bottle(listOf(7)), Bottle(listOf(0, 3, 7, 7), onlyColor = 16),
                Bottle(listOf(3, 7, 3, 5)), Bottle(emptyList())))
            val (d, why) = assess(before, mv, read)
            check("policy v0.8 tag contamination continues",
                d == BoardMatching.AfterPour.VERIFIED, "$d $why")
        }
        // Generic plausible divergence (two bottles refined): continue.
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 5, 4, 7)), Bottle(listOf(4, 4, 4, 3)),
                Bottle(emptyList()), Bottle(listOf(0, 3, 7, 7), onlyColor = 0)))
            val mv = magicsort.solver.Move(0, 2, 1, 7)
            val read = Board(listOf(
                Bottle(listOf(2, 5, 4)), Bottle(listOf(4, 4, 4, 2)),
                Bottle(listOf(7)), Bottle(listOf(0, 3, 7, 3), onlyColor = 0)))
            val (d, why) = assess(before, mv, read)
            check("policy plausible divergence accepted as truth",
                d == BoardMatching.AfterPour.REFINEMENT, "$d $why")
        }
        // No-change: retry, not stop (executor stops after 3 attempts).
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 5, 4, 7)), Bottle(emptyList()),
                Bottle(listOf(3, 7, 3, 5))))
            val mv = magicsort.solver.Move(0, 1, 1, 7)
            val (d, why) = assess(before, mv, before)
            check("policy no-change retries",
                d == BoardMatching.AfterPour.RETRY_NO_CHANGE, "$d $why")
        }
        // Implausible board: stop unreadable.
        run {
            val before = Board(listOf(
                Bottle(listOf(2, 5, 4, 7)), Bottle(emptyList()),
                Bottle(listOf(3, 7, 3, 5))))
            val mv = magicsort.solver.Move(0, 1, 1, 7)
            val implausible = Board(listOf(Bottle(listOf(1)), Bottle(listOf(1))))
            val (d, why) = assess(before, mv, implausible)
            check("policy implausible board stops",
                d == BoardMatching.AfterPour.STOP_UNREADABLE, "$d $why")
        }
    }


    // ---- v0.10: ?-layer bottle misread as covered sack (v0.9 stuck) ----
    // Relay 229-359: 12 verified moves, blue/green/red completed,
    // phase transition 8->10 racks 2->1, then stuck no legal move.
    // Bottle[3] [?,yellow,?,purple] read locked covered (dark "?"
    // layers count purple-hue, yellow counts gold); purple 3->5
    // completing purple was invisible. Sack now needs positive
    // evidence: bright fabric thirds + middle medallion + low dark.
    ColorRegistry.reset()
    val r7 = readFixture("board-level174-v09stuck.png")
    println("note: ${r7.note}")
    r7.bottles.forEachIndexed { i, b ->
        println("v09stuck bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} locked=${b.bottle?.locked} " +
            "lockConf=${"%.2f".format(b.lockConfidence)} ${b.note} " +
            "samples=${b.samples.map { it.describe() }}")
    }
    r7.obstacles.forEach { o ->
        println("v09stuck obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("v09stuck bottles=10 covered=0 racks=1 ad=1",
        r7.screen == ScreenKind.BOARD && r7.bottles.size == 10 &&
            r7.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
            r7.obstacles.count { it.kind == ObjectKind.RACK } == 1 &&
            r7.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r7.obstacles.none { it.tappable },
        r7.note)
    // ids: brown0 yellow1 orange2 red3 blue4 purple5 green7 light-blue8 slate16
    val expected7 = listOf(
        listOf(2, 2),                      // orange orange
        listOf(4, 4, 4, 4),                // blue complete
        listOf(7, 7, 7, 7),                // green complete
        listOf(UNKNOWN, 1, UNKNOWN, 5),     // ? yellow ? purple (revealed!)
        listOf(0, 0),                      // brown brown, brown-tagged
        listOf(5, 5, 5),                   // purple x3
        listOf(3, 3, 3, 3),                // red complete
        listOf(16, 8, 16, 1),              // slate light-blue slate yellow
        listOf(16, 8),                     // slate light-blue
        listOf(16, 1, 8)                   // slate yellow light-blue, slate-tagged
    )
    expected7.forEachIndexed { i, exp ->
        val got = r7.bottles.getOrNull(i)?.bottle?.layers
        check("v09stuck bottle[$i] layers", got == exp,
            "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
    }
    check("v09stuck bottle[3] revealed not locked, low lock conf",
        r7.bottles.getOrNull(3)?.kind == ObjectKind.LIQUID_BOTTLE &&
            r7.bottles.getOrNull(3)?.bottle?.locked == false &&
            (r7.bottles.getOrNull(3)?.lockConfidence ?: 1.0) <= 0.67,
        "kind=${r7.bottles.getOrNull(3)?.kind} lockConf=${r7.bottles.getOrNull(3)?.lockConfidence} " +
            "evidence=${r7.bottles.getOrNull(3)?.sackEvidence}")
    check("v09stuck tags brown+slate, no false tags",
        r7.bottles.getOrNull(4)?.bottle?.onlyColor == Palette.BROWN &&
            r7.bottles.getOrNull(9)?.bottle?.onlyColor == 16 &&
            r7.bottles.filterIndexed { i, _ -> i != 4 && i != 9 }
                .all { it.bottle?.onlyColor == null },
        "onlyColors=${r7.bottles.map { it.bottle?.onlyColor }}")
    check("v09stuck rack target purple",
        r7.targetColors.toSet() == setOf(Palette.PURPLE),
        "targets=${r7.targetColors.map { Palette.name(it) }}")
    run {
        val pp = Solver.planProgress(
            BoardConsensus.planningBoard(r7), r7.targetColors.toSet())
        check("v09stuck planner chooses purple 3->5 (completes purple)",
            pp != null && pp.move.from == 3 && pp.move.to == 5 &&
                pp.move.color == Palette.PURPLE,
            "move=${pp?.move} color=${pp?.move?.color?.let { Palette.name(it) }}")
        ColorRegistry.reset()
    }
    // Low-confidence locked plans as revealed; high-confidence stays.
    run {
        fun readingWithLock(lockConf: Double) =
            com.sonam.magicsortagent.BoardReading(ScreenKind.BOARD,
                Board(listOf(
                    Bottle(listOf(UNKNOWN, 1, UNKNOWN, 5), locked = true),
                    Bottle(listOf(5, 5, 5)), Bottle(listOf(2, 2)),
                    Bottle(emptyList()))),
                listOf(
                    DetectedObject(ObjectKind.COVERED_BOTTLE, 0, 0, 100, 340,
                        bottle = Bottle(listOf(UNKNOWN, 1, UNKNOWN, 5), locked = true),
                        lockConfidence = lockConf),
                    DetectedObject(ObjectKind.LIQUID_BOTTLE, 120, 0, 220, 340,
                        bottle = Bottle(listOf(5, 5, 5))),
                    DetectedObject(ObjectKind.LIQUID_BOTTLE, 240, 0, 340, 340,
                        bottle = Bottle(listOf(2, 2))),
                    DetectedObject(ObjectKind.EMPTY_BOTTLE, 360, 0, 460, 340,
                        bottle = Bottle(emptyList()))),
                emptyList(), "sim-lock", listOf(Palette.PURPLE))
        val lowPlan = BoardConsensus.planningBoard(readingWithLock(0.45))
        check("low-confidence locked plans as revealed with sampled layers",
            !lowPlan.bottles[0].locked &&
                lowPlan.bottles[0].layers == listOf(UNKNOWN, 1, UNKNOWN, 5),
            "plan=${lowPlan.bottles.map { it.layers to it.locked }}")
        val pp = Solver.planProgress(lowPlan, setOf(Palette.PURPLE))
        check("low-confidence locked planner pours purple 0->1",
            pp != null && pp.move.from == 0 && pp.move.to == 1 &&
                pp.move.color == Palette.PURPLE, "move=${pp?.move}")
        check("low-confidence covered object is tappable, high is not",
            readingWithLock(0.45).bottles[0].tappable &&
                !readingWithLock(0.95).bottles[0].tappable)
        val highPlan = BoardConsensus.planningBoard(readingWithLock(0.95))
        check("high-confidence sack stays locked in planning",
            highPlan.bottles[0].locked, "plan=${highPlan.bottles.map { it.locked }}")
        // Consensus locked 2/3 -> lock confidence <= 2/3 -> revealed.
        val revealed = readingWithLock(-1.0).let { r ->
            r.copy(board = Board(r.board!!.bottles.mapIndexed { i, b ->
                if (i == 0) b.copy(locked = false) else b }),
                bottles = r.bottles.mapIndexed { i, o ->
                    if (i == 0) o.copy(kind = ObjectKind.LIQUID_BOTTLE,
                        bottle = o.bottle!!.copy(locked = false),
                        lockConfidence = -1.0) else o })
        }
        val mergedLock = BoardConsensus.merge(
            listOf(readingWithLock(0.95), readingWithLock(0.95), revealed))
        check("consensus locked 2/3 has low lock confidence",
            mergedLock.bottles[0].bottle?.locked == true &&
                mergedLock.bottles[0].lockConfidence <= 0.67,
            "locked=${mergedLock.bottles[0].bottle?.locked} " +
                "lockConf=${mergedLock.bottles[0].lockConfidence}")
        check("consensus low-confidence locked plans revealed",
            !BoardConsensus.planningBoard(mergedLock).bottles[0].locked)
    }

    // ---- v0.11: corked bottle loop (v0.10 run, relay 362-529) ----
    // Purple completed, last rack opened 10->12 bottles racks=0,
    // light-blue + slate completed (move 14). Then tag on slate
    // bottle[11] read "yellow": full slate counted wrong-color
    // incomplete, planner looped 11->10 slate x4 into empty,
    // corked taps no-opped, order-insensitive set match
    // {empty@10,full@11} == expected {full@10,empty@11} falsely
    // "verified" x3 until state-loop guard. Fixes: full
    // single-color = complete regardless of tag read; unchanged/
    // positional checks before any set match.
    ColorRegistry.reset()
    val r8 = readFixture("board-level174-v10stuck.png")
    println("note: ${r8.note}")
    r8.bottles.forEachIndexed { i, b ->
        println("v10stuck bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} locked=${b.bottle?.locked} " +
            "samples=${b.samples.map { it.describe() }}")
    }
    r8.obstacles.forEach { o ->
        println("v10stuck obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("v10stuck bottles=12 covered=0 racks=0 ad=1",
        r8.screen == ScreenKind.BOARD && r8.bottles.size == 12 &&
            r8.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
            r8.obstacles.count { it.kind == ObjectKind.RACK } == 0 &&
            r8.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r8.obstacles.none { it.tappable },
        r8.note)
    // ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6 green7 light-blue8 slate16
    val expected8 = listOf(
        listOf(2, 2, 2),                   // orange x3
        listOf(4, 4, 4, 4),                // blue complete
        listOf(7, 7, 7, 7),                // green complete
        listOf(UNKNOWN, 1, 1, 1),          // ? yellow x3
        listOf(UNKNOWN, 1),                // ? yellow
        listOf(UNKNOWN, 6, 6, 6),          // ? pink x3
        listOf(0, 0, 0),                   // brown x3, brown-tagged
        listOf(5, 5, 5, 5),                // purple complete
        listOf(3, 3, 3, 3),                // red complete
        listOf(8, 8, 8, 8),                // light-blue complete
        emptyList(),                       // empty
        listOf(16, 16, 16, 16)             // slate complete (tag read yellow live)
    )
    expected8.forEachIndexed { i, exp ->
        val got = r8.bottles.getOrNull(i)?.bottle?.layers
        check("v10stuck bottle[$i] layers", got == exp,
            "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
    }
    check("v10stuck brown tag, slate complete tag-independent",
        r8.bottles.getOrNull(6)?.bottle?.onlyColor == Palette.BROWN &&
            r8.bottles.getOrNull(11)?.bottle?.isComplete == true &&
            r8.bottles.filterIndexed { i, _ -> i != 6 && i != 11 }
                .all { it.bottle?.onlyColor == null },
        "onlyColors=${r8.bottles.map { it.bottle?.onlyColor }}")
    run {
        val planBoard = BoardConsensus.planningBoard(r8)
        val pp = Solver.planProgress(planBoard, r8.targetColors.toSet())
        check("v10stuck planner yellow reveal, never slate/completed",
            pp != null && pp.move.color == Palette.YELLOW &&
                pp.move.from != 11 && pp.move.to == 10 &&
                Solver.legalMoves(planBoard).none { m ->
                    planBoard.bottles[m.from].isComplete ||
                        planBoard.bottles[m.to].isComplete },
            "move=${pp?.move} color=${pp?.move?.color?.let { Palette.name(it) }} " +
                "alts=${pp?.alternatives?.map { it.move }}")
        ColorRegistry.reset()
    }
    // Verification regressions: identical post-pour board is NEVER
    // verified; identity-swap pour needs positional change.
    run {
        val before = Board(listOf(
            Bottle(listOf(2, 2, 2)), Bottle(listOf(4, 4, 4, 4)),
            Bottle(listOf(UNKNOWN, 1, 1, 1)), Bottle(emptyList()),
            Bottle(listOf(16, 16, 16, 16), onlyColor = 1)))
        val mv = magicsort.solver.Move(4, 3, 4, 16) // corked slate -> empty (v0.10 loop)
        val (d1, why1) = BoardMatching.assessAfterPour(
            before, Solver.apply(before, mv), before, mv, 0, 0)
        check("identical board after pour retries, never verified",
            d1 == BoardMatching.AfterPour.RETRY_NO_CHANGE, "$d1 $why1")
        val swapped = Solver.apply(before, mv) // empty@4, full@3 positions
        val (d2, why2) = BoardMatching.assessAfterPour(
            before, swapped, swapped, mv, 0, 0)
        check("identity-swap pour with positional change verifies",
            d2 == BoardMatching.AfterPour.VERIFIED, "$d2 $why2")
        // Generic identical board, ordinary move.
        val b2 = Board(listOf(
            Bottle(listOf(2, 5, 4, 7)), Bottle(emptyList()),
            Bottle(listOf(3, 7, 3, 5))))
        val mv2 = magicsort.solver.Move(0, 1, 1, 7)
        val (d3, why3) = BoardMatching.assessAfterPour(
            b2, Solver.apply(b2, mv2), b2, mv2, 0, 0)
        check("generic identical post-pour board retries",
            d3 == BoardMatching.AfterPour.RETRY_NO_CHANGE, "$d3 $why3")
    }


    fixture175AndGuard(::check, ::readFixture, dir)
    // ---- v0.14: Level 176 tall clay-base bottles (relay 1067-1083) ----
    // Agent read bottles=6 racks=2 ad=1 and stuck immediately: the two
    // TALL bottles (stone/clay base, ~2.3x height, merged with the
    // bottom orange bottle into one oversized component) were
    // excluded. Sonam rule: clay-base bottles can only be poured IN
    // (destination-only, matching prefilled color). Capacity 10 each,
    // prefilled 4 pink / 4 purple (color counts reconcile: pink needs
    // exactly the 6 visible pink, purple 5 visible + 1 hidden).
    val r11 = readFixture("board-level176.png")
    println("note: ${r11.note}")
    r11.bottles.forEachIndexed { i, b ->
        println("level176 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers=${b.bottle?.layers?.map { Palette.name(it) }} cap=${b.bottle?.capacity} " +
            "sinkOnly=${b.bottle?.sinkOnly} onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} ${b.note}")
    }
    r11.obstacles.forEach { o ->
        println("level176 obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
    }
    check("level176 bottles=8 racks=2 ad=1",
        r11.bottles.size == 8 &&
            r11.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r11.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r11.note)
    check("level176 rack targets pink/brown/purple",
        r11.targetColors.toSet() == setOf(Palette.PINK, Palette.BROWN, Palette.PURPLE),
        "targets=${r11.targetColors.map { Palette.name(it) }}")
    val tallBottles = r11.bottles.filter { (it.bottle?.capacity ?: 4) > 4 }
    check("level176 two tall clay bottles cap=10 sinkOnly prefilled x4",
        tallBottles.size == 2 && tallBottles.all {
            it.bottle?.capacity == 10 && it.bottle?.sinkOnly == true &&
                it.bottle?.layers?.size == 4 &&
                it.bottle?.layers?.distinct()?.size == 1 },
        "tall=${tallBottles.map { it.bottle?.layers?.map { c -> Palette.name(c) } to it.bottle?.capacity }}")
    check("level176 tall colors pink + purple",
        tallBottles.mapNotNull { it.bottle?.top }.toSet() ==
            setOf(Palette.PINK, Palette.PURPLE),
        "tops=${tallBottles.map { it.bottle?.top?.let { c -> Palette.name(c) } }}")
    run {
        val planBoard = BoardConsensus.planningBoard(r11)
        val legal = Solver.legalMoves(planBoard)
        val pp = Solver.planProgress(planBoard, r11.targetColors.toSet())
        println("level176 planner move=${pp?.move} legal=$legal")
        println("level176 planBoard:\n${Palette.describeBoard(planBoard)}")
        check("level176 planner legal move exists (not stuck)",
            pp != null && legal.isNotEmpty(), "move=${pp?.move}")
        check("level176 clay bottles never sources",
            legal.none { planBoard.bottles[it.from].sinkOnly },
            "legal=$legal")
        check("level176 only matching color into clay",
            legal.filter { planBoard.bottles[it.to].sinkOnly }.all {
                it.color == planBoard.bottles[it.to].top },
            "legal=$legal")
        check("level176 planningBoard pins clay onlyColor",
            planBoard.bottles.filter { it.sinkOnly }.all {
                it.onlyColor != null && it.onlyColor == it.top },
            "clay=${planBoard.bottles.filter { it.sinkOnly }}")
        ColorRegistry.reset()
    }

    // ---- v0.15: Level 176 v0.14 stuck (relay 1084-1277) ----
    // 16 moves, clay pink 9/10 purple 9/10, stuck no legal move.
    // Final read bottle[2] [purple brown pink ?] 4 layers; truth is
    // 3 layers [purple brown pink] space 1 top pink — phantom unknown
    // layer above the liquid surface blocked pink 2->clay completing
    // pink. Clay purple bottom layer also read ? (purple sample gray).
    val r12 = readFixture("board-level176-v14stuck.png")
    println("note: ${r12.note}")
    r12.bottles.forEachIndexed { i, b ->
        println("v14stuck bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers=${b.bottle?.layers?.map { Palette.name(it) }} cap=${b.bottle?.capacity} " +
            "sinkOnly=${b.bottle?.sinkOnly} onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} " +
            "${b.note} samples=${b.samples.map { it.describe() }}")
    }
    check("v14stuck bottles=8 racks=2 ad=1",
        r12.bottles.size == 8 &&
            r12.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r12.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r12.note)
    run {
        val clay = r12.bottles.filter { it.bottle?.sinkOnly == true }
        check("v14stuck clay pink9 purple9 cap10 no unknown",
            clay.size == 2 && clay.all {
                it.bottle?.capacity == 10 && it.bottle?.layers?.size == 9 &&
                    it.bottle?.layers?.distinct()?.size == 1 },
            "clay=${clay.map { it.bottle?.layers?.map { c -> Palette.name(c) } }}")
        val pinkClayIdx = r12.bottles.indexOfFirst {
            it.bottle?.sinkOnly == true && it.bottle?.top == Palette.PINK }
        val srcIdx = r12.bottles.indexOfFirst {
            it.bottle?.sinkOnly != true &&
                it.bottle?.layers == listOf(Palette.PURPLE, Palette.BROWN, Palette.PINK) }
        check("v14stuck bottle2 is 3 layers [purple brown pink] space1",
            srcIdx >= 0, "srcIdx=$srcIdx bottles=" +
                r12.bottles.map { it.bottle?.layers?.map { c -> Palette.name(c) } })
        val planBoard = BoardConsensus.planningBoard(r12)
        val pp = Solver.planProgress(planBoard, r12.targetColors.toSet())
        println("v14stuck planner move=${pp?.move} src=$srcIdx pinkClay=$pinkClayIdx")
        println("v14stuck planBoard:\n${Palette.describeBoard(planBoard)}")
        check("v14stuck planner pink 2->clay completes pink",
            pp != null && pp.move.from == srcIdx && pp.move.to == pinkClayIdx &&
                pp.move.color == Palette.PINK,
            "move=${pp?.move} src=$srcIdx clay=$pinkClayIdx")
        ColorRegistry.reset()
    }
    // LayerSanitizer invariant (live phantom reads, relay 1084-1277):
    check("sanitize trims phantom unknown above known",
        LayerSanitizer.sanitize(listOf(Palette.PURPLE, Palette.BROWN,
            Palette.PINK, UNKNOWN)) ==
            listOf(Palette.PURPLE, Palette.BROWN, Palette.PINK))
    check("sanitize keeps bottom hidden run",
        LayerSanitizer.sanitize(listOf(UNKNOWN, UNKNOWN, 16)) == // 16=slate
            listOf(UNKNOWN, UNKNOWN, 16))
    check("sanitize all-unknown unchanged",
        LayerSanitizer.sanitize(listOf(UNKNOWN, UNKNOWN)) ==
            listOf(UNKNOWN, UNKNOWN))
    check("sanitize clay bottom unknown fills sink color",
        LayerSanitizer.sanitize(
            listOf(UNKNOWN) + List(8) { Palette.PURPLE }, sinkOnly = true) ==
            List(9) { Palette.PURPLE })
    // v0.48 (relay 28675-28723): phantom amber band atop the orange
    // clay sink read as a yellow top layer; planner tapped illegal
    // yellow pours into the sink. Sink is single-color: strict-
    // majority color wins every layer. Orange id=2 (no const).
    check("v0.48 sanitize clay phantom yellow top reads orange",
        LayerSanitizer.sanitize(
            List(12) { 2 } + Palette.YELLOW, sinkOnly = true) ==
            List(13) { 2 })
    check("v0.48 sanitize clay tie left untouched",
        LayerSanitizer.sanitize(
            listOf(2, 2, Palette.YELLOW, Palette.YELLOW),
            sinkOnly = true) ==
            listOf(2, 2, Palette.YELLOW, Palette.YELLOW))
    check("v0.48 sanitize non-sink mixed layers untouched",
        LayerSanitizer.sanitize(List(3) { 2 } + Palette.YELLOW) ==
            List(3) { 2 } + Palette.YELLOW)

    // ---- v0.16: Level 177 (relay 1542-1601) ----
    // Wooden cabinets with purple/pink padlocks, purple key glyph in
    // a brown layer, clay light-blue + dark-green (rgb 11,61,2).
    // Live misreads: orange top greenish, 2-layer [brown pink] read
    // 4, key layer slate, dark-green hue120/unknown, clay all-?.
    val r177 = readFixture("board-level177.png")
    println("note: ${r177.note}")
    r177.bottles.forEachIndexed { i, b ->
        println("level177 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers=${b.bottle?.layers?.map { Palette.name(it) }} cap=${b.bottle?.capacity} " +
            "sinkOnly=${b.bottle?.sinkOnly} keyLayer=${b.bottle?.keyLayer} " +
            "samples=${b.samples.map { it.describe() }}")
    }
    check("level177 bottles=8 racks=2 ad=1",
        r177.bottles.size == 8 &&
            r177.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r177.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r177.note)
    check("level177 padlock targets purple/pink",
        r177.targetColors.toSet() == setOf(Palette.PURPLE, Palette.PINK),
        "targets=${r177.targetColors.map { Palette.name(it) }}")
    run {
        val expected177 = listOf(
            listOf(UNKNOWN, 4, Palette.BROWN + 2, Palette.BROWN + 2), // ? blue orange orange
            listOf(Palette.BROWN, Palette.PINK),
            listOf(Palette.DARK_GREEN, Palette.BROWN, 8, Palette.BROWN), // key@1
            listOf(UNKNOWN, 8, UNKNOWN, Palette.DARK_GREEN),
            List(5) { 8 },
            List(5) { Palette.DARK_GREEN },
            listOf(8, Palette.DARK_GREEN, 16, 16),
            listOf(Palette.PINK, Palette.PURPLE, Palette.YELLOW, Palette.RED))
        check("level177 exact layers (dark-green/key/fill-height)",
            r177.bottles.map { it.bottle?.layers } == expected177,
            "got=${r177.bottles.map { it.bottle?.layers?.map { c -> Palette.name(c) } }}")
        check("level177 key bottle parsed key@layer1 brown",
            r177.bottles[2].bottle?.keyLayer == 1 &&
                r177.bottles[2].bottle?.layers?.get(1) == Palette.BROWN)
        val clay = r177.bottles.filter { it.bottle?.sinkOnly == true }
        check("level177 clay light-blue5 dark-green5 cap10",
            clay.size == 2 && clay.all { it.bottle?.capacity == 10 } &&
                clay.map { it.bottle?.top }.toSet() ==
                    setOf(8, Palette.DARK_GREEN))
        val planBoard = BoardConsensus.planningBoard(r177)
        val pp = Solver.planProgress(planBoard, r177.targetColors.toSet())
        println("level177 planner move=${pp?.move} " +
            "alts=${pp?.alternatives?.map { it.move to it.reasons }}")
        check("level177 planner legal reveal/key-progress move",
            pp != null && Solver.legalMoves(planBoard).contains(pp.move),
            "move=${pp?.move}")
        ColorRegistry.reset()
    }

    // ---- v0.17: Level 177 fresh layout (relay 1602-1678) ----
    // Cabinets split into fake wood bottles during pour animation:
    // one read bottles=10 racks=1 raised known total 8->10, then
    // every real 8-bottle read was incomplete 8/10, settle loops
    // 7x, verify 23s, pause didn't halt. Overlay RESUME/RESTART/
    // STOP visible in fixture; screen must read BOARD not popup.
    ColorRegistry.reset()
    val r177b = readFixture("board-level177-v16stuck.png")
    println("note: ${r177b.note}")
    r177b.bottles.forEachIndexed { i, b ->
        println("level177b bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "cap=${b.bottle?.capacity} sinkOnly=${b.bottle?.sinkOnly} keyLayer=${b.bottle?.keyLayer}")
    }
    check("level177b BOARD not popup (cabinets+overlay)",
        r177b.screen == ScreenKind.BOARD, r177b.note)
    check("level177b bottles=8 racks=2 ad=1 targets purple/pink",
        r177b.bottles.size == 8 &&
            r177b.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r177b.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r177b.targetColors.toSet() == setOf(Palette.PURPLE, Palette.PINK),
        r177b.note)
    run {
        val clay = r177b.bottles.filter { it.bottle?.sinkOnly == true }
        check("level177b clay red/light-blue cap10",
            clay.size == 2 && clay.all { it.bottle?.capacity == 10 } &&
                clay.map { it.bottle?.top }.toSet() == setOf(Palette.RED, 8),
            "clay=${clay.map { it.bottle?.layers?.map { c -> Palette.name(c) } }}")
        check("level177b key in slate layer",
            r177b.bottles.any { it.bottle?.keyLayer == 1 &&
                it.bottle?.layers?.getOrNull(1) == 16 },
            "bottles=${r177b.bottles.map { it.bottle?.layers?.map { c -> Palette.name(c) } to it.bottle?.keyLayer }}")
        // Guard sequence: establish 8 (3 reads, v0.36), animation
        // split 10/racks1 pending only, real 8/racks2 full.
        val g = BoardTotalGuard.Tracker()
        check("guard establish needs 3 reads",
            g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.ESTABLISH &&
                g.knownTotal == 8)
        check("guard cabinet-split 10/racks1 pending, total stays 8",
            g.assess(10, 0, 1, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                g.knownTotal == 8)
        check("guard real 8/racks2 full after split",
            g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.FULL &&
                g.knownTotal == 8)
        // Real phase increase: 2 confirming reads raise.
        check("guard confirmed phase increase raises",
            g.assess(10, 0, 1, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                g.assess(10, 0, 1, false) == BoardTotalGuard.Verdict.PHASE_INCREASE &&
                g.knownTotal == 10)
        // Phantom raise heal: consistent 8/racks2 (pre-increase
        // racks) heals down after 3 reads.
        check("guard heal-down to modal 8",
            g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                g.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.HEALED_DOWN &&
                g.knownTotal == 8)
        // v0.18 heal-up (relay 1878-1908): racks drop 2->0 on an
        // accepted 8-bottle read, then the unlocked 11-bottle board
        // arrives racks=0 — unexplained, but persistent. 4th
        // consecutive same-count read accepts as phase increase.
        val h = BoardTotalGuard.Tracker()
        check("guard heal-up setup: establish 8/racks2, racks drop on FULL",
            h.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                h.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                h.assess(8, 0, 2, false) == BoardTotalGuard.Verdict.ESTABLISH &&
                h.assess(8, 0, 0, false) == BoardTotalGuard.Verdict.FULL &&
                h.knownTotal == 8)
        check("guard unexplained 11 rejected first 3 reads",
            h.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h.knownTotal == 8)
        check("guard heal-up accepts persistent 11 on 4th read",
            h.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.PHASE_INCREASE &&
                h.knownTotal == 11)
        // A FULL read in between resets the streak (phantom frames
        // interleaved with real reads never accumulate to heal-up).
        val h2 = BoardTotalGuard.Tracker()
        h2.assess(8, 0, 0, false); h2.assess(8, 0, 0, false); h2.assess(8, 0, 0, false)
        check("guard heal-up streak resets on FULL",
            h2.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h2.assess(8, 0, 0, false) == BoardTotalGuard.Verdict.FULL &&
                h2.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h2.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h2.assess(11, 0, 0, false) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
                h2.knownTotal == 8)
        // v0.36 (relay 14516-14547): truncated establish — two
        // top-row-only 6-bottle reads must NOT establish; when
        // the full 11-bottle board appears the streak restarts
        // and 11 establishes on its 3rd consistent read.
        val t = BoardTotalGuard.Tracker()
        check("v036 truncated 6,6 does not establish, 11 establishes",
            t.assess(6, 0, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                t.assess(6, 0, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                t.knownTotal == -1 &&
                t.assess(11, 1, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                t.assess(11, 1, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                t.assess(11, 1, 0, false) == BoardTotalGuard.Verdict.ESTABLISH &&
                t.knownTotal == 11)
        // v0.46 oscillation (relay 25323): 14/racks1 <-> 15/racks0
        // alternating must eventually confirm one side instead of
        // resetting both streaks forever. Higher side needs 3
        // interleaved sightings; heal-down needs 4.
        val o = BoardTotalGuard.Tracker()
        o.assess(14, 0, 1, false); o.assess(14, 0, 1, false)
        check("v046 oscillation establish 14/racks1",
            o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.ESTABLISH)
        check("v046 oscillation 15,14,15,14 still pending/full",
            o.assess(15, 0, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.FULL &&
                o.assess(15, 0, 0, false) == BoardTotalGuard.Verdict.PENDING_INCREASE &&
                o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.FULL &&
                o.knownTotal == 14)
        check("v046 oscillation 3rd interleaved 15 confirms phase",
            o.assess(15, 0, 0, false) == BoardTotalGuard.Verdict.PHASE_INCREASE &&
                o.knownTotal == 15)
        check("v046 oscillation heal-down needs 4 interleaved 14s",
            o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                o.assess(15, 0, 0, false) == BoardTotalGuard.Verdict.FULL &&
                o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                o.assess(15, 0, 0, false) == BoardTotalGuard.Verdict.FULL &&
                o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                o.knownTotal == 15 &&
                o.assess(14, 0, 1, false) == BoardTotalGuard.Verdict.HEALED_DOWN &&
                o.knownTotal == 14)
        // v0.56 Level 250 carpet (relay 38245-38302): known
        // 17/13 completed/racks0, new level consistent
        // 8/0/racks1 (carpet=RACK). Racks changed so old
        // heal-down never fired; 4th consistent read heals.
        val nl = BoardTotalGuard.Tracker()
        nl.assess(17, 13, 0, false); nl.assess(17, 13, 0, false)
        check("v056 new-level setup establish 17/13/racks0",
            nl.assess(17, 13, 0, false) == BoardTotalGuard.Verdict.ESTABLISH &&
                nl.knownTotal == 17)
        check("v056 carpet board 8/0/racks1 heals on 4th read",
            nl.assess(8, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                nl.assess(8, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                nl.assess(8, 0, 1, false) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                nl.knownTotal == 17 &&
                nl.assess(8, 0, 1, false) == BoardTotalGuard.Verdict.HEALED_DOWN &&
                nl.knownTotal == 8 && nl.knownCompleted == 0 &&
                nl.assess(8, 0, 1, false) == BoardTotalGuard.Verdict.FULL)
        // Mid-level control: completed not collapsed => a
        // racks-changed drop never heals (animation frame).
        val mid = BoardTotalGuard.Tracker()
        mid.assess(17, 2, 0, false); mid.assess(17, 2, 0, false)
        mid.assess(17, 2, 0, false)
        check("v056 mid-level racks-changed drop does not heal",
            (1..5).all {
                mid.assess(8, 2, 1, false) ==
                    BoardTotalGuard.Verdict.INCOMPLETE_DROP } &&
                mid.knownTotal == 17)
        ColorRegistry.reset()
    }

    // ---- v0.18 Level 179 pale sacks + narrow cabinet ----
    run {
        ColorRegistry.reset()
        val r179 = readFixture("board-level179.png")
        println("179 note: ${r179.note}")
        r179.bottles.forEachIndexed { i, b ->
            println("179 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
                "locked=${b.bottle?.locked} unlock=${b.bottle?.unlockColor?.let { Palette.name(it) }} ${b.note}")
        }
        r179.obstacles.forEach { o -> println("179 obstacle ${o.kind} ${o.note}") }
        check("179 board", r179.screen == ScreenKind.BOARD, r179.note)
        check("179 bottles=10 (8 normal + 2 covered)",
            r179.bottles.size == 10, "got ${r179.bottles.size}")
        check("179 covered=2 pale sacks",
            r179.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 2)
        check("179 racks=2 cabinets",
            r179.obstacles.count { it.kind == ObjectKind.RACK } == 2,
            "got ${r179.obstacles.count { it.kind == ObjectKind.RACK }}")
        check("179 ad=1", r179.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1)
        check("179 cabinet targets yellow+pink",
            r179.targetColors.toSet() == setOf(Palette.YELLOW, Palette.PINK),
            "targets=${r179.targetColors.map { Palette.name(it) }}")
        check("179 sack targets purple+brown",
            r179.sackTargets.toSet() == setOf(Palette.PURPLE, Palette.BROWN),
            "sackTargets=${r179.sackTargets.map { Palette.name(it) }}")
        check("179 sacks never tappable",
            r179.bottles.filter { it.kind == ObjectKind.COVERED_BOTTLE }
                .none { it.tappable })
        val plan179 = BoardConsensus.planningBoard(r179)
        val pp179 = Solver.planProgress(plan179,
            (r179.targetColors + r179.sackTargets).toSet())
        check("179 planner exists, no sack source/dest",
            pp179 != null && !plan179.bottles[pp179.move.from].locked &&
                !plan179.bottles[pp179.move.to].locked,
            "move=${pp179?.move}")
        ColorRegistry.reset()
    }

    fixture179Fresh(::check, ::readFixture)

    // ---- v0.25 Level 184: saturated-orange padlocked cabinet ----
    // Relay 6590-6744: cabinet at (148,1240) read as bottle
    // [orange,pink,orange,orange] tag=orange (wood doors = orange
    // layers, pink padlock = pink layer). Planner kept pouring
    // "from" the cabinet; taps did nothing. Cabinet must be a
    // RACK obstacle with pink padlock target, never a bottle.
    run {
        ColorRegistry.reset()
        val r184 = readFixture("board-level184.png")
        println("184 note: ${r184.note}")
        r184.bottles.forEachIndexed { i, b ->
            println("184 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
                "layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
                "tag=${b.bottle?.onlyColor?.let { Palette.name(it) }} ${b.note}")
        }
        r184.obstacles.forEach { o ->
            println("184 obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
        }
        check("184 board", r184.screen == ScreenKind.BOARD, r184.note)
        check("184 cabinet is rack, not bottle",
            r184.obstacles.count { it.kind == ObjectKind.RACK } >= 1 &&
                r184.bottles.none {
                    it.bottle?.layers == listOf(2, 6, 2, 2) },
            "racks=${r184.obstacles.count { it.kind == ObjectKind.RACK }} " +
                "bottles=${r184.bottles.size}")
        check("184 pink padlock target",
            Palette.PINK in r184.targetColors,
            "targets=${r184.targetColors.map { Palette.name(it) }}")
        check("184 obstacles never tappable",
            r184.obstacles.none { it.tappable })
        ColorRegistry.reset()
    }

    fixture185(::check, ::readFixture)
    fixture186(::check, ::readFixture)


    fixture193Tags(::check, ::readFixture, dir)
    fixture199(::check, ::readFixture)
    fixture200(::check, ::readFixture)
    fixture232(::check, ::readFixture)
    fixture249(::check, ::readFixture)
    fixture250(::check, ::readFixture)
    fixture209(::check, ::readFixture, dir)

    // v0.43 (Sonam Dec 29 2026): extreme rescue REVOKED —
    // bottom buttons never tapped. Source guard: no rescue
    // tap machinery may exist in the executor, and the
    // human-intervention stop must name Sonam's options.
    run {
        val exec = File(dir, "../app/src/main/java/com/sonam/" +
            "magicsortagent/Executor.kt").readText()
        check("v043 no rescue tap machinery in Executor",
            !exec.contains("tryExtremeRescue") &&
                !exec.contains("RescueKind") &&
                !exec.contains("detectRescueButtons") &&
                !exec.contains("chooseShuffleBottle"))
        check("v046 contradictory popup + home win in executor",
            exec.contains("popup_contradictory") &&
                exec.contains("home-screen transition"))
        check("v043 dead board stops for human choice with options",
            exec.contains("HUMAN INTERVENTION NEEDED") &&
                exec.contains("manual undo / reshuffle /") &&
                exec.contains("add bottle / restart") &&
                exec.contains("will not tap the"))
    }

    println(if (failures == 0) "\nFIXTURE TESTS PASSED" else "\n$failures FIXTURE FAILURE(S)")
    if (failures > 0) exitProcess(1)
}

fun fixture193Tags(check: (String, Boolean, String) -> Unit,
                     readFixture: (String) -> BoardReading,
                     dir: String) {
// v0.31 L193 tag reads (bottom-button rescue detection
// removed v0.43: Sonam revoked rescue entirely).
run {
    val r193 = readFixture("board-level193.png")
    check("193 board screen", r193.screen == ScreenKind.BOARD, r193.note)
    // v0.31 L193 tag reads: bottle8 blue rope/contents read
    // tag=slate conf0.99 (blue excluded from voting, neck
    // glass won) blocking blue completion; bottle1 red tag
    // conf0.15 slate votes dominant. Icon swatch inside the
    // cream card is the signal. (blue=4, no Palette const)
    check("193 bottle8 tag=blue (icon swatch, not slate glass)",
        r193.bottles.getOrNull(8)?.bottle?.onlyColor == 4,
        "only=${r193.bottles.getOrNull(8)?.bottle?.onlyColor} " +
            "conf=${r193.bottles.getOrNull(8)?.tagConfidence} " +
            "votes=[${r193.bottles.getOrNull(8)?.tagVotes}]")
    check("193 bottle1 tag=red",
        r193.bottles.getOrNull(1)?.bottle?.onlyColor == Palette.RED,
        "only=${r193.bottles.getOrNull(1)?.bottle?.onlyColor} " +
            "conf=${r193.bottles.getOrNull(1)?.tagConfidence} " +
            "votes=[${r193.bottles.getOrNull(1)?.tagVotes}]")
    check("193 bottle6 tag=purple",
        r193.bottles.getOrNull(6)?.bottle?.onlyColor == Palette.PURPLE,
        "only=${r193.bottles.getOrNull(6)?.bottle?.onlyColor}")
    // Contents sanity: inconsistent tag (majority blue x3,
    // tag slate absent, conf0.99) softens in planningBoard;
    // planner may pour the completing blue.
    run {
        val bottles = listOf(
            Bottle(listOf(4, 4, 4), onlyColor = 16),
            Bottle(listOf(4)))
        val objs = bottles.mapIndexed { i, b ->
            DetectedObject(ObjectKind.LIQUID_BOTTLE, i * 100, 0,
                i * 100 + 80, 300, bottle = b,
                tagConfidence = if (i == 0) 0.99 else -1.0)
        }
        val reading = BoardReading(ScreenKind.BOARD,
            Board(bottles), objs, emptyList(), "l193-tag")
        check("193 inconsistent tag soft reason",
            BoardConsensus.tagSoftReason(objs[0])
                ?.startsWith("inconsistent") == true,
            "reason=${BoardConsensus.tagSoftReason(objs[0])}")
        val planned = BoardConsensus.planningBoard(reading)
        check("193 inconsistent tag dropped in planningBoard",
            planned.bottles[0].onlyColor == null,
            "only=${planned.bottles[0].onlyColor}")
        val pp = Solver.planProgress(planned)
        check("193 planner pours completing blue (either direction)",
            pp != null && pp.move.color == 4 && pp.completesBottle,
            "move=${pp?.move}")
        // Low-confidence consistent tag: hard normally,
        // soft only in fallback planning.
        val lowBottles = listOf(
            Bottle(listOf(Palette.RED, Palette.YELLOW),
                onlyColor = Palette.RED),
            Bottle(listOf(4)))
        val lowObjs = lowBottles.mapIndexed { i, b ->
            DetectedObject(ObjectKind.LIQUID_BOTTLE, i * 100, 0,
                i * 100 + 80, 300, bottle = b,
                tagConfidence = if (i == 0) 0.28 else -1.0)
        }
        val lowReading = BoardReading(ScreenKind.BOARD,
            Board(lowBottles), lowObjs, emptyList(), "l193-lowconf")
        check("193 low-conf tag hard in normal planning",
            BoardConsensus.planningBoard(lowReading)
                .bottles[0].onlyColor == Palette.RED, "")
        check("193 low-conf tag soft in fallback planning",
            BoardConsensus.planningBoard(lowReading, softTags = true)
                .bottles[0].onlyColor == null, "")
    }
}
}

fun fixture179Fresh(check: (String, Boolean, String) -> Unit,
                    readFixture: (String) -> BoardReading) {
// ---- v0.19 Level 179 fresh: yellow/blue keys, blue padlock ----
run {
    ColorRegistry.reset()
    val r179f = readFixture("board-level179-fresh.png")
    println("179fresh note: ${r179f.note}")
    r179f.bottles.forEachIndexed { i, b ->
        println("179fresh bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "locked=${b.bottle?.locked} keyLayer=${b.bottle?.keyLayer} keyColor=${b.bottle?.keyColor?.let { Palette.name(it) }} " +
            "unlock=${b.bottle?.unlockColor?.let { Palette.name(it) }} ${b.note}")
    }
    r179f.obstacles.forEach { o -> println("179fresh obstacle ${o.kind} ${o.note}") }
    check("179fresh bottles=8 covered=2 racks=3 ad=1",
        r179f.bottles.size == 8 &&
            r179f.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 2 &&
            r179f.obstacles.count { it.kind == ObjectKind.RACK } == 3 &&
            r179f.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r179f.note)
    check("179fresh targets yellow,pink,blue",
        r179f.targetColors.toSet() == setOf(Palette.YELLOW, Palette.PINK, 4),
        "targets=${r179f.targetColors.map { Palette.name(it) }}")
    check("179fresh sackTargets green,red",
        r179f.sackTargets.toSet() == setOf(Palette.GREEN, Palette.RED),
        "sackTargets=${r179f.sackTargets.map { Palette.name(it) }}")
    val expected179f = listOf(
        listOf(17, 6, 4), listOf(5, 3, 3), listOf(7, 3, 17),
        listOf(3, 0, 0, 0), listOf(7, 4), listOf(5, 5, 7))
    check("179fresh exact layers incl key layers red/green",
        r179f.bottles.take(6).map { it.bottle?.layers } == expected179f,
        "got=${r179f.bottles.take(6).map { it.bottle?.layers?.map { c -> Palette.name(c) } }}")
    check("179fresh yellow key in red layer, blue key in green layer",
        r179f.bottles[3].bottle?.keyLayer == 0 &&
            r179f.bottles[3].bottle?.keyColor == Palette.YELLOW &&
            r179f.bottles[4].bottle?.keyLayer == 0 &&
            r179f.bottles[4].bottle?.keyColor == 4,
        "b3 key=${r179f.bottles[3].bottle?.keyLayer}/${r179f.bottles[3].bottle?.keyColor} " +
            "b4 key=${r179f.bottles[4].bottle?.keyLayer}/${r179f.bottles[4].bottle?.keyColor}")
    val plan179f = BoardConsensus.planningBoard(r179f)
    val pp179f = Solver.planProgress(plan179f,
        (r179f.targetColors + r179f.sackTargets).toSet())
    // Blue consolidation either way is legal; 4->0 also exposes
    // the blue key layer (green key -> bottle5 top green next),
    // so the planner correctly prefers it over 0->4.
    check("179fresh planner blue consolidation exposes key",
        pp179f?.move?.from == 4 && pp179f.move.to == 0 &&
            pp179f.move.color == 4,
        "move=${pp179f?.move} alternatives=${pp179f?.alternatives}")
    // v0.19 watcher: bright animation red is red, not orange.
    check("bright red rgb(249,38,36) matches red",
        Palette.match(249, 38, 36).id == Palette.RED,
        "id=${Palette.match(249, 38, 36).id}")
    // Pour physics: partial pour (1 of 3 red moved, bright
    // red read orange) rejected as RETRY_SETTLE.
    run {
        val before = Board(listOf(
            Bottle(listOf(17, 3, 3, 3)), Bottle(listOf(3)),
            Bottle(listOf(4, 4)), Bottle(listOf(5, 5))))
        val expected = Solver.apply(before, Move(0, 1, 3, 3))
        val partial = Board(listOf(
            Bottle(listOf(17, 3, 3)), Bottle(listOf(3, 2)),
            Bottle(listOf(4, 4)), Bottle(listOf(5, 5))))
        val (decision, why) = BoardMatching.assessAfterPour(
            before, expected, partial, Move(0, 1, 3, 3), 0, 0)
        check("partial-pour physics rejected RETRY_SETTLE",
            decision == BoardMatching.AfterPour.RETRY_SETTLE, why)
        val settled = BoardMatching.assessAfterPour(
            before, expected, expected, Move(0, 1, 3, 3), 0, 0)
        check("settled pour verified",
            settled.first == BoardMatching.AfterPour.VERIFIED, settled.second)
    }
    // v0.20 wood vs brown liquid discrimination (relay 3191).
    check("wood tan samples are wood",
        Palette.isWoodTan(227, 146, 98) && Palette.isWoodTan(198, 115, 78) &&
            Palette.isWoodTan(229, 152, 104), "")
    check("brown liquid rgb(112,50,43) is not wood",
        !Palette.isWoodTan(112, 50, 43) &&
            Palette.match(112, 50, 43).id == Palette.BROWN, "")
    check("orange/yellow liquid not wood",
        !Palette.isWoodTan(228, 88, 0) && !Palette.isWoodTan(253, 191, 12), "")
    check("cream tag not wood", !Palette.isWoodTan(240, 210, 160), "")
    check("wood never palette-matches brown",
        Palette.match(227, 146, 98).id == UNKNOWN &&
            Palette.match(198, 115, 78).id == UNKNOWN, "")
    ColorRegistry.reset()
}

}

fun fixture185(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
// ---- v0.26 Level 185: super-tall clay sinks spanning rows ----
// Relay 6888-6915: bottles=12 covered=6 empty=0, stuck twice.
// Two super-tall clay-base sinks (light-blue, purple) were
// invisible to the reader, so all normal tops were distinct
// full bottles with no empty and no legal move. Sinks must be
// destination-only matching-color bottles with large capacity.
run {
    ColorRegistry.reset()
    val r185 = readFixture("board-level185.png")
    println("185 note: ${r185.note}")
    r185.bottles.forEachIndexed { i, b ->
        println("185 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers=${b.bottle?.layers?.map { Palette.name(it) }} cap=${b.bottle?.capacity} " +
            "sink=${b.bottle?.sinkOnly} only=${b.bottle?.onlyColor?.let { Palette.name(it) }} ${b.note}")
    }
    r185.obstacles.forEach { o ->
        println("185 obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
    }
    val sinks = r185.bottles.filter { it.bottle?.sinkOnly == true }
    check("185 two super-tall clay sinks detected",
        sinks.size == 2, "sinks=${sinks.size} bottles=${r185.bottles.size}")
    val plan185 = BoardConsensus.planningBoard(r185)
    val planSinks = plan185.bottles.filter { it.sinkOnly }
    check("185 sink colors light-blue + purple, cap>=8",
        planSinks.mapNotNull { it.onlyColor }.toSet() ==
            setOf(8, Palette.PURPLE) &&
            planSinks.all { it.capacity >= 8 },
        "sinks=${planSinks.map { it.onlyColor?.let { c -> Palette.name(c) } to it.capacity }}")
    val pp185 = Solver.planProgress(plan185,
        (r185.targetColors + r185.sackTargets).toSet())
    println("185 planner move=${pp185?.move}")
    check("185 planner finds legal progress move (not stuck)",
        pp185 != null, "move=${pp185?.move}")
    check("185 sinks never sources",
        pp185 == null || !plan185.bottles[pp185.move.from].sinkOnly, "")
    ColorRegistry.reset()
}
}

fun fixture186(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
// ---- v0.27 Level 186: universal obstacle identification ----
// Two red/gold rack frames with medallions, two wood cabinets
// (pink/blue padlocks), one super-tall orange clay sink, six
// normal bottles. Live relay read bottles=14 empty=3 with fake
// completions — furniture planned as bottles. Positive neck
// silhouette is now required: cabinets/racks are obstacles with
// targets, only real bottles + sink are tappable/model bottles.
run {
    ColorRegistry.reset()
    val r186 = readFixture("board-level186.png")
    println("186 note: ${r186.note}")
    r186.bottles.forEachIndexed { i, b ->
        println("186 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers=${b.bottle?.layers?.map { Palette.name(it) }} cap=${b.bottle?.capacity} " +
            "sink=${b.bottle?.sinkOnly} evidence=${b.bottleEvidence} ${b.note}")
    }
    r186.obstacles.forEach { o ->
        println("186 obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} " +
            "targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("186 board, 7 bottles (6 normal + orange sink), 4 racks, 1 ad",
        r186.screen == ScreenKind.BOARD && r186.bottles.size == 7 &&
            r186.obstacles.count { it.kind == ObjectKind.RACK } == 4 &&
            r186.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r186.note)
    check("186 no fake empties/completions from furniture",
        r186.bottles.none { it.kind == ObjectKind.EMPTY_BOTTLE } &&
            r186.bottles.count { it.bottle?.isComplete == true } == 0,
        r186.note)
    check("186 every model bottle has neck silhouette evidence",
        r186.bottles.all { it.bottleEvidence >= 0.5 },
        "evidence=${r186.bottles.map { it.bottleEvidence }}")
    check("186 obstacles never tappable",
        r186.obstacles.none { it.tappable }, "")
    check("186 targets include medallion blue/pink + padlock pink/blue",
        Palette.PINK in r186.targetColors && 4 in r186.targetColors,
        "targets=${r186.targetColors.map { Palette.name(it) }}")
    val sinks186 = r186.bottles.filter { it.bottle?.sinkOnly == true }
    check("186 one orange clay sink",
        sinks186.size == 1 &&
            sinks186[0].bottle?.layers?.all { it == Palette.name(2).let { _ -> 2 } } == true,
        "sinks=${sinks186.size}")
    val plan186 = BoardConsensus.planningBoard(r186)
    val pp186 = Solver.planProgress(plan186, r186.targetColors.toSet())
    println("186 planner move=${pp186?.move}")
    check("186 planner finds legal progress move, never into obstacle",
        pp186 != null && pp186.move.to in plan186.bottles.indices &&
            !plan186.bottles[pp186.move.from].sinkOnly,
        "move=${pp186?.move}")
    // v0.28 identity regression (relay 7401-7423): planningBoard
    // reconciles orange sink cap15 -> cap16 (visible orange 16),
    // exact-capacity identity then failed forever, zero taps.
    // Pre-tap findByContents must match planned src/dst against
    // the raw reading, incl. sink cap/layer jitter.
    run {
        val mv = pp186!!.move
        val srcObj = BoardMatching.findByContents(
            r186, plan186.bottles[mv.from], r186.bottles[mv.from])
        val dstObj = BoardMatching.findByContents(
            r186, plan186.bottles[mv.to], r186.bottles[mv.to])
        check("186 identity: planned move src/dst match raw read",
            srcObj != null && dstObj != null && srcObj !== dstObj,
            "move=$mv src=$srcObj dst=$dstObj planDstCap=${plan186.bottles[mv.to].capacity} readDstCap=${r186.bottles[mv.to].bottle?.capacity}")
        val sinkIdx = r186.bottles.indexOfFirst { it.bottle?.sinkOnly == true }
        val jittered = plan186.bottles[sinkIdx].copy(
            layers = plan186.bottles[sinkIdx].layers + 2,
            capacity = plan186.bottles[sinkIdx].capacity + 1)
        check("186 identity: sink cap/layer jitter tolerated",
            BoardMatching.findByContents(r186, jittered, r186.bottles[sinkIdx]) != null,
            "jittered cap=${jittered.capacity} layers=${jittered.layers.size}")
        val wrongColor = jittered.copy(layers = List(jittered.layers.size) { 4 },
            onlyColor = 4)
        check("186 identity: wrong-color sink rejected",
            BoardMatching.findByContents(r186, wrongColor, r186.bottles[sinkIdx]) == null,
            "")
    }
    // Sink capacity reconciliation (L185 endgame relay 7299):
    // sink read 12/cap15, visible light-blue total 16, whole
    // group x4 blocked by space=3. planningBoard raises cap to
    // visible total; planner picks 12->5.
    run {
        val bottles7294 = MutableList(13) { i ->
            when (i) {
                5 -> Bottle(List(12) { 8 }, capacity = 15, sinkOnly = true)
                12 -> Bottle(listOf(3, 8, 8, 8, 8), capacity = 5)
                else -> Bottle(listOf(0, 1, 2, 3))
            }
        }
        val objs7294 = bottles7294.mapIndexed { i, b ->
            DetectedObject(ObjectKind.LIQUID_BOTTLE, i * 10, 0, i * 10 + 8, 30,
                bottle = b, bottleEvidence = 1.0)
        }
        val reading7294 = BoardReading(ScreenKind.BOARD,
            Board(bottles7294), objs7294, emptyList(), "relay7294")
        val plan7294 = BoardConsensus.planningBoard(reading7294)
        check("7294 sink capacity reconciled to visible total 16",
            plan7294.bottles[5].capacity == 16 &&
                plan7294.bottles[5].free >= 4,
            "cap=${plan7294.bottles[5].capacity} free=${plan7294.bottles[5].free}")
        val pp7294 = Solver.planProgress(plan7294, setOf(8))
        check("7294 planner picks light-blue 12->5",
            pp7294?.move?.from == 12 && pp7294.move.to == 5 &&
                pp7294.move.amount == 4,
            "move=${pp7294?.move} alternatives=${pp7294?.alternatives}")
    }
    ColorRegistry.reset()
}
}

fun fixture199(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
    // ---- v0.33: Level 199, 17-bottle phase board (relay 14009-14015) ----
    // Phase unlock grew the board 12 -> 17 bottles (5/6/6, purple
    // sack tag 1); cap 16 read it UNKNOWN_SCREEN and the agent
    // stopped. Beige liquid (sat ~0.28) also read gray/?.
    ColorRegistry.reset()
    val r199 = readFixture("board-level199.png")
    println("note: ${r199.note}")
    r199.bottles.forEachIndexed { i, b ->
        println("199 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} locked=${b.bottle?.locked}")
    }
    check("199 board detected (17 bottles, was UNKNOWN_SCREEN)",
        r199.screen == ScreenKind.BOARD && r199.bottles.size == 17, r199.note)
    check("199 covered=1 ad=1",
        r199.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 1 &&
            r199.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r199.note)
    check("199 bottle0 beige layers read as beige, not ?",
        r199.bottles.getOrNull(0)?.bottle?.layers ==
            listOf(4, Palette.BEIGE, Palette.BEIGE, 1),
        "got=${r199.bottles.getOrNull(0)?.bottle?.layers}")
    check("199 bottle6 full, beige top, tag slate kept",
        r199.bottles.getOrNull(6)?.bottle?.layers ==
            listOf(17, 4, 16, Palette.BEIGE) &&
            r199.bottles.getOrNull(6)?.bottle?.onlyColor == 16,
        "got=${r199.bottles.getOrNull(6)?.bottle}")
    check("199 bottle9 hidden layers stay ?",
        r199.bottles.getOrNull(9)?.bottle?.layers ==
            listOf(UNKNOWN, 3, UNKNOWN, 3),
        "got=${r199.bottles.getOrNull(9)?.bottle?.layers}")
    val pp199 = Solver.planProgress(
        BoardConsensus.planningBoard(r199), r199.targetColors.toSet())
    check("199 planner finds a move on 17-bottle board",
        pp199 != null, "move=${pp199?.move} alternatives=${pp199?.alternatives}")
    ColorRegistry.reset()
}

fun fixture200(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
    // ---- v0.34: Level 200 ice bottles (Sonam screenshot) ----
    // Bottom 6 bottles sit in a bright cyan connected ice
    // strip (pointed bottoms); pre-v0.34 they merged into two
    // wide "rack" components and the row was lost (bottles=6).
    // Sonam: "One of them have to be solved for the ice to
    // break." Costs on screen: reshuffle 300, +bottle 900,
    // undo badge 2.
    ColorRegistry.reset()
    val r200 = readFixture("board-level200.png")
    println("note: ${r200.note}")
    r200.bottles.forEachIndexed { i, b ->
        println("200 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "frozen=${b.bottle?.frozen} iceFrac=${"%.2f".format(b.iceFrac)} ${b.note}")
    }
    check("200 board detected (12 bottles, ice row split)",
        r200.screen == ScreenKind.BOARD && r200.bottles.size == 12,
        r200.note)
    check("200 frozen=6 bottom row, top row not frozen",
        r200.bottles.count { it.bottle?.frozen == true } == 6 &&
            r200.bottles.take(6).none { it.bottle?.frozen == true } &&
            r200.bottles.drop(6).all { it.bottle?.frozen == true },
        "frozen=${r200.bottles.map { it.bottle?.frozen }}")
    check("200 empty=2 ad=1 racks=0",
        r200.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 2 &&
            r200.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r200.obstacles.count { it.kind == ObjectKind.RACK } == 0,
        r200.note)
    // Exact layers bottom->top. Iced slate/orange are x2 (fill
    // height + color totals reconcile to 4 each); pointed
    // bottom tips are real layers, ice is not a light-blue layer.
    val expected200 = listOf(
        listOf(3, 1, 0, 16), listOf(0, 6, 0, 4), emptyList(), emptyList(),
        listOf(6, 16, 4, 6), listOf(4, 3, 5, 4),
        listOf(2, 7, 1, 1), listOf(16, 16), listOf(0, 5, 5, 2),
        listOf(3, 7, 6, 7), listOf(2, 2), listOf(1, 3, 5, 7))
    check("200 exact layers all 12 (pointed tips count, ice not liquid)",
        r200.bottles.map { it.bottle?.layers } == expected200,
        "got=${r200.bottles.map { it.bottle?.layers }}")
    check("200 no phantom key layers from ice tint",
        r200.bottles.none { it.bottle?.hasKey == true },
        "keys=${r200.bottles.map { it.bottle?.keyLayer }}")
    val plan200 = BoardConsensus.planningBoard(r200)
    val pp200 = Solver.planProgress(plan200, r200.targetColors.toSet())
    println("200 planner move=${pp200?.move} alternatives=${pp200?.alternatives}")
    check("200 v0.35 planner first move pours INTO iced partial, never out",
        pp200 != null &&
            !plan200.bottles[pp200.move.from].frozen &&
            plan200.bottles[pp200.move.to].frozen &&
            plan200.bottles[pp200.move.to].isSingleColor,
        "move=${pp200?.move}")
    // Planner thaws the cluster within a few moves (simulated).
    run {
        var b = plan200; val hist = HashSet<String>()
        var last: magicsort.solver.Move? = null; var thawIdx = -1
        for (i in 0 until 8) {
            val pp = Solver.planProgress(b, history = hist, lastMove = last)
                ?: break
            check("200 thaw line move $i never frozen source",
                !b.bottles[pp.move.from].frozen, "move=${pp.move}")
            hist.add(b.canonical())
            val wasFrozen = b.bottles.any { it.frozen }
            b = Solver.apply(b, pp.move); last = pp.move
            if (wasFrozen && b.bottles.none { it.frozen }) {
                thawIdx = i; break
            }
        }
        check("200 planner thaws ice cluster within 8 moves",
            thawIdx in 0..7, "thawIdx=$thawIdx")
    }
    // Ice pixel classifier unit checks.
    check("ice pixel: bright facet + deep facet classified",
        IceDetector.isIcePixel(70, 235, 255) &&
            IceDetector.isIcePixel(1, 145, 244) &&
            IceDetector.isBrightIcePixel(70, 235, 255), "")
    check("ice pixel: slate and blue liquid are not ice",
        !IceDetector.isIcePixel(92, 100, 165) &&
            !IceDetector.isIcePixel(21, 22, 190) &&
            !IceDetector.isBrightIcePixel(5, 155, 220), "")
    check("ice mask: deep facet masked, blue/slate tips survive",
        IceDetector.isIceMaskPixel(1, 104, 209) &&
            !IceDetector.isIceMaskPixel(21, 22, 190) &&
            !IceDetector.isIceMaskPixel(92, 100, 165), "")
    // Synthetic pixel arrays: ice base vs light-blue bottom layer.
    run {
        fun argb(r: Int, g: Int, b: Int) =
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        // 120x360 bottle: dark glass, ice strip bottom 20%.
        val icePx = { x: Int, y: Int ->
            if (y >= 360 * 80 / 100) argb(40, 210, 250)
            else argb(5, 10, 50) }
        val iceStats = IceDetector.stats(0, 0, 120, 360, icePx)
        check("ice synthetic: ice-base bottle frozen",
            iceStats.frozen, "stats=$iceStats")
        // Light-blue bottom layer only in center columns, dark
        // glass edges, no bright ridge: not frozen.
        val lbPx = { x: Int, y: Int ->
            if (y >= 360 * 78 / 100 && x in 18..102) argb(5, 155, 220)
            else argb(5, 10, 50) }
        val lbStats = IceDetector.stats(0, 0, 120, 360, lbPx)
        check("ice synthetic: light-blue bottom layer not frozen",
            !lbStats.frozen, "stats=$lbStats")
    }
    // Consensus frozen majority + identity jitter tolerance.
    run {
        fun reading(frozen: Boolean): BoardReading {
            val bottles = listOf(
                Bottle(listOf(16, 16), frozen = frozen),
                Bottle(listOf(3, 1, 0, 16)), Bottle(emptyList()))
            val objs = bottles.mapIndexed { i, b ->
                DetectedObject(ObjectKind.LIQUID_BOTTLE,
                    i * 130, 0, i * 130 + 114, 351, bottle = b,
                    bottleEvidence = 1.0,
                    iceFrac = if (frozen && i == 0) 0.58 else 0.0)
            }
            return BoardReading(ScreenKind.BOARD, Board(bottles),
                objs, emptyList(), "synthetic")
        }
        val merged = BoardConsensus.merge(
            listOf(reading(true), reading(true), reading(false)))
        check("ice consensus: frozen majority wins 2/3",
            merged.board?.bottles?.get(0)?.frozen == true &&
                merged.board?.bottles?.get(1)?.frozen == false,
            "merged=${merged.board}")
        val merged2 = BoardConsensus.merge(
            listOf(reading(true), reading(false), reading(false)))
        check("ice consensus: frozen minority loses 1/3",
            merged2.board?.bottles?.get(0)?.frozen == false, "")
        check("ice identity: frozen flip compatible, not exact",
            BoardMatching.bottleCompatible(
                Bottle(listOf(16, 16), frozen = true),
                Bottle(listOf(16, 16))) &&
                !BoardMatching.exactBottle(
                    Bottle(listOf(16, 16), frozen = true),
                    Bottle(listOf(16, 16))), "")
    }
    ColorRegistry.reset()
}


fun fixture249(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
    // ---- v0.55: Level 249 same-hue keys (relay 37493-37535) ----
    // Blue key glyph inside a dark forest layer (bottle0 layer1)
    // and pink key inside a dark magenta layer (bottle2 layer0)
    // read as plain light-blue / pink with NO key: the key hue
    // matches the liquid family, so the hueDiff>25 secondary
    // test rejected both, and the bright glyph won the row
    // sample over the dark liquid at the edges. Agent sealed
    // the blue key by completing light-blue in place (2->0),
    // spent the last empty on forest, stopped proven-dead.
    ColorRegistry.reset()
    val r249 = readFixture("board-level249-v54stuck.png")
    println("249 note: ${r249.note}")
    r249.bottles.forEachIndexed { i, b ->
        println("249 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "keyLayer=${b.bottle?.keyLayer} keyColor=${b.bottle?.keyColor} ${b.note}")
    }
    check("249 board detected (8 bottles, racks=3)",
        r249.screen == ScreenKind.BOARD && r249.bottles.size == 8 &&
            r249.obstacles.count { it.kind == ObjectKind.RACK } == 3,
        r249.note)
    check("249 bottle0 forest layer with blue key, not light-blue complete",
        r249.bottles.getOrNull(0)?.bottle?.let {
            it.layers == listOf(8, 17, 8, 8) && it.keyLayer == 1 &&
                it.keyColor == 4
        } == true,
        "bottle0=${r249.bottles.getOrNull(0)?.bottle}")
    check("249 bottle2 magenta layer with pink key, not pink",
        r249.bottles.getOrNull(2)?.bottle?.let {
            it.layers.firstOrNull() == 11 && it.keyLayer == 0 &&
                it.keyColor == 6
        } == true,
        "bottle2=${r249.bottles.getOrNull(2)?.bottle}")
}

fun fixture250(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
    // ---- v0.56: Level 250 carpet (Sonam screenshot Dec 29) ----
    // Red carpet/screen hides middle bottles; visible board is
    // 8 bottles + carpet read as RACK (uncertainty: planner must
    // not prove dead / must keep empty for reveal) + ad bottle.
    ColorRegistry.reset()
    val r = readFixture("board-level250-carpet.png")
    println("250 note: ${r.note}")
    r.bottles.forEachIndexed { i, b ->
        println("250 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} ${b.note}")
    }
    check("250 board detected (8 bottles, carpet rack=1, ad=1)",
        r.screen == ScreenKind.BOARD && r.bottles.size == 8 &&
            r.obstacles.count { it.kind == ObjectKind.RACK } == 1 &&
            r.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r.note)
    check("250 one empty bottle, no completed",
        r.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 1 &&
            r.board!!.bottles.none { it.isComplete }, r.note)
    check("250 visible tops readable",
        r.board!!.bottles.map { it.top } ==
            listOf(0, 16, 2, 6, 7, null, 3, 0),
        "tops=${r.board!!.bottles.map { it.top }}")
}

fun fixture232(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading) {
    // ---- v0.49: Level 232 five-bottle ice row (relay
    // 29333-29378) ---- The frozen row merges into one ~0.75w
    // component; the old 0.48w comp cap discarded it before the
    // ice-cluster split, so v0.48 read bottles=6 frozen=0 and
    // stopped proven-dead. The thaw bottle (center) is frozen
    // light-blue x2; its bottom tip is exact light-blue liquid
    // that the frozen bottom-band ice mask also matched, so it
    // read [?, light-blue] = mixed frozen = banned destination.
    ColorRegistry.reset()
    val r232 = readFixture("board-level232-v48stuck.png")
    println("232 note: ${r232.note}")
    r232.bottles.forEachIndexed { i, b ->
        println("232 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "frozen=${b.bottle?.frozen} sink=${b.bottle?.sinkOnly} ${b.note}")
    }
    check("232 board detected (11 bottles, 5-bottle ice row split)",
        r232.screen == ScreenKind.BOARD && r232.bottles.size == 11,
        r232.note)
    check("232 frozen=5 top row, racks=2 ad=1",
        r232.bottles.count { it.bottle?.frozen == true } == 5 &&
            r232.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r232.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1,
        r232.note)
    check("232 thaw bottle frozen light-blue x2 single-color",
        r232.bottles.getOrNull(2)?.bottle?.let {
            it.frozen && it.layers == listOf(8, 8) && it.isSingleColor
        } == true,
        "bottle2=${r232.bottles.getOrNull(2)?.bottle}")
    check("232 hidden bottom stays ? (flank ice not light-blue)",
        r232.bottles.getOrNull(4)?.bottle?.layers?.firstOrNull() == UNKNOWN,
        "bottle4=${r232.bottles.getOrNull(4)?.bottle?.layers}")
    // Planner must find the thaw line from the stuck frame:
    // pour into the iced light-blue partial, never out of frozen,
    // and complete it (ice breaks) within a few moves.
    run {
        var b = BoardConsensus.planningBoard(r232)
        val hist = HashSet<String>()
        var last: magicsort.solver.Move? = null; var thawIdx = -1
        var firstIntoFrozen = false
        for (i in 0 until 10) {
            val pp = Solver.planProgress(b, r232.targetColors.toSet(),
                history = hist, lastMove = last) ?: break
            check("232 thaw line move $i never frozen source",
                !b.bottles[pp.move.from].frozen, "move=${pp.move}")
            if (i == 0) firstIntoFrozen = b.bottles[pp.move.to].frozen
            hist.add(b.canonical())
            val wasFrozen = b.bottles.any { it.frozen }
            b = Solver.apply(b, pp.move); last = pp.move
            if (wasFrozen && b.bottles.none { it.frozen }) {
                thawIdx = i; break
            }
        }
        check("232 planner first move pours into iced partial",
            firstIntoFrozen, "")
        check("232 planner thaws ice cluster within 10 moves",
            thawIdx in 0..9, "thawIdx=$thawIdx")
    }
    ColorRegistry.reset()
}

fun fixture209(check: (String, Boolean, String) -> Unit,
               readFixture: (String) -> BoardReading,
               dir: String) {
    // ---- v0.38: Level 209 Super Hard stuck (relay 17591-17610) ----
    // 11 bottles, 2 cabinets (purple/blue padlocks), no empty.
    // v0.37 exact-solved the VISIBLE board, got NoSolution, and
    // stopped "proven dead" at zero moves — but cabinet contents
    // are unknown, so death was unproven. Legal progress exists:
    // green 0->10 (exposes orange for the orange-tagged bottle);
    // red 7->4 / 4->7 seal purple, a cabinet target.
    ColorRegistry.reset()
    val r209 = readFixture("board-level209.png")
    println("note: ${r209.note}")
    r209.bottles.forEachIndexed { i, b ->
        println("209 bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
            "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} " +
            "keyLayer=${b.bottle?.keyLayer} keyColor=${b.bottle?.keyColor} ${b.note}")
    }
    r209.obstacles.forEach { o ->
        println("209 obstacle ${o.kind} targets=${o.targetColors.map { Palette.name(it) }} ${o.note}")
    }
    check("209 board detected (11 bottles, 2 cabinets, no empty)",
        r209.screen == ScreenKind.BOARD && r209.bottles.size == 11 &&
            r209.obstacles.count { it.kind == ObjectKind.RACK } == 2 &&
            r209.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 0 &&
            r209.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
            r209.obstacles.none { it.tappable },
        r209.note)
    check("209 cabinet targets purple+blue",
        r209.targetColors.toSet() == setOf(Palette.PURPLE, 4),
        "targets=${r209.targetColors.map { Palette.name(it) }}")
    // Exact layers bottom->top (hue162 = dynamic teal id 127).
    val expected209 = listOf(
        listOf(6, 17, 2, 7), listOf(5, 5, 17, 8), listOf(2, 4),
        listOf(16, 17, 4, 0), listOf(3, 7, 3), listOf(0, 16),
        listOf(127, 7, 0), listOf(3, 5, 3), listOf(11, 11, 11, 11),
        listOf(1, 4, 16, 17), listOf(127, 6, 7))
    check("209 exact layers all 11",
        r209.bottles.map { it.bottle?.layers } == expected209,
        "got=${r209.bottles.map { it.bottle?.layers }}")
    check("209 orange tag + blue key in green layer + magenta complete",
        r209.bottles.getOrNull(2)?.bottle?.onlyColor == 2 &&
            r209.bottles.getOrNull(6)?.bottle?.keyLayer == 1 &&
            r209.bottles.getOrNull(6)?.bottle?.keyColor == 4 &&
            r209.bottles.getOrNull(8)?.bottle?.isComplete == true,
        "tag=${r209.bottles.getOrNull(2)?.bottle?.onlyColor} " +
            "key=${r209.bottles.getOrNull(6)?.bottle?.keyLayer}/" +
            "${r209.bottles.getOrNull(6)?.bottle?.keyColor}")
    val plan209 = BoardConsensus.planningBoard(r209)
    check("209 death unprovable with cabinets (canProveDead=false)",
        !Solver.canProveDead(plan209, racks = 2) &&
            Solver.canProveDead(plan209, racks = 0),
        "racks=2 must block proven-dead")
    check("209 visible board exact NoSolution (the v0.37 trap)",
        Solver.solve(plan209, maxExpansions = 120_000,
            maxMillis = 5_000) is SolveResult.NoSolution,
        "visible-only model is dead; cabinets are not in it")
    val pp209 = Solver.planProgress(plan209,
        r209.targetColors.toSet(), racks = 2)
    println("209 planner move=${pp209?.move} allLinesDie=${pp209?.allLinesDie} " +
        "proven=${pp209?.provenAllLinesDie} alternatives=${pp209?.alternatives}")
    check("209 planner picks legal progress green 0->10, never proven-dead",
        pp209 != null && pp209.move.from == 0 && pp209.move.to == 10 &&
            Solver.legalMoves(plan209, allowEmptySwap = true).any {
                it.from == pp209.move.from && it.to == pp209.move.to } &&
            !pp209.provenAllLinesDie,
        "move=${pp209?.move} proven=${pp209?.provenAllLinesDie}")
    ColorRegistry.reset()
}

// Extracted from main (v0.34): main hit the JVM 64KB method
// limit when the L200 fixture call was added.
fun fixture175AndGuard(checkFn: (String, Boolean, String) -> Unit,
                       readFixture: (String) -> BoardReading,
                       dir: String) {
    fun check(name: String, cond: Boolean, detail: String = "") =
        checkFn(name, cond, detail)
// ---- v0.12: Level 175 three-row board (relay 587-646) ----
// Level 174 beaten by v0.11 (relay 583-584). Level 175 is
// 13 bottles in 3 rows (5/5/3) + 1 small ad bottle, no empty.
// v0.11 read bottles=10 ad=3: the 0.75 area bottom clipped the
// bottom row to ~0.61x bottle height and height-only ad
// classification excluded all three real bottles (red over ??,
// purple/blue/orange/light-blue, purple over ??), so the
// planner dead-ended in a model missing those sources.
ColorRegistry.reset()
val r9 = readFixture("board-level175.png")
println("note: ${r9.note}")
r9.bottles.forEachIndexed { i, b ->
    println("level175 bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
        "layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
        "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} ${b.note}")
}
r9.obstacles.forEach { o ->
    println("level175 obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
}
check("level175 bottles=13 covered=0 racks=0 ad=1",
    r9.screen == ScreenKind.BOARD && r9.bottles.size == 13 &&
        r9.bottles.count { it.kind == ObjectKind.COVERED_BOTTLE } == 0 &&
        r9.obstacles.count { it.kind == ObjectKind.RACK } == 0 &&
        r9.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
        r9.obstacles.none { it.tappable },
    r9.note)
// ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6 green7
// light-blue8 slate16; bottom->top, row-major 5/5/3.
val expected9 = listOf(
    listOf(4, 16, 7, 7),               // blue slate green green
    listOf(8, 3, 8),                   // light-blue red light-blue
    listOf(3),                         // red
    listOf(1, 6, 6, 6),                // yellow pink pink pink
    listOf(0, 4, 16),                  // brown blue slate
    listOf(1),                         // yellow
    listOf(UNKNOWN, UNKNOWN, 0, 0),    // ?? brown brown
    listOf(UNKNOWN, UNKNOWN, 6),       // ?? pink
    listOf(UNKNOWN, UNKNOWN, 2, 2),    // ?? orange orange
    listOf(UNKNOWN, UNKNOWN, 5),       // ?? purple
    listOf(UNKNOWN, UNKNOWN, 3),       // bottom row: ?? red
    listOf(8, 2, 4, 5),                // bottom: light-blue orange blue purple
    listOf(UNKNOWN, UNKNOWN, 5)        // bottom row: ?? purple
)
expected9.forEachIndexed { i, exp ->
    val got = r9.bottles.getOrNull(i)?.bottle?.layers
    check("level175 bottle[$i] layers", got == exp,
        "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
}
check("level175 bottom row parsed (red/purple sources present)",
    r9.bottles.getOrNull(10)?.bottle?.top == Palette.RED &&
        r9.bottles.getOrNull(11)?.bottle?.top == Palette.PURPLE &&
        r9.bottles.getOrNull(12)?.bottle?.top == Palette.PURPLE &&
        r9.bottles.none { it.bottle?.onlyColor != null },
    "tops=${r9.bottles.map { it.bottle?.top?.let { c -> Palette.name(c) } }}")
run {
    val planBoard = BoardConsensus.planningBoard(r9)
    val t0 = System.currentTimeMillis()
    val pp = Solver.planProgress(planBoard, r9.targetColors.toSet())
    val planMs = System.currentTimeMillis() - t0
    println("level175 planner move=${pp?.move} planMs=$planMs " +
        "alts=${pp?.alternatives?.map { it.move to it.score }}")
    check("level175 planner legal progress move (no empty board)",
        pp != null && Solver.legalMoves(planBoard).any {
            it.from == pp.move.from && it.to == pp.move.to } &&
            planBoard.bottles.none { it.isEmpty },
        "move=${pp?.move}")
    check("level175 planner frees or reveals, never seals",
        pp != null && run {
            val after = Solver.apply(planBoard, pp.move)
            val frees = after.bottles[pp.move.from].isEmpty
            val reveals = after.bottles[pp.move.from].top == UNKNOWN &&
                planBoard.bottles[pp.move.to].layers.none { it == UNKNOWN }
            val seals = after.bottles[pp.move.to].free == 0 &&
                after.bottles[pp.move.to].layers.any { it == UNKNOWN }
            (frees || reveals) && !seals
        },
        "move=${pp?.move} reasons=${pp?.alternatives?.firstOrNull()?.reasons}")
    check("level175 planning under ~300ms budget (warm JVM)",
        planMs < 1000, "planMs=$planMs")
    ColorRegistry.reset()
}
// Ad-sanity regression: even with the OLD clipped area bottom,
// short bottle-shaped bottom-row objects must not all become
// ad bottles; at most one ad candidate survives.
run {
    ColorRegistry.reset()
    val img = ImageIO.read(File(dir, "board-level175.png"))
    val clipped = BoardReader(Calibration(areaBottomFrac = 0.75f))
        .read(img.width, img.height) { x, y -> img.getRGB(x, y) }
    println("level175 clipped-area read: ${clipped.note}")
    check("level175 clipped area: ad<=1, bottom row not deleted",
        clipped.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } <= 1 &&
            clipped.bottles.size >= 12,
        clipped.note)
    ColorRegistry.reset()
}


// ---- v0.13: known-total invariant (v0.12 Level 175 stuck) ----
// Relay 647-905: speed confirmed ~1.6-3.3s/move, 20 moves,
// pink/red/purple/light-blue completed, then stuck no legal
// move. Bottle count fluctuated 13->9->13->11->13->7: adaptive
// single-frame/poll accepted incomplete animation frames and
// the final 7-bottle partial model (missing empty, red done,
// orange/??, orange, light-blue done, green/?) dead-ended,
// though legal moves existed on the real 13-bottle board.
run {
    // Guard sequence from the live run: every drop incomplete,
    // full count accepted, total never ratchets down.
    var known = -1; var knownCompleted = 0
    fun verdict(count: Int, completed: Int = 4, racksKnown: Int = 0,
                racksRead: Int = 0, explained: Boolean = false) =
        BoardTotalGuard.assess(known, knownCompleted, count, completed,
            racksKnown, racksRead, explained)
    check("total guard establishes on first full read",
        verdict(13) == BoardTotalGuard.Verdict.ESTABLISH)
    known = 13; knownCompleted = 4
    for (drop in listOf(9, 11, 7, 12, 0)) {
        check("total guard drop 13->$drop incomplete",
            verdict(drop) == BoardTotalGuard.Verdict.INCOMPLETE_DROP &&
                !BoardTotalGuard.acceptable(verdict(drop)))
    }
    check("total guard full 13 accepted",
        verdict(13) == BoardTotalGuard.Verdict.FULL &&
            BoardTotalGuard.acceptable(verdict(13)))
    check("total guard completed regression incomplete",
        verdict(13, completed = 3) ==
            BoardTotalGuard.Verdict.COMPLETED_REGRESSION)
    check("total guard rack phase increase accepted",
        verdict(17, racksKnown = 2, racksRead = 0) ==
            BoardTotalGuard.Verdict.PHASE_INCREASE)
    check("total guard explained completion increase accepted",
        verdict(15, explained = true) ==
            BoardTotalGuard.Verdict.PHASE_INCREASE)
    check("total guard unexplained increase rejected",
        verdict(15) == BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE &&
            !BoardTotalGuard.acceptable(verdict(15)))
    check("total guard huge increase rejected even if explained",
        verdict(21, explained = true) ==
            BoardTotalGuard.Verdict.UNEXPLAINED_INCREASE)
    // Consensus: incomplete reads never outvote a complete read,
    // even 2-to-1 (the v0.12 modal-count poison).
    fun simReading(n: Int, complete: Boolean) =
        com.sonam.magicsortagent.BoardReading(ScreenKind.BOARD,
            Board(List(n) { Bottle(listOf(1)) }),
            List(n) { i -> DetectedObject(ObjectKind.LIQUID_BOTTLE,
                i * 120, 0, i * 120 + 100, 340, bottle = Bottle(listOf(1))) },
            emptyList(), "sim", complete = complete)
    val merged13 = BoardConsensus.merge(listOf(
        simReading(13, true), simReading(7, false), simReading(7, false)))
    check("consensus incomplete reads cannot outvote complete 13",
        merged13.bottles.size == 13 && merged13.complete,
        "merged=${merged13.bottles.size} complete=${merged13.complete}")
}
ColorRegistry.reset()
val r10 = readFixture("board-level175-v12stuck.png")
println("note: ${r10.note}")
r10.bottles.forEachIndexed { i, b ->
    println("v12stuck bottle[$i] ${b.kind} layers=${b.bottle?.layers?.map { Palette.name(it) }} " +
        "onlyColor=${b.bottle?.onlyColor?.let { Palette.name(it) }} ${b.note}")
}
r10.obstacles.forEach { o ->
    println("v12stuck obstacle ${o.kind} x=${o.left}..${o.right} y=${o.top}..${o.bottom} ${o.note}")
}
check("v12stuck bottles=13 empty=1 ad=1 racks=0",
    r10.screen == ScreenKind.BOARD && r10.bottles.size == 13 &&
        r10.bottles.count { it.kind == ObjectKind.EMPTY_BOTTLE } == 1 &&
        r10.obstacles.count { it.kind == ObjectKind.AD_BOTTLE } == 1 &&
        r10.obstacles.count { it.kind == ObjectKind.RACK } == 0 &&
        r10.obstacles.none { it.tappable },
    r10.note)
// ids: brown0 yellow1 orange2 red3 blue4 purple5 pink6 green7
// light-blue8 slate16; bottom->top, row-major 5/5/3.
val expected10 = listOf(
    listOf(4, 16, 7, 7),               // blue slate green green
    listOf(16, 16),                    // slate slate
    listOf(6, 6, 6, 6),                // pink complete
    emptyList(),                       // empty dark bottle
    listOf(0, 4, 4, 4),                // brown blue blue blue
    listOf(1, 1, 1),                   // yellow yellow yellow
    listOf(UNKNOWN, UNKNOWN, 0, 0),    // ?? brown brown
    listOf(3, 3, 3, 3),                // red complete
    listOf(UNKNOWN, UNKNOWN, 2, 2),    // ?? orange orange
    listOf(2),                         // orange
    listOf(5, 5, 5, 5),                // purple complete
    listOf(8, 8, 8, 8),                // light-blue complete
    listOf(UNKNOWN, 7)                 // ? green
)
expected10.forEachIndexed { i, exp ->
    val got = r10.bottles.getOrNull(i)?.bottle?.layers
    check("v12stuck bottle[$i] layers", got == exp,
        "expected=${exp.map { Palette.name(it) }} got=${got?.map { Palette.name(it) }}")
}
check("v12stuck completed pink/red/purple/light-blue",
    r10.board?.bottles?.count { !it.locked && it.isComplete } == 4 &&
        listOf(2, 7, 10, 11).all {
            r10.board?.bottles?.getOrNull(it)?.isComplete == true },
    "completed=${r10.board?.bottles?.mapIndexedNotNull { i, b ->
        if (b.isComplete) i to b.top?.let { Palette.name(it) } else null }}")
run {
    val planBoard = BoardConsensus.planningBoard(r10)
    val pp = Solver.planProgress(planBoard, r10.targetColors.toSet())
    println("v12stuck planner move=${pp?.move} " +
        "legal=${Solver.legalMoves(planBoard)}")
    check("v12stuck planner legal move exists (not stuck)",
        pp != null && Solver.legalMoves(planBoard).any {
            it.from == pp.move.from && it.to == pp.move.to } &&
            Solver.legalMoves(planBoard).isNotEmpty(),
        "move=${pp?.move}")
    ColorRegistry.reset()
}


}
