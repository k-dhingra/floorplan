package app.floorplan.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** How far the model leans back: floor depth is drawn at this fraction, heights at [RISE]. */
const val LEAN = 0.86f
val RISE = sqrt(1 - LEAN * LEAN)

private const val G = 25f
private const val WALL = 560f
private const val THING = 260f
private const val RIM = 140f
private const val SLAB = 110f
private const val MARGIN = 1200f

/** ARGB colours. Floors are left see-through so the caller can paint rooms and stripes underneath. */
class ReliefColours(val ground: Int, val wall: Int, val wallSide: Int, val slab: Int, val thing: Int, val thingSide: Int, val shadow: Int, val strength: Float)

/**
 * The floor plan as a solid model, lit once from the upper left.
 * Columns run right and rows run down the screen, in millimetres from [left] and [top], after [quarter] turns.
 */
class Relief private constructor(
    val quarter: Int, private val left: Float, private val top: Float, private val w: Int, private val h: Int,
    private val height: FloatArray, private val kind: ByteArray, private val light: FloatArray,
) {
    /**
     * Fills rows [from] until [to] of a [width]-pixel picture. [scale] is pixels per millimetre;
     * [originX] and [originY] are where the point (0, 0) of the turned plan falls.
     */
    fun draw(out: IntArray, width: Int, from: Int, to: Int, scale: Float, originX: Float, originY: Float, c: ReliefColours) {
        val step = G / 2
        val back = RISE / LEAN
        for (v in from until to) {
            val base = (v + .5f - originY) / scale / LEAN
            for (u in 0 until width) {
                val i = v * width + u
                val col = ((u + .5f - originX) / scale - left).let { if (it < 0) -1 else (it / G).toInt() }
                if (col !in 0 until w) { out[i] = c.ground; continue }
                var z = WALL
                var cell = -1
                while (z >= -SLAB) {
                    val row = (base + z * back - top).let { if (it < 0) -1 else (it / G).toInt() }
                    if (row in 0 until h && height[row * w + col] >= z) { cell = row * w + col; break }
                    z -= step
                }
                if (cell < 0) { out[i] = c.ground; continue }
                val side = height[cell] - z > step * 1.2f
                val dark = (1 - light[cell]) * c.strength
                out[i] = when (kind[cell]) {
                    OUTSIDE -> mix(c.ground, c.shadow, dark)
                    FLOOR -> if (side) c.slab else (min(255f, dark * 255).toInt() shl 24) or (c.shadow and 0xFFFFFF)
                    SOLID -> if (side) mix(c.wallSide, c.shadow, .16f * (1 - max(0f, z) / WALL)) else c.wall
                    else -> if (side) c.thingSide else mix(c.thing, c.shadow, dark)
                }
            }
        }
    }

    companion object {
        private const val OUTSIDE: Byte = 0
        private const val FLOOR: Byte = 1
        private const val SOLID: Byte = 2
        private const val LOW: Byte = 3

        fun turn(x: Float, y: Float, quarter: Int): Point = when (quarter.mod(4)) { 1 -> Point(y, -x); 2 -> Point(-x, -y); 3 -> Point(-y, x); else -> Point(x, y) }
        fun unturn(x: Float, y: Float, quarter: Int): Point = turn(x, y, 4 - quarter.mod(4))

        /** Room for an edge all round: some robots crop their map exactly to the floor. */
        private fun Raster.padded(by: Int = 6): Raster {
            val w = width + 2 * by
            val out = ByteArray(w * (height + 2 * by))
            for (y in 0 until height) cells.copyInto(out, (y + by) * w + by, y * width, (y + 1) * width)
            return Raster(w, height + 2 * by, originX - by * cellMm, originY - by * cellMm, cellMm, out)
        }

        fun of(source: Raster, rooms: List<RoomArea>, quarter: Int, floors: Boolean = true): Relief? {
            val raster = source.padded()
            val tidy = tidy(raster)
            val area = extent(raster, rooms) ?: return null
            val corners = listOf(turn(area.left, area.bottom, quarter), turn(area.right, area.top, quarter))
            val left = corners.minOf { it.x } - MARGIN; val right = corners.maxOf { it.x } + MARGIN
            val top = corners.minOf { -it.y } - MARGIN; val bottom = corners.maxOf { -it.y } + MARGIN
            val w = ((right - left) / G).toInt(); val h = ((bottom - top) / G).toInt()
            if (w < 8 || h < 8 || w.toLong() * h > 6_000_000) return null

            // Sample the robot's 50 mm cells at twice the detail, then soften and cut again so stepped edges come out straight.
            val wall = FloatArray(w * h); val thing = FloatArray(w * h); val inside = FloatArray(w * h); val rim = FloatArray(w * h)
            val carpet = BooleanArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val p = unturn(left + (x + .5f) * G, -(top + (y + .5f) * G), quarter)
                val cx = ((p.x - raster.originX) / raster.cellMm).let { if (it < 0) -1 else it.toInt() }
                val cy = ((p.y - raster.originY) / raster.cellMm).let { if (it < 0) -1 else it.toInt() }
                if (cx !in 0 until raster.width || cy !in 0 until raster.height) continue
                val i = y * w + x
                val v = tidy[cy * raster.width + cx].toInt()
                if (v != 0) inside[i] = 1f
                carpet[i] = raster.cells[cy * raster.width + cx].toInt() == 3
                when (v) { 2 -> wall[i] = 1f; 3 -> thing[i] = 1f; 4 -> rim[i] = 1f; 5 -> { rim[i] = 1f; wall[i] = 1f } }
            }
            for (field in listOf(wall, thing, inside, rim)) blur(blur(field, w, h, 1), w, h, 1).copyInto(field)
            val height = FloatArray(w * h); val kind = ByteArray(w * h)
            for (i in height.indices) when {
                wall[i] > .42f -> { height[i] = WALL; kind[i] = SOLID }
                rim[i] > .42f -> { height[i] = RIM; kind[i] = SOLID }
                thing[i] > .5f -> { height[i] = THING; kind[i] = LOW }
                inside[i] > .5f -> kind[i] = FLOOR
                else -> { height[i] = -SLAB; kind[i] = OUTSIDE }
            }
            val lit = light(height, kind, w, h, if (floors) grain(rooms, quarter, left, top, w, h) else null)
            for (i in lit.indices) if (carpet[i] && kind[i] == FLOOR) lit[i] *= .93f
            return Relief(quarter, left, top, w, h, height, kind, lit)
        }

        /** What the plan covers. Rooms decide when there are any, since lasers also draw stray floor beyond windows. */
        fun extent(raster: Raster?, rooms: List<RoomArea>): Zone? {
            val points = rooms.flatMap { it.outline }
            if (points.isNotEmpty()) return Zone(points.minOf { it.x }, points.maxOf { it.y }, points.maxOf { it.x }, points.minOf { it.y })
            val r = raster ?: return null
            var x0 = r.width; var x1 = -1; var y0 = r.height; var y1 = -1
            for (y in 0 until r.height) for (x in 0 until r.width) if (r.cells[y * r.width + x] != 0.toByte()) { x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y) }
            if (x1 < x0) return null
            return Zone(r.originX + x0 * r.cellMm, r.originY + (y1 + 1) * r.cellMm, r.originX + (x1 + 1) * r.cellMm, r.originY + y0 * r.cellMm)
        }

        /**
         * 0 outside, 1 floor, 2 wall, 3 furniture, 4 low edge where the map simply ends, 5 full-height edge.
         * Free-standing shapes up to about three metres are furniture; specks are dust.
         */
        private fun tidy(r: Raster): ByteArray {
            val w = r.width; val h = r.height
            val out = ByteArray(w * h) { if (r.cells[it].toInt() == 0) 0 else if (r.cells[it].toInt() == 2) 2 else 1 }
            val seen = BooleanArray(w * h); val stack = IntArray(w * h); val group = IntArray(w * h)
            val big = (3000 / r.cellMm).toInt()
            fun groups(value: Byte, diagonal: Boolean, each: (count: Int, wide: Int, tall: Int, edge: Boolean) -> Byte) {
                seen.fill(false)
                for (start in out.indices) {
                    if (seen[start] || out[start] != value) continue
                    var n = 0; var s = 0; stack[s++] = start; seen[start] = true
                    var x0 = w; var x1 = 0; var y0 = h; var y1 = 0
                    while (s > 0) {
                        val at = stack[--s]; group[n++] = at
                        val x = at % w; val y = at / w
                        x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
                        for (dy in -1..1) for (dx in -1..1) {
                            if (dx == 0 && dy == 0 || !diagonal && dx != 0 && dy != 0) continue
                            val nx = x + dx; val ny = y + dy
                            if (nx !in 0 until w || ny !in 0 until h) continue
                            val next = ny * w + nx
                            if (!seen[next] && out[next] == value) { seen[next] = true; stack[s++] = next }
                        }
                    }
                    val to = each(n, x1 - x0 + 1, y1 - y0 + 1, x0 == 0 || y0 == 0 || x1 == w - 1 || y1 == h - 1)
                    if (to != value) for (i in 0 until n) out[group[i]] = to
                }
            }
            // Unmapped pockets inside the home are the middles of beds, tables and cupboards; the ring round one belongs to it.
            groups(0, false) { n, wide, tall, edge -> if (edge || max(wide, tall) > big) 0 else if (n < 5) 1 else 3 }
            repeat(3) {
                val was = out.copyOf()
                for (y in 1 until h - 1) for (x in 1 until w - 1) { val i = y * w + x; if (was[i].toInt() == 2 && (was[i - 1].toInt() == 3 || was[i + 1].toInt() == 3 || was[i - w].toInt() == 3 || was[i + w].toInt() == 3)) out[i] = 3 }
            }
            // Averaging along each direction keeps long straight runs, bridges pinholes and drops lumps on their faces.
            val raw = FloatArray(w * h) { if (out[it].toInt() == 2) 1f else 0f }
            val across = run(raw, w, h, 5, 0); val down = run(raw, w, h, 0, 5); val around = run(raw, w, h, 1, 1)
            for (i in out.indices) if (out[i].toInt() != 3) out[i] = if (max(across[i], down[i]) > .54f || around[i] > .7f) 2 else if (r.cells[i].toInt() == 0) 0 else 1
            // Pieces of wall between doorways can be short and can meet in corners, but they are never thick.
            val thick = blur(FloatArray(w * h) { if (out[it].toInt() == 2) 1f else 0f }, w, h, 2)
            groups(2, true) { n, wide, tall, _ ->
                if (n < 5) 1 else if (max(wide, tall) < 8 || max(wide, tall) <= big && (0 until n).any { thick[group[it]] > .99f }) 3 else 2
            }
            groups(1, false) { n, _, _, _ -> if (n < 200) 0 else 1 }
            groups(3, true) { n, _, _, _ -> if (n < 5) 1 else 3 }
            val solid = blur(FloatArray(w * h) { if (out[it].toInt() == 3) 1f else 0f }, w, h, 2)
            for (i in out.indices) if (out[i].toInt() == 3 || out[i].toInt() == 1) out[i] = if (solid[i] > .5f) 3 else 1

            // Close the edge where floor runs straight into nothing.
            var open = 0; var closed = 0
            val edge = ArrayList<Int>()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                if (out[i].toInt() != 0) { if (out[i].toInt() == 2) closed++; continue }
                if (out[i - 1].toInt() == 1 || out[i + 1].toInt() == 1 || out[i - w].toInt() == 1 || out[i + w].toInt() == 1) { edge += i; open++ }
            }
            // Some robots never report walls, only where the home ends.
            val value: Byte = if (closed < open / 4) 5 else 4
            edge.forEach { out[it] = value }
            return out
        }

        private fun blur(from: FloatArray, w: Int, h: Int, r: Int) = run(from, w, h, r, r)

        /** Average over a box reaching [rx] cells sideways and [ry] up and down. */
        private fun run(from: FloatArray, w: Int, h: Int, rx: Int, ry: Int): FloatArray {
            val mid = FloatArray(w * h); val out = FloatArray(w * h)
            for (y in 0 until h) { var sum = 0f; for (x in -rx until w) { if (x + rx < w) sum += from[y * w + x + rx]; if (x - rx - 1 >= 0) sum -= from[y * w + x - rx - 1]; if (x >= 0) mid[y * w + x] = sum / (2 * rx + 1) } }
            for (x in 0 until w) { var sum = 0f; for (y in -ry until h) { if (y + ry < h) sum += mid[(y + ry) * w + x]; if (y - ry - 1 >= 0) sum -= mid[(y - ry - 1) * w + x]; if (y >= 0) out[y * w + x] = sum / (2 * ry + 1) } }
            return out
        }

        /** Six points across the sun give shadows a soft edge; blurred heights darken the floor beside walls. */
        private fun light(height: FloatArray, kind: ByteArray, w: Int, h: Int, grain: FloatArray?): FloatArray {
            val shade = FloatArray(w * h)
            val across = floatArrayOf(.62f, .7f, .78f, .86f, .95f, 1.05f)
            for (y in 0 until h) for (x in 0 until w) {
                val z0 = height[y * w + x]
                if (z0 >= WALL) continue
                var hit = 0
                for (s in across) {
                    var k = 1
                    while (z0 + k * G <= WALL) {
                        val xx = (x - s * k).toInt(); val yy = (y - s * .8f * k).toInt()
                        if (xx < 0 || yy < 0) break
                        if (height[yy * w + xx] >= z0 + k * G) { hit++; break }
                        k++
                    }
                }
                shade[y * w + x] = hit / 6f
            }
            val soft = blur(shade, w, h, 1)
            val near = blur(blur(height, w, h, 4), w, h, 4); val wide = blur(blur(height, w, h, 12), w, h, 12)
            return FloatArray(w * h) { i ->
                var l = 1 - soft[i]
                l *= 1 - min(.7f, max(0f, near[i] - height[i]) / 420) * .9f
                l *= 1 - min(.4f, max(0f, wide[i] - height[i]) / 420) * .8f
                if (grain != null && kind[i] == FLOOR) l *= grain[i]
                l
            }
        }

        private val wet = Regex("kitchen|bath|laundry|toilet|ensuite|en-suite|shower|powder|wc|lavatory", RegexOption.IGNORE_CASE)
        private val soft = Regex("bed|nursery|lounge|living", RegexOption.IGNORE_CASE)

        /** Tiles, carpet or boards, going by the room's name. */
        private fun grain(rooms: List<RoomArea>, quarter: Int, left: Float, top: Float, w: Int, h: Int): FloatArray {
            val out = FloatArray(w * h) { 1f }
            fun mod(a: Int, b: Int) = Math.floorMod(a, b)
            for (room in rooms) {
                val o = room.outline.map { turn(it.x, it.y, quarter) }.map { Point((it.x - left) / G, (-it.y - top) / G) }
                if (o.size < 3) continue
                val look = if (wet.containsMatchIn(room.name)) 0 else if (soft.containsMatchIn(room.name)) 1 else 2
                val x0 = o.minOf { it.x }.toInt(); val y0 = o.minOf { it.y }.toInt()
                for (y in max(0, y0) until min(h, o.maxOf { it.y }.toInt() + 1)) {
                    val cuts = o.indices.mapNotNull { i ->
                        val a = o[i]; val b = o[(i + 1) % o.size]
                        if ((a.y > y + .5f) != (b.y > y + .5f)) a.x + (y + .5f - a.y) / (b.y - a.y) * (b.x - a.x) else null
                    }.sorted()
                    for (pair in cuts.chunked(2)) if (pair.size == 2) for (x in max(0, pair[0].toInt()) until min(w, pair[1].toInt() + 1)) {
                        val i = x - x0; val j = y - y0
                        out[y * w + x] = when (look) {
                            0 -> if (mod(i, 24) == 0 || mod(j, 24) == 0) .86f else 1 - mod(i / 24 * 7 + j / 24 * 5, 3) * .02f
                            1 -> .93f + abs(i * 73856093 xor j * 19349663) % 100 / 100f * .07f
                            else -> { val row = i / 7; val along = j + row * 37 % 56; if (mod(i, 7) == 0 || mod(along, 56) == 0) .89f else 1 - mod(row * 13 + along / 56 * 7, 5) * .015f }
                        }
                    }
                }
            }
            return out
        }

        private fun mix(a: Int, b: Int, t: Float): Int {
            val k = t.coerceIn(0f, 1f)
            fun part(s: Int) = ((a shr s and 255) * (1 - k) + (b shr s and 255) * k).toInt() shl s
            return (255 shl 24) or part(16) or part(8) or part(0)
        }
    }
}
