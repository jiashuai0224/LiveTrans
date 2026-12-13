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
        lastDecisionAtMs = nowMs
        if (label == Label.MUSIC_LIKE && strength >= minimumStrength) {
            musicStreak++
            active = musicStreak >= requiredMusicDecisions
        } else {
            musicStreak = 0
            active = false
        }
    }

    fun shouldSuppress(nowMs: Long): Boolean {
        if (!active || nowMs < 0L) return false
        val age = nowMs - lastDecisionAtMs
        return age in 0L..maximumDecisionAgeMs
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
