package com.pausiar.openfy.playback

import kotlin.math.abs

/** Ordena los resultados de busqueda de YouTube para evitar Shorts, clips y teasers. */
object YouTubeMatchPicker {
    private const val MAX_CANDIDATES = 5
    private const val TOLERANCE_MS = 10_000L
    private const val MIN_FULL_SONG_SEC = 60L
    private const val MAX_FALLBACK_SEC = 900L

    /** Duraciones <= 31 s son la del preview de Spotify, no la de la cancion: se ignoran. */
    private const val PREVIEW_MAX_MS = 31_000L

    /** [durationSec] <= 0 significa duracion desconocida. */
    data class Candidate(val videoId: String, val durationSec: Long, val isShort: Boolean)

    fun pick(candidates: List<Candidate>, expectedDurationMs: Long?): List<String> {
        val valid = candidates.filter { !it.isShort }
        val expected = expectedDurationMs?.takeIf { it > PREVIEW_MAX_MS }
        val ordered = if (expected == null) {
            valid.filter { it.durationSec <= 0 || it.durationSec >= MIN_FULL_SONG_SEC }
        } else {
            val (near, rest) = valid
                .filter { it.durationSec <= 0 || it.durationSec * 1000 in expected * 6 / 10..expected * 2 }
                .partition { it.durationSec > 0 && abs(it.durationSec * 1000 - expected) <= TOLERANCE_MS }
            val primary = near + rest
            if (primary.isNotEmpty()) {
                primary
            } else {
                valid
                    .filter { (it.durationSec in MIN_FULL_SONG_SEC..MAX_FALLBACK_SEC) || it.durationSec <= 0L }
                    .sortedBy { candidate ->
                        if (candidate.durationSec > 0L) {
                            abs(candidate.durationSec * 1000 - expected)
                        } else {
                            Long.MAX_VALUE
                        }
                    }
            }
        }
        return ordered.map { it.videoId }.distinct().take(MAX_CANDIDATES)
    }
}
