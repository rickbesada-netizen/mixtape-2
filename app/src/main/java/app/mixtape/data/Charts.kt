package app.mixtape.data

import app.mixtape.core.model.Track
import app.mixtape.data.db.AppDatabase
import app.mixtape.data.db.ArtistPlays
import app.mixtape.data.db.ChannelCount
import app.mixtape.data.db.ListenTotals
import app.mixtape.data.db.PlaylistPlays
import app.mixtape.data.db.VideoCount
import app.mixtape.data.db.WatchTotals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** The time spans your charts can cover. */
enum class ChartPeriod(val label: String) {
    DAY("Day"),
    WEEK("Week"),
    MONTH("Month"),
    QUARTER("Quarter"),
    YEAR("Year"),
    ALL("All time"),
}

/**
 * One span of time: [offset] 0 = the current one (today, this week...), 1 = the one before, etc.
 * [from] inclusive, [to] exclusive, both in epoch millis.
 */
data class ChartRange(
    val period: ChartPeriod,
    val offset: Int,
    val from: Long,
    val to: Long,
    val title: String,
    val subtitle: String,
)

/** A bar in the "when you listened" chart. */
data class ActivityBar(val label: String, val count: Int)

/** A song in your top songs, with how it moved since the period before. */
data class RankedTrack(val track: Track, val plays: Int, val rank: Int, val move: RankMove)

/** Up / down by how many places, new this time, or the same. */
sealed interface RankMove {
    data object New : RankMove
    data object Same : RankMove
    data class Up(val by: Int) : RankMove
    data class Down(val by: Int) : RankMove
}

data class MusicChart(
    val range: ChartRange,
    val totals: ListenTotals,
    /** Plays in the period before, for "+20% vs last week" (null for all time). */
    val previousPlays: Int?,
    val songs: List<RankedTrack>,
    val artists: List<ArtistPlays>,
    val playlists: List<PlaylistPlays>,
    val activity: List<ActivityBar>,
    /** There's older listening to look back at. */
    val canGoBack: Boolean,
)

data class VideoChart(
    val range: ChartRange,
    val totals: WatchTotals,
    val previousPlays: Int?,
    val videos: List<VideoCount>,
    val channels: List<ChannelCount>,
    val activity: List<ActivityBar>,
    val canGoBack: Boolean,
)

/** Your top songs, artists, playlists, videos and channels for any day, week, month, quarter or year. */
class ChartsRepository(private val db: AppDatabase) {
    private val history = db.history()
    private val videos = db.videoPlays()

    fun musicChanges() = history.countFlow()

    /** Changes as songs get identified in the background (real artists, merged copies). */
    fun identityChanges() = db.songMeta().countFlow()
    fun videoChanges() = videos.countFlow()

    suspend fun music(period: ChartPeriod, offset: Int, limit: Int = 50): MusicChart = withContext(Dispatchers.IO) {
        val first = history.firstPlay()
        val range = ChartRanges.of(period, offset, first)
        val prev = if (period == ChartPeriod.ALL) null else ChartRanges.of(period, offset + 1, first)
        coroutineScope {
            val totals = async { history.totals(range.from, range.to) }
            val songs = async { history.topSongs(range.from, range.to, limit) }
            val before = async { prev?.let { history.topSongs(it.from, it.to, 200) } }
            val prevTotals = async { prev?.let { history.totals(it.from, it.to).plays } }
            val artists = async { history.topArtists(range.from, range.to, 30) }
            val playlists = async { history.topPlaylists(range.from, range.to, 20) }
            val times = async { history.playTimes(range.from, range.to) }

            val prevRank = before.await()?.withIndex()?.associate { (i, tp) -> tp.songId to i + 1 }
            MusicChart(
                range = range,
                totals = totals.await(),
                previousPlays = prevTotals.await(),
                songs = songs.await()
                    .filter { it.track.source != app.mixtape.core.model.SourceType.YOUTUBE_VIDEO.prefix }
                    .mapIndexed { i, tp ->
                        val rank = i + 1
                        val was = prevRank?.get(tp.songId)
                        val move = when {
                            prevRank == null -> RankMove.Same
                            was == null -> RankMove.New
                            was > rank -> RankMove.Up(was - rank)
                            was < rank -> RankMove.Down(rank - was)
                            else -> RankMove.Same
                        }
                        // Show who it's really by (not the channel that uploaded it), unless you renamed it.
                        val base = tp.track.toTrack()
                        val shown = if (base.originalTitle == null && base.originalArtist == null && tp.metaArtist != null) {
                            base.copy(title = tp.metaTitle ?: base.title, artist = tp.metaArtist)
                        } else base
                        RankedTrack(shown, tp.plays, rank, move)
                    },
                artists = artists.await(),
                playlists = playlists.await(),
                activity = ChartRanges.activity(range, times.await()),
                canGoBack = ChartRanges.hasEarlier(range, first),
            )
        }
    }

    suspend fun videos(period: ChartPeriod, offset: Int, limit: Int = 50): VideoChart = withContext(Dispatchers.IO) {
        val first = videos.firstWatch()
        val range = ChartRanges.of(period, offset, first)
        val prev = if (period == ChartPeriod.ALL) null else ChartRanges.of(period, offset + 1, first)
        coroutineScope {
            val totals = async { videos.totals(range.from, range.to) }
            val top = async { videos.topVideos(range.from, range.to, limit) }
            val channels = async { videos.topChannels(range.from, range.to, 30) }
            val prevTotals = async { prev?.let { videos.totals(it.from, it.to).plays } }
            val times = async { videos.watchTimes(range.from, range.to) }
            VideoChart(
                range = range,
                totals = totals.await(),
                previousPlays = prevTotals.await(),
                videos = top.await(),
                channels = channels.await(),
                activity = ChartRanges.activity(range, times.await()),
                canGoBack = ChartRanges.hasEarlier(range, first),
            )
        }
    }
}

/** Works out the start and end of each period in your own time zone. */
object ChartRanges {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val locale: Locale get() = Locale.getDefault()
    private val firstDayOfWeek: DayOfWeek get() = WeekFields.of(locale).firstDayOfWeek

    fun of(period: ChartPeriod, offset: Int, firstPlay: Long? = null, now: ZonedDateTime = ZonedDateTime.now(zone)): ChartRange {
        val today = now.toLocalDate()
        val n = offset.toLong()
        fun ms(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val short = DateTimeFormatter.ofPattern("d MMM", locale)
        val long = DateTimeFormatter.ofPattern("d MMM yyyy", locale)
        return when (period) {
            ChartPeriod.DAY -> {
                val d = today.minusDays(n)
                val title = when (offset) { 0 -> "Today"; 1 -> "Yesterday"; else -> d.dayOfWeek.getDisplayName(TextStyle.FULL, locale) }
                ChartRange(period, offset, ms(d), ms(d.plusDays(1)), title, d.format(long))
            }
            ChartPeriod.WEEK -> {
                val start = today.with(TemporalAdjusters.previousOrSame(firstDayOfWeek)).minusWeeks(n)
                val end = start.plusDays(7)
                val title = when (offset) { 0 -> "This week"; 1 -> "Last week"; else -> "Week of ${start.format(short)}" }
                ChartRange(period, offset, ms(start), ms(end), title, "${start.format(short)} – ${end.minusDays(1).format(long)}")
            }
            ChartPeriod.MONTH -> {
                val start = today.withDayOfMonth(1).minusMonths(n)
                val title = when (offset) { 0 -> "This month"; 1 -> "Last month"; else -> start.month.getDisplayName(TextStyle.FULL, locale) }
                ChartRange(period, offset, ms(start), ms(start.plusMonths(1)), title, start.format(DateTimeFormatter.ofPattern("MMMM yyyy", locale)))
            }
            ChartPeriod.QUARTER -> {
                val q0 = today.withDayOfMonth(1).withMonth(((today.monthValue - 1) / 3) * 3 + 1)
                val start = q0.minusMonths(3 * n)
                val q = start.get(IsoFields.QUARTER_OF_YEAR)
                val title = when (offset) { 0 -> "This quarter"; 1 -> "Last quarter"; else -> "Q$q ${start.year}" }
                ChartRange(period, offset, ms(start), ms(start.plusMonths(3)), title, "Q$q ${start.year} · ${start.format(short)} – ${start.plusMonths(3).minusDays(1).format(long)}")
            }
            ChartPeriod.YEAR -> {
                val start = today.withDayOfYear(1).minusYears(n)
                val title = when (offset) { 0 -> "This year"; 1 -> "Last year"; else -> start.year.toString() }
                ChartRange(period, offset, ms(start), ms(start.plusYears(1)), title, start.year.toString())
            }
            ChartPeriod.ALL -> {
                val from = firstPlay ?: ms(today)
                val since = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
                ChartRange(period, 0, 0L, ms(today.plusDays(1)), "All time", "Since ${since.format(long)}")
            }
        }
    }

    /** Can you go further back than this? (Not before your first play.) */
    fun hasEarlier(range: ChartRange, firstPlay: Long?): Boolean =
        range.period != ChartPeriod.ALL && firstPlay != null && firstPlay < range.from

    /** Plays split into bars: hours of a day, days of a week or month, weeks of a quarter, months of a year. */
    fun activity(range: ChartRange, times: List<Long>): List<ActivityBar> {
        val start = Instant.ofEpochMilli(range.from).atZone(zone)
        val locale = locale
        return when (range.period) {
            ChartPeriod.DAY -> {
                val counts = IntArray(24)
                times.forEach { counts[Instant.ofEpochMilli(it).atZone(zone).hour]++ }
                (0 until 24).map { h -> ActivityBar(if (h % 6 == 0) hourLabel(h) else "", counts[h]) }
            }
            ChartPeriod.WEEK -> {
                val counts = IntArray(7)
                val d0 = start.toLocalDate()
                times.forEach {
                    val i = ChronoUnit.DAYS.between(d0, Instant.ofEpochMilli(it).atZone(zone).toLocalDate()).toInt()
                    if (i in 0..6) counts[i]++
                }
                (0 until 7).map { i -> ActivityBar(d0.plusDays(i.toLong()).dayOfWeek.getDisplayName(TextStyle.NARROW, locale), counts[i]) }
            }
            ChartPeriod.MONTH -> {
                val days = start.toLocalDate().lengthOfMonth()
                val counts = IntArray(days)
                times.forEach {
                    val d = Instant.ofEpochMilli(it).atZone(zone).dayOfMonth - 1
                    if (d in 0 until days) counts[d]++
                }
                (0 until days).map { i -> ActivityBar(if (i == 0 || (i + 1) % 7 == 0) "${i + 1}" else "", counts[i]) }
            }
            ChartPeriod.QUARTER -> {
                val d0 = start.toLocalDate()
                val weeks = 13
                val counts = IntArray(weeks)
                times.forEach {
                    val i = (ChronoUnit.DAYS.between(d0, Instant.ofEpochMilli(it).atZone(zone).toLocalDate()) / 7).toInt()
                    counts[i.coerceIn(0, weeks - 1)]++
                }
                (0 until weeks).map { i ->
                    val d = d0.plusWeeks(i.toLong())
                    ActivityBar(if (i % 4 == 0) d.month.getDisplayName(TextStyle.SHORT, locale) else "", counts[i])
                }
            }
            ChartPeriod.YEAR -> {
                val counts = IntArray(12)
                times.forEach { counts[Instant.ofEpochMilli(it).atZone(zone).monthValue - 1]++ }
                (0 until 12).map { m ->
                    ActivityBar(java.time.Month.of(m + 1).getDisplayName(TextStyle.NARROW, locale), counts[m])
                }
            }
            ChartPeriod.ALL -> {
                if (times.isEmpty()) return emptyList()
                val byYear = times.groupingBy { Instant.ofEpochMilli(it).atZone(zone).year }.eachCount()
                val years = (byYear.keys.min()..byYear.keys.max())
                years.map { y -> ActivityBar(y.toString().takeLast(2).let { "'$it" }, byYear[y] ?: 0) }
            }
        }
    }

    private fun hourLabel(h: Int): String = when {
        h == 0 -> "12am"
        h < 12 -> "${h}am"
        h == 12 -> "12pm"
        else -> "${h - 12}pm"
    }
}
