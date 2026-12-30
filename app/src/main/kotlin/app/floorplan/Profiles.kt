package app.floorplan

import android.content.Context
import androidx.core.content.edit
import app.floorplan.core.CleanLog
import app.floorplan.core.DebugLog
import app.floorplan.core.EcovacsService
import app.floorplan.core.Endpoints
import app.floorplan.core.Robot
import app.floorplan.core.RobotMemory
import app.floorplan.core.RobotService
import app.floorplan.core.Session
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One Ecovacs account on this phone. */
class Profile(val id: String, val service: RobotService)

val Session.email get() = when (this) {
    is Session.SignedIn -> email
    is Session.Expired -> email
    is Session.NeedsCode -> email
    Session.Restoring, Session.SignedOut -> ""
}

/**
 * Every signed-in account keeps its own connection, so switching is instant and alerts arrive for all of them.
 * A profile's id is also the preference its login is sealed under. The first one is plain "sealed", as before profiles existed.
 */
class Profiles(context: Context, private val endpoints: (String) -> Endpoints, private val scope: CoroutineScope, private val log: DebugLog) {
    data class Now(val all: List<Profile>, val current: Profile) {
        /** Signing in to one more, with others to go back to. */
        val adding get() = all.isNotEmpty() && current !in all
    }

    private val prefs = context.getSharedPreferences("login", Context.MODE_PRIVATE)
    /** Shared by every profile, as two of them can hold the same robot. */
    private val cleans = CleanLog(File(context.filesDir, "cleans"))
    private val lastMaps = CleanLog(File(context.filesDir, "maps"))
    private val memory = RobotMemory(File(context.filesDir, "robots"))
    @Volatile private var online = true
    val now: MutableStateFlow<Now>

    init {
        val all = prefs.all.keys.filter { it.startsWith(FIRST) }.sorted().map { Profile(it, serve(it)) }
        now = MutableStateFlow(Now(all, chosen(all) ?: Profile(FIRST, serve(FIRST))))
        everyone().forEach(::watch)
    }

    /** The robots of every profile, for alerts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val robots: Flow<List<Robot>> = now.map { it.all }.distinctUntilChanged().flatMapLatest { all ->
        if (all.isEmpty()) flowOf(emptyList()) else combine(all.map { it.service.robots }) { lists -> lists.flatMap { it }.distinctBy { it.id } }
    }

    fun onNetwork(available: Boolean) { online = available; everyone().forEach { it.service.onNetwork(available) } }
    fun onForeground() = everyone().forEach { it.service.onForeground() }

    fun switchTo(profile: Profile) {
        prefs.edit { putString(CURRENT, profile.id) }
        now.update { if (profile in it.all) it.copy(current = profile) else it }
    }

    /** Opens the profile a robot belongs to, when its alert is touched. */
    fun showOwner(did: String) {
        val here = now.value
        if (here.current.service.robots.value.none { it.id.did == did }) here.all.firstOrNull { p -> p.service.robots.value.any { it.id.did == did } }?.let(::switchTo)
    }

    fun add() {
        // Later ids sort later, which keeps the list in the order profiles were added.
        val id = "$FIRST-${System.currentTimeMillis()}"
        val fresh = Profile(id, serve(id))
        now.update { it.copy(current = fresh) }
        watch(fresh)
    }

    fun cancelAdding() {
        val left = now.value.current
        now.update { if (it.adding) it.copy(current = chosen(it.all)!!) else it }
        signOut(left)
    }

    fun signOut(profile: Profile) { scope.launch { profile.service.signOut() } }

    /** Back to an empty sign-in form from the emailed code, without landing in another profile. */
    fun startOver(profile: Profile) {
        if (now.value.let { profile in it.all && it.all.size > 1 }) add()
        signOut(profile)
    }

    private fun everyone() = now.value.let { (it.all + it.current).distinct() }
    private fun chosen(all: List<Profile>) = prefs.getString(CURRENT, null).let { id -> all.firstOrNull { it.id == id } } ?: all.firstOrNull()

    private fun serve(id: String): RobotService {
        val store = KeystoreCredentials(prefs, id) { prefs.all.keys.filter { it.startsWith(FIRST) && it != id } }
        return EcovacsService(store, endpoints, scope, cleans = cleans, lastMaps = lastMaps, memory = memory, log = log)
    }

    /** Lists a profile once it has signed in, and drops it once it has signed out. */
    private fun watch(profile: Profile) {
        if (!online) profile.service.onNetwork(false)
        scope.launch {
            launch { profile.service.start() }
            profile.service.session.collect { session ->
                when (session) {
                    is Session.SignedIn -> {
                        now.update { if (profile in it.all) it else it.copy(all = it.all + profile) }
                        if (now.value.current === profile) prefs.edit { putString(CURRENT, profile.id) }
                    }
                    Session.SignedOut -> now.update {
                        val left = it.all - profile
                        if (profile !in it.all) it else Now(left, if (it.current === profile) left.firstOrNull() ?: profile else it.current)
                    }
                    else -> Unit
                }
            }
        }
    }

    private companion object { const val FIRST = "sealed"; const val CURRENT = "current" }
}
