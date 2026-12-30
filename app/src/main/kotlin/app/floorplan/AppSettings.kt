package app.floorplan

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.floorplan.core.Session

/** Top of the home screen: the way into the app's own settings, and whose robots these are once there is more than one profile. */
@Composable
fun HomeBar(onSettings: () -> Unit) {
    val now by LocalContext.current.floorplan.profiles.now.collectAsState()
    val session by now.current.service.session.collectAsState()
    Row(Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 600.dp).fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight(), Alignment.CenterStart) {
            if (now.all.size > 1) Box(Modifier.fillMaxHeight().clickable(onClickLabel = "Switch profile", onClick = onSettings), Alignment.CenterStart) {
                Text(session.email, style = Type.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton(onSettings, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_settings), "Settings", tint = Ink.text) }
    }
}

/** What belongs to the app rather than to one robot. [onReset] is absent while signed out, where the sign-in form offers it. */
@Composable
fun AppSettings(onBack: () -> Unit, onReset: (() -> Unit)?) {
    val profiles = LocalContext.current.floorplan.profiles
    val now by profiles.now.collectAsState()
    var leaving by remember { mutableStateOf<String?>(null) }
    val session by now.current.service.session.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Bar("Settings", onBack)
        Column(Modifier.page().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            Section("Profiles") {
                now.all.forEach { profile -> key(profile.id) { ProfileRow(profile, profile === now.current) { if (profile === now.current) onBack() else profiles.switchTo(profile) } } }
                ActionRow("Add a profile", onClick = profiles::add)
            }
            Section("This profile") {
                if (onReset != null) LinkRow("Reset password", onClick = onReset)
                ActionRow("Sign out") { leaving = session.email }
            }
            AppUpdateSection()
            DebuggingSection()
            Section("About") {
                Text("Floorplan ${BuildConfig.VERSION_NAME}. Not affiliated with Ecovacs. Licensed under GPL-3, using work from deebot-client and ecovacs-deebot.js.", Modifier.padding(vertical = 8.dp), style = Type.small)
            }
        }
    }
    leaving?.let { email ->
        val profile = now.current
        AlertDialog(
            { leaving = null }, title = { Text("Sign out?", style = Type.title) },
            text = { Text("$email will be removed from this phone. Other phones stay signed in.", style = Type.body) },
            dismissButton = { TextButton({ leaving = null }) { Text("Cancel") } },
            confirmButton = { TextButton({ leaving = null; profiles.signOut(profile) }) { Text("Sign out") } },
        )
    }
}

@Composable
private fun ProfileRow(profile: Profile, chosen: Boolean, onPick: () -> Unit) {
    val session by profile.service.session.collectAsState()
    val robots by profile.service.robots.collectAsState()
    val expired = session is Session.Expired
    val note = if (expired) "Sign in again" else robots.joinToString { it.name }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).selectable(chosen, role = Role.RadioButton, onClick = onPick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(session.email, style = Type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (note.isNotEmpty()) Text(note, style = Type.small.copy(color = if (expired) Ink.problem else Ink.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // Keeps its place when empty, so nothing moves on a switch.
        Box(Modifier.padding(start = 12.dp).size(24.dp)) { if (chosen) Icon(painterResource(R.drawable.ic_check), null, tint = Ink.main) }
    }
}
