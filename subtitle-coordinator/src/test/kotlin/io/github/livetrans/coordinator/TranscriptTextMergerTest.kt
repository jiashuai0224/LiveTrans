package io.github.livetrans.coordinator

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptTextMergerTest {
    @Test fun preservesLeadingWhitespaceBetweenIncrementalChunks() {
        assertEquals("I'm mad.", TranscriptTextMerger.merge("I'm", " mad."))
        assertEquals("In the espresso, guys.", TranscriptTextMerger.merge("In the", " espresso, guys."))
        assertEquals(
            "There's so much chat. I'm",
            TranscriptTextMerger.merge("There's so much", " chat. I'm"),
        )
    }

    @Test fun doesNotRemoveSingleCharacterCoincidences() {
        assertEquals("I'mmad", TranscriptTextMerger.merge("I'm", "mad"))
        assertEquals("In theespresso", TranscriptTextMerger.merge("In the", "espresso"))
    }

    @Test fun keepsWhitespaceAfterPunctuationAndAddsItWhenClearlyNeeded() {
        assertEquals(
            "Uh, medium, go. Medium, go. In the",
            TranscriptTextMerger.merge("Uh, medium, go.", " Medium, go. In the"),
        )
        assertEquals(
            "Uh, medium. Next sentence",
            TranscriptTextMerger.merge("Uh, medium.", "Next sentence"),
        )
    }

    @Test fun removesCompleteLatinWordOverlapButNotPartialWordOverlap() {
        assertEquals("Welcome to the room", TranscriptTextMerger.merge("Welcome to", "to the room"))
        assertEquals("welcomecome back", TranscriptTextMerger.merge("welcome", "come back"))
    }

    @Test fun removesMultiCharacterCjkOverlap() {
        assertEquals("欢迎来到直播间", TranscriptTextMerger.merge("欢迎来到", "来到直播间"))
    }

    @Test fun suppressesExactReplaysAndAcceptsCumulativeSnapshots() {
        assertEquals("Hello world", TranscriptTextMerger.merge("Hello world", "Hello world"))
        assertEquals("Hello world!", TranscriptTextMerger.merge("Hello", "Hello world!"))
        assertEquals("Hello world", TranscriptTextMerger.merge("Hello world", "Hello"))
    }

    @Test fun doesNotInventSpacesBetweenCjkChunks() {
        assertEquals("你好世界", TranscriptTextMerger.merge("你好", "世界"))
    }
}
