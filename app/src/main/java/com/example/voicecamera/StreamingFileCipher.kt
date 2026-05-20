package com.example.voicecamera

import android.util.Base64
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * VCEN v1 — streaming AES-256-GCM file encryption for LAN HTTP transfer.
 *
 * Wire format:
 * ```
 * "VCEN" (4) | version 0x01 (1) | salt (16) | chunk_plaintext_size LE u32 (4)
 * repeat: ciphertext_len LE u32 (4) | nonce (12) | ciphertext (N)
 * ```
 * Each chunk uses a fresh GCM nonce (first 4 bytes zero, last 8 = big-endian chunk index).
 * [Cipher.doFinal] output is ciphertext || 128-bit GCM tag (standard JCE layout).
 *
 * Security: a 4-digit PIN has limited entropy. This protects passive LAN sniffing, not offline
 * brute force if an attacker captures ciphertext. HTTP session cookie is still required for access.
 */
object StreamingFileCipher {
    const val MAGIC = "VCEN"
    const val VERSION: Byte = 0x01
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val DEFAULT_CHUNK_PLAINTEXT = 256 * 1024
    const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_BITS = 256
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"

    fun randomSalt(): ByteArray {
        val salt = ByteArray(SALT_BYTES)
        java.security.SecureRandom().nextBytes(salt)
        return salt
    }

    fun deriveKey(pin: CharArray, salt: ByteArray): SecretKey {
        require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
        val spec = PBEKeySpec(pin, salt, PBKDF2_ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    fun saltBase64(salt: ByteArray): String =
        Base64.encodeToString(salt, Base64.NO_WRAP)

    /**
     * Wraps [out]: writes the VCEN header, then encrypts all writes in [chunkPlaintextSize] blocks.
     * Caller must close this stream (flushes the final partial chunk).
     */
    fun encryptingOutputStream(
        out: OutputStream,
        pin: CharArray,
        salt: ByteArray,
        chunkPlaintextSize: Int = DEFAULT_CHUNK_PLAINTEXT,
    ): OutputStream {
        val key = deriveKey(pin, salt)
        return VcenEncryptingOutputStream(out, key, salt, chunkPlaintextSize)
    }

    private class VcenEncryptingOutputStream(
        private val out: OutputStream,
        private val key: SecretKey,
        salt: ByteArray,
        private val chunkPlaintextSize: Int,
    ) : OutputStream() {
        private val buffer = ByteArray(chunkPlaintextSize)
        private var bufferPos = 0
        private var chunkIndex = 0L
        private var closed = false

        init {
            writeHeader(salt, chunkPlaintextSize)
        }

        override fun write(b: Int) {
            val single = byteArrayOf(b.toByte())
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("stream closed")
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val space = chunkPlaintextSize - bufferPos
                val take = minOf(remaining, space)
                System.arraycopy(b, offset, buffer, bufferPos, take)
                bufferPos += take
                offset += take
                remaining -= take
                if (bufferPos == chunkPlaintextSize) {
                    flushChunk(buffer, chunkPlaintextSize)
                    bufferPos = 0
                }
            }
        }

        override fun flush() {
            if (closed) return
            out.flush()
        }

        override fun close() {
            if (closed) return
            closed = true
            if (bufferPos > 0) {
                flushChunk(buffer, bufferPos)
                bufferPos = 0
            }
            out.flush()
        }

        private fun writeHeader(salt: ByteArray, chunkSize: Int) {
            out.write(MAGIC.toByteArray(Charsets.US_ASCII))
            out.write(VERSION.toInt())
            out.write(salt)
            val sizeBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(chunkSize).array()
            out.write(sizeBuf)
        }

        private fun flushChunk(plain: ByteArray, len: Int) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val nonce = nonceForChunk(chunkIndex)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            val ciphertext = cipher.doFinal(plain, 0, len)
            val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(ciphertext.size).array()
            out.write(lenBuf)
            out.write(nonce)
            out.write(ciphertext)
            chunkIndex++
        }

        companion object {
            fun nonceForChunk(index: Long): ByteArray {
                val nonce = ByteArray(NONCE_BYTES)
                var v = index
                for (i in NONCE_BYTES - 1 downTo 4) {
                    nonce[i] = (v and 0xFF).toByte()
                    v = v ushr 8
                }
                return nonce
            }
        }
    }
}
