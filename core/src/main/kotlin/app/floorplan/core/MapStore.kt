package app.floorplan.core

import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.CRC32
import org.tukaani.xz.LZMAInputStream

/** Ecovacs LZMA omits the high half of the size field; put the four zero bytes back. */
internal fun inflate(text: String): ByteArray {
    val raw = Base64.getDecoder().decode(text)
    require(raw.size > 8) { "Too short" }
    return LZMAInputStream(ByteArrayInputStream(raw.copyOf(8) + ByteArray(4) + raw.copyOfRange(8, raw.size))).use { it.readBytes() }
}

/** One robot's map as it arrives in pieces. Not thread-safe; owned by the service's single dispatcher. */
internal class MapStore {
    var id: String? = null; private set
    var maps = emptyList<SavedMap>()
    var rotation = 0
    var dock: Pose? = null
    var robot: Pose? = null
    val rooms = LinkedHashMap<Int, RoomArea>()
    private val boundaries = LinkedHashMap<Pair<BoundaryKind, Int>, Boundary>()
    private val trace = ArrayList<Point>()
    private val pieces = arrayOfNulls<ByteArray>(64)
    private val sums = LongArray(64) { EMPTY }
    private var raster: Raster? = null
    private var stale = false

    /** Null when the robot has no map at all. */
    fun use(mapId: String?) {
        if (id == mapId) return
        // The path can arrive before the robot has said which map it is on.
        if (id != null) trace.clear()
        id = mapId
        rooms.clear(); boundaries.clear(); pieces.fill(null); sums.fill(EMPTY); raster = null; checked = false
        // Pieces kept from last time. The robot's list of checksums then decides which are still right.
        seed?.takeIf { it.first == mapId }?.second?.forEach { (i, bytes) -> put(i, bytes) }
        seed = null
    }

    /** A whole map in one message, from the NEO 2.0 family. */
    fun whole(map: NumberedMap, names: Map<Int, String>) {
        raster = map.raster(); stale = false
        map.dock?.let { dock = it }
        rooms.clear()
        names.forEach { (room, name) -> map.outline(room)?.let { rooms[room] = RoomArea(room, name, it) } }
    }
    /** Names the path being followed, so the same clean isn't kept twice. */
    var traceId: String? = null
    /** A part that overlaps what is already here replaces it. */
    fun follow(from: Int, points: List<Point>) { if (from < trace.size) trace.subList(from.coerceAtLeast(0), trace.size).clear(); trace += points }
    val steps get() = trace.size
    fun path(): List<Point> = trace.toList()
    /** Whether there is anything to draw. */
    val drawable get() = id != null && (raster != null || rooms.isNotEmpty() || checked && pieces.any { it != null })
    /** The robot has said which pieces are current. */
    private var checked = false
    var seed: Pair<String, Map<Int, ByteArray>>? = null
    fun pieces(): Pair<String, Map<Int, ByteArray>>? = id?.let { map -> pieces.withIndex().mapNotNull { (i, b) -> b?.let { i to it } }.toMap().takeIf { checked && it.isNotEmpty() }?.let { map to it } }

    /** Records which pieces the robot has and returns the indexes that need fetching. */
    fun outdated(remote: List<Long>): List<Int> = remote.also { checked = true }.take(64).withIndex().filter { (i, sum) ->
        if (sum == EMPTY) { if (pieces[i] != null) { pieces[i] = null; sums[i] = EMPTY; stale = true }; false } else sums[i] != sum
    }.map { it.index }

    fun piece(index: Int, text: String) {
        if (index !in 0..63) return
        put(index, inflate(text))
    }

    private fun put(index: Int, bytes: ByteArray) {
        pieces[index] = bytes
        sums[index] = CRC32().apply { update(bytes) }.value
        stale = true
    }

    fun rooms(keep: Set<Int>) { rooms.keys.retainAll(keep) }
    fun boundaries(kind: BoundaryKind, keep: Set<Int>) { boundaries.keys.removeAll { it.first == kind && it.second !in keep } }
    fun boundary(b: Boundary) { boundaries[b.kind to b.id] = b }
    fun boundaries(): List<Boundary> = boundaries.values.toList()

    fun trace(start: Int, text: String) {
        if (start == 0) trace.clear()
        trace += tracePoints(text)
    }
    fun step(p: Pose) { trace.lastOrNull().let { if (it == null || it.x != p.x || it.y != p.y) trace += Point(p.x, p.y) } }
    fun clearTrace() = trace.clear()

    fun snapshot(): FloorMap? {
        val map = id ?: return null
        if (stale) { raster = draw(); stale = false }
        if (raster == null && rooms.isEmpty()) return null
        return FloorMap(map, maps, raster, rooms.values.sortedBy { it.id }, boundaries(), dock, robot, trace.toList(), rotation)
    }

    private fun draw(): Raster? {
        if (pieces.all { it == null }) return null
        val cells = ByteArray(SIZE * SIZE)
        pieces.forEachIndexed { n, bytes ->
            // Pieces run bottom to top, column by column; inside a piece the fast axis is y.
            bytes?.forEachIndexed { j, value ->
                val v = value.toInt() and 255
                if (v != 0 && j < 10_000) cells[(n % 8 * 100 + j % 100) * SIZE + n / 8 * 100 + j / 100] = when (v) { 2 -> 2; 3 -> 3; 4 -> 0; else -> 1 }
            }
        }
        return Raster(SIZE, SIZE, -20_000f, -20_000f, 50f, cells)
    }

    private companion object { const val SIZE = 800; const val EMPTY = 1295764014L }
}

/** Little-endian int16 pairs in centimetres, each followed by a flag byte. */
internal fun tracePoints(text: String): List<Point> {
    if (text.isBlank()) return emptyList()
    val b = inflate(text)
    fun short(i: Int) = (b[i].toInt() and 255 or (b[i + 1].toInt() shl 8)).toShort()
    return (0..b.size - 5 step 5).map { Point(short(it) * 10f, short(it + 2) * 10f) }
}

/** "x,y;x,y" for rooms, "[x,y,x,y]" for walls and areas. */
internal fun points(text: String): List<Point> =
    text.trim('[', ']', ' ').split(',', ';').mapNotNull { it.trim().toFloatOrNull() }.chunked(2).filter { it.size == 2 }.map { Point(it[0], it[1]) }
