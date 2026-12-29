package app.floorplan.core

import java.net.DatagramSocket
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.ServerSocket
import javax.net.SocketFactory
import kotlin.test.*
import kotlinx.coroutines.*

class SetupReplyTest {
    /** The robot gives one reply per connection, then stops listening. An empty one is a connection that dies. */
    private fun exchange(vararg replies: String) = runBlocking {
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, local).use { web ->
            DatagramSocket(0, local).use { info ->
                val spot = object : Hotspot {
                    override val sockets = SocketFactory.getDefault()
                    override fun udp() = DatagramSocket()
                    override val address = local.hostAddress
                    override val broadcast = address
                    override val infoPort = info.localPort
                    override val webPort = web.localPort
                }
                val robot = async(Dispatchers.IO) {
                  for (reply in replies) {
                    info.soTimeout = 3000
                    val packet = DatagramPacket(ByteArray(512), 512)
                    info.receive(packet)
                    packet.data = """{"ret":"ok","smartType":"MQ_AP","port":33466}""".toByteArray()
                    info.send(packet)
                    web.soTimeout = 3000
                    web.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        assertEquals("POST /rcp.do HTTP/1.1", headers.first())
                        val size = headers.first { it.startsWith("Content-Length:") }.substringAfter(": ").toInt()
                        assertTrue(CharArray(size) { reader.read().toChar() }.concatToString().contains("SetApConfig"))
                        socket.getOutputStream().write(reply.toByteArray())
                    }
                  }
                  web.close()
                }
                var tick = 0L
                val delivery = RobotSetup(spot) { tick++ }.send(emptyMap(), patience = 2L * replies.size)
                robot.await()
                delivery
            }
        }
    }

    @Test fun emptyChunkedResponseDefersToCloud() {
        assertEquals(RobotSetup.Delivery.Unconfirmed, exchange("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\nconnection: close\r\n\r\n0\r\n\r\n"))
    }
    @Test fun lostResponseAfterWriteDefersToCloud() { assertEquals(RobotSetup.Delivery.Unconfirmed, exchange("")) }
    @Test fun lostMessageIsSentAgain() {
        assertEquals(RobotSetup.Delivery.Acknowledged, exchange("", "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n{\"ret\":\"ok\"}"))
    }
    @Test fun normalReplyIsAcknowledged() {
        assertEquals(RobotSetup.Delivery.Acknowledged, exchange("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n{\"ret\":\"ok\"}"))
    }
    @Test fun refusalStillStopsPairing() {
        assertFailsWith<RobotSetup.Refused> { exchange("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n{\"ret\":\"fail\",\"errno\":1}") }
    }
}
