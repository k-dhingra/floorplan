package app.floorplan

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.floorplan.core.PairResult
import app.floorplan.core.PairStep
import app.floorplan.core.RobotId
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class Stage { Wifi, Reset, Working, Done, Failed }

@Composable
fun AddRobotScreen(title: String, onBack: () -> Unit, onAdded: (RobotId) -> Unit) {
    val context = LocalContext.current
    val service = context.floorplan.service
    val joiner = remember { hotspotJoiner(context) }
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf(Stage.Wifi) }
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf(PairStep.Preparing) }
    var result by remember { mutableStateOf<PairResult?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    fun start() {
        stage = Stage.Working; step = PairStep.Preparing
        work = scope.launch {
            val r = service.pair(ssid, password, joiner ?: return@launch) { step = it }
            result = r
            stage = if (r is PairResult.Paired) Stage.Done else Stage.Failed
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }
    fun connect() { if (needsLocalNetworkPermission(context)) ask.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) else start() }
    /** A VPN is worth knowing about before the robot is put in setup mode, which times out. */
    fun prepare() {
        scope.launch {
            val vpn = joiner?.obstacle() == PairResult.Why.VpnBlocks
            if (vpn) result = PairResult.Failed(PairResult.Why.VpnBlocks)
            stage = if (vpn) Stage.Failed else Stage.Reset
        }
    }
    fun leave() { when (stage) { Stage.Reset, Stage.Failed -> stage = Stage.Wifi; Stage.Working -> { work?.cancel(); stage = Stage.Reset }; else -> onBack() } }
    androidx.activity.compose.BackHandler { leave() }
    val view = LocalView.current
    DisposableEffect(stage) { view.keepScreenOn = stage == Stage.Working; onDispose { view.keepScreenOn = false } }

    Column(Modifier.fillMaxSize()) {
        Bar(title, ::leave)
        Column(Modifier.page(480.dp).padding(horizontal = 20.dp).padding(bottom = 24.dp), Arrangement.spacedBy(12.dp)) {
            when (stage) {
                Stage.Wifi -> {
                    if (joiner == null) { Text("Adding a robot needs Android 10 or newer.", style = Type.body); return@Column }
                    Text("Which Wi-Fi should the robot use?", style = Type.heading)
                    Text("It needs a 2.4 GHz network. If your router uses one name for 2.4 and 5 GHz, enter that name.", style = Type.small)
                    OutlinedTextField(ssid, { ssid = it }, Modifier.fillMaxWidth(), label = { Text("Wi-Fi name") }, singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    OutlinedTextField(
                        password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Wi-Fi password") }, singleLine = true,
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        trailingIcon = { TextButton({ shown = !shown }) { Text(if (shown) "Hide" else "Show") } },
                    )
                    val problem = when {
                        ssid != ssid.trim() -> "The name starts or ends with a space. Check that's right."
                        password.isNotEmpty() && password.length < 8 -> "Wi-Fi passwords have at least 8 characters."
                        else -> null
                    }
                    problem?.let { Problem(it) }
                    MainButton("Next", Modifier.fillMaxWidth(), ssid.isNotBlank() && (password.isEmpty() || password.length >= 8), onClick = ::prepare)
                }
                Stage.Reset -> {
                    Text("Put the robot in setup mode", style = Type.heading)
                    Text("1. Switch the robot on and wait for its start-up sound.", style = Type.body)
                    Text("2. Press its RESET button for about a second, until it says it's ready to connect. On most models the button is under the top cover.", style = Type.body)
                    Text("If it mentions Bluetooth, press the spot-clean and RESET buttons together instead.", style = Type.small)
                    Text("3. Tap Connect to robot, then choose the ECOVACS_ network Android lists.", style = Type.body)
                    Text("Keep the phone near the robot.", style = Type.small)
                    if (needsLocalNetworkPermission(context)) Text("Android will ask about nearby devices. Allow it, or the phone can't reach the robot.", style = Type.small)
                    MainButton("Connect to robot", Modifier.fillMaxWidth(), onClick = ::connect)
                }
                Stage.Working -> {
                    val names = mapOf(
                        PairStep.Preparing to "Contacting Ecovacs", PairStep.JoiningRobot to "Joining the robot's Wi-Fi", PairStep.SendingWifi to "Giving it your Wi-Fi details",
                        PairStep.WaitingForRobot to "Waiting for it to come online", PairStep.Adding to "Adding it to your account",
                    )
                    names.forEach { (s, name) ->
                        Row(Modifier.heightIn(min = 36.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                            Box(Modifier.size(20.dp), Alignment.Center) {
                                if (s == step) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                if (s < step) Icon(painterResource(R.drawable.ic_check), "Done", tint = Ink.main)
                            }
                            Text(name, style = if (s == step) Type.heading else Type.body.copy(color = Ink.muted))
                        }
                    }
                    if (step == PairStep.WaitingForRobot) Text("This can take two minutes.", style = Type.small)
                }
                Stage.Done -> {
                    val paired = result as PairResult.Paired
                    var name by remember { mutableStateOf(paired.name.orEmpty()) }
                    var problem by remember { mutableStateOf<String?>(null) }
                    Text("Connected", style = Type.heading)
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Robot name") }, singleLine = true)
                    problem?.let { Problem(it) }
                    MainButton("Save name", Modifier.fillMaxWidth(), name.isNotBlank()) {
                        scope.launch {
                            val r = if (name.trim() == paired.name) app.floorplan.core.Outcome.Done else service.rename(paired.robot, name.trim())
                            if (r is app.floorplan.core.Outcome.Failed) problem = r.explain() else onAdded(paired.robot)
                        }
                    }
                }
                Stage.Failed -> {
                    val why = (result as PairResult.Failed)
                    val (title, help) = why.explain()
                    Text(title, style = Type.heading)
                    Text(help, style = Type.body)
                    MainButton("Try again", Modifier.fillMaxWidth(), onClick = if (why.why == PairResult.Why.VpnBlocks) ::prepare else ::connect)
                    when (why.why) {
                        PairResult.Why.VpnBlocks -> QuietButton("Open VPN settings", Modifier.fillMaxWidth()) { runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } }
                        PairResult.Why.LocalNetworkDenied -> QuietButton("Open app settings", Modifier.fillMaxWidth()) {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                        }
                        else -> QuietButton("Change Wi-Fi details", Modifier.fillMaxWidth()) { stage = Stage.Wifi }
                    }
                }
            }
        }
    }
}

private fun PairResult.Failed.explain() = when (why) {
    PairResult.Why.VpnBlocks -> "Your VPN is blocking the robot's Wi-Fi" to "Turn off your VPN, connect the robot, then turn it back on. To leave it on, exclude Floorplan in the VPN app. In Tailscale, tap your picture, then App split tunneling."
    PairResult.Why.LocalNetworkDenied -> "Floorplan isn't allowed to reach the robot" to "Android needs your permission before the phone can talk to the robot's Wi-Fi. Allow nearby devices, then try again."
    PairResult.Why.NoInternet -> "This phone couldn't reach Ecovacs" to "Check that this phone is online, then try again. Nothing was sent to the robot."
    PairResult.Why.NotSignedIn -> "Your sign-in has ended" to "Go back and sign in again."
    PairResult.Why.HotspotNotJoined -> "The robot's Wi-Fi wasn't joined" to "Press RESET on the robot again and choose the ECOVACS_ network when Android lists it. If nothing is listed, press the spot-clean and RESET buttons together to turn on the robot's Wi-Fi."
    PairResult.Why.RobotSilent -> if (detail == "No confirmation")
        "Couldn't confirm the connection" to "The phone sent the Wi-Fi details, but neither the robot nor Ecovacs confirmed setup. Check the robot's Wi-Fi light before trying again."
    else "Couldn't finish setup on the robot's Wi-Fi" to "Stay beside the robot and try again. If it happens again, report this error: $detail."
    PairResult.Why.RobotRefused -> "The robot refused the Wi-Fi details" to "It replied with $detail. Press RESET and try again."
    PairResult.Why.NeverCameOnline -> "The robot didn't come online" to "It got your Wi-Fi details but never reached Ecovacs. The usual causes are a wrong Wi-Fi password or a 5 GHz-only network. Check the password, press RESET, and try again."
    PairResult.Why.NotAdded -> "Online, but not added to your account" to "The robot is on your Wi-Fi. Try again to finish adding it."
}
