package app.mixtape.player

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import app.mixtape.AppContainer
import app.mixtape.core.model.SearchFilter
import app.mixtape.core.model.Track
import app.mixtape.data.ChartPeriod
import kotlinx.coroutines.flow.first

/**
 * What Android Auto (and other car / watch / assistant screens) can browse: recently played,
 * liked songs, your playlists (plus your top songs this month) and your downloads, and voice search
 * ("Hey Google, play ... on Mixtape").
 *
 * Songs shown in the car carry an id that remembers which list they're in, so picking one plays
 * the whole list from that song, like tapping a song in the app.
 */
class CarLibrary(private val container: AppContainer) {
    companion object {
        const val ROOT = "root"
        const val RECENT = "recent"
        const val LIKED = "liked"
        const val PLAYLISTS = "playlists"
        const val DOWNLOADS = "downloads"
        const val TOP = "top"
        private const val PLAYLIST = "pl:"
        private const val SEARCH = "search:"
        private const val SEP = "\u001F"

        /** A song inside a list in the car: "car␟<list>␟<track key>". */
        fun carId(parent: String, key: String) = "car$SEP$parent$SEP$key"

        fun isCarId(id: String) = id.startsWith("car$SEP")

        /** (list id, track key) from a car song id. */
        fun parse(id: String): Pair<String, String>? {
            if (!isCarId(id)) return null
            val rest = id.removePrefix("car$SEP")
            val i = rest.indexOf(SEP)
            if (i < 0) return null
            return rest.substring(0, i) to rest.substring(i + 1)
        }
    }

    /** The last voice / typed search from the car, so picking a result plays from that list. */
    @Volatile private var lastSearch: Pair<String, List<Track>> = "" to emptyList()

    fun root(): MediaItem = folder(ROOT, "Mixtape", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    suspend fun children(parentId: String): List<MediaItem> = when (parentId) {
        // Android Auto shows the first few of these as tabs.
        ROOT -> listOf(
            folder(RECENT, "Recently played", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            folder(LIKED, "Liked songs", MediaMetadata.MEDIA_TYPE_PLAYLIST),
            folder(PLAYLISTS, "Playlists", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
            folder(DOWNLOADS, "Downloads", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
        )
        PLAYLISTS -> listOf(folder(TOP, "Your top songs this month", MediaMetadata.MEDIA_TYPE_PLAYLIST)) +
            container.library.playlists().first().map { p ->
                folder(PLAYLIST + p.playlist.id, p.playlist.name, MediaMetadata.MEDIA_TYPE_PLAYLIST, p.playlist.artworkUrl, "${p.trackCount} songs")
            }
        else -> tracksIn(parentId).map { trackItem(parentId, it) }
    }

    /** The songs in a list (car list id). */
    suspend fun tracksIn(parentId: String): List<Track> = when {
        parentId == RECENT -> container.library.recent().first().distinctBy { it.key }.take(100)
        parentId == LIKED -> container.library.likedTracks().first()
        parentId == DOWNLOADS -> container.db.tracks().downloadedTracks().map { it.toTrack() }
            .sortedBy { it.title.lowercase() }
        parentId == TOP -> runCatching { container.charts.music(ChartPeriod.MONTH, 0).songs.map { it.track } }.getOrDefault(emptyList())
        parentId.startsWith(PLAYLIST) -> parentId.removePrefix(PLAYLIST).toLongOrNull()
            ?.let { container.library.playlistTracksOnce(it) }.orEmpty()
        parentId.startsWith(SEARCH) -> lastSearch.takeIf { SEARCH + it.first == parentId }?.second.orEmpty()
        else -> emptyList()
    }

    suspend fun item(id: String): MediaItem? {
        if (id == ROOT) return root()
        parse(id)?.let { (parent, key) ->
            val t = container.library.getTrack(key) ?: tracksIn(parent).firstOrNull { it.key == key } ?: return null
            return trackItem(parent, t)
        }
        return children(ROOT).firstOrNull { it.mediaId == id }
    }

    /** Voice / car search: your own songs first, then songs from YouTube Music. */
    suspend fun search(query: String): List<Track> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val mine = runCatching { container.library.searchLibrary(q, downloadsOnly = false).map { it.first } }.getOrDefault(emptyList())
        val online = runCatching { container.sources.search(q, SearchFilter.YT_MUSIC_SONGS) }.getOrDefault(emptyList())
        val all = (mine.take(10) + online).distinctBy { it.key }.take(40)
        runCatching { container.library.saveTracks(all) }
        lastSearch = q to all
        return all
    }

    fun searchResults(query: String): List<MediaItem> {
        val (q, list) = lastSearch
        if (q != query.trim()) return emptyList()
        return list.map { trackItem(SEARCH + q, it) }
    }

    /** A picked car song: the whole list it's in, and where it sits in that list. */
    suspend fun expand(id: String): Pair<List<Track>, Int>? {
        val (parent, key) = parse(id) ?: return null
        val list = tracksIn(parent)
        val index = list.indexOfFirst { it.key == key }
        if (index >= 0) return list to index
        val single = container.library.getTrack(key) ?: return null
        return listOf(single) to 0
    }

    private fun folder(id: String, title: String, type: Int, artwork: String? = null, subtitle: String? = null): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkUri(artwork?.let { android.net.Uri.parse(it) })
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(type)
                    .setExtras(Bundle())
                    .build()
            )
            .build()

    private fun trackItem(parent: String, t: Track): MediaItem {
        val base = PlaybackService.controllerItem(t, parent.removePrefix(PLAYLIST).toLongOrNull()?.takeIf { parent.startsWith(PLAYLIST) })
        return base.buildUpon()
            .setMediaId(carId(parent, t.key))
            .setMediaMetadata(base.mediaMetadata.buildUpon().setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build())
            .build()
    }
}
