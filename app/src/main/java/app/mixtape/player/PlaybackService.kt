package app.mixtape.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import app.mixtape.MixtapeApp
import app.mixtape.core.model.SourceType
import app.mixtape.core.model.Track
import app.mixtape.core.model.display
import app.mixtape.ui.MainActivity
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Hosts the ExoPlayer inside a MediaSessionService, which gives us the media notification,
 * lock-screen and Bluetooth controls, and keeps audio alive in the background.
 */
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val car by lazy { CarLibrary(container) }
    private var countJob: kotlinx.coroutines.Job? = null
    private var djEngine: DjEngine? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var exoPlayer: ExoPlayer
    private var castPlayer: CastPlayer? = null
    private var censorEngine: CensorEngine? = null
    private val cleanState = CleanEditState()
    private val container get() = (application as MixtapeApp).container

    override fun onCreate() {
        super.onCreate()
        val dataSourceFactory = DataSource.Factory {
            MixtapeDataSource(
                resolver = container.resolver,
                http = container.http,
                key = container.crypto.dataKey,
                durationOf = { k -> runBlocking { container.library.getTrack(k)?.durationSec ?: 0L } },
            )
        }

        // Clean edits are applied to the decoded sound, just before it's played.
        val renderers = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink? {
                val base = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
                return CleanAudioSink(base, cleanState)
            }
        }

        // Songs start after under a second of sound instead of 2.5 seconds.
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 90_000, 750, 2_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        // Start at the speed the listener last chose.
        player.playbackParameters = speedParams(container.settings.speed.value, container.settings.keepPitch.value)

        // A song only counts as played (history, charts) once it's played for 30 seconds.
        val historyListener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                countJob?.cancel()
                val key = mediaItem?.mediaId ?: return
                val playlistId = mediaItem.mediaMetadata.extras?.getLong(EXTRA_PLAYLIST_ID, 0L)?.takeIf { it > 0 }
                countJob = scope.launch {
                    val p = { session?.player ?: exoPlayer }
                    app.mixtape.data.PlayCounting.awaitCounted(
                        isPlaying = { p()?.isPlaying == true },
                        durationMs = { p()?.duration?.coerceAtLeast(0L) ?: 0L },
                    )
                    launch(Dispatchers.IO) { container.library.recordPlay(key, playlistId) }
                }
            }
        }
        player.addListener(historyListener)
        exoPlayer = player

        // DJ mode: fades between songs and the DJ voice.
        djEngine = DjEngine(this, player, container.settings) { session?.player == null || session?.player === exoPlayer }
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { djEngine?.onTransition(mediaItem) }
        })

        // Your clean edits: beep / mute the marked parts while songs play on the phone.
        censorEngine = CensorEngine(container.censor, container.settings, cleanState) { exoPlayer }.also { it.start() }
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { censorEngine?.update() }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) { censorEngine?.update() }
        })

        // Chromecast: when a Cast session starts, the queue moves to the TV and the phone becomes
        // the remote; when it ends, playback comes back to the phone where it left off.
        CastSupport.context(this)?.let { castContext ->
            castPlayer = runCatching { CastPlayer(castContext) }.getOrNull()?.apply {
                addListener(historyListener)
                setSessionAvailabilityListener(object : SessionAvailabilityListener {
                    override fun onCastSessionAvailable() = switchToCast()
                    override fun onCastSessionUnavailable() = switchToLocal()
                })
            }
        }

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // A library session: the app, Android Auto and voice assistants can all browse and play.
        session = MediaLibrarySession.Builder(this, player, SessionCallback())
            .setSessionActivity(openApp)
            .build()

        if (castPlayer?.isCastSessionAvailable == true) switchToCast()
    }

    private fun currentQueue(p: Player): Triple<List<MediaItem>, Int, Long> =
        Triple((0 until p.mediaItemCount).map { p.getMediaItemAt(it) }, p.currentMediaItemIndex.coerceAtLeast(0), p.currentPosition.coerceAtLeast(0))

    private fun switchToCast() {
        val cast = castPlayer ?: return
        val s = session ?: return
        if (s.player === cast) return
        val (items, index, position) = currentQueue(exoPlayer)
        scope.launch {
            val castItems = kotlinx.coroutines.withContext(Dispatchers.IO) {
                items.map { buildCastItem(it.mediaId, it.mediaMetadata) }
            }
            if (castItems.any { it == null }) {
                android.widget.Toast.makeText(this@PlaybackService, "Casting needs the phone and TV on the same Wi-Fi", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            exoPlayer.pause()
            if (castItems.isNotEmpty()) {
                cast.setMediaItems(castItems.filterNotNull(), index, position)
                cast.prepare()
                cast.play()
            }
            s.player = cast
            exoPlayer.stop()
        }
    }

    private fun switchToLocal() {
        val cast = castPlayer ?: return
        val s = session ?: return
        if (s.player === exoPlayer) return
        val (items, index, position) = currentQueue(cast)
        val wasPlaying = cast.playWhenReady
        scope.launch {
            val local = kotlinx.coroutines.withContext(Dispatchers.IO) {
                items.map { buildPlayableItem(it.mediaId, it.mediaMetadata, container.downloads.completedFile(it.mediaId) != null) }
            }
            if (local.isNotEmpty()) {
                exoPlayer.setMediaItems(local, index, position)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = wasPlaying
            }
            s.player = exoPlayer
        }
    }

    /** A queue item for the TV: points at the phone's relay, with a content type it understands. */
    private fun buildCastItem(key: String, metadata: MediaMetadata): MediaItem? {
        val url = container.castRelay.urlFor(key) ?: return null
        return MediaItem.Builder()
            .setMediaId(key)
            .setUri(url)
            .setMimeType(container.castRelay.mimeFor(key))
            .setMediaMetadata(metadata)
            .build()
    }

    /**
     * Controllers can't send playable URIs across the session boundary, so items arrive with just
     * an id (the track key) and metadata. We attach our routing URI here.
     */
    private inner class SessionCallback : MediaLibrarySession.Callback {
        /** Turns queue items (track keys, or songs picked in the car) into things the player can play. */
        private suspend fun playable(items: List<MediaItem>): MutableList<MediaItem> {
            val downloads = container.downloads
            val casting = castPlayer != null && session?.player === castPlayer
            return items.map { item ->
                val key = CarLibrary.parse(item.mediaId)?.second ?: item.mediaId
                if (casting) {
                    buildCastItem(key, item.mediaMetadata) ?: buildPlayableItem(key, item.mediaMetadata, false)
                } else {
                    val offline = downloads.completedFile(key) != null
                    buildPlayableItem(key, item.mediaMetadata, offline)
                }
            }.toMutableList()
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future(Dispatchers.IO) {
            // "Hey Google, play ... on Mixtape": an item with only a search query.
            val voice = mediaItems.singleOrNull()?.takeIf { it.mediaId.isEmpty() }?.requestMetadata?.searchQuery
            if (voice != null) {
                val found = car.search(voice).take(25)
                return@future playable(found.map { controllerItem(it) })
            }
            playable(mediaItems)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future(Dispatchers.IO) {
            val one = mediaItems.singleOrNull()
            // A song picked in the car: play its whole list from that song.
            if (one != null && CarLibrary.isCarId(one.mediaId)) {
                val (list, index) = car.expand(one.mediaId) ?: (emptyList<Track>() to 0)
                if (list.isNotEmpty()) {
                    val playlistId = CarLibrary.parse(one.mediaId)?.first
                        ?.takeIf { it.startsWith("pl:") }?.removePrefix("pl:")?.toLongOrNull()
                    return@future MediaSession.MediaItemsWithStartPosition(
                        playable(list.map { controllerItem(it, playlistId) }), index, startPositionMs,
                    )
                }
            }
            val voice = one?.takeIf { it.mediaId.isEmpty() }?.requestMetadata?.searchQuery
            if (voice != null) {
                val found = car.search(voice).take(25)
                return@future MediaSession.MediaItemsWithStartPosition(playable(found.map { controllerItem(it) }), 0, 0)
            }
            MediaSession.MediaItemsWithStartPosition(playable(mediaItems), startIndex, startPositionMs)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(car.root(), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
            val all = runCatching { car.children(parentId) }.getOrDefault(emptyList())
            val from = (page.coerceAtLeast(0).toLong() * pageSize.coerceAtLeast(1)).coerceAtMost(all.size.toLong()).toInt()
            val to = (from + pageSize.coerceAtLeast(1)).coerceAtMost(all.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, to)), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future(Dispatchers.IO) {
            car.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
                ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            scope.launch(Dispatchers.IO) {
                val found = runCatching { car.search(query) }.getOrDefault(emptyList())
                session.notifySearchResultChanged(browser, query, found.size, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
            var all = car.searchResults(query)
            if (all.isEmpty()) { car.search(query); all = car.searchResults(query) }
            val from = (page.coerceAtLeast(0) * pageSize.coerceAtLeast(1)).coerceAtMost(all.size)
            val to = (from + pageSize.coerceAtLeast(1)).coerceAtMost(all.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, to)), params)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        djEngine?.release()
        censorEngine?.stop()
        castPlayer?.setSessionAvailabilityListener(null)
        castPlayer?.release()
        exoPlayer.release()
        container.castRelay.stop()
        session?.run {
            release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** Which of your playlists a queue item was started from (for "top playlists"). */
        const val EXTRA_PLAYLIST_ID = "playlistId"

        /** Part of a DJ mix (fades between songs, the DJ voice). */
        const val EXTRA_DJ = "dj"

        /** What the DJ says as this song starts (empty = nothing). */
        const val EXTRA_DJ_INTRO = "djIntro"

        /** Party DJ: play only this part of the song (ms), then move on. */
        const val EXTRA_DJ_START = "djStart"
        const val EXTRA_DJ_END = "djEnd"

        fun buildPlayableItem(key: String, metadata: MediaMetadata, offline: Boolean): MediaItem {
            val isSoundCloud = SourceType.fromKey(key) == SourceType.SOUNDCLOUD
            val useHls = isSoundCloud && !offline
            val b = MediaItem.Builder()
                .setMediaId(key)
                .setUri(TrackUri.of(key, hls = useHls))
                .setMimeType(if (useHls) MimeTypes.APPLICATION_M3U8 else null)
                .setMediaMetadata(metadata)
            // Party DJ: just the best part of the song.
            val ex = metadata.extras
            val start = ex?.getLong(EXTRA_DJ_START, -1L) ?: -1L
            val end = ex?.getLong(EXTRA_DJ_END, -1L) ?: -1L
            if (start >= 0 && end > start) {
                b.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start).setEndPositionMs(end).build()
                )
            }
            return b.build()
        }

        /** What the UI sends to the session. */
        fun controllerItem(
            track: Track,
            playlistId: Long? = null,
            djIntro: String? = null,
            /** Party DJ: the part of the song to play (ms). */
            djPart: Pair<Long, Long>? = null,
        ): MediaItem {
            val extras = Bundle().apply {
                putString("source", track.source.label)
                if (playlistId != null && playlistId > 0) putLong(EXTRA_PLAYLIST_ID, playlistId)
                if (djIntro != null) {
                    putBoolean(EXTRA_DJ, true)
                    putString(EXTRA_DJ_INTRO, djIntro)
                }
                if (djPart != null) {
                    putLong(EXTRA_DJ_START, djPart.first)
                    putLong(EXTRA_DJ_END, djPart.second)
                }
            }
            val shown = track.display()
            val meta = MediaMetadata.Builder()
                .setTitle(shown.title)
                .setArtist(shown.artist)
                .setAlbumTitle(track.album)
                .setArtworkUri(track.artworkUrl?.let { android.net.Uri.parse(it) })
                .setDurationMs(if (track.durationSec > 0) track.durationSec * 1000 else null)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setExtras(extras)
                .build()
            return MediaItem.Builder().setMediaId(track.key).setMediaMetadata(meta).build()
        }
    }
}
