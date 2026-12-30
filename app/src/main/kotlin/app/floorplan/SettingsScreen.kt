package app.floorplan

import android.app.TimePickerDialog
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.floorplan.core.*
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(robot: Robot, onBack: () -> Unit, onHistory: () -> Unit, onAdd: () -> Unit) {
    val context = LocalContext.current
    val service = context.floorplan.service
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var pending by remember { mutableStateOf<Any?>(null) }
    var resetting by remember { mutableStateOf<Part?>(null) }
    var editing by remember { mutableStateOf<Schedule?>(null) }
    var naming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var mapping by remember { mutableStateOf(false) }
    var speaking by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    val s = robot.state.settings
    fun send(key: Any, work: suspend () -> Outcome) {
        if (pending != null) return
        pending = key
        scope.launch {
            val result = work()
            pending = null
            if (result is Outcome.Failed) snack.showSnackbar(result.explain())
        }
    }
    fun change(c: Change) = send(c::class) { service.change(robot.id, c) }
    fun act(a: Action) = send(a) { service.act(robot.id, a) }
    // Nothing is sent on the strength of what was known last time.
    val free = pending == null && (robot.state.reach == Reach.Online || robot.asked)
    LaunchedEffect(robot.id) { service.onSettings(robot.id) }

    @Composable fun toggle(cap: Capability, title: String, on: Boolean?, make: (Boolean) -> Change) {
        if (robot.can(cap)) SwitchRow(title, on, enabled = free) { change(make(it)) }
    }

    Box(Modifier.fillMaxSize()) {
        Column {
            Bar(robot.name, onBack)
            Column(Modifier.page().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
                run {
                    Row(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
                        robotPhoto(robot)?.let { Image(it, null, Modifier.size(112.dp)) }
                        Column(Modifier.weight(1f)) { Text(robot.model, style = Type.heading); robot.state.firmware?.let { Text("Firmware $it", style = Type.small) } }
                    }
                }
                if (robot.isSilent) Text("The robot isn't answering, so its settings can't be shown.", Modifier.padding(top = 16.dp, start = 4.dp), style = Type.small)
                val cleaning = listOf(Capability.EdgeDeepClean, Capability.RoomPreferences, Capability.ContinuousCleaning, Capability.CarpetBoost, Capability.ObstacleDetection, Capability.CarpetCare)
                if (cleaning.any(robot::can)) Section("Cleaning") {
                    toggle(Capability.EdgeDeepClean, "Edge deep clean", s.edgeDeepClean) { Change.SetEdgeDeepClean(it) }
                    toggle(Capability.RoomPreferences, "Use each room's own settings", s.roomPreferences) { Change.SetRoomPreferences(it) }
                    toggle(Capability.ContinuousCleaning, "Resume after charging", s.continuousCleaning) { Change.SetContinuousCleaning(it) }
                    toggle(Capability.CarpetBoost, "More suction on carpet", s.carpetBoost) { Change.SetCarpetBoost(it) }
                    toggle(Capability.ObstacleDetection, "Obstacle detection", s.obstacleDetection) { Change.SetObstacleDetection(it) }
                    if (robot.can(Capability.CarpetCare)) Box(Modifier.padding(vertical = 8.dp)) { Picker("Carpets", Carpet.entries, s.carpet, { it.label() }, free) { change(Change.SetCarpet(it)) } }
                }
                if (robot.can(Capability.Schedules)) Section("Schedules") { Schedules(robot, free, { change(Change.SaveSchedule(it)) }) { editing = it } }
                else if (robot.asked && !robot.isSilent) robot.state.schedulesUnread?.let { why ->
                    Section("Schedules") {
                        Text("This robot didn't share its schedules, so they can't be changed here. It answered: $why", Modifier.padding(vertical = 8.dp), style = Type.small)
                        ActionRow("Ask again", free) { send("schedules") { service.refresh(robot.id); Outcome.Done } }
                    }
                }
                val station = listOf(Capability.EmptyDustbin, Capability.AutoEmpty, Capability.WashMop, Capability.DryMop)
                if (station.any(robot::can)) Section("Station") {
                    toggle(Capability.AutoEmpty, "Empty the dustbin automatically", s.autoEmpty) { Change.SetAutoEmpty(it) }
                    val now = robot.state.activity
                    Row(Modifier.padding(vertical = 8.dp).height(IntrinsicSize.Max), Arrangement.spacedBy(8.dp)) {
                        val each = Modifier.weight(1f).fillMaxHeight()
                        if (robot.can(Capability.EmptyDustbin)) Tile("Empty dustbin", R.drawable.ic_bin, each, free) { act(Action.EmptyDustbin) }
                        if (robot.can(Capability.WashMop)) (now == Activity.WashingMop).let { on -> Tile(if (on) "Stop washing" else "Wash mop pads", R.drawable.ic_drop, each, free, on) { act(if (on) Action.StopWashMop else Action.WashMop) } }
                        if (robot.can(Capability.DryMop)) (now == Activity.DryingMop).let { on -> Tile(if (on) "Stop drying" else "Dry mop pads", R.drawable.ic_air, each, free, on) { act(if (on) Action.StopDryMop else Action.DryMop) } }
                    }
                    toggle(Capability.HotWash, "Wash pads with hot water", s.hotWash) { Change.SetHotWash(it) }
                    if (robot.can(Capability.DryingDuration)) Box(Modifier.padding(vertical = 8.dp)) { Picker("Drying time", listOf(2, 3, 4), s.dryingHours, { "$it hours" }, free) { change(Change.SetDryingHours(it)) } }
                    if (robot.can(Capability.WashInterval)) Box(Modifier.padding(vertical = 8.dp)) { Picker("Wash pads during a clean", listOf(10, 15, 25), s.washIntervalMinutes, { "Every $it min" }, free) { change(Change.SetWashInterval(it)) } }
                }
                Section("Sound and quiet hours") {
                    if (robot.can(Capability.Volume)) Volume(s, free) { change(Change.SetVolume(it)) }
                    if (robot.can(Capability.VoicePacks)) LinkRow("Robot's voice", robot.state.voice?.language) { speaking = true }
                    toggle(Capability.VoiceReports, "Spoken updates", s.voiceReports) { Change.SetVoiceReports(it) }
                    toggle(Capability.VoiceAssistant, "YIKO voice assistant", s.voiceAssistant) { Change.SetVoiceAssistant(it) }
                    if (robot.can(Capability.DoNotDisturb)) {
                        val q = s.doNotDisturb
                        SwitchRow("Do not disturb", q?.enabled, enabled = free) { on -> q?.let { change(Change.SetDoNotDisturb(it.copy(enabled = on))) } }
                        if (q?.enabled == true && q.start != null && q.end != null) {
                            fun pick(from: String, done: (String) -> Unit) {
                                val (h, m) = from.split(":").map(String::toInt)
                                TimePickerDialog(context, { _, hour, minute -> done("%02d:%02d".format(hour, minute)) }, h, m, true).show()
                            }
                            LinkRow("From", q.start, free) { pick(q.start!!) { change(Change.SetDoNotDisturb(q.copy(start = it))) } }
                            LinkRow("Until", q.end, free) { pick(q.end!!) { change(Change.SetDoNotDisturb(q.copy(end = it))) } }
                        }
                    }
                    if (robot.can(Capability.Locate)) ActionRow("Play a sound to find it", free) { act(Action.Locate) }
                }
                if (robot.state.consumables.isNotEmpty()) Section("Parts") {
                    robot.state.consumables.forEach { part ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 8.dp), Arrangement.spacedBy(7.dp)) {
                                Row { Text(part.part.label(), Modifier.weight(1f), style = Type.body); Text("${part.percentLeft}%", style = Type.small.copy(color = if (part.percentLeft <= 10) Ink.problem else Ink.muted)) }
                                Meter(part.percentLeft, Modifier.fillMaxWidth())
                                if (part.percentLeft <= 10) Problem("Replace or clean it soon")
                            }
                            TextButton({ resetting = part.part }, enabled = free) { Text("Reset") }
                        }
                    }
                }
                Section("Robot") {
                    if (robot.hasMaps()) LinkRow("Maps", robot.state.maps.size.takeIf { it > 0 }?.let { "$it saved" }) { mapping = true }
                    robot.state.totals?.takeIf { robot.can(Capability.Totals) }?.let { Fact("Lifetime", "${it.runs} cleans, ${it.areaM2} m\u00B2, ${it.seconds / 3600} h") }
                    if (robot.can(Capability.History)) LinkRow("Cleaning history", onClick = onHistory)
                    toggle(Capability.ChildLock, "Lock the robot's buttons", s.childLock) { Change.SetChildLock(it) }
                    if (robot.can(Capability.UpdateFirmware)) LinkRow("Firmware", robot.state.update?.takeIf { it.stage == Update.Stage.Downloading || it.stage == Update.Stage.Installing }?.let { "Updating" } ?: robot.state.firmware) { updating = true }
                    toggle(Capability.AutoUpdate, "Update firmware automatically", s.autoUpdate) { Change.SetAutoUpdate(it) }
                    robot.state.network?.let { n -> n.ssid?.let { Fact("Wi-Fi", if ((n.rssi ?: 0) < -70) "$it, weak signal" else it) }; n.ip?.let { Fact("IP address", it) } }
                    LinkRow("Rename robot", enabled = free) { naming = true }
                    LinkRow("Change its Wi-Fi", enabled = free, onClick = onAdd)
                    LinkRow("Remove from account", enabled = free) { removing = true }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
        editing?.let { ScheduleEditor(robot, it) { editing = null } }
        if (mapping) MapsScreen(robot) { mapping = false }
        if (speaking) VoiceScreen(robot) { speaking = false }
        if (updating) FirmwareScreen(robot) { updating = false }
    }
    if (naming) NameDialog("Rename robot", robot.name, { naming = false }) { naming = false; send("name") { service.rename(robot.id, it) } }
    if (removing) AlertDialog(
        { removing = false }, title = { Text("Remove ${robot.name}?", style = Type.title) },
        text = { Text("It disappears from this account on every phone. To use it again you'll need to add it with its RESET button.", style = Type.body) },
        dismissButton = { TextButton({ removing = false }) { Text("Cancel") } },
        confirmButton = { TextButton({ removing = false; send("remove") { service.remove(robot.id) } }) { Text("Remove") } },
    )
    resetting?.let { part ->
        AlertDialog(
            { resetting = null }, title = { Text("Reset ${part.label().lowercase()}?", style = Type.title) },
            text = { Text("Do this after replacing or cleaning it. The count goes back to 100% and can't be undone.", style = Type.body) },
            dismissButton = { TextButton({ resetting = null }) { Text("Cancel") } },
            confirmButton = { TextButton({ resetting = null; change(Change.ResetConsumable(part)) }) { Text("Reset") } },
        )
    }
}

@Composable
fun NameDialog(title: String, start: String, onClose: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(start) }
    AlertDialog(
        onClose, title = { Text(title, style = Type.title) },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
        confirmButton = { TextButton({ onSave(name.trim()) }, enabled = name.isNotBlank()) { Text("Save") } },
    )
}

@Composable
private fun Fact(name: String, value: String) = Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 6.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
    Text(name, style = Type.body)
    Text(value, Modifier.padding(start = 16.dp), style = Type.small)
}

/** Loudness as rising bars. Touch or drag along them. */
@Composable
private fun Volume(s: Settings, free: Boolean, onSet: (Int) -> Unit) {
    val top = s.volumeMax ?: 10
    var value by remember(s.volume) { mutableIntStateOf(s.volume ?: 0) }
    val set by rememberUpdatedState(onSet)
    val able = free && s.volume != null
    Fact("Volume", if (s.volume == null) "Not reported yet" else "$value of $top")
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(bottom = 10.dp)
            .semantics { contentDescription = "Volume"; progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), 0f..top.toFloat(), top - 1); if (able) setProgress { value = it.roundToInt().coerceIn(0, top); set(value); true } }
            .pointerInput(able, top) {
                if (!able) return@pointerInput
                awaitEachGesture {
                    fun at(x: Float) = if (x < size.width * .03f) 0 else ceil(x / size.width * top).toInt().coerceIn(1, top)
                    val down = awaitFirstDown(); value = at(down.position.x)
                    // Only a sideways drag holds on to the finger, so the page still scrolls.
                    var moved = false; var done = true
                    while (true) {
                        val change = awaitPointerEvent().changes.first()
                        if (change.isConsumed) { value = s.volume ?: 0; done = false; break }
                        if (!change.pressed) break
                        val d = change.position - down.position
                        if (moved || kotlin.math.abs(d.x) > viewConfiguration.touchSlop) { moved = true; value = at(change.position.x); change.consume() }
                    }
                    if (done) set(value)
                }
            },
        Arrangement.spacedBy(4.dp), Alignment.Bottom,
    ) { repeat(top) { i -> Box(Modifier.weight(1f).fillMaxHeight(.3f + .7f * i / (top - 1)).background(if (i < value) Ink.main else Ink.field)) } }
}

@Composable
private fun Schedules(robot: Robot, free: Boolean, onSave: (Schedule) -> Unit, onEdit: (Schedule) -> Unit) {
    val names = robot.map?.rooms.orEmpty().associate { it.id to it.name }
    robot.state.schedules.forEach { x ->
        val floor = robot.otherFloor(x)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable(onClickLabel = "Edit", onClick = { onEdit(x) }).padding(vertical = 10.dp), Arrangement.spacedBy(4.dp)) {
                Text("%02d:%02d".format(x.hour, x.minute), style = Type.title.copy(color = if (x.enabled) Ink.text else Ink.muted))
                Row(Modifier.semantics(mergeDescendants = true) { contentDescription = x.summary(if (floor == null) names else emptyMap(), robot.otherClean(x)) }, Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
                    if (x.days.any { it }) dayNames.forEachIndexed { i, day ->
                        val on = x.days.getOrElse(i) { false }
                        Box(Modifier.size(24.dp).background(if (on && x.enabled) Ink.lit else if (on) Ink.rule else androidx.compose.ui.graphics.Color.Transparent), Alignment.Center) {
                            Text(day.take(1), style = Type.small.copy(fontSize = 12.sp, lineHeight = 14.sp, color = if (on) Ink.text else Ink.line))
                        }
                    } else Text("Once", style = Type.small)
                }
                Text((robot.otherClean(x) ?: if (x.roomIds.isEmpty()) "Whole home" else if (floor != null) (if (x.roomIds.size == 1) "1 room" else "${x.roomIds.size} rooms") else x.roomIds.joinToString { names[it] ?: "Room $it" }) + floor?.let { " on ${it.name}" }.orEmpty(), style = Type.small)
                robot.trouble(x)?.let { Problem(it) }
            }
            Toggle(x.enabled, Modifier.semantics { contentDescription = "%02d:%02d schedule".format(x.hour, x.minute) }, free) { onSave(x.copy(enabled = it)) }
        }
    }
    ActionRow("Add schedule") { onEdit(Schedule("", true, 9, 0, List(7) { it < 5 }, emptyList())) }
}
