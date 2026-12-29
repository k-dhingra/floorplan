package app.floorplan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import app.floorplan.core.*
import kotlinx.coroutines.launch

private enum class Step { Email, Code, SignIn, Done }

/** Emails a code, sets the new password with it, then signs this profile in again: Ecovacs ends the old session. */
@Composable
fun ResetPassword(service: RobotService, email: String, country: String, known: Boolean, onBack: () -> Unit) {
    var address by rememberSaveable { mutableStateOf(email) }
    var region by rememberSaveable { mutableStateOf(country) }
    var step by rememberSaveable { mutableStateOf(Step.Email) }
    var code by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)

    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true; problem = null; note = null
        scope.launch { work(); busy = false }
    }
    fun send(again: Boolean) = run {
        when (val r = service.sendResetCode(address.trim(), region)) {
            is Outcome.Failed -> problem = r.fromEcovacs()
            Outcome.Done -> { step = Step.Code; if (again) { code = ""; note = "New code sent." } }
        }
    }
    suspend fun signIn() {
        // A phone Ecovacs wants to check again moves on to the emailed code by itself.
        when (val r = service.signIn(address.trim(), password, region)) { is Outcome.Failed -> problem = r.fromEcovacs(); Outcome.Done -> step = Step.Done }
    }
    fun change() {
        if (code.isBlank() || !goodPassword(password)) return
        run {
            when (val r = service.resetPassword(code.trim(), password)) {
                is Outcome.Failed -> problem = when {
                    r.reason == Outcome.Reason.NotSignedIn -> "Ask for a new code, then try again."
                    r.detail.endsWith("code 1012") -> "That code didn't work. Check it or ask for a new one."
                    else -> r.fromEcovacs()
                }
                Outcome.Done -> { step = Step.SignIn; signIn() }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Reset password", onBack)
        Column(Modifier.page(480.dp).padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 24.dp), Arrangement.spacedBy(12.dp)) {
            when (step) {
                Step.Email -> {
                    Text(if (known) "Ecovacs will email a code to $address." else "Ecovacs will email you a code.", style = Type.body)
                    if (!known) {
                        OutlinedTextField(
                            address, { address = it }, Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress }, label = { Text("Email") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                        )
                        RegionRow(region) { region = it }
                    }
                    problem?.let { Problem(it) }
                    MainButton("Send code", Modifier.fillMaxWidth(), address.contains('@'), busy) { send(false) }
                }
                Step.Code -> {
                    Text("Enter the code sent to ${address.trim()} and choose a new password.", style = Type.body)
                    OutlinedTextField(
                        code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Code") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    )
                    OutlinedTextField(
                        password, { password = it.take(32) }, Modifier.fillMaxWidth().semantics { contentType = ContentType.NewPassword }, label = { Text("New password") }, singleLine = true,
                        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { change() }),
                        trailingIcon = { TextButton({ shown = !shown }) { Text(if (shown) "Hide" else "Show") } },
                    )
                    Text("Use 8 or more characters, with at least three of: capital letters, small letters, numbers, symbols.", style = Type.small)
                    problem?.let { Problem(it) }
                    note?.let { Text(it, style = Type.small) }
                    MainButton("Change password", Modifier.fillMaxWidth(), code.isNotBlank() && goodPassword(password), busy, onClick = ::change)
                    TextButton({ send(true) }, enabled = !busy) { Text("Send a new code") }
                }
                Step.SignIn -> {
                    Text("Your password has been changed.", style = Type.heading)
                    problem?.let { Problem(it) }
                    if (password.isNotEmpty()) MainButton(if (busy) "Signing in" else "Sign in", Modifier.fillMaxWidth(), true, busy) { run { signIn() } }
                    else Text("Go back and sign in with the new one.", style = Type.body)
                }
                Step.Done -> {
                    Text("Your password has been changed.", style = Type.heading)
                    Text("Your other phones may ask you to sign in again.", style = Type.body)
                    MainButton("Done", Modifier.fillMaxWidth(), onClick = onBack)
                }
            }
        }
    }
}
