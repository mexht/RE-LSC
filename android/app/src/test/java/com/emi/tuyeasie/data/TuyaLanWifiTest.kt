package com.emi.tuyeasie.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// Expected bytes come from tinytuya's own packer: .agents/skills/tuya-lan-probe/gen_lan_vectors.py prints them.
class TuyaLanWifiTest {
    private val localKey = "0123456789abcdef"
    private val payload = TuyaLanWifi.payload("home", "pass1234")
    private val localNonce = ByteArray(16) { it.toByte() }
    private val ivs = List(3) { index -> ByteArray(12) { (0x10 + index).toByte() } }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private fun run(version: String, device: String, random: List<ByteArray>): Pair<LanWifiReply, String> {
        val sent = ByteArrayOutputStream()
        val queue = ArrayDeque(random)
        val reply = TuyaLanWifi.exchange(ByteArrayInputStream(hex(device)), sent, version, localKey, payload) { size ->
            queue.removeFirst().also { assertEquals(size, it.size) }
        }
        assertEquals("every nonce and IV was used", 0, queue.size)
        return reply to sent.toByteArray().toHex()
    }

    @Test
    fun payloadIsTheSsidAndPasswordInOrder() {
        assertEquals("""{"ssid":"home","passwd":"pass1234"}""", String(payload))
    }

    @Test
    fun protocol33SendsOneFrameAndSkipsAStatusPush() {
        val (reply, sent) = run("3.3", V33_DEVICE_OK, emptyList())
        assertEquals(V33_SENT, sent)
        assertEquals(LanWifiReply(true, ""), reply)
    }

    @Test
    fun protocol33RefusalCarriesTheDevicesText() {
        val (reply, _) = run("3.3", V33_DEVICE_REFUSED, emptyList())
        assertEquals(LanWifiReply(false, "parse data error"), reply)
    }

    @Test
    fun protocol34NegotiatesASessionFirst() {
        val (reply, sent) = run("3.4", V34_DEVICE_OK, listOf(localNonce))
        assertEquals(V34_SENT, sent)
        assertEquals(LanWifiReply(true, ""), reply)
    }

    @Test
    fun protocol35NegotiatesAnAesGcmSessionFirst() {
        val (reply, sent) = run("3.5", V35_DEVICE_OK, listOf(localNonce) + ivs)
        assertEquals(V35_SENT, sent)
        assertEquals(LanWifiReply(true, ""), reply)
    }

    @Test
    fun aSessionAnswerForAnotherKeyIsRejected() {
        val sent = ByteArrayOutputStream()
        assertThrows(TuyaLanException::class.java) {
            TuyaLanWifi.exchange(ByteArrayInputStream(hex(V34_DEVICE_OK)), sent, "3.4", "fedcba9876543210", payload) { localNonce }
        }
    }

    @Test
    fun aCorruptedFrameIsRejected() {
        val corrupted = V33_DEVICE_REFUSED.replaceRange(40, 42, "00")
        assertThrows(TuyaLanException::class.java) { run("3.3", corrupted, emptyList()) }
    }

    private companion object {
        const val V33_SENT = "000055aa000000010000000f00000038238e1d968988e5c71d11470fe8d9927349756c3e3abca89b15198167b0295ac9cefbd64f41e118e4a537c489bab07ff65016a0240000aa55"
        const val V33_DEVICE_OK = "000055aa00000007000000080000002c00000000c27ee03f8be481e63320de7dc6eb429664215f365b0dad6b2ac8fab15b1d40bde9f542500000aa55000055aa000000080000000f0000000c00000000994801e40000aa55"
        const val V33_DEVICE_REFUSED = "000055aa000000080000000f0000002c00000001999c1bcdbfc88106f3b313d05304567f377222e061a924c591cd9c27ea163ed4dcc8354f0000aa55"
        const val V34_SENT = "000055aa000000010000000300000044a07999f0e2bfbe16f99593e984a449b7377222e061a924c591cd9c27ea163ed484a896dcb29647fa6e5c5024c9533704640e90001c9f4d52f8b4480cc12648340000aa55000055aa0000000200000005000000541b3940106e88c2074dd243e0928a320b71cc6856ddabdc15ee092a5cfa1ea535377222e061a924c591cd9c27ea163ed4da3bfb3105635a9f49c4fad3899e5fe5e9a4b8c7be115d9cb7299a92982bcaaa0000aa55000055aa000000030000000f000000543b8fc5b7d0b0491f01848db12c3c2f6c14dc648e62f800cf6992b1fa194175f4a9e45049d21ba5116ec6116903c4639614bac2d3625333397b07bf9d93fccb6d1133d1be486df4e7c8d44aa37977f73a0000aa55"
        const val V34_DEVICE_OK = "000055aa00000001000000040000006800000000938f3d8e1d412d55ebe9bf61ea1b0ea6133d7ef10fca101a5416af7bf5abf5cc204370fd8642db07ea0c5c880c5bce11377222e061a924c591cd9c27ea163ed41101aac35f79a262faab4ebbb4b7fc1087cce7c0b67323c8c7915291cd607d820000aa55000055aa000000020000000f00000028000000005b84b93214e6196ca4ff8692615b3193b920fe5c1d5526ed034fe553652dee690000aa55"
        const val V35_SENT = "00006699000000000001000000030000002c101010101010101010101010baf4d6c2ddae392fe76cd92248fdb6fd2b3a6e163b0681862e8db6092b8cfe6a0000996600006699000000000002000000050000003c1111111111111111111111115b160be941f7b7f703dce65f767a5e768b537e7d3643d34a9f2c6b730a5e88d017af3e366e2951a99476909c6cd51ba900009966000066990000000000030000000f0000003f121212121212121212121212b6c17743e2957bd2fb9985b9fbb93d4ce964aad86e7f60c503760cc9d6a430baf2c6a70cf0905c892eeca0b995ab52c53ec00a00009966"
        const val V35_DEVICE_OK = "000066990000000000010000000400000050404040404040404040404040ea8dd73180375cd33f8ce56e74ac80077d2bedfd5a46eeaa5240062c9d2aa11530f4f2204a6722d664bae5ae6daaf6803d8a9505b7154b6f1d9bc37f3e64d14dd4f7b00000009966000066990000000000020000000f0000002041414141414141414141414169375c6dd9092b0fde49272a16b85684240a6d1100009966"
    }
}
