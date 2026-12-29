package app.floorplan

import android.media.MediaPlayer
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The languages and voices Ecovacs offers for this model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceScreen(robot: Robot, onClose: () -> Unit) {
    val context = LocalContext.current
    val service = context.floorplan.service
    val scope = rememberCoroutineScope()
    val voice = robot.state.voice
    var attempt by remember { mutableIntStateOf(0) }
    var picked by remember { mutableStateOf<String?>(null) }
    var setting by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val languages by produceState<Result<List<VoiceLanguage>>?>(null, robot.id, attempt) { value = null; value = service.voiceLanguages(robot.id) }
    val offered = languages?.getOrNull().orEmpty()
    val language = picked ?: offered.firstOrNull { it.code.equals(voice?.language, true) }?.code ?: voice?.language ?: offered.firstOrNull()?.code
    val packs by produceState<Result<List<VoicePack>>?>(null, robot.id, attempt, language, languages != null) {
        value = null
        if (language != null && languages != null) value = service.voices(robot.id, language)
    }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    fun quiet() { player?.release(); player = null }
    DisposableEffect(Unit) { onDispose { quiet() } }
    fun listen(pack: VoicePack) {
        problem = null
        scope.launch {
            quiet()
            val bytes = service.voiceSample(pack)
            val played = bytes != null && runCatching {
                val file = File(context.cacheDir, "voice-sample")
                withContext(Dispatchers.IO) { file.writeBytes(bytes) }
                player = MediaPlayer().apply { setDataSource(file.path); prepare(); start() }
            }.isSuccess
            if (!played) problem = "The sample couldn't be played."
        }
    }
    fun use(pack: VoicePack) {
        if (setting != null) return
        setting = pack.id; problem = null
        scope.launch { problem = (service.change(robot.id, Change.UseVoice(pack)) as? Outcome.Failed)?.explain(); setting = null }
    }
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize(), color = Ink.paper) { Column {
        Bar("Robot's voice", onClose)
        Column(Modifier.page().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            problem?.let { Problem(it, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) }
            val list = packs
            if (languages?.isFailure == true || list?.isFailure == true) {
                Text("Ecovacs didn't send its list of voices.", Modifier.padding(vertical = 12.dp), style = Type.body)
                QuietButton("Try again") { attempt++ }
                return@Column
            }
            if (languages == null) { Loading("Asking Ecovacs for voices"); return@Column }
            if (offered.size > 1) Section("Language") {
                FlowRow(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(6.dp), Arrangement.spacedBy(6.dp)) {
                    offered.forEach { l -> Choice(l.name, l.code == language, enabled = setting == null) { picked = l.code } }
                }
            }
            if (language == null || list?.getOrNull()?.isEmpty() == true) { Text("Ecovacs has no voices for this robot.", Modifier.padding(vertical = 16.dp), style = Type.body); return@Column }
            if (list == null) { Loading("Asking Ecovacs for voices"); return@Column }
            Section("Voice") {
                list.getOrThrow().forEachIndexed { i, pack ->
                    if (i > 0) HorizontalDivider(color = Ink.rule)
                    val now = voice?.id == pack.id && voice.language.equals(pack.language, true)
                    val fetching = voice?.download?.takeIf { it.stage == Download.Stage.Running && it.voiceId == pack.id }
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(pack.name, style = Type.heading)
                            val note = if (setting == pack.id || fetching != null) "Downloading" + fetching?.percent?.let { " $it%" }.orEmpty() else pack.about
                            note?.let { Text(it, style = Type.small) }
                        }
                        if (pack.sample != null) TextButton({ listen(pack) }) { Text("Listen") }
                        if (now && setting != pack.id) Text("In use", Modifier.padding(horizontal = 12.dp), style = Type.small)
                        else TextButton({ use(pack) }, enabled = setting == null && fetching == null) { Text("Use") }
                    }
                }
            }
            Text("${robot.name} downloads the voice itself, so leave it on the dock until it's done.", Modifier.padding(top = 12.dp, start = 4.dp), style = Type.small)
        }
    } }
}

@Composable
private fun Loading(text: String) = Row(Modifier.padding(vertical = 20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    Text(text, style = Type.small)
}

/** Which firmware the robot has, whether there is newer, and installing it. */
@Composable
fun FirmwareScreen(robot: Robot, onClose: () -> Unit) {
    val service = LocalContext.current.floorplan.service
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val update = robot.state.update
    val running = update?.stage == Update.Stage.Downloading || update?.stage == Update.Stage.Installing
    // The version changes once an update is in, and then the answer is out of date.
    val answer by produceState<Result<Firmware>?>(null, robot.id, attempt, robot.state.firmware) { value = null; value = service.firmware(robot.id) }
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize(), color = Ink.paper) { Column {
        Bar("Firmware", onClose)
        Column(Modifier.page().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            Section("On ${robot.name}") { Text(robot.state.firmware ?: "Not reported yet", Modifier.padding(vertical = 10.dp), style = Type.body) }
            problem?.let { Problem(it, Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }) }
            val found = answer
            when {
                running -> Section("Updating") { Column(Modifier.padding(vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(10.dp)) {
                    val percent = update.percent
                    Text(if (update.stage == Update.Stage.Installing) "Installing" else "Downloading" + percent?.let { " $it%" }.orEmpty(), style = Type.heading)
                    if (percent != null) Meter(percent, Modifier.fillMaxWidth(), low = -1) else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Leave ${robot.name} on its dock and don't switch it off. It restarts by itself and may show as offline for a few minutes. You can close the app.", style = Type.small)
                } }
                found == null -> Loading("Checking for an update")
                found.isFailure -> { Text("Couldn't check for an update.", Modifier.padding(vertical = 12.dp), style = Type.body); QuietButton("Try again") { attempt++ } }
                else -> {
                    val new = found.getOrThrow()
                    if (new.version == null) Text("This is the newest version.", Modifier.padding(top = 16.dp, start = 4.dp), style = Type.body)
                    else Section("Version ${new.version} is available") { Column(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
                        new.notes?.let { Text(it, style = Type.body) }
                        if (update?.stage == Update.Stage.Failed) Problem("The last update didn't finish.")
                        MainButton("Install update", Modifier.fillMaxWidth(), !robot.isOut && robot.state.reach != Reach.Offline, busy) { asking = true }
                        Text("${robot.name} has to be charging on its dock with at least half a battery.", style = Type.small)
                    } }
                }
            }
        }
    } }
    if (asking) AlertDialog(
        { asking = false }, title = { Text("Install the update?", style = Type.title) },
        text = { Text("${robot.name} can't clean while it updates, and it can't go back to the old version. Don't switch it off until it's finished.", style = Type.body) },
        dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
        confirmButton = { TextButton({
            asking = false; busy = true; problem = null
            scope.launch { problem = (service.act(robot.id, Action.UpdateFirmware) as? Outcome.Failed)?.explain(); busy = false }
        }) { Text("Install") } },
    )
}
