package com.example.voicecamera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class TransferFileCacheTest {

    @Test
    fun streamPlain_cachesAndServesRange() {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory("vc-plain-cache").toFile()
        val source = File(root, "sample.bin")
        val plain = ByteArray(8192) { (it * 7 and 0xFF).toByte() }
        source.writeBytes(plain)

        val item =
            RemoteMediaFile(
                displayName = "sample.bin",
                file = source,
                contentUri = null,
                sizeBytes = plain.size.toLong(),
                lastModifiedMs = source.lastModified(),
            )
        val cacheDir = File(root, "cache")
        val cache = TransferFileCache(context, cacheDir)

        val fullOut = ByteArrayOutputStream()
        cache.streamPlain(item, fullOut, HttpByteRange(0, plain.lastIndex.toLong()))
        assertArrayEquals(plain, fullOut.toByteArray())
        assertEquals(plain.size.toLong(), cache.partialLength(item))

        val mid = 3500L
        val rangeOut = ByteArrayOutputStream()
        cache.streamPlain(item, rangeOut, HttpByteRange(mid, plain.lastIndex.toLong()))
        assertArrayEquals(plain.copyOfRange(mid.toInt(), plain.size), rangeOut.toByteArray())

        root.deleteRecursively()
    }

    @Test
    fun streamPlain_clientAheadOfCache_streamsSuffix() {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory("vc-ahead-cache").toFile()
        val source = File(root, "ahead.bin")
        val plain = ByteArray(6000) { it.toByte() }
        source.writeBytes(plain)

        val item =
            RemoteMediaFile(
                displayName = "ahead.bin",
                file = source,
                contentUri = null,
                sizeBytes = plain.size.toLong(),
                lastModifiedMs = source.lastModified(),
            )
        val cacheDir = File(root, "cache")
        val cache = TransferFileCache(context, cacheDir)

        cache.streamPlain(item, ByteArrayOutputStream(), HttpByteRange(0, 1999))
        assertEquals(2000L, cache.partialLength(item))

        val aheadOut = ByteArrayOutputStream()
        cache.streamPlain(item, aheadOut, HttpByteRange(2500, plain.lastIndex.toLong()))
        assertArrayEquals(plain.copyOfRange(2500, plain.size), aheadOut.toByteArray())
        assertEquals(2000L, cache.partialLength(item))

        root.deleteRecursively()
    }

    @Test
    fun cached_returnsNullForStalePartial() {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory("vc-stale-cache").toFile()
        val source = File(root, "stale.bin")
        source.writeBytes(ByteArray(100) { 1 })

        val item =
            RemoteMediaFile(
                displayName = "stale.bin",
                file = source,
                contentUri = null,
                sizeBytes = 100L,
                lastModifiedMs = source.lastModified(),
            )
        val cacheDir = File(root, "cache")
        val cache = TransferFileCache(context, cacheDir)
        assertNull(cache.cached(item))

        root.deleteRecursively()
    }
}
