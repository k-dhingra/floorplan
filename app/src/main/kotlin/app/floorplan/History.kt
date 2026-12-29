package app.floorplan

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What there is to see of a past clean: this phone's own map of it, or Ecovacs' picture. */
private sealed interface Seen {
    class Plan(val map: FloorMap) : Seen
    class Picture(val image: ImageBitmap) : Seen
    data object Nothing : Seen
}

/** Null while loading. */
@Composable
private fun seen(robot: Robot, record: CleaningRecord): Seen? {
    val app = LocalContext.current.floorplan
    val turns by app.savedCleans.turns.collectAsState()
    val loaded by produceState<Seen?>(null, robot.id, record.id) {
        value = app.service.cleanMap(robot.id, record)?.let(Seen::Plan)
            ?: app.service.cleanPicture(record)?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size) } }?.let { Seen.Picture(it.asImageBitmap()) }
            ?: Seen.Nothing
    }
    val turn = turns[robot.id.did] ?: 0
    return remember(loaded, turn) { (loaded as? Seen.Plan)?.let { Seen.Plan(it.map.copy(rotation = it.map.rotation + 90 * turn)) } ?: loaded }
}

/** Without an exact time, all that is known is that it was over by then. */
private fun CleaningRecord.date() = if (exact) day(startedAt) else "Before ${day(startedAt)}"
private fun CleaningRecord.sum() = listOfNotNull("$areaM2 m\u00B2".takeIf { areaM2 > 0 }, duration(seconds).takeIf { seconds > 0 }).joinToString(" in ") + if (finished == false) ". Stopped early" else ""

@Composable
fun HistoryScreen(robot: Robot, onBack: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    var attempt by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<CleaningRecord?>(null) }
    val list = rememberLazyListState()
    val result by produceState<Result<List<CleaningRecord>>?>(null, robot.id, attempt) { value = null; value = service.history(robot.id) }
    BackHandler(open != null) { open = null }
    open?.let { PastClean(robot, it) { open = null }; return }
    Column(Modifier.fillMaxSize()) {
        Bar("Cleaning history", onBack)
        val r = result
        when {
            r == null -> Waiting("Loading history")
            r.isFailure -> Column(Modifier.padding(20.dp)) { Text("The history didn't load.", Modifier.padding(bottom = 12.dp), style = Type.body); QuietButton("Try again") { attempt++ } }
            r.getOrThrow().isEmpty() -> Text("No cleans recorded yet. ${robot.name}'s next clean will show here with its map.", Modifier.padding(20.dp), style = Type.body)
            else -> LazyColumn(Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 640.dp), list, PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
                val records = r.getOrThrow()
                val maps = records.any { it.hasMap || it.imageUrl != null }
                if (!maps) item { Text("These cleans have no map. The next one will.", Modifier.padding(vertical = 12.dp), style = Type.small) }
                items(records, key = { it.id }) { record ->
                    val seen = seen(robot, record)
                    val shows = seen is Seen.Plan || seen is Seen.Picture
                    Row(
                        Modifier.fillMaxWidth().then(if (shows) Modifier.clickable(onClickLabel = "Open map", role = Role.Button) { open = record } else Modifier).padding(vertical = 10.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                    ) {
                        // Every row keeps the column, so the dates line up.
                        if (maps) Box(Modifier.size(88.dp).background(Ink.surface), Alignment.Center) {
                            when (seen) {
                                is Seen.Plan -> SmallMap(seen.map, Modifier.fillMaxSize().padding(6.dp))
                                is Seen.Picture -> Image(seen.image, "Map of this clean", Modifier.fillMaxSize().padding(6.dp), contentScale = ContentScale.Fit)
                                Seen.Nothing -> Text("No map", style = Type.small)
                                null -> Unit
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(record.date(), style = Type.body)
                            record.sum().takeIf { it.isNotEmpty() }?.let { Text(it, style = Type.small) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PastClean(robot: Robot, record: CleaningRecord, onBack: () -> Unit) {
    val seen = seen(robot, record)
    Column(Modifier.fillMaxSize()) {
        Bar(record.date(), onBack)
        Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
            when (seen) {
                is Seen.Plan -> MapCanvas(seen.map, Modifier.fillMaxSize())
                is Seen.Picture -> Image(seen.image, "Map of this clean", Modifier.fillMaxSize().padding(16.dp), contentScale = ContentScale.Fit)
                Seen.Nothing -> Text("This map couldn't be opened.", style = Type.body)
                null -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            }
        }
        Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(8.dp)) {
            record.sum().takeIf { it.isNotEmpty() }?.let { Text(it, style = Type.title) }
            if (seen is Seen.Plan) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(16.dp).background(Ink.swath)); Text("Where ${robot.name} went", style = Type.small)
            }
        }
    }
}
