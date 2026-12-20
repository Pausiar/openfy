package com.pausiar.openfy.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.pausiar.openfy.MainActivity
import com.pausiar.openfy.OpenfyApplication
import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

@OptIn(UnstableApi::class)
class OpenfyPlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private lateinit var streamResolver: YouTubeStreamResolver

    private var consecutiveErrors = 0
    private var retriedMediaId: String? = null

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            retriedMediaId = null
            prefetchUpcoming()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                consecutiveErrors = 0
                retriedMediaId = null
                ensureCurrentItemFirstInShuffle()
                prefetchUpcoming()
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            if (shuffleModeEnabled) ensureCurrentItemFirstInShuffle()
            prefetchUpcoming()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            prefetchUpcoming()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                consecutiveErrors = 0
                retriedMediaId = null
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val player = exoPlayer ?: return
            val currentItem = player.currentMediaItem
            val currentUri = currentItem?.localConfiguration?.uri
            val currentMediaId = currentItem?.mediaId
            val isResolutionFailure = error.hasCause<StreamResolutionException>()

            if (currentMediaId != null &&
                PlaybackUris.isCustom(currentUri) &&
                !isResolutionFailure &&
                retriedMediaId != currentMediaId
            ) {
                retriedMediaId = currentMediaId
                streamResolver.invalidateSearch(currentUri)
                player.prepare()
                player.playWhenReady = true
                return
            }

            retriedMediaId = null
            skipAfterError()
        }
    }

    override fun onCreate() {
        super.onCreate()

        streamResolver = (application as OpenfyApplication).appContainer.youtubeStreamResolver

        // Sin User-Agent fijo: cada peticion lleva las cabeceras adecuadas para su URL
        // (ver YouTubeHttp.playbackHeadersFor), anadidas por el ResolvingDataSource hijo.
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)

        val upstreamFactory = DefaultDataSource.Factory(this, httpDataSourceFactory)
        val mediaSourceFactory = OpenfyMediaSourceFactory(upstreamFactory, streamResolver)
            .setLoadErrorHandlingPolicy(StreamLoadErrorPolicy(streamResolver, originalUri = null))

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(playerListener)
        exoPlayer = player

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(buildSessionActivity())
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null ||
            !player.playWhenReady ||
            player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            // No hay nada sonando: liberamos la cola (quita la notificacion) y paramos el servicio.
            player?.stop()
            player?.clearMediaItems()
            stopSelf()
        }
    }

    override fun onDestroy() {
        exoPlayer?.removeListener(playerListener)
        mediaSession?.player?.release()
        mediaSession?.release()
        mediaSession = null
        exoPlayer = null
        super.onDestroy()
    }

    private fun buildSessionActivity(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Resuelve en segundo plano las 2 siguientes pistas para que los saltos sean inmediatos. */
    private fun prefetchUpcoming() {
        val player = exoPlayer ?: return
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return

        var index = player.currentMediaItemIndex
        repeat(PREFETCH_COUNT) {
            index = timeline.getNextWindowIndex(index, player.repeatMode.withoutRepeatOne(), player.shuffleModeEnabled)
            if (index == C.INDEX_UNSET || index == player.currentMediaItemIndex) return
            val uri = player.getMediaItemAt(index).localConfiguration?.uri ?: return@repeat
            streamResolver.prefetch(uri)
        }
    }

    /**
     * Con shuffle activo, ExoPlayer genera un orden aleatorio en el que la pista inicial puede
     * quedar en medio (y las anteriores no sonarian nunca sin repeticion). Reordenamos para
     * que la pista actual sea la primera y el resto vaya en orden aleatorio.
     */
    private fun ensureCurrentItemFirstInShuffle() {
        val player = exoPlayer ?: return
        if (!player.shuffleModeEnabled) return
        val count = player.mediaItemCount
        if (count <= 1) return
        val current = player.currentMediaItemIndex
        if (current !in 0 until count) return
        if (player.currentTimeline.getFirstWindowIndex(true) == current) return

        val order = IntArray(count)
        order[0] = current
        val rest = (0 until count).filter { it != current }.shuffled()
        rest.forEachIndexed { position, value -> order[position + 1] = value }
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
    }

    /** Ante un error de carga salta a la siguiente pista, con un limite de fallos seguidos. */
    private fun skipAfterError() {
        val player = exoPlayer ?: return
        consecutiveErrors++
        if (consecutiveErrors > MAX_CONSECUTIVE_ERRORS) {
            consecutiveErrors = 0
            return
        }
        if (!player.hasNextMediaItem()) return
        player.seekToNextMediaItem()
        player.prepare()
        player.playWhenReady = true
    }

    private fun Int.withoutRepeatOne(): Int =
        if (this == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_ALL else this

    /**
     * Fabrica de [MediaSource] que delega URIs normales a [DefaultMediaSourceFactory] y envuelve
     * las URIs propias (`openfy-yt://`, `openfy-search://`) en [LazyResolvingMediaSource] para
     * poder elegir dinamicamente [HlsMediaSource] o [ProgressiveMediaSource] tras resolver.
     */
    private class OpenfyMediaSourceFactory(
        private val upstreamFactory: DataSource.Factory,
        private val streamResolver: YouTubeStreamResolver,
    ) : MediaSource.Factory {
        private val defaultFactory = DefaultMediaSourceFactory(upstreamFactory)
        private var drmSessionManagerProvider: DrmSessionManagerProvider? = null
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

        override fun setDrmSessionManagerProvider(
            drmSessionManagerProvider: DrmSessionManagerProvider,
        ): MediaSource.Factory {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(
            loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
        ): MediaSource.Factory {
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            return this
        }

        override fun getSupportedTypes(): IntArray =
            intArrayOf(C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_OTHER)

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val uri = mediaItem.localConfiguration?.uri
            if (!PlaybackUris.isCustom(uri) || uri == null) {
                return defaultFactory.createMediaSource(mediaItem)
            }
            return LazyResolvingMediaSource(
                originalMediaItem = mediaItem,
                customUri = uri,
                upstreamFactory = upstreamFactory,
                streamResolver = streamResolver,
                drmSessionManagerProvider = drmSessionManagerProvider,
            )
        }
    }

    /**
     * Resuelve [customUri] de forma asincrona al prepararse, creando un [HlsMediaSource] o
     * [ProgressiveMediaSource] hijo con las cabeceras necesarias y preservando el [MediaItem]
     * original en el [Timeline].
     */
    private class LazyResolvingMediaSource(
        private val originalMediaItem: MediaItem,
        private val customUri: Uri,
        private val upstreamFactory: DataSource.Factory,
        private val streamResolver: YouTubeStreamResolver,
        private val drmSessionManagerProvider: DrmSessionManagerProvider?,
    ) : CompositeMediaSource<Void?>() {

        private var childMediaSource: MediaSource? = null
        private var resolutionError: IOException? = null
        private var playbackHandler: Handler? = null

        @Volatile
        private var released = false

        @Volatile
        private var preparationToken = 0

        override fun getMediaItem(): MediaItem = originalMediaItem

        override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
            super.prepareSourceInternal(mediaTransferListener)
            released = false
            childMediaSource = null
            resolutionError = null
            val token = ++preparationToken
            val handler = Util.createHandlerForCurrentLooper()
            playbackHandler = handler

            streamResolver.resolveAsync(customUri).whenComplete { resolved, error ->
                handler.post {
                    if (released || token != preparationToken) return@post

                    if (error != null) {
                        val unwrapped = unwrapError(error)
                        resolutionError = unwrapped as? IOException
                            ?: StreamResolutionException(unwrapped.message ?: "No se ha podido resolver el stream", unwrapped)
                        return@post
                    }

                    val stream = resolved ?: run {
                        resolutionError = StreamResolutionException("Stream vacío para $customUri")
                        return@post
                    }

                    val headerFactory = ResolvingDataSource.Factory(upstreamFactory) { dataSpec ->
                        dataSpec.withAdditionalHeaders(stream.headers)
                    }
                    val errorPolicy = StreamLoadErrorPolicy(streamResolver, originalUri = customUri)
                    val isHls = stream.isHls || YouTubeHttp.isHlsUrl(stream.url)

                    val childItem = MediaItem.Builder()
                        .setUri(Uri.parse(stream.url))
                        .setMediaId(originalMediaItem.mediaId)
                        .apply {
                            if (isHls) setMimeType(MimeTypes.APPLICATION_M3U8)
                        }
                        .build()

                    val child = if (isHls) {
                        HlsMediaSource.Factory(headerFactory)
                            .setLoadErrorHandlingPolicy(errorPolicy)
                            .apply {
                                drmSessionManagerProvider?.let(::setDrmSessionManagerProvider)
                            }
                            .createMediaSource(childItem)
                    } else {
                        ProgressiveMediaSource.Factory(headerFactory)
                            .setLoadErrorHandlingPolicy(errorPolicy)
                            .apply {
                                drmSessionManagerProvider?.let(::setDrmSessionManagerProvider)
                            }
                            .createMediaSource(childItem)
                    }

                    childMediaSource = child
                    prepareChildSource(null, child)
                }
            }
        }

        override fun onChildSourceInfoRefreshed(
            childSourceId: Void?,
            mediaSource: MediaSource,
            newTimeline: Timeline,
        ) {
            val wrapped = object : ForwardingTimeline(newTimeline) {
                override fun getWindow(
                    windowIndex: Int,
                    window: Window,
                    defaultPositionProjectionUs: Long,
                ): Window {
                    super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                    window.mediaItem = originalMediaItem
                    return window
                }
            }
            refreshSourceInfo(wrapped)
        }

        override fun maybeThrowSourceInfoRefreshError() {
            resolutionError?.let { throw it }
            super.maybeThrowSourceInfoRefreshError()
        }

        override fun createPeriod(
            id: MediaSource.MediaPeriodId,
            allocator: Allocator,
            startPositionUs: Long,
        ): MediaPeriod {
            val child = childMediaSource
                ?: throw IllegalStateException("MediaSource hijo no preparado todavía")
            return child.createPeriod(id, allocator, startPositionUs)
        }

        override fun releasePeriod(mediaPeriod: MediaPeriod) {
            childMediaSource?.releasePeriod(mediaPeriod)
        }

        override fun releaseSourceInternal() {
            released = true
            preparationToken++
            playbackHandler?.removeCallbacksAndMessages(null)
            playbackHandler = null
            childMediaSource = null
            resolutionError = null
            super.releaseSourceInternal()
        }

        private fun unwrapError(error: Throwable): Throwable {
            var current: Throwable = error
            while ((current is CompletionException || current is ExecutionException) && current.cause != null) {
                current = current.cause!!
            }
            return current
        }
    }

    /**
     * - Los fallos de resolucion no se reintentan (ya se probaron todas las estrategias).
     * - Un 403/410 de googlevideo suele indicar URL caducada: se invalida la cache para la
     *   URI original (p. ej. `openfy-yt://` / `openfy-search://`) para que el reintento vuelva
     *   a resolver.
     */
    private class StreamLoadErrorPolicy(
        private val resolver: YouTubeStreamResolver,
        private val originalUri: Uri?,
    ) : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val error = loadErrorInfo.exception
            if (error.hasCause<StreamResolutionException>()) return C.TIME_UNSET

            val responseCode = error.findCause<HttpDataSource.InvalidResponseCodeException>()?.responseCode
            if (responseCode == 403 || responseCode == 410) {
                resolver.invalidate(originalUri ?: loadErrorInfo.loadEventInfo.dataSpec.uri)
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private companion object {
        const val HTTP_CONNECT_TIMEOUT_MS = 10_000
        const val HTTP_READ_TIMEOUT_MS = 15_000
        const val PREFETCH_COUNT = 2
        const val MAX_CONSECUTIVE_ERRORS = 5
    }
}

private inline fun <reified T : Throwable> Throwable.findCause(): T? {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is T) return current
        current = current.cause
        depth++
    }
    return null
}

private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean = findCause<T>() != null
