package app.floorplan

import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import kotlinx.coroutines.launch

val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

fun Schedule.summary(names: Map<Int, String>): String {
    val chosen = dayNames.filterIndexed { i, _ -> days.getOrElse(i) { false } }
    val on = if (chosen.size == 7) "Every day" else chosen.joinToString().ifEmpty { "Once" }
    return "$on, " + if (roomIds.isEmpty()) "whole home" else roomIds.joinToString { names[it] ?: "room $it" }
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
    var some by remember { mutableStateOf(start.roomIds.isNotEmpty()) }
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
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    dayNames.forEachIndexed { i, day ->
                        Choice(day, draft.days[i], tight = true, role = Role.Checkbox) { draft = draft.copy(days = draft.days.toMutableList().also { it[i] = !it[i] }) }
                    }
                }
                if (draft.days.none { it }) Text("Runs once, then switches off.", Modifier.padding(top = 6.dp), style = Type.small)
            }
            val rooms = robot.map?.rooms.orEmpty()
            val floor = robot.otherFloor(start)
            // The rooms on screen belong to another map, so choosing among them would clean the wrong ones.
            if (floor != null) Text("Cleans ${if (start.roomIds.isEmpty()) "the whole of ${floor.name}" else "chosen rooms on ${floor.name}"}. Switch to that map to change its rooms.", style = Type.small)
            else Picker("Clean", listOf(false, true), some, { if (it) "Chosen rooms" else "Whole home" }, rooms.isNotEmpty()) { some = it }
            if (some && floor == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rooms.forEach { r -> Choice(r.name, r.id in draft.roomIds, role = Role.Checkbox) { draft = draft.copy(roomIds = if (r.id in draft.roomIds) draft.roomIds - r.id else draft.roomIds + r.id) } }
            }
            SwitchRow("On", draft.enabled) { draft = draft.copy(enabled = it) }
            problem?.let { Problem(it) }
            MainButton("Save schedule", Modifier.fillMaxWidth(), !some || draft.roomIds.isNotEmpty(), busy) { send(Change.SaveSchedule(draft.copy(roomIds = if (some) draft.roomIds else emptyList()))) }
            if (start.id.isNotEmpty()) QuietButton("Delete schedule", Modifier.fillMaxWidth(), !busy) { send(Change.DeleteSchedule(start.id)) }
        }
    } }
}
