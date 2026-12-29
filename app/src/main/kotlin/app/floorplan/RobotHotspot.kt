package app.floorplan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import androidx.annotation.RequiresApi
import app.floorplan.core.Hotspot
import app.floorplan.core.HotspotBlocked
import app.floorplan.core.HotspotJoiner
import app.floorplan.core.PairResult
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun hotspotJoiner(context: Context): HotspotJoiner? =
    if (Build.VERSION.SDK_INT >= 29) AndroidHotspot(context.applicationContext) else null

/** From Android 17 an app must ask before it can reach anything on a local network, the robot's hotspot included. */
fun needsLocalNetworkPermission(context: Context) =
    Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

/** Android shows its own list of nearby ECOVACS networks and the user picks the robot. */
@RequiresApi(29)
private class AndroidHotspot(private val context: Context) : HotspotJoiner {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    override suspend fun obstacle(): PairResult.Why? = withContext(Dispatchers.IO) {
        when {
            needsLocalNetworkPermission(context) -> PairResult.Why.LocalNetworkDenied
            vpnBlocks() -> PairResult.Why.VpnBlocks
            else -> null
        }
    }

    /**
     * Unless a VPN allows apps around it (Tailscale doesn't), Android refuses to tie a socket to any other network.
     * Trying it on the networks already up finds that out before the robot is in setup mode.
     */
    private fun vpnBlocks(): Boolean {
        fun isVpn(n: Network) = manager.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (manager.activeNetwork?.let(::isVpn) != true) return false
        @Suppress("DEPRECATION") val others = manager.allNetworks.filterNot(::isVpn)
        return others.isNotEmpty() && others.all { n -> try { DatagramSocket().use(n::bindSocket); false } catch (_: IOException) { true } }
    }

    override suspend fun <T : Any> join(work: suspend (Hotspot) -> T): T? {
        val joined = CompletableDeferred<Boolean>()
        // The hotspot can drop and come back, each time as a new Network. Sockets always go to the latest one.
        val spot = object : Hotspot {
            @Volatile var network: Network? = null
            private fun current() = network ?: throw IOException("The robot's Wi-Fi dropped")
            override fun udp(): DatagramSocket {
                val network = current(); val socket = DatagramSocket()
                try { network.bindSocket(socket) } catch (e: IOException) { socket.close(); throw e }
                return socket
            }
            override val sockets = object : SocketFactory() {
                override fun createSocket(): Socket = current().socketFactory.createSocket()
                override fun createSocket(host: String, port: Int): Socket = current().socketFactory.createSocket(host, port)
                override fun createSocket(host: String, port: Int, from: InetAddress, fromPort: Int): Socket = current().socketFactory.createSocket(host, port, from, fromPort)
                override fun createSocket(host: InetAddress, port: Int): Socket = current().socketFactory.createSocket(host, port)
                override fun createSocket(host: InetAddress, port: Int, from: InetAddress, fromPort: Int): Socket = current().socketFactory.createSocket(host, port, from, fromPort)
            }
            // Emulators join their own Wi-Fi the same way; the fake robot's discovery is on the host machine.
            override val broadcast = if (BuildConfig.FAKE_CLOUD) "10.0.2.2" else super.broadcast
            override val infoPort = if (BuildConfig.FAKE_CLOUD) 8011 else super.infoPort
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { spot.network = network; joined.complete(true) }
            override fun onLost(network: Network) { if (spot.network == network) spot.network = null }
            override fun onUnavailable() { joined.complete(false) }
        }
        val name = PatternMatcher(if (BuildConfig.FAKE_CLOUD) "AndroidWifi" else "ECOVACS_", PatternMatcher.PATTERN_PREFIX)
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsidPattern(name).build())
            .build()
        try {
            manager.requestNetwork(request, callback, 120_000)
            if (!joined.await()) return null
            // A VPN can come on while the user is choosing the network.
            obstacle()?.let { throw HotspotBlocked(it) }
            return try { work(spot) } catch (e: IOException) { throw obstacle()?.let(::HotspotBlocked) ?: e }
        } finally {
            // Letting go returns the phone to home Wi-Fi without the user doing anything.
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
    }
}
