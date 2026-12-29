package app.floorplan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.floorplan.core.Activity
import app.floorplan.core.Robot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Runs only while a robot is out, so "finished" and "stuck" alerts arrive with the app closed. */
class CleaningWatch : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching: Job? = null
    private val out = mutableSetOf<String>()
    private val reported = mutableMapOf<String, Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels()
        ServiceCompat.startForeground(this, ONGOING, ongoing("Watching the clean"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (watching == null) watching = scope.launch { floorplan.profiles.robots.collect(::update) }
        return START_NOT_STICKY
    }

    private fun update(robots: List<Robot>) {
        val manager = getSystemService(NotificationManager::class.java)
        out.retainAll(robots.map { it.id.did }.toSet()) // Signing out mid-clean must not leave this waiting for good.
        robots.forEach { robot ->
            val key = robot.id.did
            val fault = robot.state.fault
            if (fault != null && reported[key] != fault.code) {
                reported[key] = fault.code
                manager.notify(key.hashCode(), alert(key, "${robot.name} needs help", fault.message))
            }
            if (fault == null) reported -= key
            if (robot.isOut) out += key
            else if (robot.state.activity in listOf(Activity.Charging, Activity.Docked) && out.remove(key)) {
                val job = robot.state.job
                val detail = listOfNotNull(job?.areaM2?.let { "$it m\u00B2" }, job?.seconds?.let(::duration)).joinToString(" in ")
                manager.notify(key.hashCode(), alert(key, "${robot.name} is back on the dock", detail))
            }
        }
        val active = robots.filter { it.isOut }
        if (active.isEmpty() && out.isEmpty()) { stopSelf(); return }
        manager.notify(ONGOING, ongoing(active.joinToString { "${it.name}: ${it.doing().lowercase()}" }.ifEmpty { "Waiting for the robot" }))
    }

    private fun open(robot: String? = null) = PendingIntent.getActivity(this, robot.hashCode(), Intent(this, MainActivity::class.java).putExtra(MainActivity.ROBOT, robot), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun ongoing(text: String): Notification = NotificationCompat.Builder(this, "progress")
        .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle(text).setContentIntent(open())
        .setOngoing(true).setOnlyAlertOnce(true).build()

    private fun alert(robot: String, title: String, text: String): Notification = NotificationCompat.Builder(this, "alerts")
        .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle(title).setContentText(text)
        .setContentIntent(open(robot)).setAutoCancel(true).build()

    private fun channels() = getSystemService(NotificationManager::class.java).createNotificationChannels(
        listOf(
            NotificationChannel("progress", "Cleaning in progress", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel("alerts", "Finished and problems", NotificationManager.IMPORTANCE_DEFAULT),
        ),
    )

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val ONGOING = 1
        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, CleaningWatch::class.java))
    }
}
