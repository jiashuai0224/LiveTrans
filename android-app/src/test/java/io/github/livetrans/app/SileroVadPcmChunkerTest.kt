package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SileroVadPcmChunkerTest {
    @Test
    fun convertsPcm16LittleEndianInto512SampleWindows() {
        val chunker = SileroVadPcmChunker()
        val pcm = ByteArray(1_600 * 2)
        for (i in 0 until 1_600) {
            val sample = if (i % 2 == 0) 32_767 else -32_768
            pcm[i * 2] = sample.toByte()
            pcm[i * 2 + 1] = (sample shr 8).toByte()
        }

        val chunks = chunker.append(pcm)

        assertEquals(3, chunks.size)
        assertEquals(512, chunks[0].size)
        assertTrue(chunks[0][0] > 0.99f)
        assertEquals(-1.0f, chunks[0][1], 0.0001f)
    }

    @Test
    fun carriesIncompleteWindowAcrossFramesAndResetsCleanly() {
        val chunker = SileroVadPcmChunker()
        val oneHundredMs = ByteArray(1_600 * 2)

        assertEquals(3, chunker.append(oneHundredMs).size)
        // 64 samples left from the first frame plus 896 new samples make one full window.
        assertEquals(1, chunker.append(ByteArray(896 * 2)).size)

        chunker.reset()
        assertTrue(chunker.append(ByteArray(511 * 2)).isEmpty())
        assertEquals(1, chunker.append(ByteArray(1 * 2)).size)
    }
}
