package com.local.ktv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class KtvCoreFixTest {

    @Test
    fun tsDecryptorDoesNotFlagMp4AsEncrypted() {
        val file = File.createTempFile("fake-mp4-", ".mp4")
        try {
            val bytes = ByteArray(1024)
            // ISO BMFF ftyp box header (byte 0 != 0x47, not Thunder-encrypted)
            bytes[3] = 0x18
            bytes[4] = 'f'.code.toByte()
            bytes[5] = 't'.code.toByte()
            bytes[6] = 'y'.code.toByte()
            bytes[7] = 'p'.code.toByte()
            file.writeBytes(bytes)
            assertFalse(TsDecryptor.isEncrypted(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun tsDecryptorRecognizesThunderSignature() {
        val file = File.createTempFile("thunder-enc-", ".ts")
        try {
            val bytes = ByteArray(1024)
            val sig = "THUNDERCRYP3".toByteArray(Charsets.US_ASCII)
            System.arraycopy(sig, 0, bytes, 500, sig.size)
            file.writeBytes(bytes)
            assertTrue(TsDecryptor.isEncrypted(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun museDatabaseEscapesGlobWildcards() {
        assertEquals("A[*]B[?]C[[]D", MuseDatabase.escapeGlobLiteral("A*B?C[D"))
        assertEquals("ZJL", MuseDatabase.escapeGlobLiteral("ZJL"))
    }

    @Test
    fun localRemoteServerPrivateIpv4Validation() {
        assertTrue(LocalRemoteServer.isPrivateIpv4("127.0.0.1"))
        assertTrue(LocalRemoteServer.isPrivateIpv4("10.0.0.5"))
        assertTrue(LocalRemoteServer.isPrivateIpv4("172.16.32.15"))
        assertTrue(LocalRemoteServer.isPrivateIpv4("192.168.1.100"))
        assertTrue(LocalRemoteServer.isPrivateIpv4("100.64.0.1"))
        assertFalse(LocalRemoteServer.isPrivateIpv4("8.8.8.8"))
        assertFalse(LocalRemoteServer.isPrivateIpv4("172.32.0.1"))
        assertFalse(LocalRemoteServer.isPrivateIpv4("not-an-ip.example.com"))
        assertFalse(LocalRemoteServer.isPrivateIpv4(""))
        assertFalse(LocalRemoteServer.isPrivateIpv4(null))
    }

    @Test
    fun songFileValidatorSeparatesRequireTsCacheKeys() {
        val file = File.createTempFile("non-ts-large-", ".mp4")
        try {
            FileOutputStream(file).use { out ->
                val chunk = ByteArray(1024 * 1024)
                chunk[0] = 0x00
                repeat(7) { out.write(chunk) }
            }
            val nonTsResult = SongFileValidator.inspect(file, requireTransportStream = false)
            assertTrue(nonTsResult.valid)
            val tsResult = SongFileValidator.inspect(file, requireTransportStream = true)
            assertFalse(tsResult.valid)
        } finally {
            SongFileValidator.forget(file)
            file.delete()
        }
    }

    @Test
    fun randomPlayQueueAvoidsLastSongOnFirstCycleAndDoesNotRepeat() {
        RandomPlayQueue.clear()
        try {
            val songs = (1..5).map { i ->
                Song().apply {
                    id = "s$i"
                    title = "Song $i"
                    singer = "Singer $i"
                }
            }
            val first = RandomPlayQueue.next(songs, avoidId = "s1")
            assertNotNull(first)
            assertTrue(KtvStore.stableId(first!!) != "s1")
            RandomPlayQueue.markStarted(first)

            val seen = mutableSetOf(KtvStore.stableId(first))
            repeat(4) {
                val next = RandomPlayQueue.next(songs)
                assertNotNull(next)
                val id = KtvStore.stableId(next!!)
                assertTrue("Duplicate song in same cycle: $id", seen.add(id))
                RandomPlayQueue.markStarted(next)
            }
            assertEquals(5, seen.size)
        } finally {
            RandomPlayQueue.clear()
        }
    }

    @Test
    fun songShallowCopyPreservesFields() {
        val original = Song().apply {
            id = "12345"
            dbId = "12345"
            title = "青花瓷"
            singer = "周杰伦"
            language = "国语"
            filename = "12345.ts"
            path = "/data/12345.ts"
            accomp = 1
            hotScore = 999
        }
        val copy = original.shallowCopy()
        assertEquals(original.id, copy.id)
        assertEquals(original.title, copy.title)
        assertEquals(original.singer, copy.singer)
        assertEquals(original.filename, copy.filename)
        assertEquals(original.path, copy.path)
        assertEquals(original.accomp, copy.accomp)
        assertEquals(original.hotScore, copy.hotScore)
    }
}
