package io.github.livetrans.audiocapture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConservativeMusicSuppressionGateTest {
    @Test
    fun requiresTwoStrongConsecutiveMusicDecisions() {
        val gate = ConservativeMusicSuppressionGate()
        gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L)
        assertFalse(gate.shouldSuppress(1_000L))
        gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.82, 2_000L)
        assertTrue(gate.shouldSuppress(2_000L))
    }

    @Test
    fun mixedOrUncertainImmediatelyReopensAudio() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(2) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L + it)
        }
        assertTrue(gate.shouldSuppress(1_001L))
        gate.update(ConservativeMusicSuppressionGate.Label.MIXED, 0.60, 1_002L)
        assertFalse(gate.shouldSuppress(1_002L))
    }

    @Test
    fun activeSpeechAlwaysPassesAndClearsMusicStreak() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(2) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L + it)
        }
        assertTrue(gate.shouldSuppress(1_001L))
        assertFalse(gate.shouldSuppress(1_002L, speechActive = true))
        gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_003L)
        assertFalse(gate.shouldSuppress(1_003L))
    }

    @Test
    fun weakMusicDecisionDoesNotActivateGate() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(3) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.70, 1_000L + it)
        }
        assertFalse(gate.shouldSuppress(1_002L))
    }

    @Test
    fun staleMusicDecisionExpiresAndRestoresDelivery() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(2) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L + it)
        }
        assertTrue(gate.shouldSuppress(1_001L))
        assertFalse(gate.shouldSuppress(2_802L))
    }

    @Test
    fun staleDecisionRequiresFreshHysteresisBeforeReactivation() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(2) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L + it)
        }
        assertTrue(gate.shouldSuppress(1_001L))
        assertFalse(gate.shouldSuppress(2_802L))
        gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 2_803L)
        assertFalse(gate.shouldSuppress(2_803L))
        gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 3_804L)
        assertTrue(gate.shouldSuppress(3_804L))
    }

    @Test
    fun resetClearsSuppressionAcrossMediaSessions() {
        val gate = ConservativeMusicSuppressionGate()
        repeat(2) {
            gate.update(ConservativeMusicSuppressionGate.Label.MUSIC_LIKE, 0.90, 1_000L + it)
        }
        gate.reset()
        assertFalse(gate.shouldSuppress(1_002L))
        assertFalse(gate.shouldSuppress(1_003L))
    }
}
