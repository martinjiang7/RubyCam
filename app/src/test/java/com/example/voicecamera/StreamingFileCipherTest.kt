package com.example.voicecamera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

class StreamingFileCipherTest {

    @Test
    fun vcenRoundTrip_singleChunk() {
        val pin = "1234".toCharArray()
        val salt = StreamingFileCipher.randomSalt()
        val plain = "Hello VoiceCamera VCEN v1".toByteArray(Charsets.UTF_8)

        val encrypted = ByteArrayOutputStream()
        StreamingFileCipher.encryptingOutputStream(encrypted, pin, salt).use { enc ->
            enc.write(plain)
        }

        val decrypted = decryptVcenAll(encrypted.toByteArray(), pin)
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun vcenRoundTrip_oversizedStreamReads() {
        val pin = "4242".toCharArray()
        val salt = StreamingFileCipher.randomSalt()
        val plain = ByteArray(5000) { (it and 0xFF).toByte() }

        val encrypted = ByteArrayOutputStream()
        StreamingFileCipher.encryptingOutputStream(encrypted, pin, salt, 1024).use { enc ->
            enc.write(plain)
        }
        val wire = encrypted.toByteArray()

        val decrypted = decryptVcenBuffered(wire, pin)
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun vcenRoundTrip_multiChunk() {
        val pin = "5678".toCharArray()
        val salt = StreamingFileCipher.randomSalt()
        val chunkSize = 32
        val plain = ByteArray(chunkSize * 3 + 17) { (it and 0xFF).toByte() }

        val encrypted = ByteArrayOutputStream()
        StreamingFileCipher.encryptingOutputStream(encrypted, pin, salt, chunkSize).use { enc ->
            enc.write(plain)
        }

        val decrypted = decryptVcenAll(encrypted.toByteArray(), pin)
        assertArrayEquals(plain, decrypted)
    }

    /**
     * Mirrors the browser [createBufReader] + [readExact] path: each underlying read may return
     * more bytes than requested; surplus must be retained (unbuffered reads desync the stream).
     */
    private fun decryptVcenBuffered(wire: ByteArray, pin: CharArray): ByteArray {
        var stash = ByteArray(0)
        var pos = 0
        fun readExact(n: Int): ByteArray {
            while (stash.size < n) {
                val take = minOf(65536, wire.size - pos)
                if (take <= 0) {
                    require(stash.size >= n) {
                        "truncated: need $n bytes, have ${stash.size}"
                    }
                    break
                }
                val chunk = wire.copyOfRange(pos, pos + take)
                pos += take
                stash = stash + chunk
            }
            val out = stash.copyOfRange(0, n)
            stash = stash.copyOfRange(n, stash.size)
            return out
        }

        val magic = readExact(4)
        assertEquals("VCEN", String(magic, Charsets.US_ASCII))
        require(readExact(1)[0] == StreamingFileCipher.VERSION)
        val salt = readExact(StreamingFileCipher.SALT_BYTES)
        readExact(4) // chunk plaintext size

        val key = StreamingFileCipher.deriveKey(pin, salt)
        val plainOut = ByteArrayOutputStream()
        while (true) {
            val lenBuf = try {
                readExact(4)
            } catch (_: IllegalArgumentException) {
                break
            }
            val ctLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
            if (ctLen <= 0) break
            val nonce = readExact(StreamingFileCipher.NONCE_BYTES)
            val ct = readExact(ctLen)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(StreamingFileCipher.GCM_TAG_BITS, nonce))
            plainOut.write(cipher.doFinal(ct))
        }
        return plainOut.toByteArray()
    }

    /** JVM mirror of the browser VCEN v1 decrypt loop (for unit tests only). */
    private fun decryptVcenAll(wire: ByteArray, pin: CharArray): ByteArray {
        val input = ByteArrayInputStream(wire)
        val magic = ByteArray(4)
        require(input.read(magic) == 4)
        assertEquals("VCEN", String(magic, Charsets.US_ASCII))
        val version = input.read()
        require(version == StreamingFileCipher.VERSION.toInt())
        val salt = ByteArray(StreamingFileCipher.SALT_BYTES)
        require(input.read(salt) == salt.size)
        val chunkPlainBuf = ByteArray(4)
        require(input.read(chunkPlainBuf) == 4)
        ByteBuffer.wrap(chunkPlainBuf).order(ByteOrder.LITTLE_ENDIAN).int

        val key = StreamingFileCipher.deriveKey(pin, salt)
        val plainOut = ByteArrayOutputStream()
        val lenBuf = ByteArray(4)
        val nonce = ByteArray(StreamingFileCipher.NONCE_BYTES)
        while (true) {
            if (input.read(lenBuf) != 4) break
            val ctLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
            if (ctLen <= 0) break
            require(input.read(nonce) == nonce.size)
            val ct = ByteArray(ctLen)
            var off = 0
            while (off < ctLen) {
                val n = input.read(ct, off, ctLen - off)
                if (n < 0) break
                off += n
            }
            if (off < ctLen) break
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(StreamingFileCipher.GCM_TAG_BITS, nonce))
            plainOut.write(cipher.doFinal(ct))
        }
        return plainOut.toByteArray()
    }
}
