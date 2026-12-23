package app.mixtape.data

import app.mixtape.core.model.Track
import app.mixtape.core.model.display
import app.mixtape.data.db.SongMetaDao
import app.mixtape.data.db.SongMetaEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs

/**
 * Works out, in the background, who each song you've played is really by.
 *
 * YouTube uploads often come from fan or re-upload channels ("Anthony Lee 69"), so the channel
 * name isn't the artist. Each song is looked up in Deezer's catalogue (free, no account); a match
 * gives the real artist, the clean title and an id shared by every copy of that song, so the same
 * song from two channels counts once in your charts. If Deezer doesn't know it, the artist and
 * title are read from the upload's title ("Artist - Song (Official Video)").
 */
class SongIdentifier(private val http: OkHttpClient, private val meta: SongMetaDao) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = Mutex()

    /** Check any played songs that haven't been identified yet. Safe to call often. */
    fun runSoon() {
        if (running.isLocked) return
        scope.launch {
            running.withLock {
                val retryBefore = System.currentTimeMillis() - 14L * 24 * 3600 * 1000
                repeat(20) { // up to 20 batches per run
                    val batch = runCatching { meta.needsCheck(retryBefore, 50) }.getOrDefault(emptyList())
                    if (batch.isEmpty()) return@withLock
                    for (t in batch) {
                        val track = t.toTrack()
                        val found = runCatching { lookUp(track) }.getOrNull()
                        meta.put(found ?: fromTitle(track))
                        delay(150) // stay well inside Deezer's limits
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------ matching

    private fun lookUp(track: Track): SongMetaEntity? {
        val shown = track.display()
        val title = baseTitle(shown.title)
        if (title.isEmpty()) return null
        val artistGuess = cleanArtist(shown.artist)
        // Everything we know about the upload, to check a candidate's artist against.
        val evidence = norm("${track.title} ${track.artist} ${shown.artist}")
        val queries = listOfNotNull(
            "$artistGuess ${shown.title}".trim().takeIf { artistGuess.isNotEmpty() },
            shown.title,
        ).distinct()
        for (q in queries) {
            val results = search(q)
            for (c in results) {
                if (!sameTitle(title, baseTitle(c.title))) continue
                val artistWords = norm(c.artist).split(' ').filter { it.length > 1 }
                val artistOk = artistWords.isNotEmpty() && artistWords.all { evidence.contains(it) }
                val durationOk = track.durationSec > 0 && c.durationSec > 0 &&
                    abs(track.durationSec - c.durationSec) <= maxOf(4L, c.durationSec / 25)
                if (artistOk || durationOk) {
                    return SongMetaEntity(
                        trackKey = track.key,
                        canonicalId = "dz:${c.id}",
                        artist = c.artist,
                        title = c.title,
                        artistImage = c.artistImage,
                        matched = true,
                        checkedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
        return null
    }

    /** Not in Deezer: use what the upload's title says, so copies with the same name still merge. */
    private fun fromTitle(track: Track): SongMetaEntity {
        val shown = track.display()
        val artist = cleanArtist(shown.artist).ifEmpty { shown.artist }
        val title = shown.title
        return SongMetaEntity(
            trackKey = track.key,
            canonicalId = "n:${norm(artist)}|${norm(baseTitle(title))}",
            artist = artist,
            title = title,
            artistImage = null,
            matched = false,
            checkedAt = System.currentTimeMillis(),
        )
    }

    private data class Candidate(val id: Long, val title: String, val artist: String, val durationSec: Long, val artistImage: String?)

    private fun search(q: String): List<Candidate> {
        val url = "https://api.deezer.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", q).addQueryParameter("limit", "8").build()
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            val data = JSONObject(r.body?.string().orEmpty()).optJSONArray("data") ?: return emptyList()
            return (0 until data.length()).mapNotNull { i ->
                val o = data.optJSONObject(i) ?: return@mapNotNull null
                val a = o.optJSONObject("artist") ?: return@mapNotNull null
                Candidate(
                    id = o.optLong("id"),
                    title = o.optString("title"),
                    artist = a.optString("name"),
                    durationSec = o.optLong("duration"),
                    artistImage = a.optString("picture_medium").takeIf { it.startsWith("http") },
                ).takeIf { it.id > 0 && it.artist.isNotEmpty() }
            }
        }
    }

    // ------------------------------------------------------------------------ text helpers

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace("&", " and ")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    /** Title without brackets, "feat. ..." or " - extra" parts. */
    private fun baseTitle(t: String): String = norm(
        t.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), "")
            .replace(Regex("(?i)\\s+(feat|ft|featuring)\\.?\\s.*$"), "")
            .replace(Regex("\\s+[-–—|]\\s+.*$"), "")
    )

    private fun sameTitle(a: String, b: String): Boolean =
        a == b || (a.length >= 4 && b.length >= 4 && (a.startsWith(b) || b.startsWith(a)))

    /** "Drake - Topic", "DrakeVEVO", "Drake Official" -> "Drake". */
    private fun cleanArtist(a: String): String = a
        .replace(Regex("(?i)\\s*-\\s*topic$"), "")
        .replace(Regex("(?i)vevo$"), "")
        .replace(Regex("(?i)\\s+(official|music|tv|channel)$"), "")
        .trim()
}
