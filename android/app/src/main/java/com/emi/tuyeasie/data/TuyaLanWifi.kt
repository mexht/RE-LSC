package com.emi.tuyeasie.data

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What a device answered to a Wi-Fi change sent over the LAN: accepted or not, and any text it sent with it. */
data class LanWifiReply(val accepted: Boolean, val text: String)

/** The device answered with something that is not a valid Tuya frame for its key. */
class TuyaLanException(message: String) : IOException(message)

/**
 * Sends a device the Wi-Fi it should join over its local Tuya protocol: command 0x0f, `FRM_CFG_WIFI_INFO` in Tuya's
 * device SDK, with `{"ssid","passwd"}`. It reaches firmware that Tuya's cloud cannot move. The payload goes without
 * the 15-byte version header that other commands carry: a 3.3 camera accepted it only that way.
 */
object TuyaLanWifi {
    val VERSIONS = setOf("3.3", "3.4", "3.5")

    private const val PORT = 6668
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val CMD_SESSION_START = 0x03
    private const val CMD_SESSION_RESPONSE = 0x04
    private const val CMD_SESSION_FINISH = 0x05
    private const val CMD_CONFIG_WIFI = 0x0f
    private const val PREFIX_55AA = 0x000055AA
    private const val SUFFIX_55AA = 0x0000AA55
    private const val PREFIX_6699 = 0x00006699
    private const val SUFFIX_6699 = 0x00009966
    private const val NONCE_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_SIZE = 16
    private const val VERSION_HEADER_SIZE = 15

    private val random = SecureRandom()

    /** Blocking. Fails with an [IOException] when the device cannot be reached or answers with a broken frame. */
    fun send(ip: String, version: String, localKey: String, ssid: String, password: String): LanWifiReply {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, PORT), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            return exchange(
                socket.getInputStream(), socket.getOutputStream(), version, localKey, payload(ssid, password)
            ) { size -> ByteArray(size).also(random::nextBytes) }
        }
    }

    internal fun payload(ssid: String, password: String): ByteArray =
        com.alibaba.fastjson.JSONObject(linkedMapOf<String, Any>("ssid" to ssid, "passwd" to password)).toJSONString().toByteArray()

    /** The whole conversation, on any pair of streams. [nextBytes] supplies the session nonce and the 3.5 IVs, in that order. */
    internal fun exchange(
        input: InputStream,
        output: OutputStream,
        version: String,
        localKey: String,
        payload: ByteArray,
        nextBytes: (Int) -> ByteArray
    ): LanWifiReply {
        val key = localKey.toByteArray()
        check(key.size == 16) { "A Tuya local key is 16 bytes, this one is ${key.size}" }
        val reader = DataInputStream(input)
        return when (version) {
            "3.3" -> {
                output.write(frame55(1, CMD_CONFIG_WIFI, ecbEncrypt(key, payload), null))
                val reply = readFrame55(reader, CMD_CONFIG_WIFI, null)
                val body = reply.payload.let { if (startsWithVersion(it, "3.3")) it.copyOfRange(VERSION_HEADER_SIZE, it.size) else it }
                LanWifiReply(reply.retcode == 0, text(if (body.isEmpty()) body else ecbDecrypt(key, body)))
            }
            "3.4" -> {
                val nonce = nextBytes(NONCE_SIZE)
                output.write(frame55(1, CMD_SESSION_START, ecbEncrypt(key, nonce), key))
                val remote = remoteNonce(key, nonce, ecbDecrypt(key, readFrame55(reader, CMD_SESSION_RESPONSE, key).payload))
                output.write(frame55(2, CMD_SESSION_FINISH, ecbEncrypt(key, hmac(key, remote)), key))
                val session = Cipher.getInstance("AES/ECB/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
                    doFinal(xor(nonce, remote))
                }
                output.write(frame55(3, CMD_CONFIG_WIFI, ecbEncrypt(session, payload), session))
                val reply = readFrame55(reader, CMD_CONFIG_WIFI, session)
                val body = if (reply.payload.isEmpty()) reply.payload else ecbDecrypt(session, reply.payload)
                LanWifiReply(reply.retcode == 0, text(withoutVersion(body, "3.4")))
            }
            "3.5" -> {
                val nonce = nextBytes(NONCE_SIZE)
                output.write(frame66(1, CMD_SESSION_START, nonce, key, nextBytes(IV_SIZE)))
                val remote = remoteNonce(key, nonce, readFrame66(reader, CMD_SESSION_RESPONSE, key).payload)
                output.write(frame66(2, CMD_SESSION_FINISH, hmac(key, remote), key, nextBytes(IV_SIZE)))
                val session = gcm(Cipher.ENCRYPT_MODE, key, nonce.copyOfRange(0, IV_SIZE), ByteArray(0), xor(nonce, remote))
                    .copyOfRange(0, 16)
                output.write(frame66(3, CMD_CONFIG_WIFI, payload, session, nextBytes(IV_SIZE)))
                val reply = readFrame66(reader, CMD_CONFIG_WIFI, session)
                LanWifiReply(reply.retcode == 0, text(withoutVersion(reply.payload, "3.5")))
            }
            else -> error("Tuya LAN protocol $version has no Wi-Fi change here")
        }
    }

    private class Frame(val cmd: Int, val retcode: Int, val payload: ByteArray)

    // The device signs its half of the handshake with an HMAC of our nonce; a mismatch means another local key.
    private fun remoteNonce(key: ByteArray, nonce: ByteArray, answer: ByteArray): ByteArray {
        if (answer.size < NONCE_SIZE + 32) throw TuyaLanException("The device's session answer is ${answer.size} bytes, too short")
        if (!MessageDigest.isEqual(answer.copyOfRange(NONCE_SIZE, NONCE_SIZE + 32), hmac(key, nonce))) {
            throw TuyaLanException("The device's session answer does not match its local key")
        }
        return answer.copyOfRange(0, NONCE_SIZE)
    }

    private fun frame55(seq: Int, cmd: Int, payload: ByteArray, hmacKey: ByteArray?): ByteArray {
        val checkSize = if (hmacKey == null) 4 else 32
        val head = ByteBuffer.allocate(16).putInt(PREFIX_55AA).putInt(seq).putInt(cmd).putInt(payload.size + checkSize + 4).array()
        val signed = head + payload
        return signed + check55(signed, hmacKey) + ByteBuffer.allocate(4).putInt(SUFFIX_55AA).array()
    }

    private fun check55(data: ByteArray, hmacKey: ByteArray?): ByteArray =
        if (hmacKey != null) hmac(hmacKey, data)
        else ByteBuffer.allocate(4).putInt(CRC32().apply { update(data) }.value.toInt()).array()

    // Frames for another command (a status push, a heartbeat) can arrive first and are skipped.
    private fun readFrame55(reader: DataInputStream, cmd: Int, hmacKey: ByteArray?): Frame {
        while (true) {
            val head = ByteArray(16).also(reader::readFully)
            val header = ByteBuffer.wrap(head)
            val prefix = header.int
            if (prefix != PREFIX_55AA) throw TuyaLanException("Unexpected frame prefix %08x".format(prefix))
            header.int
            val frameCmd = header.int
            val length = header.int
            val checkSize = if (hmacKey == null) 4 else 32
            if (length < 4 + checkSize + 4) throw TuyaLanException("A $length-byte frame is too short")
            val body = ByteArray(length).also(reader::readFully)
            val signed = head + body.copyOfRange(0, length - checkSize - 4)
            if (!MessageDigest.isEqual(body.copyOfRange(length - checkSize - 4, length - 4), check55(signed, hmacKey))) {
                throw TuyaLanException("A frame from the device failed its checksum")
            }
            if (frameCmd != cmd) continue
            return Frame(frameCmd, ByteBuffer.wrap(body, 0, 4).int, body.copyOfRange(4, length - checkSize - 4))
        }
    }

    private fun frame66(seq: Int, cmd: Int, plaintext: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        check(iv.size == IV_SIZE) { "An AES-GCM frame IV is $IV_SIZE bytes" }
        val head = ByteBuffer.allocate(18).putInt(PREFIX_6699).putShort(0).putInt(seq).putInt(cmd)
            .putInt(IV_SIZE + plaintext.size + TAG_SIZE).array()
        val sealed = gcm(Cipher.ENCRYPT_MODE, key, iv, head.copyOfRange(4, 18), plaintext)
        return head + iv + sealed + ByteBuffer.allocate(4).putInt(SUFFIX_6699).array()
    }

    // The device puts a 4-byte return code in front of the plaintext of every 6699 frame it sends.
    private fun readFrame66(reader: DataInputStream, cmd: Int, key: ByteArray): Frame {
        while (true) {
            val head = ByteArray(18).also(reader::readFully)
            val header = ByteBuffer.wrap(head)
            val prefix = header.int
            if (prefix != PREFIX_6699) throw TuyaLanException("Unexpected frame prefix %08x".format(prefix))
            header.short
            header.int
            val frameCmd = header.int
            val length = header.int
            if (length < IV_SIZE + 4 + TAG_SIZE) throw TuyaLanException("A $length-byte frame is too short")
            val body = ByteArray(length + 4).also(reader::readFully)
            val plain = try {
                gcm(Cipher.DECRYPT_MODE, key, body.copyOfRange(0, IV_SIZE), head.copyOfRange(4, 18), body.copyOfRange(IV_SIZE, length))
            } catch (e: javax.crypto.AEADBadTagException) {
                throw TuyaLanException("A frame from the device failed its authentication tag")
            }
            if (frameCmd != cmd) continue
            return Frame(frameCmd, ByteBuffer.wrap(plain, 0, 4).int, plain.copyOfRange(4, plain.size))
        }
    }

    private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, iv))
            updateAAD(aad)
            doFinal(data)
        }

    private fun ecbEncrypt(key: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/PKCS5Padding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        doFinal(data)
    }

    private fun ecbDecrypt(key: ByteArray, data: ByteArray): ByteArray = try {
        Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(data)
        }
    } catch (e: java.security.GeneralSecurityException) {
        throw TuyaLanException("The device's answer does not decrypt with its key: ${e.message}")
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun xor(a: ByteArray, b: ByteArray) = ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }

    private fun startsWithVersion(data: ByteArray, version: String) =
        data.size >= VERSION_HEADER_SIZE && String(data, 0, 3, Charsets.US_ASCII) == version

    private fun withoutVersion(data: ByteArray, version: String) =
        if (startsWithVersion(data, version)) data.copyOfRange(VERSION_HEADER_SIZE, data.size) else data

    private fun text(data: ByteArray) = String(data, Charsets.UTF_8)
}
