package com.mtpali.notification

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

class MqttTest {
    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))
    @Test fun tlsAuthorityOnly() {
        assertEquals("mqtt.example.org:8883", MqttSettings.endpoint("MQTT.example.org").authority)
        assertEquals(443, MqttSettings.endpoint("host.example:443").port)
        for (invalid in listOf("", "host:", "host:0", "ssl://host", "bad host", "user@host", "host/p", "host?token=1", "host:99999")) {
            assertTrue(invalid, runCatching { MqttSettings.endpoint(invalid) }.isFailure)
        }
    }

    @Test fun rolesHaveDistinctStableIdsAndStrongKeys() {
        val key = MqttSettings.newKey()
        assertTrue(MqttSettings.validKey(key))
        assertFalse(MqttSettings.validKey("123456"))
        assertTrue(CryptoBox.isValidPairCode(key))
        assertEquals(23, MqttSettings.clientId(key, true).length)
        assertNotEquals(MqttSettings.clientId(key, true), MqttSettings.clientId(key, false))
        assertEquals(MqttSettings.clientId(key, true), MqttSettings.clientId(key, true))
        assertNotEquals(MqttSettings.clientId(key, true), MqttSettings.clientId(MqttSettings.newKey(), true))
    }

    @Test fun persistentConnectNoWillAndUtf8Login() {
        val packet = input(MqttLink.connectBody("client1", "user", "آزمون", 180))
        assertEquals("MQTT", packet.readUTF())
        assertEquals(4, packet.readUnsignedByte())
        assertEquals(0xc0, packet.readUnsignedByte())
        assertEquals(180, packet.readUnsignedShort())
        assertEquals("client1", packet.readUTF())
        assertEquals("user", packet.readUTF())
        assertEquals("آزمون", packet.readUTF())
        assertEquals(0, packet.available())
    }

    @Test fun boundedFrameReaderPreservesNextPacket() {
        val bytes = ByteArray(1980) { it.toByte() }
        val stream = input(byteArrayOf(0xbc.toByte(), 15) + bytes + byteArrayOf(0))
        assertArrayEquals(bytes, MqttLink.readBody(stream))
        assertEquals(0, MqttLink.readBody(stream).size)
    }

    @Test fun oversizedAndTruncatedPacketsRejected() {
        for (data in listOf(byteArrayOf(1), byteArrayOf(0x81.toByte(), 16),
                byteArrayOf((-1).toByte(), (-1).toByte(), 0))) {
            assertThrows(IOException::class.java) { MqttLink.readBody(input(data)) }
        }
    }
}
