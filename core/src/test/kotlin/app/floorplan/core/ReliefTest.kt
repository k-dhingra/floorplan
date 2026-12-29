package app.floorplan.core

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.*
import kotlinx.serialization.json.JsonObject

/** Pictures land in core/build/relief for looking at. */
class ReliefTest {
    private class R(val name: String, val l: Int, val b: Int, val r: Int, val t: Int)
    private val plan = listOf(
        R("Kitchen", 1500, -1000, 5200, 2600), R("Dining", 1500, 2700, 5200, 5600), R("Lounge", 5300, -1000, 10000, 5600), R("Hallway", -5400, 700, 1400, 1900),
        R("Main bedroom", -5400, 2000, -1600, 5600), R("Study", -1500, 2000, 1400, 5600), R("Bathroom", -5400, -2200, -2900, 600), R("Laundry", -2800, -2200, -800, 600), R("Entry", -700, -1000, 1400, 600),
    )
    private val doors = listOf(R("", 5150, 400, 5350, 1200), R("", 5150, 3800, 5350, 4600), R("", 3000, 2550, 3800, 2750), R("", 1350, 900, 1550, 1700), R("", -3900, 1850, -3100, 2050), R("", -400, 1850, 400, 2050), R("", -4500, 550, -3700, 750), R("", -2200, 550, -1400, 750), R("", 0, 550, 800, 750))
    private val things = listOf(R("", 3000, 400, 4300, 1300), R("", 2600, 3600, 4200, 4700), R("", 7000, 1200, 9200, 2200), R("", -4600, 3600, -2800, 5500), R("", -600, 4700, 900, 5500))
    private val rooms = plan.mapIndexed { i, r -> RoomArea(i, r.name, listOf(Point(r.l * 1f, r.b * 1f), Point(r.l * 1f, r.t * 1f), Point(r.r * 1f, r.t * 1f), Point(r.r * 1f, r.b * 1f))) }

    private fun raster(messy: Boolean): Raster {
        val c = ByteArray(800 * 800); val chance = Random(7)
        fun fill(r: R, grow: Int, v: Int) { for (y in (r.b - grow) / 50 + 400 until (r.t + grow) / 50 + 400) for (x in (r.l - grow) / 50 + 400 until (r.r + grow) / 50 + 400) c[y * 800 + x] = v.toByte() }
        plan.forEach { fill(it, 100, 2) }; plan.forEach { fill(it, 0, 1) }; doors.forEach { fill(it, 0, 1) }
        things.forEach { fill(it, 0, 2); fill(it, -100, 0) }
        if (messy) {
            val was = c.copyOf()
            for (y in 1..798) for (x in 1..798) {
                val i = y * 800 + x
                val byWall = was[i - 1].toInt() == 2 || was[i + 1].toInt() == 2 || was[i - 800].toInt() == 2 || was[i + 800].toInt() == 2
                if (was[i].toInt() == 1 && byWall && chance.nextFloat() < .3f) c[i] = 2 // lumpy walls
                if (was[i].toInt() == 2 && chance.nextFloat() < .12f) c[i] = 1 // gaps
                if (was[i].toInt() == 1 && chance.nextFloat() < .004f) c[i] = 2 // specks
            }
            for (k in 0..200) for (d in -(k / 9)..(k / 9)) if (chance.nextFloat() < .5f) c[(560 + d / 3) * 800 + (604 + k).coerceAtMost(799)] = 1 // seen through a window
        }
        return Raster(800, 800, -20_000f, -20_000f, 50f, c)
    }

    private val day = ReliefColours(0xFFCDDADC.toInt(), 0xFFFFFFFF.toInt(), 0xFFB9CACD.toInt(), 0xFFA3B7BB.toInt(), 0xFFD9E4E5.toInt(), 0xFFA9BCBF.toInt(), 0xFF12434E.toInt(), .42f)
    private val night = ReliefColours(0xFF0D2A31.toInt(), 0xFF4A7C86.toInt(), 0xFF173E47.toInt(), 0xFF123740.toInt(), 0xFF2C5C66.toInt(), 0xFF173F48.toInt(), 0xFF04161A.toInt(), .7f)

    private fun picture(name: String, relief: Relief, area: Zone, quarter: Int, c: ReliefColours, floor: Int): IntArray {
        val w = 1000; val h = 1700
        val a = Relief.turn(area.left, area.bottom, quarter); val b = Relief.turn(area.right, area.top, quarter)
        val scale = .92f * minOf(w / kotlin.math.abs(a.x - b.x), h / (kotlin.math.abs(a.y - b.y) * LEAN))
        val out = IntArray(w * h); val began = System.nanoTime()
        relief.draw(out, w, 0, h, scale, w / 2f - (a.x + b.x) / 2 * scale, h / 2f + (a.y + b.y) / 2 * LEAN * scale, c)
        println("$name drawn in ${(System.nanoTime() - began) / 1_000_000} ms")
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, w, h, out, 0, w) }
        val flat = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply { createGraphics().apply { color = Color(floor); fillRect(0, 0, w, h); drawImage(image, 0, 0, null) } }
        File("build/relief").mkdirs(); ImageIO.write(flat, "png", File("build/relief/$name.png"))
        return out
    }

    @Test fun drawsCleanAndMessyHomes() {
        for (messy in listOf(false, true)) {
            val r = raster(messy); val began = System.nanoTime()
            val relief = Relief.of(r, rooms, 1)!!
            println("messy=$messy built in ${(System.nanoTime() - began) / 1_000_000} ms")
            val area = Relief.extent(r, rooms)!!
            val out = picture(if (messy) "messy" else "clean", relief, area, 1, day, 0xE9F0F0)
            assertEquals(day.ground, out[0]); assertTrue(out.count { it == day.wall } > 10_000, "no walls"); assertTrue(out.count { it ushr 24 < 200 } > 200_000, "floor covered")
            if (messy) picture("messy-night", relief, area, 1, night, 0x22505A)
        }
    }

    @Test fun closesTheEdgeWhenARobotReportsNoWalls() {
        val map = NumberedMap((json.parseToJsonElement(javaClass.getResource("/neo.json")!!.readText()) as JsonObject)["mapData"] as JsonObject)
        val rooms = (1..8).mapNotNull { id -> map.outline(id)?.let { RoomArea(id, "Room $id", it) } }
        val out = picture("neo", Relief.of(map.raster(), rooms, 1)!!, Relief.extent(map.raster(), rooms)!!, 1, day, 0xE9F0F0)
        assertTrue(out.count { it == day.wall } > 5_000, "no edge")
    }

    @Test fun keepsShortWallsBetweenDoorways() {
        val c = ByteArray(200 * 200); for (y in 20 until 180) for (x in 20 until 180) c[y * 200 + x] = 1
        fun walls(): Int { val relief = Relief.of(Raster(200, 200, 0f, 0f, 50f, c), emptyList(), 0)!!; val out = IntArray(500 * 500); relief.draw(out, 500, 0, 500, .05f, 0f, 460f, day); return out.count { it == day.wall } }
        val before = walls()
        for (x in 90 until 107) for (y in 100..101) c[y * 200 + x] = 2 // 85 cm of ordinary wall, touching nothing
        for (x in 90..91) for (y in 85 until 100) c[y * 200 + x] = 2 // and another meeting it in a corner
        assertTrue(walls() > before + 180, "wall lost: ${walls() - before}")
    }

    @Test fun turnsThereAndBack() { for (q in 0..5) assertEquals(Point(3f, 7f), Relief.turn(3f, 7f, q).let { Relief.unturn(it.x, it.y, q) }) }
}
