package app.mixtape.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowDropUp
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mixtape.core.model.display
import app.mixtape.data.ActivityBar
import app.mixtape.data.ChartPeriod
import app.mixtape.data.ChartRange
import app.mixtape.data.MusicChart
import app.mixtape.data.RankMove
import app.mixtape.data.VideoChart
import app.mixtape.source.SubscriptionRepository
import app.mixtape.ui.components.Artwork
import app.mixtape.ui.components.EmptyState
import app.mixtape.ui.components.LocalContainer
import app.mixtape.ui.components.LocalTrackActions
import app.mixtape.ui.components.SectionTitle
import coil.compose.AsyncImage

/**
 * Your charts: top songs, artists and playlists (and top videos and channels) for today, this week,
 * this month, this quarter, this year or all time, with arrows to look back at earlier ones.
 */
@Composable
fun ChartsScreen(
    onBack: () -> Unit,
    openPlaylist: (Long) -> Unit,
    openVideo: (String) -> Unit,
    openChannel: (String) -> Unit,
    startOnVideos: Boolean = false,
) {
    val container = LocalContainer.current
    var videos by rememberSaveable { mutableStateOf(startOnVideos) }
    var periodName by rememberSaveable { mutableStateOf(ChartPeriod.WEEK.name) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    val period = ChartPeriod.valueOf(periodName)

    // Bring in what you've played on your other phones (same account).
    LaunchedEffect(Unit) { container.cloud.syncSoon() }
    // Newly played songs get their real artist worked out (and duplicates merged).
    LaunchedEffect(Unit) { container.songIds.runSoon() }

    // Refresh the charts as new songs / videos are played.
    val musicChangesFlow = remember { container.charts.musicChanges() }
    val videoChangesFlow = remember { container.charts.videoChanges() }
    val musicChanges by musicChangesFlow.collectAsStateWithLifecycle(0)
    val videoChanges by videoChangesFlow.collectAsStateWithLifecycle(0)
    val identityFlow = remember { container.charts.identityChanges() }
    val identified by identityFlow.collectAsStateWithLifecycle(0)

    var music by remember { mutableStateOf<MusicChart?>(null) }
    var video by remember { mutableStateOf<VideoChart?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(videos, period, offset, if (videos) videoChanges else musicChanges, if (videos) 0 else identified / 25) {
        loading = true
        if (videos) video = runCatching { container.charts.videos(period, offset) }.getOrNull()
        else music = runCatching { container.charts.music(period, offset) }.getOrNull()
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            windowInsets = WindowInsets(0, 0, 0, 0),
            title = { Text("Your charts") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
        TabRow(selectedTabIndex = if (videos) 1 else 0) {
            Tab(selected = !videos, onClick = { videos = false }, text = { Text("Music") })
            Tab(selected = videos, onClick = { videos = true }, text = { Text("Videos") })
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ChartPeriod.entries.forEach { p ->
                FilterChip(
                    selected = p == period,
                    onClick = { periodName = p.name; offset = 0 },
                    label = { Text(p.label) },
                )
            }
        }
        val range = if (videos) video?.range else music?.range
        val canGoBack = if (videos) video?.canGoBack == true else music?.canGoBack == true
        if (period != ChartPeriod.ALL) {
            PeriodNavigator(range, canGoBack = canGoBack, canGoForward = offset > 0, onBack = { offset++ }, onForward = { offset-- })
        } else if (range != null) {
            Text(
                range.subtitle,
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))

        if (videos) {
            val v = video
            if (v != null) VideoChartList(v, period, openVideo, openChannel)
        } else {
            val m = music
            if (m != null) MusicChartList(m, period, openPlaylist)
        }
    }
}

@Composable
private fun PeriodNavigator(range: ChartRange?, canGoBack: Boolean, canGoForward: Boolean, onBack: () -> Unit, onForward: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = canGoBack, onClick = onBack) { Icon(Icons.Filled.ChevronLeft, "Earlier") }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(range?.title ?: "", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(range?.subtitle ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(enabled = canGoForward, onClick = onForward) { Icon(Icons.Filled.ChevronRight, "Later") }
    }
}

private fun previousName(period: ChartPeriod): String = when (period) {
    ChartPeriod.DAY -> "the day before"
    ChartPeriod.WEEK -> "the week before"
    ChartPeriod.MONTH -> "the month before"
    ChartPeriod.QUARTER -> "the quarter before"
    ChartPeriod.YEAR -> "the year before"
    ChartPeriod.ALL -> ""
}

/** "3h 20m" / "45m" / "2d 4h". */
private fun listenTime(seconds: Long): String {
    val m = seconds / 60
    val h = m / 60
    val d = h / 24
    return when {
        d >= 2 -> "${d}d ${h % 24}h"
        h >= 1 -> "${h}h ${m % 60}m"
        else -> "${m}m"
    }
}

// -------------------------------------------------------------------------------- music

@Composable
private fun MusicChartList(chart: MusicChart, period: ChartPeriod, openPlaylist: (Long) -> Unit) {
    val actions = LocalTrackActions.current
    var allSongs by remember(chart.range) { mutableStateOf(false) }
    var allArtists by remember(chart.range) { mutableStateOf(false) }

    if (chart.totals.plays == 0) {
        EmptyState(
            if (period == ChartPeriod.ALL) "Play some songs and your top songs, artists and playlists show up here."
            else "Nothing played in this ${period.label.lowercase()} yet."
        )
        return
    }
    val tracks = chart.songs.map { it.track }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            TotalsCard(
                stats = listOf(
                    "${chart.totals.plays}" to "plays",
                    listenTime(chart.totals.seconds) to "listened",
                    "${chart.totals.songs}" to "songs",
                    "${chart.totals.artists}" to "artists",
                ),
                current = chart.totals.plays,
                previous = chart.previousPlays,
                previousName = previousName(period),
            )
        }
        if (chart.activity.isNotEmpty()) item { ActivityChart(chart.activity, "When you listened") }

        item {
            Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Top songs", Modifier.weight(1f))
                FilledTonalButton(onClick = { actions.play(tracks, 0) }) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp)); Text(" Play")
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = { actions.play(tracks.shuffled(), 0) }) {
                    Icon(Icons.Filled.Shuffle, null, Modifier.size(18.dp))
                }
            }
        }
        val songs = if (allSongs) chart.songs else chart.songs.take(10)
        items(songs.size, key = { "s" + songs[it].track.key }) { i ->
            val r = songs[i]
            val shown = r.track.display()
            RankRow(
                rank = r.rank,
                move = r.move,
                image = { Artwork(r.track.artworkUrl, 48) },
                title = shown.title,
                subtitle = shown.artist,
                trailing = plays(r.plays),
                onClick = { actions.play(tracks, r.rank - 1) },
            )
        }
        if (chart.songs.size > 10) item { ShowMore(allSongs, chart.songs.size) { allSongs = !allSongs } }

        if (chart.artists.isNotEmpty()) {
            item { SectionTitle("Top artists") }
            val artists = if (allArtists) chart.artists else chart.artists.take(10)
            items(artists.size, key = { "a" + artists[it].name }) { i ->
                val a = artists[i]
                RankRow(
                    rank = i + 1,
                    move = null,
                    image = { Round(a.artworkUrl) },
                    title = a.name,
                    subtitle = "${a.songs} ${if (a.songs == 1) "song" else "songs"} · ${listenTime(a.seconds)}",
                    trailing = plays(a.plays),
                    onClick = {
                        // Play your most played songs by this artist in this period.
                        val theirs = tracks.filter { it.artist.equals(a.name, ignoreCase = true) }
                        if (theirs.isNotEmpty()) actions.play(theirs, 0)
                    },
                )
            }
            if (chart.artists.size > 10) item { ShowMore(allArtists, chart.artists.size) { allArtists = !allArtists } }
        }

        if (chart.playlists.isNotEmpty()) {
            item { SectionTitle("Top playlists") }
            items(chart.playlists.size, key = { "p" + chart.playlists[it].playlist.id }) { i ->
                val p = chart.playlists[i]
                RankRow(
                    rank = i + 1,
                    move = null,
                    image = { Artwork(p.playlist.artworkUrl, 48) },
                    title = p.playlist.name,
                    subtitle = "${p.songs} different ${if (p.songs == 1) "song" else "songs"} · ${listenTime(p.seconds)}",
                    trailing = plays(p.plays),
                    onClick = { openPlaylist(p.playlist.id) },
                )
            }
        } else {
            item {
                Text(
                    "Top playlists: songs you play from one of your playlists count towards it.",
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item { Spacer(Modifier.height(96.dp)) }
    }
}

// -------------------------------------------------------------------------------- videos

@Composable
private fun VideoChartList(chart: VideoChart, period: ChartPeriod, openVideo: (String) -> Unit, openChannel: (String) -> Unit) {
    var allVideos by remember(chart.range) { mutableStateOf(false) }
    if (chart.totals.plays == 0) {
        EmptyState(
            if (period == ChartPeriod.ALL) "Watch some videos and your top videos and channels show up here."
            else "No videos watched in this ${period.label.lowercase()} yet."
        )
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            TotalsCard(
                stats = listOf(
                    "${chart.totals.plays}" to "watches",
                    listenTime(chart.totals.seconds) to "of video",
                    "${chart.totals.videos}" to "videos",
                    "${chart.totals.channels}" to "channels",
                ),
                current = chart.totals.plays,
                previous = chart.previousPlays,
                previousName = previousName(period),
            )
        }
        if (chart.activity.isNotEmpty()) item { ActivityChart(chart.activity, "When you watched") }

        item { SectionTitle("Top videos") }
        val vids = if (allVideos) chart.videos else chart.videos.take(10)
        items(vids.size, key = { "v" + vids[it].videoId }) { i ->
            val v = vids[i]
            RankRow(
                rank = i + 1,
                move = null,
                image = {
                    AsyncImage(
                        model = v.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.width(85.dp).height(48.dp).clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    )
                },
                title = v.title,
                subtitle = v.channel,
                trailing = if (v.plays == 1) "1 watch" else "${v.plays} watches",
                onClick = { openVideo(v.videoId) },
            )
        }
        if (chart.videos.size > 10) item { ShowMore(allVideos, chart.videos.size) { allVideos = !allVideos } }

        if (chart.channels.isNotEmpty()) {
            item { SectionTitle("Top channels") }
            items(chart.channels.size, key = { "c" + chart.channels[it].channel }) { i ->
                val c = chart.channels[i]
                val channelId = c.channelUrl?.let { SubscriptionRepository.channelIdFrom(it) }
                RankRow(
                    rank = i + 1,
                    move = null,
                    image = { Round(c.thumbnailUrl) },
                    title = c.channel,
                    subtitle = "${c.videos} ${if (c.videos == 1) "video" else "videos"}",
                    trailing = if (c.plays == 1) "1 watch" else "${c.plays} watches",
                    onClick = { if (channelId != null) openChannel(channelId) },
                )
            }
        }
        item { Spacer(Modifier.height(96.dp)) }
    }
}

// -------------------------------------------------------------------------------- pieces

private fun plays(n: Int) = if (n == 1) "1 play" else "$n plays"

@Composable
private fun Round(url: String?) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (url != null) AsyncImage(url, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun ShowMore(expanded: Boolean, total: Int, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text(if (expanded) "Show top 10" else "Show all $total")
    }
}

@Composable
private fun RankRow(
    rank: Int,
    move: RankMove?,
    image: @Composable () -> Unit,
    title: String,
    subtitle: String,
    trailing: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.widthIn(min = 34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "$rank",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (rank <= 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            when (move) {
                is RankMove.Up -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.ArrowDropUp, "Up ${move.by}", Modifier.size(16.dp), tint = Color(0xFF2E9E5B))
                    Text("${move.by}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF2E9E5B))
                }
                is RankMove.Down -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.ArrowDropDown, "Down ${move.by}", Modifier.size(16.dp), tint = Color(0xFFD9534F))
                    Text("${move.by}", style = MaterialTheme.typography.labelSmall, color = Color(0xFFD9534F))
                }
                RankMove.New -> Text("NEW", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Bold)
                else -> Unit
            }
        }
        Spacer(Modifier.width(8.dp))
        image()
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(trailing, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TotalsCard(stats: List<Pair<String, String>>, current: Int, previous: Int?, previousName: String) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
            stats.forEach { (value, label) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
        }
        if (previous != null) {
            val text = when {
                previous == 0 -> "Nothing in $previousName"
                current == previous -> "Same as $previousName"
                else -> {
                    val pct = ((current - previous) * 100.0 / previous).toInt()
                    if (pct >= 0) "▲ $pct% vs $previousName" else "▼ ${-pct}% vs $previousName"
                }
            }
            Text(
                text,
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun ActivityChart(bars: List<ActivityBar>, title: String) {
    val max = (bars.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
    val busiest = bars.withIndex().maxByOrNull { it.value.count }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().height(80.dp), verticalAlignment = Alignment.Bottom) {
            bars.forEachIndexed { i, b ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().padding(horizontal = 1.dp),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    val frac = b.count.toFloat() / max
                    Box(
                        Modifier.fillMaxWidth()
                            .fillMaxHeight(if (b.count == 0) 0.02f else frac.coerceAtLeast(0.04f))
                            .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                            .background(
                                if (busiest != null && i == busiest.index && b.count > 0) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            ),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            bars.forEach { b ->
                Text(
                    b.label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                )
            }
        }
    }
}
