package app.mixtape.data

import app.mixtape.core.model.Track
import app.mixtape.data.db.AppDatabase
import app.mixtape.data.db.HistoryEntity
import app.mixtape.data.db.PlaylistEntity
import app.mixtape.data.db.PlaylistOrigin
import app.mixtape.data.db.PlaylistTrackEntity
import app.mixtape.data.db.PlaylistWithCount
import app.mixtape.data.db.TrackEntity
import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class LibraryRepository(private val db: AppDatabase) {
    private val tracks = db.tracks()
    private val playlists = db.playlists()
    private val history = db.history()

    /** Inserts new tracks and refreshes metadata of known ones without touching likes. */
    suspend fun saveTracks(list: List<Track>) {
        if (list.isEmpty()) return
        db.withTransaction {
            tracks.insertIgnore(list.map(TrackEntity::from))
            list.forEach {
                tracks.updateMeta(it.key, it.title, it.artist, it.album, it.durationSec, it.artworkUrl, it.isrc)
            }
        }
    }

    suspend fun getTrack(key: String): Track? = tracks.get(key)?.toTrack()

    /** Give a song your own name (null / blank = back to the original). */
    suspend fun renameTrack(key: String, title: String?, artist: String?) {
        tracks.setCustomName(key, title?.trim()?.ifBlank { null }, artist?.trim()?.ifBlank { null })
    }

    /**
     * Adds English-letter names to every song in your library whose name is in another alphabet
     * (Arabic etc.). The original stays saved, and both can be searched. Returns how many changed.
     */
    suspend fun latinizeLibrary(): Int {
        var n = 0
        for (t in tracks.unrenamedLibraryTracks()) {
            val title = app.mixtape.core.text.Latinize.of(t.title)
            val artist = app.mixtape.core.text.Latinize.of(t.artist)
            if (title != null || artist != null) {
                tracks.setCustomName(t.trackKey, title ?: t.title, artist)
                n++
            }
        }
        return n
    }

    fun likedTracks(): Flow<List<Track>> = tracks.liked().map { l -> l.map { it.toTrack() } }
    fun likedKeys(): Flow<Set<String>> = tracks.likedKeys().map { it.toSet() }

    suspend fun setLiked(track: Track, liked: Boolean) {
        saveTracks(listOf(track))
        tracks.setLiked(track.key, liked, System.currentTimeMillis())
    }

    fun playlists(): Flow<List<PlaylistWithCount>> = playlists.all()
    fun keysInPlaylists(): Flow<Set<String>> = playlists.keysInPlaylists().map { it.toSet() }
    fun playlist(id: Long): Flow<PlaylistEntity?> = playlists.observe(id)
    suspend fun playlistTracksOnce(id: Long): List<Track> = playlists.tracksOnce(id).map { it.toTrack() }

    fun playlistTracks(id: Long): Flow<List<Track>> =
        playlists.tracks(id).map { l -> l.map { it.toTrack() } }

    suspend fun createPlaylist(name: String): Long =
        playlists.insert(PlaylistEntity(name = name, origin = PlaylistOrigin.LOCAL))

    /** Called before a delete so the cloud copy can be removed too. */
    var onPlaylistDeleted: (suspend (syncId: String) -> Unit)? = null

    suspend fun deletePlaylist(id: Long) {
        playlists.get(id)?.syncId?.let { onPlaylistDeleted?.invoke(it) }
        db.withTransaction {
            playlists.clearEntries(id)
            playlists.delete(id)
        }
    }

    suspend fun addToPlaylist(playlistId: Long, track: Track) {
        saveTracks(listOf(track))
        val next = playlists.maxPosition(playlistId) + 1
        playlists.insertEntries(listOf(PlaylistTrackEntity(playlistId, next, track.key)))
        playlists.touch(playlistId, System.currentTimeMillis())
    }

    /**
     * Appends every song to a playlist, skipping ones already in it (so merging two playlists
     * never doubles up). Returns how many were added.
     */
    suspend fun addAllToPlaylist(playlistId: Long, list: List<Track>): Int {
        if (list.isEmpty()) return 0
        saveTracks(list)
        val existing = playlists.entries(playlistId).map { it.trackKey }.toHashSet()
        val toAdd = list.map { it.key }.distinct().filter { it !in existing }
        if (toAdd.isEmpty()) return 0
        val start = playlists.maxPosition(playlistId) + 1
        playlists.insertEntries(toAdd.mapIndexed { i, k -> PlaylistTrackEntity(playlistId, start + i, k) })
        playlists.touch(playlistId, System.currentTimeMillis())
        return toAdd.size
    }

    suspend fun removeFromPlaylist(playlistId: Long, trackKey: String) {
        playlists.removeTrack(playlistId, trackKey)
        playlists.touch(playlistId, System.currentTimeMillis())
    }

    /** Songs you have (downloaded, liked or in a playlist) matching [query], with their playlists. */
    suspend fun searchLibrary(query: String, downloadsOnly: Boolean): List<Pair<Track, List<String>>> {
        val q = "%" + query.trim().replace("%", "").replace("_", "") + "%"
        val found = if (downloadsOnly) tracks.searchDownloads(q) else tracks.searchLibrary(q)
        if (found.isEmpty()) return emptyList()
        val names = found.map { it.trackKey }.chunked(500)
            .flatMap { playlists.playlistNamesFor(it) }
            .groupBy({ it.trackKey }, { it.name })
        return found.map { it.toTrack() to (names[it.trackKey]?.distinct() ?: emptyList()) }
    }

    /** Creates or refreshes an imported playlist (Spotify, CSV), keyed by its external id. */
    suspend fun upsertImportedPlaylist(
        origin: String,
        externalId: String,
        name: String,
        artworkUrl: String?,
        list: List<Track>,
    ): Long {
        saveTracks(list)
        val existing = playlists.findExternal(origin, externalId)
        val id = if (existing != null) {
            playlists.updateInfo(existing.id, name, artworkUrl)
            playlists.touch(existing.id, System.currentTimeMillis())
            existing.id
        } else {
            playlists.insert(
                PlaylistEntity(name = name, origin = origin, externalId = externalId, artworkUrl = artworkUrl)
            )
        }
        playlists.replaceEntries(id, list.map { it.key }.distinct())
        return id
    }

    /**
     * Downloaded songs most like [seed], for when there's no internet to ask for a radio: the same
     * artist first, then songs that share a playlist with it. Nothing unrelated is added.
     */
    suspend fun similarDownloaded(seed: Track, avoid: Set<String>, limit: Int = 25): List<Track> {
        val downloaded = tracks.downloadedTracks().map { it.toTrack() }.filter { it.key != seed.key && it.key !in avoid }
        if (downloaded.isEmpty()) return emptyList()
        fun artistWords(t: Track) = t.artist.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()
        val seedArtist = artistWords(seed)
        val sameArtist = downloaded.filter { t -> seedArtist.isNotEmpty() && artistWords(t).any { it in seedArtist } }
        val inSameLists = tracks.sharingPlaylistWith(seed.key).toHashSet()
        val sameList = downloaded.filter { it.key in inSameLists && it !in sameArtist }.shuffled()
        return (sameArtist.shuffled() + sameList).take(limit)
    }

    /**
     * Songs for DJ mode to build on: what you've played most lately and your liked songs, without
     * ones you've heard in the last day.
     */
    suspend fun djFavourites(): List<Track> {
        val now = System.currentTimeMillis()
        val justHeard = history.playedSince(now - 24L * 3600 * 1000).toHashSet()
        val top = history.topSongs(now - 90L * 24 * 3600 * 1000, now + 1, 80).map { it.track.toTrack() }
        val liked = runCatching { likedTracks().first() }.getOrDefault(emptyList())
        return (top + liked.shuffled().take(80))
            .filter { it.source != app.mixtape.core.model.SourceType.YOUTUBE_VIDEO && it.key !in justHeard }
            .distinctBy { it.key }
    }

    suspend fun recordPlay(key: String, playlistId: Long? = null) {
        if (tracks.get(key) == null) return
        // Only count the playlist if it still exists (it may have been deleted since).
        val fromPlaylist = playlistId?.takeIf { it > 0 && playlists.get(it) != null }
        history.insert(HistoryEntity(trackKey = key, playlistId = fromPlaylist))
    }

    fun recent(): Flow<List<Track>> = history.recent().map { l -> l.map { it.toTrack() } }
    suspend fun clearHistory() = history.clear()
}
