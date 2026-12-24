package app.mixtape.data.db

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import app.mixtape.core.model.SourceType
import app.mixtape.core.model.Track
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "tracks")
data class TrackEntity(
    @PrimaryKey val trackKey: String,
    val source: String,
    val sourceId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationSec: Long,
    val artworkUrl: String?,
    val isrc: String?,
    val liked: Boolean = false,
    val likedAt: Long = 0,
    /** Your own name for the song (e.g. in English letters); the original stays in [title]. */
    val customTitle: String? = null,
    val customArtist: String? = null,
) {
    fun toTrack() = Track(
        source = SourceType.fromPrefix(source),
        sourceId = sourceId,
        title = customTitle ?: title,
        artist = customArtist ?: artist,
        album = album,
        durationSec = durationSec,
        artworkUrl = artworkUrl,
        isrc = isrc,
        originalTitle = if (customTitle != null) title else null,
        originalArtist = if (customArtist != null) artist else null,
    )

    companion object {
        fun from(t: Track) = TrackEntity(
            trackKey = t.key,
            source = t.source.prefix,
            sourceId = t.sourceId,
            title = t.title,
            artist = t.artist,
            album = t.album,
            durationSec = t.durationSec,
            artworkUrl = t.artworkUrl,
            isrc = t.isrc,
        )
    }
}

object PlaylistOrigin {
    const val LOCAL = "local"
    const val SPOTIFY = "spotify"
    const val CSV = "csv"

    /** Saved from a YouTube / SoundCloud / Spotify link or search result; externalId is the URL. */
    const val LINK = "link"
}

@Entity(tableName = "playlists", indices = [Index("externalId")])
data class PlaylistEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val origin: String,
    val externalId: String? = null,
    val artworkUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** Stable id shared with the cloud copy of this playlist (null until first sync). */
    val syncId: String? = null,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "playlist_tracks",
    primaryKeys = ["playlistId", "position"],
    indices = [Index("trackKey")],
)
data class PlaylistTrackEntity(
    val playlistId: Long,
    val position: Int,
    val trackKey: String,
)

data class PlaylistWithCount(
    @Embedded val playlist: PlaylistEntity,
    val trackCount: Int,
    val downloadedCount: Int,
    /** When the newest download in this playlist finished (null if none). */
    val lastDownloadAt: Long?,
)

/** Which playlists a track appears in (for library-wide search results). */
data class TrackPlaylistName(val trackKey: String, val name: String)

object DownloadState {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"
}

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val trackKey: String,
    val state: String,
    val progress: Float = 0f,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filePath: String? = null,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

data class DownloadWithTrack(
    @Embedded val download: DownloadEntity,
    @Relation(parentColumn = "trackKey", entityColumn = "trackKey")
    val track: TrackEntity?,
)

/** Spotify track key -> YouTube video id. `manual` = user picked it, never overwrite. */
@Entity(tableName = "matches")
data class MatchEntity(
    @PrimaryKey val spotifyKey: String,
    val youtubeId: String,
    val score: Double,
    val manual: Boolean,
)

@Entity(tableName = "history", indices = [Index("trackKey"), Index("playedAt"), Index(value = ["syncId"], unique = true)])
data class HistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val trackKey: String,
    val playedAt: Long = System.currentTimeMillis(),
    /** The playlist the song was played from (null = search, home, radio...). For "top playlists". */
    val playlistId: Long? = null,
    /** Id shared with your other phones (account sync); null until it's uploaded. */
    val syncId: String? = null,
)

/**
 * Who a song is really by, worked out in the background (Deezer's catalogue, else the title).
 * Uploads of the same song from different channels share a [canonicalId], so charts count them
 * as one song, under the real artist rather than the channel that uploaded it.
 */
@Entity(tableName = "song_meta", indices = [Index("canonicalId")])
data class SongMetaEntity(
    @PrimaryKey val trackKey: String,
    val canonicalId: String,
    val artist: String,
    val title: String,
    val artistImage: String?,
    /** Found in Deezer's catalogue (true), or only worked out from the title (false). */
    val matched: Boolean,
    val checkedAt: Long,
)

@Dao
interface SongMetaDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(m: SongMetaEntity)

    /** Played songs not identified yet, or not found last time and worth another try. */
    @Query(
        "SELECT t.* FROM tracks t WHERE t.trackKey IN (SELECT DISTINCT trackKey FROM history) " +
            "AND t.source != 'ytv' AND t.trackKey NOT IN " +
            "(SELECT trackKey FROM song_meta WHERE matched = 1 OR checkedAt > :retryBefore) LIMIT :limit"
    )
    suspend fun needsCheck(retryBefore: Long, limit: Int): List<TrackEntity>

    @Query("SELECT COUNT(*) FROM song_meta")
    fun countFlow(): Flow<Int>
}

/** One time you opened a video (every watch counts), for your video charts. */
@Entity(tableName = "video_plays", indices = [Index("watchedAt"), Index("videoId"), Index(value = ["syncId"], unique = true)])
data class VideoPlayEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val videoId: String,
    val title: String,
    val channel: String,
    val channelUrl: String?,
    val thumbnailUrl: String?,
    val durationSec: Long,
    val watchedAt: Long = System.currentTimeMillis(),
    /** Id shared with your other phones (account sync); null until it's uploaded. */
    val syncId: String? = null,
)

@Dao
interface TrackDao {
    @Query("SELECT t.* FROM tracks t INNER JOIN downloads d ON d.trackKey = t.trackKey WHERE d.state = 'done'")
    suspend fun downloadedTracks(): List<TrackEntity>

    /** Songs that are in at least one of the same playlists as [key]. */
    @Query(
        "SELECT DISTINCT b.trackKey FROM playlist_tracks a INNER JOIN playlist_tracks b " +
            "ON a.playlistId = b.playlistId WHERE a.trackKey = :key AND b.trackKey != :key"
    )
    suspend fun sharingPlaylistWith(key: String): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(tracks: List<TrackEntity>)

    @Query(
        // A renamed song's original name is kept: if what's being saved is your own name for it,
        // leave the original alone.
        "UPDATE tracks SET " +
            "title = CASE WHEN customTitle IS NOT NULL AND customTitle = :title THEN title ELSE :title END, " +
            "artist = CASE WHEN customArtist IS NOT NULL AND customArtist = :artist THEN artist ELSE :artist END, " +
            "album = :album, durationSec = :durationSec, " +
            "artworkUrl = :artworkUrl, isrc = :isrc WHERE trackKey = :trackKey"
    )
    suspend fun updateMeta(
        trackKey: String, title: String, artist: String, album: String?,
        durationSec: Long, artworkUrl: String?, isrc: String?,
    )

    @Query("SELECT * FROM tracks WHERE trackKey = :key")
    suspend fun get(key: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE trackKey IN (:keys)")
    suspend fun getMany(keys: List<String>): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE liked = 1 ORDER BY likedAt DESC")
    fun liked(): Flow<List<TrackEntity>>

    @Query("SELECT trackKey FROM tracks WHERE liked = 1")
    fun likedKeys(): Flow<List<String>>

    /** Rename a song (null = back to its original name). */
    @Query("UPDATE tracks SET customTitle = :title, customArtist = :artist WHERE trackKey = :trackKey")
    suspend fun setCustomName(trackKey: String, title: String?, artist: String?)

    /** Songs in your library that haven't been renamed (for adding English-letter names). */
    @Query(
        "SELECT * FROM tracks WHERE customTitle IS NULL AND (liked = 1 OR trackKey IN (SELECT trackKey FROM playlist_tracks) " +
            "OR trackKey IN (SELECT trackKey FROM downloads WHERE state = 'done'))"
    )
    suspend fun unrenamedLibraryTracks(): List<TrackEntity>

    /** Searches songs you have: downloaded, liked, or in any playlist. */
    @Query(
        "SELECT * FROM tracks WHERE (title LIKE :q OR artist LIKE :q OR album LIKE :q " +
            "OR customTitle LIKE :q OR customArtist LIKE :q) AND (" +
            "liked = 1 OR trackKey IN (SELECT trackKey FROM playlist_tracks) " +
            "OR trackKey IN (SELECT trackKey FROM downloads WHERE state = 'done')) " +
            "ORDER BY title COLLATE NOCASE LIMIT 300"
    )
    suspend fun searchLibrary(q: String): List<TrackEntity>

    @Query(
        "SELECT t.* FROM tracks t INNER JOIN downloads d ON d.trackKey = t.trackKey " +
            "WHERE d.state = 'done' AND (t.title LIKE :q OR t.artist LIKE :q OR t.album LIKE :q " +
            "OR t.customTitle LIKE :q OR t.customArtist LIKE :q) " +
            "ORDER BY t.title COLLATE NOCASE LIMIT 300"
    )
    suspend fun searchDownloads(q: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE liked = 1 OR trackKey IN (SELECT trackKey FROM playlist_tracks) OR trackKey IN (SELECT trackKey FROM downloads WHERE state = 'done')")
    suspend fun libraryTracks(): List<TrackEntity>

    @Query("UPDATE tracks SET liked = :liked, likedAt = :at WHERE trackKey = :key")
    suspend fun setLiked(key: String, liked: Boolean, at: Long)
}

@Dao
abstract class PlaylistDao {
    @Insert
    abstract suspend fun insert(p: PlaylistEntity): Long

    @Query("UPDATE playlists SET name = :name, artworkUrl = :artworkUrl WHERE id = :id")
    abstract suspend fun updateInfo(id: Long, name: String, artworkUrl: String?)

    @Query("DELETE FROM playlists WHERE id = :id")
    abstract suspend fun delete(id: Long)

    @Query("SELECT * FROM playlists WHERE id = :id")
    abstract fun observe(id: Long): Flow<PlaylistEntity?>

    @Query("SELECT * FROM playlists WHERE id = :id")
    abstract suspend fun get(id: Long): PlaylistEntity?

    @Query("SELECT * FROM playlists WHERE origin = :origin AND externalId = :externalId LIMIT 1")
    abstract suspend fun findExternal(origin: String, externalId: String): PlaylistEntity?

    @Query(
        "SELECT p.*, (SELECT COUNT(*) FROM playlist_tracks pt WHERE pt.playlistId = p.id) AS trackCount, " +
            "(SELECT COUNT(*) FROM playlist_tracks pt INNER JOIN downloads d ON d.trackKey = pt.trackKey " +
            "WHERE pt.playlistId = p.id AND d.state = 'done') AS downloadedCount, " +
            "(SELECT MAX(d.createdAt) FROM playlist_tracks pt INNER JOIN downloads d ON d.trackKey = pt.trackKey " +
            "WHERE pt.playlistId = p.id AND d.state = 'done') AS lastDownloadAt " +
            "FROM playlists p ORDER BY p.createdAt DESC"
    )
    abstract fun all(): Flow<List<PlaylistWithCount>>

    @Query(
        "SELECT t.* FROM tracks t INNER JOIN playlist_tracks pt ON pt.trackKey = t.trackKey " +
            "WHERE pt.playlistId = :playlistId ORDER BY pt.position"
    )
    abstract fun tracks(playlistId: Long): Flow<List<TrackEntity>>

    @Query(
        "SELECT t.* FROM tracks t INNER JOIN playlist_tracks pt ON pt.trackKey = t.trackKey " +
            "WHERE pt.playlistId = :playlistId ORDER BY pt.position"
    )
    abstract suspend fun tracksOnce(playlistId: Long): List<TrackEntity>

    @Query("UPDATE playlists SET updatedAt = :at WHERE id = :id")
    abstract suspend fun touch(id: Long, at: Long)

    @Query("UPDATE playlists SET syncId = :syncId WHERE id = :id")
    abstract suspend fun setSyncId(id: Long, syncId: String)

    @Query("SELECT * FROM playlists")
    abstract suspend fun allOnce(): List<PlaylistEntity>

    @Query("SELECT DISTINCT trackKey FROM playlist_tracks")
    abstract fun keysInPlaylists(): Flow<List<String>>

    @Query("SELECT * FROM playlists WHERE syncId = :syncId LIMIT 1")
    abstract suspend fun bySyncId(syncId: String): PlaylistEntity?

    @Query(
        "SELECT pt.trackKey AS trackKey, p.name AS name FROM playlist_tracks pt " +
            "INNER JOIN playlists p ON p.id = pt.playlistId WHERE pt.trackKey IN (:keys)"
    )
    abstract suspend fun playlistNamesFor(keys: List<String>): List<TrackPlaylistName>

    @Query("SELECT COALESCE(MAX(position), -1) FROM playlist_tracks WHERE playlistId = :playlistId")
    abstract suspend fun maxPosition(playlistId: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertEntries(entries: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    abstract suspend fun clearEntries(playlistId: Long)

    @Query("SELECT * FROM playlist_tracks WHERE playlistId = :playlistId ORDER BY position")
    abstract suspend fun entries(playlistId: Long): List<PlaylistTrackEntity>

    @Transaction
    open suspend fun replaceEntries(playlistId: Long, keys: List<String>) {
        clearEntries(playlistId)
        insertEntries(keys.mapIndexed { i, k -> PlaylistTrackEntity(playlistId, i, k) })
    }

    @Transaction
    open suspend fun removeTrack(playlistId: Long, trackKey: String) {
        val remaining = entries(playlistId).filter { it.trackKey != trackKey }.map { it.trackKey }
        replaceEntries(playlistId, remaining)
    }
}

@Dao
interface DownloadDao {
    @Upsert
    suspend fun upsert(d: DownloadEntity)

    @Query("SELECT * FROM downloads WHERE state = 'done'")
    suspend fun doneOnce(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE trackKey = :key")
    suspend fun get(key: String): DownloadEntity?

    @Transaction
    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun allWithTracks(): Flow<List<DownloadWithTrack>>

    @Query("SELECT trackKey FROM downloads WHERE state = 'done'")
    fun doneKeys(): Flow<List<String>>

    @Query("SELECT trackKey FROM downloads WHERE state = 'done'")
    suspend fun doneKeysOnce(): List<String>

    @Query("UPDATE downloads SET state = :state, error = :error WHERE trackKey = :key")
    suspend fun setState(key: String, state: String, error: String? = null)

    @Query("UPDATE downloads SET progress = :progress, bytesDone = :done, bytesTotal = :total WHERE trackKey = :key")
    suspend fun setProgress(key: String, progress: Float, done: Long, total: Long)

    @Query("UPDATE downloads SET state = 'done', progress = 1, filePath = :path, bytesDone = :size, bytesTotal = :size, error = NULL WHERE trackKey = :key")
    suspend fun markDone(key: String, path: String, size: Long)

    @Query("DELETE FROM downloads WHERE trackKey = :key")
    suspend fun delete(key: String)
}

@Dao
interface MatchDao {
    @Query("SELECT * FROM matches WHERE spotifyKey = :key")
    suspend fun get(key: String): MatchEntity?

    @Upsert
    suspend fun upsert(m: MatchEntity)

    @Query("SELECT * FROM matches")
    suspend fun all(): List<MatchEntity>

    @Query("DELETE FROM matches WHERE manual = 0")
    suspend fun clearAutomatic()
}

/** When a song was last played and how many times, for sorting. */
data class PlayStat(val trackKey: String, val lastPlayed: Long, val plays: Int)

data class TrackPlays(
    @Embedded val track: TrackEntity,
    val plays: Int,
)

@Dao
interface HistoryDao {
    @Insert
    suspend fun insert(h: HistoryEntity)

    @Query(
        "SELECT t.* FROM tracks t INNER JOIN " +
            "(SELECT trackKey, MAX(playedAt) AS lastPlayed FROM history GROUP BY trackKey) h " +
            "ON h.trackKey = t.trackKey ORDER BY h.lastPlayed DESC LIMIT 100"
    )
    fun recent(): Flow<List<TrackEntity>>

    /** Songs with how often they were played between [from] and [to], most played first. */
    @Query(
        "SELECT t.*, h.plays AS plays FROM tracks t INNER JOIN " +
            "(SELECT trackKey, COUNT(*) AS plays FROM history WHERE playedAt >= :from AND playedAt < :to GROUP BY trackKey) h " +
            "ON h.trackKey = t.trackKey ORDER BY h.plays DESC LIMIT :limit"
    )
    suspend fun playCounts(from: Long, to: Long, limit: Int): List<TrackPlays>

    @Query("SELECT DISTINCT trackKey FROM history")
    suspend fun allPlayedKeys(): List<String>

    @Query("SELECT trackKey, MAX(playedAt) AS lastPlayed, COUNT(*) AS plays FROM history GROUP BY trackKey")
    fun playStats(): Flow<List<PlayStat>>

    @Query("DELETE FROM history")
    suspend fun clear()

    // ------------------------------------------------------------------ charts (your top stuff)

    /**
     * Your top songs between [from] and [to]. Copies of the same song (other channels, other
     * sources) count as one; [ChartSong.metaArtist] / [ChartSong.metaTitle] are who it's really by.
     */
    @Query(
        "SELECT t.*, COUNT(*) AS plays, COALESCE(m.canonicalId, h.trackKey) AS songId, " +
            "m.artist AS metaArtist, m.title AS metaTitle FROM history h " +
            "INNER JOIN tracks t ON t.trackKey = h.trackKey LEFT JOIN song_meta m ON m.trackKey = h.trackKey " +
            "WHERE h.playedAt >= :from AND h.playedAt < :to AND t.source != 'ytv' " +
            "GROUP BY COALESCE(m.canonicalId, h.trackKey) ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topSongs(from: Long, to: Long, limit: Int): List<ChartSong>

    /** Artists you played most between [from] and [to], by who really made the song. */
    @Query(
        "SELECT COALESCE(t.customArtist, m.artist, t.artist) AS name, COUNT(*) AS plays, " +
            "COUNT(DISTINCT COALESCE(m.canonicalId, h.trackKey)) AS songs, " +
            "COALESCE(MAX(m.artistImage), MAX(t.artworkUrl)) AS artworkUrl, SUM(t.durationSec) AS seconds " +
            "FROM history h INNER JOIN tracks t ON t.trackKey = h.trackKey LEFT JOIN song_meta m ON m.trackKey = h.trackKey " +
            "WHERE h.playedAt >= :from AND h.playedAt < :to AND t.source != 'ytv' " +
            "AND COALESCE(t.customArtist, m.artist, t.artist) != '' " +
            "GROUP BY COALESCE(t.customArtist, m.artist, t.artist) COLLATE NOCASE ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topArtists(from: Long, to: Long, limit: Int): List<ArtistPlays>

    /** Playlists you played songs from most between [from] and [to]. */
    @Query(
        "SELECT p.*, COUNT(*) AS plays, COUNT(DISTINCT h.trackKey) AS songs, " +
            "COALESCE(SUM(t.durationSec), 0) AS seconds FROM history h " +
            "INNER JOIN playlists p ON p.id = h.playlistId LEFT JOIN tracks t ON t.trackKey = h.trackKey " +
            "WHERE h.playedAt >= :from AND h.playedAt < :to GROUP BY p.id ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topPlaylists(from: Long, to: Long, limit: Int): List<PlaylistPlays>

    /** Totals for a period: plays, different songs, different artists, seconds listened. */
    @Query(
        "SELECT COUNT(*) AS plays, COUNT(DISTINCT COALESCE(m.canonicalId, h.trackKey)) AS songs, " +
            "COUNT(DISTINCT LOWER(COALESCE(t.customArtist, m.artist, t.artist))) AS artists, " +
            "COALESCE(SUM(t.durationSec), 0) AS seconds FROM history h " +
            "INNER JOIN tracks t ON t.trackKey = h.trackKey LEFT JOIN song_meta m ON m.trackKey = h.trackKey " +
            "WHERE h.playedAt >= :from AND h.playedAt < :to AND t.source != 'ytv'"
    )
    suspend fun totals(from: Long, to: Long): ListenTotals

    /** Songs played since [since] (DJ mode leaves these out, so the mix feels fresh). */
    @Query("SELECT DISTINCT trackKey FROM history WHERE playedAt >= :since")
    suspend fun playedSince(since: Long): List<String>

    /** Every play time in a period (for the "when you listen" chart). */
    @Query("SELECT playedAt FROM history WHERE playedAt >= :from AND playedAt < :to")
    suspend fun playTimes(from: Long, to: Long): List<Long>

    /** When your first play was (to know how far back "all time" goes). */
    @Query("SELECT MIN(playedAt) FROM history")
    suspend fun firstPlay(): Long?

    /** Re-run the charts whenever something new is played. */
    @Query("SELECT COUNT(*) FROM history")
    fun countFlow(): Flow<Int>

    // ------------------------------------------------------------------ account sync

    /** This phone's own plays (not ones that came from your other phones) after row [after]. */
    @Query("SELECT * FROM history WHERE id > :after AND (syncId IS NULL OR syncId LIKE :mine || '%') ORDER BY id LIMIT :limit")
    suspend fun ownSince(after: Long, mine: String, limit: Int): List<HistoryEntity>

    @Query("UPDATE history SET syncId = :syncId WHERE id = :id")
    suspend fun setSyncId(id: Long, syncId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<HistoryEntity>)
}

data class ChartSong(
    @Embedded val track: TrackEntity,
    val plays: Int,
    val songId: String,
    val metaArtist: String?,
    val metaTitle: String?,
)

data class ArtistPlays(val name: String, val plays: Int, val songs: Int, val artworkUrl: String?, val seconds: Long)

data class PlaylistPlays(
    @Embedded val playlist: PlaylistEntity,
    val plays: Int,
    val songs: Int,
    val seconds: Long,
)

data class ListenTotals(val plays: Int, val songs: Int, val artists: Int, val seconds: Long)

data class VideoCount(
    val videoId: String,
    val title: String,
    val channel: String,
    val channelUrl: String?,
    val thumbnailUrl: String?,
    val durationSec: Long,
    val plays: Int,
)

data class ChannelCount(val channel: String, val channelUrl: String?, val thumbnailUrl: String?, val plays: Int, val videos: Int)

data class WatchTotals(val plays: Int, val videos: Int, val channels: Int, val seconds: Long)

@Dao
interface VideoPlayDao {
    @Insert
    suspend fun insert(v: VideoPlayEntity)

    /** Don't count a video twice if it's reopened within a few minutes (e.g. coming back from the corner). */
    @Query("SELECT MAX(watchedAt) FROM video_plays WHERE videoId = :videoId")
    suspend fun lastWatched(videoId: String): Long?

    @Query(
        "SELECT videoId, MAX(title) AS title, MAX(channel) AS channel, MAX(channelUrl) AS channelUrl, " +
            "MAX(thumbnailUrl) AS thumbnailUrl, MAX(durationSec) AS durationSec, COUNT(*) AS plays " +
            "FROM video_plays WHERE watchedAt >= :from AND watchedAt < :to " +
            "GROUP BY videoId ORDER BY plays DESC, MAX(watchedAt) DESC LIMIT :limit"
    )
    suspend fun topVideos(from: Long, to: Long, limit: Int): List<VideoCount>

    @Query(
        "SELECT channel, MAX(channelUrl) AS channelUrl, MAX(thumbnailUrl) AS thumbnailUrl, COUNT(*) AS plays, " +
            "COUNT(DISTINCT videoId) AS videos FROM video_plays " +
            "WHERE watchedAt >= :from AND watchedAt < :to AND channel != '' " +
            "GROUP BY channel COLLATE NOCASE ORDER BY plays DESC LIMIT :limit"
    )
    suspend fun topChannels(from: Long, to: Long, limit: Int): List<ChannelCount>

    @Query(
        "SELECT COUNT(*) AS plays, COUNT(DISTINCT videoId) AS videos, COUNT(DISTINCT channel) AS channels, " +
            "COALESCE(SUM(durationSec), 0) AS seconds FROM video_plays WHERE watchedAt >= :from AND watchedAt < :to"
    )
    suspend fun totals(from: Long, to: Long): WatchTotals

    @Query("SELECT watchedAt FROM video_plays WHERE watchedAt >= :from AND watchedAt < :to")
    suspend fun watchTimes(from: Long, to: Long): List<Long>

    @Query("SELECT COUNT(*) FROM video_plays")
    fun countFlow(): Flow<Int>

    @Query("SELECT MIN(watchedAt) FROM video_plays")
    suspend fun firstWatch(): Long?

    @Query("SELECT * FROM video_plays WHERE id > :after AND (syncId IS NULL OR syncId LIKE :mine || '%') ORDER BY id LIMIT :limit")
    suspend fun ownSince(after: Long, mine: String, limit: Int): List<VideoPlayEntity>

    @Query("UPDATE video_plays SET syncId = :syncId WHERE id = :id")
    suspend fun setSyncId(id: Long, syncId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<VideoPlayEntity>)

    @Query("DELETE FROM video_plays")
    suspend fun clear()
}

/** A YouTube channel you follow. [channelId] is the UC... id. Deleted rows stay as tombstones for sync. */
@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey val channelId: String,
    val name: String,
    val avatarUrl: String?,
    val subscribedAt: Long,
    val deleted: Boolean = false,
)

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions WHERE deleted = 0 ORDER BY name COLLATE NOCASE")
    fun active(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM subscriptions WHERE deleted = 0")
    suspend fun activeOnce(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions")
    suspend fun allOnce(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions WHERE channelId = :id")
    suspend fun get(id: String): SubscriptionEntity?

    @Query("SELECT channelId FROM subscriptions WHERE deleted = 0")
    fun activeIds(): Flow<List<String>>

    @Upsert
    suspend fun upsert(s: SubscriptionEntity)

    @Upsert
    suspend fun upsertAll(s: List<SubscriptionEntity>)
}

/**
 * Your own clean edit of a song: the parts to beep or mute. [ranges] is "start-end,start-end" in
 * milliseconds. [beep] false = silence instead of a beep. Deleted rows stay as tombstones for sync.
 */
@Entity(tableName = "censor_edits")
data class CensorEntity(
    @PrimaryKey val trackKey: String,
    val ranges: String,
    val beep: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
    val deleted: Boolean = false,
)

@Dao
interface CensorDao {
    @Query("SELECT * FROM censor_edits WHERE deleted = 0")
    fun active(): Flow<List<CensorEntity>>

    @Query("SELECT * FROM censor_edits")
    suspend fun allOnce(): List<CensorEntity>

    @Query("SELECT * FROM censor_edits WHERE trackKey = :key")
    suspend fun get(key: String): CensorEntity?

    @Upsert
    suspend fun upsert(e: CensorEntity)
}

@Database(
    entities = [
        TrackEntity::class, PlaylistEntity::class, PlaylistTrackEntity::class,
        DownloadEntity::class, MatchEntity::class, HistoryEntity::class,
        SubscriptionEntity::class, CensorEntity::class, VideoPlayEntity::class, SongMetaEntity::class,
    ],
    version = 8,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun tracks(): TrackDao
    abstract fun playlists(): PlaylistDao
    abstract fun downloads(): DownloadDao
    abstract fun matches(): MatchDao
    abstract fun history(): HistoryDao
    abstract fun subscriptions(): SubscriptionDao
    abstract fun censor(): CensorDao
    abstract fun videoPlays(): VideoPlayDao
    abstract fun songMeta(): SongMetaDao

    companion object {
        /** v2: playlists get a cloud sync id and an updated-at time. Keeps everyone's library. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN syncId TEXT")
                db.execSQL("ALTER TABLE playlists ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v3: YouTube channel subscriptions. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `subscriptions` (`channelId` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`avatarUrl` TEXT, `subscribedAt` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, PRIMARY KEY(`channelId`))"
                )
            }
        }

        /** v4: your own clean edits (beeped / muted parts of songs). */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `censor_edits` (`trackKey` TEXT NOT NULL, `ranges` TEXT NOT NULL, " +
                        "`beep` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, PRIMARY KEY(`trackKey`))"
                )
            }
        }

        /** v5: your own names for songs (e.g. Arabic titles in English letters). */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN customTitle TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN customArtist TEXT")
            }
        }

        /** v6: which playlist a song was played from, and a log of every video you watch (for your charts). */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history ADD COLUMN playlistId INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_playedAt` ON `history` (`playedAt`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `video_plays` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`videoId` TEXT NOT NULL, `title` TEXT NOT NULL, `channel` TEXT NOT NULL, `channelUrl` TEXT, " +
                        "`thumbnailUrl` TEXT, `durationSec` INTEGER NOT NULL, `watchedAt` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_video_plays_watchedAt` ON `video_plays` (`watchedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_video_plays_videoId` ON `video_plays` (`videoId`)")
            }
        }

        /** v7: plays and video watches carry an id so they sync to your other phones. */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history ADD COLUMN syncId TEXT")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_history_syncId` ON `history` (`syncId`)")
                db.execSQL("ALTER TABLE video_plays ADD COLUMN syncId TEXT")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_video_plays_syncId` ON `video_plays` (`syncId`)")
            }
        }

        /** v8: who each played song is really by, so charts use real artists and merge copies. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `song_meta` (`trackKey` TEXT NOT NULL, `canonicalId` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, `title` TEXT NOT NULL, `artistImage` TEXT, `matched` INTEGER NOT NULL, " +
                        "`checkedAt` INTEGER NOT NULL, PRIMARY KEY(`trackKey`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_meta_canonicalId` ON `song_meta` (`canonicalId`)")
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "mixtape.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .fallbackToDestructiveMigrationOnDowngrade()
                .build()
    }
}
