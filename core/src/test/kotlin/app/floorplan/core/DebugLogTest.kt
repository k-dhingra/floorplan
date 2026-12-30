package app.floorplan.core

import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

/** Debugging mode. The last two need fakecloud/server.py and -Dfake=true. */
class DebugLogTest {
    private val folder = kotlin.io.path.createTempDirectory("debug").toFile()
    @AfterTest fun tidy() { folder.deleteRecursively() }
    private fun DebugLog.text(): String { val f = File(folder, "out.txt"); export(f, "heading"); return f.readText() }

    @Test fun writesNothingWhileOff() {
        val log = DebugLog(folder); var worked = false
        log.note("ask") { worked = true; "x" }; log.crash(IllegalStateException("x")); log.settle()
        assertFalse(worked); assertEquals(0, log.size())
        log.turn(true, "Phone"); log.note("ask") { "one" }; log.turn(false, "Phone"); log.note("ask") { "two" }
        log.text().let { assertTrue("one" in it && "Phone" in it && "two" !in it, it) }
        log.clear(); assertEquals(0, log.size())
    }

    @Test fun keepsPrivateDetailsOut() {
        val told = json.parseToJsonElement("""{"SSID":"Home 5G","ip":"192.168.0.9","mac":"aa","rssi":-40,"list":[{"accessToken":"tok","did":"abc","mid":"600100200","note":"write to me@example.com"}],"content":{"jsonStr":"{\"router\":\"plan\"}"}}""")
        val log = DebugLog(folder, on = true)
        log.note("ask") { DebugLog.said("getNetInfo", told) + " Bearer abc.def" }
        log.note("ask") { DebugLog.said("getMapSubSet", obj("value" to "9".repeat(500))) }
        log.note("ask") { DebugLog.said("getMapSubSet", obj("mssid" to "5", "value" to "5500,-3000;5500,1500")) }
        log.note("live") { DebugLog.said("30000", obj("trace" to "8800AAAA", "mapId" to "7")) }
        val out = log.text()
        for (x in listOf("Home 5G", "192.168.0.9", "\"aa\"", "tok\"", "\"abc\"", "me@example.com", "abc.def", "9".repeat(80), "5500", "8800AAAA")) assertFalse(x in out, "$x is in: $out")
        for (x in listOf("-40", "600100200", "router", "500 characters")) assertTrue(x in out, "$x is not in: $out")
    }

    @Test fun keepsOnlyTheNewestAndSurvivesBadLines() {
        val log = DebugLog(folder, on = true, limit = 2_000)
        log.note("ask") { error("no") }; repeat(200) { n -> log.note("ask") { "line $n " + "x".repeat(40) } }
        log.settle(); assertTrue(log.size() < 4_300, "${log.size()}")
        log.note("ask") { "line 200 " }; log.crash(IllegalStateException("the end"))
        val out = log.text(); assertTrue("line 199 " in out && "line 1 " !in out && "the end" in out && "DebugLogTest" in out)
        assertTrue(out.indexOf("line 199 ") < out.indexOf("line 200 "))
    }

    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun with(log: DebugLog, work: suspend (EcovacsService, () -> SavedLogin?) -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val web = "http://127.0.0.1:8007"
        var kept: SavedLogin? = null
        val store = object : CredentialStore {
            override suspend fun load() = kept
            override suspend fun save(login: SavedLogin?) { kept = login }
            override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
        }
        val service = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false) }, scope, log = log)
        service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
        withTimeout(30_000) { service.robots.first { list -> list.size == 2 && list.all { it.asked } } }
        try { work(service) { kept } } finally { service.signOut(); scope.cancel() }
    }

    @Test fun recordsWhatWasSaidWithoutWhoSaidIt() {
        val log = DebugLog(folder, on = true)
        with(log) { service, kept ->
            val t = service.robots.value.first { it.name == "T20 Omni" }; val login = kept()!!
            assertEquals(Outcome.Done, service.change(t.id, Change.SaveSchedule(Schedule("", true, 6, 7, List(7) { false }, listOf(t.map!!.rooms.first().id)))))
            control("sched-style/t20-0001/ignored")
            assertIs<Outcome.Failed>(service.change(t.id, Change.SaveSchedule(Schedule("", true, 6, 9, List(7) { false }, emptyList()))))
            val out = File(folder, "out.txt").also { log.export(it, service.snapshot()) }.readText()
            for (x in listOf("setSched_V2", "getSched_V2", "SaveSchedule", "ended: Done", "ended: Failed", "Rejected", "\"T20 Omni\"", "last schedule sent", "live    connected", "account SignedIn", " ms]")) assertTrue(x in out, "$x is not in the record")
            for (x in listOf("test@example.com", "robots\"", login.accessToken, login.uid, login.portal!!.token, login.portal!!.userId, "0123456789abcdef", "t20-0001", t.state.network?.ssid, t.state.network?.ip).filterNotNull())
                assertFalse(x in out, "$x is in the record: ${out.lines().firstOrNull { l -> x in l }?.take(400)}")
        }
    }

    /** Seen on a real T20: an entry without instructions, for a map since deleted, was all it listed until that entry was deleted. */
    @Test fun aBrokenScheduleHidingTheOthersCanBeDeleted() = with(DebugLog(folder)) { service, _ ->
        fun now() = service.robots.value.first { it.name == "T20 Omni" }
        val before = now().state.schedules; assertTrue(before.size > 1)
        control("broken-sched/t20-0001"); service.refresh(now().id)
        val broken = now().state.schedules.single(); assertEquals("", broken.other?.kind); assertTrue(now().state.maps.none { it.id == broken.mapId })
        assertEquals(Outcome.Done, service.change(now().id, Change.DeleteSchedule(broken.id)))
        assertEquals(before.map { it.id }.toSet(), now().state.schedules.map { it.id }.toSet())
    }
}
