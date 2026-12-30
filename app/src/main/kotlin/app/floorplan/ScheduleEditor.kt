package app.floorplan

import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import kotlinx.coroutines.launch

val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** What it cleans when that isn't the whole home or chosen rooms, by name when the robot lists it as a scenario. */
fun Robot.otherClean(s: Schedule): String? = s.other?.let { o -> state.scenarios.firstOrNull { it.id == o.value }?.name ?: o.name?.ifBlank { null } ?: if (o.kind.isEmpty()) "Doesn't say what to clean" else if (o.kind == "sceneClean") "A scenario from ECOVACS HOME" else "Set in ECOVACS HOME" }

/** Why the robot won't run it, or null when it will. */
fun Robot.trouble(s: Schedule) = when (s.invalid) {
    // Seen on a T20: one of these was all the robot listed, and the others came back once it was deleted.
    null -> if (s.other?.kind?.isEmpty() == true) "Won't run, and may be hiding your other schedules. Delete it."
        else if (s.mapId != null && state.maps.isNotEmpty() && state.maps.none { it.id == s.mapId }) "Won't run: the robot no longer has its map." else null
    Schedule.Invalid.OtherMap -> "Won't run: its map isn't the one in use."
    Schedule.Invalid.RoomsChanged -> "Won't run: its rooms have changed. Choose them again."
    Schedule.Invalid.ScenarioChanged -> "Won't run: its scenario has changed. Choose it again."
    Schedule.Invalid.AdvancedModeOff -> "Won't run: advanced mode is off."
    Schedule.Invalid.Unknown -> "The robot marks this as not valid (code ${s.state})."
}

/** Everything needed to work out why a schedule won't save. */
private fun Robot.scheduleDetails() = "sent: ${state.scheduleSent}\nlisted: ${state.schedulesRaw}\nmaps: ${state.maps.joinToString { "${it.id}${if (it.active) " in use" else ""}" }}\nmodel: $deviceClass, firmware ${state.firmware}"

private enum class Cleans(val label: String) { Home("Whole home"), Rooms("Chosen rooms"), Scenario("Scenario") }

fun Schedule.summary(names: Map<Int, String>, other: String? = null): String {
    val chosen = dayNames.filterIndexed { i, _ -> days.getOrElse(i) { false } }
    val on = if (chosen.size == 7) "Every day" else chosen.joinToString().ifEmpty { "Once" }
    return "$on, " + if (other != null) other else if (roomIds.isEmpty()) "whole home" else roomIds.joinToString { names[it] ?: "room $it" }
}

/** The map this schedule cleans, when that isn't the one in use. */
fun Robot.otherFloor(s: Schedule): SavedMap? = state.maps.firstOrNull { it.id == s.mapId && !it.active }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleEditor(robot: Robot, start: Schedule, onClose: () -> Unit) {
    val context = LocalContext.current
    val service = context.floorplan.service
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(start) }
    var cleans by remember { mutableStateOf(if (start.other != null) Cleans.Scenario else if (start.roomIds.isNotEmpty()) Cleans.Rooms else Cleans.Home) }
    val some = cleans == Cleans.Rooms
    var checking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun send(change: Change) {
        busy = true; problem = null
        scope.launch {
            when (val r = service.change(robot.id, change)) { is Outcome.Failed -> { problem = r.explain(); busy = false }; Outcome.Done -> onClose() }
        }
    }
    BackHandler(onBack = onClose)
    // Surface also stops touches reaching the settings page kept underneath, which keeps its scroll position.
    Surface(Modifier.fillMaxSize(), color = Ink.paper) { Column {
        Bar(if (start.id.isEmpty()) "New schedule" else "Edit schedule", onClose)
        Column(Modifier.page().padding(horizontal = 20.dp).padding(bottom = 24.dp), Arrangement.spacedBy(14.dp)) {
            LinkRow("Time", "%02d:%02d".format(draft.hour, draft.minute)) {
                TimePickerDialog(context, { _, h, m -> draft = draft.copy(hour = h, minute = m) }, draft.hour, draft.minute, true).show()
            }
            Column {
                Text("Repeat", Modifier.padding(bottom = 6.dp), style = Type.heading)
                Even(dayNames, { it }, 4.dp, Modifier) { i, day, style ->
                    Choice(day, draft.days[i], Modifier.weight(1f), tight = true, role = Role.Checkbox, style = style) { draft = draft.copy(days = draft.days.toMutableList().also { it[i] = !it[i] }) }
                }
                if (draft.days.none { it }) Text("Runs once, then switches off.", Modifier.padding(top = 6.dp), style = Type.small)
            }
            val rooms = robot.map?.rooms.orEmpty()
            val floor = robot.otherFloor(start)
            // The rooms on screen belong to another map, so choosing among them would clean the wrong ones.
            val other = robot.otherClean(start)
            val fixed = floor != null || start.other?.isScenario == false
            if (start.other?.isScenario == false) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Clean", style = Type.heading)
                Text(other.orEmpty(), style = Type.body)
                Text("You can change when this runs, but not what it cleans.", style = Type.small)
            } else if (floor != null) Text((if (other != null) "Runs $other on ${floor.name}" else if (start.roomIds.isEmpty()) "Cleans the whole of ${floor.name}" else "Cleans chosen rooms on ${floor.name}") + ". Switch to that map to change what it cleans.", style = Type.small)
            else {
                val offered = Cleans.entries.filter { when (it) { Cleans.Home -> true; Cleans.Rooms -> rooms.isNotEmpty() || some; Cleans.Scenario -> What.Scenario in robot.kinds() || start.other != null } }
                Picker("Clean", offered, cleans, { it.label }) {
                    cleans = it
                    if (it == Cleans.Scenario && !checking) { checking = true; scope.launch { try { service.readScenarios(robot.id) } finally { checking = false } } }
                }
                if (cleans == Cleans.Scenario) {
                    Scenes(robot, robot.scenarios(), draft.other?.value, checking) { draft = draft.copy(other = OtherClean.of(it)) }
                    // Its scenario may have been deleted since.
                    if (other != null && draft.other == start.other && robot.scenarios().none { it.id == start.other?.value }) Text("Now set to $other, which isn't among this map's scenarios.", style = Type.small)
                }
            }
            robot.trouble(start)?.let { Problem(it) }
            if (some && !fixed) {
                fun toggle(id: Int) { draft = draft.copy(roomIds = if (id in draft.roomIds) draft.roomIds - id else draft.roomIds + id) }
                robot.map?.let { map ->
                    MapCanvas(map, Modifier.fillMaxWidth().height(320.dp).background(Ink.surface), selected = draft.roomIds, showTrace = false, pickable = true, docked = robot.state.onDock, still = true,
                        onTap = { p -> map.rooms.lastOrNull { it.contains(p) }?.let { toggle(it.id) } })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rooms.forEach { r -> Choice(r.name, r.id in draft.roomIds, role = Role.Checkbox) { toggle(r.id) } }
                }
            }
            SwitchRow("On", draft.enabled) { draft = draft.copy(enabled = it) }
            problem?.let { Problem(it) }
            MainButton("Save schedule", Modifier.fillMaxWidth(), when (cleans) { Cleans.Home -> true; Cleans.Rooms -> draft.roomIds.isNotEmpty(); Cleans.Scenario -> draft.other != null }, busy) {
                send(Change.SaveSchedule(draft.copy(roomIds = if (some) draft.roomIds else emptyList(), other = draft.other.takeIf { cleans == Cleans.Scenario })))
            }
            if (start.id.isNotEmpty() || problem != null) QuietButton("Copy schedule details", Modifier.fillMaxWidth()) { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Schedule", robot.scheduleDetails())) }
            if (start.id.isNotEmpty()) QuietButton("Delete schedule", Modifier.fillMaxWidth(), !busy) { send(Change.DeleteSchedule(start.id)) }
        }
    } }
}
