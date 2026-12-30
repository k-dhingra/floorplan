package app.floorplan.core

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*

/**
 * Debugging mode: what this app, the robots and other apps say to each other, a line each, kept in [folder] until it is shared or deleted.
 * Nothing is written while it is off. Private details are taken out before a line is written, not when it is shared.
 */
class DebugLog(private val folder: File, on: Boolean = false, private val limit: Long = 4_000_000, private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile var on = on
        private set
    private val current = File(folder, "debug.log")
    private val older = File(folder, "debug-older.log")
    /** One thread, so lines stay in order and nobody waits for the disk. */
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "debug-log").apply { isDaemon = true } }

    /** [about] says which app and phone this is. */
    fun turn(on: Boolean, about: String) {
        if (on == this.on) return
        if (on) { this.on = true; note("app") { "debugging on. $about" } } else { note("app") { "debugging off" }; this.on = false }
    }

    /** [text] is only worked out while debugging is on, and a fault in it never reaches the caller. */
    fun note(kind: String, text: () -> String) {
        if (!on) return
        val line = line(kind, runCatching(text).getOrElse { "couldn't describe this: $it" })
        writer.execute { append(line) }
    }

    /** Waits for the disk, because the app is about to end. */
    fun crash(e: Throwable) {
        if (!on) return
        val line = line("crash", e.stackTraceToString())
        runCatching { writer.submit { append(line) }.get(2, TimeUnit.SECONDS) }
    }

    fun size(): Long = current.length() + older.length()

    fun clear() { settle(); writer.submit { current.delete(); older.delete() }.get() }

    /** Everything recorded, oldest first, below [heading]. */
    fun export(to: File, heading: String) {
        settle()
        to.parentFile?.mkdirs()
        to.outputStream().use { out ->
            out.write((hidden(heading).trimEnd() + "\n\n").toByteArray())
            for (part in listOf(older, current)) if (part.exists()) part.inputStream().use { it.copyTo(out) }
        }
    }

    /** Returns once everything noted so far is on disk. */
    fun settle() { runCatching { writer.submit { }.get(5, TimeUnit.SECONDS) } }

    private fun line(kind: String, text: String) = "${time.format(Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault()))} ${kind.padEnd(7)} ${hidden(text)}\n"

    private fun append(line: String) {
        runCatching {
            folder.mkdirs()
            if (current.length() > limit) { older.delete(); current.renameTo(older) }
            current.appendText(line)
        }
    }

    companion object {
        private val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
        private val secret = setOf(
            "token", "accesstoken", "auth", "password", "encryptpwd", "encryptaccount", "encryptemail", "userid", "uid", "email", "nick",
            "ssid", "ip", "mac", "bssid", "sn", "sck", "did", "resource", "lat", "lon", "latitude", "longitude",
        )
        private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val bearer = Regex("Bearer\\s+\\S+")
        internal fun hidden(text: String) = text.replace(email, "(email)").replace(bearer, "Bearer (hidden)")

        private val drawing = setOf("value", "piecevalue", "tracevalue", "map", "trace", "info", "outline", "center")

        /** Without private details. Long text is cut at [longest], and a [map]'s shapes are left out however short they are. */
        internal fun safe(e: JsonElement?, longest: Int = 600, map: Boolean = false): JsonElement = when (e) {
            null -> JsonNull
            is JsonObject -> JsonObject(e.mapValues { (k, v) -> if (k.lowercase() in secret && v !is JsonNull) JsonPrimitive("(hidden)")
                else if (map && k.lowercase() in drawing && v is JsonPrimitive && v.isString) JsonPrimitive("(${v.content.length} characters)") else safe(v, if (k == "jsonStr") 4_000 else longest, map) })
            is JsonArray -> JsonArray(e.map { safe(it, longest, map) })
            is JsonPrimitive -> if (e.isString && e.content.length > longest) JsonPrimitive("${e.content.take(40)}... (${e.content.length} characters)") else e
        }

        /** What was said about [name]. Maps and paths say where walls and furniture are. */
        internal fun said(name: String, data: JsonElement?) = if (data == null) "" else " " + ("Map" in name || "Trace" in name || name.startsWith("3000")).let { map -> safe(data, if (map) 60 else 600, map) }

        /** The same robot always gets the same tag, which doesn't give its real id away. */
        internal fun tag(did: String, clazz: String) = "$clazz#${md5("floorplan$did").take(4)}"
    }
}
