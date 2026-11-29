package app.mixtape.source

import android.content.Context
import app.mixtape.core.model.SourceType
import app.mixtape.core.model.Track
import app.mixtape.data.LibraryRepository
import app.mixtape.data.VideoLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps Mixtape and your YouTube account the same, both ways:
 *  - Watch later and Liked videos;
 *  - every playlist on your YouTube account (it appears in Mixtape, and stays in step);
 *  - any Mixtape playlist you choose to put on YouTube.
 * Add or remove a video on either side and the other side follows. It runs when the app opens,
 * every 15 minutes while it's open, a few seconds after you change a synced list here, and when
 * you tap "Sync now".
 */
@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class YouTubeSync(
    context: Context,
    private val account: YouTubeAccount,
    private val library: LibraryRepository,
) {
    private val prefs = context.getSharedPreferences("youtube_sync", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    private val _status = MutableStateFlow(prefs.getString("status", null))
    /** "Synced 2 minutes ago" style line for the You page. */
    val status: StateFlow<String?> = _status.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Local playlist id → YouTube list id ("WL", "LL" or a playlist id). */
    private val _links = MutableStateFlow(readLinks())
    val links: StateFlow<Map<Long, String>> = _links.asStateFlow()

    /** What each list looked like (as Mixtape saw it) when it was last synced. */
    private val lastLocal = HashMap<Long, Set<String>>()

    fun start() {
        scope.launch {
            account.signedIn.collect { on ->
                if (on) syncAll()
            }
        }
        scope.launch {
            while (true) {
                delay(15 * 60_000L)
                if (account.signedIn.value) syncAll()
            }
        }
        // Change a synced list here: send it to YouTube a few seconds later.
        scope.launch {
            _links.flatMapLatest { links ->
                if (links.isEmpty()) flowOf(emptyMap())
                else combine(links.keys.map { id -> library.playlistTracks(id).map { t -> id to videoIds(t) } }) { it.toMap() }
            }
                .distinctUntilChanged()
                .debounce(3_000)
                .collect { now ->
                    if (!account.signedIn.value) return@collect
                    val changed = now.filter { (id, ids) -> lastLocal[id] != null && lastLocal[id] != ids }.keys
                    if (changed.isNotEmpty()) lock.withLock { changed.forEach { runCatching { syncOne(it) } } }
                }
        }
    }

    fun syncNow() {
        scope.launch { syncAll() }
    }

    /** Puts one of your Mixtape playlists on YouTube (a new private playlist) and keeps them in step. */
    suspend fun linkToYouTube(localId: Long, name: String): Result<Unit> = runCatching {
        lock.withLock {
            val ids = videoIds(library.playlistTracksOnce(localId)).toList()
            val ytId = account.createPlaylist(name, ids) ?: error("YouTube didn't make the playlist")
            setLink(localId, ytId)
            saveBaseline(ytId, ids.toSet())
            lastLocal[localId] = ids.toSet()
        }
    }

    fun unlink(localId: Long) {
        val m = _links.value - localId
        writeLinks(m)
    }

    // ---------------------------------------------------------------- the sync itself

    private suspend fun syncAll() = lock.withLock {
        if (!account.signedIn.value) return@withLock
        _running.value = true
        var lists = 0
        val errors = mutableListOf<String>()
        try {
            // Watch later and Liked videos always pair up.
            ensureLink(VideoLibrary.WATCH_LATER, "WL")
            ensureLink(VideoLibrary.LIKED, "LL")
            // Every playlist on your YouTube account gets a Mixtape playlist (same name).
            runCatching { account.myPlaylists() }.onSuccess { remote ->
                for (p in remote) {
                    if (_links.value.values.contains(p.id)) continue
                    ensureLink(p.title, p.id)
                }
            }.onFailure { errors += it.message ?: "playlists" }
            for (localId in _links.value.keys.toList()) {
                runCatching { syncOne(localId) }.onSuccess { lists++ }.onFailure { errors += it.message ?: "" }
            }
            val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())
            val msg = if (errors.isEmpty()) "Synced $lists lists with YouTube at $time"
            else "Synced $lists lists at $time (${errors.size} had problems: ${errors.first()})"
            _status.value = msg
            prefs.edit().putString("status", msg).apply()
        } finally {
            _running.value = false
        }
    }

    /** Finds (or makes) the Mixtape playlist with this name and pairs it with the YouTube list. */
    private suspend fun ensureLink(name: String, ytId: String) {
        if (_links.value.values.contains(ytId)) return
        val existing = library.playlists().first().firstOrNull { it.playlist.name.equals(name, ignoreCase = true) && it.playlist.id !in _links.value.keys }
        val localId = existing?.playlist?.id ?: library.createPlaylist(name)
        setLink(localId, ytId)
    }

    /**
     * Two-way merge against what both sides looked like last time:
     * new on YouTube → added here; new here → added on YouTube; removed on one side → removed on
     * the other. The very first time nothing is removed, the two lists are just combined.
     */
    private suspend fun syncOne(localId: Long) {
        val ytId = _links.value[localId] ?: return
        // The Mixtape playlist was deleted: stop syncing it (and never empty the YouTube one).
        if (library.playlists().first().none { it.playlist.id == localId }) {
            unlink(localId)
            return
        }
        val remoteVideos = account.playlistVideos(ytId)
        val remote = remoteVideos.map { it.id }.toSet()
        val before = baseline(ytId)
        // An empty answer for a list that had videos is more likely a YouTube hiccup than you
        // emptying it, so leave everything alone this time.
        if (remote.isEmpty() && (before?.size ?: 0) > 2) error("YouTube didn't send this list")
        val localTracks = library.playlistTracksOnce(localId)
        val local = videoIds(localTracks)
        val base = baseline(ytId)

        val addHere = remoteVideos.filter { it.id !in local && (base == null || it.id !in base) }
        val removeHere = if (base == null) emptySet() else local.filter { it in base && it !in remote }.toSet()
        val addThere = local.filter { it !in remote && (base == null || it !in base) }
        val removeThere = if (base == null) emptySet() else remote.filter { it in base && it !in local }.toSet()

        if (addHere.isNotEmpty()) {
            val tracks = addHere.map { it.toTrack().copy(source = SourceType.YOUTUBE_VIDEO) }
            library.saveTracks(tracks)
            library.addAllToPlaylist(localId, tracks)
        }
        for (t in localTracks) if (t.isYouTube() && t.sourceId in removeHere) library.removeFromPlaylist(localId, t.key)
        for (v in addThere) runCatching { account.addToPlaylist(ytId, v) }
        for (v in removeThere) runCatching { account.removeFromPlaylist(ytId, v) }

        val final = (local + addHere.map { it.id }) - removeHere
        saveBaseline(ytId, final)
        lastLocal[localId] = final
    }

    // ---------------------------------------------------------------- helpers

    private fun Track.isYouTube() = source == SourceType.YOUTUBE || source == SourceType.YOUTUBE_VIDEO

    private fun videoIds(tracks: List<Track>): Set<String> = tracks.filter { it.isYouTube() }.map { it.sourceId }.toSet()

    private fun baseline(ytId: String): Set<String>? =
        prefs.getString("base:$ytId", null)?.split(",")?.filter { it.isNotBlank() }?.toSet()

    private fun saveBaseline(ytId: String, ids: Set<String>) {
        prefs.edit().putString("base:$ytId", ids.joinToString(",")).apply()
    }

    private fun setLink(localId: Long, ytId: String) = writeLinks(_links.value + (localId to ytId))

    private fun readLinks(): Map<Long, String> = prefs.getString("links", "").orEmpty().split(";").mapNotNull {
        val p = it.split("=")
        val id = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        val yt = p.getOrNull(1)?.takeIf { s -> s.isNotBlank() } ?: return@mapNotNull null
        id to yt
    }.toMap()

    private fun writeLinks(m: Map<Long, String>) {
        prefs.edit().putString("links", m.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
        _links.value = m
    }

    /** Forget everything (when you sign out). */
    fun reset() {
        prefs.edit().clear().apply()
        _links.value = emptyMap()
        _status.value = null
        lastLocal.clear()
    }
}
