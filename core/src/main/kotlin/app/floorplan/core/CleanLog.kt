package app.floorplan.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Finished cleans with the map and the path driven, kept on this phone. The NEO 2.0 family has no known history
 * service with maps, and what the robot itself remembers is only its latest path.
 */
class CleanLog(private val dir: File) {
    private fun folder(did: String) = File(dir, md5(did))
    private fun file(did: String, id: String) = File(folder(did), md5(id))

    @Synchronized fun has(did: String, id: String) = file(did, id).exists()

    /** A clean saved again under the same id, after a recharge for instance, replaces the shorter one. */
    @Synchronized fun save(did: String, record: CleaningRecord, map: FloorMap) {
        val to = file(did, record.id); to.parentFile!!.mkdirs()
        val part = File(to.path + ".part")
        DataOutputStream(GZIPOutputStream(part.outputStream())).use { out ->
            out.writeInt(VERSION)
            out.writeUTF(record.id); out.writeLong(record.startedAt); out.writeInt(record.seconds); out.writeInt(record.areaM2); out.writeBoolean(record.exact)
            out.writeUTF(map.id); out.writeInt(map.rotation)
            out.writeBoolean(map.dock != null); map.dock?.let { out.writeFloat(it.x); out.writeFloat(it.y); out.writeFloat(it.degrees) }
            out.writeInt(map.rooms.size); map.rooms.forEach { out.writeInt(it.id); out.writeUTF(it.name); out.points(it.outline) }
            out.points(map.trace)
            val r = map.raster?.cropped()
            out.writeBoolean(r != null)
            if (r != null) { out.writeInt(r.width); out.writeInt(r.height); out.writeFloat(r.originX); out.writeFloat(r.originY); out.writeFloat(r.cellMm); out.write(r.cells) }
        }
        to.delete()
        if (!part.renameTo(to)) throw IOException("Couldn't keep the clean")
        read(did).drop(KEEP).forEach { (f, _) -> f.delete() }
    }

    @Synchronized fun list(did: String): List<CleaningRecord> = read(did).map { it.second }

    @Synchronized fun map(did: String, id: String): FloorMap? = runCatching {
        open(file(did, id)).use { d ->
            head(d)
            val map = d.readUTF(); val rotation = d.readInt()
            val dock = if (d.readBoolean()) Pose(d.readFloat(), d.readFloat(), d.readFloat()) else null
            val rooms = List(d.readInt()) { RoomArea(d.readInt(), d.readUTF(), d.points()) }
            val trace = d.points()
            val raster = if (!d.readBoolean()) null else {
                val w = d.readInt(); val h = d.readInt(); val x = d.readFloat(); val y = d.readFloat(); val mm = d.readFloat()
                Raster(w, h, x, y, mm, ByteArray(w * h).also(d::readFully))
            }
            FloorMap(map, emptyList(), raster, rooms, emptyList(), dock, null, trace, rotation)
        }
    }.getOrNull()

    @Synchronized fun forget(did: String) { folder(did).deleteRecursively() }

    private fun open(f: File) = DataInputStream(GZIPInputStream(f.inputStream()).buffered())
    private fun head(d: DataInputStream): CleaningRecord {
        if (d.readInt() != VERSION) throw IOException("Another version")
        return CleaningRecord(d.readUTF(), d.readLong(), d.readInt(), d.readInt(), null, null, true, d.readBoolean())
    }
    /** Newest first. A file that can't be read is passed over, not fatal. */
    private fun read(did: String) = folder(did).listFiles().orEmpty().filter { !it.name.endsWith(".part") }
        .mapNotNull { f -> runCatching { f to open(f).use(::head) }.getOrNull() }.sortedByDescending { it.second.startedAt }

    private fun DataOutputStream.points(list: List<Point>) { writeInt(list.size); list.forEach { writeFloat(it.x); writeFloat(it.y) } }
    private fun DataInputStream.points() = List(readInt()) { Point(readFloat(), readFloat()) }

    private companion object { const val VERSION = 1; const val KEEP = 40 }
}

/** Without the empty surroundings, which are most of a robot's map. */
internal fun Raster.cropped(): Raster {
    var l = width; var r = -1; var b = height; var t = -1
    for (y in 0 until height) for (x in 0 until width) if (cells[y * width + x].toInt() != 0) { if (x < l) l = x; if (x > r) r = x; if (y < b) b = y; if (y > t) t = y }
    if (r < 0) return this
    val w = r - l + 1; val h = t - b + 1
    return Raster(w, h, originX + l * cellMm, originY + b * cellMm, cellMm, ByteArray(w * h) { cells[(b + it / w) * width + l + it % w] })
}
