package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

/** Opening the app again shows what was known, but never acts on it. */
class ReopeningTest {
    private val dir = java.io.File(System.getProperty("java.io.tmpdir"), "again-${System.nanoTime()}")
    private val web = "http://127.0.0.1:8007"
    private var kept: SavedLogin? = null
    private val store = object : CredentialStore {
        override suspend fun load() = kept
        override suspend fun save(login: SavedLogin?) { kept = login }
        override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
    }
    @AfterTest fun tidy() { dir.deleteRecursively() }
    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun count(name: String, did: String = "t20-0001") = (json.parseToJsonElement(control("log")) as JsonArray).count { it.text("name") == name && (it.text("did") ?: did) == did }
    private fun EcovacsService.t20() = robots.value.first { it.name == "T20 Omni" }
    private suspend fun until(what: String, seconds: Int = 25, check: () -> Boolean) = withTimeoutOrNull(seconds * 1000L) { while (!check()) delay(20); true } ?: fail(what)

    private suspend fun open(work: suspend (EcovacsService) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val s = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false, numbered = web) }, scope, lastMaps = CleanLog(dir), memory = RobotMemory(java.io.File(dir, "robots")))
        s.start()
        try { work(s) } finally { scope.cancel(); delay(700) }
    }
    private fun fake(work: suspend () -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); work(); control("reset"); Unit
    }
    private suspend fun first(before: suspend (EcovacsService) -> Unit = {}) = open { s ->
        s.signIn("test@example.com", "robots", "AU"); s.verify("123456")
        withTimeout(60_000) { s.robots.first { l -> l.size == 2 && l.all { it.asked } } }
        before(s); delay(6_000)
    }

    @Test fun oldStatusIsShownButNotActedOn() = fake {
        first(); control("delay/250/1500")
        open { s ->
            val r = s.t20()
            assertTrue(r.map!!.remembered); assertNotNull(r.lastSeen); assertTrue(Capability.EmptyDustbin in r.capabilities)
            assertNull(r.state.activity); assertEquals(Reach.Unknown, r.state.reach); assertEquals(Settings(), r.state.settings)
            until("no status") { s.t20().state.activity != null }; assertNull(s.t20().lastSeen)
        }
    }

    @Test fun aQuickStartKeepsTheRobotsOwnPasses() = fake {
        first(); control("delay/0/300")
        open { s ->
            until("no status") { s.t20().state.activity != null }
            val before = count("setCleanCount")
            assertEquals(Outcome.Done, s.clean(s.t20().id, CleanPlan(Selection.WholeHome, passes = null))); assertEquals(before, count("setCleanCount"))
        }
    }

    @Test fun theSavedLoginIsUsedAndReplacedWhenEnded() = fake {
        first(); assertNotNull(kept!!.portal); val logins = count("loginByItToken")
        open { s -> until("no status") { s.t20().state.activity != null }; assertEquals(logins, count("loginByItToken")) }
        control("expire-tokens")
        open { s -> until("no status", 10) { s.t20().state.activity != null && s.link.value == Link.Live }; assertIs<Session.SignedIn>(s.session.value); assertEquals(logins + 1, count("loginByItToken")) }
        control("revoke-account")
        open { s -> until("still signed in") { s.session.value is Session.Expired } }
    }

    @Test fun signingOutLeavesNothing() = fake {
        first()
        control("expire-tokens"); control("delay/300/300")
        open { s -> delay(200); s.signOut(); delay(2_500); assertNull(kept); assertTrue(s.robots.value.isEmpty()) }
        assertTrue(java.io.File(dir, "robots").listFiles().orEmpty().none { !it.name.startsWith("outline") })
    }

    @Test fun onlyChangedPiecesOfTheMapAreFetched() = fake {
        first(); val before = count("getMinorMap")
        assertTrue(before > 0)
        open { s -> until("no map") { s.t20().map?.remembered == false }; assertNotNull(s.t20().map!!.raster); assertEquals(before, count("getMinorMap")) }
    }

    @Test fun thePathIsWholeAndInOrder() = fake {
        control("long-clean/t20-0001/1130")
        first { s ->
            withTimeoutOrNull(20_000) { while ((s.t20().map?.trace?.size ?: 0) < 1130) delay(50); true } ?: fail("no path at first: ${s.t20().state.activity} ${s.t20().map?.remembered} ${s.t20().map?.trace?.size}")
            val path = s.t20().map!!.trace
            for (i in 0 until 1130) { assertEquals(500f + i % 40 * 50, path[i].x, "point $i"); assertEquals(500f + i / 40 * 25, path[i].y, 6f, "point $i") }
        }
        control("delay/250/800")
        open { s -> assertTrue(s.t20().map!!.trace.size >= 1130, "the path wasn't kept"); until("no path again: ${s.t20().map!!.remembered} ${s.t20().map!!.trace.size}", 40) { s.t20().map!!.let { !it.remembered && it.trace.size >= 1130 } }; println("LOAD path again ${s.t20().map!!.trace.size}") }
        // Another clean since then must not show the old path.
        control("delay/0/0"); control("long-clean/t20-0001/3/other")
        open { s -> until("old path still there") { s.t20().let { it.state.activity == Activity.Cleaning && it.map!!.trace.size < 60 } } }
    }

    /** On a slow line the clean's own progress is saved before the map has arrived. */
    @Test fun aHalfLoadedMapNeverReplacesTheKeptOne() = fake {
        control("long-clean/t20-0001/700"); first()
        control("delay/1500/2000")
        open { s ->
            val rooms = s.t20().map!!.rooms.size; assertTrue(rooms > 0)
            until("no current map", 90) { val m = s.t20().map!!; assertEquals(rooms, m.rooms.size); assertNotNull(m.raster); !m.remembered }
        }
        control("delay/1500/2000")
        // Closed again half way: what is on the phone is still whole.
        open { delay(12_000) }
        open { s -> assertTrue(s.t20().map!!.rooms.isNotEmpty()) }
    }

    @Test fun comingBackSoonAsksLittle() = fake {
        first { s ->
            delay(1_000); val all = count("getVolume"); val status = count("getBattery")
            s.onForeground(); until("not asked") { count("getBattery") > status }; delay(1_500)
            assertEquals(all, count("getVolume"))
        }
    }
}
