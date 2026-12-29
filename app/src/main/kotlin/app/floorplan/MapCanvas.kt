package app.floorplan

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.floorplan.core.*
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val noGo get() = if (Ink.dark) Color(0xFFFF8F80) else Color(0xFFB5413A)
private val noMop get() = if (Ink.dark) Color(0xFF9CC4F2) else Color(0xFF2F5F96)

fun reliefColours() = if (Ink.dark) ReliefColours(Ink.paper.toArgb(), 0xFF4A7C86.toInt(), 0xFF173E47.toInt(), 0xFF123740.toInt(), 0xFF2C5C66.toInt(), 0xFF173F48.toInt(), 0xFF04161A.toInt(), .62f)
else ReliefColours(Ink.paper.toArgb(), 0xFFFFFFFF.toInt(), 0xFFB9CACD.toInt(), 0xFFA3B7BB.toInt(), 0xFFD9E4E5.toInt(), 0xFFA9BCBF.toInt(), 0xFF12434E.toInt(), .42f)

/** Off the main thread, in strips, so it takes a fraction of a blink. */
suspend fun Relief.picture(width: Int, height: Int, scale: Float, originX: Float, originY: Float, colours: ReliefColours): ImageBitmap = withContext(Dispatchers.Default) {
    val pixels = IntArray(width * height)
    val strip = height / 8 + 1
    coroutineScope { (0 until height step strip).map { from -> async { draw(pixels, width, from, min(height, from + strip), scale, originX, originY, colours) } }.awaitAll() }
    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Robot millimetres to screen pixels: quarter turns, then fit, pan and zoom, with depth foreshortened. */
class View(private val size: IntSize, area: Zone, val quarter: Int, val zoom: Float, val pan: Offset) {
    private val a = Relief.turn(area.left, area.bottom, quarter)
    private val b = Relief.turn(area.right, area.top, quarter)
    // The allowance keeps the far wall's height and the near edge's shadow inside the picture.
    val scale = zoom * .98f * min(size.width / (abs(a.x - b.x) + 500f), size.height / (abs(a.y - b.y) * LEAN + 750f))
    val originX = size.width / 2f + pan.x - (a.x + b.x) / 2 * scale
    val originY = size.height / 2f + pan.y + ((a.y + b.y) / 2 * LEAN + 60f) * scale
    fun screen(x: Float, y: Float) = Relief.turn(x, y, quarter).let { Offset(originX + it.x * scale, originY - it.y * LEAN * scale) }
    fun screen(p: Point) = screen(p.x, p.y)
    fun world(o: Offset): Point = Relief.unturn((o.x - originX) / scale, (originY - o.y) / LEAN / scale, quarter)
}

/** A finished picture of the model and the view it was made for. While a finger moves it is stretched to match. */
private class Drawn(val image: ImageBitmap, val view: View, val size: IntSize)

fun RoomArea.contains(p: Point): Boolean {
    var inside = false
    var j = outline.lastIndex
    for (i in outline.indices) {
        val a = outline[i]; val b = outline[j]
        if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
        j = i
    }
    return inside
}

internal fun RoomArea.middle(): Point {
    val mean = Point(outline.map { it.x }.average().toFloat(), outline.map { it.y }.average().toFloat())
    if (contains(mean)) return mean
    // L-shaped rooms: take the widest horizontal span through a few rows instead.
    val low = outline.minOf { it.y }; val high = outline.maxOf { it.y }
    return (1..9).mapNotNull { step ->
        val y = low + (high - low) * step / 10
        val xs = outline.indices.mapNotNull { i ->
            val a = outline[i]; val b = outline[(i + 1) % outline.size]
            if ((a.y > y) != (b.y > y)) a.x + (y - a.y) / (b.y - a.y) * (b.x - a.x) else null
        }.sorted()
        xs.chunked(2).filter { it.size == 2 }.maxByOrNull { it[1] - it[0] }?.let { (it[1] - it[0]) to Point((it[0] + it[1]) / 2, y) }
    }.maxByOrNull { it.first }?.second ?: mean
}

/** A rectangle or line being drawn, in robot millimetres. */
data class Draft(val a: Point, val b: Point, val line: Boolean = false) {
    fun zone() = Zone(min(a.x, b.x), max(a.y, b.y), max(a.x, b.x), min(a.y, b.y))
    fun points() = if (line) listOf(a, b) else zone().run { listOf(Point(left, top), Point(left, bottom), Point(right, bottom), Point(right, top)) }
}

/** A room's name, where it goes and whether it had to be turned to fit. */
private class Name(val room: RoomArea, val text: TextLayoutResult, val at: Offset, val upright: Boolean)

@Composable
fun MapCanvas(
    map: FloorMap, modifier: Modifier = Modifier, selected: List<Int> = emptyList(), drafts: List<Draft> = emptyList(),
    marked: Boundary? = null, showTrace: Boolean = true, pickable: Boolean = false, docked: Boolean = false,
    /** The draft that buttons act on, when there are several. */
    active: Int = 0,
    /** Inside a scrolling page: one finger scrolls the page, two still move and zoom the map. */
    still: Boolean = false,
    onDraft: (Int, Draft) -> Unit = { _, _ -> }, onTap: (Point) -> Unit = {},
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember(map.id, map.rotation) { mutableFloatStateOf(1f) }
    var pan by remember(map.id, map.rotation) { mutableStateOf(Offset.Zero) }
    val area = remember(map.raster, map.rooms) { Relief.extent(map.raster, map.rooms) ?: Zone(-3000f, 3000f, 3000f, -3000f) }
    // A home longer than the screen is wide is stood on end, so it can be drawn as large as possible.
    val along = (map.rotation / 90).mod(2) == 1
    val wide = if (along) area.top - area.bottom else area.right - area.left; val tall = if (along) area.right - area.left else area.top - area.bottom
    val quarter = (map.rotation / 90 + if (size.height > size.width && wide > tall * 1.15f) 1 else 0).mod(4)
    val view = View(size, area, quarter, zoom, pan)
    val latest by rememberUpdatedState(view)
    val latestDrafts by rememberUpdatedState(drafts)
    val latestTap by rememberUpdatedState(onTap)
    val latestDraft by rememberUpdatedState(onDraft)

    val relief by produceState<Relief?>(null, map.raster, map.rooms, quarter, size == IntSize.Zero) {
        // A map arriving in pieces is modelled once they have settled, not once for each.
        if (value != null) delay(150)
        value = if (size == IntSize.Zero) null else map.raster?.let { r -> withContext(Dispatchers.Default) { Relief.of(r, map.rooms, quarter) } }
    }
    var drawn by remember { mutableStateOf<Drawn?>(null) }
    val dark = Ink.dark
    LaunchedEffect(relief, size, zoom, pan, dark) {
        val model = relief ?: return@LaunchedEffect
        if (drawn != null) delay(90) // Wait for the finger to stop.
        drawn = Drawn(model.picture(size.width, size.height, view.scale, view.originX, view.originY, reliefColours()), view, size)
    }
    val shown by animateFloatAsState(if (drawn == null) 0f else 1f, tween(260), label = "map")
    val lights = map.rooms.associate { room -> key(room.id) { room.id to animateFloatAsState(if (room.id in selected) 1f else 0f, tween(240), label = "room") } }

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val names = remember(view.scale, view.originX, view.originY, quarter, map.rooms, map.boundaries, map.raster, map.dock, selected, dark, density) {
        if (size == IntSize.Zero) emptyList() else map.rooms.mapNotNull { name(view, measurer, map, it, selected.indexOf(it.id), with(density) { 9.dp.toPx() }) }
    }
    val dock = remember(map.dock, map.raster) { map.dock?.let { it.copy(degrees = map.dockFacing()) } }
    val stripes = remember(map.trace, quarter) { stripes(map.trace, quarter) }
    val words = map.rooms.joinToString { it.name + if (it.id in selected) ", selected" else "" }

    Box(modifier.onSizeChanged { size = it }) {
        Canvas(
            Modifier.fillMaxSize().semantics { contentDescription = "Map. $words" }
            .pointerInput(map.id, map.rotation) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val reach = 28.dp.toPx()
                    val grabbed = latestDrafts.withIndex().reversed().firstNotNullOfOrNull { (i, d) ->
                        val a = latest.screen(d.a); val b = latest.screen(d.b)
                        // The middle third always moves the shape, however small it is drawn.
                        val middle = !d.line && abs(down.position.x - (a.x + b.x) / 2) < abs(a.x - b.x) / 6 && abs(down.position.y - (a.y + b.y) / 2) < abs(a.y - b.y) / 6
                        when {
                            middle -> Triple(i, d, 2)
                            (a - down.position).getDistance() < reach -> Triple(i, d, 0)
                            (b - down.position).getDistance() < reach -> Triple(i, d, 1)
                            down.position.x in min(a.x, b.x)..max(a.x, b.x) && down.position.y in min(a.y, b.y)..max(a.y, b.y) -> Triple(i, d, 2)
                            else -> null
                        }
                    }
                    var moved = 0f
                    var fingers = 1
                    val start = latest.world(down.position)
                    do {
                        val event = awaitPointerEvent()
                        val change = event.calculatePan()
                        moved += change.getDistance()
                        fingers = max(fingers, event.changes.size)
                        if (moved > viewConfiguration.touchSlop || event.changes.size > 1) {
                            if (grabbed != null && event.changes.size == 1) {
                                val now = latest.world(event.changes[0].position)
                                val (i, d, part) = grabbed
                                val dx = now.x - start.x; val dy = now.y - start.y
                                latestDraft(i, d.copy(
                                    a = if (part != 1) Point(d.a.x + dx, d.a.y + dy) else d.a,
                                    b = if (part != 0) Point(d.b.x + dx, d.b.y + dy) else d.b,
                                ))
                            } else if (still && event.changes.size == 1) continue
                            else {
                                val next = (zoom * event.calculateZoom()).coerceIn(1f, 6f)
                                val centre = event.calculateCentroid(false).takeIf { it.isSpecified } ?: Offset.Zero
                                val middle = Offset(size.width / 2f, size.height / 2f)
                                pan = ((pan + middle - centre) * (next / zoom) + centre - middle + change).let {
                                    Offset(it.x.coerceIn(-size.width * next / 2, size.width * next / 2), it.y.coerceIn(-size.height * next / 2, size.height * next / 2))
                                }
                                zoom = next
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    // An even pinch hardly moves its centre, but it is no tap.
                    if (fingers == 1 && moved <= viewConfiguration.touchSlop) { if (grabbed == null) latestTap(latest.world(down.position)) else latestDraft(grabbed.first, grabbed.second) }
                }
            },
        ) {
            val d = drawn ?: return@Canvas
            // Everything on the floor lies under the model, whose walls and surroundings then cover any overspill.
            val k = view.scale / d.view.scale
            val corner = Offset(view.originX - d.view.originX * k, view.originY - d.view.originY * k)
            clipRect(corner.x, corner.y, corner.x + d.size.width * k, corner.y + d.size.height * k) {
                drawRect(Ink.floor, alpha = shown)
                map.rooms.forEach { room -> val on = lights[room.id]?.value ?: 0f; if (on > 0f) drawPath(outline(view, room.outline), Ink.lit, alpha = on) }
                if (showTrace) withTransform({ translate(view.originX, view.originY); scale(view.scale, view.scale * LEAN, Offset.Zero) }) {
                    stripes.forEach { (path, back) -> drawPath(path, if (back) Ink.swathBack else Ink.swath, style = Stroke(310f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
                }
                map.boundaries.forEach { boundary(view, it, it == marked) }
            }
            withTransform({ translate(corner.x, corner.y); scale(k, k, Offset.Zero) }) { drawImage(d.image, alpha = shown) }
            drafts.forEachIndexed { i, d -> draft(view, d, if (drafts.size > 1) measurer.measure("${i + 1}", Type.title.copy(color = Ink.main)) else null, i == active) }
            names.forEach { label(it) }
            // Its own position can be off by the thickness of a wall, but on the dock there is only one place it can be.
            val robot = if (docked && dock != null) dock.near((ROBOT + 85) * enlarged(view) - BACK).let { Pose(it.x, it.y, dock.degrees) } else map.robot
            val behind = dock != null && robot != null && view.screen(robot.x, robot.y).y < view.screen(dock.near(-BACK / 2)).y
            if (behind) robot(view, robot!!)
            dock?.let { dock(view, it) }
            if (!behind) robot?.let { robot(view, it) }
        }
        // Touches go to the canvas; these only let screen readers find and pick a room.
        if (pickable) names.forEach { n ->
            val w = if (n.upright) n.text.size.height else n.text.size.width; val h = if (n.upright) n.text.size.width else n.text.size.height
            Box(Modifier.offset { IntOffset((n.at.x - w / 2f).roundToInt(), (n.at.y - h / 2f).roundToInt()) }.size(with(density) { w.toDp() }, with(density) { h.toDp() }).semantics {
                contentDescription = n.room.name; role = Role.Checkbox
                toggleableState = if (n.room.id in selected) ToggleableState.On else ToggleableState.Off
                onClick { latestTap(latest.world(n.at)); true }
            })
        }
    }
}

/** A flat plan with the path on it, for a list. */
@Composable
fun SmallMap(map: FloorMap, modifier: Modifier = Modifier) {
    val area = remember(map) { Relief.extent(map.raster, map.rooms) } ?: return
    BoxWithConstraints(modifier) {
        val size = IntSize(constraints.maxWidth, constraints.maxHeight)
        val along = (map.rotation / 90).mod(2) == 1
        val wide = if (along) area.top - area.bottom else area.right - area.left; val tall = if (along) area.right - area.left else area.top - area.bottom
        // Stood on end by the same rule as the large map on a phone.
        val quarter = (map.rotation / 90 + if (wide > tall * 1.15f) 1 else 0).mod(4)
        val view = remember(size, area, quarter) { View(size, area, quarter, 1f, Offset.Zero) }
        val floor = remember(view, map.rooms) { Path().apply { map.rooms.forEach { addPath(outline(view, it.outline)) } } }
        val path = remember(map.trace, quarter) { stripes(map.trace, quarter) }
        Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Map of this clean" }) {
            drawPath(floor, Ink.paper)
            clipPath(floor) {
                withTransform({ translate(view.originX, view.originY); scale(view.scale, view.scale * LEAN, Offset.Zero) }) {
                    path.forEach { (p, _) -> drawPath(p, Ink.swath, style = Stroke(310f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
                }
            }
            map.rooms.forEach { drawPath(outline(view, it.outline), Ink.muted, style = Stroke(1.dp.toPx())) }
        }
    }
}

/** The trail as broad strokes, split wherever the robot turns back, in millimetres on the turned plan. */
private fun stripes(trace: List<Point>, quarter: Int): List<Pair<Path, Boolean>> {
    if (trace.size < 2) return emptyList()
    val out = ArrayList<Pair<Path, Boolean>>()
    var from = Relief.turn(trace[0].x, trace[0].y, quarter)
    var heading: Boolean? = null
    for (p in trace) {
        val at = Relief.turn(p.x, p.y, quarter)
        val dx = at.x - from.x; val dy = at.y - from.y
        if (hypot(dx, dy) < 60) continue // Jitter would flip the shade.
        val back = if (abs(dx) > abs(dy)) dx < 0 else dy < 0
        if (back != heading) { out += Path().apply { moveTo(from.x, -from.y) } to back; heading = back }
        out.last().first.lineTo(at.x, -at.y)
        from = at
    }
    return out
}

private fun outline(view: View, points: List<Point>, close: Boolean = true) = Path().apply {
    points.forEachIndexed { i, p -> view.screen(p).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
    if (close) close()
}

private fun DrawScope.boundary(view: View, b: Boundary, marked: Boolean) {
    val colour = if (b.kind == BoundaryKind.NoGo) noGo else noMop
    val path = outline(view, b.points, b.points.size > 2)
    if (b.points.size > 2) drawPath(path, colour.copy(alpha = if (marked) .34f else .16f))
    drawPath(path, colour, style = Stroke((if (marked) 3.5f else 2f).dp.toPx(), pathEffect = if (b.kind == BoundaryKind.NoMop) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null))
}

/** Zones are numbered in the order they will be cleaned. */
private fun DrawScope.draft(view: View, d: Draft, number: TextLayoutResult?, active: Boolean) {
    val a = view.screen(d.a); val b = view.screen(d.b)
    if (d.line) drawLine(noGo, a, b, 3.dp.toPx(), StrokeCap.Round) else {
        val at = Offset(min(a.x, b.x), min(a.y, b.y)); val size = Size(abs(a.x - b.x), abs(a.y - b.y))
        drawRect(Ink.main.copy(alpha = if (active) .24f else .1f), at, size)
        drawRect(Ink.main, at, size, style = Stroke((if (active) 2.5f else 1.5f).dp.toPx()))
        number?.let { drawText(it, topLeft = at + Offset((size.width - it.size.width) / 2, (size.height - it.size.height) / 2)) }
    }
    if (!active) return
    listOf(a, b).forEach { drawCircle(Color.White, 9.dp.toPx(), it); drawCircle(Ink.main, 9.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
}

private fun name(view: View, measurer: TextMeasurer, map: FloorMap, room: RoomArea, order: Int, gap: Float): Name? {
    if (room.outline.size < 3) return null
    val corners = room.outline.map(view::screen)
    val wide = corners.maxOf { it.x } - corners.minOf { it.x }; val tall = corners.maxOf { it.y } - corners.minOf { it.y }
    val style = Type.small.copy(color = Ink.text, fontSize = 14.sp, lineHeight = 17.sp, textAlign = TextAlign.Center, fontWeight = if (order >= 0) FontWeight.SemiBold else FontWeight.Medium)
    val full = if (order >= 0) "${order + 1}  ${room.name}" else room.name
    fun lay(text: String) = measurer.measure(text, style)
    val one = lay(full)
    if (one.size.width < wide * .94f) return clearSpot(view, map, room, one.size, gap)?.let { Name(room, one, it, false) }
    val two = lay(full.replaceFirst(Regex(" (?=\\S+$)"), "\n"))
    if (' ' in room.name && two.size.width < wide * .94f && two.size.height < tall * .8f) return clearSpot(view, map, room, two.size, gap)?.let { Name(room, two, it, false) }
    if (one.size.width < tall * .9f && one.size.height < wide) return clearSpot(view, map, room, IntSize(one.size.height, one.size.width), gap)?.let { Name(room, one, it, true) }
    return if (order >= 0) lay("${order + 1}").let { Name(room, it, view.screen(room.middle()), false) } else null
}

/** Where a name of this size covers the least furniture, walls and marked areas, preferring the middle of the room. Null when only the dock's place is left. */
private fun clearSpot(view: View, map: FloorMap, room: RoomArea, text: IntSize, gap: Float): Offset? {
    val middle = view.screen(room.middle())
    val corners = room.outline.map(view::screen)
    val left = corners.minOf { it.x }; val right = corners.maxOf { it.x }; val top = corners.minOf { it.y }; val bottom = corners.maxOf { it.y }
    val r = map.raster
    val avoid = map.boundaries.filter { it.points.size > 2 }.map { b -> RoomArea(0, "", b.points) }
    val dock = map.dock?.let { view.screen(it.x, it.y) }
    val rise = 300f * view.scale // How far a wall in front reaches up the screen.
    fun onDock(at: Offset) = dock != null && abs(dock.x - at.x) < text.width / 2f + gap && abs(dock.y - at.y) < text.height / 2f + gap
    fun solid(p: Point): Boolean {
        if (r == null) return false
        val x = floor((p.x - r.originX) / r.cellMm).toInt(); val y = floor((p.y - r.originY) / r.cellMm).toInt()
        return x in 0 until r.width && y in 0 until r.height && r.cells[y * r.width + x].let { it == 2.toByte() || it == 0.toByte() }
    }
    fun cost(at: Offset): Float {
        var sum = (at - middle).getDistance() / max(1f, hypot(right - left, bottom - top)) * 4
        for (i in 0..6) for (j in 0..2) {
            val spot = Offset(at.x + text.width * (i / 6f - .5f), at.y + text.height * (j / 2f - .5f)); val p = view.world(spot)
            if (!room.contains(p)) sum += 3
            if (solid(p)) sum += 2
            if ((1..4).any { solid(view.world(spot + Offset(0f, rise * it / 4))) }) sum += 2
            if (avoid.any { it.contains(p) }) sum += 1
        }
        if (onDock(at)) sum += 100
        return sum
    }
    val spots = (1..7).flatMap { i -> (1..9).map { j -> Offset(left + (right - left) * i / 8, top + (bottom - top) * j / 10) } }
    return (spots + middle).minBy(::cost).takeUnless(::onDock)
}

private fun DrawScope.label(n: Name) = withTransform({ if (n.upright) rotate(-90f, n.at) }) {
    val corner = n.at - Offset(n.text.size.width / 2f, n.text.size.height / 2f)
    drawText(n.text, (if (Ink.dark) Ink.paper else Ink.floor).copy(alpha = .8f), corner, drawStyle = Stroke(3.5.dp.toPx(), join = StrokeJoin.Round))
    drawText(n.text, Ink.text, corner, drawStyle = androidx.compose.ui.graphics.drawscope.Fill) // The layout keeps the last style otherwise.
}

/** How much larger than life the robot and its dock are drawn. Both use this, so they always keep in proportion. */
private fun DrawScope.enlarged(view: View) = max(1f, 11.dp.toPx() / (ROBOT * view.scale))
private const val ROBOT = 175f

/** Where a point lies that is so far in front of the dock and to its side, in millimetres. */
private fun Pose.near(front: Float, side: Float = 0f): Point {
    val a = Math.toRadians(degrees.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat()
    return Point(x + c * front - s * side, y + s * front + c * side)
}

/** A squat block behind the robot's place. Enlarging keeps its back where it is, so it grows into the room and not through the wall. */
private fun DrawScope.dock(view: View, dock: Pose) {
    val k = enlarged(view)
    val base = listOf(0f to -210f, 0f to 210f, 130f to 210f, 130f to -210f).map { (f, s) -> view.screen(dock.near(f * k - BACK, s * k)) }
    val up = Offset(0f, -150f * k * view.scale)
    fun face(points: List<Offset>, c: Color) = drawPath(Path().apply { points.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }; close() }, c)
    val fall = Offset(55f, 55f) * k * view.scale // The same way as the robot's and the walls'.
    face(base.map { it + fall }, Color(0x55062A33))
    base.indices.forEach { i -> val a = base[i]; val b = base[(i + 1) % 4]; face(listOf(a, b, b + up, a + up), if (Ink.dark) Color(0xFF7FA0A6) else Color(0xFF06343D)) }
    face(base.map { it + up }, Ink.main)
}
private const val BACK = 230f

private fun DrawScope.robot(view: View, pose: Pose) {
    val at = view.screen(pose.x, pose.y)
    val angle = Math.toRadians(pose.degrees.toDouble())
    val way = (view.screen(pose.x + cos(angle).toFloat() * 100, pose.y + sin(angle).toFloat() * 100) - at).let { it / max(.001f, it.getDistance()) }
    val r = ROBOT * view.scale * enlarged(view); val h = r * .5f
    fun disc(c: Color, y: Float, radius: Float, x: Float = 0f) = drawOval(c, Offset(at.x + x - radius, at.y + y - radius * LEAN), Size(radius * 2, radius * 2 * LEAN))
    disc(Color(0x55062A33), r * .22f, r * 1.12f, r * .22f)
    disc(Color(0xFF8FA4A8), 0f, r); drawRect(Color(0xFF8FA4A8), Offset(at.x - r, at.y - h), Size(r * 2, h))
    disc(Color.White, -h, r)
    val nose = at + Offset(0f, -h) + Offset(way.x, way.y * LEAN) * r * .72f
    drawCircle(Color(0xFF0B5563), r * .16f, nose)
    disc(Color(0xFF0B3D47), -h - r * .12f, r * .36f)
}
