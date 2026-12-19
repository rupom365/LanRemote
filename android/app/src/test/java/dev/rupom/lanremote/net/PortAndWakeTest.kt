package dev.rupom.lanremote.net

import dev.rupom.lanremote.data.Computer
import dev.rupom.lanremote.data.WakeTarget
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class PortAndWakeTest {
    private val mesh = Endpoint("100.96.0.1", 7575, true)
    private val pc = Computer("a", "Desk", true, "192.168.1.5", 7575, true, null, 0,
        listOf(WakeTarget("02:11:22:33:44:55", "192.168.1.255")), mesh)

    @Test fun defaultsStayUnsetAndFollowSettings() {
        val json = pc.toJson()
        for (key in listOf("port", "meshPort", "wakePort")) assertFalse(json.has(key))
        val saved = Computer.fromJson(json, 8877)!!
        assertEquals(8877, saved.port)
        assertEquals(mesh.copy(port = 8877), saved.mesh)
        assertEquals(8989, saved.resolvePorts(8989).mesh!!.port)
        assertEquals(9, WakeOnLan.DEFAULT_PORT)
        assertFalse(saved.hasWakeIp)
    }

    @Test fun explicitPortsSurviveChangesEvenWhenEqualToDefault() {
        val manual = pc.copy(customPort = 7575, customMeshPort = 9090,
            wakeIp = "192.168.1.255", wakePort = 9, wakeMac = "02:00:00:00:00:01")
        val saved = Computer.fromJson(manual.toJson(), 8000)!!.resolvePorts(8080)
        assertEquals(7575, saved.port)
        assertEquals(9090, saved.mesh!!.port)
        assertEquals(9, saved.wakePort)
        assertEquals(manual.wakeMac, saved.effectiveWakeTargets.single().mac)
        assertTrue(saved.hasWakeIp)
        assertFalse(Computer.fromJson(saved.copy(wakeIp = null).toJson())!!.hasWakeIp)
    }

    @Test fun legacyDefaultsAndCustomMesh() {
        val json = JSONObject().put("id","a").put("host",pc.host).put("port",7575)
            .put("mesh","https://100.96.0.1:8800")
        val saved = Computer.fromJson(json)!!
        assertNull(saved.customPort)
        assertEquals(8800, saved.customMeshPort)
        assertEquals(mesh.copy(port = 8800), saved.mesh)
        assertEquals(saved, Computer.fromJson(saved.toJson()))
    }

    @Test fun customWakeOnlySendsMagicPacketToChosenSocket() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { receiver ->
            receiver.soTimeout = 2000
            val saved = pc.copy(wakeIp = loopback.hostAddress, wakePort = receiver.localPort)
            assertTrue(WakeOnLan.sendPackets(saved) { error("Custom target must not broadcast") })
            val packet = DatagramPacket(ByteArray(128), 128)
            receiver.receive(packet)
            assertEquals(102, packet.length)
            assertArrayEquals(ByteArray(6) { -1 }, packet.data.copyOf(6))
            repeat(16) {
                val start = 6 + it * 6
                assertArrayEquals(byteArrayOf(2,17,34,51,68,85),packet.data.copyOfRange(start,start+6))
            }
        }
    }
}
