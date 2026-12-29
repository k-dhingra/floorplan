package app.floorplan.fakevpn

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.OsConstants

/** Needs `appops set app.floorplan.fakevpn ACTIVATE_VPN allow` first. Extras: stop=true, exclude=<package>. */
class Start : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        VpnService.prepare(this)
        startService(Intent(this, Tunnel::class.java).putExtras(intent))
        finish()
    }
}

class Tunnel : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        tun?.close(); tun = null
        if (intent?.getBooleanExtra("stop", false) == true) { stopSelf(); return START_NOT_STICKY }
        // The same settings as Tailscale's IPNService: its own range only, and no allowBypass().
        tun = Builder().setSession("fake").addAddress("100.100.1.1", 32).addRoute("100.64.0.0", 10)
            .allowFamily(OsConstants.AF_INET).allowFamily(OsConstants.AF_INET6)
            .apply { intent?.getStringExtra("exclude")?.let(::addDisallowedApplication) }.establish()
        return START_STICKY
    }
    override fun onDestroy() { tun?.close(); super.onDestroy() }
}
