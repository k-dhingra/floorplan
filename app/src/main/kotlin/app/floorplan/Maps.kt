package app.floorplan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import kotlinx.coroutines.launch

fun Robot.hasMaps() = can(Capability.QuickMap) || can(Capability.MultiMap) || state.maps.size > 1

/** The robot's saved maps, one for each floor, and the way to make another. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MapsScreen(robot: Robot, onClose: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<Any?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf<SavedMap?>(null) }
    var deleting by remember { mutableStateOf<SavedMap?>(null) }
    var keeping by remember { mutableStateOf<SavedMap?>(null) }
    var starting by remember { mutableStateOf(false) }
    fun send(key: Any, done: () -> Unit = {}, work: suspend () -> Outcome) {
        if (busy != null) return
        busy = key; problem = null
        scope.launch { when (val r = work()) { is Outcome.Failed -> problem = r.explain(); Outcome.Done -> done() }; busy = null }
    }
    fun change(c: Change) = send(c) { service.change(robot.id, c) }
    BackHandler(onBack = onClose)
    val maps = robot.state.maps
    val free = busy == null && !robot.isOut && robot.state.reach != Reach.Offline
    val multi = robot.state.settings.multiMap
    // Surface also stops touches reaching a page kept underneath.
    Surface(Modifier.fillMaxSize(), color = Ink.paper) { Column {
        Bar("Maps", onClose)
        Column(Modifier.page().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            problem?.let { Problem(it, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) }
            if (robot.isOut) Text("Maps can be changed once ${robot.name} is back on its dock.", Modifier.padding(top = 8.dp), style = Type.small)
            if (maps.isNotEmpty()) Section("Saved maps") {
                maps.forEachIndexed { i, map ->
                    if (i > 0) HorizontalDivider(color = Ink.rule)
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(map.name, Modifier.weight(1f), style = Type.heading)
                            if (map.active) Text("In use", Modifier.padding(start = 12.dp), style = Type.small)
                        }
                        if (map.temporary) Text("Temporary. ${robot.name} is full, so keep this map in place of another or delete it.", style = Type.small)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            @Composable fun word(text: String, press: () -> Unit) = TextButton(press, enabled = free, contentPadding = PaddingValues(vertical = 12.dp)) { Text(text, Modifier.padding(end = 12.dp)) }
                            if (map.temporary) word("Keep it") { keeping = map }
                            if (!map.active) word("Use this map") { change(Change.UseMap(map.id)) }
                            word("Rename") { naming = map }
                            if (!map.active) word("Delete") { deleting = map }
                        }
                    }
                }
            }
            if (busy is Change) Text("Saving", Modifier.padding(top = 8.dp, start = 4.dp), style = Type.small)
            Section("Map a new area") {
                Column(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
                    if (robot.can(Capability.QuickMap)) {
                        Text("${robot.name} drives around without cleaning and draws a new map. " + if (maps.isEmpty()) "It then goes back to where it started." else "The maps above are kept.", style = Type.body)
                        MainButton("Start quick map", Modifier.fillMaxWidth(), free && maps.none { it.temporary }, busy == Action.QuickMap) { starting = true }
                    } else Text("This model has no quick map. It draws a map during a whole-home clean.", style = Type.body)
                }
                // Turning it off with several maps saved could cost all but one of them.
                if (robot.can(Capability.MultiMap)) SwitchRow("Keep a map for each floor", multi, if (multi == true && maps.size > 1) "Stays on while more than one map is saved" else null, free && !(multi == true && maps.size > 1)) { change(Change.SetMultiMap(it)) }
            }
        }
    } }
    if (starting) AlertDialog(
        { starting = false }, title = { Text("Ready to map?", style = Type.title) },
        text = { Text("Put ${robot.name} on the floor you want mapped, on its dock if the dock is there. Open the doors, clear the floor and take off the mop pads so it can cross carpet.", style = Type.body) },
        dismissButton = { TextButton({ starting = false }) { Text("Cancel") } },
        confirmButton = { TextButton({ starting = false; send(Action.QuickMap, onClose) { service.act(robot.id, Action.QuickMap) } }) { Text("Start") } },
    )
    naming?.let { map -> NameDialog("Rename map", map.name, { naming = null }) { naming = null; change(Change.RenameMap(map.id, it)) } }
    deleting?.let { map ->
        val lost = robot.state.schedules.count { it.mapId == map.id }
        AlertDialog(
            { deleting = null }, title = { Text("Delete ${map.name}?", style = Type.title) },
            text = { Text("Its rooms and no-go areas go with it. This can't be undone." + if (lost == 0) "" else if (lost == 1) " One schedule uses this map." else " $lost schedules use this map.", style = Type.body) },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
            confirmButton = { TextButton({ deleting = null; change(Change.DeleteMap(map.id)) }) { Text("Delete") } },
        )
    }
    keeping?.let { extra ->
        var old by remember(extra.id) { mutableStateOf<SavedMap?>(null) }
        AlertDialog(
            { keeping = null }, title = { Text("Which map should it replace?", style = Type.title) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The one you choose is deleted with its rooms and no-go areas. This can't be undone.", style = Type.body)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    maps.filter { !it.temporary }.forEach { map -> Choice(map.name, old?.id == map.id) { old = map } }
                }
            } },
            dismissButton = { TextButton({ keeping = null }) { Text("Cancel") } },
            confirmButton = { TextButton({ keeping = null; old?.let { change(Change.ReplaceMap(extra.id, it.id)) } }, enabled = old != null) { Text("Replace") } },
        )
    }
}
