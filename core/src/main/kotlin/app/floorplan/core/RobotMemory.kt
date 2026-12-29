package app.floorplan.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.*

/** What a robot was doing when it was last heard. Only ever shown, never acted on. */
data class LastSeen(val activity: Activity, val battery: Int?, val at: Long)

/**
 * The robots of each account as last seen, so opening the app has something to show before any server answers.
 * Settings are left out on purpose: a clean skips sending a setting it believes the robot already has.
 */
class RobotMemory(private val dir: File) {
    internal class Kept(val device: Device, val has: Set<Capability>, val numbered: Boolean, val v2: Boolean, val newSchedules: Boolean, val last: LastSeen?)

    private fun file(uid: String) = File(dir, md5(uid))

    @Synchronized internal fun load(uid: String): List<Kept> = runCatching {
        (json.parseToJsonElement(file(uid).readText()) as JsonArray).map { e ->
            val names = (e.jsonObject["has"] as JsonArray).map { it.jsonPrimitive.content }.toSet()
            val activity = Activity.entries.firstOrNull { it.name == e.text("activity") }
            Kept(
                Device(e.text("did")!!, e.text("class")!!, e.text("resource")!!, e.text("name")!!, e.text("model")!!, e.text("photo"), e.text("serial").orEmpty(), e.text("host"), null, e.text("layout").orEmpty()),
                Capability.entries.filter { it.name in names }.toSet(), e.on("numbered") == true, e.on("v2") == true, e.on("newSchedules") == true,
                activity?.let { LastSeen(it, e.num("battery"), e.text("at")?.toLongOrNull() ?: 0) },
            )
        }
    }.getOrDefault(emptyList())

    @Synchronized internal fun save(uid: String, robots: List<Kept>) {
        dir.mkdirs()
        val part = File(file(uid).path + ".part")
        part.writeText(JsonArray(robots.map { k ->
            val d = k.device
            obj("did" to d.did, "class" to d.clazz, "resource" to d.resource, "name" to d.name, "model" to d.model, "photo" to d.photo, "serial" to d.serial, "host" to d.host, "layout" to d.layout,
                "has" to k.has.map { it.name }, "numbered" to k.numbered, "v2" to k.v2, "newSchedules" to k.newSchedules, "activity" to k.last?.activity?.name, "battery" to k.last?.battery, "at" to k.last?.at)
        }).toString())
        file(uid).delete(); part.renameTo(file(uid))
    }

    @Synchronized internal fun forget(uid: String) { file(uid).delete() }

    /** The outline of a robot's map exactly as it sent it, so its checksums can be compared. */
    private fun outline(did: String) = File(dir, "outline-" + md5(did))

    @Synchronized internal fun pieces(did: String): Pair<String, Map<Int, ByteArray>>? = runCatching {
        DataInputStream(GZIPInputStream(outline(did).inputStream()).buffered()).use { d ->
            d.readUTF() to List(d.readInt()) { d.readInt() to ByteArray(d.readInt()).also(d::readFully) }.toMap()
        }
    }.getOrNull()

    @Synchronized internal fun savePieces(did: String, map: String, pieces: Map<Int, ByteArray>) {
        dir.mkdirs()
        val part = File(outline(did).path + ".part")
        DataOutputStream(GZIPOutputStream(part.outputStream()).buffered()).use { out ->
            out.writeUTF(map); out.writeInt(pieces.size)
            pieces.forEach { (i, bytes) -> out.writeInt(i); out.writeInt(bytes.size); out.write(bytes) }
        }
        outline(did).delete(); part.renameTo(outline(did))
    }

    @Synchronized internal fun forgetPieces(did: String) { outline(did).delete() }
}
