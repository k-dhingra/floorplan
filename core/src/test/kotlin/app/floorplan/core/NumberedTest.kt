package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

/** The fixture's answers come from another project's decoder: fakecloud/make_neo_fixture.py. */
class NumberedTest {
    private val fixture = json.parseToJsonElement(javaClass.getResource("/neo.json")!!.readText()) as JsonObject
    private fun say(text: String) = json.parseToJsonElement(text) as JsonObject

    @Test fun placesRoomsWhereTheReferenceDoes() {
        val map = NumberedMap(fixture["mapData"] as JsonObject); val r = map.raster()
        var checked = 0
        for (spot in fixture["rooms"] as JsonArray) {
            val (x, y) = (spot as JsonArray).take(2).map { it.jsonPrimitive.float * 10 }
            val want = spot[2].jsonPrimitive.intOrNull
            val cell = map.room(Math.floorDiv((x - r.originX).toInt(), r.cellMm.toInt()), Math.floorDiv((y - r.originY).toInt(), r.cellMm.toInt()))
            assertEquals(want ?: 127, cell, "$x,$y")
            checked++
        }
        assertTrue(checked > 500)
        // Rumpus is 6.0 by 4.5 m and starts at -600,-3000.
        val o = map.outline(1)!!
        assertEquals(listOf(-600f, 5400f, -3000f, 1500f), listOf(o.minOf { it.x }, o.maxOf { it.x }, o.minOf { it.y }, o.maxOf { it.y }))
        assertEquals(4, o.size); assertNull(map.outline(99))
    }

    @Test fun readsARealTrace() {
        val want = (fixture["points"] as JsonArray).map { (it as JsonArray).let { p -> Point(p[0].jsonPrimitive.float * 10, p[1].jsonPrimitive.float * 10) } }
        assertEquals(want, numberedTrace(fixture["trace"] as JsonObject))
    }

    @Test fun understandsCapturedStates() {
        fun state(text: String) = numberedActivity(say(text))
        assertEquals(Activity.Cleaning, state("""{"pauseSwitch":false,"status":"smartClean"}"""))
        assertEquals(Activity.Paused, state("""{"pauseSwitch":true,"status":"smartClean"}"""))
        assertEquals(Activity.Returning, state("""{"pauseSwitch":false,"status":"goCharge"}"""))
        assertEquals(Activity.Idle, state("""{"chargeStatus":true,"status":"idle"}"""))
        assertEquals(Activity.Paused, state("""{"workMode":"auto_pause","pauseSwitch":true}"""))
        assertEquals(Activity.Idle, state("""{"workMode":"stop"}"""))
        assertNull(state("""{"battery":63}"""))
        assertNull(numberedFault(say("""{"e":0}""")["e"])); assertEquals(7, numberedFault(say("""{"e":[0,7]}""")["e"]))
    }

    @Test fun knowsWhatEachModelOffers() {
        assertEquals(3, modelInfo("eyfj07").waters.size); assertTrue(modelInfo("eyfj07").modes.isEmpty())
        assertEquals(4, modelInfo("p1jij8").modes.size); assertTrue(modelInfo("vi829v").modes.isEmpty())
    }

    /** Needs fakecloud/server.py and -Dfake=true. The second class is one the app has never heard of. */
    @Test fun runsANeo() = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
        for (clazz in listOf("eyfj07", "zzzzzz")) {
            control("reset"); control("add-neo/$clazz")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val web = "http://127.0.0.1:8007"
            var kept: SavedLogin? = null
            val store = object : CredentialStore {
                override suspend fun load() = kept
                override suspend fun save(login: SavedLogin?) { kept = login }
                override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
            }
            val service = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false, numbered = web) }, scope)
            service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
            fun neo() = service.robots.value.first { it.name == "Neo" }
            withTimeout(30_000) { service.robots.first { list -> list.any { it.name == "Neo" && it.asked } } }
            val n = neo(); println("$clazz: ${n.state.activity}, ${n.state.battery}%, ${n.map?.rooms?.map { it.name }}, ${n.capabilities}")
            assertEquals(Activity.Charging, n.state.activity); assertEquals(8, n.map!!.rooms.size); assertEquals("192.168.1.77", n.state.network!!.ip)
            for (no in listOf(Capability.EdgeDeepClean, Capability.WashMop, Capability.Housekeeper, Capability.Zones, Capability.WorkMode, Capability.Schedules)) assertFalse(no in n.capabilities, "$no")
            assertEquals(Outcome.Done, service.clean(n.id, CleanPlan(Selection.Rooms(listOf(1, 3)), suction = Suction.Max, water = Water.High)))
            assertEquals(Activity.Cleaning, neo().state.activity); assertEquals(Suction.Max, neo().state.settings.suction)
            withTimeout(10_000) { service.robots.first { (neo().map?.trace?.size ?: 0) > 3 } }
            assertEquals(Outcome.Done, service.act(n.id, Action.Pause)); assertEquals(Activity.Paused, neo().state.activity)
            assertEquals(Outcome.Done, service.act(n.id, Action.Resume)); assertEquals(Activity.Cleaning, neo().state.activity)
            assertEquals(Outcome.Done, service.act(n.id, Action.Dock)); assertEquals(Activity.Returning, neo().state.activity)
            assertEquals(Outcome.Done, service.change(n.id, Change.SetVolume(7))); assertEquals(Outcome.Done, service.change(n.id, Change.SetChildLock(true)))
            assertEquals(Outcome.Done, service.change(n.id, Change.ResetConsumable(Part.Filter)))
            assertIs<Outcome.Failed>(service.change(n.id, Change.SetEdgeDeepClean(true)))
            control("robot/neo-0001/offline"); service.refresh(n.id); assertEquals(Reach.Offline, neo().state.reach)
            service.signOut(); scope.cancel()
        }
    }
}
