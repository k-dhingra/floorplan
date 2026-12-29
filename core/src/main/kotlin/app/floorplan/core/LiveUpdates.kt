package app.floorplan.core

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence

/** The single MQTT connection for this install. */
internal class LiveUpdates private constructor(private val client: MqttAsyncClient) {
    val connected get() = client.isConnected

    fun close() {
        runCatching { client.setCallback(null) }
        runCatching { client.disconnectForcibly(0, 500) }
        runCatching { client.close(true) }
    }

    companion object {
        suspend fun open(
            at: Endpoints, who: PortalLogin, deviceId: String, devices: List<Device>,
            onMessage: (topic: String, body: ByteArray) -> Unit, onLost: () -> Unit,
        ): LiveUpdates {
            val scheme = if (at.mqttTls) "ssl" else "tcp"
            val client = MqttAsyncClient("$scheme://${at.mqttHost}:${at.mqttPort}", "${who.userId}@ecouser/$deviceId", MemoryPersistence())
            val live = LiveUpdates(client)
            client.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) = onLost()
                override fun messageArrived(topic: String, message: MqttMessage) = onMessage(topic, message.payload)
                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
            })
            val options = MqttConnectOptions().apply {
                userName = who.userId
                password = who.token.toCharArray()
                isCleanSession = true
                isAutomaticReconnect = false
                connectionTimeout = 15
                keepAliveInterval = 45
                if (at.mqttTls) { socketFactory = pinned(at.mqttHost); isHttpsHostnameVerificationEnabled = false } // Host is checked in Pin.
            }
            try {
                await { client.connect(options, null, it) }
                val topics = devices.flatMap { d ->
                    val me = "${d.did}/${d.clazz}/${d.resource}"
                    listOf("iot/atr/+/$me/j", "iot/p2p/+/+/+/+/$me/q/+/j", "iot/p2p/+/$me/+/+/+/p/+/j")
                }
                if (topics.isNotEmpty()) await { client.subscribe(topics.toTypedArray(), IntArray(topics.size), null, it) }
            } catch (e: Throwable) { live.close(); throw e }
            return live
        }

        private suspend fun await(start: (IMqttActionListener) -> Unit) = suspendCancellableCoroutine<Unit> { wait ->
            start(object : IMqttActionListener {
                override fun onSuccess(token: IMqttToken?) { if (wait.isActive) wait.resume(Unit) }
                override fun onFailure(token: IMqttToken?, e: Throwable?) { if (wait.isActive) wait.resumeWithException(e ?: IllegalStateException("MQTT failed")) }
            })
        }

        internal fun pinned(host: String): SSLSocketFactory =
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(Pin(host)), null) }.socketFactory
    }
}

/**
 * The broker uses Ecovacs' private CA and sends no chain, so normal validation cannot work.
 * Accept exactly one public key (all four regions present it) and still check the host name and dates.
 */
internal class Pin(private val host: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String?) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("No certificate")
        leaf.checkValidity()
        if (!MessageDigest.isEqual(leaf.publicKey.encoded, expected.publicKey.encoded)) throw CertificateException("Ecovacs live-update key changed")
        val names = leaf.subjectAlternativeNames.orEmpty().filter { it[0] == 2 }.map { it[1].toString().lowercase() }
        val ok = names.any { it == host || it.startsWith("*.") && host.endsWith(it.drop(1)) && '.' !in host.removeSuffix(it.drop(1)) }
        if (!ok) throw CertificateException("Certificate is not for $host")
    }
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = throw CertificateException("Not a server")
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private companion object {
        val expected: X509Certificate by lazy {
            Pin::class.java.getResourceAsStream("/ecovacs-mqtt.pem")!!.use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
        }
    }
}
