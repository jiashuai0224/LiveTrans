package io.github.livetrans.coordinator

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptTextMergerTest {
    @Test fun appendsChunksVerbatimIncludingRepeatedBoundaryText() {
        assertEquals("谢谢。", TranscriptTextMerger.merge("谢", "谢。"))
        assertEquals("おおおお", TranscriptTextMerger.merge("おお", "おお"))
        assertEquals("欢迎来到来到直播间", TranscriptTextMerger.merge("欢迎来到", "来到直播间"))
    }

    @Test fun preservesLeadingAndTrailingWhitespace() {
        assertEquals("I'm mad", TranscriptTextMerger.merge("I'm", " mad"))
        assertEquals("text  ", TranscriptTextMerger.merge("text", "  "))
        assertEquals("Uh, medium, go. Medium, go.", TranscriptTextMerger.merge("Uh, medium, go.", " Medium, go."))
    }

    @Test fun preservesExactRepeatedEventsInsteadOfSuppressingThem() {
        assertEquals("hellohello", TranscriptTextMerger.merge("hello", "hello"))
        assertEquals("重复重复", TranscriptTextMerger.merge("重复", "重复"))
    }

    @Test fun emptyChunkDoesNotChangeExistingText() {
        assertEquals("text", TranscriptTextMerger.merge("text", ""))
        assertEquals("text", TranscriptTextMerger.merge("", "text"))
    }
}
