package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** The map must not vanish because one answer was lost or oddly marked. */
class MapStaysTest {
    private val dir = java.io.File(System.getProperty("java.io.tmpdir"), "maps-${System.nanoTime()}")
    @AfterTest fun tidy() { dir.deleteRecursively() }
    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun with(vararg before: String, work: suspend (EcovacsService) -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); control("add-neo/eyfj07"); before.forEach(::control)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val web = "http://127.0.0.1:8007"
        var kept: SavedLogin? = null
        val store = object : CredentialStore {
            override suspend fun load() = kept
            override suspend fun save(login: SavedLogin?) { kept = login }
            override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
        }
        val service = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false, numbered = web) }, scope, lastMaps = CleanLog(dir))
        service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
        withTimeout(60_000) { service.robots.first { list -> list.size == 3 && list.all { it.asked } } }
        try { work(service) } finally { service.signOut(); scope.cancel() }
    }
    private fun EcovacsService.named(name: String) = robots.value.first { it.name == name }
    private suspend fun until(what: String, seconds: Int = 20, check: () -> Boolean) = withTimeoutOrNull(seconds * 1000L) { while (!check()) delay(200); true } ?: fail(what)

    @Test fun aMapInUseShowsEvenWhenMarkedUnfinished() = with("map-unfinished/t20-0001") { s -> until("no map") { s.named("T20 Omni").map != null } }
    @Test fun aLostAnswerIsAskedAgain() = with("map-quiet/t20-0001/2") { s -> until("no map") { s.named("T20 Omni").map != null } }
    @Test fun theNeosEmptyFirstAnswerIsAskedAgain() = with("map-quiet/neo-0001/2") { s -> until("no map") { s.named("Neo").map != null } }
    @Test fun afterARestartTheLastMapShowsUntilTheRobotAnswers() {
        with { s -> until("no map") { s.named("T20 Omni").map != null && s.named("Neo").map != null }; delay(6_000) }
        with("map-quiet/t20-0001/4", "map-quiet/neo-0001/4") { s ->
            for (name in listOf("T20 Omni", "Neo")) { val r = s.named(name); assertTrue(r.map!!.remembered, name); assertNotNull(r.state.mapUnread, name); assertTrue(r.map!!.rooms.isNotEmpty()) }
            // Asked for again by itself, within the half-minute round.
            withTimeoutOrNull(75_000) { while (listOf("T20 Omni", "Neo").any { s.named(it).map!!.remembered }) delay(300); true } ?: fail("never recovered: ${s.robots.value.map { it.state.mapUnread }}")
            until("still says unread", 60) { listOf("T20 Omni", "Neo").all { s.named(it).state.mapUnread == null } }
        }
        // A robot that really has no map must not show an old one.
        with("no-maps/t20-0001") { s -> assertNull(s.named("T20 Omni").map); assertNull(s.named("T20 Omni").state.mapUnread) }
    }
    @Test fun aMapOnScreenSurvivesARefreshThatFails() = with { s ->
        until("no map") { s.named("T20 Omni").map != null }
        control("map-unfinished/t20-0001"); s.refresh(s.named("T20 Omni").id); assertNotNull(s.named("T20 Omni").map)
    }
}
