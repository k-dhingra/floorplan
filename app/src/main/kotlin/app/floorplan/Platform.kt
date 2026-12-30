package app.floorplan

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import app.floorplan.core.CredentialStore
import app.floorplan.core.Endpoints
import app.floorplan.core.PortalLogin
import app.floorplan.core.SavedLogin
import app.floorplan.core.forCountry
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import org.json.JSONObject

class FloorplanApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var profiles: Profiles
        private set
    /** The profile on screen. */
    val service get() = profiles.now.value.current.service
    lateinit var updater: AppUpdater
        private set
    lateinit var savedCleans: SavedCleans
        private set
    lateinit var debugging: Debugging
        private set

    override fun onCreate() {
        super.onCreate()
        debugging = Debugging(this)
        savedCleans = SavedCleans(this)
        updater = AppUpdater(this, scope)
        profiles = Profiles(this, ::endpoints, scope, debugging.log)
        val manager = getSystemService(ConnectivityManager::class.java)
        manager.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            object : ConnectivityManager.NetworkCallback() {
                private val up = mutableSetOf<Network>()
                override fun onAvailable(network: Network) { synchronized(up) { up += network }; debugging.log.note("phone") { "network $network available" }; profiles.onNetwork(true) }
                override fun onLost(network: Network) {
                    val any = synchronized(up) { up -= network; up.isNotEmpty() }
                    debugging.log.note("phone") { "network $network lost, ${if (any) "another is up" else "none left"}" }
                    profiles.onNetwork(any)
                }
            },
        )
        if (manager.activeNetwork == null) profiles.onNetwork(false)
    }

    private fun endpoints(country: String) =
        if (BuildConfig.FAKE_CLOUD) {
            val http = "http://${BuildConfig.FAKE_HOST}:8007"
            Endpoints(http, http, http, "$http/api", "$http/api/appsvr/service/list", BuildConfig.FAKE_HOST, 1883, mqttTls = false, numbered = http)
        } else Endpoints.forCountry(country)
}

val Context.floorplan get() = applicationContext as FloorplanApp

/** One profile's tokens, encrypted with a key that never leaves the Android Keystore. */
internal class KeystoreCredentials(private val prefs: SharedPreferences, private val id: String, private val others: () -> List<String>) : CredentialStore {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
            generateKey()
        }
    }

    override suspend fun load(): SavedLogin? = read(id)
    override suspend fun taken(uid: String) = others().any { read(it)?.uid == uid }

    private suspend fun read(id: String): SavedLogin? = withContext(Dispatchers.IO) {
        val sealed = prefs.getString(id, null) ?: return@withContext null
        runCatching {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            val json = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12)))
            SavedLogin(json.getString("email"), json.getString("country"), json.getString("uid"), json.getString("token"),
                json.optJSONObject("portal")?.let { PortalLogin(it.getString("user"), it.getString("token"), it.getLong("renewAt")) })
        }.getOrNull()
    }

    override suspend fun save(login: SavedLogin?) = withContext(Dispatchers.IO) {
        if (login == null) { prefs.edit(commit = true) { remove(id) }; return@withContext }
        val json = JSONObject().put("email", login.email).put("country", login.country)
            .put("uid", login.uid).put("token", login.accessToken)
            .apply { login.portal?.let { put("portal", JSONObject().put("user", it.userId).put("token", it.token).put("renewAt", it.renewAt)) } }.toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(json.toByteArray())
        prefs.edit(commit = true) { putString(id, Base64.encodeToString(sealed, Base64.NO_WRAP)) }
    }

    override suspend fun deviceId(): String = withContext(Dispatchers.IO) {
        prefs.getString("device", null) ?: UUID.randomUUID().toString().replace("-", "")
            .also { prefs.edit(commit = true) { putString("device", it) } }
    }

    private companion object { const val ALIAS = "floorplan-login" }
}
