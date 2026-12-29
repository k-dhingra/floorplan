package app.floorplan

import android.content.Context
import androidx.core.content.edit
import app.floorplan.core.Depth
import app.floorplan.core.RobotId
import app.floorplan.core.Suction
import app.floorplan.core.Water
import app.floorplan.core.WorkMode
import app.floorplan.core.Point
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class SavedClean(
    val name: String, val rooms: List<Int>, val suction: Suction?, val water: Water?,
    val mode: WorkMode?, val passes: Int, val edges: Boolean?,
    /** Room numbers only mean something on this map. Null for cleans saved before the app knew. */
    val map: String? = null,
    val depth: Depth? = null,
    /** Drawn zones, in order, when it cleans those instead of rooms. */
    val zones: List<Draft> = emptyList(),
)

/** Rooms or zones with their options, kept on this phone. */
class SavedCleans(context: Context) {
    private val prefs = context.getSharedPreferences("cleans", Context.MODE_PRIVATE)
    val all = MutableStateFlow(prefs.all.mapValues { read(it.value as String) })

    private val views = context.getSharedPreferences("map-view", Context.MODE_PRIVATE)
    /** Quarter turns added to a map on this phone. */
    val turns = MutableStateFlow(views.all.mapValues { it.value as Int })
    fun turn(robot: RobotId) {
        val next = ((turns.value[robot.did] ?: 0) + 1) % 4
        views.edit { putInt(robot.did, next) }
        turns.value = turns.value + (robot.did to next)
    }

    /** With a single map there is no doubt which one the older cleans mean. */
    fun belongTo(robot: RobotId, map: String) { if (of(robot).any { it.map == null }) write(robot, of(robot).map { if (it.map == null) it.copy(map = map) else it }) }
    fun put(robot: RobotId, clean: SavedClean) = write(robot, of(robot).filter { it.name != clean.name } + clean)
    fun remove(robot: RobotId, name: String) = write(robot, of(robot).filter { it.name != name })
    fun of(robot: RobotId) = all.value[robot.did].orEmpty()

    private fun write(robot: RobotId, list: List<SavedClean>) {
        val json = JSONArray(list.map {
            JSONObject().put("name", it.name).put("rooms", JSONArray(it.rooms)).put("suction", it.suction?.name)
                .put("water", it.water?.name).put("mode", it.mode?.name).put("passes", it.passes).put("edges", it.edges).put("map", it.map).put("depth", it.depth?.name)
                .put("zones", JSONArray(it.zones.flatMap { z -> listOf(z.a.x, z.a.y, z.b.x, z.b.y) }.map(Float::toDouble)))
        })
        prefs.edit { putString(robot.did, json.toString()) }
        all.value = all.value + (robot.did to list)
    }

    private fun read(text: String): List<SavedClean> = JSONArray(text).let { array ->
        List(array.length()) { i ->
            val o = array.getJSONObject(i)
            val rooms = o.getJSONArray("rooms")
            SavedClean(
                o.getString("name"), List(rooms.length()) { rooms.getInt(it) },
                o.optString("suction").takeIf(String::isNotEmpty)?.let(Suction::valueOf),
                o.optString("water").takeIf(String::isNotEmpty)?.let(Water::valueOf),
                o.optString("mode").takeIf(String::isNotEmpty)?.let(WorkMode::valueOf),
                o.getInt("passes"), if (o.has("edges")) o.getBoolean("edges") else null,
                o.optString("map").takeIf(String::isNotEmpty),
                o.optString("depth").takeIf(String::isNotEmpty)?.let(Depth::valueOf),
                o.optJSONArray("zones")?.let { z -> List(z.length()) { i -> z.getDouble(i).toFloat() }.chunked(4) { (ax, ay, bx, by) -> Draft(Point(ax, ay), Point(bx, by)) } }.orEmpty(),
            )
        }
    }
}
