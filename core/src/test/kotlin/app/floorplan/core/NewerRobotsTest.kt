package app.floorplan.core

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** What the T20 and N20 only understand in its newer form. Needs fakecloud/server.py and -Dfake=true. */
class NewerRobotsTest {
    private fun control(path: String) = java.net.URI("http://127.0.0.1:8009/$path").toURL().readText()

    private fun with(housekeeper: String, work: suspend (EcovacsService) -> Unit) = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset"); control("add-n20/$housekeeper")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val web = "http://127.0.0.1:8007"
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

    @Test fun everyRobotShowsAndEditsItsSchedules() = with("yes") { service ->
        for (name in listOf("T20 Omni", "Ozmo 920", "N20")) {
            val id = service.named(name).id
            fun now() = service.named(name).state.schedules
            assertTrue(Capability.Schedules in service.named(name).capabilities, name)
            assertEquals(listOf(0, 3), now().first { it.id == "1" }.roomIds, name)
            assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(Schedule("", true, 7, 15, List(7) { it < 5 }, listOf(1, 2)))), name)
            val added = now().first { it.hour == 7 }; assertEquals(listOf(1, 2), added.roomIds, name)
            assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(added.copy(minute = 45, roomIds = emptyList()))), name)
            assertEquals(added.copy(minute = 45, roomIds = emptyList()), now().first { it.id == added.id }, name)
            assertEquals(Outcome.Done, service.change(id, Change.DeleteSchedule(added.id)), name)
            assertEquals(2, now().size, name)
        }
    }

    /** A single run in several rooms, picked in no particular order. */
    private fun savesWhenTold(style: String) = with("yes") { service ->
        for ((did, name) in listOf("t20-0001" to "T20 Omni", "ozmo-0001" to "Ozmo 920", "n20-0001" to "N20")) {
            control("sched-style/$did/$style")
            val id = service.named(name).id
            fun now() = service.named(name).state.schedules
            val old = now().first { it.id == "2" }
            assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(old.copy(enabled = true, hour = 18, minute = 45, roomIds = listOf(3, 0, 2)))), "$name edit")
            now().first { it.id == "2" }.let { assertEquals(setOf(0, 2, 3), it.roomIds.toSet()); assertTrue(it.enabled && it.hour == 18 && it.days.none { d -> d }) }
            assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(Schedule("", true, 6, 20, List(7) { false }, listOf(2, 1)))), "$name new")
            assertEquals(3, now().size, name)
        }
    }
    @Test fun savesAScheduleToldBackInRoomOrder() = savesWhenTold("sorted")
    @Test fun savesAScheduleToldBackWithoutDays() = savesWhenTold("blank-once")
    @Test fun savesAScheduleToldBackLate() = savesWhenTold("late")

    @Test fun saysWhatTheRobotStillHasWhenItIgnoresASchedule() = with("yes") { service ->
        control("sched-style/t20-0001/ignored")
        val t = service.named("T20 Omni"); val old = t.state.schedules.first { it.id == "2" }
        val edit = assertIs<Outcome.Failed>(service.change(t.id, Change.SaveSchedule(old.copy(enabled = true, hour = 18)))); assertTrue("09:00" in edit.detail && "off" in edit.detail, edit.detail)
        val new = assertIs<Outcome.Failed>(service.change(t.id, Change.SaveSchedule(old.copy(id = "", hour = 5)))); assertTrue("isn't in its list" in new.detail, new.detail)
        service.named("T20 Omni").state.let { assertTrue("\"hour\":5" in it.scheduleSent!! && "\"sid\"" in it.schedulesRaw!!) }
    }

    private fun lastPlan() = (json.parseToJsonElement(control("log")) as kotlinx.serialization.json.JsonArray).last { it.text("name") == "setSched_V2" }.let { json.parseToJsonElement(((it as kotlinx.serialization.json.JsonObject)["data"] as kotlinx.serialization.json.JsonObject)["content"].text("jsonStr")!!) }

    /** The same words as schedules captured from real robots. */
    @Test fun sendsSchedulesInTheFormRobotsKeepThem() = with("yes") { service ->
        for (name in listOf("T20 Omni", "N20")) {
            val r = service.named(name); fun now() = service.named(name).state.schedules
            suspend fun save(s: Schedule) = assertEquals(Outcome.Done, service.change(r.id, Change.SaveSchedule(s)), name)
            val new = Schedule("", true, 6, 20, List(7) { false }, emptyList())
            save(new); assertEquals(obj("router" to "plan", "content" to obj("type" to "auto")), lastPlan())
            save(new.copy(hour = 7, roomIds = listOf(2, 1))); assertEquals(obj("router" to "plan", "content" to obj("type" to "spotArea", "value" to "2,1", "subtype" to "0", "areaName" to "")), lastPlan())
            val scene = r.state.scenarios.first { it.name == "Weeknight" }
            save(new.copy(hour = 8, other = OtherClean.of(scene))); assertEquals(obj("router" to "plan", "content" to obj("name" to "Weeknight", "type" to "qcClean", "value" to "5773")), lastPlan())
            // From a scenario to rooms and back.
            save(now().first { it.hour == 8 }.copy(other = null, roomIds = listOf(3))); assertEquals(obj("router" to "plan", "content" to obj("type" to "spotArea", "value" to "3", "subtype" to "0", "areaName" to "")), lastPlan())
            save(now().first { it.hour == 8 }.copy(other = OtherClean.of(scene), roomIds = emptyList())); assertEquals("5773", now().first { it.hour == 8 }.other?.value)
        }
        val ozmo = service.named("Ozmo 920"); val scene = service.named("T20 Omni").state.scenarios[0]
        assertIs<Outcome.Failed>(service.change(ozmo.id, Change.SaveSchedule(Schedule("", true, 6, 20, List(7) { false }, emptyList(), other = OtherClean.of(scene)))))
    }

    @Test fun findsAScheduleTheRobotFilesElsewhere() = with("yes") { service ->
        control("sched-style/t20-0001/typed"); val t = service.named("T20 Omni")
        assertEquals(Outcome.Done, service.change(t.id, Change.SaveSchedule(Schedule("", true, 6, 20, List(7) { false }, emptyList(), other = OtherClean.of(t.state.scenarios.first { it.name == "Weeknight" })))))
        service.refresh(t.id); assertTrue(service.named("T20 Omni").state.schedules.any { it.hour == 6 })
    }

    @Test fun aScheduleThatSaysNothingIsNotAWholeHome() = with("yes") { service ->
        control("odd-sched/t20-0001"); control("sched-state/t20-0001/1/2"); val id = service.named("T20 Omni").id; service.refresh(id)
        fun now(sid: String) = service.named("T20 Omni").state.schedules.first { it.id == sid }
        assertEquals("", now("8").other?.kind); assertEquals(Schedule.Invalid.RoomsChanged, now("1").invalid); assertNull(now("2").invalid)
        assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(now("1").copy(roomIds = listOf(1))))); assertNull(now("1").invalid)
        assertEquals(Outcome.Done, service.change(id, Change.DeleteSchedule("8")))
    }

    @Test fun aScheduledScenarioIsNotCalledWholeHomeAndSurvivesAnEdit() = with("yes") { service ->
        control("scene-sched/t20-0001")
        val id = service.named("T20 Omni").id; service.refresh(id)
        fun now() = service.named("T20 Omni").state.schedules.first { it.id == "9" }
        val was = assertNotNull(now().other); assertEquals("5773", was.value)
        assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(now().copy(enabled = false, hour = 21))))
        assertEquals(was, now().other); assertTrue(!now().enabled && now().hour == 21)
        assertTrue(service.named("T20 Omni").state.schedules.filter { it.id != "9" }.all { it.other == null })
    }

    @Test fun offersOnlyWhatTheHardwareHas() = with("yes") { service ->
        val station = setOf(Capability.EmptyDustbin, Capability.AutoEmpty, Capability.WashMop, Capability.DryMop, Capability.DryingDuration, Capability.WashInterval)
        val n20 = service.named("N20"); println("N20: ${n20.capabilities}")
        assertEquals(emptySet(), n20.capabilities intersect (station + setOf(Capability.ObstacleDetection, Capability.VoiceAssistant, Capability.EdgeDeepClean, Capability.WorkMode)))
        assertTrue(n20.capabilities.containsAll(setOf(Capability.Suction, Capability.Water, Capability.CarpetBoost, Capability.ChildLock, Capability.Volume, Capability.ContinuousCleaning, Capability.Schedules)))
        assertFalse(n20.state.consumables.any { it.part == Part.DustBag })
        assertIs<Outcome.Failed>(service.act(n20.id, Action.WashMop))
        assertTrue(service.named("T20 Omni").capabilities.containsAll(station + setOf(Capability.ObstacleDetection, Capability.VoiceAssistant, Capability.EdgeDeepClean, Capability.WorkMode)))
        assertEquals(emptySet(), service.named("Ozmo 920").capabilities intersect station)
    }

    private suspend fun until(what: String, check: () -> Boolean) = withTimeoutOrNull(20_000) { while (!check()) delay(100); true } ?: fail(what)
    private fun Robot.home() = state.activity == Activity.Charging || state.activity == Activity.Docked

    @Test fun quickMapKeepsTheOldMapAndAddsOne() {
        for (name in listOf("T20 Omni", "N20")) with("yes") { service ->
            val id = service.named(name).id
            fun maps() = service.named(name).state.maps
            val before = maps().map { it.id }
            assertTrue(Capability.QuickMap in service.named(name).capabilities, name)
            assertEquals(false, service.named(name).state.settings.multiMap, name)
            assertEquals(Outcome.Done, service.act(id, Action.QuickMap), name)
            assertTrue(service.named(name).state.mapping, name)
            assertEquals(true, service.named(name).state.settings.multiMap, name)
            control("speed/400")
            until("$name: no new map") { maps().size == before.size + 1 && maps().any { it.active && it.id !in before } }
            assertTrue(maps().map { it.id }.containsAll(before), name)
            val new = maps().first { it.active }
            until("$name: still out") { service.named(name).home() }
            assertFalse(service.named(name).state.mapping, name)
            assertEquals(Outcome.Done, service.change(id, Change.RenameMap(new.id, "Granny flat")), name)
            assertEquals("Granny flat", maps().first { it.id == new.id }.name)
            assertEquals(Outcome.Done, service.change(id, Change.UseMap(before[0])), name)
            assertEquals(before[0], maps().first { it.active }.id, name)
            assertEquals(Outcome.Done, service.change(id, Change.DeleteMap(new.id)), name)
            assertEquals(before, maps().map { it.id }, name)
        }
    }

    @Test fun quickMapNeverRisksAMap() = with("yes") { service ->
        control("refuse-multi/t20-0001")
        assertIs<Outcome.Failed>(service.act(service.named("T20 Omni").id, Action.QuickMap))
        assertFalse(control("log").contains("quickBuilding"), "sent although the old map could be lost")
    }

    @Test fun aFourthMapReplacesOnlyTheOneChosen() = with("yes") { service ->
        val id = service.named("T20 Omni").id
        fun maps() = service.named("T20 Omni").state.maps
        control("speed/400")
        repeat(2) { n ->
            assertEquals(Outcome.Done, service.act(id, Action.QuickMap))
            until("map ${n + 3}") { maps().size == n + 3 && service.named("T20 Omni").home() }
        }
        val (kept, doomed) = maps(); val extra = maps().single { it.temporary }
        assertEquals(Outcome.Done, service.change(id, Change.ReplaceMap(extra.id, doomed.id)))
        assertEquals(setOf(kept.id, extra.id), maps().map { it.id }.toSet() intersect setOf(kept.id, doomed.id, extra.id))
        assertEquals(3, maps().size); assertTrue(maps().none { it.temporary })
    }

    @Test fun aRobotThatCannotQuickMapSaysSo() {
        for (how in listOf("no", "ignored", "ordinary")) with(how) { service ->
            val id = service.named("N20").id; val before = service.named("N20").state.maps
            val result = service.act(id, Action.QuickMap)
            println("quick map, $how: $result"); assertIs<Outcome.Failed>(result, how)
            assertFalse(Capability.QuickMap in service.named("N20").capabilities, how)
            until("$how: left cleaning") { service.named("N20").state.activity != Activity.Cleaning }
            assertEquals(before, service.named("N20").state.maps, how)
        }
        with("yes") { service -> assertFalse(Capability.QuickMap in service.named("Ozmo 920").capabilities) }
    }

    @Test fun aFirstMapNeedsNoSecondFloor() = with("yes") { service ->
        control("no-maps/n20-0001"); val id = service.named("N20").id; service.refresh(id)
        assertEquals(emptyList(), service.named("N20").state.maps)
        assertEquals(Outcome.Done, service.act(id, Action.QuickMap))
        assertEquals(false, service.named("N20").state.settings.multiMap)
    }

    @Test fun schedulesRememberTheirFloor() = with("yes") { service ->
        val id = service.named("T20 Omni").id
        fun now() = service.named("T20 Omni").state
        val ground = now().maps.first { it.active }.id; val up = now().maps.first { !it.active }.id
        val old = now().schedules.first { it.id == "1" }; assertEquals(ground, old.mapId)
        assertEquals(Outcome.Done, service.change(id, Change.UseMap(up)))
        assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(old.copy(enabled = false))))
        assertEquals(ground, now().schedules.first { it.id == "1" }.mapId)
        assertEquals(Outcome.Done, service.change(id, Change.SaveSchedule(Schedule("", true, 6, 5, List(7) { true }, listOf(2)))))
        assertEquals(up, now().schedules.first { it.hour == 6 }.mapId)
        val sent = (json.parseToJsonElement(control("log")) as kotlinx.serialization.json.JsonArray).last { it.text("name") == "setSched_V2" } as kotlinx.serialization.json.JsonObject
        assertEquals(1, sent["data"].num("index"), "the map's own slot")
    }

    @Test fun housekeeperRunsOnTheN20() = with("yes") { service ->
        val n = service.named("N20"); assertTrue(Capability.Housekeeper in n.capabilities)
        assertFalse(Capability.Housekeeper in service.named("Ozmo 920").capabilities)
        assertEquals(Outcome.Done, service.clean(n.id, CleanPlan(Selection.Housekeeper)))
        assertEquals(Activity.Cleaning, service.named("N20").state.activity)
    }

    @Test fun anN20WithoutHousekeeperSaysSo() {
        for (how in listOf("no", "ignored", "ordinary")) with(how) { service ->
            val result = service.clean(service.named("N20").id, CleanPlan(Selection.Housekeeper))
            println("$how: $result"); assertIs<Outcome.Failed>(result, how)
            // It isn't offered again after the robot has shown it can't.
            service.refresh(service.named("N20").id)
            assertFalse(Capability.Housekeeper in service.named("N20").capabilities, how)
        }
    }
}
