package com.emi.tuyeasie.data

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TuyaLanScannerTest {
    private fun frame55aa(json: String): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(20 + payload.size + 8)
            .putInt(0x000055AA)
            .putInt(0)
            .putInt(0)
            .putInt(payload.size + 8)
            .putInt(0)
            .put(payload)
            .putInt(0)
            .putInt(0x0000AA55)
            .array()
    }

    @Test
    fun fallsBackToPacketSourceIpWhenBroadcastIpIsMalformed() {
        val prefixed = frame55aa("""{"gwId":"dev1","ip":"addr:192.168.178.152","version":"3.3"}""")
        val result = TuyaLanScanner.decodeBroadcast(prefixed, prefixed.size, "192.168.178.152")
        assertEquals("dev1" to LanDiscoveryResult("192.168.178.152", "3.3", null, null), result)

        val zero = frame55aa("""{"gwId":"dev2","ip":"0.0.0.0","version":"3.4"}""")
        val zeroResult = TuyaLanScanner.decodeBroadcast(zero, zero.size, "192.168.1.42")
        assertEquals("dev2" to LanDiscoveryResult("192.168.1.42", "3.4", null, null), zeroResult)
    }

    @Test
    fun usesValidBroadcastIpAndDropsPacketWithNoValidIp() {
        val valid = frame55aa("""{"gwId":"dev3","ip":"10.0.0.5","version":"3.5"}""")
        val result = TuyaLanScanner.decodeBroadcast(valid, valid.size, "10.0.0.9")
        assertEquals("dev3" to LanDiscoveryResult("10.0.0.5", "3.5", null, null), result)

        val bad = frame55aa("""{"gwId":"dev4","ip":"addr:192.168.178.152"}""")
        assertNull(TuyaLanScanner.decodeBroadcast(bad, bad.size, null))
    }
}
