package com.pausiar.openfy.playback

import java.util.Base64

/**
 * Selects the best original (non-dubbed) audio playlist URI from a YouTube HLS master manifest.
 */
object HlsAudioPicker {
    private const val MEDIA_PREFIX = "#EXT-X-MEDIA:"
    private const val SCORE_ORIGINAL = 2
    private const val SCORE_NEUTRAL = 1
    private const val SCORE_DUBBED = 0

    private val itagPathRegex = Regex("""/itag/(\d+)/""")
    private val itagGroupRegex = Regex("""(\d+)""")

    private data class AudioCandidate(
        val uri: String,
        val originalScore: Int,
        val isDefault: Boolean,
        val qualityRank: Int,
    )

    fun pickBestAudioPlaylist(masterManifest: String): String? {
        if (masterManifest.isBlank()) return null

        val candidates = masterManifest.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith(MEDIA_PREFIX) }
            .mapNotNull { line -> parseCandidate(line.removePrefix(MEDIA_PREFIX)) }
            .toList()

        return candidates.maxWithOrNull(
            compareBy<AudioCandidate>(
                { it.originalScore },
                { it.isDefault },
                { it.qualityRank },
            )
        )?.uri
    }

    private fun parseCandidate(attributeList: String): AudioCandidate? {
        val attrs = parseAttributes(attributeList)
        val type = attrs["TYPE"] ?: return null
        if (!type.equals("AUDIO", ignoreCase = true)) return null
        val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: return null

        val name = attrs["NAME"].orEmpty()
        val groupId = attrs["GROUP-ID"].orEmpty()
        val contentId = attrs["YT-EXT-AUDIO-CONTENT-ID"].orEmpty()
        val decodedXtags = decodeXtags(attrs["YT-EXT-XTAGS"].orEmpty())
        val isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true)

        val originalScore = when {
            name.contains("original", ignoreCase = true) ||
                contentId.endsWith(".4") ||
                decodedXtags.contains("original", ignoreCase = true) -> SCORE_ORIGINAL
            name.contains("dubbed", ignoreCase = true) ||
                contentId.endsWith(".3") -> SCORE_DUBBED
            else -> SCORE_NEUTRAL
        }

        val itag = itagPathRegex.find(uri)?.groupValues?.get(1)?.toIntOrNull()
            ?: groupId.toIntOrNull()
            ?: itagGroupRegex.find(groupId)?.groupValues?.get(1)?.toIntOrNull()

        val qualityRank = when (itag) {
            234 -> Int.MAX_VALUE
            233 -> Int.MAX_VALUE - 1
            else -> itag ?: 0
        }

        return AudioCandidate(
            uri = uri,
            originalScore = originalScore,
            isDefault = isDefault,
            qualityRank = qualityRank,
        )
    }

    private fun decodeXtags(encoded: String): String {
        val trimmed = encoded.trim()
        if (trimmed.isEmpty()) return ""
        val bytes = runCatching { Base64.getDecoder().decode(trimmed) }
            .recoverCatching { Base64.getUrlDecoder().decode(trimmed) }
            .getOrNull() ?: return ""
        return String(bytes, Charsets.UTF_8)
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val length = raw.length
        while (i < length) {
            while (i < length && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= length) break

            val keyStart = i
            while (i < length && raw[i] != '=' && raw[i] != ',') i++
            val key = raw.substring(keyStart, i).trim().uppercase()
            if (i >= length || raw[i] != '=') {
                while (i < length && raw[i] != ',') i++
                continue
            }
            i++ // skip '='

            val value = if (i < length && raw[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < length && raw[i] != '"') {
                    if (raw[i] == '\\' && i + 1 < length) {
                        i++
                    }
                    sb.append(raw[i])
                    i++
                }
                if (i < length && raw[i] == '"') i++ // skip closing quote
                sb.toString()
            } else {
                val valueStart = i
                while (i < length && raw[i] != ',') i++
                raw.substring(valueStart, i).trim()
            }

            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }
}
