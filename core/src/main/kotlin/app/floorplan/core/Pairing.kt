package app.floorplan.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The robot's own Wi-Fi, joined by the platform. Only traffic made through here uses it, so
 * the phone's normal connection keeps working for the cloud half of pairing.
 */
interface Hotspot {
    val sockets: SocketFactory
    fun udp(): DatagramSocket
    val address: String get() = "192.168.0.1"
    val broadcast: String get() = "255.255.255.255"
    val webPort: Int get() = 8888
    val infoPort: Int get() = 31010
}

/** Joins the robot's hotspot, runs [work], then leaves it. Returns null if the user or Android refused. */
interface HotspotJoiner {
    /** Something on this phone that would stop the robot's Wi-Fi from being used, or null. */
    suspend fun obstacle(): PairResult.Why? = null
    suspend fun <T : Any> join(work: suspend (Hotspot) -> T): T?
}

/** The phone itself won't let this app use the robot's Wi-Fi, so trying again can't help. */
class HotspotBlocked(val why: PairResult.Why) : Exception()

enum class PairStep { Preparing, JoiningRobot, SendingWifi, WaitingForRobot, Adding }

sealed interface PairResult {
    data class Paired(val robot: RobotId, val name: String?) : PairResult
    data class Failed(val why: Why, val detail: String = "") : PairResult
    enum class Why { VpnBlocks, LocalNetworkDenied, NoInternet, NotSignedIn, HotspotNotJoined, RobotSilent, RobotRefused, NeverCameOnline, NotAdded }
}

internal enum class Seal { None, Cbc, Gcm }

/** Pairing over the robot's hotspot, as ECOVACS HOME 3.18.0 does it for its MQ_AP family of models. */
internal class RobotSetup(private val spot: Hotspot, private val clock: () -> Long = System::currentTimeMillis) {
    private val http = OkHttpClient.Builder().socketFactory(spot.sockets)
        .proxy(Proxy.NO_PROXY).followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()

    enum class Delivery { Acknowledged, Unconfirmed }
    private class SentWithoutReply : IOException()

    /** Keeps trying, because the hotspot is often up a few seconds before the robot listens. */
    suspend fun send(message: Map<String, String>, patience: Long = 60_000): Delivery {
        var until = clock() + patience
        var last: IOException? = null
        var unanswered = false
        while (clock() < until) {
            currentCoroutineContext().ensureActive()
            try {
                val (seal, key) = handshake()
                val body = JsonObject(mapOf("td" to JsonPrimitive("SetApConfig")) + message.mapValues { JsonPrimitive(seal(it.value, seal, key)) })
                // No reply means either the message was lost, or the robot took it and its hotspot is going away.
                // Like the official app, send it again while the hotspot lasts; after that only the cloud can tell.
                val reply = try { post("rcp.do", body) } catch (e: SentWithoutReply) {
                    if (!unanswered) until = minOf(until, clock() + RESEND_FOR)
                    unanswered = true; throw e
                }
                if (reply.text("ret") == "ok") return Delivery.Acknowledged
                // It may be refusing the second copy because it is already acting on the first.
                if (unanswered) return Delivery.Unconfirmed
                throw Refused(reply.text("errno").orEmpty())
            } catch (e: IOException) { last = e; delay(1_000) }
        }
        if (unanswered) return Delivery.Unconfirmed
        throw last ?: IOException("The robot did not answer")
    }

    class Refused(code: String) : Exception(code)

    /** Newer firmware wants the Wi-Fi details encrypted with a key it hands out; older firmware doesn't. */
    private suspend fun handshake(): Pair<Seal, String> {
        val kind = info()?.text("smartType").orEmpty()
        val seal = when (kind) { "MQ_APS", "MQ_APMS" -> Seal.Cbc; "MQ_APMG" -> Seal.Gcm; else -> return Seal.None to "" }
        val pair = withContext(Dispatchers.Default) { KeyPairGenerator.getInstance("RSA").apply { initialize(4096) }.generateKeyPair() }
        val lines = Base64.getEncoder().encodeToString(pair.public.encoded).chunked(64).joinToString("") { "$it\n" }
        val pem = "-----BEGIN PUBLIC KEY-----\n$lines-----END PUBLIC KEY-----"
        val reply = post("req.do", obj("p" to b64(pem.toByteArray()), "td" to "SetPb"))
        val sealed = reply.text("r")?.takeIf { reply.text("ret").equals("ok", true) } ?: throw IOException("No key from the robot")
        val key = unwrap(sealed, pair.private)
        if (key.length != 32) throw IOException("Unexpected key from the robot")
        return seal to key
    }

    private fun unwrap(text: String, key: PrivateKey) =
        Cipher.getInstance("RSA/ECB/PKCS1Padding").run { init(Cipher.DECRYPT_MODE, key); doFinal(Base64.getMimeDecoder().decode(text)) }.decodeToString()

    /** Null when the robot stays quiet: older firmware has no such service and takes plain messages. */
    internal suspend fun info(): JsonObject? = withContext(Dispatchers.IO) {
        spot.udp().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 500
            // The official app sends these backslashes literally.
            val ask = "{\"todo\":\"get_deebot_info\",\"seq\":123}\\r\\n".toByteArray()
            repeat(10) {
                currentCoroutineContext().ensureActive()
                try {
                    socket.send(DatagramPacket(ask, ask.size, InetAddress.getByName(spot.broadcast), spot.infoPort))
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    socket.receive(packet)
                    val reply = runCatching { json.parseToJsonElement(String(packet.data, 0, packet.length).trim()) as JsonObject }.getOrNull()
                    if (reply.text("ret") == "ok") return@withContext reply
                } catch (_: SocketTimeoutException) { } catch (_: IOException) { delay(500) }
            }
            null
        }
    }

    private suspend fun post(path: String, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("http://${spot.address}:${spot.webPort}/$path")
            // Both tested hotspots advertise conflicting keep-alive and close headers.
            // Never reuse the key exchange socket for the configuration request.
            .header("Connection", "close")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        var sent = false
        val client = http.newBuilder().eventListener(object : EventListener() {
            override fun requestBodyEnd(call: Call, byteCount: Long) { sent = true }
        }).build()
        val response = try { client.newCall(request).execute() } catch (e: IOException) {
            if (sent) throw SentWithoutReply()
            throw e
        }
        response.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            val text = try { it.body!!.string() } catch (_: IOException) { throw SentWithoutReply() }
            if (text.isBlank()) throw SentWithoutReply()
            try { json.parseToJsonElement(text) as JsonObject }
            catch (e: CancellationException) { throw e } catch (e: Exception) { throw IOException("Unreadable reply", e) }
        }
    }

    companion object {
        private const val RESEND_FOR = 15_000L

        /** Base64, encrypt, Base64 again. The inner Base64 looks redundant but the robot expects it. */
        fun seal(text: String, seal: Seal, key: String): String {
            if (seal == Seal.None) return text
            val secret = SecretKeySpec(key.toByteArray(), "AES")
            val inner = b64(text.toByteArray()).toByteArray()
            if (seal == Seal.Cbc) return b64(Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                init(Cipher.ENCRYPT_MODE, secret, IvParameterSpec(key.take(16).toByteArray())); doFinal(inner)
            })
            val iv = ByteArray(16).also(SecureRandom()::nextBytes)
            return b64(iv + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv)); doFinal(inner) })
        }

        private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    }
}
