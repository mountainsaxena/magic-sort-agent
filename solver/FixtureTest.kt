package magicsort.solver

import com.sonam.magicsortagent.BoardReader
import com.sonam.magicsortagent.ObjectKind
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

    val r = readFixture("board-level174.png")
    println("note: ${r.note}")
    r.bottles.forEachIndexed { i, b ->
        println("bottle[$i] ${b.kind} x=${b.left}..${b.right} y=${b.top}..${b.bottom} " +
            "layers(bottom->top)=${b.bottle?.layers?.map { if (it == UNKNOWN) "?" else Palette.names.getOrElse(it) { it.toString() } }} " +
            "onlyColor=${b.bottle?.onlyColor} locked=${b.bottle?.locked} ${b.note}")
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

    println(if (failures == 0) "\nFIXTURE TESTS PASSED" else "\n$failures FIXTURE FAILURE(S)")
    if (failures > 0) exitProcess(1)
}
