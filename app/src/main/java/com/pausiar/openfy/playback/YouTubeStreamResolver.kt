package com.pausiar.openfy.playback

import android.net.Uri
import com.pausiar.openfy.domain.models.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.IOException
import java.io.InterruptedIOException
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Error al obtener la URL real de un stream. No merece reintento automatico de ExoPlayer. */
class StreamResolutionException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** URL reproducible ya resuelta, con su caducidad y las cabeceras HTTP que necesita. */
data class ResolvedStream(
    val url: String,
    val expiresAtMs: Long,
    val headers: Map<String, String>,
    val isHls: Boolean = false,
) {
    fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < expiresAtMs
}

/**
 * Resuelve las URIs `openfy-yt://` y `openfy-search://` (ver [PlaybackUris]) a URLs reales.
 *
 * - Cache en memoria videoId -> stream (con caducidad segun el parametro `expire`).
 * - Deduplica resoluciones concurrentes del mismo video/busqueda.
 * - Estrategia 1 (principal): InnerTube VISIONOS 1.04 priorizando HLS VOD (`hlsManifestUrl` ->
 *   [HlsAudioPicker] -> pista de audio original de mayor calidad).
 * - Estrategia 2 (respaldo): NewPipeExtractor v0.27.1 (HLS primero, luego audio/video progresivo).
 * - Busqueda dual: NewPipe primero, con respaldo en InnerTube WEB `/search`.
 *
 * Es seguro llamarlo desde cualquier hilo; [resolveUri] es bloqueante y [resolveAsync] / [prefetch]
 * no bloquean.
 */
class YouTubeStreamResolver(
    private val httpClient: OkHttpClient,
) {
    private val streamCache = ConcurrentHashMap<String, ResolvedStream>()
    private val searchCache = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<ResolvedStream>>()
    private val executor: ExecutorService = Executors.newCachedThreadPool(ResolverThreadFactory())

    private val apiKeyLock = Any()
    private val visitorDataLock = Any()
    private val random = SecureRandom()

    @Volatile
    private var cachedInnertubeApiKey: String? = null

    @Volatile
    private var cachedVisitorData: String? = null

    /** Compatibilidad: devuelve una URL directamente reproducible para [track], o null. */
    suspend fun resolvePlaybackUri(track: Track): String? = withContext(Dispatchers.IO) {
        val uri = PlaybackUris.forTrack(track) ?: return@withContext null
        runCatching { resolveUri(Uri.parse(uri))?.url ?: uri }.getOrNull()
    }

    /**
     * Resuelve [uri] de forma bloqueante. Devuelve null si [uri] no es una URI propia de Openfy
     * (contenido local, previews http...), y lanza [IOException] si no se pudo resolver.
     */
    @Throws(IOException::class)
    fun resolveUri(uri: Uri): ResolvedStream? {
        return when (val target = PlaybackUris.parse(uri)) {
            is PlaybackUris.Target.Video -> resolveVideo(target.videoId)
            is PlaybackUris.Target.Search -> resolveSearch(target)
            null -> {
                if (PlaybackUris.isCustom(uri)) {
                    throw StreamResolutionException("URI de reproducción no válida: $uri")
                }
                null
            }
        }
    }

    /**
     * Resuelve [uri] de forma asincrona reutilizando la cache en memoria y deduplicacion
     * `inFlight`. Pensado para [OpenfyPlaybackService] y su `LazyResolvingMediaSource`.
     */
    fun resolveAsync(uri: Uri): CompletableFuture<ResolvedStream> {
        return when (val target = PlaybackUris.parse(uri)) {
            is PlaybackUris.Target.Video -> {
                freshCached(target.videoId)?.let { return CompletableFuture.completedFuture(it) }
                videoFuture(target.videoId)
            }
            is PlaybackUris.Target.Search -> {
                searchCache[searchKey(target.query)]?.let { videoId ->
                    freshCached(videoId)?.let { return CompletableFuture.completedFuture(it) }
                }
                searchFuture(target)
            }
            null -> CompletableFuture<ResolvedStream>().apply {
                completeExceptionally(StreamResolutionException("URI de reproducción no válida: $uri"))
            }
        }
    }

    /** Lanza en segundo plano la resolucion de [uri] (si hace falta) sin bloquear. */
    fun prefetch(uri: Uri?) {
        when (val target = PlaybackUris.parse(uri)) {
            is PlaybackUris.Target.Video -> {
                if (freshCached(target.videoId) == null) videoFuture(target.videoId)
            }
            is PlaybackUris.Target.Search -> {
                val videoId = searchCache[searchKey(target.query)]
                if (videoId == null || freshCached(videoId) == null) searchFuture(target)
            }
            null -> Unit
        }
    }

    /** Olvida la URL cacheada para [uri] (p. ej. tras un 403/410 de googlevideo). */
    fun invalidate(uri: Uri?) {
        when (val target = PlaybackUris.parse(uri)) {
            is PlaybackUris.Target.Video -> streamCache.remove(target.videoId)
            is PlaybackUris.Target.Search -> {
                searchCache[searchKey(target.query)]?.let { streamCache.remove(it) }
            }
            null -> Unit
        }
    }

    /** Olvida tanto el stream como la asociacion de busqueda cacheada para [uri]. */
    fun invalidateSearch(uri: Uri?) {
        when (val target = PlaybackUris.parse(uri)) {
            is PlaybackUris.Target.Video -> streamCache.remove(target.videoId)
            is PlaybackUris.Target.Search -> {
                searchCache.remove(searchKey(target.query))?.let { streamCache.remove(it) }
            }
            null -> Unit
        }
    }

    // region Video

    private fun resolveVideo(videoId: String): ResolvedStream {
        freshCached(videoId)?.let { return it }
        return await(videoFuture(videoId))
    }

    private fun videoFuture(videoId: String): CompletableFuture<ResolvedStream> =
        startOnce("video:$videoId") {
            freshCached(videoId) ?: resolveVideoUncached(videoId).also { streamCache[videoId] = it }
        }

    private fun freshCached(videoId: String): ResolvedStream? {
        val cached = streamCache[videoId] ?: return null
        if (cached.isFresh()) return cached
        streamCache.remove(videoId, cached)
        return null
    }

    private fun resolveVideoUncached(videoId: String): ResolvedStream {
        resolveWithInnertubeVisionOs(videoId)?.let { return it }
        resolveWithNewPipe(videoId)?.let { return it }
        throw StreamResolutionException("No se ha encontrado un stream reproducible para $videoId")
    }

    // endregion

    // region Search

    private fun resolveSearch(target: PlaybackUris.Target.Search): ResolvedStream {
        searchCache[searchKey(target.query)]?.let { videoId ->
            freshCached(videoId)?.let { return it }
        }
        return await(searchFuture(target))
    }

    private fun searchFuture(target: PlaybackUris.Target.Search): CompletableFuture<ResolvedStream> =
        startOnce("search:${searchKey(target.query)}") { resolveSearchUncached(target) }

    private fun resolveSearchUncached(target: PlaybackUris.Target.Search): ResolvedStream {
        val key = searchKey(target.query)
        val tried = HashSet<String>()

        searchCache[key]?.let { cachedVideoId ->
            tried += cachedVideoId
            val resolved = runCatching { await(videoFuture(cachedVideoId)) }.getOrNull()
            if (resolved != null) return resolved
        }

        for (query in buildFallbackQueries(target.query)) {
            val videoIds = runCatching { searchVideoIds(query, target.durationMs) }.getOrDefault(emptyList())
            for (videoId in videoIds) {
                if (!tried.add(videoId)) continue
                val resolved = runCatching { await(videoFuture(videoId)) }.getOrNull() ?: continue
                searchCache[key] = videoId
                return resolved
            }
        }

        // Sin version completa: falla y el servicio salta la pista. Nunca se suena un preview de 30 s.
        searchCache.remove(key)
        throw StreamResolutionException("No se ha encontrado \"${target.query}\" en YouTube")
    }

    private fun searchVideoIds(query: String, expectedDurationMs: Long?): List<String> =
        YouTubeMatchPicker.pick(searchCandidates(query), expectedDurationMs)

    private fun searchCandidates(query: String): List<YouTubeMatchPicker.Candidate> {
        val newPipeResults = runCatching { searchCandidatesWithNewPipe(query) }.getOrDefault(emptyList())
        if (newPipeResults.isNotEmpty()) return newPipeResults
        return runCatching { searchCandidatesWithInnertube(query) }.getOrDefault(emptyList())
    }

    private fun searchCandidatesWithNewPipe(query: String): List<YouTubeMatchPicker.Candidate> {
        val extractor = ServiceList.YouTube.getSearchExtractor(query)
        extractor.fetchPage()
        return extractor.initialPage.items
            .asSequence()
            .filterIsInstance<StreamInfoItem>()
            .filter { item ->
                val type = item.streamType
                type != StreamType.LIVE_STREAM && type != StreamType.AUDIO_LIVE_STREAM
            }
            .mapNotNull { item ->
                YouTubeHttp.extractVideoId(item.url)?.let { id ->
                    YouTubeMatchPicker.Candidate(
                        videoId = id,
                        durationSec = item.duration,
                        isShort = item.isShortFormContent || item.url.contains("/shorts/"),
                    )
                }
            }
            .toList()
    }

    private fun searchCandidatesWithInnertube(query: String): List<YouTubeMatchPicker.Candidate> {
        val apiKey = fetchInnertubeApiKey().ifBlank { FALLBACK_INNERTUBE_KEY }
        val body = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB")
                        .put("clientVersion", WEB_CLIENT_VERSION)
                        .put("hl", "en")
                        .put("gl", "GB"),
                ),
            )
            .put("query", query)
            .toString()

        val url = if (apiKey.isNotBlank()) "$INNERTUBE_SEARCH_URL?key=$apiKey" else INNERTUBE_SEARCH_URL
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header(YouTubeHttp.HEADER_USER_AGENT, YouTubeHttp.USER_AGENT)
            .header("Cookie", CONSENT_COOKIE)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val root = runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.getOrNull() ?: return emptyList()

        val candidates = ArrayList<YouTubeMatchPicker.Candidate>()
        walkJson(root) { key, value ->
            if (value is JSONObject) {
                when (key) {
                    "videoRenderer" -> parseVideoRendererCandidate(value)?.let(candidates::add)
                    "lockupViewModel" -> parseLockupViewModelCandidate(value)?.let(candidates::add)
                }
            }
        }
        return candidates
    }

    private fun parseVideoRendererCandidate(renderer: JSONObject): YouTubeMatchPicker.Candidate? {
        val videoId = renderer.optString("videoId")
        if (!YouTubeHttp.isValidVideoId(videoId)) return null
        if (isLiveVideoRenderer(renderer)) return null

        val durationSec = textOf(renderer.optJSONObject("lengthText"))
            ?.let(::parseDurationLabelSeconds)
            ?: renderer.optString("lengthSeconds").toLongOrNull()?.takeIf { it > 0L }
            ?: 0L

        val navEndpoint = renderer.optJSONObject("navigationEndpoint")
        val navUrl = navEndpoint
            ?.optJSONObject("commandMetadata")
            ?.optJSONObject("webCommandMetadata")
            ?.optString("url")
            .orEmpty()
        val isShort = navUrl.contains("/shorts/") || navEndpoint?.has("reelWatchEndpoint") == true

        return YouTubeMatchPicker.Candidate(
            videoId = videoId,
            durationSec = durationSec,
            isShort = isShort,
        )
    }

    private fun parseLockupViewModelCandidate(lockup: JSONObject): YouTubeMatchPicker.Candidate? {
        val videoId = lockup.optString("contentId")
        if (!YouTubeHttp.isValidVideoId(videoId)) return null

        val innertubeCommand = lockup.optJSONObject("rendererContext")
            ?.optJSONObject("commandContext")
            ?.optJSONObject("onTap")
            ?.optJSONObject("innertubeCommand")
        val navUrl = innertubeCommand
            ?.optJSONObject("commandMetadata")
            ?.optJSONObject("webCommandMetadata")
            ?.optString("url")
            .orEmpty()
        val isShort = navUrl.contains("/shorts/") || innertubeCommand?.has("reelWatchEndpoint") == true

        var durationSec = 0L
        var isLive = false
        walkJson(lockup) { key, value ->
            if (key == "text" && value is String) {
                val trimmed = value.trim()
                if (trimmed.equals("LIVE", ignoreCase = true)) {
                    isLive = true
                } else if (durationSec == 0L && DURATION_LABEL_REGEX.matches(trimmed)) {
                    durationSec = parseDurationLabelSeconds(trimmed) ?: 0L
                }
            }
            if (key == "badgeStyle" && value is String && value.contains("LIVE", ignoreCase = true)) {
                isLive = true
            }
        }
        if (isLive) return null

        return YouTubeMatchPicker.Candidate(
            videoId = videoId,
            durationSec = durationSec,
            isShort = isShort,
        )
    }

    private fun isLiveVideoRenderer(renderer: JSONObject): Boolean {
        val badges = renderer.optJSONArray("badges")
        if (badges != null) {
            for (i in 0 until badges.length()) {
                val style = badges.optJSONObject(i)
                    ?.optJSONObject("metadataBadgeRenderer")
                    ?.optString("style")
                    .orEmpty()
                if (style.contains("LIVE", ignoreCase = true)) return true
            }
        }
        val overlays = renderer.optJSONArray("thumbnailOverlays")
        if (overlays != null) {
            for (i in 0 until overlays.length()) {
                val style = overlays.optJSONObject(i)
                    ?.optJSONObject("thumbnailOverlayTimeStatusRenderer")
                    ?.optString("style")
                    .orEmpty()
                if (style.equals("LIVE", ignoreCase = true)) return true
            }
        }
        return false
    }

    private fun walkJson(node: Any?, visit: (String, Any?) -> Unit) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    visit(key, value)
                    if (key == "videoRenderer" || key == "lockupViewModel") continue
                    if (value is JSONObject || value is JSONArray) {
                        walkJson(value, visit)
                    }
                }
            }
            is JSONArray -> {
                for (index in 0 until node.length()) {
                    val value = node.opt(index)
                    if (value is JSONObject || value is JSONArray) {
                        walkJson(value, visit)
                    }
                }
            }
        }
    }

    private fun textOf(node: JSONObject?): String? {
        if (node == null) return null
        node.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = node.optJSONArray("runs") ?: return null
        val builder = StringBuilder()
        for (index in 0 until runs.length()) {
            builder.append(runs.optJSONObject(index)?.optString("text").orEmpty())
        }
        return builder.toString().takeIf { it.isNotBlank() }
    }

    private fun parseDurationLabelSeconds(raw: String): Long? {
        val parts = raw.trim().split(":").map { it.trim().toLongOrNull() ?: return null }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> null
        }
    }

    private fun searchKey(query: String): String = query.trim().lowercase()

    // endregion

    // region Estrategia 1: InnerTube VISIONOS 1.04

    private sealed class VisionOsPlayerResponse {
        data class Ok(val json: JSONObject) : VisionOsPlayerResponse()
        data object RetryWithFreshVisitor : VisionOsPlayerResponse()
        data object Failed : VisionOsPlayerResponse()
    }

    private fun resolveWithInnertubeVisionOs(videoId: String): ResolvedStream? {
        val visitorData = fetchVisitorData(forceRefresh = false)
        var result = requestVisionOsPlayer(videoId, visitorData)

        if (result is VisionOsPlayerResponse.RetryWithFreshVisitor) {
            clearVisitorData()
            val refreshed = fetchVisitorData(forceRefresh = true)
            result = requestVisionOsPlayer(videoId, refreshed)
        }

        val json = (result as? VisionOsPlayerResponse.Ok)?.json ?: return null
        val streamingData = json.optJSONObject("streamingData") ?: return null
        val visionOsHeaders = mapOf(YouTubeHttp.HEADER_USER_AGENT to YouTubeHttp.VISIONOS_USER_AGENT)

        val hlsManifestUrl = streamingData.optString("hlsManifestUrl").takeIf { it.isNotBlank() }
        if (hlsManifestUrl != null) {
            val audioUrl = resolveHlsAudioUrl(hlsManifestUrl, visionOsHeaders)
            if (!audioUrl.isNullOrBlank()) {
                return ResolvedStream(
                    url = audioUrl,
                    expiresAtMs = YouTubeHttp.expiryFor(audioUrl),
                    headers = visionOsHeaders,
                    isHls = true,
                )
            }
        }

        val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats") ?: return null
        var bestUrl: String? = null
        var bestBitrate = -1L
        for (i in 0 until adaptiveFormats.length()) {
            val format = adaptiveFormats.optJSONObject(i) ?: continue
            val mimeType = format.optString("mimeType")
            if (!mimeType.startsWith("audio/", ignoreCase = true)) continue
            val url = format.optString("url").takeIf { it.isNotBlank() } ?: continue
            val bitrate = format.optLong("bitrate", format.optLong("averageBitrate", 0L))
            if (bitrate > bestBitrate) {
                bestBitrate = bitrate
                bestUrl = url
            }
        }

        return bestUrl?.let { url ->
            ResolvedStream(
                url = url,
                expiresAtMs = YouTubeHttp.expiryFor(url),
                headers = YouTubeHttp.playbackHeadersFor(url),
                isHls = false,
            )
        }
    }

    private fun requestVisionOsPlayer(
        videoId: String,
        visitorData: String?,
    ): VisionOsPlayerResponse {
        val nonce = randomToken(12, NONCE_ALPHABET)
        val cpn = randomToken(16, CPN_ALPHABET)
        val body = JSONObject()
            .put("context", visionOsContext(visitorData))
            .put("videoId", videoId)
            .put("cpn", cpn)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .toString()

        val request = Request.Builder()
            .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false&t=$nonce&id=$videoId")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header(YouTubeHttp.HEADER_USER_AGENT, YouTubeHttp.VISIONOS_USER_AGENT)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Format-Version", "2")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 400 || code == 403) {
                    return@use VisionOsPlayerResponse.RetryWithFreshVisitor
                }
                if (!response.isSuccessful) {
                    return@use VisionOsPlayerResponse.Failed
                }
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) return@use VisionOsPlayerResponse.Failed
                val json = JSONObject(text)
                val status = json.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                when (status) {
                    "OK" -> VisionOsPlayerResponse.Ok(json)
                    "LOGIN_REQUIRED" -> VisionOsPlayerResponse.RetryWithFreshVisitor
                    else -> VisionOsPlayerResponse.Failed
                }
            }
        } catch (ignored: IOException) {
            VisionOsPlayerResponse.Failed
        } catch (ignored: JSONException) {
            VisionOsPlayerResponse.Failed
        }
    }

    private fun fetchVisitorData(forceRefresh: Boolean): String? {
        if (!forceRefresh) {
            cachedVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
        }
        synchronized(visitorDataLock) {
            if (!forceRefresh) {
                cachedVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
            }
            val body = JSONObject()
                .put("context", visionOsContext(visitorData = null))
                .toString()

            val request = Request.Builder()
                .url(INNERTUBE_VISITOR_ID_URL)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .header(YouTubeHttp.HEADER_USER_AGENT, YouTubeHttp.VISIONOS_USER_AGENT)
                .header("Content-Type", "application/json")
                .header("X-Goog-Api-Format-Version", "2")
                .build()

            val fresh = runCatching {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val text = response.body?.string().orEmpty()
                    if (text.isBlank()) return@use null
                    JSONObject(text)
                        .optJSONObject("responseContext")
                        ?.optString("visitorData")
                        ?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()

            if (!fresh.isNullOrBlank()) {
                cachedVisitorData = fresh
            }
            return fresh ?: cachedVisitorData
        }
    }

    private fun clearVisitorData() {
        synchronized(visitorDataLock) {
            cachedVisitorData = null
        }
    }

    private fun visionOsContext(visitorData: String?): JSONObject =
        JSONObject().put(
            "client",
            JSONObject()
                .put("clientName", "VISIONOS")
                .put("clientVersion", "1.04")
                .put("clientScreen", "WATCH")
                .put("platform", "MOBILE")
                .put("deviceMake", "Apple")
                .put("deviceModel", "RealityDevice17,1")
                .put("osName", "visionOS")
                .put("osVersion", "26.6.0.23O770")
                .put("hl", "en")
                .put("gl", "GB")
                .put("utcOffsetMinutes", 0)
                .apply {
                    if (!visitorData.isNullOrBlank()) {
                        put("visitorData", visitorData)
                    }
                },
        )

    private fun resolveHlsAudioUrl(
        masterManifestUrl: String,
        headers: Map<String, String>,
    ): String? {
        val request = Request.Builder()
            .url(masterManifestUrl)
            .apply {
                headers.forEach { (key, value) -> header(key, value) }
            }
            .build()

        val manifest = runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull() ?: return null

        return HlsAudioPicker.pickBestAudioPlaylist(manifest) ?: masterManifestUrl
    }

    private fun randomToken(length: Int, alphabet: String): String {
        val sb = StringBuilder(length)
        repeat(length) {
            sb.append(alphabet[random.nextInt(alphabet.length)])
        }
        return sb.toString()
    }

    // endregion

    // region Estrategia 2: NewPipeExtractor v0.27.1

    private fun resolveWithNewPipe(videoId: String): ResolvedStream? {
        return runCatching {
            val extractor = ServiceList.YouTube.getStreamExtractor(YouTubeHttp.watchUrl(videoId))
            extractor.fetchPage()

            val hlsUrl = runCatching { extractor.hlsUrl }.getOrNull()?.takeIf { it.isNotBlank() }
            if (hlsUrl != null) {
                val hlsHeaders = YouTubeHttp.playbackHeadersFor(hlsUrl)
                val audioUrl = resolveHlsAudioUrl(hlsUrl, hlsHeaders)
                if (!audioUrl.isNullOrBlank()) {
                    return@runCatching ResolvedStream(
                        url = audioUrl,
                        expiresAtMs = YouTubeHttp.expiryFor(audioUrl),
                        headers = hlsHeaders,
                        isHls = true,
                    )
                }
            }

            val audio = runCatching { extractor.audioStreams }.getOrNull().orEmpty()
                .filter { it.isProgressiveUrl() }
            pickAudio(audio)?.content?.takeIf { it.isNotBlank() }?.let { url ->
                return@runCatching ResolvedStream(
                    url = url,
                    expiresAtMs = YouTubeHttp.expiryFor(url),
                    headers = YouTubeHttp.playbackHeadersFor(url),
                    isHls = false,
                )
            }

            runCatching { extractor.videoStreams }.getOrNull().orEmpty()
                .filter { !it.isVideoOnly && it.isProgressiveUrl() }
                .maxByOrNull { it.bitrate }
                ?.content
                ?.takeIf { it.isNotBlank() }
                ?.let { url ->
                    ResolvedStream(
                        url = url,
                        expiresAtMs = YouTubeHttp.expiryFor(url),
                        headers = YouTubeHttp.playbackHeadersFor(url),
                        isHls = false,
                    )
                }
        }.getOrNull()
    }

    private fun Stream.isProgressiveUrl(): Boolean =
        isUrl && deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !content.isNullOrBlank()

    /** Pista de audio original (no doblada) con el mayor bitrate. */
    private fun pickAudio(streams: List<AudioStream>): AudioStream? =
        streams.maxWithOrNull(
            compareBy<AudioStream>(
                { stream ->
                    val type = stream.audioTrackType
                    type == null || type == AudioTrackType.ORIGINAL
                },
                { stream -> stream.averageBitrate },
            )
        )

    private fun fetchInnertubeApiKey(): String {
        cachedInnertubeApiKey?.let { if (it.isNotBlank()) return it }

        synchronized(apiKeyLock) {
            cachedInnertubeApiKey?.let { if (it.isNotBlank()) return it }

            val request = Request.Builder()
                .url("https://www.youtube.com")
                .header(YouTubeHttp.HEADER_USER_AGENT, YouTubeHttp.USER_AGENT)
                .header("Cookie", CONSENT_COOKIE)
                .build()

            val key = runCatching {
                httpClient.newCall(request).execute().use { httpResponse ->
                    if (!httpResponse.isSuccessful) return@use ""
                    val html = httpResponse.body?.string().orEmpty()
                    INNERTUBE_KEY_REGEX.find(html)?.groupValues?.get(1).orEmpty()
                }
            }.getOrDefault("")

            if (key.isNotBlank()) cachedInnertubeApiKey = key
            return key
        }
    }

    // endregion

    // region Concurrencia

    /** Arranca [block] en segundo plano salvo que ya haya una resolucion en curso para [key]. */
    private fun startOnce(key: String, block: () -> ResolvedStream): CompletableFuture<ResolvedStream> {
        inFlight[key]?.let { return it }
        val future = CompletableFuture<ResolvedStream>()
        inFlight.putIfAbsent(key, future)?.let { return it }

        try {
            executor.execute {
                try {
                    future.complete(block())
                } catch (error: Throwable) {
                    future.completeExceptionally(error)
                } finally {
                    inFlight.remove(key, future)
                }
            }
        } catch (error: RejectedExecutionException) {
            inFlight.remove(key, future)
            future.completeExceptionally(error)
        }
        return future
    }

    private fun await(future: Future<ResolvedStream>): ResolvedStream {
        try {
            return future.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is IOException) throw cause
            throw StreamResolutionException("No se ha podido obtener el audio", cause)
        } catch (error: TimeoutException) {
            throw StreamResolutionException("Tiempo de espera agotado al obtener el audio", error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Resolución interrumpida")
        }
    }

    private class ResolverThreadFactory : ThreadFactory {
        private val counter = AtomicInteger(0)

        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "openfy-resolver-${counter.incrementAndGet()}").apply { isDaemon = true }
    }

    // endregion

    companion object {
        private const val AWAIT_TIMEOUT_MS = 45_000L
        private const val INNERTUBE_VISITOR_ID_URL =
            "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
        private const val INNERTUBE_SEARCH_URL = "https://www.youtube.com/youtubei/v1/search"
        private const val WEB_CLIENT_VERSION = "2.20250310.01.00"
        private const val FALLBACK_INNERTUBE_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
        private const val CONSENT_COOKIE = "SOCS=CAI; CONSENT=YES+1"
        private const val NONCE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private const val CPN_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val INNERTUBE_KEY_REGEX = Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]+)"""")
        private val DURATION_LABEL_REGEX = Regex("""^\d{1,2}:\d{2}(?::\d{2})?$""")
        private val ARTIST_SPLIT_REGEX = Regex("""\s+(?:feat\.?|ft\.?|x)\s+|[,&]""", RegexOption.IGNORE_CASE)
        private val STRAY_PUNCTUATION_REGEX = Regex("""[.,;:!?]+""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        /**
         * Genera consultas de respaldo ordenadas de mas especifica a mas permisiva:
         * 1. Consulta original recortada.
         * 2. Artista principal + titulo limpio de puntuacion (si difiere de la 1).
         * 3. `<consulta2 o consulta1> official audio`.
         */
        fun buildFallbackQueries(query: String): List<String> {
            val original = query.trim()
            if (original.isEmpty()) return emptyList()

            val queries = mutableListOf(original)
            val dashIndex = original.indexOf(" - ")
            val cleaned = if (dashIndex > 0) {
                val rawArtist = original.substring(0, dashIndex)
                val rawTitle = original.substring(dashIndex + 3)
                val primaryArtist = rawArtist
                    .split(ARTIST_SPLIT_REGEX, limit = 2)
                    .firstOrNull()
                    .orEmpty()
                    .let(::cleanQuerySegment)
                val cleanTitle = cleanQuerySegment(rawTitle)
                when {
                    primaryArtist.isNotEmpty() && cleanTitle.isNotEmpty() -> "$primaryArtist - $cleanTitle"
                    cleanTitle.isNotEmpty() -> cleanTitle
                    else -> primaryArtist
                }
            } else {
                cleanQuerySegment(original)
            }

            if (cleaned.isNotEmpty() && cleaned != original) {
                queries += cleaned
            }

            val baseForOfficial = if (queries.size > 1) cleaned else original
            val officialQuery = "$baseForOfficial official audio"
            if (!baseForOfficial.endsWith("official audio", ignoreCase = true) &&
                queries.none { it.equals(officialQuery, ignoreCase = true) }
            ) {
                queries += officialQuery
            }

            return queries
        }

        private fun cleanQuerySegment(value: String): String =
            value
                .replace(STRAY_PUNCTUATION_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
    }
}
