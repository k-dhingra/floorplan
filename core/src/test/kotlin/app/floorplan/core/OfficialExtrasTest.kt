package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

/** Scenarios, several zones, room settings, voices and firmware. Needs fakecloud/server.py and -Dfake=true. */
class OfficialExtrasTest {
    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun last(name: String) = (json.parseToJsonElement(control("log")) as JsonArray).last { it.text("name") == name }.let { (it as JsonObject)["data"] as JsonObject }
    private fun count(name: String) = (json.parseToJsonElement(control("log")) as JsonArray).count { it.text("name") == name }

    private fun with(work: suspend (EcovacsService) -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); control("add-n20/yes")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val web = "http://127.0.0.1:8007"
        var kept: SavedLogin? = null
        val store = object : CredentialStore {
            override suspend fun load() = kept
            override suspend fun save(login: SavedLogin?) { kept = login }
            override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
        }
        val service = EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false) }, scope)
        service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
        withTimeout(30_000) { service.robots.first { list -> list.size == 3 && list.all { it.asked } } }
        try { work(service) } finally { service.signOut(); scope.cancel() }
    }
    private fun EcovacsService.named(name: String) = robots.value.first { it.name == name }
    private suspend fun until(what: String, check: () -> Boolean) = withTimeoutOrNull(25_000) { while (!check()) delay(100); true } ?: fail(what)

    @Test fun startsAScenarioKeptOnTheRobot() = with { service ->
        val t = service.named("T20 Omni"); val ground = t.state.maps.first { it.active }.id
        val mine = t.state.scenarios.single { it.name == "Weeknight" }
        assertEquals(setOf("Weeknight", "Upstairs only"), t.state.scenarios.map { it.name }.toSet()); assertEquals(ground, mine.mapId); assertNotEquals(ground, t.state.scenarios.first { it != mine }.mapId)
        assertEquals(Outcome.Done, service.clean(t.id, CleanPlan(Selection.Saved(mine))))
        assertEquals(obj("act" to "start", "content" to obj("type" to "qcClean", "value" to "5773")), last("clean_V2"))
        assertEquals(Activity.Cleaning, service.named("T20 Omni").state.activity)
        assertFalse(Capability.SavedScenarios in service.named("Ozmo 920").capabilities)
        assertIs<Outcome.Failed>(service.clean(service.named("Ozmo 920").id, CleanPlan(Selection.Saved(t.state.scenarios[0]))))
    }

    @Test fun scenariosAreFoundWhateverTheAnswerLooksLike() = with { service ->
        fun names(robot: String) = service.named(robot).state.scenarios.map { it.name }.toSet()
        val both = setOf("Weeknight", "Upstairs only")
        for ((did, robot) in listOf("t20-0001" to "T20 Omni", "n20-0001" to "N20")) {
            val id = service.named(robot).id; assertEquals(both, names(robot), robot)
            control("scene-style/$did/none"); service.readScenarios(id); assertEquals(emptySet(), names(robot)); assertNull(service.named(robot).state.scenariosUnread)
            control("scene-style/$did/old"); service.readScenarios(id); assertEquals(both, names(robot), "$robot, older firmware")
            control("scene-style/$did/refused"); service.readScenarios(id); assertNotNull(service.named(robot).state.scenariosUnread)
            control("scene-style/$did/usual"); service.refresh(id); assertEquals(both, names(robot)); assertNull(service.named(robot).state.scenariosUnread)
        }
        assertNull(service.named("Ozmo 920").state.scenariosUnread); assertFalse(Capability.SavedScenarios in service.named("Ozmo 920").capabilities)
    }

    @Test fun scenariosAreFoundWhereverTheRobotPutsThem() = with { service ->
        val missed = mutableListOf<String>()
        for ((did, robot) in listOf("n20-0001" to "N20", "t20-0001" to "T20 Omni")) for (style in listOf("hang-type", "quiet-type", "older-type", "flat", "no-content", "bare")) {
            val r = service.named(robot); val map = r.state.maps.first { it.active }.id
            control("scene-style/$did/none"); service.readScenarios(r.id); assertEquals(emptyList(), service.named(robot).state.scenarios)
            control("scene-style/$did/$style"); service.readScenarios(r.id); val s = service.named(robot).state
            if (s.scenariosUnread != null || s.scenarios.singleOrNull { it.name == "Weeknight" && it.mapId == map }?.id != "5773") missed += "$robot, $style"
        }
        assertEquals(emptyList(), missed)
        // Found by the last way of asking, and still started by its number as text.
        val t = service.named("T20 Omni"); assertEquals(Outcome.Done, service.clean(t.id, CleanPlan(Selection.Saved(t.state.scenarios.first { it.name == "Weeknight" }))))
        assertEquals("5773", (last("clean_V2")["content"] as JsonObject).text("value"))
    }

    @Test fun aScenarioThatCannotRunSaysWhy() = with { service ->
        val t = service.named("T20 Omni").id
        control("scene-style/t20-0001/invalid"); service.readScenarios(t); val old = service.named("T20 Omni").state
        assertEquals(listOf("Old rooms"), old.scenariosOff.map { it.name }); assertEquals(emptyList(), old.scenarios)
        control("scene-style/t20-0001/elsewhere"); service.readScenarios(t); val s = service.named("T20 Omni").state
        assertEquals(listOf("Upstairs only"), s.scenarios.map { it.name }); assertEquals(emptyList(), s.scenariosOff)
    }

    @Test fun copiedDetailsHoldEveryAnswer() = with { service ->
        val t = service.named("T20 Omni").id
        control("scene-style/t20-0001/none"); service.readScenarios(t); val asked = service.named("T20 Omni").state.scenariosRaw!!.lines()
        assertEquals(3, asked.size, asked.toString()); assertTrue(asked[0].startsWith("asked {\"type\":\"1,2,4\"}: ")); assertTrue(asked[1].startsWith("asked {\"type\":\"1,2\"}: ")); assertTrue(asked[2].startsWith("asked without a type: "))
        assertTrue(asked.all { "\"code\":0" in it && "\"data\":[]" in it }, asked.toString())
        control("scene-style/t20-0001/refused"); service.readScenarios(t); assertEquals(3, service.named("T20 Omni").state.scenariosRaw!!.lines().count { "bad format" in it })
        // One good answer is enough: nothing more is asked.
        control("scene-style/t20-0001/usual"); val n = count("getQuickCommand"); service.readScenarios(t); assertEquals(n + 1, count("getQuickCommand"))
    }

    /** A real T20 said nothing to the first way of asking, and this app's own question came back looking like another app's. */
    @Test fun silenceIsNotTheEndAndOwnQuestionsAreNotOthers() = with { service ->
        until("no live updates") { count("mqtt-connect") > 0 }; delay(1_000)
        val t = service.named("T20 Omni").id
        control("scene-style/t20-0001/silent"); service.readScenarios(t); val s = service.named("T20 Omni").state
        assertEquals(3, s.scenariosRaw!!.lines().size, s.scenariosRaw); assertTrue(s.scenariosRaw!!.lines().all { "500" in it }, s.scenariosRaw)
        assertNotNull(s.scenariosUnread); assertEquals(Reach.Online, s.reach)
        delay(1_000); assertNull(service.named("T20 Omni").state.scenariosHeard)
    }

    /** What ECOVACS HOME sends for a new scenario has never been published whole, so it is kept word for word when it passes by. */
    @Test fun learnsFromWhatEcovacsHomeSends() = with { service ->
        fun home(command: String, data: String) = control("robot/t20-0001/other-phone/$command/" + java.net.URLEncoder.encode(data, "UTF-8").replace("+", "%20"))
        fun now() = service.named("T20 Omni").state
        until("no live updates") { count("mqtt-connect") > 0 }; delay(1_000)
        control("scene-style/t20-0001/home-only"); service.readScenarios(service.named("T20 Omni").id); assertEquals(emptyList(), now().scenarios)
        home("setQuickCommand", """{"made":"up","content":"1,3,,1,0,30,1,0"}""")
        until("not kept") { now().scenariosHeard.orEmpty().let { "\"made\":\"up\"" in it && "rcp not support" in it } }
        assertFalse("t20-0001" in now().scenariosHeard!!, "a device id in text meant for sharing")
        // Asked in a way this app doesn't know, the robot does list them. From then on this app asks that way too.
        home("getQuickCommand", """{"type":"1,2,3"}"""); until("not learnt") { now().scenarios.any { it.name == "Weeknight" } }
        assertEquals("1,2,3", last("getQuickCommand").text("type")); assertFalse("app sent getBattery" in now().scenariosHeard!!)
    }

    private val two = listOf(Zone(1600f, 2000f, 2600f, 1000f), Zone(5400f, 3000f, 6400f, 2000f))
    @Test fun cleansSeveralZonesInOrder() = with { service ->
        assertEquals(Outcome.Done, service.clean(service.named("T20 Omni").id, CleanPlan(Selection.Zones(two), passes = 2)))
        assertEquals(obj("act" to "start", "type" to "customArea", "content" to "1600,2000,2600,1000;5400,3000,6400,2000;", "count" to 2), last("clean"))
        assertEquals(Outcome.Done, service.clean(service.named("N20").id, CleanPlan(Selection.Zones(two))))
        assertEquals("1600,2000,2600,1000;5400,3000,6400,2000;", (last("clean_V2")["content"] as JsonObject).text("value"))
        val old = service.named("Ozmo 920"); assertFalse(Capability.SeveralZones in old.capabilities); val n = count("clean")
        assertIs<Outcome.Failed>(service.clean(old.id, CleanPlan(Selection.Zones(two)))); assertEquals(n, count("clean"))
        assertEquals(Outcome.Done, service.clean(old.id, CleanPlan(Selection.Zones(two.take(1))))); assertEquals("1600,2000,2600,1000", last("clean").text("content"))
    }

    @Test fun eachRoomCanHaveItsOwnSettings() = with { service ->
        val t = service.named("T20 Omni"); assertTrue(Capability.RoomCare in t.capabilities); assertEquals(RoomCare(1, Suction.Standard, Water.Medium), t.map!!.rooms.first { it.id == 0 }.care)
        val want = RoomCare(2, Suction.MaxPlus, Water.Low)
        assertEquals(Outcome.Done, service.change(t.id, Change.SetRoomCare(0, want)))
        assertEquals("2,2,1", ((last("setMapSet_V2")["subsets"] as JsonArray)[0]).text("cleanset"))
        val rooms = service.named("T20 Omni").map!!.rooms; assertEquals(want, rooms.first { it.id == 0 }.care); assertEquals(RoomCare(1, Suction.Standard, Water.Medium), rooms.first { it.id == 1 }.care); assertEquals("Kitchen", rooms[0].name)
        assertFalse(Capability.RoomCare in service.named("Ozmo 920").capabilities)
    }

    @Test fun carpetAndHotWashOnlyWhereTheyExist() = with { service ->
        val t = service.named("T20 Omni"); assertEquals(Carpet.Automatic, t.state.settings.carpet); assertEquals(true, t.state.settings.hotWash)
        for (c in Carpet.entries.reversed()) { assertEquals(Outcome.Done, service.change(t.id, Change.SetCarpet(c))); assertEquals(c, service.named("T20 Omni").state.settings.carpet) }
        assertEquals(Outcome.Done, service.change(t.id, Change.SetHotWash(false))); val now = service.named("T20 Omni").state.settings
        assertEquals(false, now.hotWash); assertEquals(15, now.washIntervalMinutes)
        for (name in listOf("N20", "Ozmo 920")) assertEquals(emptySet(), service.named(name).capabilities intersect setOf(Capability.CarpetCare, Capability.HotWash), name)
    }

    @Test fun changesTheVoice() = with { service ->
        val t = service.named("T20 Omni"); assertEquals("default", t.state.voice!!.id); assertNull(t.state.voice!!.download)
        assertEquals(listOf("EN", "DE"), service.voiceLanguages(t.id).getOrThrow().map { it.code })
        val calm = service.voices(t.id, "DE").getOrThrow().first { it.id == "v-calm" }
        assertEquals(Outcome.Done, service.change(t.id, Change.UseVoice(calm)))
        assertEquals("v-calm", service.named("T20 Omni").state.voice!!.id); assertEquals("DE", service.named("T20 Omni").state.voice!!.language)
        control("voice-fails/t20-0001"); val kid = service.voices(t.id, "EN").getOrThrow().last()
        assertIs<Outcome.Failed>(service.change(t.id, Change.UseVoice(kid))); assertEquals("v-calm", service.named("T20 Omni").state.voice!!.id)
        assertFalse(Capability.VoicePacks in service.named("Ozmo 920").capabilities)
    }

    @Test fun updatesFirmwareOnlyFromTheDock() = with { service ->
        val t = service.named("T20 Omni"); val new = service.firmware(t.id).getOrThrow()
        assertEquals("1.9.2", new.version); assertTrue("obstacle" in new.notes!!); assertEquals(0, count("ota"), "asking must not install")
        assertNull(service.firmware(service.named("N20").id).getOrThrow().version)
        control("robot/t20-0001/battery/30"); assertIs<Outcome.Failed>(service.act(t.id, Action.UpdateFirmware)); assertEquals(0, count("ota"))
        control("robot/t20-0001/battery/80"); service.clean(t.id, CleanPlan(Selection.WholeHome)); assertIs<Outcome.Failed>(service.act(t.id, Action.UpdateFirmware)); assertEquals(0, count("ota"))
        service.act(t.id, Action.Dock); control("speed/400"); until("not home") { service.named("T20 Omni").state.charging == true }; control("speed/1")
        assertEquals(Outcome.Done, service.act(t.id, Action.UpdateFirmware)); assertEquals(1, count("ota"))
        until("never installed") { service.named("T20 Omni").state.update?.stage == Update.Stage.Installing }
        until("never finished") { service.named("T20 Omni").state.let { it.update == null && it.firmware == "1.9.2" } }
        assertNull(service.firmware(t.id).getOrThrow().version)
    }

    @Test fun anIgnoredUpdateIsSaidToBe() = with { service ->
        control("update-ignored/t20-0001"); assertIs<Outcome.Failed>(service.act(service.named("T20 Omni").id, Action.UpdateFirmware))
    }
}
