package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** How long each part of opening the app takes when Ecovacs needs 250 ms to answer and a robot 400 ms. */
class LoadTimeTest {
    private val dir = java.io.File(System.getProperty("java.io.tmpdir"), "load-${System.nanoTime()}")
    @AfterTest fun tidy() { dir.deleteRecursively() }
    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()

    @Test fun opening() = timed(0)
    @Test fun openingDuringALongClean() = timed(3000)

    private fun timed(points: Int) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); println("LOAD -- $points points")
        val web = "http://127.0.0.1:8007"
        var kept: SavedLogin? = null
        val store = object : CredentialStore {
            override suspend fun load() = kept
            override suspend fun save(login: SavedLogin?) { kept = login }
            override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
        }
        fun open(scope: CoroutineScope) = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false, numbered = web) }, scope, lastMaps = CleanLog(dir), memory = RobotMemory(java.io.File(dir, "robots")))
        CoroutineScope(SupervisorJob() + Dispatchers.Default).let { scope ->
            val s = open(scope); s.start(); s.signIn("test@example.com", "robots", "AU"); s.verify("123456")
            withTimeout(60_000) { s.robots.first { l -> l.size == 2 && l.all { it.asked && it.map?.remembered == false } } }
            delay(6_000); scope.cancel(); delay(1_000)
        }
        if (points > 0) control("long-clean/t20-0001/$points")
        control("delay/250/400")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val s = open(scope); val from = System.nanoTime()
        fun CoroutineScope.time(what: String, check: (List<Robot>) -> Boolean) = launch(Dispatchers.Default) { withTimeout(90_000) { s.robots.first(check) }; println("LOAD $what ${(System.nanoTime() - from) / 1_000_000} ms") }
        coroutineScope {
            time("robots listed") { it.size == 2 }
            time("saved map") { l -> l.size == 2 && l.all { it.map != null } }
            time("status") { l -> l.size == 2 && l.all { it.state.reach == Reach.Online && it.state.activity != null } }
            time("current map") { l -> l.size == 2 && l.all { it.map?.remembered == false && it.map!!.raster != null } }
            time("everything") { l -> l.size == 2 && l.all { it.asked } }
            if (points > 0) time("whole path") { l -> l.any { (it.map?.trace?.size ?: 0) >= points } }
            s.start()
        }
        s.signOut(); scope.cancel(); control("reset"); Unit
    }
}
