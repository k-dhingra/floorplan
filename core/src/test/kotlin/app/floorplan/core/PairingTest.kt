package app.floorplan.core

import java.net.DatagramSocket
import java.net.URI
import javax.net.SocketFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Runs the real service against fakecloud/server.py. Start it, then use -Dfake=true. */
class PairingTest {
    private class Memory : CredentialStore {
        private var saved: SavedLogin? = null
        override suspend fun load() = saved
        override suspend fun save(login: SavedLogin?) { saved = login }
        override suspend fun deviceId() = "0123456789abcdef0123456789abcdef"
    }
    private object Loopback : HotspotJoiner {
        override suspend fun <T : Any> join(work: suspend (Hotspot) -> T): T? = work(object : Hotspot {
            override val sockets: SocketFactory = SocketFactory.getDefault()
            override fun udp() = DatagramSocket()
            override val address = "127.0.0.1"; override val broadcast = "127.0.0.1"
            override val webPort = 8010; override val infoPort = 8011
        })
    }
    private fun control(path: String) = URI("http://127.0.0.1:8009/$path").toURL().readText()

    @Test fun pairsWithEveryKindOfSetup() = runBlocking {
        if (System.getProperty("fake") != "true") return@runBlocking
        for (kind in listOf("MQ_AP", "MQ_APS", "MQ_APMS", "MQ_APMG", "silent")) {
            control("reset"); control("setup/$kind")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val web = "http://127.0.0.1:8007"
            val service = EcovacsService(Memory(), { Endpoints(web, web, web, "$web/api", "$web/api/appsvr/service/list", "127.0.0.1", 1883, false) }, scope)
            service.start(); service.signIn("test@example.com", "robots", "AU"); service.verify("123456")
            withTimeout(15_000) { service.robots.first { it.size == 2 } }
            val steps = mutableListOf<PairStep>()
            val result = service.pair("Café Wi-Fi", "p@ss \"word\"", Loopback) { steps += it }
            assertIs<PairResult.Paired>(result, "$kind: $result")
            assertEquals(PairStep.entries.toList(), steps, kind)
            assertEquals(3, service.robots.value.size)
            assertEquals(Outcome.Done, service.rename(result.robot, "Upstairs"))
            assertTrue(service.robots.value.any { it.name == "Upstairs" })
            assertEquals(Outcome.Done, service.remove(result.robot))
            assertEquals(2, service.robots.value.size)
            println("paired $kind; robot got ${Regex("\"name\": \"SetApConfig\", \"data\": \\{[^}]*\\}").find(control("log"))?.value}")
            service.signOut(); scope.cancel()
        }
    }
}
