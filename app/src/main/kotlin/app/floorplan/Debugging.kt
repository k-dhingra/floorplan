package app.floorplan

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.edit
import app.floorplan.core.DebugLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Debugging mode on this phone. It stays as it was left, so a fault after a restart is recorded too. */
class Debugging(private val context: Context) {
    private val prefs = context.getSharedPreferences("debugging", Context.MODE_PRIVATE)
    /** In the app's folder on shared storage, which a computer can read over USB. Other apps can't. */
    val log = DebugLog(context.getExternalFilesDir("debug") ?: File(context.filesDir, "debug"), prefs.getBoolean(ON, false))
    private val about get() = "Floorplan ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}, ${TimeZone.getDefault().id}"

    init {
        log.note("app") { "started. $about" }
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e -> log.crash(e); next?.uncaughtException(thread, e) }
    }

    fun turn(on: Boolean) { prefs.edit { putBoolean(ON, on) }; log.turn(on, about) }

    /** The record with the state of every robot on top, ready to hand over. */
    suspend fun pack(): Intent = withContext(Dispatchers.IO) {
        val robots = context.floorplan.profiles.now.value.all.map { it.service.snapshot() }.joinToString("\n\n")
        val folder = File(context.cacheDir, "shared").apply { deleteRecursively() }
        val file = File(folder, "floorplan-debug-${SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(Date())}.txt")
        log.export(file, "$about\n\n$robots")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(null, uri) }, null)
    }

    private companion object { const val ON = "on" }
}

@Composable
fun DebuggingSection() {
    val context = LocalContext.current
    val debugging = context.floorplan.debugging
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(debugging.log.on) }
    var size by remember { mutableLongStateOf(debugging.log.size()) }
    var noting by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var packing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(on) { while (true) { size = withContext(Dispatchers.IO) { debugging.log.size() }; delay(2_000) } }
    Section("Debugging") {
        SwitchRow("Debugging mode", on, "Records what Floorplan and your robots say to each other. The record stays on this phone until you share it.") { on = it; debugging.turn(it) }
        if (on) ActionRow("Note a problem") { noting = true }
        if (size > 0) {
            ActionRow("Share the record", !packing) {
                packing = true; problem = null
                scope.launch { try { context.startActivity(debugging.pack()) } catch (e: Exception) { problem = "Couldn't share it: ${e.message}" } finally { packing = false } }
            }
            ActionRow("Delete the record") { deleting = true }
            problem?.let { Problem(it) }
            Text("${size.readable()} recorded. Only the newest 8 MB is kept. Passwords, sign-in tokens, your email, Wi-Fi details and map drawings are left out. Robot and room names are included.", Modifier.padding(vertical = 8.dp), style = Type.small)
        }
    }
    if (noting) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            { noting = false }, title = { Text("What went wrong?", style = Type.title) },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("Note") }, supportingText = { Text("Saved in the record with the time.") }) },
            dismissButton = { TextButton({ noting = false }) { Text("Cancel") } },
            confirmButton = { TextButton({ debugging.log.note("NOTE") { text.trim() }; noting = false }, enabled = text.isNotBlank()) { Text("Save") } },
        )
    }
    if (deleting) AlertDialog(
        { deleting = false }, title = { Text("Delete the record?", style = Type.title) },
        text = { Text(if (on) "Debugging stays on and starts a new one." else "It can't be brought back.", style = Type.body) },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        confirmButton = { TextButton({ deleting = false; scope.launch { withContext(Dispatchers.IO) { debugging.log.clear() }; size = debugging.log.size() } }) { Text("Delete") } },
    )
}

private fun Long.readable() = if (this < 1_000_000) "${(this + 999) / 1000} KB" else "%.1f MB".format(this / 1e6)
