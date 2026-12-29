package app.floorplan.core

import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class HistoryTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "cleans-${System.nanoTime()}")
    @AfterTest fun tidy() { dir.deleteRecursively() }

    @Test fun keepsMapsAndForgetsTheOldest() {
        val log = CleanLog(dir)
        val cells = ByteArray(100) { if (it in 34..36) 1 else 0 }
        val map = FloorMap("m", emptyList(), Raster(10, 10, -100f, -200f, 50f, cells), listOf(RoomArea(3, "Café", listOf(Point(1f, 2f), Point(3f, 4f), Point(5f, 6f)))), emptyList(), Pose(1f, 2f, 90f), null, List(6) { Point(it * 10f, -it * 10f) }, 90)
        for (n in 1..45) log.save("a/b", CleaningRecord("c$n", n * 1000L, 60, 7, null, null, true, n != 45), map)
        val all = log.list("a/b")
        assertEquals(40, all.size); assertEquals("c45", all.first().id); assertFalse(all.first().exact); assertTrue(all.all { it.hasMap }); assertEquals("c6", all.last().id)
        val back = log.map("a/b", "c45")!!
        assertEquals(map.rooms, back.rooms); assertEquals(map.trace, back.trace); assertEquals(map.dock, back.dock); assertEquals(90, back.rotation)
        val r = back.raster!!; assertEquals(listOf(3, 1), listOf(r.width, r.height)); assertEquals(100f, r.originX); assertEquals(-50f, r.originY); assertTrue(r.cells.all { it.toInt() == 1 })
        assertNull(log.map("a/b", "c1")); assertTrue(log.list("other").isEmpty())
        File(dir, dir.list()!!.single()).listFiles()!!.first().writeBytes(byteArrayOf(1, 2, 3)); assertEquals(39, log.list("a/b").size)
        log.forget("a/b"); assertTrue(log.list("a/b").isEmpty())
    }

    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun with(work: suspend (EcovacsService) -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); control("add-neo/eyfj07")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val web = "http://127.0.0.1:8007"
        var kept: SavedLogin? = null
        val store = object : CredentialStore {
            override suspend fun load() = kept
            override suspend fun save(login: SavedLogin?) { kept = login }
            override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
        }
        val service = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false, numbered = web) }, scope, cleans = CleanLog(dir))
        service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
        withTimeout(30_000) { service.robots.first { list -> list.size == 3 && list.all { it.asked } } }
        try { work(service) } finally { service.signOut(); scope.cancel() }
    }
    private fun EcovacsService.named(name: String) = robots.value.first { it.name == name }
    private suspend fun until(what: String, check: suspend () -> Boolean) = withTimeoutOrNull(25_000) { while (!check()) delay(200); true } ?: fail(what)
    private suspend fun EcovacsService.past(name: String) = history(named(name).id).getOrThrow()

    @Test fun aNeoCleanIsKeptWithItsMap() = with { service ->
        val neo = service.named("Neo"); assertTrue(Capability.History in neo.capabilities); assertTrue(service.past("Neo").isEmpty())
        assertEquals(Outcome.Done, service.clean(neo.id, CleanPlan(Selection.Rooms(listOf(1)))))
        control("speed/60"); until("no record") { service.past("Neo").isNotEmpty() }
        until("not home") { service.named("Neo").state.activity == Activity.Charging }
        val one = service.past("Neo").single(); assertTrue(one.exact && one.hasMap && one.seconds > 0, "$one")
        val map = service.cleanMap(neo.id, one)!!
        val room = map.rooms.first { it.id == 1 }.outline
        assertTrue(map.trace.count { p -> p.x in room.minOf { it.x }..room.maxOf { it.x } && p.y in room.minOf { it.y }..room.maxOf { it.y } } > 5); assertNotNull(map.raster)
        // Opening the app again must not add the same clean a second time.
        service.refresh(neo.id); assertEquals(1, service.past("Neo").size)
    }

    @Test fun aCleanThatRanWithTheAppClosedIsPickedUpOnce() = with { service ->
        control("missed-clean/neo-0001"); val id = service.named("Neo").id
        repeat(2) { service.refresh(id) }
        val one = service.past("Neo").single(); assertFalse(one.exact); assertEquals(14, one.areaM2); assertNotNull(service.cleanMap(id, one))
    }

    @Test fun otherRobotsShowOneEntryPerClean() = with { service ->
        val t = service.named("T20 Omni"); val before = service.past("T20 Omni"); assertEquals(5, before.size)
        assertNotNull(service.cleanPicture(before[1])); assertNull(service.cleanPicture(before[0]))
        assertEquals(Outcome.Done, service.clean(t.id, CleanPlan(Selection.Rooms(listOf(0)))))
        control("speed/60"); until("no record") { service.past("T20 Omni").any { it.hasMap } }
        until("not home") { service.named("T20 Omni").state.activity == Activity.Charging }
        val after = service.past("T20 Omni"); assertEquals(6, after.size); assertTrue(after.first().hasMap); assertEquals(true, after.first().finished)
    }

    @Test fun setsHowThoroughTheCleanIs() = with { service ->
        val t = service.named("T20 Omni"); assertEquals(Depth.entries.toList(), t.depths); assertEquals(Depth.Standard, t.state.settings.depth)
        for ((depth, wire) in listOf(Depth.Deep to 1, Depth.Quick to 2, Depth.Standard to 0)) {
            assertEquals(Outcome.Done, service.change(t.id, Change.SetDepth(depth))); assertEquals(depth, service.named("T20 Omni").state.settings.depth)
            assertTrue(control("state").replace(" ", "").contains("\"CustomAreaMode\":{\"sweepMode\":$wire}"))
        }
        assertEquals(Outcome.Done, service.clean(t.id, CleanPlan(Selection.WholeHome, depth = Depth.Deep))); assertEquals(Depth.Deep, service.named("T20 Omni").state.settings.depth)
        assertTrue(service.named("Neo").depths.isEmpty()); assertTrue(service.named("Ozmo 920").depths.isEmpty())
    }
}
