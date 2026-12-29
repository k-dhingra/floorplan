package app.floorplan.core

import java.net.URI
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class AccountTest {
    @Test fun passwordRuleMatchesTheOfficialApp() {
        for (ok in listOf("Robots12", "robots1!", "ROBOTS1!", "Robots!!", "a1!".repeat(10))) assertTrue(goodPassword(ok), ok)
        for (bad in listOf("Robot1!", "robots12", "ROBOTS12", "Robotsss", "12345678", "", "Aa1" + "x".repeat(30))) assertFalse(goodPassword(bad), bad)
    }

    private class Memory(private val others: Set<String> = emptySet()) : CredentialStore {
        var saved: SavedLogin? = null
        override suspend fun load() = saved
        override suspend fun save(login: SavedLogin?) { saved = login }
        override suspend fun taken(uid: String) = uid in others
        override suspend fun deviceId() = "fedcba9876543210fedcba9876543210"
    }
    private fun control(path: String) = URI("http://127.0.0.1:8009/$path").toURL().readText()
    private fun calls(name: String) = Regex("\"name\": \"$name\"").findAll(control("log")).count()
    private fun service(store: CredentialStore, scope: CoroutineScope): EcovacsService {
        val web = "http://127.0.0.1:8007"
        return EcovacsService(store, { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false) }, scope)
    }

    /** Against fakecloud/server.py, with -Dfake=true. */
    @Test fun resetsWhileSignedIn() = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(Memory(), scope)
        service.start(); service.signIn("test@example.com", "robots", "AU"); assertEquals(Outcome.Done, service.verify("123456"))
        withTimeout(15_000) { service.robots.first { it.size == 2 } }

        assertIs<Outcome.Failed>(service.resetPassword("654321", "Robots12"), "no code was asked for yet")
        assertEquals(Outcome.Failed(Outcome.Reason.UnknownEmail, ""), service.sendResetCode("nobody@example.com", "AU"))
        assertEquals(Outcome.Done, service.sendResetCode("test@example.com", "AU"))
        assertIs<Outcome.Failed>(service.resetPassword("000000", "Robots12"))
        assertEquals("The new password must be different, code 1016", (service.resetPassword("654321", "robots") as Outcome.Failed).detail)
        val spent = calls("user/checkEmailVerifyByScene")
        assertEquals(Outcome.Done, service.resetPassword("654321", "Robots12"))
        assertEquals(spent, calls("user/checkEmailVerifyByScene"), "the code was spent twice")

        val connections = calls("mqtt-connect")
        assertEquals(Outcome.Failed(Outcome.Reason.WrongPassword, "Incorrect password. One more login attempt left before lockout."), service.signIn("test@example.com", "robots", "AU"))
        assertEquals(Outcome.Done, service.signIn("test@example.com", "Robots12", "AU"))
        withTimeout(15_000) { while (calls("mqtt-connect") == connections) delay(100) }
        delay(1_000)
        assertEquals(Session.SignedIn("test@example.com", "AU"), service.session.value)
        assertEquals(0, calls("mqtt-takeover"), "the old connection was still open")
        service.signOut(); scope.cancel()
    }

    @Test fun refusesAnAccountAnotherProfileHolds() = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        control("reset")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = Memory(setOf("u-long-0001"))
        val service = service(store, scope)
        service.start(); service.signIn("test@example.com", "robots", "AU")
        assertEquals(Outcome.Reason.AlreadyAdded, (service.verify("123456") as Outcome.Failed).reason)
        assertNull(store.saved); assertEquals(0, calls("mqtt-connect"))
        scope.cancel()
    }

    /** Asks the real servers about a made-up address and a made-up ticket. Each must be understood and refused. Run with -Dlive=true. */
    @Test fun realServerUnderstandsReset() = runBlocking {
        if (System.getProperty("live") != "true") return@runBlocking
        val cloud = Cloud(Endpoints.forCountry("AU"), "0123456789abcdef0123456789abcdef", "AU", System::currentTimeMillis, Cloud.client())
        val email = "floorplan-${System.nanoTime()}@example.com"
        assertFailsWith<UnknownEmail> { cloud.sendResetCode(email) }
        assertEquals("1012", assertFailsWith<LoginRefused> { cloud.resetTicket(email, "000000") }.code)
        println("set password: " + assertFailsWith<LoginRefused> { cloud.setPassword("made-up-ticket", "Robots12") }.message)
    }
}
