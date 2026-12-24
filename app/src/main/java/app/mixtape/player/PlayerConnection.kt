package app.mixtape.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.mixtape.core.model.Track
import app.mixtape.core.model.display
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class NowPlaying(
    val key: String,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
)

data class PlayerUiState(
    val nowPlaying: NowPlaying? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val queue: List<NowPlaying> = emptyList(),
    val currentIndex: Int = -1,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val speed: Float = 1f,
    val keepPitch: Boolean = true,
    /** Similar songs are being fetched to continue the queue. */
    val radioLoading: Boolean = false,
)

/** UI-side handle on the PlaybackService via a MediaController. */
class PlayerConnection(
    private val context: Context,
    private val settings: app.mixtape.data.Settings,
    private val library: app.mixtape.data.LibraryRepository,
    private val radio: app.mixtape.source.RadioEngine,
    private val resume: app.mixtape.data.ResumeStore,
    /** Finds songs' timed lyrics, so the party DJ can jump to the chorus. */
    private val lyrics: app.mixtape.source.LyricsClient? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var controller: MediaController? = null
    private var connecting = false
    private var pending: ((MediaController) -> Unit)? = null
    private var ticker: Job? = null

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errors: SharedFlow<String> = _errors

    fun connect() {
        if (controller != null || connecting) return
        connecting = true
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            connecting = false
            val c = runCatching { future.get() }.getOrNull() ?: return@addListener
            controller = c
            c.addListener(listener)
            refresh()
            pending?.invoke(c)
            pending = null
        }, ContextCompat.getMainExecutor(context))
    }

    private fun withController(block: (MediaController) -> Unit) {
        val c = controller
        if (c != null) block(c) else {
            pending = block
            connect()
        }
    }

    private var consecutiveErrors = 0

    // ---- "Remember my place" ----

    /** The song playing and where it was at the last tick, saved when you skip away from it. */
    private var spotKey: String? = null
    private var spotPos = 0L
    private var spotDur = 0L
    private var spotTicks = 0

    private fun noteSpot(c: MediaController, saveNow: Boolean) {
        val key = c.currentMediaItem?.mediaId ?: return
        spotKey = key
        spotPos = c.currentPosition.coerceAtLeast(0)
        spotDur = c.duration.takeIf { it > 0 } ?: 0
        if (saveNow && resume.remembers(key)) resume.save(key, spotPos, spotDur)
    }

    private fun onSongChanged(c: MediaController, reason: Int) {
        val prev = spotKey
        if (prev != null && resume.remembers(prev)) {
            // Played to the end: next time it starts from the beginning. Skipped away: keep the spot.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                resume.clear(prev)
            } else resume.save(prev, spotPos, spotDur)
        }
        val key = c.currentMediaItem?.mediaId
        spotKey = key
        spotPos = 0
        spotDur = 0
        if (key != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && resume.remembers(key)) {
            val at = resume.get(key)
            if (at != null && c.currentPosition < 3_000) c.seekTo(at.positionMs)
        }
    }

    /** Plays the list from the song you were on last time, at the spot you stopped. */
    fun continueFrom(tracks: List<Track>, playlistId: Long? = null): Boolean {
        val (index, at) = resume.lastIn(tracks.map { it.key }) ?: return false
        playTracks(tracks, index, startPositionMs = at.positionMs, playlistId = playlistId)
        return true
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            controller?.let { onSongChanged(it, reason) }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED) && player.isPlaying) consecutiveErrors = 0
            refresh()
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                )
            ) {
                controller?.let { maybeAutoplay(it, force = false) }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val botBlock = app.mixtape.core.net.YouTubeLimits.isBotBlock(error)
            val msg = if (botBlock) app.mixtape.core.net.YouTubeLimits.FRIENDLY_MESSAGE
            else error.cause?.message ?: error.message ?: "Playback error"
            _errors.tryEmit(msg)
            consecutiveErrors++
            if (botBlock) return
            // Skip a track that cannot be played rather than stalling the queue (but don't
            // race through everything when the network is simply down).
            controller?.let { c ->
                if (consecutiveErrors <= 3 && c.hasNextMediaItem()) {
                    c.seekToNextMediaItem()
                    c.prepare()
                    c.play()
                }
            }
        }
    }

    private fun MediaItem.toNowPlaying() = NowPlaying(
        key = mediaId,
        title = mediaMetadata.title?.toString() ?: "",
        artist = mediaMetadata.artist?.toString() ?: "",
        artworkUrl = mediaMetadata.artworkUri?.toString(),
    )

    private fun refresh() {
        val c = controller ?: return
        val queue = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).toNowPlaying() }
        _state.value = PlayerUiState(
            nowPlaying = c.currentMediaItem?.toNowPlaying(),
            isPlaying = c.isPlaying,
            isBuffering = c.playbackState == Player.STATE_BUFFERING,
            positionMs = c.currentPosition.coerceAtLeast(0),
            durationMs = c.duration.takeIf { it > 0 } ?: 0,
            shuffle = c.shuffleModeEnabled,
            repeatMode = c.repeatMode,
            queue = queue,
            currentIndex = c.currentMediaItemIndex,
            hasNext = c.hasNextMediaItem(),
            hasPrevious = c.hasPreviousMediaItem() || c.currentPosition > 3000,
            speed = c.playbackParameters.speed,
            keepPitch = settings.keepPitch.value,
            radioLoading = radioJob?.isActive == true,
        )
        if (c.isPlaying) startTicker() else {
            stopTicker()
            if (c.playbackState == Player.STATE_READY) noteSpot(c, saveNow = true)
        }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                val c = controller ?: break
                _state.value = _state.value.copy(
                    positionMs = c.currentPosition.coerceAtLeast(0),
                    durationMs = c.duration.takeIf { it > 0 } ?: _state.value.durationMs,
                )
                // Remember the spot every few seconds, in case the app is closed while playing.
                noteSpot(c, saveNow = ++spotTicks % 10 == 0)
                delay(500)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    // ---- Autoplay (song radio) ----

    private var radioJob: Job? = null
    private var radioSeedKey: String? = null
    /** Songs autoplay added, so changing the autoplay source can swap them out. */
    private val radioKeys = HashSet<String>()

    /**
     * When the queue is about to run out, append songs similar to the one playing, the way Spotify
     * keeps going after a song you searched for. [force] starts it regardless of the setting
     * ("Start radio").
     */
    private fun maybeAutoplay(c: MediaController, force: Boolean) {
        // A DJ mix tops itself up with its own picks.
        if (isDj(c.currentMediaItem)) { maybeDjRefill(c); return }
        if (!force && !settings.autoplay.value) return
        if (c.mediaItemCount == 0) return
        if (!force && c.repeatMode != Player.REPEAT_MODE_OFF) return
        val remaining = if (c.shuffleModeEnabled) {
            if (c.hasNextMediaItem()) 2 else 0
        } else c.mediaItemCount - 1 - c.currentMediaItemIndex
        if (!force && remaining > 1) return
        val seedKey = c.currentMediaItem?.mediaId ?: return
        if (radioJob?.isActive == true) return
        if (!force && seedKey == radioSeedKey) return
        radioSeedKey = seedKey

        val queued = (0 until c.mediaItemCount).map { i ->
            val item = c.getMediaItemAt(i)
            val key = item.mediaId
            Track(
                source = runCatching { app.mixtape.core.model.SourceType.fromKey(key) }
                    .getOrDefault(app.mixtape.core.model.SourceType.YOUTUBE),
                sourceId = Track.sourceIdOf(key),
                title = item.mediaMetadata.title?.toString() ?: "",
                artist = item.mediaMetadata.artist?.toString() ?: "",
            )
        }
        radioJob = scope.launch {
            refresh()
            try {
                val seed = library.getTrack(seedKey) ?: queued.firstOrNull { it.key == seedKey } ?: return@launch
                val recent = runCatching { library.recent().first().take(40) }.getOrDefault(emptyList())
                val more = radio.similarTo(seed, queued + recent).ifEmpty {
                    // No internet (or nothing found): similar songs you've downloaded instead.
                    library.similarDownloaded(seed, queued.map { it.key }.toSet())
                }
                if (more.isEmpty()) return@launch
                library.saveTracks(more)
                radioKeys += more.map { it.key }
                val cc = controller ?: return@launch
                val before = cc.mediaItemCount
                val ended = cc.playbackState == Player.STATE_ENDED
                cc.addMediaItems(more.map { PlaybackService.controllerItem(it) })
                if (ended && before > 0) {
                    cc.seekTo(before, 0)
                    cc.prepare()
                    cc.play()
                }
            } finally {
                refresh()
            }
        }
    }

    // ---- DJ mode ----

    private val _djLoading = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** DJ mode is putting the first songs of a mix together. */
    val djLoading: kotlinx.coroutines.flow.StateFlow<Boolean> = _djLoading
    private var djJob: Job? = null
    /** Songs already in this DJ session, so nothing repeats. */
    private val djUsed = HashSet<String>()
    private var djSegments = 0

    private fun isDj(item: MediaItem?) = item?.mediaMetadata?.extras?.getBoolean(PlaybackService.EXTRA_DJ, false) == true

    /** Whether a DJ mix is playing. */
    fun djPlaying(): Boolean = isDj(controller?.currentMediaItem)

    /**
     * DJ mode: a non-stop mix of songs you love and new ones like them, in short runs of the same
     * vibe, with the DJ introducing songs and smooth fades between them (done in [DjEngine]).
     */
    fun startDj(onEmpty: () -> Unit = {}) {
        if (djJob?.isActive == true) return
        radioJob?.cancel()
        djUsed.clear()
        djSegments = 0
        djCount = 0
        djJob = scope.launch {
            _djLoading.value = true
            try {
                val batch = buildDjBatch(first = true)
                if (batch.isEmpty()) { onEmpty(); return@launch }
                withController { c ->
                    c.shuffleModeEnabled = false
                    c.repeatMode = Player.REPEAT_MODE_OFF
                    c.setMediaItems(batch, 0, 0)
                    c.prepare()
                    c.play()
                }
            } finally {
                _djLoading.value = false
            }
        }
    }

    private fun maybeDjRefill(c: MediaController) {
        val remaining = c.mediaItemCount - 1 - c.currentMediaItemIndex
        if (remaining > 3 || djJob?.isActive == true) return
        djJob = scope.launch {
            val more = runCatching { buildDjBatch(first = false) }.getOrDefault(emptyList())
            if (more.isNotEmpty()) controller?.addMediaItems(more)
        }
    }

    /**
     * Runs of songs: each starts from one of your favourites, then songs with the same vibe.
     * Party DJ (the default) plays each song's best part for about a minute and moves on;
     * otherwise whole songs.
     */
    private suspend fun buildDjBatch(first: Boolean): List<MediaItem> {
        val partMs = settings.djPartSec.value * 1000L
        val party = partMs > 0
        val favourites = library.djFavourites().filter { it.key !in djUsed }.shuffled()
        if (favourites.isEmpty()) return emptyList()
        // Different artists for each run, so the mix moves around. Party mode goes through songs
        // faster, so it plans more of them at once.
        val seeds = favourites.distinctBy { it.artist.lowercase() }.take(if (party) 3 else 2)
        val recent = runCatching { library.recent().first().take(40) }.getOrDefault(emptyList())
        val runs = mutableListOf<Pair<List<Track>, Set<String>>>()
        for (seed in seeds) {
            djUsed += seed.key
            val similar = runCatching { radio.similarTo(seed, recent) }.getOrDefault(emptyList())
                .ifEmpty { library.similarDownloaded(seed, djUsed) }
                .filter { it.key !in djUsed }
            // A run: your favourite, two like it, maybe another favourite by a similar artist, one more new one.
            val friendsFav = favourites.firstOrNull { f -> f.key !in djUsed && f.key != seed.key && similar.any { it.artist.equals(f.artist, true) } }
            val run = (listOfNotNull(seed) + similar.take(2) + listOfNotNull(friendsFav) + similar.drop(2).take(1)).distinctBy { it.key }
            djUsed += run.map { it.key }
            runs += run to setOfNotNull(seed.key, friendsFav?.key)
        }
        val all = runs.flatMap { it.first }
        library.saveTracks(all)
        // Party DJ: find each song's best part (all at once, so it's quick).
        val parts: Map<String, Pair<Long, Long>> = if (!party) emptyMap() else kotlinx.coroutines.coroutineScope {
            all.map { t -> t.key to async { kotlinx.coroutines.withTimeoutOrNull(5_000) { bestPart(t, partMs) } ?: guessPart(t, partMs) } }
                .associate { (k, d) -> k to d.await() }
                .filterValues { it != null }.mapValues { it.value!! }
        }
        val out = mutableListOf<MediaItem>()
        for ((n, pair) in runs.withIndex()) {
            val (run, favs) = pair
            for ((i, t) in run.withIndex()) {
                val intro = djLine(t, t.key in favs, firstOfMix = first && n == 0 && i == 0, runStart = i == 0, party = party, count = djCount++)
                out += PlaybackService.controllerItem(t, djIntro = intro, djPart = parts[t.key])
            }
            djSegments++
        }
        return out
    }

    private var djCount = 0

    /**
     * The best bit of a song to play at a party: where the chorus first comes in (the lines
     * repeated most in its timed lyrics), from just before it, for [lengthMs].
     */
    private suspend fun bestPart(t: Track, lengthMs: Long): Pair<Long, Long>? {
        val dur = t.durationSec * 1000
        if (dur in 1 until lengthMs + 20_000) return null // short song: play it all
        val shown = t.display()
        val found = lyrics?.find(shown.title, shown.artist, t.durationSec) ?: return guessPart(t, lengthMs)
        val lines = found.synced.filter { it.text.isNotBlank() }
        if (lines.size < 6) return guessPart(t, lengthMs)
        fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").trim()
        val groups = lines.groupBy { norm(it.text) }.filterKeys { it.length >= 8 }
        val top = groups.values.filter { it.size >= 2 }.maxOfOrNull { it.size } ?: return guessPart(t, lengthMs)
        // The earliest time a most-repeated line is sung (after the intro): that's the chorus coming in.
        val chorusAt = groups.values.filter { it.size == top }.flatten().map { it.startMs }.filter { it >= 15_000 }.minOrNull()
            ?: return guessPart(t, lengthMs)
        var start = (chorusAt - 2_000).coerceAtLeast(0)
        if (dur > 0 && start + lengthMs > dur - 1_000) start = (dur - lengthMs - 1_000).coerceAtLeast(0)
        return start to start + lengthMs
    }

    /** No lyrics to go on: skip the intro and play from about a quarter of the way in. */
    private fun guessPart(t: Track, lengthMs: Long): Pair<Long, Long>? {
        val dur = t.durationSec * 1000
        if (dur <= 0 || dur < lengthMs + 20_000) return null
        val start = (dur * 28 / 100).coerceIn(20_000L, (dur - lengthMs - 3_000).coerceAtLeast(20_000L))
        return start to start + lengthMs
    }

    /**
     * What the DJ says as a song starts ("" = let the music play). Party DJ: a short shout every
     * few songs; whole songs: at the start of each run.
     */
    private fun djLine(t: Track, favourite: Boolean, firstOfMix: Boolean, runStart: Boolean, party: Boolean, count: Int): String {
        val shown = t.display()
        val song = "${shown.title}, by ${shown.artist}".trim().trimEnd(',')
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val time = when (hour) { in 5..11 -> "this morning"; in 12..16 -> "this afternoon"; in 17..21 -> "tonight"; else -> "late tonight" }
        if (firstOfMix) {
            return if (party) "It's your Mixtape DJ. Let's get this party started. $song!"
            else "Hey, it's your Mixtape DJ. I've put together a mix for you $time. Let's start with one you love: $song."
        }
        if (party) {
            if (count % 5 != 0) return ""
            return listOf(
                "Keep it going! $song.",
                "Big one coming in. $song!",
                "You know this one. $song!",
                "Let's switch it up. $song.",
                "Turn it up! $song.",
                "Fresh one for you. $song.",
            )[(count / 5) % 6]
        }
        return when {
            runStart && favourite -> listOf(
                "Switching it up. Here's one you've had on repeat: $song.",
                "Back to a favourite of yours: $song.",
                "Let's change the vibe a little. $song.",
                "You've been playing this one a lot. $song.",
            )[count % 4]
            else -> ""
        }
    }

    /** Plays this song, then a radio of similar songs after it. */
    fun startRadio(track: Track) {
        radioJob?.cancel()
        radioSeedKey = null
        withController { c ->
            c.shuffleModeEnabled = false
            c.setMediaItems(listOf(PlaybackService.controllerItem(track)), 0, 0)
            c.prepare()
            c.play()
            maybeAutoplay(c, force = true)
        }
    }

    /**
     * Plays just this song, then songs similar to it (not the rest of the list it was in): what
     * tapping a song in search or Downloads does. Offline, the similar songs come from your downloads.
     */
    fun playThenSimilar(track: Track) {
        scope.launch { library.saveTracks(listOf(track)) }
        radioKeys.clear()
        startRadio(track)
    }

    /** Switch where autoplay's songs come from, and redo the upcoming autoplay songs straight away. */
    fun setRadioSource(source: app.mixtape.data.RadioSource) {
        settings.setRadioSource(source)
        withController { c ->
            radioJob?.cancel()
            val current = c.currentMediaItemIndex
            for (i in c.mediaItemCount - 1 downTo current + 1) {
                if (c.getMediaItemAt(i).mediaId in radioKeys) c.removeMediaItem(i)
            }
            radioSeedKey = null
            if (settings.autoplay.value && c.mediaItemCount > 0) maybeAutoplay(c, force = true)
        }
    }

    /** The exact play position right now (the UI state only updates twice a second). */
    fun positionNow(): Long = controller?.currentPosition?.coerceAtLeast(0) ?: _state.value.positionMs

    fun seekToAndPlay(ms: Long) = withController { it.seekTo(ms.coerceAtLeast(0)); it.play() }

    fun setAutoplay(on: Boolean) {
        settings.setAutoplay(on)
        if (on) controller?.let { maybeAutoplay(it, force = false) }
        refresh()
    }

    fun playTracks(
        tracks: List<Track>,
        startIndex: Int = 0,
        shuffle: Boolean = false,
        startPositionMs: Long = 0,
        /** Set when playing from one of your playlists, so it counts towards your top playlists. */
        playlistId: Long? = null,
    ) {
        if (tracks.isEmpty()) return
        radioJob?.cancel()
        radioSeedKey = null
        radioKeys.clear()
        withController { c ->
            c.shuffleModeEnabled = shuffle
            c.setMediaItems(tracks.map { PlaybackService.controllerItem(it, playlistId) }, startIndex.coerceIn(tracks.indices), startPositionMs.coerceAtLeast(0))
            c.prepare()
            c.play()
        }
    }

    fun playNext(track: Track) = withController { c ->
        val item = PlaybackService.controllerItem(track)
        if (c.mediaItemCount == 0) {
            c.setMediaItem(item); c.prepare(); c.play()
        } else c.addMediaItem(c.currentMediaItemIndex + 1, item)
    }

    fun addToQueue(track: Track) = withController { c ->
        val item = PlaybackService.controllerItem(track)
        if (c.mediaItemCount == 0) {
            c.setMediaItem(item); c.prepare(); c.play()
        } else c.addMediaItem(item)
    }

    fun togglePlay() = withController { c ->
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekTo(c.currentMediaItemIndex, 0)
            c.play()
        }
    }

    fun pause() {
        controller?.pause()
    }

    /** 0.25x to 4x. Saved, so it carries on to the next song and the next time you open the app. */
    fun setSpeed(speed: Float) {
        settings.setSpeed(speed)
        applySpeed()
    }

    fun setKeepPitch(keep: Boolean) {
        settings.setKeepPitch(keep)
        applySpeed()
    }

    private fun applySpeed() = withController {
        it.playbackParameters = speedParams(settings.speed.value, settings.keepPitch.value)
    }

    fun next() = withController { it.seekToNext() }
    fun previous() = withController { it.seekToPrevious() }
    fun seekTo(ms: Long) = withController { it.seekTo(ms) }
    fun skipTo(index: Int) = withController { it.seekTo(index, 0); it.play() }
    fun removeAt(index: Int) = withController { it.removeMediaItem(index) }
    fun toggleShuffle() = withController { it.shuffleModeEnabled = !it.shuffleModeEnabled }
    fun cycleRepeat() = withController {
        it.repeatMode = when (it.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    /** After a manual re-match, restart the current item so the new audio is used. */
    fun reloadCurrent() = withController { c ->
        val idx = c.currentMediaItemIndex
        val current = c.currentMediaItem ?: return@withController
        val item = MediaItem.Builder().setMediaId(current.mediaId).setMediaMetadata(current.mediaMetadata).build()
        c.removeMediaItem(idx)
        c.addMediaItem(idx, item)
        c.seekTo(idx, 0)
        c.prepare()
        c.play()
    }
}
