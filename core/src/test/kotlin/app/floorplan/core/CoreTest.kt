package app.floorplan.core

import java.io.File
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    @Test fun signsLikeTheOfficialApp() {
        // md5("KEY" + "a=1b=2c=3" + "SECRET")
        val signed = sign(mapOf("c" to "3", "a" to "1"), mapOf("b" to "2"), "KEY", "SECRET")
        assertEquals(md5("KEYa=1b=2c=3SECRET"), signed["authSign"])
        assertEquals(setOf("a", "c", "authSign", "authAppkey"), signed.keys)
    }

    @Test fun routesCountries() {
        fun at(c: String) = Endpoints.forCountry(c)
        assertEquals("https://portal-ww.ecouser.net", at("AU").portal)
        assertEquals("https://gl-au-api.ecovacs.com", at("au").login)
        assertEquals("https://gl-uk-api.ecovacs.com", at("GB").login)
        assertEquals("https://portal-eu.ecouser.net", at("GB").portal)
        assertEquals("mq-na.ecouser.net", at("US").mqttHost)
        assertEquals("https://portal.ecouser.net", at("CN").portal)
    }

    @Test fun progressCodesAreNotFaults() {
        assertNull(fault(0)); assertNull(fault(100)); assertNull(fault(1024))
        assertEquals("Main brush is tangled", fault(109)!!.message)
    }

    @Test fun parsesBothOutlineFormats() {
        val expected = listOf(Point(-442f, 2910f), Point(1214f, 982f))
        assertEquals(expected, points("-442,2910;1214,982"))
        assertEquals(expected, points("[-442, 2910, 1214, 982]"))
    }

    @Test fun switchingMapsForgetsTheOldOne() {
        val store = MapStore()
        store.use("1"); store.rooms[1] = RoomArea(1, "Kitchen", points("0,0;0,1;1,1"))
        store.use("1"); assertEquals(1, store.rooms.size)
        store.use("2"); assertTrue(store.rooms.isEmpty())
    }

    @Test fun pinAcceptsOnlyTheEcovacsKeyForItsOwnHosts() {
        val factory = CertificateFactory.getInstance("X.509")
        val real = javaClass.getResourceAsStream("/ecovacs-mqtt.pem")!!.use { factory.generateCertificate(it) as X509Certificate }
        Pin("mq-ww.ecouser.net").checkServerTrusted(arrayOf(real), "RSA")
        assertFailsWith<CertificateException> { Pin("mq-ww.example.com").checkServerTrusted(arrayOf(real), "RSA") }
        assertFailsWith<CertificateException> { Pin("a.b.ecouser.net").checkServerTrusted(arrayOf(real), "RSA") }
        val other = File(System.getProperty("java.home"), "lib/security/cacerts")
        val store = java.security.KeyStore.getInstance(other, null as CharArray?)
        val stranger = store.aliases().asSequence().map { store.getCertificate(it) as X509Certificate }.first { runCatching { it.checkValidity() }.isSuccess }
        assertFailsWith<CertificateException> { Pin("mq-ww.ecouser.net").checkServerTrusted(arrayOf(stranger), "RSA") }
    }

    /** A made-up account must be refused as a bad login, which shows the signature and encryption were accepted. */
    @Test fun realLoginServerUnderstandsUs() = kotlinx.coroutines.runBlocking {
        if (System.getProperty("live") != "true") return@runBlocking
        val cloud = Cloud(Endpoints.forCountry("AU"), "0123456789abcdef0123456789abcdef", "AU", System::currentTimeMillis, Cloud.client())
        val refused = assertFailsWith<LoginRefused> { cloud.login("floorplan-${System.nanoTime()}@example.com", "not-a-real-password") }
        println("real server said ${refused.code}: ${refused.message}")
        assertTrue(wrongPassword(refused.code), "${refused.code} ${refused.message}")
    }

    /** Handshake only, no login. Run with -Dlive=true. */
    @Test fun realBrokerPresentsThePinnedKey() {
        if (System.getProperty("live") != "true") return
        for (region in listOf("ww", "eu", "na", "as")) {
            val host = "mq-$region.ecouser.net"
            (LiveUpdates.pinned(host).createSocket(Socket(host, 443), host, 443, true) as SSLSocket).use { it.startHandshake(); assertTrue(it.session.isValid) }
        }
    }
}
