package app.floorplan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import java.util.Locale
import kotlinx.coroutines.launch

/** [expired] is the login being renewed. [onBack] leads out when there is another profile to return to. */
@Composable
fun SignIn(service: RobotService, expired: Session.Expired?, onBack: (() -> Unit)? = null, onSettings: () -> Unit = {}) {
    var email by rememberSaveable { mutableStateOf(expired?.email.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var country by rememberSaveable { mutableStateOf(expired?.country ?: Locale.getDefault().country.ifEmpty { "AU" }) }
    var resetting by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (resetting) { ResetPassword(service, email.trim(), country, known = false) { resetting = false }; return }
    if (onBack != null) BackHandler(onBack = onBack)
    val ready = email.contains('@') && password.isNotEmpty()
    fun submit() {
        if (!ready || busy) return
        busy = true; problem = null
        scope.launch {
            val result = service.signIn(email.trim(), password, country)
            problem = (result as? Outcome.Failed)?.let {
                when (it.reason) {
                    Outcome.Reason.WrongPassword -> "Ecovacs replied: \"${it.detail}\" Check the region too. Repeated tries can lock the account for a while."
                    Outcome.Reason.Rejected -> "Ecovacs refused the sign-in: ${it.detail}. This isn't about your password."
                    else -> it.fromEcovacs()
                }
            }
            busy = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (onBack != null) Bar("Add a profile", onBack) else if (expired != null) HomeBar(onSettings)
        Column(Modifier.page(480.dp).padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text("Sign in to Ecovacs", Modifier.padding(top = if (onBack == null && expired == null) 56.dp else 16.dp), style = Type.title)
            Text(
                if (expired != null) "Ecovacs ended your last session. Sign in again to reach your robots."
                else "Use your ECOVACS HOME account.",
                Modifier.padding(top = 6.dp, bottom = 24.dp), style = Type.small,
            )
            OutlinedTextField(
                email, { email = it }, Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress },
                label = { Text("Email") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth().padding(top = 12.dp).semantics { contentType = ContentType.Password },
                label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            RegionRow(country) { country = it }
            problem?.let { Problem(it, Modifier.padding(vertical = 8.dp)) }
            MainButton(if (busy) "Signing in" else "Sign in", Modifier.fillMaxWidth().padding(top = 12.dp), ready, busy, onClick = ::submit)
            // Accounts in China are reset by text message, which this app can't do.
            if (country != "CN") TextButton({ resetting = true }, Modifier.padding(top = 4.dp), enabled = !busy) { Text("Forgot your password?") }
        }
    }
}

@Composable
fun RegionRow(country: String, onPick: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    LinkRow("Account region", Locale("", country).displayCountry) { choosing = true }
    if (choosing) CountryPicker({ choosing = false }) { onPick(it); choosing = false }
}

@Composable
private fun CountryPicker(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val all = remember { Locale.getISOCountries().map { it to Locale("", it).displayCountry }.sortedBy { it.second } }
    AlertDialog(
        onDismiss, confirmButton = {}, dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
        title = { Text("Account region", style = Type.title) },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search") }, singleLine = true)
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    all.filter { it.second.contains(query, true) }.forEach { (code, name) -> LinkRow(name) { onPick(code) } }
                }
            }
        },
    )
}

@Composable
fun EnterCode(service: RobotService, email: String, onBack: (() -> Unit)?, onStartOver: () -> Unit) {
    if (onBack != null) BackHandler(onBack = onBack)
    var code by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun submit() {
        if (code.isBlank() || busy) return
        busy = true; problem = null; note = null
        scope.launch {
            (service.verify(code.trim()) as? Outcome.Failed)?.let {
                problem = if (it.reason == Outcome.Reason.Rejected) "That code didn't work. Check it or ask for a new one." else it.fromEcovacs()
            }
            busy = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (onBack != null) Bar("Add a profile", onBack)
        Column(Modifier.page(480.dp).padding(horizontal = 24.dp)) {
            Text("Check your email", Modifier.padding(top = if (onBack == null) 56.dp else 16.dp), style = Type.title)
            Text("Ecovacs sent a code to $email. You only need it the first time you use this phone.", Modifier.padding(top = 6.dp, bottom = 24.dp), style = Type.small)
            OutlinedTextField(
                code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Code") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            problem?.let { Problem(it, Modifier.padding(top = 8.dp)) }
            note?.let { Text(it, Modifier.padding(top = 8.dp), style = Type.small) }
            MainButton("Verify code", Modifier.fillMaxWidth().padding(top = 16.dp), code.isNotBlank(), busy, onClick = ::submit)
            TextButton({
                scope.launch {
                    problem = null; note = null
                    when (val r = service.resendCode()) { is Outcome.Failed -> problem = r.fromEcovacs(); Outcome.Done -> note = "New code sent." }
                }
            }, Modifier.padding(top = 4.dp)) { Text("Send a new code") }
            TextButton(onStartOver) { Text("Use a different account") }
        }
    }
}

@Composable
fun NoRobots(service: RobotService, link: Link, onAdd: () -> Unit) {
    if (link is Link.Connecting || link is Link.Idle) { Waiting("Finding your robots"); return }
    Column(Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 480.dp).padding(24.dp), Arrangement.Center) {
        Text(if (link is Link.Live) "No robots on this account" else "Can't reach Ecovacs", style = Type.title)
        Text(
            if (link is Link.Live) "Add your robot to get started."
            else "This keeps trying in the background and will load when the connection returns.",
            Modifier.padding(top = 6.dp, bottom = 20.dp), style = Type.small,
        )
        if (link is Link.Live) MainButton("Add a robot", Modifier.padding(bottom = 10.dp), onClick = onAdd)
        QuietButton("Reconnect now") { service.onForeground() }
    }
}
