package app.floorplan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.floorplan.core.*
import kotlinx.coroutines.launch

enum class What(val label: String) { Rooms("Rooms"), Zones("Zone"), Home("Whole home"), Housekeeper("Housekeeper"), Scenario("Scenario") }
private const val MOST_ZONES = 5

/** The clean being set up. Kept per robot while the app is open, so switching robots loses nothing. */
class Setup {
    /** The map the rooms and zones below belong to. */
    var map: String? = null
    var what by mutableStateOf(What.Rooms)
    var rooms by mutableStateOf(emptyList<Int>())
    var zones by mutableStateOf(emptyList<Draft>())
    /** The zone last touched. */
    var zone by mutableIntStateOf(0)
    /** A clean kept on the robot, by its number. */
    var scenario by mutableStateOf<String?>(null)
    var mode by mutableStateOf<WorkMode?>(null)
    var suction by mutableStateOf<Suction?>(null)
    var water by mutableStateOf<Water?>(null)
    var depth by mutableStateOf<Depth?>(null)
    var passes by mutableIntStateOf(1)
    var edges by mutableStateOf<Boolean?>(null)
}

private val setups = mutableMapOf<RobotId, Setup>()
private enum class Tool { None, GoTo, Boundaries, Rooms, Maps }
/** The word in the sentence being changed. */
private enum class Word { Target, Scenario, Mode, Depth, Suction, Water }

@Composable
fun RobotScreen(robot: Robot, link: Link, onBack: () -> Unit, onSettings: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    val setup = setups.getOrPut(robot.id) { Setup() }
    var tool by remember(robot.id) { mutableStateOf(Tool.None) }
    var word by remember(robot.id) { mutableStateOf<Word?>(null) }
    var busy by remember(robot.id) { mutableStateOf(false) }
    var problem by remember(robot.id) { mutableStateOf<String?>(null) }
    fun run(work: suspend () -> Outcome) {
        if (busy) return
        busy = true; problem = null
        scope.launch { problem = (work() as? Outcome.Failed)?.explain(); busy = false }
    }
    BackHandler(tool != Tool.None || word != null) { tool = Tool.None; word = null }
    LaunchedEffect(robot.isOut) { if (robot.isOut) word = null }
    val turns by LocalContext.current.floorplan.savedCleans.turns.collectAsState()
    val map = robot.map?.let { it.copy(rotation = it.rotation + 90 * (turns[robot.id.did] ?: 0)) }
    LaunchedEffect(map?.id) {
        val id = map?.id ?: return@LaunchedEffect
        // Room 3 downstairs is a different room upstairs.
        if (setup.map != null && setup.map != id) { setup.rooms = emptyList(); setup.zones = emptyList(); setup.scenario = null }
        setup.map = id
    }
    val saved = LocalContext.current.floorplan.savedCleans
    LaunchedEffect(map?.id, robot.state.maps.size) { if (map != null && robot.state.maps.size == 1) saved.belongTo(robot.id, map.id) }
    if (tool == Tool.Maps) { MapsScreen(robot) { tool = Tool.None }; return }
    if (tool == Tool.Boundaries && map != null) { BoundaryEditor(robot, map) { tool = Tool.None }; return }
    if (tool == Tool.Rooms && map != null) { RoomEditor(robot, map) { tool = Tool.None }; return }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack, Modifier.size(52.dp)) { Icon(painterResource(R.drawable.ic_back), "Back", tint = Ink.text) }
            Column(Modifier.weight(1f)) {
                Text(robot.name, style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val (words, bad) = robot.status(link)
                Text(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.small.copy(color = if (bad) Ink.problem else Ink.muted), maxLines = 2)
            }
            if (map != null || robot.state.maps.isNotEmpty()) MapMenu(robot, { tool = it }) { run { service.act(robot.id, Action.Relocate) } }
            IconButton(onSettings, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_tune), "${robot.name} settings", tint = Ink.text) }
        }
        MapAndPanel({ area -> Box(area) {
            if (map == null || robot.state.mapping) {
                Column(Modifier.align(Alignment.Center).padding(32.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                    when {
                        robot.state.mapping -> Text("${robot.name} is drawing a new map. It will show here when it's finished.", style = Type.small, textAlign = TextAlign.Center)
                        robot.state.reach == Reach.Offline -> Text("The map will load when the robot reconnects.", style = Type.small)
                        !robot.asked || busy -> { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp); Text("Loading the map", style = Type.small) }
                        else -> {
                            Text(if (robot.isSilent) "The map will show once the robot answers." else if (robot.state.mapUnread != null) "The map didn't load. Trying again by itself.\n${robot.state.mapUnread}" else if (robot.can(Capability.QuickMap)) "The robot hasn't sent a map. Start a quick map, or it draws one on its first whole-home clean." else "The robot hasn't sent a map. It draws one on its first whole-home clean.", style = Type.small, textAlign = TextAlign.Center)
                            if (robot.can(Capability.QuickMap) && !robot.isSilent && robot.state.mapUnread == null) MainButton("Quick map") { tool = Tool.Maps }
                            QuietButton(if (robot.isSilent) "Ask again" else "Load map again") { run { service.refresh(robot.id); Outcome.Done } }
                        }
                    }
                }
            } else {
                val choosing = !robot.isOut && tool == Tool.None
                val pick = choosing && robot.can(Capability.Rooms) && !map.remembered
                MapCanvas(
                    map, Modifier.fillMaxSize(),
                    selected = if (choosing && setup.what == What.Rooms) setup.rooms else emptyList(),
                    drafts = if (choosing && setup.what == What.Zones) setup.zones else emptyList(),
                    active = setup.zone,
                    showTrace = robot.isOut, pickable = pick, docked = robot.state.onDock,
                    onDraft = { i, d -> setup.zones = setup.zones.toMutableList().also { if (i in it.indices) it[i] = d }; setup.zone = i },
                    onTap = { point ->
                        when {
                            tool == Tool.GoTo -> { tool = Tool.None; run { service.goTo(robot.id, point) } }
                            // Touching a room is always enough to start choosing rooms.
                            pick -> map.rooms.lastOrNull { it.contains(point) }?.let { setup.what = What.Rooms; setup.toggle(it.id); if (word == Word.Target || word == Word.Scenario) word = null }
                        }
                    },
                )
                if (choosing && setup.what == What.Zones && setup.zones.isNotEmpty() && robot.can(Capability.SeveralZones)) Row(Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 10.dp), Arrangement.spacedBy(8.dp)) {
                    if (setup.zones.size > 1) QuietButton("Remove zone ${setup.zone + 1}") { setup.zones = setup.zones.filterIndexed { i, _ -> i != setup.zone }; setup.zone = setup.zones.lastIndex }
                    if (setup.zones.size < MOST_ZONES) QuietButton("Add a zone") { setup.zones += map.nextZone(setup.zones); setup.zone = setup.zones.lastIndex }
                }
                if (map.remembered) Text(robot.state.mapUnread?.let { "Last saved map. The current one didn't load: $it" } ?: "Last saved map. Getting the current one.", Modifier.align(Alignment.TopStart).fillMaxWidth().background(Ink.surface).padding(horizontal = 20.dp, vertical = 8.dp), style = Type.small)
            }
        } }) {
            // One height for every state, so the map never jumps.
            Box(Modifier.fillMaxWidth().heightIn(min = 150.dp).padding(start = 20.dp, end = 20.dp, bottom = 16.dp), Alignment.BottomStart) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    problem?.let { Problem(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                    when {
                        tool == Tool.GoTo -> {
                            Text("Tap where ${robot.name} should go", style = Type.heading)
                            QuietButton("Cancel", Modifier.fillMaxWidth()) { tool = Tool.None }
                        }
                        robot.isOut -> Running(robot, busy) { action -> run { service.act(robot.id, action) } }
                        else -> Prepare(robot, setup, busy, word, { word = it }) { word = null; run { service.clean(robot.id, setup.plan(robot)) } }
                    }
                }
            }
        }
    }
}

fun Robot.kinds() = What.entries.filter {
    when (it) {
        What.Rooms -> can(Capability.Rooms); What.Zones -> can(Capability.Zones)
        What.Housekeeper -> can(Capability.Housekeeper); What.Home -> true; What.Scenario -> can(Capability.SavedScenarios) || state.scenariosUnread != null
    }
}

/** Those for the map in use. */
fun Robot.scenarios() = if (!can(Capability.SavedScenarios)) emptyList() else state.scenarios.filter { s -> s.mapId == null || state.maps.none { it.active } || state.maps.any { it.active && it.id == s.mapId } }
private fun Setup.scene(robot: Robot) = robot.scenarios().firstOrNull { it.id == scenario }

/** With no room picked the whole home is meant, so there is always something to start. */
fun Setup.current(robot: Robot) = if (what !in robot.kinds() || what == What.Rooms && rooms.isEmpty() || what == What.Zones && zones.isEmpty() || what == What.Scenario && scene(robot) == null) What.Home else what

/** Whole-home passes need a separate setting that the 920 doesn't have. */
private fun Setup.canRepeat(robot: Robot) = robot.can(Capability.RoomPasses) && current(robot).let { it == What.Rooms || it == What.Zones || it == What.Home && robot.can(Capability.CleanCount) }

private fun Setup.toggle(id: Int) { rooms = if (id in rooms) rooms - id else rooms + id }

fun Setup.plan(robot: Robot) = CleanPlan(
    selection = when (current(robot)) {
        What.Rooms -> Selection.Rooms(rooms)
        What.Zones -> Selection.Zones(zones.map { it.zone() })
        What.Home -> Selection.WholeHome
        What.Housekeeper -> Selection.Housekeeper
        What.Scenario -> Selection.Saved(scene(robot)!!)
    },
    // Housekeeper and scenarios bring their own suction, water and passes.
    workMode = mode.takeUnless { ready(robot) },
    suction = suction.takeUnless { ready(robot) },
    water = water.takeUnless { ready(robot) },
    passes = if (canRepeat(robot)) passes else 1,
    edgeDeepClean = if (robot.can(Capability.EdgeDeepClean) && current(robot) != What.Scenario) edges ?: robot.state.settings.edgeDeepClean else null,
    depth = depth.takeUnless { ready(robot) },
)
private fun Setup.ready(robot: Robot) = current(robot).let { it == What.Housekeeper || it == What.Scenario }

@Composable
private fun MapMenu(robot: Robot, onTool: (Tool) -> Unit, onRelocate: () -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    val app = LocalContext.current.floorplan
    val scope = rememberCoroutineScope()
    IconButton({ open = true }, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_map), "Map tools", tint = Ink.text) }
    DropdownMenu(open, { open = false }, containerColor = Ink.surface) {
        if (robot.can(Capability.EditBoundaries)) DropdownMenuItem({ Text("No-go and no-mop areas") }, { open = false; onTool(Tool.Boundaries) }, enabled = !robot.isOut && robot.map?.remembered == false)
        if (robot.can(Capability.Rooms) && robot.can(Capability.EditRooms)) DropdownMenuItem({ Text("Edit rooms") }, { open = false; onTool(Tool.Rooms) }, enabled = !robot.isOut && robot.map?.remembered == false)
        if (robot.can(Capability.GoToPoint)) DropdownMenuItem({ Text("Send to a spot") }, { open = false; onTool(Tool.GoTo) }, enabled = robot.ready)
        if (robot.hasMaps()) DropdownMenuItem({ Text(if (robot.can(Capability.QuickMap)) "Maps and quick map" else "Maps") }, { open = false; onTool(Tool.Maps) })
        DropdownMenuItem({ Text("Rotate map") }, { open = false; app.savedCleans.turn(robot.id) })
        if (robot.can(Capability.Relocate)) DropdownMenuItem({ Text("Find position on map") }, { open = false; onRelocate() }, enabled = robot.ready)
        if (robot.can(Capability.SwitchMap)) robot.state.maps.filter { !it.active }.forEach { map ->
            DropdownMenuItem({ Text("Switch to ${map.name}") }, { open = false; scope.launch { app.service.change(robot.id, Change.UseMap(map.id)) } }, enabled = robot.ready)
        }
    }
}

@Composable
private fun Running(robot: Robot, busy: Boolean, act: (Action) -> Unit) {
    val activity = robot.state.activity
    val room = robot.map?.let { m -> m.robot?.let { at -> m.rooms.lastOrNull { it.contains(Point(at.x, at.y)) }?.name } }
    Column {
        Text(if (robot.state.mapping) robot.doing() else if (activity == Activity.Cleaning && room != null) "Cleaning $room" else activity.label(), style = Type.title)
        Text(listOfNotNull(robot.state.job?.areaM2?.let { "$it m\u00B2" }, robot.state.job?.seconds?.let(::duration)).joinToString(" in ").ifEmpty { "Just started" }, style = Type.small)
    }
    Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(8.dp)) {
        if (activity == Activity.Returning) { MainButton("Stop here", Modifier.weight(1f), busy = busy) { act(Action.Stop) }; return@Row }
        val paused = activity == Activity.Paused
        MainButton(if (paused) "Resume" else "Pause", Modifier.weight(1f), busy = busy) { act(if (paused) Action.Resume else Action.Pause) }
        SymbolButton(R.drawable.ic_stop, if (robot.state.mapping) "End mapping" else "End clean", enabled = !busy) { act(Action.Stop) }
        SymbolButton(R.drawable.ic_into_dock, "Return to dock", enabled = !busy) { act(Action.Dock) }
    }
}

/** The clean as one sentence. Touch a word to change it; words with only two choices just switch over. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Prepare(robot: Robot, setup: Setup, busy: Boolean, word: Word?, onWord: (Word?) -> Unit, onStart: () -> Unit) {
    val now = robot.state.settings
    val what = setup.current(robot)
    val mode = setup.mode ?: now.workMode
    val depth = setup.depth ?: now.depth
    val suction = setup.suction ?: now.suction
    val water = setup.water ?: now.water
    var tall by remember { mutableIntStateOf(0) }
    if (word != null) {
        val height = with(LocalDensity.current) { maxOf(tall.toDp(), 142.dp) }
        when (word) {
            Word.Target, Word.Scenario -> Target(robot, setup, word == Word.Scenario, Modifier.height(height)) { onWord(null) }
            Word.Mode -> Bars(robot.modes, mode, { it.label() }, false, Modifier.height(height)) { setup.mode = it; onWord(null) }
            Word.Depth -> Bars(robot.depths, depth, { it.label() }, true, Modifier.height(height)) { setup.depth = it; onWord(null) }
            Word.Suction -> Bars(robot.suctions, suction, { it.label() }, true, Modifier.height(height)) { setup.suction = it; onWord(null) }
            Word.Water -> Bars(robot.waters, water, { it.label() }, true, Modifier.height(height)) { setup.water = it; onWord(null) }
        }
        return
    }
    val rooms = robot.map?.rooms.orEmpty()
    val target = when (what) {
        What.Rooms -> if (setup.rooms.size == 1) rooms.firstOrNull { it.id == setup.rooms[0] }?.name ?: "1 room" else "${setup.rooms.size} rooms"
        What.Zones -> if (setup.zones.size == 1) "this zone" else "${setup.zones.size} zones"
        What.Home -> "whole home"
        What.Housekeeper -> "Housekeeper"
        What.Scenario -> setup.scene(robot)!!.name
    }
    Column(Modifier.onSizeChanged { tall = it.height }) {
        FlowRow(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            val auto = what == What.Housekeeper || what == What.Scenario
            if (!auto && robot.can(Capability.WorkMode) && robot.modes.size > 1 && mode != null) Term(mode.label(), "Mode") { onWord(Word.Mode) }
            if (robot.kinds().size > 1) Term(target, "What to clean") { onWord(Word.Target) }
            // Named here too: behind "whole home" nobody would look for it.
            if (What.Scenario in robot.kinds() && what != What.Scenario) Term("scenarios", "to a scenario", false) { onWord(Word.Scenario) }
            if (!auto && robot.depths.size > 1 && depth != null) Term("${depth.label().lowercase()} clean", "How thorough") { onWord(Word.Depth) }
            if (!auto && robot.can(Capability.Suction) && robot.suctions.size > 1 && mode != WorkMode.Mop && suction != null) Term("${suction.label().lowercase()} suction", "Suction") { onWord(Word.Suction) }
            if (!auto && robot.can(Capability.Water) && robot.waters.size > 1 && mode != WorkMode.Vacuum && water != null) Term("${water.label().lowercase()} water", "Water") { onWord(Word.Water) }
            if (setup.canRepeat(robot)) Term(if (setup.passes == 1) "once" else "twice", "Passes") { setup.passes = 3 - setup.passes }
            if (robot.can(Capability.EdgeDeepClean) && what != What.Scenario && (setup.edges ?: now.edgeDeepClean) != null) {
                val on = setup.edges ?: now.edgeDeepClean ?: false
                Term(if (on) "with edges" else "no edges", "edge deep clean", on) { setup.edges = !on }
            }
        }
        val label = when (what) { What.Home -> "Clean whole home"; What.Housekeeper, What.Scenario -> "Start $target"; else -> "Clean $target" }
        MainButton(label, Modifier.fillMaxWidth(), robot.state.reach == Reach.Online && robot.state.activity != null, busy, onStart)
    }
}

@Composable
private fun Term(text: String, what: String, strong: Boolean = true, onClick: () -> Unit) {
    val line = if (strong) Ink.accent else Ink.line
    Box(Modifier.heightIn(min = 38.dp).clickable(onClickLabel = "Change ${what.lowercase()}", role = Role.Button, onClick = onClick), Alignment.CenterStart) {
        Text(text, Modifier.drawBehind { drawRect(line, Offset(0f, size.height + 1.dp.toPx()), Size(size.width, 2.dp.toPx())) }, style = Type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (strong) Ink.text else Ink.muted), maxLines = 1)
    }
}

/** Kinds of clean, with this phone's saved ones above them. */
@Composable
private fun Target(robot: Robot, setup: Setup, scenario: Boolean, modifier: Modifier, onDone: () -> Unit) {
    val saved = LocalContext.current.floorplan.savedCleans
    val all by saved.all.collectAsState()
    var naming by remember { mutableStateOf(false) }
    val mine = all[robot.id.did].orEmpty().filter { it.map == null || it.map == robot.map?.id }
    val now = robot.state.settings
    Column(modifier, Arrangement.spacedBy(8.dp, Alignment.Bottom)) {
        val scenes = robot.scenarios(); var listing by remember { mutableStateOf(scenario || setup.current(robot) == What.Scenario) }; var checking by remember { mutableStateOf(false) }
        val service = LocalContext.current.floorplan.service; val scope = rememberCoroutineScope()
        // One made in ECOVACS HOME a moment ago should be here too.
        fun look() { if (!checking) { checking = true; scope.launch { try { service.readScenarios(robot.id) } finally { checking = false } } } }
        LaunchedEffect(Unit) { if (scenario) look() }
        if (listing) Scenes(robot, scenes, setup.scenario.takeIf { setup.current(robot) == What.Scenario }, checking) { setup.scenario = it.id; setup.what = What.Scenario; onDone() }
        val drawn = setup.current(robot).let { it == What.Rooms || it == What.Zones }
        if (!listing && (robot.can(Capability.Rooms) || mine.isNotEmpty() || drawn)) Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            mine.forEach { clean ->
                Row(Modifier.height(50.dp), verticalAlignment = Alignment.CenterVertically) {
                    Choice(clean.name, false, Modifier.fillMaxHeight(), role = Role.Button) {
                        val known = robot.map?.rooms.orEmpty().map { it.id }
                        setup.what = if (clean.zones.isEmpty()) What.Rooms else What.Zones; setup.rooms = clean.rooms.filter { it in known }
                        if (clean.zones.isNotEmpty()) { setup.zones = clean.zones; setup.zone = 0 }
                        setup.mode = clean.mode; setup.suction = clean.suction; setup.water = clean.water; setup.passes = clean.passes; setup.edges = clean.edges; setup.depth = clean.depth
                        onDone()
                    }
                    IconButton({ saved.remove(robot.id, clean.name) }) { Icon(painterResource(R.drawable.ic_close), "Delete ${clean.name}", Modifier.size(18.dp), tint = Ink.muted) }
                }
            }
            if (drawn) TextButton({ naming = true }) { Text("Save this clean", style = Type.heading.copy(color = Ink.main)) }
            else if (mine.isEmpty()) Text("Tap rooms on the map, or choose:", style = Type.small)
        }
        // Rooms are chosen on the map itself, so this only has to offer the rest.
        Bars(robot.kinds().filter { it != What.Rooms }, if (listing) What.Scenario else setup.current(robot), { it.label }, false, Modifier.height(80.dp)) { kind ->
            if (kind == What.Scenario) {
                listing = true; look()
                return@Bars
            }
            setup.what = kind
            if (kind == What.Zones && setup.zones.isEmpty()) robot.map?.let { setup.zones = listOf(it.startBox()); setup.zone = 0 }
            if (kind == What.Home) setup.rooms = emptyList()
            onDone()
        }
    }
    if (naming) NameDialog("Save this clean", "", { naming = false }) { name ->
        val p = setup.plan(robot)
        saved.put(robot.id, SavedClean(name, if (setup.current(robot) == What.Rooms) setup.rooms else emptyList(), p.suction ?: now.suction, p.water ?: now.water, p.workMode ?: now.workMode, p.passes ?: 1, p.edgeDeepClean, robot.map?.id, (p.depth ?: now.depth).takeIf { robot.depths.size > 1 }, if (setup.current(robot) == What.Zones) setup.zones else emptyList()))
        naming = false; onDone()
    }
}

/** Why there is nothing to pick from. */
private fun Robot.noScenarios(): String {
    fun here(s: Scenario) = s.mapId == null || state.maps.none { it.active } || state.maps.any { it.active && it.id == s.mapId }
    val off = state.scenariosOff.firstOrNull(::here); val far = state.scenarios.firstOrNull() ?: state.scenariosOff.firstOrNull()
    return when {
        state.scenariosUnread != null -> "The robot didn't list its scenarios: ${state.scenariosUnread}"
        off != null -> "${off.name} can't run: the robot marks it as not valid, or it has nothing to clean."
        far != null -> "None for this map. ${far.name} is for ${state.maps.firstOrNull { it.id == far.mapId }?.name ?: "a map the robot doesn't list"}."
        else -> "The robot lists no scenarios. Make one in ECOVACS HOME, then tap Scenario again."
    }
}

/** Everything needed to work out why a scenario is missing, and how ECOVACS HOME saves one when that was overheard. */
private fun Robot.scenarioDetails() = listOfNotNull(state.scenariosRaw ?: "not asked yet", state.scenariosHeard,
    "maps: ${state.maps.joinToString { "${it.id}${if (it.active) " in use" else ""}" }}", "model: $deviceClass, firmware ${state.firmware}").joinToString("\n")

/** The scenarios to pick from, or why there are none. */
@Composable
fun Scenes(robot: Robot, scenes: List<Scenario>, chosen: String?, checking: Boolean, onPick: (Scenario) -> Unit) {
    val context = LocalContext.current
    val copy = @Composable { TextButton({ context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Scenarios", robot.scenarioDetails())) }) { Text("Copy details", style = Type.heading.copy(color = Ink.main)) } }
    if (scenes.isNotEmpty()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            scenes.forEach { s -> Choice(s.name, chosen == s.id, Modifier.height(50.dp)) { onPick(s) } }
            // Another one may still be missing.
            copy()
        }
        return
    }
    val wait = checking || robot.state.scenariosRaw == null && !robot.asked
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (wait) "Checking for scenarios" else robot.noScenarios(), Modifier.weight(1f), style = Type.small)
        if (!wait) copy()
    }
}

/** A square about a quarter of the home across, so it starts out easy to grab. */
fun FloorMap.startBox(): Draft {
    val points = rooms.flatMap { it.outline }
    val half = if (points.isEmpty()) 700f else (points.maxOf { it.x } - points.minOf { it.x }).coerceIn(4000f, 14000f) / 8
    return Draft(startPoint(-half, half), startPoint(half, -half))
}

/** In the largest room without a zone yet, so a new one never lands on top of another. */
private fun FloorMap.nextZone(have: List<Draft>): Draft {
    val room = rooms.filter { r -> have.none { r.contains(Point((it.a.x + it.b.x) / 2, (it.a.y + it.b.y) / 2)) } }.maxByOrNull { r -> (r.outline.maxOf { it.x } - r.outline.minOf { it.x }) * (r.outline.maxOf { it.y } - r.outline.minOf { it.y }) }
        ?: return have.last().run { copy(a = Point(a.x + 400, a.y - 400), b = Point(b.x + 400, b.y - 400)) }
    val at = room.middle(); val half = minOf(room.outline.maxOf { it.x } - room.outline.minOf { it.x }, room.outline.maxOf { it.y } - room.outline.minOf { it.y }) * .3f
    return Draft(Point(at.x - half, at.y + half), Point(at.x + half, at.y - half))
}

fun FloorMap.startPoint(dx: Float, dy: Float): Point {
    val points = rooms.flatMap { it.outline }
    val x = if (points.isEmpty()) 0f else (points.minOf { it.x } + points.maxOf { it.x }) / 2
    val y = if (points.isEmpty()) 0f else (points.minOf { it.y } + points.maxOf { it.y }) / 2
    return Point(x + dx, y + dy)
}

@Composable
fun <T> Picker(title: String, values: List<T>, chosen: T?, label: (T) -> String, enabled: Boolean = true, onPick: (T) -> Unit) = Column {
    Text(title, Modifier.padding(bottom = 6.dp), style = Type.heading)
    Segments(values, chosen, label, enabled = enabled, onPick = onPick)
}

@Composable
private fun BoundaryEditor(robot: Robot, map: FloorMap, onClose: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<Pair<BoundaryKind, Draft>?>(null) }
    var marked by remember { mutableStateOf<Boundary?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun send(change: Change) {
        busy = true; problem = null
        scope.launch {
            when (val r = service.change(robot.id, change)) { is Outcome.Failed -> problem = r.explain(); Outcome.Done -> { draft = null; marked = null } }
            busy = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        Bar("No-go and no-mop areas", onClose)
        MapAndPanel({ area -> MapCanvas(
            map, area, drafts = listOfNotNull(draft?.second), marked = marked, showTrace = false, docked = robot.state.onDock,
            onDraft = { _, d -> draft = draft?.copy(second = d) },
            onTap = { p -> if (draft == null) marked = map.boundaries.firstOrNull { it.near(p) } },
        ) }) { Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(10.dp)) {
            val d = draft; val m = marked
            when {
                d != null -> {
                    Text("Drag the corners to size it, or the middle to move it.", style = Type.small)
                    MainButton(if (d.second.line) "Save wall" else if (d.first == BoundaryKind.NoGo) "Save no-go area" else "Save no-mop area", Modifier.fillMaxWidth(), busy = busy) { send(Change.AddBoundary(d.first, d.second.points())) }
                    QuietButton("Cancel", Modifier.fillMaxWidth(), !busy) { draft = null }
                }
                m != null -> {
                    MainButton(if (m.kind == BoundaryKind.NoMop) "Remove no-mop area" else if (m.points.size == 2) "Remove wall" else "Remove no-go area", Modifier.fillMaxWidth(), busy = busy) { send(Change.RemoveBoundary(m)) }
                    QuietButton("Keep it", Modifier.fillMaxWidth(), !busy) { marked = null }
                }
                else -> {
                    Text(if (map.boundaries.isEmpty()) "Nothing is blocked on this map." else "Tap an area on the map to remove it.", style = Type.small)
                    val box = map.startBox()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QuietButton("No-go", Modifier.weight(1f)) { draft = BoundaryKind.NoGo to box }
                        QuietButton("No-mop", Modifier.weight(1f)) { draft = BoundaryKind.NoMop to box }
                        QuietButton("Wall", Modifier.weight(1f)) { draft = BoundaryKind.NoGo to Draft(map.startPoint(-700f, 0f), map.startPoint(700f, 0f), line = true) }
                    }
                }
            }
            problem?.let { Problem(it) }
        } }
    }
}

@Composable
private fun RoomEditor(robot: Robot, map: FloorMap, onClose: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    var chosen by remember { mutableStateOf(emptyList<Int>()) }
    var cut by remember { mutableStateOf<Draft?>(null) }
    var naming by remember { mutableStateOf(false) }
    var caring by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val rooms = map.rooms.filter { it.id in chosen }
    fun send(change: Change) {
        busy = true; problem = null
        scope.launch {
            when (val r = service.change(robot.id, change)) { is Outcome.Failed -> problem = r.explain(); Outcome.Done -> { cut = null; chosen = emptyList() } }
            busy = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        Bar("Edit rooms", onClose)
        MapAndPanel({ area -> MapCanvas(
            map, area, selected = chosen, drafts = listOfNotNull(cut), showTrace = false, pickable = cut == null, docked = robot.state.onDock,
            onDraft = { _, d -> cut = d },
            onTap = { p -> if (cut == null && !busy) map.rooms.lastOrNull { it.contains(p) }?.let { r -> chosen = if (r.id in chosen) chosen - r.id else chosen + r.id } },
        ) }) { Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(10.dp)) {
            val line = cut
            when {
                line != null -> {
                    Text("Drag the ends so the line crosses ${rooms.firstOrNull()?.name} from wall to wall.", style = Type.small)
                    MainButton("Split room", Modifier.fillMaxWidth(), rooms.size == 1, busy) { send(Change.SplitRoom(rooms[0].id, line.a, line.b)) }
                    QuietButton("Cancel", Modifier.fillMaxWidth(), !busy) { cut = null }
                }
                rooms.isEmpty() -> Text(if (robot.can(Capability.RoomCare)) "Tap one room to rename it, split it or choose how it's cleaned, or neighbouring rooms to merge them." else "Tap one room to rename or split it, or neighbouring rooms to merge them.", style = Type.small)
                rooms.size == 1 -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { if (rooms[0].care != null) QuietButton("Cleaning settings", Modifier.fillMaxWidth(), !busy) { caring = true }; Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuietButton("Rename ${rooms[0].name}", Modifier.weight(1.6f), !busy) { naming = true }
                    QuietButton("Split", Modifier.weight(1f), !busy) {
                        val o = rooms[0].outline
                        val l = o.minOf { it.x }; val r = o.maxOf { it.x }; val b = o.minOf { it.y }; val t = o.maxOf { it.y }
                        cut = if (r - l > t - b) Draft(Point((l + r) / 2, t + 100), Point((l + r) / 2, b - 100), true) else Draft(Point(l - 100, (t + b) / 2), Point(r + 100, (t + b) / 2), true)
                    }
                } }
                else -> {
                    Text(rooms.joinToString(" and ") { it.name } + " will become one room.", style = Type.small)
                    MainButton("Merge ${rooms.size} rooms", Modifier.fillMaxWidth(), busy = busy) { send(Change.MergeRooms(chosen)) }
                }
            }
            if (busy && cut == null && rooms.size == 1) Text("Saving", style = Type.small)
            problem?.let { Problem(it) }
        } }
    }
    val one = rooms.singleOrNull(); val care = one?.care
    if (caring && one != null && care != null) RoomCareDialog(robot, one, care, { caring = false }) { new ->
        caring = false; busy = true; problem = null
        scope.launch {
            val steps = listOfNotNull(Change.SetRoomCare(one.id, new).takeIf { new != care }, Change.SetRoomPreferences(true).takeIf { robot.can(Capability.RoomPreferences) && robot.state.settings.roomPreferences == false })
            for (step in steps) { val r = service.change(robot.id, step); if (r is Outcome.Failed) { problem = r.explain(); break } }
            if (problem == null) chosen = emptyList()
            busy = false
        }
    }
    if (naming) NameDialog("Rename room", rooms.firstOrNull()?.name.orEmpty(), { naming = false }) { name -> naming = false; rooms.firstOrNull()?.let { send(Change.RenameRoom(it.id, name)) } }
}

/** Suction, water and passes for one room. */
@Composable
private fun RoomCareDialog(robot: Robot, room: RoomArea, start: RoomCare, onClose: () -> Unit, onSave: (RoomCare) -> Unit) {
    var care by remember { mutableStateOf(start) }
    AlertDialog(
        onClose, title = { Text(room.name, style = Type.title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(14.dp)) {
            Picker("Suction", robot.suctions, care.suction, { it.label() }) { care = care.copy(suction = it) }
            Picker("Water", robot.waters, care.water, { it.label() }) { care = care.copy(water = it) }
            Picker("Passes", listOf(1, 2), care.passes, { if (it == 1) "Once" else "Twice" }) { care = care.copy(passes = it) }
            if (robot.state.settings.roomPreferences == false) Text("These apply when \"Use each room's own settings\" is on. Saving turns it on.", style = Type.small)
        } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
        confirmButton = { TextButton({ onSave(care) }) { Text("Save") } },
    )
}

private fun Boundary.near(p: Point): Boolean {
    val slack = if (points.size == 2) 250f else 0f
    return p.x in points.minOf { it.x } - slack..points.maxOf { it.x } + slack && p.y in points.minOf { it.y } - slack..points.maxOf { it.y } + slack
}
