package app.floorplan.core

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal val json = Json { ignoreUnknownKeys = true }

/** Ecovacs answered and said no. Never thrown for network trouble. */
internal class LoginRefused(val code: String, message: String) : Exception(message)
internal class NeedsDeviceCode : Exception()
internal class AlreadyAdded : Exception()
internal class UnknownEmail : Exception()
/** 1010x carries how many tries are left before Ecovacs locks the account, so these must never be retried automatically. */
internal fun wrongPassword(code: String) = code == "PASSWORD_ERROR" || code == "1005" || code.startsWith("1010")

/** The official app's rule: 8 to 32 characters with three of capital, small letter, number and symbol. */
fun goodPassword(text: String) = text.length in 8..32 &&
    listOf<(Char) -> Boolean>({ it in 'A'..'Z' }, { it in 'a'..'z' }, { it in '0'..'9' }, { it in "@$!%*#?&()_-`.+,/\"" }).count(text::any) >= 3

internal data class Device(val did: String, val clazz: String, val resource: String, val name: String, val model: String, val photo: String? = null,
    /** The serial number printed on the robot. */
    val serial: String = "",
    /** Where numbered commands go, and what Ecovacs says about the robot being online. */
    val host: String? = null, val online: Boolean? = null, val layout: String = "",
)

// Public identifiers of the ECOVACS HOME Android app, as shipped in deebot-client.
private const val CLIENT_KEY = "1520391301804"
private const val CLIENT_SECRET = "6c319b2a5cd3e66e39159c2e28f2fce9"
private const val AUTH_KEY = "1520391491841"
private const val AUTH_SECRET = "77ef58ce3afbe337da74aa8c5ab963a9"

private const val RESET = "EMAIL_RETRIEVE_PASSWORD"
private const val APP_ID = "ecovacs"
private const val APP_SECRET = "2ea31cf06e6711eaa0aff7b9558a534e"

internal fun md5(text: String) = MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun sign(params: Map<String, String>, extra: Map<String, String>, key: String, secret: String): Map<String, String> {
    val all = (extra + params).toSortedMap()
    return params + mapOf("authSign" to md5(key + all.entries.joinToString("") { "${it.key}=${it.value}" } + secret), "authAppkey" to key)
}

/** HTTPS calls: account login, device list, robot commands and history. */
internal class Cloud(private val at: Endpoints, private val deviceId: String, country: String, private val clock: () -> Long, private val http: OkHttpClient, private val log: DebugLog? = null) {
    private val country = ecovacsCountry(country)
    private val china = this.country == "CN"
    private val meta = mapOf(
        "lang" to "EN", "appCode" to "global_e", "appVersion" to "3.14.0", "channel" to "google_play",
        "deviceType" to "1", "country" to this.country.lowercase(), "deviceId" to deviceId,
    )
    private var publicKey: String? = null

    /** Set when Ecovacs wants an emailed code before trusting this phone. */
    private var riskTicket: String? = null
    private var verifyId: String? = null

    /** Email and password both go RSA-encrypted. The older MD5 form is refused as a wrong password for some accounts. */
    suspend fun login(email: String, password: String): Pair<String, String> {
        riskTicket = null; verifyId = null; publicKey = null
        val secret = mapOf("encryptAccount" to encrypt(email), "encryptPwd" to encrypt(password))
        if (china) return account(private("user/loginCheckMobile", secret))
        val reply = try { private("user/login2", secret, "v2") } catch (e: LoginRefused) {
            if (wrongPassword(e.code)) throw e
            // Not a verdict on the password, so try the form ECOVACS HOME 3.18.0 itself uses.
            return account(private("user/login", secret))
        }
        // Verdicts arrive inside a "successful" reply.
        when (val verdict = reply.text("loginResult")) {
            "HIGH_RISK" -> { riskTicket = reply.text("riskTicket") ?: throw LoginRefused(verdict, "No verification ticket"); throw NeedsDeviceCode() }
            "PASSWORD_ERROR" -> throw LoginRefused(verdict, "Incorrect email or password")
        }
        if (reply.text("uid") == null) throw LoginRefused(reply.text("loginResult").orEmpty(), "Unexpected sign-in reply")
        return account(reply)
    }

    suspend fun sendCode(email: String) {
        val kind = if (riskTicket != null) "EMAIL_LOGIN_RISK_CHECK" else "EMAIL_VERIFY_DEVICE"
        val reply = private("user/sendEmailVerifyCode", mapOf("encryptEmail" to encrypt(email), "verifyType" to kind, "supportChar" to "N", "isForce" to "N"))
        if (riskTicket != null) verifyId = reply.text("verifyId") ?: throw LoginRefused("", "Ecovacs didn't start the email check")
    }

    suspend fun verify(email: String, code: String): Pair<String, String> {
        val ticket = riskTicket
            ?: return account(private("user/verifyDevice", mapOf("encryptAccount" to encrypt(email), "backUpEmail" to "", "verifyCode" to code.trim(), "model" to "Pixel 7", "system" to "Android 14")))
        return account(private("user/loginByRiskVerify", mapOf("riskTicket" to ticket, "encryptEmail" to encrypt(email), "verifyId" to verifyId.orEmpty(), "verifyCode" to code.trim()), "v2"))
    }

    // Forgotten passwords, in the order ECOVACS HOME 3.18.0 does it: email a code, swap it for a ticket, spend the ticket.
    suspend fun sendResetCode(email: String) {
        val question = mapOf("encryptEmail" to encrypt(email), "verifyType" to RESET, "supportChar" to "N", "isForce" to "N")
        // Here 1013 means there is no such account, not that this phone needs a code.
        try { private("user/sendEmailVerifyCode", question) } catch (_: NeedsDeviceCode) { throw UnknownEmail() }
    }

    suspend fun resetTicket(email: String, code: String): String =
        private("user/checkEmailVerifyByScene", mapOf("encryptEmail" to encrypt(email), "verifyCode" to code, "scene" to RESET)).text("serialNo")
            ?: throw LoginRefused("", "No reset ticket")

    suspend fun setPassword(ticket: String, password: String) {
        private("user/resetPassword", mapOf("serialNo" to ticket, "encryptPwd" to encrypt(password)))
    }

    /** Mints a portal token (about 7 days) from the account token, so renewal never needs the password. */
    suspend fun portal(uid: String, accessToken: String): PortalLogin {
        val params = mapOf("uid" to uid, "accessToken" to accessToken, "bizType" to "ECOVACS_IOT", "deviceId" to deviceId, "authTimespan" to clock().toString())
        val code = auth(at.authCode + "/v1/global/auth/getAuthCode", sign(params, mapOf("openId" to "global"), AUTH_KEY, AUTH_SECRET)).text("authCode")
            ?: throw IOException("No auth code")
        val body = obj(
            "edition" to "ECOGLOBLE", "userId" to uid, "token" to code, "realm" to "ecouser.net", "resource" to deviceId,
            "org" to if (china) "ECOCN" else "ECOWW", "last" to "", "country" to if (china) "Chinese" else country, "todo" to "loginByItToken",
        )
        repeat(3) {
            val r = post("users/user.do", body)
            if (r.text("result") == "ok") {
                val valid = r.text("last")?.toLongOrNull() ?: 604_800_000L
                // Can be a shorter id than the account uid; everything after login uses this one.
                return PortalLogin(r.text("userId") ?: uid, r.text("token") ?: throw IOException("No token"), clock() + valid * 9 / 10)
            }
            if (r.text("error") != "set token error.") throw IOException("Token login failed: ${r.text("errno")}")
        }
        throw IOException("Token login failed")
    }

    suspend fun devices(who: PortalLogin): List<Device> {
        val found = LinkedHashMap<String, Device>()
        val replies = coroutineScope {
            listOf("users/user.do" to "GetDeviceList", "appsvr/app.do" to "GetGlobalDeviceList").map { (path, todo) -> async { post(path, obj("userid" to who.userId, "todo" to todo), who) } }.awaitAll()
        }
        for (r in replies) {
            val list = r["devices"] as? JsonArray ?: throw PortalRefused(r.text("errno") ?: r.text("ret") ?: "no devices")
            list.filterIsInstance<JsonObject>().filter { it.text("company") == "eco-ng" }.forEach {
                val did = it.text("did") ?: return@forEach
                val model = it.text("deviceName") ?: it.text("name") ?: "Ecovacs robot"
                found[did] = Device(did, it.text("class").orEmpty(), it.text("resource").orEmpty(), it.text("nick")?.ifBlank { null } ?: model, model, it.text("icon")?.trim()?.takeIf { url -> url.startsWith("https://") },
                    serial = it.text("name").orEmpty(), host = it["service"].text("mqs"), online = it.on("status"), layout = it.text("UILogicId").orEmpty())
            }
        }
        return found.values.toList()
    }

    suspend fun command(who: PortalLogin, to: Device, name: String, args: JsonElement?): JsonObject = post(
        "iot/devmanager.do",
        obj("cmdName" to name, "payload" to payload(args), "payloadType" to "j", "td" to "q", "toId" to to.did, "toRes" to to.resource, "toType" to to.clazz),
        who, mapOf("mid" to to.clazz, "did" to to.did, "td" to "q", "u" to who.userId, "cv" to "1.67.3", "t" to "a", "av" to "1.3.1"),
        about = asked(to, name, args),
    )

    /** Numbered commands, used by the NEO 2.0 family. An empty reply is a bare acknowledgement. */
    suspend fun numbered(who: PortalLogin, to: Device, topic: String, data: JsonObject): JsonObject {
        // The login token goes with this request, so only ever to Ecovacs.
        val host = to.host?.takeIf { Regex("[a-z0-9.-]+\\.ecouser\\.net").matches(it) } ?: "api-ngiot.dc-${at.portal.substringAfter("portal-").substringBefore('.')}.ww.ecouser.net"
        val id = List(16) { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
        val url = "${at.numbered ?: "https://$host"}/api/iot/endpoint/control".toHttpUrl().newBuilder().apply {
            mapOf("si" to id, "ct" to "q", "eid" to to.did, "et" to to.clazz, "er" to to.resource, "apn" to topic, "fmt" to "j").forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val body = obj("header" to obj("channel" to "Android", "m" to "request", "pri" to 1, "reqid" to id.take(6), "ts" to clock().toString(), "tzc" to "UTC", "tzm" to 0, "ver" to "0.0.50"), "body" to obj("data" to data))
        return call(
            Request.Builder().url(url).header("Authorization", "Bearer ${who.token}").header("X-Eco-Request-Id", id)
                .post(body.toString().toRequestBody("application/octet-stream".toMediaType())).build(), emptyAllowed = true, about = asked(to, topic, data),
        )
    }

    // Voices and firmware, as ECOVACS HOME 3.18.0 asks for them.
    suspend fun voiceLanguages(who: PortalLogin, of: Device): JsonArray = catalogue(who, "v2/voice/getLanuages", obj("mid" to of.clazz)) // Ecovacs' own spelling.
    suspend fun voices(who: PortalLogin, of: Device, language: String): JsonArray = catalogue(who, "voice/get", obj("voiceLang" to language, "mid" to of.clazz))
    private suspend fun catalogue(who: PortalLogin, path: String, question: JsonObject): JsonArray {
        val r = post("pim/$path", question, who, headers = mapOf("token" to who.token, "appid" to "ecovacs"))
        if (r.num("code") != 0) throw PortalRefused(r.text("error") ?: r.text("msg") ?: "code ${r.text("code")}")
        return r["voices"] as? JsonArray ?: JsonArray(emptyList())
    }

    suspend fun firmware(who: PortalLogin, of: Device, version: String): JsonObject = post("appsvr/ota/firmware", obj(
        "mid" to of.clazz, "sn" to of.serial, "did" to of.did, "ver" to version, "module" to "fw0", "appver" to "3.18.0", "appplat" to "android", "lang" to "EN", "ts" to clock().toString(),
    ), who)

    /** Tells Ecovacs to expect a robot carrying this code. */
    suspend fun expectRobot(who: PortalLogin, code: String) {
        val r = post("iot/devmanager.do", obj("td" to "PreWifiConfig", "sck" to code), who)
        if (r.text("ret") != "ok") throw PortalRefused(r.text("errno") ?: "refused")
    }

    /** The robot's did and name once it has come online with [code], or null while it hasn't. */
    suspend fun arrived(who: PortalLogin, code: String): JsonObject? =
        post("iot/devmanager.do", obj("td" to "PollSCResult", "sck" to code), who).takeIf { it.text("ret") == "ok" }

    suspend fun add(who: PortalLogin, did: String, clazz: String, name: String?) =
        user(who, obj("todo" to "AddOneDevice", "userid" to who.userId, "did" to did, "class" to clazz, "nick" to name.orEmpty(), "force" to true))

    suspend fun rename(who: PortalLogin, of: Device, name: String) =
        user(who, obj("todo" to "SetDeviceNick", "userid" to who.userId, "did" to of.did, "class" to of.clazz, "nick" to name))

    suspend fun remove(who: PortalLogin, of: Device) =
        user(who, obj("todo" to "DeleteOneDevice", "userid" to who.userId, "did" to of.did, "class" to of.clazz, "resource" to of.resource))

    private suspend fun user(who: PortalLogin, body: JsonObject) {
        val r = post("users/user.do", body, who)
        if (r.text("result") != "ok" && r.text("ret") != "ok") throw PortalRefused(r.text("error") ?: r.text("errno") ?: "refused")
    }

    suspend fun directory(): JsonObject {
        val r = call(Request.Builder().url("${at.directory}?area=$country&t=${clock()}").get().build())
        return r["data"] as? JsonObject ?: throw IOException("No service list")
    }

    /** The original history service, used by the 920. */
    suspend fun logs(who: PortalLogin, of: Device): JsonObject = post(
        "lg/log.do", obj("td" to "GetCleanLogs", "did" to of.did, "resource" to of.resource),
        who, mapOf("td" to "GetCleanLogs", "u" to who.userId, "cv" to "1.67.3", "t" to "a", "av" to "1.3.1"),
    )

    /** The login goes only to Ecovacs' own servers; a picture kept anywhere else is fetched without it. */
    suspend fun picture(who: PortalLogin, address: String): ByteArray {
        val url = address.toHttpUrlOrNull() ?: throw IOException("Bad address")
        val own = url.host == at.history.toHttpUrl().host || url.isHttps && listOf(".ecouser.net", ".ecovacs.com").any { url.host.endsWith(it) }
        if (!own && !url.isHttps) throw IOException("Not secure")
        val request = Request.Builder().url(url).apply { if (own) signed(who, clock().toString()).forEach { (k, v) -> header(k, v) } }.build()
        return withContext(Dispatchers.IO) {
            http.newCall(request).execute().use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                it.body!!.source().run { if (request(5_000_001)) throw IOException("Too large"); readByteArray() }
            }
        }
    }

    private fun signed(who: PortalLogin, now: String) = mapOf(
        "Authorization" to "Bearer ${who.token}", "token" to who.token, "appid" to "ecovacs", "plat" to "android", "userid" to who.userId,
        "User-Agent" to "EcovacsHome/2.3.7 (Linux; U; Android 5.1.1; A5010 Build/LMY48Z)", "v" to "2.3.7", "country" to country,
        "sign" to sha256(APP_ID + APP_SECRET + now), "signType" to "sha256",
    )

    /** The T9 and later history service, from ecovacs-deebot.js historyManager.js. */
    suspend fun results(who: PortalLogin, of: Device): JsonObject {
        val now = clock().toString()
        val url = "${at.history}/dln/api/log/clean_result/list".toHttpUrl().newBuilder().apply {
            mapOf(
                "auth" to obj("realm" to "ecouser.net", "with" to "users", "userid" to who.userId, "token" to who.token, "resource" to deviceId).toString(),
                "channel" to "google_play", "did" to of.did, "et1" to now, "defaultLang" to "EN", "logType" to "clean",
                "reqid" to md5(now), "res" to of.resource, "size" to "20", "version" to "v2",
            ).forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        return call(Request.Builder().url(url).apply { signed(who, now).forEach { (k, v) -> header(k, v) } }.get().build())
    }

    /** When each recent command was sent. The time goes with the command, so it tells this app's own from others' when they come back. */
    private val sent = LinkedHashSet<Long>()
    fun isOwn(header: JsonObject?): Boolean = header.text("ts")?.toDoubleOrNull()?.let { synchronized(sent) { Math.round(it * 1000) in sent } } == true

    private fun payload(args: JsonElement?) = buildJsonObject {
        val now = clock()
        synchronized(sent) { sent += now; if (sent.size > 500) sent.remove(sent.first()) }
        put("header", obj("pri" to "1", "ts" to now / 1000.0, "tzm" to 480, "ver" to "0.0.50"))
        if (args != null) putJsonObject("body") { put("data", args) }
    }

    private suspend fun post(path: String, body: JsonObject, who: PortalLogin? = null, query: Map<String, String> = emptyMap(), headers: Map<String, String> = emptyMap(), about: Asked? = null): JsonObject {
        val url = "${at.portal}/api/$path".toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val full = if (who == null) body else JsonObject(body + ("auth" to obj("with" to "users", "userid" to who.userId, "realm" to "ecouser.net", "token" to who.token, "resource" to deviceId)))
        return call(
            Request.Builder().url(url).header("User-Agent", "Dalvik/2.1.0 (Linux; U; Android 5.1.1; A5010 Build/LMY48Z)").apply { headers.forEach { (k, v) -> header(k, v) } }
                .post(full.toString().toRequestBody("application/json".toMediaType())).build(),
            about = about ?: Asked("Ecovacs", listOfNotNull(path, body.text("todo") ?: body.text("td")).joinToString(" ")),
        )
    }

    /** What a request is called in the debugging record. The address itself holds ids and tokens. */
    private class Asked(val whom: String, val what: String, /** Set for a robot, whose whole answer is worth keeping. */ val name: String? = null)
    private fun asked(to: Device, name: String, data: JsonElement?) = if (log?.on == true) Asked(DebugLog.tag(to.did, to.clazz), name + DebugLog.said(name, data), name) else null

    private fun account(data: JsonElement) = (data.text("uid") ?: throw IOException("No uid")) to (data.text("accessToken") ?: throw IOException("No token"))

    private suspend fun private(endpoint: String, params: Map<String, String>, version: String = "v1"): JsonElement {
        val now = clock()
        val full = params + mapOf("requestId" to md5(now.toString()), "authTimespan" to now.toString(), "authTimeZone" to "GMT-8")
        return auth("${at.login}/$version/private/${country.lowercase()}/EN/$deviceId/global_e/3.14.0/google_play/1/$endpoint", sign(full, meta, CLIENT_KEY, CLIENT_SECRET))
    }

    private suspend fun auth(url: String, params: Map<String, String>): JsonElement {
        val full = url.toHttpUrl().newBuilder().apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val r = call(Request.Builder().url(full).get().build(), about = Asked("Ecovacs", url.split('/').takeLast(2).joinToString("/")))
        return when (val code = r.text("code")) {
            "0000" -> r["data"] ?: JsonNull
            "1013" -> throw NeedsDeviceCode()
            else -> throw LoginRefused(code.orEmpty(), r.text("msg") ?: "Refused")
        }
    }

    private suspend fun encrypt(text: String): String {
        val key = publicKey ?: (private("common/getConfig", mapOf("keys" to "PUBLIC.KEY.CONFIG")) as? JsonArray)
            ?.firstOrNull { it.text("key") == "PUBLIC.KEY.CONFIG" }?.text("value")
            ?.let { json.parseToJsonElement(it).text("publicKey") }?.also { publicKey = it } ?: throw IOException("No public key")
        val rsa = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key)))
        return Base64.getEncoder().encodeToString(Cipher.getInstance("RSA/ECB/PKCS1Padding").run { init(Cipher.ENCRYPT_MODE, rsa); doFinal(text.toByteArray()) })
    }

    private suspend fun call(request: Request, emptyAllowed: Boolean = false, about: Asked? = null): JsonObject = suspendCancellableCoroutine { wait ->
        val call = http.newCall(request); val began = System.nanoTime()
        fun note(answer: () -> String) { log?.note("ask") { "${about?.whom ?: "Ecovacs"} ${about?.what ?: request.url.pathSegments.takeLast(2).joinToString("/")} -> ${answer()} [${(System.nanoTime() - began) / 1_000_000} ms]" } }
        wait.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { note { if (wait.isActive) "${e.javaClass.simpleName}, ${e.message}" else "no longer wanted" }; if (wait.isActive) wait.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        val text = it.body!!.string()
                        if (emptyAllowed && (text.isBlank() || text.trim() == "null")) JsonObject(emptyMap())
                        else json.parseToJsonElement(text) as? JsonObject ?: throw IOException("Unexpected reply")
                    }
                }
                note { result.fold({ answer(it, about?.name) }) { e -> "${e.javaClass.simpleName}, ${e.message}" } }
                // A malformed body is the service misbehaving, the same as any other failed call.
                if (wait.isActive) result.fold(wait::resume) { e -> wait.resumeWithException(e as? IOException ?: IOException("Unreadable reply", e)) }
            }
        })
    }

    /** A robot's answer whole. Of Ecovacs' own only the verdict, because the rest is about the account. */
    private fun answer(r: JsonObject, name: String?): String =
        if (name == null) JsonObject(r.filterKeys { it in listOf("ret", "result", "code", "errno", "error", "msg") }).toString()
        else ((r["resp"] as? JsonObject)?.get("body") ?: r["body"])?.let { DebugLog.said(name, it).trim() } ?: DebugLog.said(name, r).trim().ifEmpty { "nothing" }

    companion object {
        fun client(): OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()
    }
}

/** The portal answered without the data we asked for; usually an expired portal token. */
internal class PortalRefused(message: String) : IOException(message)

internal fun JsonElement?.text(name: String): String? = ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.num(name: String): Int? = text(name)?.toDoubleOrNull()?.toInt()
internal fun JsonElement?.on(name: String): Boolean? = when (text(name)) { "1", "true" -> true; "0", "false" -> false; else -> null }

internal fun obj(vararg entries: Pair<String, Any?>): JsonObject = JsonObject(entries.associate { (k, v) -> k to element(v) })
internal fun element(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map(::element))
    else -> JsonPrimitive(v.toString())
}
