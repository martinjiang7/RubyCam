package com.example.voicecamera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class TransferHttpRangeTest {

    @Test
    fun parseHttpByteRange_fullFile() {
        val range = parseHttpByteRange("bytes=0-99", 1000L)
        requireNotNull(range)
        assertEquals(0L, range.start)
        assertEquals(99L, range.endInclusive)
        assertEquals(100L, range.length)
    }

    @Test
    fun parseHttpByteRange_openEnded() {
        val range = parseHttpByteRange("bytes=500-", 1000L)
        requireNotNull(range)
        assertEquals(500L, range.start)
        assertEquals(999L, range.endInclusive)
    }

    @Test
    fun parseHttpByteRange_suffix() {
        val range = parseHttpByteRange("bytes=-128", 1000L)
        requireNotNull(range)
        assertEquals(872L, range.start)
        assertEquals(999L, range.endInclusive)
    }

    @Test
    fun parseHttpByteRange_rejectsInvalid() {
        assertNull(parseHttpByteRange(null, 100L))
        assertNull(parseHttpByteRange("bytes=0-1,2-3", 100L))
        assertNull(parseHttpByteRange("bytes=2000-3000", 100L))
    }

    @Test
    fun copyFileRange_copiesSlice() {
        val dir = Files.createTempDirectory("vc-range").toFile()
        val file = File(dir, "data.bin")
        file.writeBytes(ByteArray(10) { it.toByte() })
        val out = ByteArrayOutputStream()
        copyFileRange(file, out, HttpByteRange(3, 6))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), out.toByteArray())
        file.delete()
        dir.delete()
    }

    @Test
    fun ifRangeMatchesEntity_tagOrAbsent() {
        val etag = fileTransferEtag("video.mp4:1000")
        assertEquals(true, ifRangeMatchesEntity(null, etag))
        assertEquals(true, ifRangeMatchesEntity(etag, etag))
        assertEquals(false, ifRangeMatchesEntity("\"vc-99999\"", etag))
    }

    @Test
    fun fileTransferEtag_stableForFingerprint() {
        val a = fileTransferEtag("a.mp4:42")
        val b = fileTransferEtag("a.mp4:42")
        assertEquals(a, b)
        assertNotEquals(a, fileTransferEtag("b.mp4:42"))
    }
}
