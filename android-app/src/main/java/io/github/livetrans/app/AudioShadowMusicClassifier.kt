package io.github.livetrans.app

import kotlin.math.abs

/** Conservative, diagnostic-only sound profile labels. These values never gate PCM delivery. */
internal enum class ShadowAudioClass {
    SPEECH_LIKE,
    MUSIC_LIKE,
    MIXED,
    QUIET,
    UNCERTAIN,
}

internal data class ShadowAudioClassification(
    val label: ShadowAudioClass,
    /** Heuristic separation strength, not a calibrated probability. */
    val confidence: Double,
    val speechScore: Double,
    val musicScore: Double,
    val profileCount: Int,
)

/**
 * A rolling shadow classifier. It intentionally prefers MIXED/UNCERTAIN over aggressive
 * speech-vs-music decisions because singing and speech over music overlap acoustically.
 * This class is observational only: callers must never use its output to suppress audio.
 */
internal class AudioShadowMusicClassifier(
    private val profilesRequired: Int = 3,
) {
    private val profiles = ArrayDeque<AudioTemporalProfile>()

    init {
        require(profilesRequired >= 1)
    }

    fun add(profile: AudioTemporalProfile): ShadowAudioClassification? {
        profiles.addLast(profile)
        while (profiles.size > profilesRequired) profiles.removeFirst()
        if (profiles.size < profilesRequired) return null

        val meanRmsDb = profiles.map { it.meanRmsDb }.average()
        val vad = profiles.map { it.vadActiveRatio }.average().coerceIn(0.0, 1.0)
        val stability = profiles.map { it.temporalStabilityScore }.average().coerceIn(0.0, 1.0)
        val flux = (profiles.map { it.meanSpectralFlux }.average() / 0.40).coerceIn(0.0, 1.0)

        val speechScore = (0.55 * vad + 0.25 * (1.0 - stability) + 0.20 * flux)
            .coerceIn(0.0, 1.0)
        val musicScore = (0.50 * (1.0 - vad) + 0.30 * stability + 0.20 * (1.0 - flux))
            .coerceIn(0.0, 1.0)

        val label = when {
            meanRmsDb < -42.0 -> ShadowAudioClass.QUIET
            vad >= 0.68 && stability <= 0.48 && speechScore >= musicScore + 0.10 ->
                ShadowAudioClass.SPEECH_LIKE
            vad <= 0.25 && stability >= 0.48 && musicScore >= speechScore + 0.10 ->
                ShadowAudioClass.MUSIC_LIKE
            vad >= 0.25 && stability >= 0.45 -> ShadowAudioClass.MIXED
            else -> ShadowAudioClass.UNCERTAIN
        }
        val separation = abs(speechScore - musicScore)
        val confidence = when (label) {
            ShadowAudioClass.QUIET -> 0.90
            ShadowAudioClass.MIXED -> (0.50 + abs(vad - 0.50) * 0.25).coerceIn(0.50, 0.70)
            ShadowAudioClass.UNCERTAIN -> 0.50
            else -> (0.50 + separation * 0.50).coerceIn(0.50, 0.95)
        }
        return ShadowAudioClassification(label, confidence, speechScore, musicScore, profiles.size)
    }

    fun reset() {
        profiles.clear()
    }
}
