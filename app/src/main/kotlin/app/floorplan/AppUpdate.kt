package app.floorplan

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A newer Floorplan published on GitHub. */
data class Release(val version: String, val notes: String, val url: String, val bytes: Long, val sha256: String)

sealed interface AppUpdate {
    data object Unknown : AppUpdate
    data object Checking : AppUpdate
    data object Newest : AppUpdate
    data class Unreachable(val why: String) : AppUpdate
    /** [problem] is what went wrong the last time it was tried. */
    data class Available(val release: Release, val problem: String? = null) : AppUpdate
    data class Downloading(val release: Release, val percent: Int) : AppUpdate
    data class Installing(val release: Release) : AppUpdate
    /** Downloaded, and Android wants a yes. [confirm] opens its question. */
    data class Asking(val release: Release, val confirm: Intent) : AppUpdate
}

/** Finds new versions of this app and has Android install them. Android itself refuses one signed with another key. */
class AppUpdater(private val context: Context, private val scope: CoroutineScope) {
    private val state = MutableStateFlow<AppUpdate>(AppUpdate.Unknown)
    val now: StateFlow<AppUpdate> = state
    private var checkedAt = 0L

    /** On opening the app, twice a day at most. */
    fun checkNowAndThen() { if (System.currentTimeMillis() - checkedAt > 12 * 3_600_000L) check() }

    fun check() {
        when (state.value) { is AppUpdate.Checking, is AppUpdate.Downloading, is AppUpdate.Installing, is AppUpdate.Asking -> return; else -> state.value = AppUpdate.Checking }
        scope.launch(Dispatchers.IO) {
            state.value = try {
                val found = latest()
                checkedAt = System.currentTimeMillis()
                if (found != null && newer(found.version, BuildConfig.VERSION_NAME)) AppUpdate.Available(found) else AppUpdate.Newest
            } catch (e: Exception) { AppUpdate.Unreachable(e.message ?: "no answer") }
        }
    }

    private fun open(address: String): HttpURLConnection {
        if (!BuildConfig.FAKE_CLOUD && !address.startsWith("https://")) throw IOException("Not secure")
        return (URL(address).openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 30_000; setRequestProperty("User-Agent", "Floorplan/${BuildConfig.VERSION_NAME}") }
    }

    /** Null when nothing has been published. */
    private fun latest(): Release? {
        val base = if (BuildConfig.FAKE_CLOUD) "http://${BuildConfig.FAKE_HOST}:8007/github" else "https://api.github.com/repos/k-dhingra/floorplan"
        val c = open("$base/releases/latest")
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}")
            val json = JSONObject(c.inputStream.bufferedReader().readText())
            val assets = json.getJSONArray("assets")
            val apk = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
            return Release(json.getString("tag_name").removePrefix("v"), json.optString("body").trim(), apk.getString("browser_download_url"), apk.getLong("size"), apk.optString("digest").removePrefix("sha256:"))
        } finally { c.disconnect() }
    }

    /** Carries on with the app in the background: [UpdateService] keeps it alive and shows how far it is. */
    fun install(release: Release) {
        if (state.value !is AppUpdate.Available) return
        state.value = AppUpdate.Downloading(release, 0)
        // Without the service it still downloads for as long as Android leaves the app running.
        runCatching { ContextCompat.startForegroundService(context, Intent(context, UpdateService::class.java)) }
        scope.launch(Dispatchers.IO) {
            val file = File(context.cacheDir, "update.apk")
            try {
                download(release, file)
                state.value = AppUpdate.Installing(release)
                hand(file)
            } catch (e: Refused) { failed(e.message) } catch (_: IOException) { failed("the connection dropped") } catch (e: Exception) { failed(e.message ?: "something went wrong") } finally { file.delete() }
        }
    }

    /** Trying again can't help. */
    private class Refused(why: String) : Exception(why)

    /** Picks up where it left off when the connection drops, for instance on leaving the Wi-Fi. */
    private suspend fun download(release: Release, to: File) {
        to.delete()
        var tries = 0
        while (to.length() < release.bytes) {
            val before = to.length()
            try { fetch(release, to) } catch (e: IOException) {
                if (to.length() > before) tries = 0
                if (++tries > 8) throw e
                delay(minOf(tries * 3_000L, 20_000L))
            }
        }
        val sum = MessageDigest.getInstance("SHA-256")
        to.inputStream().use { from -> val part = ByteArray(64 * 1024); while (true) { val n = from.read(part); if (n < 0) break; sum.update(part, 0, n) } }
        if (to.length() != release.bytes || release.sha256.isNotEmpty() && !sum.digest().joinToString("") { "%02x".format(it) }.equals(release.sha256, true)) throw Refused("the file doesn't match what was published")
    }

    private fun fetch(release: Release, to: File) {
        val have = to.length()
        val c = open(release.url)
        try {
            c.setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
            val code = c.responseCode
            if (code >= 500) throw IOException("GitHub answered $code")
            if (code != 200 && code != 206) throw Refused("GitHub answered $code")
            val resumed = code == 206
            var done = if (resumed) have else 0L
            c.inputStream.use { from -> FileOutputStream(to, resumed).use { out ->
                val part = ByteArray(64 * 1024)
                while (true) {
                    val n = from.read(part); if (n < 0) break
                    out.write(part, 0, n); done += n
                    if (done > release.bytes) throw Refused("the file is the wrong size")
                    state.value = AppUpdate.Downloading(release, (done * 100 / release.bytes).toInt())
                }
            } }
            if (done < release.bytes) throw IOException("cut short")
        } finally { c.disconnect() }
    }

    private fun hand(file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName); setSize(file.length())
            // Android may still ask, and does the first time.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("app", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; session.fsync(out) }
                // Android fills in the result, so this one has to be changeable. It names our own receiver.
                val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                session.commit(PendingIntent.getBroadcast(context, id, Intent(context, AppUpdateReceiver::class.java).setAction(RESULT), mutable or PendingIntent.FLAG_UPDATE_CURRENT).intentSender)
            }
        } catch (e: Exception) { runCatching { installer.abandonSession(id) }; throw e }
    }

    fun failed(why: String?) {
        val release = when (val s = state.value) { is AppUpdate.Downloading -> s.release; is AppUpdate.Installing -> s.release; is AppUpdate.Asking -> s.release; else -> return }
        state.value = AppUpdate.Available(release, why)
        if (why != null && !onScreen()) notify(context, "Floorplan wasn't updated", "Tap to try again", PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    }

    /** Android only lets an app that is on screen open its question, so otherwise a notification does. */
    fun ask(confirm: Intent) {
        val release = (state.value as? AppUpdate.Installing)?.release ?: return
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        state.value = AppUpdate.Asking(release, confirm)
        if (onScreen()) runCatching { context.startActivity(confirm) }
        else notify(context, "Floorplan ${release.version} is ready to install", "Tap to install it", PendingIntent.getActivity(context, 1, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun onScreen() = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    companion object {
        const val RESULT = "app.floorplan.INSTALL_RESULT"
        fun notify(context: Context, title: String, text: String, open: PendingIntent) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT))
            manager.notify(2, NotificationCompat.Builder(context, "updates").setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle(title).setContentText(text).setContentIntent(open).setAutoCancel(true).build())
        }
        fun newer(a: String, b: String): Boolean {
            fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val x = parts(a); val y = parts(b)
            for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
            return false
        }
    }
}

/** Hears from Android how an install went, and that this app has been replaced. */
class AppUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) return updated(context)
        if (intent.action != AppUpdater.RESULT) return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) context.floorplan.updater.ask(confirm) else context.floorplan.updater.failed("Android couldn't ask for your permission")
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_FAILURE_ABORTED -> context.floorplan.updater.failed(null)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> context.floorplan.updater.failed("this phone can't install it over the version it has")
            PackageInstaller.STATUS_FAILURE_STORAGE -> context.floorplan.updater.failed("there isn't enough space on this phone")
            else -> context.floorplan.updater.failed("Android refused it (code $status)")
        }
    }

    /** Android closes the app to replace it, so this is the way back in. */
    private fun updated(context: Context) {
        AppUpdater.notify(context, "Floorplan ${BuildConfig.VERSION_NAME} is installed", "Tap to open it", PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
    }
}

/** Lets an update download with the app in the background or swiped away. Runs only while there is one. */
class UpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var following = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("downloads", "App update progress", NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, ONGOING, shown(floorplan.updater.now.value), type)
        if (!following) {
            following = true
            var last = -1
            scope.launch { floorplan.updater.now.collect { now ->
                when (now) {
                    is AppUpdate.Downloading -> if (now.percent != last) { last = now.percent; manager.notify(ONGOING, shown(now)) }
                    is AppUpdate.Installing -> manager.notify(ONGOING, shown(now))
                    else -> { ServiceCompat.stopForeground(this@UpdateService, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }
                }
            } }
        }
        return START_NOT_STICKY
    }

    private fun shown(now: AppUpdate): Notification = NotificationCompat.Builder(this, "downloads").setSmallIcon(R.drawable.ic_launcher_foreground).setOngoing(true).setOnlyAlertOnce(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).run {
            if (now is AppUpdate.Downloading) setContentTitle("Downloading Floorplan ${now.release.version}").setContentText("${now.percent}%").setProgress(100, now.percent, false)
            else setContentTitle("Installing Floorplan").setProgress(0, 0, true)
        }.build()

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    private companion object { const val ONGOING = 3 }
}

/** On the home screen, only while there is something to install. */
@Composable
fun UpdateNotice(onOpen: () -> Unit) {
    val update by LocalContext.current.floorplan.updater.now.collectAsState()
    val release = when (val u = update) { is AppUpdate.Available -> u.release; is AppUpdate.Downloading -> u.release; is AppUpdate.Installing -> u.release; is AppUpdate.Asking -> u.release; else -> return }
    Row(Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 600.dp).fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(when (update) { is AppUpdate.Available -> "Floorplan ${release.version} is available"; is AppUpdate.Asking -> "Floorplan ${release.version} is ready to install"; else -> "Updating Floorplan" }, Modifier.weight(1f), style = Type.body)
        TextButton(onOpen) { Text("See update") }
    }
}

/** In the app's settings: the version, whether there is a newer one, and installing it. */
@Composable
fun AppUpdateSection() {
    val context = LocalContext.current
    val updater = context.floorplan.updater
    val update by updater.now.collectAsState()
    val robots by context.floorplan.profiles.robots.collectAsState(emptyList())
    var explaining by remember { mutableStateOf(false) }
    val release = (update as? AppUpdate.Available)?.release
    val alerts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun start(release: Release) {
        updater.install(release)
        // Only for showing progress; it downloads either way.
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) alerts.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (release != null && context.packageManager.canRequestPackageInstalls()) start(release) }
    Section("App update") { Column(Modifier.padding(vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(10.dp)) {
        when (val u = update) {
            AppUpdate.Unknown -> {}
            AppUpdate.Checking -> Text("Checking for a new version", style = Type.body)
            AppUpdate.Newest -> Text("You have the newest version.", style = Type.body)
            is AppUpdate.Unreachable -> Text("Couldn't check for a new version.", style = Type.body)
            is AppUpdate.Downloading -> { Text("Downloading ${u.release.version}", style = Type.heading); Meter(u.percent, Modifier.fillMaxWidth(), low = -1); Text("You can leave the app. It installs by itself when it's done, or asks you first if Android wants that.", style = Type.small) }
            is AppUpdate.Asking -> { Text("Version ${u.release.version} is downloaded", style = Type.heading); MainButton("Install", Modifier.fillMaxWidth()) { runCatching { context.startActivity(u.confirm) } } }
            is AppUpdate.Installing -> { Text("Installing ${u.release.version}", style = Type.heading); Text("Floorplan closes when it's done. Open it again to carry on.", style = Type.small) }
            is AppUpdate.Available -> {
                Text("Version ${u.release.version} is available", style = Type.heading)
                if (u.release.notes.isNotEmpty()) Text(u.release.notes, style = Type.body)
                u.problem?.let { Problem("It wasn't installed: $it.") }
                if (robots.any { it.isOut }) Text("A robot is out. Its finished alert won't arrive if you update now.", style = Type.small)
                MainButton("Update Floorplan", Modifier.fillMaxWidth()) { if (context.packageManager.canRequestPackageInstalls()) start(u.release) else explaining = true }
            }
        }
        if (update == AppUpdate.Unknown || update == AppUpdate.Newest || update is AppUpdate.Unreachable) QuietButton("Check for updates", onClick = updater::check)
    } }
    if (explaining) AlertDialog(
        { explaining = false }, title = { Text("Let Floorplan update itself", style = Type.title) },
        text = { Text("Android asks for this once. On the next screen, turn on \"Allow from this source\", then go back.", style = Type.body) },
        dismissButton = { TextButton({ explaining = false }) { Text("Cancel") } },
        confirmButton = { TextButton({ explaining = false; allow.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())) }) { Text("Continue") } },
    )
}
