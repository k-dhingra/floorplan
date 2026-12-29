package app.floorplan

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val addHeight = 104.dp
private val margin = 16.dp
/** Above the plan and below it. The settings row already gives room at the top. */
private val above = 4.dp
private val below = 20.dp

/** The home screen is a floor plan too: every robot has a room, and the last one is waiting for another. */
@Composable
fun HomeScreen(robots: List<Robot>, link: Link, scroll: ScrollState, onOpen: (RobotId) -> Unit, onReconnect: (RobotId) -> Unit, onAdd: () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize(), Alignment.TopCenter) {
    val each = ((maxHeight - addHeight - above - below) / robots.size).coerceIn(264.dp, 380.dp)
    val width = minOf(maxWidth, 600.dp)
    val heights = robots.map { each } + addHeight
    Box(Modifier.fillMaxSize().verticalScroll(scroll), Alignment.TopCenter) {
        Rooms(width, heights)
        Column(Modifier.width(width).padding(start = margin, end = margin, top = above, bottom = below)) {
            robots.forEach { robot -> key(robot.id) { RobotRoom(robot, link, Modifier.height(each), { onOpen(robot.id) }) { onReconnect(robot.id) } } }
            Row(Modifier.fillMaxWidth().height(addHeight).clickable(onClickLabel = "Add a robot", onClick = onAdd).padding(start = 22.dp, end = 22.dp, top = 12.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Add a robot", style = Type.heading)
                androidx.compose.material3.Icon(painterResource(R.drawable.ic_add), null, Modifier.size(28.dp), tint = Ink.text)
            }
        }
    }
}

/** Drawn by the same light as the real map, twenty millimetres to the dp. */
@Composable
private fun Rooms(width: Dp, heights: List<Dp>) {
    val density = LocalDensity.current
    val total = heights.fold(above + below) { a, b -> a + b }
    val dark = Ink.dark
    val picture by produceState<ImageBitmap?>(null, width, heights, dark, density) {
        val px = density.density
        val cell = 50f; val mm = 20f
        val w = ((width.value - margin.value * 2) * mm / cell).roundToInt(); val rows = heights.map { (it.value * mm / LEAN / cell).roundToInt() }; val h = rows.sum()
        val cells = ByteArray(w * h) { 1 }
        fun line(x: Int, y: Int, wide: Int, tall: Int, v: Byte) { for (yy in y until y + tall) for (xx in x until x + wide) if (xx in 0 until w && yy in 0 until h) cells[(h - 1 - yy) * w + xx] = v }
        line(0, 0, w, 2, 2); line(0, h - 2, w, 2, 2); line(0, 0, 2, h, 2); line(w - 2, 0, 2, h, 2)
        val areas = ArrayList<RoomArea>(); var y = 0
        rows.forEachIndexed { i, tall ->
            val t = -y * cell; val b = -(y + tall) * cell
            areas += RoomArea(i, "", listOf(Point(0f, t), Point(w * cell, t), Point(w * cell, b), Point(0f, b)))
            y += tall
            // A doorway into the next room, on alternate sides.
            if (i < rows.lastIndex) { line(0, y - 1, w, 2, 2); line(if (i % 2 == 0) w - 40 else 14, y - 1, 24, 2, 1) }
        }
        val relief = withContext(Dispatchers.Default) { Relief.of(Raster(w, h, 0f, -h * cell, cell, cells), areas, 0) } ?: return@produceState
        value = relief.picture((width.value * px).roundToInt(), (total.value * px).roundToInt(), px / mm, margin.value * px, above.value * px, reliefColours())
    }
    Box(Modifier.size(width, total).drawBehind { picture?.let { drawRect(Ink.floor, topLeft = androidx.compose.ui.geometry.Offset(margin.toPx(), above.toPx()), size = androidx.compose.ui.geometry.Size(size.width - 2 * margin.toPx(), size.height - (above + below).toPx())); drawImage(it) } })
}

@Composable
private fun RobotRoom(robot: Robot, link: Link, modifier: Modifier, onOpen: () -> Unit, onReconnect: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun run(work: suspend () -> Outcome) {
        if (busy) return
        busy = true; problem = null
        scope.launch { problem = (work() as? Outcome.Failed)?.explain(); busy = false }
    }
    val activity = robot.state.activity
    Box(modifier.fillMaxWidth().clickable(onClickLabel = "Open the map", onClick = onOpen).semantics { contentDescription = "Open ${robot.name}" }) {
        robotPhoto(robot)?.let { photo ->
            Image(photo, "Photo of ${robot.model}", Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 20.dp).fillMaxHeight(.66f).fillMaxWidth(.54f).drawBehind {
                // The shadow falls the same way as the walls'.
                val paint = android.graphics.Paint().apply { color = if (Ink.dark) 0xB0021014.toInt() else 0x66092E37; maskFilter = BlurMaskFilter(9.dp.toPx(), BlurMaskFilter.Blur.NORMAL) }
                // Follows the picture, which is often smaller than its box.
                val own = photo.intrinsicSize
                val fit = minOf(size.width / own.width, size.height / own.height, 1f)
                val d = minOf(own.width, own.height) * fit
                drawIntoCanvas { it.nativeCanvas.drawOval(size.width / 2 - d * .38f, size.height / 2 + d * .1f, size.width / 2 + d * .55f, size.height / 2 + d * .53f, paint) }
            }, alignment = Alignment.Center, contentScale = androidx.compose.ui.layout.ContentScale.Inside)
        }
        Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 28.dp)) {
            Text(robot.name, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val (words, bad) = robot.status(link)
            Text(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.body.copy(color = if (bad) Ink.problem else Ink.muted))
            problem?.let { Problem(it, Modifier.fillMaxWidth(.75f)) }
        }
        Row(Modifier.align(Alignment.BottomStart).padding(start = 22.dp, bottom = 26.dp), Arrangement.spacedBy(8.dp)) {
            when {
                robot.state.reach == Reach.Offline -> MainButton("Reconnect", onClick = onReconnect)
                robot.isSilent -> MainButton("Ask again", busy = busy) { run { service.refresh(robot.id); Outcome.Done } }
                activity == Activity.Returning -> MainButton("Stop here", busy = busy) { run { service.act(robot.id, Action.Stop) } }
                robot.isOut -> {
                    val paused = activity == Activity.Paused
                    MainButton(if (paused) "Resume" else "Pause", busy = busy) { run { service.act(robot.id, if (paused) Action.Resume else Action.Pause) } }
                    SymbolButton(R.drawable.ic_into_dock, "Return to dock", enabled = !busy) { run { service.act(robot.id, Action.Dock) } }
                }
                // Passes are repeated from the robot so a quick start never changes its saved settings.
                else -> MainButton("Clean all", enabled = activity != null, busy = busy) { run { service.clean(robot.id, CleanPlan(Selection.WholeHome, passes = robot.state.settings.passes ?: 1)) } }
            }
        }
    }
}

/** The photo Ecovacs lists for the model, kept on this phone once fetched. Two models have a drawing for when it can't be had. */
@Composable
fun robotPhoto(robot: Robot): Painter? {
    val context = LocalContext.current
    var missing by remember(robot.photo) { mutableStateOf(robot.photo == null) }
    val photo by produceState<Painter?>(null, robot.photo) {
        val url = robot.photo ?: return@produceState
        while (true) {
            value = download(context, url)
            missing = value == null
            if (!missing) break
            delay(30_000)
        }
    }
    return photo ?: if (!missing) null else when (robot.deviceClass) {
        "p1jij8" -> painterResource(R.drawable.robot_t20_omni)
        "vi829v" -> painterResource(R.drawable.robot_ozmo_920)
        else -> null
    }
}

private suspend fun download(context: Context, url: String): Painter? = withContext(Dispatchers.IO) {
    val file = File(context.filesDir, "photo-" + UUID.nameUUIDFromBytes(url.toByteArray()))
    try {
        if (!file.exists()) {
            val bytes = URL(url).openConnection().run { connectTimeout = 10_000; readTimeout = 10_000; getInputStream().use { it.readBytes() } }
            if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return@withContext null
            file.writeBytes(bytes)
        }
        BitmapFactory.decodeFile(file.path)?.let { BitmapPainter(it.asImageBitmap()) }
    } catch (_: IOException) { null }
}
