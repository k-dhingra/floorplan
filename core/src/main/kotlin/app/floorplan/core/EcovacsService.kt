package app.floorplan.core

import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*

private const val T20 = "p1jij8"
private val Device.hasScenarios get() = hasScenarios(clazz)
private const val QUICK_MAP = "quickBuilding"
/** How far two accounts of the same clean may differ. */
private const val SLACK = 180_000L

/** A read command, its arguments, and what a good answer proves the robot can do. */
private class Read(val name: String, val args: JsonElement? = null, vararg val proves: Capability)

private val stateReads = listOf(Read("getBattery"), Read("getCleanInfo"), Read("getChargeState"), Read("getError"), Read("getStats"))
private val probes = listOf(
    Read("getStationState", null, Capability.EmptyDustbin),
    Read("getSpeed", null, Capability.Suction), Read("getWaterInfo", null, Capability.Water), Read("getWorkMode", null, Capability.WorkMode),
    Read("getCleanCount", null, Capability.CleanCount), Read("getBorderSpin", null, Capability.EdgeDeepClean), Read("getCustomAreaMode", null, Capability.CleanDepth),
    Read("getCleanPreference", null, Capability.RoomPreferences), Read("getBreakPoint", null, Capability.ContinuousCleaning),
    Read("getCarpertPressure", null, Capability.CarpetBoost), Read("getTrueDetect", null, Capability.ObstacleDetection),
    Read("getChildLock", null, Capability.ChildLock), Read("getVolume", null, Capability.Volume),
    Read("getVoiceSimple", null, Capability.VoiceReports), Read("getVoiceAssistantState", null, Capability.VoiceAssistant),
    Read("getBlock", null, Capability.DoNotDisturb), Read("getOta", null, Capability.AutoUpdate, Capability.UpdateFirmware), Read("getVoice", null, Capability.VoicePacks), Read("getAutoEmpty", null, Capability.AutoEmpty),
    Read("getCarpetInfo", null, Capability.CarpetCare), Read("getQuickCommand", obj("type" to "1,2"), Capability.SavedScenarios),
    Read("getWashInfo", null, Capability.WashInterval), Read("getDryingDuration", null, Capability.DryingDuration),
    Read("getMultiMapState", null, Capability.MultiMap), Read("getSched", null, Capability.Schedules), Read("getTotalStats", null, Capability.Totals), Read("getNetInfo", null, Capability.Network),
    Read("getLifeSpan", element(listOf("brush", "sideBrush", "heap")), Capability.Consumables),
    Read("getLifeSpan", element(listOf("roundMop", "unitCare", "dustBag"))),
)

private const val LAST = "last"
/** Points of the path in one answer. */
private const val PAGE = 200

class EcovacsService(
    private val store: CredentialStore,
    private val endpoints: (country: String) -> Endpoints,
    parent: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cleans: CleanLog? = null,
    /** The last good map of each robot, so a lost answer or a restart never leaves a blank screen. */
    private val lastMaps: CleanLog? = null,
    private val memory: RobotMemory? = null,
    private val log: DebugLog? = null,
) : RobotService {
    /** Everything mutable below is touched only on this dispatcher. */
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.Default.limitedParallelism(1))
    private val http = Cloud.client()

    override val session = MutableStateFlow<Session>(Session.Restoring)
    override val link = MutableStateFlow<Link>(Link.Idle)
    override val robots = MutableStateFlow<List<Robot>>(emptyList())

    init {
        if (log != null) {
            scope.launch { session.collect { log.note("account") { it.javaClass.simpleName } } }
            scope.launch { link.collect { log.note("link") { it.javaClass.simpleName + ((it as? Link.Retrying)?.let { r -> ", attempt ${r.attempt}" } ?: "") } } }
            scope.launch {
                val before = HashMap<String, String>()
                robots.collect { all -> all.forEach { r ->
                    val now = r.state.run { "$reach, $activity, map ${r.map?.id}${mapUnread?.let { " unread: $it" } ?: ""}${fault?.let { ", fault ${it.code}" } ?: ""}" }
                    if (before.put(r.id.did, now) != now) log.note("robot") { "${DebugLog.tag(r.id.did, r.deviceClass)} is $now" }
                } }
            }
        }
    }

    private var saved: SavedLogin? = null
    private var cloud: Cloud? = null
    private var portal: PortalLogin? = null
    private var renewing: Deferred<PortalLogin>? = null
    private var live: LiveUpdates? = null
    private var loop: kotlinx.coroutines.Job? = null
    @Volatile private var online = true
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var opened = false
    private var pending: Triple<Cloud, String, String>? = null
    private val units = LinkedHashMap<String, RobotUnit>()

    /** What we know about one robot beyond its published snapshot. */
    private inner class RobotUnit(var device: Device) {
        val map = MapStore()
        val missing = missingFrom(device.clazz)
        val has: MutableSet<Capability> = object : HashSet<Capability>() { override fun add(element: Capability) = element !in missing && super.add(element) }
        /** Definite "not supported" answers; timeouts are asked again later. */
        val absent = mutableSetOf<Read>()
        var state = RobotState()
        var cleaning: Activity? = null
        var station: Activity? = null
        var reading: kotlinx.coroutines.Job? = null
        var confirming: kotlinx.coroutines.Job? = null
        val requests = HashMap<String, String>()
        /** Ways to ask for scenarios. One that ECOVACS HOME is heard using joins them. */
        val sceneForms = mutableListOf<JsonObject?>(obj("type" to "1,2,4"), obj("type" to "1,2"), null)
        /** Requests by others that are about scenarios, waiting for the robot's reply. */
        val sceneTalk = HashSet<String>()
        val sceneHeard = ArrayDeque<String>()
        /** The last list the robot gave without this app asking, and when. */
        var sceneTold: Pair<Long, JsonElement>? = null
        /** Schedules exactly as the robot sent them, so an edit keeps fields this app does not show. */
        val rawSchedules = HashMap<String, JsonObject>()
        /** The number each saved map has on the robot. A new schedule names its map by this as well. */
        var mapSlots = emptyMap<String, Int>()
        /** Uses getSched_V2 and setSched_V2, which nest what to clean one level deeper. */
        var newSchedules = false
        /** Which schedules to ask for: 1 is cleaning, 0 is everything. */
        var scheduleKind = 1
        /** The kind of clean the robot says it is doing. */
        var kind: String? = null
        /** Offered by model family, tried, and found missing. */
        val refused = mutableSetOf<Capability>()
        var roomSet = "0"
        val model = modelInfo(device.clazz)
        /** Speaks numbered topics. Known for some models, otherwise found out. */
        var numbered = device.clazz in numberedModels || device.layout.contains("y30")
        val seen = HashMap<String, JsonElement>()
        var roomNames = emptyMap<Int, String>()
        /** When the clean under way began. Null when it was already running. */
        var began: Long? = null
        /** Uses clean_V2 and getCleanInfo_V2. */
        var v2 = model.v2
        var asked = false
        var kept: FloorMap? = null
        /** The robot itself says it has no map. */
        var noMap = false
        var keeping: kotlinx.coroutines.Job? = null
        /** At most this many questions at once, so a robot isn't flooded. */
        val gate = Semaphore(3)
        /** A long path never takes every turn, or the map would wait for all of it. */
        val pathGate = Semaphore(2)
        /** Pieces of the map asked for and not yet here. */
        var pending = 0
        /** The robot's own map arrived whole. Until then the kept one stays on screen. */
        var fresh = false
        /** The path of the clean under way came from the robot. Until then the kept one stays on screen. */
        var pathRead = false
        var pathing: kotlinx.coroutines.Job? = null
        var keptAt = 0L
        /** When everything was last asked. */
        var fullAt = 0L
        /** Capabilities known from last time and not proven again yet. */
        val recalled = mutableSetOf<Capability>()
        var lastSeen: LastSeen? = null
    }

    // ---- account ----

    override suspend fun start(): Unit = on {
        val login = store.load()
        if (login == null) { session.value = Session.SignedOut; return@on }
        recall(login.uid)
        adopt(login, Cloud(endpoints(login.country), store.deviceId(), login.country, clock, http, log))
    }

    override suspend fun signIn(email: String, password: String, country: String): Outcome = on {
        if (!online) return@on Outcome.Failed(Outcome.Reason.NoNetwork, "")
        val target = Cloud(endpoints(country), store.deviceId(), country, clock, http, log)
        login {
            try {
                finish(target, email, country, target.login(email, password))
            } catch (_: NeedsDeviceCode) {
                target.sendCode(email)
                hangUp() // A profile signing in again must not report its old login as expired meanwhile.
                pending = Triple(target, email, country)
                session.value = Session.NeedsCode(email)
            }
        }
    }

    override suspend fun verify(code: String): Outcome = on {
        val (target, email, country) = pending ?: return@on Outcome.Failed(Outcome.Reason.NotSignedIn, "")
        login { finish(target, email, country, target.verify(email, code)) }
    }

    override suspend fun resendCode(): Outcome = on {
        val (target, email) = pending ?: return@on Outcome.Failed(Outcome.Reason.NotSignedIn, "")
        login { target.sendCode(email) }
    }

    /** A reset under way. The code works once, so the ticket it bought is kept in case the new password is refused. */
    private class Reset(val cloud: Cloud, val email: String) { var code = ""; var ticket = "" }
    private var reset: Reset? = null

    override suspend fun sendResetCode(email: String, country: String): Outcome = on {
        if (!online) return@on Outcome.Failed(Outcome.Reason.NoNetwork, "")
        val next = Reset(Cloud(endpoints(country), store.deviceId(), country, clock, http, log), email)
        login { next.cloud.sendResetCode(email); reset = next }
    }

    override suspend fun resetPassword(code: String, password: String): Outcome = on {
        val r = reset ?: return@on Outcome.Failed(Outcome.Reason.NotSignedIn, "")
        if (!online) return@on Outcome.Failed(Outcome.Reason.NoNetwork, "")
        login {
            if (r.ticket.isEmpty() || r.code != code) { r.ticket = r.cloud.resetTicket(r.email, code); r.code = code }
            r.cloud.setPassword(r.ticket, password)
            reset = null
        }
    }

    private suspend fun hangUp() { loop?.cancelAndJoin(); loop = null; renewing?.cancelAndJoin(); renewing = null; dropLive() }

    override suspend fun signOut(): Unit = on {
        hangUp()
        units.values.forEach { it.reading?.cancel(); it.confirming?.cancel(); it.pathing?.cancel(); it.keeping?.cancel() }
        remembering?.cancelAndJoin()
        saved?.let { withContext(Dispatchers.IO) { memory?.forget(it.uid) } }
        units.clear(); saved = null; cloud = null; portal = null; pending = null; reset = null
        store.save(null)
        robots.value = emptyList(); link.value = Link.Idle; session.value = Session.SignedOut
    }

    private suspend fun login(work: suspend () -> Unit): Outcome = try {
        work(); Outcome.Done
    } catch (e: LoginRefused) { if (wrongPassword(e.code)) Outcome.Failed(Outcome.Reason.WrongPassword, e.message.orEmpty())
        else Outcome.Failed(Outcome.Reason.Rejected, listOf(e.message.orEmpty(), e.code).filter(String::isNotEmpty).joinToString(", code "))
    } catch (_: AlreadyAdded) { Outcome.Failed(Outcome.Reason.AlreadyAdded, "")
    } catch (_: UnknownEmail) { Outcome.Failed(Outcome.Reason.UnknownEmail, "")
    } catch (_: NeedsDeviceCode) { Outcome.Failed(Outcome.Reason.Rejected, "this phone must be verified first")
    } catch (e: IOException) { Outcome.Failed(Outcome.Reason.NoReply, "") }

    private suspend fun finish(target: Cloud, email: String, country: String, account: Pair<String, String>) {
        val login = SavedLogin(email, country, account.first, account.second)
        if (store.taken(login.uid)) throw AlreadyAdded()
        hangUp()
        if (saved?.uid != login.uid) { units.clear(); robots.value = emptyList() }
        store.save(login)
        pending = null
        adopt(login, target)
    }

    private fun adopt(login: SavedLogin, target: Cloud) {
        saved = login; cloud = target; portal = login.portal
        session.value = Session.SignedIn(login.email, login.country)
        link.value = Link.Connecting
        loop?.cancel()
        loop = scope.launch { stayConnected() }
    }

    // ---- connection ----

    override fun onNetwork(available: Boolean) {
        val returned = available && !online
        online = available
        scope.launch {
            if (!available && saved != null) link.value = Link.NoNetwork
            if (returned) { dropLive(); opened = true } // The old socket belonged to the lost network.
        }
        wake.trySend(Unit)
    }

    override fun onForeground() { scope.launch { opened = true }; wake.trySend(Unit) }

    private suspend fun stayConnected() {
        var failures = 0
        var liveFailures = 0
        var liveRetryAt = 0L
        var listedAt = 0L
        var refused = false
        var used: PortalLogin? = null
        myId = store.deviceId()
        while (currentCoroutineContext().isActive) {
            if (!online) { link.value = Link.NoNetwork; wake.receive(); continue }
            try {
                val renewed = portal == null || clock() >= portal!!.renewAt
                val who = token(); used = who
                if (renewed) dropLive() // MQTT authenticates with the portal token.
                val ask = opened || listedAt == 0L; opened = false
                // Robots known from last time are asked at once, while Ecovacs looks up the list.
                if (ask) units.values.forEach(::catchUp)
                if (listedAt == 0L || ask && clock() - listedAt > 60_000) { list(who); listedAt = clock() }
                units.values.filter { it.fullAt == 0L && it.reading == null }.forEach(::catchUp)
                refused = false; link.value = Link.Live
                if (live?.connected != true && (clock() >= liveRetryAt || ask)) {
                    dropLive()
                    try {
                        live = LiveUpdates.open(endpoints(saved!!.country), who, store.deviceId(), units.values.map { it.device },
                            onMessage = { topic, body -> scope.launch { received(topic, body) } }, onLost = { log?.note("live") { "lost" }; wake.trySend(Unit) })
                        liveFailures = 0; log?.note("live") { "connected" }
                        // Whatever changed before the connection was up went unheard.
                        units.values.forEach { u -> scope.launch { u.reading?.takeIf { it.isActive }?.let { it.join(); if (!u.numbered) stateReads.take(3).forEach { r -> u.gate.withPermit { ask(u, r) } } } ?: catchUp(u) } }
                    } catch (e: CancellationException) { throw e
                    } catch (e: Exception) { liveRetryAt = clock() + backoff(++liveFailures); log?.note("live") { "couldn't connect: $e" } }
                }
                if (!ask && live?.connected != true) units.values.forEach { u -> if (u.numbered) { readStatus(u); if (u.isOut) readNumberedMap(u) } else { stateReads.forEach { ask(u, it) }; if (u.isOut) ask(u, position) } }
                else if (!ask) units.values.filter { it.state.reach == Reach.Offline }.forEach { if (it.numbered) readStatus(it) else ask(it, stateReads[0]) }
                if (!ask) units.values.filter { it.updating && it.state.reach != Reach.Offline }.forEach { u -> ask(u, probes.first { it.name == "getOta" }) }
                // A map that didn't arrive is asked for again without anyone having to do anything.
                units.values.filter { it.asked && it.state.mapUnread != null && it.state.reach == Reach.Online && it.reading?.isActive != true }
                    .forEach { u -> u.reading = scope.launch { if (u.numbered) readNumberedMap(u) else readMap(u) } }
                failures = 0
                link.value = Link.Live
                val quick = live?.connected != true && units.values.any { it.isOut }
                withTimeoutOrNull(if (quick) 5_000L else 30_000L) { wake.receive() }
            } catch (e: CancellationException) { throw e
            } catch (_: LoginRefused) {
                dropLive(); link.value = Link.Idle
                saved?.let { session.value = Session.Expired(it.email, it.country) }
                return
            } catch (e: Exception) {
                log?.note("problem") { "connection: $e" }
                dropLive()
                if (e is PortalRefused) {
                    // A robot's question may have found out first and brought a new one already.
                    if (portal === used) portal = null
                    // A saved login can be ended early. Getting another needs no waiting, once.
                    if (!refused) { refused = true; opened = true; continue }
                }
                val wait = backoff(++failures)
                link.value = if (online) Link.Retrying(failures, clock() + wait) else Link.NoNetwork
                withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }

    /** Stays quick for the first ten tries, roughly a minute, then eases off to protect the account. */
    private fun backoff(attempt: Int): Long { val top = minOf(if (attempt <= 10) 8_000L else 60_000L, 1000L shl attempt.coerceIn(0, 6)); return top / 2 + Random.nextLong(top / 2 + 1) }

    /** Fully closed before returning: a new connection uses the same client id and would fight the old one. */
    private suspend fun dropLive() { val old = live ?: return; live = null; withContext(NonCancellable + Dispatchers.IO) { old.close() } }

    /** One renewal at a time, shared by everyone waiting. */
    private suspend fun token(stale: PortalLogin? = null): PortalLogin {
        portal?.takeIf { it !== stale && clock() < it.renewAt }?.let { return it }
        val login = saved ?: throw LoginRefused("", "Signed out")
        val running = renewing?.takeIf { it.isActive } ?: scope.async(SupervisorJob()) {
            cloud!!.portal(login.uid, login.accessToken).also { new ->
                portal = new; saved = login.copy(portal = new)
                try { store.save(saved) } catch (e: CancellationException) { throw e } catch (_: Exception) { } // Then it is only asked for again next time.
            }
        }.also { renewing = it }
        return running.await()
    }

    private suspend fun list(who: PortalLogin) {
        val devices = cloud!!.devices(who)
        units.keys.retainAll(devices.map { it.did }.toSet())
        devices.forEach { d -> units[d.did]?.let { u ->
            val moved = u.device.resource != d.resource || u.device.clazz != d.clazz
            u.device = d
            // What was just asked went to an address the robot no longer has.
            if (moved) { u.reading?.cancelAndJoin(); u.reading = null; u.fullAt = 0 }
        } ?: run { units[d.did] = RobotUnit(d).also { it.kept = keptMap(d.did) } } }
        publish(); remember()
    }

    private suspend fun keptMap(did: String) = withContext(Dispatchers.IO) { lastMaps?.map(did, LAST) }

    /** Puts the robots on screen as they were, before anything is sent. */
    private suspend fun recall(uid: String) {
        val known = withContext(Dispatchers.IO) { memory?.load(uid) }.orEmpty()
        known.forEach { k ->
            units[k.device.did] = RobotUnit(k.device).also { u ->
                u.has += k.has; u.recalled += u.has; u.numbered = k.numbered; u.v2 = k.v2; u.newSchedules = k.newSchedules; u.lastSeen = k.last
                u.map.seed = withContext(Dispatchers.IO) { memory?.pieces(k.device.did) }
                u.kept = keptMap(k.device.did)
            }
        }
        if (known.isNotEmpty()) publish()
    }

    private var remembering: kotlinx.coroutines.Job? = null
    /** A moment later, as changes come in bursts. */
    private fun remember() {
        val uid = saved?.uid ?: return
        if (memory == null || remembering?.isActive == true) return
        remembering = scope.launch {
            delay(1_000)
            val all = units.values.map { u -> RobotMemory.Kept(u.device, u.has.toSet(), u.numbered, u.v2, u.newSchedules, activity(u)?.let { LastSeen(it, u.state.battery, u.state.lastHeardAt ?: 0) } ?: u.lastSeen) }
            withContext(Dispatchers.IO) { runCatching { memory.save(uid, all) } }
        }
    }

    // ---- adding and removing robots ----

    override suspend fun pair(ssid: String, password: String, joiner: HotspotJoiner, onStep: (PairStep) -> Unit): PairResult = on {
        fun failed(why: PairResult.Why, detail: String = "") = PairResult.Failed(why, detail)
        val target = cloud ?: return@on failed(PairResult.Why.NotSignedIn)
        joiner.obstacle()?.let { return@on failed(it) }
        onStep(PairStep.Preparing)
        val salt = (1..2).map { "abcdefghijklmnopqrstuvwxyz0123456789"[java.security.SecureRandom().nextInt(36)] }.joinToString("")
        val code = md5(ssid + password + salt)
        val message = try {
            val who = token()
            val hosts = target.directory()
            target.expectRobot(who, code)
            buildMap<String, String> {
                put("s", ssid); put("p", password); put("u", who.userId); put("sc", salt); put("sck2", code)
                hosts.text("ngiotLb")?.let { put("lb", it) }
                hosts["setApConfig"]?.let { put("i", it.toString()) }
            }
        } catch (_: LoginRefused) { return@on failed(PairResult.Why.NotSignedIn) } catch (_: IOException) { return@on failed(PairResult.Why.NoInternet) }

        onStep(PairStep.JoiningRobot)
        val delivery = try {
            joiner.join { spot -> onStep(PairStep.SendingWifi); RobotSetup(spot).send(message) }
                ?: return@on failed(PairResult.Why.HotspotNotJoined)
        } catch (e: RobotSetup.Refused) { return@on failed(PairResult.Why.RobotRefused, "code ${e.message}") }
        catch (e: HotspotBlocked) { return@on failed(e.why) }
        catch (e: IOException) { return@on failed(PairResult.Why.RobotSilent, listOfNotNull(e.javaClass.simpleName, e.message).joinToString(": ")) }

        onStep(PairStep.WaitingForRobot)
        var found: JsonObject? = null
        val until = clock() + 150_000
        while (found == null && clock() < until) {
            delay(2_000)
            // The phone itself may be switching back to home Wi-Fi, so failures here are expected.
            found = try { target.arrived(token(), code) } catch (_: IOException) { null } catch (_: LoginRefused) { return@on failed(PairResult.Why.NotSignedIn) }
        }
        val did = found.text("did") ?: return@on if (delivery == RobotSetup.Delivery.Unconfirmed)
            failed(PairResult.Why.RobotSilent, "No confirmation") else failed(PairResult.Why.NeverCameOnline)

        onStep(PairStep.Adding)
        repeat(6) { attempt ->
            try {
                val who = token()
                list(who)
                if (did in units) {
                    dropLive(); onForeground() // Live updates are subscribed per robot.
                    return@on PairResult.Paired(RobotId(did), units[did]!!.device.name)
                }
                target.add(who, did, found.text("type").orEmpty(), null)
            } catch (_: IOException) { } catch (_: LoginRefused) { return@on failed(PairResult.Why.NotSignedIn) }
            delay(1_000L * (attempt + 1))
        }
        failed(PairResult.Why.NotAdded)
    }

    override suspend fun rename(robot: RobotId, name: String): Outcome = account(robot) { who, device -> cloud!!.rename(who, device, name) }

    override suspend fun remove(robot: RobotId): Outcome = account(robot) { who, device -> cloud!!.remove(who, device); cleans?.forget(device.did); lastMaps?.forget(device.did); memory?.forgetPieces(device.did) }

    private suspend fun account(id: RobotId, work: suspend (PortalLogin, Device) -> Unit): Outcome = with(id) { u ->
        try { val who = token(); work(who, u.device); list(who); Outcome.Done }
        catch (e: PortalRefused) { Outcome.Failed(Outcome.Reason.Rejected, e.message.orEmpty()) }
        catch (_: IOException) { Outcome.Failed(Outcome.Reason.NoReply, "") }
        catch (_: LoginRefused) { Outcome.Failed(Outcome.Reason.NotSignedIn, "") }
    }

    // ---- reading ----

    private val position = Read("getPos", element(listOf("chargePos", "deebotPos")))
    private val RobotUnit.isOut get() = cleaning != null && cleaning != Activity.Idle
    private val RobotUnit.updating get() = state.update?.stage.let { it == Update.Stage.Downloading || it == Update.Stage.Installing }
    private val RobotUnit.isMapping get() = kind == QUICK_MAP && (cleaning == Activity.Cleaning || cleaning == Activity.Paused)

    /** Everything after a long time, otherwise only what changes by itself. */
    private fun catchUp(u: RobotUnit) = if (u.fullAt > 0 && clock() - u.fullAt < 600_000 && u.state.reach == Reach.Online) glance(u) else readAll(u)

    override fun onSettings(robot: RobotId) { scope.launch { units[robot.did]?.let { if (clock() - it.fullAt > 60_000) readAll(it) } } }

    private suspend fun askAll(u: RobotUnit, reads: List<Read>): List<Outcome> = coroutineScope { reads.map { async { u.gate.withPermit { ask(u, it) } } }.awaitAll() }
    private fun List<Outcome>.offline() = any { it is Outcome.Failed && it.reason == Outcome.Reason.RobotOffline }

    private fun glance(u: RobotUnit) {
        if (u.reading?.isActive == true) return
        u.reading = scope.launch {
            if (u.numbered) { readStatus(u); if (u.isOut || !u.fresh) readNumberedMap(u); return@launch }
            if (askAll(u, stateReads).offline()) return@launch
            val before = u.map.id
            if (ask(u, Read("getCachedMapInfo", null)) is Outcome.Failed || u.noMap) return@launch
            if (u.map.id != before || !u.fresh) { readMap(u); return@launch }
            send(u, "getMajorMap", null); ask(u, position)
            if (u.isOut) readPath(u)
        }
    }

    private fun readAll(u: RobotUnit) {
        if (u.reading?.isActive == true) return
        u.reading = scope.launch {
            if (u.numbered) { readNumbered(u); return@launch }
            // State first: it decides whether the robot is worth asking anything else.
            if (askAll(u, stateReads.take(3)).offline()) { u.asked = true; publish(); return@launch }
            // One that doesn't say what it is doing may speak another language, so it isn't asked for a map yet.
            val known = u.cleaning != null
            if (known) always(u)
            coroutineScope {
                launch { askAll(u, stateReads.drop(3)) }
                // The map and what has been cleaned are what people are waiting for. Settings can come after.
                if (known) { val map = launch { readMap(u) }; withTimeoutOrNull(10_000) { map.join(); u.pathing?.join() } }
                askAll(u, probes.filter { it !in u.absent && (it.proves.isEmpty() || it.proves.any { c -> c !in u.missing }) })
            }
            if (u.cleaning == null && (u.has - u.recalled).isEmpty() && u.state.reach == Reach.Online && readStatus(u) is Outcome.Done) {
                // It acknowledges the usual questions but answers none: a NEO 2.0 relative this app hasn't met.
                u.numbered = true; readNumbered(u); return@launch
            }
            always(u)
            // The official app joins several zones for the T9 and later. Its code for the 920's generation takes one.
            if (u.v2 || u.device.clazz == T20) u.has += Capability.SeveralZones
            // A station that only empties the bin also reports a state, so washing and drying need their own proof.
            if (Capability.WashInterval in u.has || Capability.DryingDuration in u.has) u.has += setOf(Capability.WashMop, Capability.DryMop)
            if (!known) readMap(u)
            done(u)
        }
    }

    private fun done(u: RobotUnit) { u.asked = true; if (u.state.reach == Reach.Online) u.fullAt = clock(); publish(); remember() }

    private suspend fun readNumbered(u: RobotUnit) = coroutineScope {
        val status = launch { readStatus(u) }
        untilMapped(u) { readNumberedMapOnce(u, status) }
        status.join()
        done(u)
    }

    /** What needs no question. */
    private fun always(u: RobotUnit) {
        if (u.device.clazz == T20) u.has += setOf(Capability.Housekeeper, Capability.GoToPoint)
        // Known for the family, not for each model, so tryKind checks that they start.
        if (u.device.clazz in n20s) u.has += setOf(Capability.Housekeeper, Capability.QuickMap) - u.refused
        if (u.device.clazz == T20) u.has += setOf(Capability.QuickMap) - u.refused
        u.has += setOf(Capability.Locate, Capability.History, Capability.Relocate, Capability.RoomPasses, Capability.EditRooms, Capability.SwitchMap)
    }

    private suspend fun ask(u: RobotUnit, read: Read): Outcome {
        if (read.name == "getCleanInfo" && !u.v2) {
            val first = send(u, read.name, null)
            if ((first as? Outcome.Failed)?.reason != Outcome.Reason.Unsupported) return first
            return send(u, "getCleanInfo_V2", null).also { if (it is Outcome.Done) u.v2 = true }
        }
        val result = if (read.name == "getSched") askSchedules(u) else if (read.name == "getQuickCommand") askScenarios(u) else send(u, if (read.name == "getCleanInfo") "getCleanInfo_V2" else read.name, read.args)
        if (result is Outcome.Done) { u.recalled -= read.proves.toSet(); if (u.has.addAll(read.proves)) publish() }
        else if (result is Outcome.Failed && result.reason == Outcome.Reason.Unsupported) {
            if (read.name != "getQuickCommand" || !u.device.hasScenarios) u.absent += read
            if (u.has.removeAll(read.proves.filter { it in u.recalled }.toSet())) publish()
        }
        return result
    }

    /** Newer robots, the T20 among them, only answer the second form. The official app asks for type 1, cleaning. */
    private suspend fun askSchedules(u: RobotUnit): Outcome {
        val new = send(u, "getSched_V2", obj("type" to u.scheduleKind))
        if (new is Outcome.Done) { u.newSchedules = true; u.state = u.state.copy(schedulesUnread = null); return new }
        val old = if (u.newSchedules) new else send(u, "getSched", null)
        // Said on screen instead of leaving the section out, which looked as if the app had no schedules.
        u.state = u.state.copy(schedulesUnread = if (old is Outcome.Done) null else "${why(new)}; ${why(old)}")
        return old
    }
    /**
     * Asks in every known way until one finds something for the map in use. ECOVACS HOME asks for types 1, 2 and 4 (seen with a T50 and a T90),
     * used to ask for 1 and 2 (seen with an X2), and its camera page gives no type. No T20 has been seen answering. A robot may say OK
     * to a type it doesn't know and list nothing, or say nothing at all as a T20 did to 1, 2 and 4, so neither is a reason to stop.
     */
    private suspend fun askScenarios(u: RobotUnit): Outcome {
        val found = LinkedHashMap<String, Pair<Scenario, Boolean>>(); val log = mutableListOf<String>(); val failed = mutableListOf<Outcome.Failed>(); var answered = false
        fun add(data: JsonElement?) = scenariosIn(data).forEach { if (found[it.first.id]?.second != true) found[it.first.id] = it }
        fun enough() = found.values.any { (s, runs) -> runs && (s.mapId == null || u.map.id == null || s.mapId == u.map.id) }
        for (form in u.sceneForms.toList()) {
            var body: JsonElement? = null; var fault: IOException? = null
            val result = withTimeoutOrNull(12_000) { send(u, "getQuickCommand", form, { fault = it }) { body = (it["resp"] as? JsonObject)?.get("body") ?: it } } ?: Outcome.Failed(Outcome.Reason.NoReply, "")
            val silent = (result as? Outcome.Failed)?.reason == Outcome.Reason.NoReply
            log += "asked ${form ?: "without a type"}: ${body ?: fault?.let { "${it.javaClass.simpleName}, ${it.message}" } ?: if (silent) "no answer in 12 seconds" else why(result)}"
            if (result is Outcome.Done) { answered = true; add((body as? JsonObject)?.get("data")) } else failed += if (silent) Outcome.Failed(Outcome.Reason.NoReply, "it didn't answer") else result as Outcome.Failed
            if (enough()) { u.sceneForms.remove(form); u.sceneForms.add(0, form) } // Asked first from now on.
            // Asking differently won't help when nothing can reach the robot.
            if (enough() || result is Outcome.Failed && result.reason in listOf(Outcome.Reason.RobotOffline, Outcome.Reason.NoNetwork, Outcome.Reason.NotSignedIn)) break
        }
        if (!enough()) u.sceneTold?.takeIf { clock() - it.first < 600_000 }?.let { add(it.second); if (enough()) answered = true }
        val result = if (answered) Outcome.Done else failed.firstOrNull { it.reason != Outcome.Reason.Unsupported } ?: failed.first()
        if (answered) u.state = u.state.copy(scenarios = found.values.filter { it.second }.map { it.first }, scenariosOff = found.values.filter { !it.second }.map { it.first })
        // Said on screen, because an empty menu looked as if the app had no scenarios.
        u.state = u.state.copy(scenariosRaw = log.joinToString("\n"), scenariosUnread = if (answered || !u.device.hasScenarios) null else failed.map(::why).distinct().joinToString("; "))
        publish()
        return result
    }
    /** Kept as it was said, without the addresses it was sent to. */
    private fun hear(u: RobotUnit, who: String, what: JsonElement?) {
        val line = "$who: $what"
        u.sceneHeard.remove(line); u.sceneHeard.addLast(line)
        if (u.sceneHeard.size > 12) u.sceneHeard.removeFirst()
        u.state = u.state.copy(scenariosHeard = u.sceneHeard.joinToString("\n"))
    }
    /**
     * Follows what ECOVACS HOME and the robot say about scenarios. How it asks may be a way this app doesn't know, and how it saves one
     * hasn't been published whole, so the details people copy have to show it.
     */
    private fun overheard(u: RobotUnit, id: String, name: String, body: JsonObject?, reply: Boolean) {
        log?.note("other") { "${DebugLog.tag(u.device.did, u.device.clazz)} ${if (reply) "answered another app's" else "was sent by another app:"} $name${DebugLog.said(name, body)}" }
        val about = name.contains("QuickCommand", true) || body.toString().let { "\"qcid\"" in it || "map-customize" in it }
        if (!reply) {
            if (!about) return
            if (u.sceneTalk.size > 50) u.sceneTalk.clear()
            u.sceneTalk += id; hear(u, "another app sent $name", body?.get("data"))
            if (name == "getQuickCommand") (body?.get("data") as? JsonObject).let { if (it !in u.sceneForms && u.sceneForms.size < 8) u.sceneForms += it }
        } else if (u.sceneTalk.remove(id)) {
            hear(u, "the robot answered $name", body)
            if (name == "getQuickCommand" && body.num("code") == 0 && scenariosIn(body?.get("data")).isNotEmpty()) {
                u.sceneTold = clock() to body!!.getValue("data")
                if (u.state.scenarios.none { it.mapId == null || it.mapId == u.map.id }) scope.launch { ask(u, probes.first { it.name == "getQuickCommand" }) }
            }
        }
    }
    override suspend fun readScenarios(robot: RobotId): Unit = on { units[robot.did]?.let { u -> if (!u.numbered) ask(u, probes.first { it.name == "getQuickCommand" }) } }
    private fun why(o: Outcome) = (o as Outcome.Failed).let { it.detail.ifEmpty { it.reason.name } }

    /** Repeats [once] until there is a map to draw. It returns what went wrong, or null when there is nothing more to ask. */
    private suspend fun untilMapped(u: RobotUnit, once: suspend () -> String?) {
        var why: String? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) delay(1_500L * attempt)
            why = once() ?: break
            if (!online || u.state.reach == Reach.Offline) break
        }
        u.state = u.state.copy(mapUnread = why)
        if (why == null) { u.fresh = true; if (!u.noMap) keepMap(u) }
        publish()
    }

    /** Waits a little first, because the pieces of a map arrive one by one. */
    private fun keepMap(u: RobotUnit) {
        if (lastMaps == null) return
        u.keeping?.cancel()
        u.keeping = scope.launch {
            delay(4_000)
            // A map still arriving must never replace a whole one. Until it is whole only the path is brought up to date.
            if (!u.fresh && u.kept == null) return@launch
            val map = u.shown()?.takeIf { it.raster != null && !u.isMapping }?.let { it.copy(trace = if (u.isOut) it.trace else emptyList(), remembered = false) } ?: return@launch
            u.kept = map; u.keptAt = clock()
            val pieces = u.map.pieces()
            withContext(Dispatchers.IO) {
                runCatching { lastMaps.save(u.device.did, CleaningRecord(LAST, clock(), 0, 0, null, null), map) }
                pieces?.let { (id, all) -> runCatching { memory?.savePieces(u.device.did, id, all) } }
            }
        }
    }

    private suspend fun readMap(u: RobotUnit) = untilMapped(u) { readMapOnce(u) }

    private suspend fun readMapOnce(u: RobotUnit): String? {
        ask(u, Read("getCachedMapInfo", null)).let { if (it is Outcome.Failed) return "map list: ${why(it)}" }
        if (u.noMap) return null
        val id = u.map.id ?: return "map list: none marked in use"
        val (outline, rooms) = coroutineScope {
            val outline = async { u.gate.withPermit { send(u, "getMajorMap", null) } }
            val sets = listOf("ar", "vw", "mw").map { async { u.gate.withPermit { send(u, "getMapSet", obj("mid" to id, "type" to it)) } } }
            launch { u.gate.withPermit { ask(u, position) } }
            if (u.isOut) followPath(u)
            outline.await() to sets.awaitAll().first()
        }
        // Shown in one go once every piece is here. A piece that is never answered must not hold it up for good.
        withTimeoutOrNull(20_000) { while (u.pending > 0) delay(50) }
        if (withTimeoutOrNull(3_000) { while (!u.map.drawable) delay(100); true } == true) return null
        return "map $id: " + listOf("outline" to outline, "rooms" to rooms).joinToString { (what, o) -> "$what ${if (o is Outcome.Failed) why(o) else "empty"}" }
    }

    /** Sends one command, applies any data in the answer, and tracks whether the robot is reachable. */
    private suspend fun send(u: RobotUnit, name: String, args: JsonElement?, onFault: ((IOException) -> Unit)? = null, onReply: ((JsonObject) -> Unit)? = null): Outcome {
        val reply = try { exchange(u, name, args).also { onReply?.invoke(it) } } catch (e: LoginRefused) { return Outcome.Failed(Outcome.Reason.NotSignedIn, "")
        } catch (e: IOException) { onFault?.invoke(e); return Outcome.Failed(if (online) Outcome.Reason.NoReply else Outcome.Reason.NoNetwork, "") }
        if (reply.text("ret") != "ok") {
            if (reply.num("errno") == 4200) { confirmOffline(u); return Outcome.Failed(Outcome.Reason.RobotOffline, "") }
            return Outcome.Failed(Outcome.Reason.NoReply, "")
        }
        val message = reply["resp"] as? JsonObject ?: return Outcome.Done
        heard(u, message)
        val body = message["body"] as? JsonObject ?: return Outcome.Done
        val code = body.num("code") ?: 0
        if (code == 30007 && name == "charge") return Outcome.Done // Already on the dock.
        if (code != 0) return Outcome.Failed(if (code == 20003 || code == 20011) Outcome.Reason.Unsupported else Outcome.Reason.Rejected, fault(code)?.message ?: body.text("msg") ?: "code $code")
        // "OK" with nothing in it means the robot doesn't know the question. Taking it as a yes showed features that don't exist.
        if (name.startsWith("get") && !body["data"].present()) return unsupported
        body["data"]?.let { runCatching { apply(u, name, it) }.onFailure { e -> unread(u, name, e) } }
        publish()
        return Outcome.Done
    }

    /** An answer this app couldn't make sense of. Nothing on screen shows it. */
    private fun unread(u: RobotUnit, name: String, e: Throwable) { log?.note("problem") { "${DebugLog.tag(u.device.did, u.device.clazz)} $name wasn't understood: ${e.stackTraceToString().lines().take(5).joinToString(" | ") { it.trim() }}" } }

    private suspend fun exchange(u: RobotUnit, name: String, args: JsonElement?): JsonObject {
        val who = token()
        val first = cloud!!.command(who, u.device, name, args)
        // errno 3 is "authentication error": the portal token died early. Renew once and repeat.
        return if (first.text("ret") != "ok" && first.num("errno") == 3) cloud!!.command(token(stale = who), u.device, name, args) else first
    }

    private fun heard(u: RobotUnit, message: JsonObject) {
        u.confirming?.cancel(); u.confirming = null
        val back = u.state.reach == Reach.Offline
        val firmware = (message["header"] as? JsonObject).text("fwVer")
        u.state = u.state.copy(reach = Reach.Online, lastHeardAt = clock(), firmware = firmware ?: u.state.firmware)
        if (back) scope.launch { readAll(u) }
    }

    /** One 4200 is not proof. Ask again after a pause; only a second 4200 shows the robot as offline. */
    private fun confirmOffline(u: RobotUnit) {
        if (u.confirming?.isActive == true || u.state.reach == Reach.Offline) return
        u.confirming = scope.launch {
            delay(3_000)
            val again = try { exchange(u, "getBattery", null) } catch (_: IOException) { return@launch } catch (_: LoginRefused) { return@launch }
            if (again.num("errno") == 4200) { u.state = u.state.copy(reach = Reach.Offline); publish() }
            else (again["resp"] as? JsonObject)?.let { u.confirming = null; heard(u, it); publish() }
        }
    }

    private var myId = ""

    private fun received(topic: String, bytes: ByteArray) {
        val part = topic.split('/')
        val message = runCatching { json.parseToJsonElement(bytes.decodeToString()) as JsonObject }.getOrNull() ?: return
        if (part.getOrNull(1) == "atr") {
            val u = units[part.getOrNull(3)] ?: return
            heard(u, message)
            val data = (message["body"] as? JsonObject)?.get("data")
            // Its position comes every second and would push everything else out.
            if (part[2] != "onPos") log?.note("live") { "${DebugLog.tag(u.device.did, u.device.clazz)} ${part[2]}${DebugLog.said(part[2], data ?: message["body"])}" }
            when (part[2]) {
                "10000" -> { u.numbered = true; (data as? JsonObject)?.let { runCatching { status(u, it) }.onFailure { e -> unread(u, part[2], e) } } }
                "30000" -> { u.numbered = true; (data as? JsonObject)?.let { runCatching { numberedMap(u, it) }.onFailure { e -> unread(u, part[2], e) } } }
                else -> data?.let { runCatching { apply(u, part[2], it) }.onFailure { e -> unread(u, part[2], e) } }
            }
            publish()
        } else if (part.getOrNull(1) == "p2p" && part.size > 10) {
            // Another phone or the official app changed something: re-read it once the robot agrees.
            // Our own commands are echoed too, and were already read back. Both kinds come from Ecovacs' server, so the sender doesn't tell them apart.
            if (part[9] == "q") { if (part[5] != myId && cloud?.isOwn(message["header"] as? JsonObject) != true) units[part[6]]?.let { if (it.requests.size > 50) it.requests.clear(); it.requests[part[10]] = part[2]; overheard(it, part[10], part[2], message["body"] as? JsonObject, false) } }
            else units[part[3]]?.let { u ->
                val name = u.requests.remove(part[10]) ?: return
                heard(u, message); overheard(u, part[10], name, message["body"] as? JsonObject, true); publish()
                if (name.startsWith("set") || name.startsWith("clean") || name == "charge" || u.numbered) scope.launch { reread(u, name) }
            }
        }
    }

    private suspend fun reread(u: RobotUnit, name: String) {
        if (u.numbered) { readStatus(u); return }
        when (name) {
            "clean", "clean_V2", "charge" -> { ask(u, stateReads[1]); ask(u, stateReads[2]) }
            "setMapSubSet", "setMapSet", "setMajorMap", "setCachedMapInfo" -> readMap(u)
            else -> { val get = "get" + name.removePrefix("set").removeSuffix("_V2"); probes.firstOrNull { it.name == get }?.let { ask(u, it) } }
        }
    }

    // ---- parsing ----

    /** Robots push "onBattery", "reportStats" and so on with the same data as "getBattery". */
    private fun applyMap(u: RobotUnit, topic: String, d: JsonObject) {
        when (topic) {
            "MajorMap" -> {
                val id = d.text("mid") ?: return
                if (id != u.map.id) return
                val sums = d.text("value").orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }
                u.map.outdated(sums).forEach { i -> piece(u, "getMinorMap", obj("mid" to id, "type" to "ol", "pieceIndex" to i)) }
            }
            "MinorMap" -> if (d.text("type") in listOf(null, "ol")) u.map.piece(d.num("pieceIndex") ?: return, d.text("pieceValue") ?: return)
            "MapSet" -> {
                val id = d.text("mid") ?: return
                if (id != u.map.id) return
                val type = d.text("type") ?: return
                if (type == "ar") u.roomSet = d.text("msid") ?: "0"
                val ids = (d["subsets"] as? JsonArray).orEmpty().mapNotNull { it.num("mssid") }
                when (type) { "ar" -> u.map.rooms(ids.toSet()); "vw" -> u.map.boundaries(BoundaryKind.NoGo, ids.toSet()); "mw" -> u.map.boundaries(BoundaryKind.NoMop, ids.toSet()) }
                ids.forEach { sub -> piece(u, "getMapSubSet", obj("mid" to id, "msid" to (d.text("msid") ?: "0"), "type" to type, "mssid" to sub.toString())) }
            }
            "MapSubSet" -> {
                val sub = d.num("mssid") ?: return
                val value = d.text("value") ?: return
                val shape = points(if (d.num("compress") == 1) inflate(value).decodeToString() else value)
                when (d.text("type")) {
                    "ar" -> {
                        val name = d.text("name")?.trim()?.ifEmpty { null } ?: roomNames.getOrNull(d.num("subtype") ?: d.num("subType") ?: 0) ?: "Room ${sub + 1}"
                        val care = care(d.text("cleanset")); if (care != null) u.has += Capability.RoomCare
                        u.map.rooms[sub] = RoomArea(sub, name, shape, care); u.has += Capability.Rooms
                    }
                    "vw" -> u.map.boundary(Boundary(sub, BoundaryKind.NoGo, shape))
                    "mw" -> u.map.boundary(Boundary(sub, BoundaryKind.NoMop, shape))
                }
            }
            "MapTrace" -> {
                val start = d.num("traceStart") ?: 0
                u.map.trace(start, d.text("traceValue").orEmpty())
                val next = start + 200
                if (next < (d.num("totalCount") ?: 0)) scope.launch { send(u, "getMapTrace", obj("pointCount" to 200, "traceStart" to next)) }
            }
        }
    }
    private fun piece(u: RobotUnit, name: String, args: JsonObject) {
        u.pending++
        scope.launch { try { u.gate.withPermit { send(u, name, args) } } finally { u.pending-- } }
    }

    private fun apply(u: RobotUnit, name: String, data: JsonElement) {
        val topic = name.replaceFirst(Regex("^(get|on|off|report)"), "").removeSuffix("_V2")
        if (topic == "LifeSpan") { parts(u, data as? JsonArray ?: return); return }
        if (topic == "QuickCommand") {
            // A push may be about one map only, so the whole list is read again. Answers are read where they were asked for.
            if (!name.startsWith("get")) { u.sceneTold = clock() to data; hear(u, "the robot announced", data); scope.launch { ask(u, probes.first { it.name == "getQuickCommand" }) } }
            return
        }
        if (topic == "Sched") { schedules(u, data); return }
        if (topic == "Error") {
            val codes = (data as? JsonObject)?.get("code") as? JsonArray ?: return
            u.state = u.state.copy(fault = codes.lastOrNull()?.jsonPrimitive?.intOrNull?.let(::fault)); return
        }
        val d = data as? JsonObject ?: return
        val s = u.state
        val set = s.settings
        fun settings(new: Settings) { u.state = u.state.copy(settings = new) }
        when (topic) {
            "Battery" -> u.state = s.copy(battery = d.num("value") ?: s.battery)
            "ChargeState" -> {
                val charging = d.on("isCharging")
                u.state = s.copy(charging = charging)
                // A robot can recharge half way through a clean, so ask rather than assume it finished.
                if (charging == true && name.startsWith("on") && u.isOut) scope.launch { ask(u, stateReads[1]) }
            }
            "CleanInfo" -> {
                val was = u.isOut; val mapped = u.isMapping; val before = u.cleaning
                u.cleaning = when (d.text("state")) {
                    "clean" -> when ((d["cleanState"] as? JsonObject).text("motionState")) { "pause" -> Activity.Paused; "goCharging" -> Activity.Returning; else -> Activity.Cleaning }
                    "washing" -> Activity.WashingMop
                    "goCharging" -> Activity.Returning
                    "idle" -> Activity.Idle
                    else -> u.cleaning
                }
                if (!u.isOut || u.cleaning == Activity.Returning) u.kind = null
                (d["cleanState"] as? JsonObject)?.let { c -> u.kind = c.text("type") ?: (c["content"] as? JsonObject)?.let { (it["subContent"] as? JsonObject).text("type") ?: it.text("type") } }
                if (u.isOut && !was) {
                    // A clean seen starting has a new path. One already under way may be the one kept from last time.
                    if (before != null) { u.map.clearTrace(); u.kept = u.kept?.copy(trace = emptyList()) }
                    u.pathRead = false; followPath(u); scope.launch { ask(u, position) }
                }
                if (mapped && !u.isMapping) scope.launch { readMap(u); publish() }
                follow(u, before, mapped)
                if (!u.isOut && was) scope.launch { stateReads.drop(2).forEach { ask(u, it) }; ask(u, probes.first { it.name == "getTotalStats" }) }
            }
            "StationState" -> u.station = if (d.num("state") != 1) null else when ((d["content"] as? JsonObject).num("type")) { 1 -> Activity.Emptying; 2 -> Activity.DryingMop; 3, 4 -> Activity.WashingMop; else -> null }
            "Stats" -> u.state = s.copy(job = Job(d.num("area"), d.num("time"), d.text("type")))
            "TotalStats" -> u.state = s.copy(totals = Totals(d.num("area") ?: return, d.text("time")?.toLongOrNull() ?: return, d.num("count") ?: return))
            "Speed" -> settings(set.copy(suction = suctions[d.num("speed")]))
            "WaterInfo" -> { settings(set.copy(water = Water.entries.getOrNull((d.num("amount") ?: 0) - 1) ?: set.water)); u.state = u.state.copy(mopAttached = d.on("enable")) }
            "WorkMode" -> settings(set.copy(workMode = WorkMode.entries.getOrNull(d.num("mode") ?: -1)))
            "CleanCount" -> settings(set.copy(passes = d.num("count")))
            "CustomAreaMode" -> settings(set.copy(depth = depths[d.num("sweepMode")]))
            "BorderSpin" -> settings(set.copy(edgeDeepClean = d.on("enable")))
            "CleanPreference" -> settings(set.copy(roomPreferences = d.on("enable")))
            "MultiMapState" -> settings(set.copy(multiMap = d.on("enable")))
            "BreakPoint" -> settings(set.copy(continuousCleaning = d.on("enable")))
            "CarpertPressure" -> settings(set.copy(carpetBoost = d.on("enable")))
            "TrueDetect" -> settings(set.copy(obstacleDetection = d.on("enable")))
            "ChildLock" -> settings(set.copy(childLock = d.on("on")))
            "VoiceAssistantState" -> settings(set.copy(voiceAssistant = d.on("enable") ?: d.on("state")))
            "VoiceSimple" -> settings(set.copy(voiceReports = d.on("on")))
            "Volume" -> settings(set.copy(volume = d.num("volume"), volumeMax = d.num("total")))
            "AutoEmpty" -> settings(set.copy(autoEmpty = d.on("enable")))
            "WashInfo" -> {
                // Only the T20 family is known to mean hot water by this.
                val hot = d.on("mode").takeIf { u.device.clazz == T20 }
                if (hot != null) u.has += Capability.HotWash
                settings(set.copy(washIntervalMinutes = d.num("interval") ?: set.washIntervalMinutes, hotWash = hot ?: set.hotWash))
            }
            "CarpetInfo" -> settings(set.copy(carpet = Carpet.entries.getOrNull(d.num("mode") ?: -1)))
            "Voice" -> u.state = s.copy(voice = voice(d, s.voice))
            "DryingDuration" -> settings(set.copy(dryingHours = d.num("duration")?.let { if (it >= 60) it / 60 else it })).also { minutes[u.device.did] = (d.num("duration") ?: 0) >= 60 }
            "Block" -> settings(set.copy(doNotDisturb = d.on("enable")?.let { QuietHours(it, d.text("start") ?: "22:00", d.text("end") ?: "07:00") }))
            "Ota" -> {
                val update = update(d)
                settings(set.copy(autoUpdate = d.on("autoSwitch") ?: set.autoUpdate))
                u.state = u.state.copy(update = update, firmware = d.text("cver") ?: d.text("ver")?.takeIf { update == null || update.stage == Update.Stage.Done } ?: u.state.firmware)
            }
            "NetInfo" -> u.state = s.copy(network = Network(d.text("ip"), d.text("ssid"), d.num("rssi")))
            "Pos" -> {
                pose(d["chargePos"])?.let { u.map.dock = it }
                pose(d["deebotPos"])?.let { u.map.robot = it; if (u.isOut) { u.map.step(it); if (clock() - u.keptAt > 60_000 && u.keeping?.isActive != true) keepMap(u) } }
            }
            "CachedMapInfo" -> {
                val listed = (d["info"] as? JsonArray ?: return).filter { (it.text("mid") ?: "0") != "0" }
                // Robots do mark the map they are using as unfinished. Only while drawing a new one is that a reason to skip it.
                val all = listed.filter { it.num("built") != 0 || it.num("using") == 1 && !u.isMapping }
                u.noMap = listed.isEmpty()
                val before = u.map.id
                val current = all.firstOrNull { it.num("using") == 1 }
                // With none marked, show the one last chosen by hand, or the only one there is.
                val shown = current ?: if (u.map.id == null) all.firstOrNull { it.num("userUsing") == 1 } ?: all.singleOrNull() else null
                if (shown != null || listed.isEmpty()) { u.map.use(shown.text("mid")); u.map.rotation = shown.num("angle") ?: 0 }
                u.mapSlots = all.mapNotNull { m -> m.num("index")?.let { m.text("mid").orEmpty() to it } }.toMap()
                u.map.maps = all.mapIndexed { i, it -> SavedMap(it.text("mid").orEmpty(), it.text("name")?.ifBlank { null } ?: "Map ${i + 1}", it === current, all.size > 3 && it.num("index") == 3) }
                // A push says which map is in use now, but not what is on it.
                if (name.startsWith("on") && u.map.id != before) scope.launch { readMap(u); publish() }
                if (current != null) u.has += setOf(Capability.Zones, Capability.EditBoundaries)
            }
            else -> applyMap(u, topic, d)
        }
    }
    /** Robots whose drying time is counted in minutes instead of hours. */
    private val minutes = HashMap<String, Boolean>()

    private fun pose(e: JsonElement?): Pose? {
        val p = (e as? JsonArray)?.firstOrNull() ?: e as? JsonObject ?: return null
        if (p.num("invalid") == 1) return null
        return Pose(p.text("x")?.toFloatOrNull() ?: return null, p.text("y")?.toFloatOrNull() ?: return null, p.text("a")?.toFloatOrNull() ?: 0f)
    }

    private fun parts(u: RobotUnit, list: JsonArray) {
        val fresh = list.mapNotNull {
            val part = partNames.entries.firstOrNull { p -> p.value == it.text("type") }?.key ?: return@mapNotNull null
            if (part == Part.DustBag && Capability.EmptyDustbin in u.missing) return@mapNotNull null // The bag sits in the station.
            val left = it.num("left") ?: return@mapNotNull null
            val total = it.num("total")?.takeIf { t -> t > 0 } ?: return@mapNotNull null
            Consumable(part, (left * 100f / total).roundToInt().coerceIn(0, 100), left)
        }
        u.state = u.state.copy(consumables = (u.state.consumables.filter { old -> fresh.none { it.part == old.part } } + fresh).sortedBy { it.part })
    }

    /** Progress is told without repeating which voice is in use. */
    private fun voice(d: JsonObject, was: Voice?): Voice {
        val e = (d["downloads"] as? JsonArray)?.firstOrNull()
        val stage = when (e.text("status")) { "dl" -> Download.Stage.Running; "dld" -> Download.Stage.Done; "error" -> Download.Stage.Failed; else -> null }
        return Voice(d.text("vid") ?: was?.id, d.text("type") ?: was?.language, d.on("enable") ?: was?.on ?: true, stage?.let { Download(e.text("vid"), it, e.num("progress")) })
    }

    private fun update(d: JsonObject): Update? = when (d.text("status")?.lowercase()) {
        // The official app takes a full download as the start of installing.
        "downloading" -> if ((d.num("progress") ?: 0) >= 100) Update(Update.Stage.Installing, null) else Update(Update.Stage.Downloading, d.num("progress"))
        "upgrading" -> Update(Update.Stage.Installing, null)
        "done" -> if ((d.num("result") ?: 0) == 0) Update(Update.Stage.Done, null) else Update(Update.Stage.Failed, null)
        "failed" -> Update(Update.Stage.Failed, null)
        else -> null
    }

    private fun schedules(u: RobotUnit, data: JsonElement) {
        val list = data as? JsonArray ?: (data as? JsonObject)?.let { it["schedules"] ?: it["list"] } as? JsonArray ?: return
        u.rawSchedules.clear()
        list.filterIsInstance<JsonObject>().forEach { raw -> raw.text("sid")?.let { u.rawSchedules[it] = raw } }
        u.state = u.state.copy(schedules = list.mapNotNull { e ->
            // A single run may come without its row of noughts. Leaving it out would look as if it had never been saved.
            val repeat = e.text("repeat").orEmpty().let { if (it.all { c -> c == '0' }) "0000000" else it }.takeIf { it.length == 7 } ?: return@mapNotNull null
            val what = ((e as JsonObject)["content"] as? JsonObject).text("jsonStr")?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }
            val inner = (what as? JsonObject)?.get("content") as? JsonObject // Only the newer form nests it.
            val rooms = if ((inner ?: what).text("type") == "spotArea") (if (inner != null) inner.text("value") else what.text("content")).orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() } else emptyList()
            val kind = (inner ?: what).text("type").orEmpty()
            // One that doesn't say what it cleans is not a whole home.
            val other = if (kind == "auto" || kind == "spotArea") null else OtherClean(kind, if (inner != null) inner.text("value") else what.text("content"), (inner ?: what).text("name"))
            // The robot's string starts on Sunday.
            Schedule(e.text("sid").orEmpty(), e.on("enable") ?: false, e.num("hour") ?: 0, e.num("minute") ?: 0, (1..7).map { repeat[it % 7] == '1' }, rooms, e.text("mid")?.ifEmpty { null }, other, e.num("state") ?: 0)
        }, schedulesRaw = data.toString())
    }

    /** The kept map until the robot's own is whole, so the screen never goes back to a half-drawn one. */
    private fun RobotUnit.shown(): FloorMap? {
        val old = kept?.takeIf { !noMap && (map.id == null || map.id == it.id) }
        val path = if (old != null && !pathRead && old.trace.size > map.steps) old.trace else null
        val now = if (fresh || old == null) map.snapshot() else null
        if (now != null) return if (path != null) now.copy(trace = path) else now
        return old?.copy(dock = map.dock ?: old.dock, robot = map.robot, trace = path ?: map.path(), remembered = true)
    }

    private fun activity(u: RobotUnit) = u.state.let { s -> when {
        u.isOut -> u.cleaning
        u.station != null -> u.station
        s.charging == true -> if (s.battery == 100) Activity.Docked else Activity.Charging
        s.fault != null -> Activity.Error
        else -> u.cleaning
    } }

    private fun publish() {
        robots.value = units.values.map { u ->
            val s = u.state
            val activity = activity(u)
            Robot(RobotId(u.device.did), u.device.name, u.device.model, u.device.clazz, u.has.toSet(), s.copy(activity = activity, maps = u.map.maps, mapping = u.isMapping), u.shown(), u.device.photo, u.model.suctions, u.model.waters, u.model.modes, u.asked,
                // Only the T20 family is known to have the quick one.
                if (Capability.CleanDepth !in u.has) emptyList() else Depth.entries.filter { it != Depth.Quick || u.device.clazz == T20 || s.settings.depth == Depth.Quick },
                u.lastSeen.takeIf { activity == null })
        }
    }

    // ---- control ----

    override suspend fun snapshot(): String = on {
        val s = session.value
        "Account: ${s.javaClass.simpleName}${(s as? Session.SignedIn)?.let { ", ${it.country}" } ?: ""}. Link: ${link.value.javaClass.simpleName}. Live updates: ${if (live?.connected == true) "on" else "off"}.\n" +
            robots.value.joinToString("\n") { r -> units[r.id.did]?.let { u -> describe(r, u) }.orEmpty() }
    }
    private fun describe(r: Robot, u: RobotUnit) = listOf(
        "${DebugLog.tag(r.id.did, r.deviceClass)} \"${r.name}\", ${r.model}, firmware ${r.state.firmware}, layout ${u.device.layout}",
        "can: ${r.capabilities.sortedBy { it.name }.joinToString()}",
        "said no to: ${u.absent.joinToString { it.name }}",
        "now: ${r.state.reach}, ${r.state.activity}, battery ${r.state.battery}, charging ${r.state.charging}, fault ${r.state.fault}, map unread ${r.state.mapUnread}",
        "settings: ${r.state.settings}",
        "maps: ${r.state.maps}",
        "rooms: ${r.map?.rooms.orEmpty().joinToString { "${it.id} ${it.name}" }}",
        "schedules: ${r.state.schedulesRaw ?: r.state.schedulesUnread}",
        "last schedule sent: ${r.state.scheduleSent}",
        "scenarios: ${r.state.scenariosRaw}",
        "scenarios overheard: ${r.state.scenariosHeard}",
    ).joinToString("\n  ")

    override suspend fun refresh(robot: RobotId): Unit = on { units[robot.did]?.let { readAll(it); it.reading?.join() } }

    override suspend fun clean(robot: RobotId, plan: CleanPlan): Outcome = with(robot, plan) { u ->
        if (u.numbered) return@with cleanNumbered(u, plan)
        val have = u.state.settings
        if (plan.selection is Selection.Zones && plan.selection.zones.size > 1 && Capability.SeveralZones !in u.has) return@with unsupported
        val zones = (plan.selection as? Selection.Zones)?.zones
        // Settings are read after the map, so the number of passes may not be known yet.
        if (plan.selection == Selection.WholeHome && plan.passes != null && Capability.CleanCount in u.has && u.state.settings.passes == null) ask(u, probes.first { it.name == "getCleanCount" })
        val steps = listOfNotNull(
            plan.workMode?.takeIf { it != have.workMode }?.let(Change::SetWorkMode),
            plan.depth?.takeIf { it != have.depth }?.let(Change::SetDepth),
            plan.suction?.takeIf { it != have.suction }?.let(Change::SetSuction),
            plan.water?.takeIf { it != have.water }?.let(Change::SetWater),
            plan.passes?.takeIf { plan.selection == Selection.WholeHome && Capability.CleanCount in u.has && it != u.state.settings.passes }?.let(Change::SetPasses),
            // Always sent when asked for: a stale "already on" here is exactly what must not happen.
            plan.edgeDeepClean?.let(Change::SetEdgeDeepClean),
        )
        for (step in steps) apply(u, step).let { if (it is Outcome.Failed) return@with it }
        val result = when (val what = plan.selection) {
            Selection.WholeHome -> if (u.v2) send(u, "clean_V2", v2("start", "auto")) else send(u, "clean", obj("act" to "start", "type" to "auto"))
            Selection.Housekeeper -> if (u.device.clazz == T20) send(u, "clean_V2", v2("start", "entrust")) else if (Capability.Housekeeper in u.has) tryKind(u, "entrust", Capability.Housekeeper, "Housekeeper", v2("start", "entrust")) else unsupported
            is Selection.Rooms -> if (u.v2) send(u, "clean_V2", v2("start", "spotArea", obj("value" to what.ids.joinToString(","), "count" to (plan.passes ?: 1)))) else send(u, "clean", obj("act" to "start", "type" to "spotArea", "content" to what.ids.joinToString(","), "count" to (plan.passes ?: 1)))
            is Selection.Zones -> {
                val corners = zones!!.map { z -> listOf(z.left, z.top, z.right, z.bottom).joinToString(",") { it.roundToInt().toString() } }
                // Cleaned in this order. The official app also ends the last one with a semicolon.
                val value = corners.singleOrNull() ?: corners.joinToString("") { "$it;" }
                if (zones.isEmpty() || zones.size > 1 && Capability.SeveralZones !in u.has) unsupported
                else if (u.v2) send(u, "clean_V2", v2("start", "customArea", obj("value" to value, "count" to (plan.passes ?: 1))))
                else send(u, "clean", obj("act" to "start", "type" to "customArea", "content" to value, "count" to (plan.passes ?: 1)))
            }
            // The number has to go as text: robots refuse it as a number.
            is Selection.Saved -> if (Capability.SavedScenarios !in u.has) unsupported else send(u, "clean_V2", obj("act" to "start", "content" to obj("type" to "qcClean", "value" to what.scenario.id)))
        }
        if (result is Outcome.Done) ask(u, stateReads[1])
        result
    }

    /** For a model that may not have it: a robot can say OK and do nothing, or start an ordinary clean instead. */
    private suspend fun tryKind(u: RobotUnit, kind: String, needs: Capability, name: String, command: JsonObject): Outcome {
        fun without(why: String): Outcome { u.refused += needs; u.has -= needs; publish(); return Outcome.Failed(Outcome.Reason.Rejected, why) }
        u.kind = null
        val sent = send(u, "clean_V2", command)
        if (sent is Outcome.Failed && sent.reason != Outcome.Reason.Unsupported && sent.reason != Outcome.Reason.Rejected) return sent
        if (sent is Outcome.Done) repeat(6) {
            ask(u, stateReads[1])
            if (u.isOut && u.kind == kind) return sent
            if (u.isOut && u.kind != null) return without("it doesn't have $name and started an ordinary clean instead.")
            delay(1_000)
        }
        if (u.isOut) return sent // It is out but doesn't say what for.
        // A fault or a flat battery is refused too, and says nothing about the feature.
        if (sent is Outcome.Failed && sent.reason == Outcome.Reason.Rejected) return sent
        return without("it didn't start $name. This model may not have it.")
    }

    /** Never sent while a saved map could be lost: a robot that keeps one map may overwrite it with the new one. */
    private suspend fun quickMap(u: RobotUnit): Outcome {
        fun no(why: String) = Outcome.Failed(Outcome.Reason.Rejected, why)
        if (u.isOut) return no("it's busy. Send it back to the dock first.")
        val listed = ask(u, Read("getCachedMapInfo", null))
        if (listed is Outcome.Failed && listed.reason != Outcome.Reason.Unsupported) return listed
        if (u.map.maps.any { it.temporary }) return no("it already holds a temporary map. Keep or delete that one first.")
        if (u.map.maps.isNotEmpty() && u.state.settings.multiMap != true) {
            val kept = set(u, "MultiMapState", obj("enable" to 1)) { it.multiMap == true }
            if (kept is Outcome.Failed) return no("it couldn't be set to keep more than one map, so nothing was started and your map is safe.")
        }
        val result = tryKind(u, QUICK_MAP, Capability.QuickMap, "quick mapping", obj("act" to "start", "content" to obj("type" to QUICK_MAP)))
        // Nobody asked for the ordinary clean it started instead.
        if (result is Outcome.Failed && u.isOut) send(u, "charge", obj("act" to "go"))
        return result
    }

    /** Starts an update only from the dock with half a battery, which is what the official app tells people to have. */
    private suspend fun updateFirmware(u: RobotUnit): Outcome {
        fun no(why: String) = Outcome.Failed(Outcome.Reason.Rejected, why)
        for (read in stateReads.take(3)) ask(u, read).let { if (it is Outcome.Failed) return it }
        if (u.isOut || u.state.charging != true) return no("it has to be charging on its dock first.")
        if ((u.state.battery ?: 0) < 50) return no("its battery is at ${u.state.battery ?: 0}%. It needs at least 50%.")
        send(u, "ota", obj("act" to "start")).let { if (it is Outcome.Failed) return it }
        val ota = probes.first { it.name == "getOta" }
        // "Done" and "failed" may still be about the update before this one.
        repeat(8) { ask(u, ota); if (u.updating) return Outcome.Done; delay(1_500) }
        return no("the update didn't start.")
    }

    override suspend fun firmware(robot: RobotId): Result<Firmware> = fromEcovacs(robot) { u ->
        val now = u.state.firmware ?: throw IOException("The robot hasn't said which version it has.")
        val r = cloud!!.firmware(token(), u.device, now)
        // -1 is how Ecovacs says there is nothing newer.
        val new = r.text("version")?.takeIf { r.num("code") != -1 }
        if (new == null && r.num("code") !in listOf(-1, 0)) throw IOException(r.text("error") ?: r.text("msg") ?: "Unexpected reply")
        val notes = (r["fw0"] as? JsonObject).text("changeLog")?.let { runCatching { java.util.Base64.getMimeDecoder().decode(it).decodeToString().trim() }.getOrNull() }
        Firmware(new?.takeIf { it != now }, notes?.ifEmpty { null })
    }

    // ---- voices ----

    override suspend fun voiceLanguages(robot: RobotId): Result<List<VoiceLanguage>> = fromEcovacs(robot) { u ->
        cloud!!.voiceLanguages(token(), u.device).mapNotNull { e -> e.text("voiceLang")?.let { VoiceLanguage(it, e.text("languageName")?.ifBlank { null } ?: it) } }
    }

    override suspend fun voices(robot: RobotId, language: String): Result<List<VoicePack>> = fromEcovacs(robot) { u ->
        cloud!!.voices(token(), u.device, language).mapNotNull { e ->
            VoicePack(e.text("id") ?: return@mapNotNull null, language, e.text("name")?.ifBlank { null } ?: "Voice", e.text("desc")?.ifBlank { null },
                e.text("voiceUrl")?.ifBlank { null } ?: return@mapNotNull null, e.text("voiceMd5").orEmpty(), e.num("voiceSize") ?: 0, e.text("sampleVoiceUrl")?.ifBlank { null })
        }
    }

    override suspend fun voiceSample(pack: VoicePack): ByteArray? = on {
        val url = pack.sample ?: return@on null
        try { cloud?.picture(token(), url) } catch (_: IOException) { null } catch (_: LoginRefused) { null }
    }

    /** The robot downloads it by itself, so leaving this screen doesn't stop it. */
    private suspend fun useVoice(u: RobotUnit, pack: VoicePack): Outcome {
        fun no(why: String) = Outcome.Failed(Outcome.Reason.Rejected, why)
        val read = probes.first { it.name == "getVoice" }
        send(u, "setVoice", obj("enable" to if (u.state.voice?.on != false) 1 else 0, "md5" to pack.md5, "size" to pack.bytes.toString(), "type" to pack.language, "url" to pack.url, "vid" to pack.id))
            .let { if (it is Outcome.Failed) return it }
        var begun = false
        for (attempt in 0 until 120) {
            ask(u, read)
            val v = u.state.voice; val d = v?.download?.takeIf { it.voiceId == null || it.voiceId == pack.id }
            if (d?.stage == Download.Stage.Running) begun = true
            if (d?.stage == Download.Stage.Failed) return no("the voice didn't download.")
            // It may name the new voice a moment before it starts to fetch it.
            if (v?.id == pack.id && d?.stage != Download.Stage.Running && (begun || d?.stage == Download.Stage.Done || attempt >= 3)) return Outcome.Done
            if (!begun && attempt >= 10) return no("it kept its previous voice.")
            delay(1_500)
        }
        return no("the voice is still downloading. Check again later.")
    }

    /** For questions Ecovacs answers rather than the robot. */
    private suspend fun <T> fromEcovacs(robot: RobotId, ask: suspend (RobotUnit) -> T): Result<T> = on {
        val u = units[robot.did] ?: return@on Result.failure(IOException("Unknown robot"))
        try { Result.success(ask(u)) } catch (e: IOException) { Result.failure(e) } catch (e: LoginRefused) { Result.failure(e) }
    }

    /** Changes the list of saved maps and waits until the robot reports it changed. */
    private suspend fun savedMaps(u: RobotUnit, name: String, args: JsonObject, confirmed: (List<SavedMap>) -> Boolean): Outcome {
        send(u, name, args).let { if (it is Outcome.Failed) return it }
        repeat(8) {
            if (it > 0) delay(600)
            if (ask(u, Read("getCachedMapInfo", null)) is Outcome.Done && confirmed(u.map.maps)) { readMap(u); publish(); return Outcome.Done }
        }
        return Outcome.Failed(Outcome.Reason.Rejected, "the maps didn't change.")
    }

    override suspend fun goTo(robot: RobotId, point: Point): Outcome = with(robot, point) { u ->
        if (Capability.GoToPoint !in u.has) return@with unsupported
        send(u, "clean_V2", v2("start", "mapPoint", obj("total" to 0, "donotClean" to 0, "count" to 0, "value" to "${point.x.roundToInt()},${point.y.roundToInt()}"))).also { ask(u, stateReads[1]) }
    }

    override suspend fun act(robot: RobotId, action: Action): Outcome = with(robot, action) { u ->
        if (u.numbered) return@with actNumbered(u, action)
        fun clean(act: String) = if (u.v2) "clean_V2" to v2(act, "") else "clean" to obj("act" to act)
        val needs = when (action) {
            Action.EmptyDustbin -> Capability.EmptyDustbin
            Action.WashMop, Action.StopWashMop -> Capability.WashMop
            Action.DryMop, Action.StopDryMop -> Capability.DryMop
            Action.QuickMap -> Capability.QuickMap
            Action.UpdateFirmware -> Capability.UpdateFirmware
            else -> null
        }
        val station = needs != null && action != Action.QuickMap && action != Action.UpdateFirmware
        if (needs != null && needs !in u.has) return@with unsupported
        val result = when (action) {
            Action.Pause -> clean("pause").let { send(u, it.first, it.second) }
            Action.Resume -> clean("resume").let { send(u, it.first, it.second) }
            Action.Stop -> clean("stop").let { send(u, it.first, it.second) }
            Action.Dock -> send(u, "charge", obj("act" to "go"))
            Action.Locate -> send(u, "playSound", obj("count" to 1, "sid" to 30))
            Action.Relocate -> send(u, "setRelocationState", obj("mode" to "manu"))
            Action.QuickMap -> quickMap(u)
            Action.UpdateFirmware -> return@with updateFirmware(u)
            Action.EmptyDustbin -> send(u, "stationAction", obj("act" to 1, "type" to 1))
            Action.DryMop -> send(u, "stationAction", obj("act" to 1, "type" to 2))
            Action.StopDryMop -> send(u, "stationAction", obj("act" to 4, "type" to 2))
            Action.WashMop -> send(u, "clean_V2", v2("start", "washing"))
            Action.StopWashMop -> send(u, "clean_V2", v2("stop", "washing"))
        }
        if (result is Outcome.Done && action != Action.Locate) { ask(u, stateReads[1]); ask(u, stateReads[2]); if (station) ask(u, probes[0]) }
        result
    }

    override suspend fun change(robot: RobotId, change: Change): Outcome = with(robot, change) { u -> if (u.numbered) changeNumbered(u, change) else apply(u, change) }

    // ---- past cleans ----

    private fun Activity?.working() = this == Activity.Cleaning || this == Activity.Paused

    /** Notices a clean beginning and ending. */
    private fun follow(u: RobotUnit, before: Activity?, mapping: Boolean = false) {
        // A recharge halfway is part of the same clean, so only leaving the dock starts another.
        if (u.isOut && (before == null || before == Activity.Idle)) u.began = if (before == null) null else clock()
        if (!before.working() || u.cleaning.working() || mapping || cleans == null) return
        val job = u.state.job; val end = clock()
        scope.launch {
            // Live updates can miss a few steps; the robot still has the whole path.
            if (u.numbered) u.map.id?.let { readTrace(u, it) } else readPath(u)
            keep(u, job, u.began ?: (end - (job?.seconds ?: 0) * 1000L).also { u.began = it }, exact = true)
        }
    }

    /** The last path a docked robot still holds, from a clean that ended while this app wasn't there to see it. */
    private suspend fun missed(u: RobotUnit) {
        if (cleans == null || u.cleaning != Activity.Idle) return
        if (readTrace(u, u.map.id ?: return) && !withContext(Dispatchers.IO) { cleans.has(u.device.did, traceName(u) ?: return@withContext true) }) keep(u, u.state.job, clock(), exact = false)
    }

    private fun traceName(u: RobotUnit) = u.map.traceId?.ifEmpty { null }?.let { "trace-${u.map.id}-$it" }

    private suspend fun readTrace(u: RobotUnit, map: String): Boolean {
        val t = number(u, Topic.MAP, obj("mapId" to map, "fields" to listOf("mapTraceData"))).second?.get("mapTraceData") as? JsonObject ?: return false
        val steps = runCatching { numberedTrace(t) }.getOrNull() ?: return false
        if ((t.num("start") ?: 0) != 0 || steps.size < u.map.steps || steps.isEmpty()) return false
        u.map.traceId = t.text("traceId"); u.map.follow(0, steps)
        return true
    }

    /** One reading at a time, on its own so nothing else waits for it. */
    private fun followPath(u: RobotUnit) { if (u.pathing?.isActive != true) u.pathing = scope.launch { readPath(u) } }

    /**
     * The same for robots that hand their path over in pages. The first says how many there are, and the rest are
     * asked for together. What has arrived without gaps is shown meanwhile.
     */
    private suspend fun readPath(u: RobotUnit) {
        suspend fun page(n: Int): Pair<List<Point>, Int?>? {
            repeat(2) {
                val reply = try { u.pathGate.withPermit { u.gate.withPermit { exchange(u, "getMapTrace", obj("pointCount" to PAGE, "traceStart" to n * PAGE)) } } } catch (_: IOException) { null } catch (_: LoginRefused) { return null }
                val d = ((reply?.get("resp") as? JsonObject)?.get("body") as? JsonObject)?.get("data") as? JsonObject
                if (d != null) runCatching { tracePoints(d.text("traceValue").orEmpty()) }.getOrNull()?.let { return it to d.num("totalCount") }
            }
            return null
        }
        val (first, total) = page(0) ?: return
        // Another clean has begun since the path on screen was kept.
        u.kept?.let { if (it.trace.take(5) != first.take(minOf(5, it.trace.size))) u.kept = it.copy(trace = emptyList()) }
        val pages = arrayOfNulls<List<Point>>((((total ?: return) + PAGE - 1) / PAGE).coerceIn(1, 100))
        fun show() { val ready = pages.takeWhile { it != null }.flatMap { it!! }; if (ready.size > u.map.steps) { u.map.follow(0, ready); publish() } }
        pages[0] = first; show()
        coroutineScope { for (n in 1 until pages.size) launch { pages[n] = page(n)?.first; show() } }
        if (pages.any { it == null }) return
        u.pathRead = true; publish()
        if (u.isOut) keepMap(u)
    }

    private suspend fun keep(u: RobotUnit, job: Job?, startedAt: Long, exact: Boolean) {
        val map = u.map.snapshot() ?: return
        if (map.trace.size < 5) return // It never got going.
        val record = CleaningRecord((if (u.numbered) traceName(u) else null) ?: "clean-$startedAt", startedAt, job?.seconds ?: 0, job?.areaM2 ?: 0, null, null, true, exact)
        withContext(Dispatchers.IO) { runCatching { cleans?.save(u.device.did, record, map) } }
    }

    override suspend fun cleanMap(robot: RobotId, record: CleaningRecord): FloorMap? =
        if (record.hasMap) withContext(Dispatchers.IO) { cleans?.map(robot.did, record.id) } else null

    override suspend fun cleanPicture(record: CleaningRecord): ByteArray? = on {
        val url = record.imageUrl ?: return@on null
        try { cloud?.picture(token(), url) } catch (_: IOException) { null } catch (_: LoginRefused) { null }
    }

    // ---- the NEO 2.0 family ----

    /** Sends one numbered message. The data is null when the robot only acknowledged it. */
    private suspend fun number(u: RobotUnit, topic: String, data: JsonObject): Pair<Outcome, JsonObject?> {
        val reply = try { cloud!!.numbered(token(), u.device, topic, data) } catch (_: LoginRefused) { return Outcome.Failed(Outcome.Reason.NotSignedIn, "") to null
        } catch (_: IOException) { return Outcome.Failed(if (online) Outcome.Reason.NoReply else Outcome.Reason.NoNetwork, "") to null }
        val body = reply["body"] as? JsonObject ?: return Outcome.Done to null
        val code = body.num("code") ?: 0
        if (code != 0) return Outcome.Failed(Outcome.Reason.Rejected, body.text("msg") ?: "code $code") to null
        return Outcome.Done to (body["data"] as? JsonObject)?.takeIf { it.isNotEmpty() }
    }

    private suspend fun readStatus(u: RobotUnit): Outcome {
        repeat(3) { attempt ->
            // The first question after connecting often comes back empty.
            if (attempt > 0) delay(1_000)
            val (result, data) = number(u, Topic.STATUS, obj("fields" to statusFields))
            if (data != null) {
                u.state = u.state.copy(reach = Reach.Online, lastHeardAt = clock())
                u.seen.remove("status") // Older than what was just read.
                status(u, data); publish()
                return Outcome.Done
            }
            if ((result as? Outcome.Failed)?.reason in listOf(Outcome.Reason.NotSignedIn, Outcome.Reason.NoNetwork)) return result
        }
        // It went quiet. Ecovacs' own list says whether that means offline.
        val there = try { cloud!!.devices(token()).firstOrNull { it.did == u.device.did }?.online } catch (_: IOException) { null } catch (_: LoginRefused) { null }
        if (there == false) { u.state = u.state.copy(reach = Reach.Offline); publish(); return Outcome.Failed(Outcome.Reason.RobotOffline, "") }
        return Outcome.Failed(Outcome.Reason.NoReply, "")
    }

    private fun status(u: RobotUnit, d: JsonObject) {
        if ("status" in d) u.seen.remove("workMode")
        u.seen += d.filterValues { it.present() }
        val was = u.cleaning; val wasOut = u.isOut
        numberedActivity(u.seen)?.let { u.cleaning = it }
        if (u.isOut && !wasOut) u.map.clearTrace()
        val s = u.state
        val set = s.settings
        val info = d["deviceInfo"]
        val parts = (d["consumables"] as? JsonArray).orEmpty().mapNotNull { e ->
            val part = numberedParts.entries.firstOrNull { it.value == e.text("type") }?.key ?: return@mapNotNull null
            val left = e.num("left") ?: return@mapNotNull null
            val total = e.num("total")?.takeIf { it > 0 } ?: return@mapNotNull null
            Consumable(part, (left * 100f / total).roundToInt().coerceIn(0, 100), left)
        }.sortedBy { it.part }
        u.state = s.copy(
            battery = d.num("battery") ?: s.battery,
            charging = d.on("chargeStatus") ?: s.charging,
            fault = if ("error" !in d) s.fault else numberedFault(d["error"])?.let { Fault(it, "The robot reports problem $it. Check it for a blockage") },
            job = if ("cleanArea" in d || "cleanTime" in d) Job(d.num("cleanArea") ?: s.job?.areaM2, d.num("cleanTime")?.times(60) ?: s.job?.seconds, null) else s.job,
            totals = d.num("cleanAreaTotal")?.let { Totals(it, (d.num("cleanTimeTotal") ?: 0) * 60L, d.num("cleanCountTotal") ?: 0) } ?: s.totals,
            consumables = parts.ifEmpty { s.consumables },
            network = info.text("ip")?.let { Network(it, info.text("ssid"), info.num("rssi")) } ?: s.network,
            firmware = info.text("fwVersion") ?: s.firmware,
            mopAttached = d.text("mopState")?.let { it == "installed" } ?: s.mopAttached,
            settings = set.copy(
                suction = fans[d.text("fanMode")] ?: set.suction, water = flows[d.text("waterMode")] ?: set.water,
                childLock = d.on("childLock") ?: set.childLock, continuousCleaning = d.on("breakCleanSwitch") ?: set.continuousCleaning,
                carpetBoost = d.on("autoBoost") ?: set.carpetBoost, volume = d.num("volume") ?: set.volume, volumeMax = 10,
                doNotDisturb = d.on("disturbSwitch")?.let { QuietHours(it, null, null) } ?: set.doNotDisturb,
            ),
        )
        mapOf(
            "fanMode" to Capability.Suction, "waterMode" to Capability.Water, "childLock" to Capability.ChildLock, "breakCleanSwitch" to Capability.ContinuousCleaning,
            "autoBoost" to Capability.CarpetBoost, "volume" to Capability.Volume, "disturbSwitch" to Capability.DoNotDisturb, "consumables" to Capability.Consumables,
            "cleanAreaTotal" to Capability.Totals, "deviceInfo" to Capability.Network,
        ).forEach { (field, proves) -> if (d[field].present()) u.has += proves }
        u.has += Capability.Locate
        if (cleans != null) u.has += Capability.History
        follow(u, was)
    }

    private suspend fun readNumberedMap(u: RobotUnit) = untilMapped(u) { readNumberedMapOnce(u) }

    private suspend fun readNumberedMapOnce(u: RobotUnit, status: kotlinx.coroutines.Job? = null): String? {
        val (result, data) = number(u, Topic.MAP, obj("fields" to listOf("mapInfos")))
        val maps = data?.get("mapInfos") as? JsonArray ?: return "map list: ${if (result is Outcome.Failed) why(result) else "empty answer"}"
        u.noMap = maps.isEmpty()
        if (u.noMap) return null
        val current = maps.firstOrNull { it.num("status") == 1 } ?: maps.singleOrNull() ?: return "map list: none marked in use"
        val id = current.text("mapId") ?: return "map list: no number"
        u.map.use(id)
        u.map.rotation = current.num("angle") ?: 0
        u.map.maps = maps.mapIndexed { i, it -> SavedMap(it.text("mapId").orEmpty(), it.text("name")?.ifBlank { null } ?: "Map ${i + 1}", it === current) }
        val (drawn, content) = number(u, Topic.MAP, obj("mapId" to id, "fields" to listOf("mapData", "areas", "pos")))
        content?.let { runCatching { numberedMap(u, it) } }
        // Whether there is a path to fetch depends on what it is doing. The map itself needn't wait for that.
        if (u.map.drawable) { u.fresh = true; publish() }
        status?.join()
        if (u.isOut) number(u, Topic.MAP, obj("mapId" to id, "fields" to listOf("mapTraceData"))).second?.let { runCatching { numberedMap(u, it) }; u.pathRead = true }
        else missed(u)
        if (u.map.drawable) return null
        return "map $id: ${if (drawn is Outcome.Failed) why(drawn) else if (content == null) "empty answer" else "couldn't be drawn"}"
    }

    private fun numberedMap(u: RobotUnit, d: JsonObject) {
        (d["areas"] as? JsonArray)?.let { areas ->
            u.roomNames = areas.mapNotNull { a -> a.num("id")?.let { it to (a.text("name")?.trim()?.ifEmpty { null } ?: "Room $it") } }.toMap()
        }
        (d["mapData"] as? JsonObject)?.let { runCatching { NumberedMap(it) }.getOrNull() }?.let { map ->
            if (u.map.id == null) u.map.use(map.id)
            if (map.id == u.map.id) u.map.whole(map, u.roomNames)
            if (u.map.rooms.isNotEmpty()) u.has += Capability.Rooms else u.has -= Capability.Rooms
        }
        (d["mapTraceData"] as? JsonObject)?.let { t -> val steps = numberedTrace(t); u.map.traceId = t.text("traceId"); u.map.follow(t.num("start") ?: 0, steps) }
        numberedPose(d["pos"])?.let { u.map.robot = it }
    }

    private suspend fun cleanNumbered(u: RobotUnit, plan: CleanPlan): Outcome {
        val have = u.state.settings
        for (step in listOfNotNull(plan.suction?.takeIf { it != have.suction }?.let(Change::SetSuction), plan.water?.takeIf { it != have.water }?.let(Change::SetWater)))
            changeNumbered(u, step).let { if (it is Outcome.Failed) return it }
        val result = when (val what = plan.selection) {
            Selection.WholeHome -> number(u, Topic.START, obj("cleanMode" to "smart", "cleanSwitch" to true)).first
            is Selection.Rooms -> number(u, Topic.ROOMS, obj("cleanMode" to "area", "cleanSwitch" to true, "cleanValues" to what.ids)).first
            else -> return unsupported
        }
        return settle(u, result) { u.isOut }
    }

    private suspend fun actNumbered(u: RobotUnit, action: Action): Outcome = when (action) {
        Action.Pause -> settle(u, number(u, Topic.PAUSE, obj("pauseSwitch" to true)).first) { u.cleaning == Activity.Paused }
        Action.Resume -> settle(u, number(u, Topic.RESUME, obj("pauseSwitch" to false)).first) { u.cleaning == Activity.Cleaning }
        Action.Stop -> settle(u, number(u, Topic.STOP, obj("chargeSwitch" to false)).first) { !u.isOut }
        Action.Dock -> settle(u, number(u, Topic.DOCK, obj("chargeSwitch" to true)).first) { u.cleaning == Activity.Returning || u.state.charging == true }
        Action.Locate -> number(u, Topic.LOCATE, obj("seek" to true)).first
        else -> unsupported
    }

    /** Gives the robot a few seconds to report the new state, so the buttons change with it. */
    private suspend fun settle(u: RobotUnit, sent: Outcome, there: () -> Boolean): Outcome {
        if (sent is Outcome.Failed) return sent
        repeat(5) { if (there()) return Outcome.Done; delay(700); readStatus(u) }
        return if (there()) Outcome.Done else Outcome.Failed(Outcome.Reason.NoReply, "")
    }

    private suspend fun changeNumbered(u: RobotUnit, change: Change): Outcome {
        fun now() = u.state.settings
        return when (change) {
            is Change.SetSuction -> put(u, Topic.SUCTION, "fanMode" to fans.entries.first { it.value == change.v }.key) { now().suction == change.v }
            is Change.SetWater -> put(u, Topic.WATER, "waterMode" to (flows.entries.firstOrNull { it.value == change.v }?.key ?: return unsupported)) { now().water == change.v }
            is Change.SetVolume -> put(u, Topic.VOLUME, "volume" to change.v) { now().volume == change.v }
            is Change.SetChildLock -> put(u, Topic.CHILD_LOCK, "childLock" to change.on) { now().childLock == change.on }
            is Change.SetContinuousCleaning -> put(u, Topic.RESUME_AFTER_CHARGE, "breakCleanSwitch" to change.on) { now().continuousCleaning == change.on }
            is Change.SetCarpetBoost -> put(u, Topic.CARPET, "autoBoost" to change.on) { now().carpetBoost == change.on }
            is Change.SetDoNotDisturb -> put(u, Topic.QUIET, "disturbSwitch" to change.v.enabled) { now().doNotDisturb?.enabled == change.v.enabled }
            is Change.ResetConsumable -> put(u, Topic.RESET_PART, "resetConsumable" to (numberedParts[change.part] ?: return unsupported)) { u.state.consumables.any { it.part == change.part && it.percentLeft > 95 } }
            else -> unsupported
        }
    }

    private suspend fun put(u: RobotUnit, topic: String, field: Pair<String, Any>, confirmed: () -> Boolean): Outcome {
        number(u, topic, obj(field)).first.let { if (it is Outcome.Failed) return it }
        repeat(3) { attempt -> if (attempt > 0) delay(700); readStatus(u).let { if (it is Outcome.Failed) return it }; if (confirmed()) return Outcome.Done }
        return Outcome.Failed(Outcome.Reason.Rejected, "it kept its previous setting.")
    }

    private suspend fun apply(u: RobotUnit, change: Change): Outcome {
        fun flag(on: Boolean) = obj("enable" to if (on) 1 else 0)
        fun lock(on: Boolean) = obj("on" to if (on) 1 else 0)
        return when (change) {
            is Change.SetSuction -> set(u, "Speed", obj("speed" to suctions.entries.first { it.value == change.v }.key)) { it.suction == change.v }
            is Change.SetWater -> set(u, "WaterInfo", obj("amount" to change.v.ordinal + 1)) { it.water == change.v }
            is Change.SetWorkMode -> set(u, "WorkMode", obj("mode" to change.v.ordinal)) { it.workMode == change.v }
            is Change.SetDepth -> set(u, "CustomAreaMode", obj("sweepMode" to depths.entries.first { it.value == change.v }.key)) { it.depth == change.v }
            is Change.SetPasses -> set(u, "CleanCount", obj("count" to change.v)) { it.passes == change.v }
            is Change.SetEdgeDeepClean -> set(u, "BorderSpin", obj("enable" to if (change.on) 1 else 0, "type" to 1)) { it.edgeDeepClean == change.on }
            is Change.SetRoomPreferences -> set(u, "CleanPreference", flag(change.on)) { it.roomPreferences == change.on }
            is Change.SetContinuousCleaning -> set(u, "BreakPoint", flag(change.on)) { it.continuousCleaning == change.on }
            is Change.SetCarpetBoost -> set(u, "CarpertPressure", flag(change.on)) { it.carpetBoost == change.on }
            is Change.SetObstacleDetection -> set(u, "TrueDetect", flag(change.on)) { it.obstacleDetection == change.on }
            is Change.SetChildLock -> set(u, "ChildLock", lock(change.on)) { it.childLock == change.on }
            is Change.SetVoiceAssistant -> set(u, "VoiceAssistantState", flag(change.on)) { it.voiceAssistant == change.on }
            is Change.SetVoiceReports -> set(u, "VoiceSimple", lock(change.on)) { it.voiceReports == change.on }
            is Change.SetAutoUpdate -> set(u, "Ota", obj("autoSwitch" to if (change.on) 1 else 0)) { it.autoUpdate == change.on }
            is Change.SetVolume -> set(u, "Volume", obj("volume" to change.v)) { it.volume == change.v }
            is Change.SetAutoEmpty -> set(u, "AutoEmpty", flag(change.on)) { it.autoEmpty == change.on }
            is Change.SetCarpet -> set(u, "CarpetInfo", obj("mode" to change.v.ordinal)) { it.carpet == change.v }
            is Change.SetHotWash -> if (Capability.HotWash !in u.has) unsupported else set(u, "WashInfo", obj("mode" to if (change.on) 1 else 0)) { it.hotWash == change.on }
            is Change.UseVoice -> useVoice(u, change.pack)
            is Change.SetRoomCare -> change.care.let { c ->
                val value = "${c.passes},${suctions.entries.first { it.value == c.suction }.key},${c.water.ordinal + 1}"
                rooms(u, { map -> listOf("setMapSet_V2" to obj("mid" to map, "subsets" to listOf(obj("act" to "mod", "cleanset" to value, "mssid" to change.id.toString(), "type" to "ar")))) }) { u.map.rooms[change.id]?.care == c }
            }
            is Change.SetWashInterval -> set(u, "WashInfo", obj("interval" to change.minutes)) { it.washIntervalMinutes == change.minutes }
            is Change.SetDryingHours -> set(u, "DryingDuration", obj("duration" to if (minutes[u.device.did] == true) change.hours * 60 else change.hours)) { it.dryingHours == change.hours }
            is Change.SetDoNotDisturb -> set(u, "Block", obj("enable" to if (change.v.enabled) 1 else 0, "start" to change.v.start, "end" to change.v.end)) { it.doNotDisturb == change.v }
            is Change.ResetConsumable -> send(u, "resetLifeSpan", obj("type" to partNames.getValue(change.part))).also { probes.filter { p -> p.name == "getLifeSpan" }.forEach { p -> ask(u, p) } }
            is Change.UseMap -> savedMaps(u, "setMajorMap", obj("mid" to change.mapId)) { maps -> maps.any { it.active && it.id == change.mapId } }
            is Change.RenameMap -> savedMaps(u, "setCachedMapInfo", obj("act" to "mod", "mid" to change.mapId, "name" to change.name)) { maps -> maps.any { it.id == change.mapId && it.name == change.name } }
            is Change.DeleteMap -> if (u.map.id == change.mapId) Outcome.Failed(Outcome.Reason.Rejected, "that map is in use. Switch to another one first.")
                else savedMaps(u, "setCachedMapInfo", obj("act" to "del", "mid" to change.mapId)) { maps -> maps.none { it.id == change.mapId } }
            is Change.ReplaceMap -> savedMaps(u, "setCachedMapInfo", obj("act" to "replace", "mid" to change.temporaryId, "reMid" to change.oldId)) { maps -> maps.none { it.id == change.oldId || it.temporary } }
            is Change.SetMultiMap -> set(u, "MultiMapState", obj("enable" to if (change.on) 1 else 0)) { it.multiMap == change.on }
            is Change.AddBoundary -> {
                val map = u.map.id ?: return Outcome.Failed(Outcome.Reason.Rejected, "no map")
                val before = u.map.boundaries().size
                val value = change.points.joinToString(",", "[", "]") { "${it.x.roundToInt()},${it.y.roundToInt()}" }
                boundaries(u, map, change.kind, obj("act" to "add", "mid" to map, "type" to change.kind.wire, "value" to value)) { u.map.boundaries().size > before }
            }
            is Change.RemoveBoundary -> {
                val map = u.map.id ?: return Outcome.Failed(Outcome.Reason.Rejected, "no map")
                val b = change.boundary
                boundaries(u, map, b.kind, obj("act" to "del", "mid" to map, "mssid" to b.id.toString(), "type" to b.kind.wire)) { u.map.boundaries().none { it.kind == b.kind && it.id == b.id } }
            }
            is Change.SaveSchedule -> saveSchedule(u, change.schedule)
            is Change.DeleteSchedule -> {
                val raw = u.rawSchedules[change.id] ?: return Outcome.Failed(Outcome.Reason.Rejected, "that schedule no longer exists.")
                schedule(u, JsonObject(raw + ("act" to JsonPrimitive("del"))), { "it said OK, but the schedule is still in its list." }) { change.id !in u.rawSchedules }
            }
            is Change.MergeRooms -> rooms(u, { map -> listOf("setMapSet" to obj("act" to "merge", "mid" to map, "msid" to u.roomSet, "type" to "ar", "subsets" to change.ids.map { obj("mssid" to it.toString()) })) }) { before ->
                u.map.rooms.size < before.size
            }
            is Change.RenameRoom -> rooms(u, { map -> room(u, map, change.id, "act" to "rename", "name" to change.name, "subtype" to "0") }) { u.map.rooms[change.id]?.name == change.name }
            is Change.SplitRoom -> rooms(u, { map ->
                room(u, map, change.id, "act" to "divide", "value" to listOf(change.from, change.to).joinToString(";") { "${it.x.roundToInt()},${it.y.roundToInt()}" })
            }) { before -> u.map.rooms.size > before.size }
        }
    }

    private suspend fun set(u: RobotUnit, topic: String, args: JsonObject, confirmed: (Settings) -> Boolean): Outcome {
        send(u, "set$topic", args).let { if (it is Outcome.Failed) return it }
        repeat(3) { attempt ->
            if (attempt > 0) delay(600)
            val read = send(u, "get$topic", null)
            if (read is Outcome.Done && confirmed(u.state.settings)) return Outcome.Done
            if (read is Outcome.Failed && attempt == 2) return read
        }
        return Outcome.Failed(Outcome.Reason.Rejected, "it kept its previous setting.")
    }

    /** Newer robots take a list of edits, older ones a single edit. Both spellings are in the official app. */
    private fun room(u: RobotUnit, map: String, id: Int, vararg edit: Pair<String, Any?>): List<Pair<String, JsonObject>> {
        val one = obj("mid" to map, "msid" to u.roomSet, "mssid" to id.toString(), "type" to "ar", *edit)
        return listOf("setMapSet_V2" to obj("mid" to map, "subsets" to listOf(one)), "setMapSubSet" to one)
    }

    private suspend fun rooms(u: RobotUnit, commands: (String) -> List<Pair<String, JsonObject>>, confirmed: (Map<Int, RoomArea>) -> Boolean): Outcome {
        val map = u.map.id ?: return Outcome.Failed(Outcome.Reason.Rejected, "no map")
        val before = u.map.rooms.toMap()
        var result: Outcome = unsupported
        for ((name, args) in commands(map)) {
            result = send(u, name, args)
            if ((result as? Outcome.Failed)?.reason != Outcome.Reason.Unsupported) break
        }
        if (result is Outcome.Failed) return result
        repeat(12) {
            send(u, "getMapSet", obj("mid" to map, "type" to "ar"))
            delay(600)
            if (confirmed(before)) return Outcome.Done
        }
        return Outcome.Failed(Outcome.Reason.Rejected, "the rooms didn't change.")
    }

    private suspend fun saveSchedule(u: RobotUnit, s: Schedule): Outcome {
        val old = u.rawSchedules[s.id]
        val sid = s.id.ifEmpty { "${clock()}${Random.nextInt(10)}" }
        val whole = ((old?.get("content") as? JsonObject).text("jsonStr"))?.let { runCatching { json.parseToJsonElement(it) as JsonObject }.getOrNull() } ?: JsonObject(emptyMap())
        val before = if (u.newSchedules) whole["content"] as? JsonObject ?: JsonObject(emptyMap()) else whole
        val list = if (u.newSchedules) "value" else "content"
        val was = u.state.schedules.firstOrNull { it.id == s.id }?.other
        val other = s.other
        if (other != null && other != was && !(other.isScenario && u.newSchedules)) return unsupported
        val plain = before - list - "areaName" - "subtype" - "name"
        val what = when {
            // Schedules of a kind this app does not know, such as a patrol, keep their content untouched.
            other != null && other == was -> before
            other != null -> JsonObject(plain + obj("name" to other.name.orEmpty(), "type" to other.kind, list to other.value.orEmpty()))
            s.roomIds.isEmpty() -> JsonObject(plain + ("type" to JsonPrimitive("auto")))
            else -> JsonObject((if (u.newSchedules) obj("subtype" to "0", "areaName" to "") else emptyMap()) + (before - "areaName" - "name") + obj("type" to "spotArea", list to s.roomIds.joinToString(",")))
        }
        // Every schedule captured from a robot names this page of the official app beside what to clean. Without it a T20 says OK and lists nothing.
        val router = if (u.newSchedules) mapOf("router" to (whole["router"] ?: JsonPrimitive("plan"))) else emptyMap()
        val name = (old?.get("content") as? JsonObject).text("name") ?: "clean"
        val map = s.mapId ?: u.map.id
        val base = old?.let { if (what == before && (router.isEmpty() || "router" in whole)) it else it + ("state" to JsonPrimitive(0)) } ?: obj("index" to (u.mapSlots[map] ?: 0), "trigger" to "app", "state" to 0, "mid" to map.orEmpty())
        val body = JsonObject(base + obj(
            "act" to if (old == null) "add" else "mod", "sid" to sid, "enable" to if (s.enabled) 1 else 0, "hour" to s.hour, "minute" to s.minute,
            "repeat" to (0..6).joinToString("") { if (s.days.getOrElse((it + 6) % 7) { false }) "1" else "0" },
            "content" to obj("name" to name, "jsonStr" to (if (u.newSchedules) JsonObject(whole + router + ("content" to what)) else what).toString()),
        ))
        val earlier = u.rawSchedules.keys.toSet()
        // The same clean, however the robot lists its rooms.
        fun same(x: Schedule) = x.enabled == s.enabled && x.hour == s.hour && x.minute == s.minute && x.days == s.days && x.roomIds.toSet() == s.roomIds.toSet() && x.other?.kind == s.other?.kind && x.other?.value == s.other?.value
        // A robot may number a new one itself.
        fun saved() = u.state.schedules.firstOrNull { it.id == sid } ?: if (old == null) u.state.schedules.firstOrNull { it.id !in earlier } else null
        return schedule(u, body, { val x = saved() ?: return@schedule "it said OK, but the schedule isn't in its list."
            "it said OK, but it still has " + listOf("%02d:%02d".format(x.hour, x.minute), if (x.days.none { it }) "once" else "${x.days.count { it }} days a week",
                if (x.other != null) x.other.name ?: "a clean it doesn't explain" else if (x.roomIds.isEmpty()) "whole home" else if (x.roomIds.size == 1) "1 room" else "${x.roomIds.size} rooms", if (x.enabled) "on" else "off").joinToString() + "." }) {
            saved()?.let(::same) ?: false
        }
    }

    /** [instead] says what the robot has when that isn't what was asked for. */
    private suspend fun schedule(u: RobotUnit, body: JsonObject, instead: () -> String, confirmed: () -> Boolean): Outcome {
        u.state = u.state.copy(scheduleSent = body.toString())
        send(u, if (u.newSchedules) "setSched_V2" else "setSched", body).let { if (it is Outcome.Failed) return it }
        // Real robots can take several seconds to list what they have just accepted.
        var read = false
        for (wait in listOf(400L, 600L, 1_000L, 1_500L, 2_000L, 3_000L)) {
            delay(wait)
            if (askSchedules(u) is Outcome.Done) { read = true; if (confirmed()) return Outcome.Done }
        }
        // It may be there, but filed under something other than cleaning.
        if (read && u.newSchedules && u.scheduleKind != 0) {
            val listed = u.rawSchedules.size
            if (send(u, "getSched_V2", obj("type" to 0)) is Outcome.Done) { if (confirmed() || u.rawSchedules.size > listed) u.scheduleKind = 0; if (confirmed()) return Outcome.Done }
        }
        return Outcome.Failed(Outcome.Reason.Rejected, if (read) instead() else "it said OK, but didn't answer when asked for its schedules. Go back and check the list.")
    }

    private suspend fun boundaries(u: RobotUnit, map: String, kind: BoundaryKind, args: JsonObject, confirmed: () -> Boolean): Outcome {
        send(u, "setMapSubSet", args).let { if (it is Outcome.Failed) return it }
        repeat(10) {
            send(u, "getMapSet", obj("mid" to map, "type" to kind.wire))
            delay(400)
            if (confirmed()) return Outcome.Done
        }
        return Outcome.Failed(Outcome.Reason.Rejected, "the map didn't change.")
    }

    override suspend fun history(robot: RobotId): Result<List<CleaningRecord>> = on {
        val u = units[robot.did] ?: return@on Result.failure(IOException("Unknown robot"))
        val kept = withContext(Dispatchers.IO) { cleans?.list(robot.did) }.orEmpty()
        val told = try { Result.success(told(u)) } catch (e: IOException) { Result.failure(e) } catch (e: LoginRefused) { Result.failure(e) }
        // Nobody has found where Ecovacs keeps a NEO 2.0's history, so a refusal there says nothing.
        if (told.isFailure && kept.isEmpty() && (!u.numbered || !online)) return@on told
        // The same clean from both sides: this phone's copy has the map, Ecovacs' knows whether it finished.
        val theirs = told.getOrDefault(emptyList()).toMutableList()
        val mine = kept.map { k ->
            val same = theirs.firstOrNull { k.exact && it.startedAt < k.startedAt + k.seconds * 1000L + SLACK && k.startedAt < it.startedAt + it.seconds * 1000L + SLACK } ?: return@map k
            theirs -= same
            k.copy(finished = same.finished, seconds = max(k.seconds, same.seconds), areaM2 = max(k.areaM2, same.areaM2))
        }
        Result.success((mine + theirs).sortedByDescending { it.startedAt })
    }

    private suspend fun told(u: RobotUnit): List<CleaningRecord> {
        val who = token()
        val services: List<suspend () -> JsonObject> = listOf({ cloud!!.results(who, u.device) }, { cloud!!.logs(who, u.device) })
        var problem: IOException? = null
        for (service in if (u.v2 || u.numbered || u.device.clazz == T20) services else services.reversed()) {
            val r = try { service() } catch (e: IOException) { problem = problem ?: e; continue }
            val list = listOf("logs", "log", "data").firstNotNullOfOrNull { r[it] as? JsonArray } ?: run { problem = problem ?: IOException("No history in reply"); null } ?: continue
            if (list.isNotEmpty()) return list.mapNotNull { e ->
                val at = e.text("ts")?.toLongOrNull() ?: return@mapNotNull null
                CleaningRecord(e.text("id") ?: at.toString(), at * 1000, e.num("last") ?: 0, e.num("area") ?: 0, e.text("imageUrl")?.ifBlank { null }, e.num("stopReason")?.let { it != 2 })
            }.distinctBy { it.id }
            problem = null
            break
        }
        problem?.let { throw it }
        return emptyList()
    }

    private suspend fun <T> on(work: suspend CoroutineScope.() -> T): T = withContext(scope.coroutineContext.minusKey(kotlinx.coroutines.Job), work)
    /** [what] is what was asked for on screen, for the debugging record. */
    private suspend fun with(id: RobotId, what: Any? = null, work: suspend (RobotUnit) -> Outcome): Outcome {
        if (what == null || log?.on != true) return with(id, work)
        val began = clock(); val tag = DebugLog.tag(id.did, units[id.did]?.device?.clazz.orEmpty())
        log.note("you") { "$tag $what" }
        return with(id, work).also { log.note("you") { "$tag ${what.javaClass.simpleName} ended: $it [${clock() - began} ms]" } }
    }
    private suspend fun with(id: RobotId, work: suspend (RobotUnit) -> Outcome): Outcome = on {
        if (saved == null) Outcome.Failed(Outcome.Reason.NotSignedIn, "")
        else if (!online) Outcome.Failed(Outcome.Reason.NoNetwork, "")
        else units[id.did]?.let { work(it) } ?: Outcome.Failed(Outcome.Reason.RobotOffline, "")
    }
}

private val unsupported = Outcome.Failed(Outcome.Reason.Unsupported, "")
/** 0 and 1 are in the official app's own code; 2 comes from ioBroker.ecovacs-deebot, for the T20 and X2. */
private val depths = mapOf(0 to Depth.Standard, 1 to Depth.Deep, 2 to Depth.Quick)
private val suctions = mapOf(1000 to Suction.Quiet, 0 to Suction.Standard, 1 to Suction.Max, 2 to Suction.MaxPlus)
private val partNames = mapOf(Part.MainBrush to "brush", Part.SideBrush to "sideBrush", Part.Filter to "heap", Part.MopPads to "roundMop", Part.DustBag to "dustBag", Part.UnitCare to "unitCare")
private val roomNames = listOf(null, "Living room", "Dining room", "Bedroom", "Study", "Kitchen", "Bathroom", "Laundry", "Lounge", "Storeroom", "Kids room", "Sunroom", "Corridor", "Balcony", "Gym")
/** "passes,suction,water", numbered as in the settings for the whole home. */
internal fun care(text: String?): RoomCare? = text?.split(',')?.map { it.trim().toIntOrNull() }?.takeIf { it.size == 3 }?.let { (count, speed, amount) ->
    RoomCare(count?.takeIf { it in 1..2 } ?: return null, suctions[speed] ?: return null, Water.entries.getOrNull((amount ?: 0) - 1) ?: return null)
}
/**
 * Every scenario in an answer and whether it can run. Robots seen so far give one group for each saved map; others may nest or number them
 * differently, so anything with a qcid counts. Like the official app, those marked as not valid or with nothing to clean can't run.
 */
internal fun scenariosIn(e: JsonElement?, group: String? = null): List<Pair<Scenario, Boolean>> {
    if (e is JsonArray) return e.flatMap { scenariosIn(it, group) }
    if (e !is JsonObject) return emptyList()
    val map = group ?: e.text("mid")?.takeIf { it.isNotEmpty() && it != "0" }
    val id = e.text("qcid")?.ifEmpty { null }
    if (id == null) {
        val order = e.text("sort").orEmpty().split(',')
        return e.values.flatMap { scenariosIn(it, map) }.sortedBy { (s) -> order.indexOf(s.id).let { if (it < 0) order.size else it } }
    }
    // Leaving the content out altogether says nothing against an ordinary scenario: only its number is needed to start it.
    val content = when (val c = e["content"]) { null -> (e.num("type") ?: 1) == 1; is JsonPrimitive -> !c.contentOrNull.isNullOrBlank(); else -> true }
    return listOf(Scenario(id, e.text("name")?.ifBlank { null } ?: "Scenario $id", map) to (content && (e.num("state") ?: 0) == 0))
}
private val BoundaryKind.wire get() = if (this == BoundaryKind.NoGo) "vw" else "mw"
private fun v2(act: String, type: String, content: JsonObject = obj("count" to 1, "donotClean" to "")) =
    obj("act" to act, "content" to JsonObject(content + ("type" to JsonPrimitive(type))), "mode" to "", "router" to "plan")
