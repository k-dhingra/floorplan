package app.floorplan.core

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/*
 * The DEEBOT NEO 2.0 family uses numbered topics on a separate Ecovacs service instead of named commands.
 * Learned from danielhelmstedt/ha-deebot-ngiot and tysonjtv/deebot-neo-2-hacs (both MIT) and Astute4185's captures.
 */
internal object Topic {
    const val STATUS = "10001"; const val MAP = "30001"
    const val START = "40001"; const val ROOMS = "40007"; const val PAUSE = "40009"; const val RESUME = "40011"
    const val DOCK = "40013"; const val STOP = "40015"; const val LOCATE = "40019"
    const val SUCTION = "50011"; const val WATER = "50013"; const val RESET_PART = "50017"; const val QUIET = "50019"
    const val VOLUME = "50023"; const val RESUME_AFTER_CHARGE = "50025"; const val CARPET = "50036"; const val CHILD_LOCK = "50038"
}

internal val numberedModels = setOf("q287s6", "eyfj07", "7s881f")

internal val statusFields = listOf(
    "battery", "chargeStatus", "pauseSwitch", "status", "workMode", "fanMode", "waterMode", "mopState", "cleanTime", "cleanArea",
    "cleanAreaTotal", "cleanCountTotal", "cleanTimeTotal", "volume", "childLock", "disturbSwitch", "breakCleanSwitch", "autoBoost",
    "consumables", "deviceInfo", "error",
)
internal val fans = mapOf("quiet" to Suction.Quiet, "auto" to Suction.Standard, "strong" to Suction.Max, "max" to Suction.MaxPlus)
internal val flows = mapOf("low" to Water.Low, "mid" to Water.Medium, "high" to Water.High)
internal val numberedParts = mapOf(Part.MainBrush to "rollBrush", Part.SideBrush to "sideBrush", Part.Filter to "filter", Part.UnitCare to "unitCare")

/** Live updates carry "status"; full reads carry "workMode". [seen] holds the newest of either. */
internal fun numberedActivity(seen: Map<String, JsonElement>): Activity? {
    val all = JsonObject(seen)
    val now = all.text("status") ?: all.text("workMode")
    val cleaning = now in setOf("clean", "cleaning", "smartClean", "areaClean", "spotClean", "singleClean", "auto", "select")
    return when {
        now in setOf("goCharge", "goCharging", "returning", "return_dock") -> Activity.Returning
        now in setOf("pause", "paused", "auto_pause") || cleaning && all.on("pauseSwitch") == true -> Activity.Paused
        cleaning -> Activity.Cleaning
        now != null || all.on("chargeStatus") == true -> Activity.Idle
        else -> null
    }
}

/** Raw LZ4 block, without a frame. Traces declare more bytes than they hold, so [size] is only an upper limit there. */
internal fun lz4(data: ByteArray, size: Int, exact: Boolean = true): ByteArray {
    require(size in 0..4_000_000) { "Unreasonable size" }
    val out = ByteArray(size)
    var i = 0; var n = 0
    fun more(first: Int): Int { var total = first; if (first == 15) do { val b = data[i++].toInt() and 255; total += b } while (b == 255); return total }
    while (i < data.size) {
        val token = data[i++].toInt() and 255
        val literals = more(token shr 4)
        data.copyInto(out, n, i, i + literals); i += literals; n += literals
        if (i >= data.size) break
        val back = (data[i].toInt() and 255) or ((data[i + 1].toInt() and 255) shl 8); i += 2
        require(back in 1..n) { "Bad offset" }
        repeat(more(token and 15) + 4) { out[n] = out[n - back]; n++ }
    }
    require(!exact || n == size) { "Got $n of $size bytes" }
    return out.copyOf(n)
}

private const val BACKGROUND = 127

/** The map's cells hold room numbers; anything outside the home is 127. */
internal class NumberedMap(d: JsonObject) {
    val id = d.text("mapId").orEmpty()
    val width = d.num("width") ?: 0
    val height = d.num("height") ?: 0
    /** Row 0 is the lowest y, as in [Raster]. */
    val cells: ByteArray
    private val cellMm = (d.num("resolution") ?: 5) * 10f
    private val left = ((d.num("xMin") ?: 0) - (d.num("totalWidth") ?: 0) / 2f) * cellMm
    private val low = ((d.num("totalHeight") ?: 0) / 2f - (d.num("yMax") ?: 0)) * cellMm
    val dock = numberedPose(d["chargePos"])

    init {
        val raw = lz4(Base64.getDecoder().decode(d.text("map").orEmpty()), d.num("lz4Len") ?: 0)
        require(width > 0 && height > 0 && raw.size == width * height) { "Map size mismatch" }
        cells = if ((d.num("direction") ?: 1) >= 0) raw else ByteArray(raw.size).also { for (y in 0 until height) raw.copyInto(it, (height - 1 - y) * width, y * width, (y + 1) * width) }
    }

    fun room(x: Int, y: Int) = if (x in 0 until width && y in 0 until height) cells[y * width + x].toInt() and 255 else BACKGROUND

    /** 255 has no room of that number and is drawn as an obstacle by other clients. */
    fun raster() = Raster(width, height, left, low, cellMm, ByteArray(cells.size) { when (cells[it].toInt() and 255) { BACKGROUND -> 0; 255 -> 2; else -> 1 } })

    /** The room's largest edge, walked cell by cell. Null when the map has no such cells. */
    fun outline(room: Int): List<Point>? {
        val next = HashMap<Long, ArrayDeque<Long>>()
        fun key(x: Int, y: Int) = x.toLong() shl 32 or y.toLong()
        fun edge(x1: Int, y1: Int, x2: Int, y2: Int) { next.getOrPut(key(x1, y1)) { ArrayDeque() }.addLast(key(x2, y2)) }
        for (y in 0 until height) for (x in 0 until width) if (room(x, y) == room) {
            if (room(x, y - 1) != room) edge(x, y, x + 1, y)
            if (room(x + 1, y) != room) edge(x + 1, y, x + 1, y + 1)
            if (room(x, y + 1) != room) edge(x + 1, y + 1, x, y + 1)
            if (room(x - 1, y) != room) edge(x, y + 1, x, y)
        }
        var best = emptyList<Long>()
        while (next.isNotEmpty()) {
            val start = next.keys.first(); var at = start
            val loop = ArrayList<Long>()
            do {
                loop += at
                val ways = next[at] ?: break
                val to = ways.removeFirst(); if (ways.isEmpty()) next.remove(at)
                at = to
            } while (at != start)
            if (loop.size > best.size) best = loop
        }
        if (best.size < 4) return null
        val points = best.map { (it shr 32).toInt() to it.toInt() }
        return points.filterIndexed { i, p ->
            val a = points[(i + points.size - 1) % points.size]; val b = points[(i + 1) % points.size]
            (p.first - a.first) * (b.second - p.second) != (p.second - a.second) * (b.first - p.first)
        }.map { (x, y) -> Point(left + x * cellMm, low + y * cellMm) }
    }
}

/** Centimetres on the wire, millimetres here. */
internal fun numberedPose(e: JsonElement?): Pose? = Pose(
    (e.text("x")?.toFloatOrNull() ?: return null) * 10, (e.text("y")?.toFloatOrNull() ?: return null) * 10, e.text("a")?.toFloatOrNull() ?: 0f,
)

internal fun numberedTrace(d: JsonObject): List<Point> {
    val raw = d.text("trace").orEmpty().ifEmpty { return emptyList() }
    val b = lz4(Base64.getDecoder().decode(raw), d.num("lz4Len") ?: 0, exact = false)
    fun short(i: Int) = (b[i].toInt() and 255 or (b[i + 1].toInt() shl 8)).toShort()
    return (0..b.size - 5 step 5).map { Point(short(it) * 10f, short(it + 2) * 10f) }
}

/** The shape of "error" isn't documented, so take any number found in it. */
internal fun numberedFault(e: JsonElement?): Int? = when (e) {
    is JsonPrimitive -> e.intOrNull ?: e.content.toIntOrNull()
    is JsonArray -> e.firstNotNullOfOrNull { item -> numberedFault(item).takeIf { it != 0 } }
    is JsonObject -> numberedFault(e["code"] ?: e["errorCode"])
    else -> null
}.takeIf { it != 0 }

internal fun JsonElement?.present() = this != null && this !is JsonNull
