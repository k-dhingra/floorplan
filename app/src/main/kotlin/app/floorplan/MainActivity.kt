package app.floorplan

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.floorplan.core.RobotService
import app.floorplan.core.Session

class MainActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Follows the phone. Android restarts the screen when that changes.
        Ink.dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val none = android.graphics.Color.TRANSPARENT
        val bars = if (Ink.dark) androidx.activity.SystemBarStyle.dark(none) else androidx.activity.SystemBarStyle.light(none, none)
        enableEdgeToEdge(bars, bars)
        setContent { FloorplanTheme { Box(Modifier.fillMaxSize().background(Ink.paper).safeDrawingPadding()) { Root() } } }
        if (state == null) showOwner(intent)
    }

    override fun onStop() { super.onStop(); floorplan.debugging.log.note("app") { "left the screen" } }
    override fun onStart() { super.onStart(); floorplan.debugging.log.note("app") { "on screen" }; floorplan.profiles.onForeground(); floorplan.updater.checkNowAndThen() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); showOwner(intent) }
    private fun showOwner(intent: Intent) { intent.getStringExtra(ROBOT)?.let(floorplan.profiles::showOwner) }

    companion object { const val ROBOT = "robot" }
}

private enum class Page { Home, Robot, Settings, History, App, Password, Add }

@Composable
private fun ComponentActivity.Root() {
    val profiles = floorplan.profiles
    val now by profiles.now.collectAsState()
    val everyRobot by profiles.robots.collectAsState(emptyList())
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val out = everyRobot.any { it.isOut }
    LaunchedEffect(out) {
        if (!out) return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        // Starting from the background is refused by Android; the next open starts it.
        runCatching { CleaningWatch.start(this@Root) }
    }
    val profile = now.current
    // Nothing on screen carries over from one profile to the next.
    key(profile.id) {
        val session by profile.service.session.collectAsState()
        when (val s = session) {
            Session.Restoring -> Waiting("Opening your robots")
            Session.SignedOut -> SignIn(profile.service, null, if (now.adding) profiles::cancelAdding else null)
            is Session.Expired -> Expired(profile.service, s)
            is Session.NeedsCode -> EnterCode(profile.service, s.email, if (now.adding) profiles::cancelAdding else null) { profiles.startOver(profile) }
            is Session.SignedIn -> SignedIn(profile.service, s)
        }
    }
}

/** The other profiles stay within reach while this one waits for its password. */
@Composable
private fun Expired(service: RobotService, session: Session.Expired) {
    var settings by rememberSaveable { mutableStateOf(false) }
    BackHandler(settings) { settings = false }
    if (settings) AppSettings({ settings = false }, null)
    else SignIn(service, session, onSettings = { settings = true })
}

@Composable
fun Waiting(text: String) = Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
    Text(text, Modifier.padding(top = 14.dp), style = Type.small)
}

@Composable
private fun SignedIn(service: RobotService, session: Session.SignedIn) {
    val robots by service.robots.collectAsState()
    val link by service.link.collectAsState()
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var reconnecting by rememberSaveable { mutableStateOf(false) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val homeScroll = rememberScrollState()
    val robot = robots.firstOrNull { it.id.did == chosen } ?: robots.firstOrNull()

    // Never leave a page open for a robot that has gone: its controls would act on a different one.
    LaunchedEffect(robots) { if (page in listOf(Page.Robot, Page.Settings, Page.History) && robots.isNotEmpty() && chosen != null && robots.none { it.id.did == chosen }) page = Page.Home }

    fun add(again: Boolean) { reconnecting = again; page = Page.Add }
    BackHandler(page != Page.Home && page != Page.Add) { page = when (page) { Page.History -> Page.Settings; Page.Settings -> Page.Robot; Page.Password -> Page.App; else -> Page.Home } }
    if (page == Page.Add) {
        AddRobotScreen(if (reconnecting && robot != null) "Reconnect ${robot.name}" else "Add a robot", { page = Page.Home }) { chosen = it.did; page = Page.Home }
        return
    }
    // Going in feels like stepping into the robot's room.
    AnimatedContent(page, transitionSpec = {
        if (targetState == Page.Robot && initialState == Page.Home) (fadeIn(tween(260)) + scaleIn(tween(320), .86f)) togetherWith fadeOut(tween(160))
        else fadeIn(tween(200)) togetherWith fadeOut(tween(140))
    }, label = "page") { at -> when {
        // Accounts in China are reset by text message, which this app can't do.
        at == Page.App -> AppSettings({ page = Page.Home }, if (session.country == "CN") null else ({ page = Page.Password }))
        at == Page.Password -> ResetPassword(service, session.email, session.country, known = true) { page = Page.App }
        robot == null -> Column { HomeBar { page = Page.App }; NoRobots(service, link) { add(false) } }
        at == Page.Home -> Column { HomeBar { page = Page.App }; UpdateNotice { page = Page.App }; HomeScreen(robots, link, homeScroll, { chosen = it.did; page = Page.Robot }, { chosen = it.did; add(true) }, { add(false) }) }
        at == Page.Robot -> RobotScreen(robot, link, { page = Page.Home }) { page = Page.Settings }
        at == Page.Settings -> SettingsScreen(robot, { page = Page.Robot }, { page = Page.History }) { add(true) }
        at == Page.History -> HistoryScreen(robot) { page = Page.Settings }
    } }
}
