package io.github.livetrans.audiocapture

/**
 * Conservative, frame-boundary music suppression gate.
 *
 * Suppression requires repeated high-strength MUSIC_LIKE decisions. Any other label
 * immediately re-opens delivery, and stale decisions expire automatically.
 */
class ConservativeMusicSuppressionGate(
    private val requiredMusicDecisions: Int = 2,
    private val minimumStrength: Double = 0.78,
    private val maximumDecisionAgeMs: Long = 1_800L,
) {
    enum class Label { SPEECH_LIKE, MUSIC_LIKE, MIXED, QUIET, UNCERTAIN }

    @Volatile private var musicStreak = 0
    @Volatile private var lastDecisionAtMs = Long.MIN_VALUE
    @Volatile private var active = false

    init {
        require(requiredMusicDecisions >= 1)
        require(minimumStrength in 0.0..1.0)
        require(maximumDecisionAgeMs > 0L)
    }

    @Synchronized
    fun update(label: Label, strength: Double, nowMs: Long) {
        require(nowMs >= 0L)
        if (lastDecisionAtMs != Long.MIN_VALUE && nowMs - lastDecisionAtMs > maximumDecisionAgeMs) {
            musicStreak = 0
            active = false
        }
        lastDecisionAtMs = nowMs
        if (label == Label.MUSIC_LIKE && strength >= minimumStrength) {
            musicStreak++
            active = musicStreak >= requiredMusicDecisions
        } else {
            musicStreak = 0
            active = false
        }
    }

    @Synchronized
    fun shouldSuppress(nowMs: Long, speechActive: Boolean = false): Boolean {
        if (speechActive) {
            musicStreak = 0
            active = false
            return false
        }
        if (nowMs < 0L) return false
        if (lastDecisionAtMs == Long.MIN_VALUE) return false
        val age = nowMs - lastDecisionAtMs
        if (age !in 0L..maximumDecisionAgeMs) {
            musicStreak = 0
            active = false
            return false
        }
        return active
    }

    @Synchronized
    fun reset() {
        musicStreak = 0
        lastDecisionAtMs = Long.MIN_VALUE
        active = false
    }

    @Synchronized
    fun consecutiveMusicDecisions(): Int = musicStreak
}
