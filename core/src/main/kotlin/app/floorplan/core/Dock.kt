package app.floorplan.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** On the dock by its own account, whatever position it reports. */
val RobotState.onDock get() = when (activity) {
    Activity.Charging, Activity.Docked, Activity.DryingMop, Activity.Emptying, Activity.WashingMop -> true
    Activity.Error -> charging == true
    else -> false
}

/**
 * The way a robot leaves its dock, in degrees: towards open floor, with the dock's back to the wall.
 * Worked out from the map, because robots don't agree on what the dock's own angle means. It only settles ties.
 */
fun FloorMap.dockFacing(): Float {
    val at = dock ?: return 0f
    val r = raster ?: return 0f
    fun cell(x: Float, y: Float): Int {
        val cx = floor((x - r.originX) / r.cellMm).toInt(); val cy = floor((y - r.originY) / r.cellMm).toInt()
        return if (cx in 0 until r.width && cy in 0 until r.height) r.cells[cy * r.width + cx].toInt() else 0
    }
    fun room(way: Float): Float {
        val a = Math.toRadians(way.toDouble()); val dx = cos(a).toFloat(); val dy = sin(a).toFloat()
        var open = 0f
        for (far in 50..1000 step 50) {
            val row = (-200..200 step 50).map { cell(at.x + dx * far - dy * it, at.y + dy * far + dx * it) }
            if (row.count { it == 2 } > row.size / 2) break // What lies beyond a wall is another room.
            open += row.count { it == 1 || it == 3 } / row.size.toFloat()
        }
        return open
    }
    // Floor to the sides is open too, so what counts is open in front and closed behind.
    return listOf(0f, 90f, 180f, 270f).maxBy { way -> room(way) - room(way + 180) + .5f * abs(cos(Math.toRadians((way - at.degrees).toDouble()))).toFloat() }
}
