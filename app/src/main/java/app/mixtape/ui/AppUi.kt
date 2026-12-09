package app.mixtape.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.mixtape.AppContainer
import app.mixtape.core.model.Track
import app.mixtape.data.db.PlaylistOrigin
import app.mixtape.player.PlayerUiState
import app.mixtape.ui.components.Artwork
import app.mixtape.ui.components.LocalContainer
import app.mixtape.ui.components.LocalTrackActions
import app.mixtape.ui.components.PlaylistPickerDialog
import app.mixtape.ui.components.TrackActions
import app.mixtape.source.LinkResult
import app.mixtape.ui.screens.CleanProgressDialog
import app.mixtape.ui.screens.RenameDialog
import app.mixtape.ui.components.originalUrl
import app.mixtape.ui.components.originalAppName
import app.mixtape.ui.screens.BrowseScreen
import app.mixtape.ui.screens.VideosScreen
import app.mixtape.ui.screens.ShortsScreen
import androidx.compose.material.icons.filled.OndemandVideo
import app.mixtape.ui.screens.UpdateDialogs
import app.mixtape.ui.screens.BrowseCategoryScreen
import app.mixtape.ui.screens.CensorScreen
import app.mixtape.ui.screens.CleanStartDialog
import app.mixtape.ui.screens.CollectionScreen
import app.mixtape.ui.screens.DownloadsScreen
import app.mixtape.ui.screens.HomeScreen
import app.mixtape.ui.screens.ChannelScreen
import app.mixtape.ui.screens.SubscriptionsScreen
import app.mixtape.ui.screens.LibraryScreen
import app.mixtape.ui.screens.MatchScreen
import app.mixtape.ui.screens.NowPlayingScreen
import app.mixtape.ui.screens.PlaylistScreen
import app.mixtape.ui.screens.SearchScreen
import app.mixtape.ui.screens.SettingsScreen
import app.mixtape.ui.screens.SmartListScreen
import app.mixtape.ui.screens.SpotifyScreen
import app.mixtape.ui.screens.VideoScreen
import app.mixtape.core.model.SourceType
import kotlinx.coroutines.launch
import java.net.URLEncoder

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("home", "Home", Icons.Filled.Home),
    Tab("videos", "Videos", Icons.Filled.OndemandVideo),
    Tab("search", "Search", Icons.Filled.Search),
    Tab("library", "Library", Icons.Filled.LibraryMusic),
    Tab("downloads", "Downloads", Icons.Filled.Download),
    Tab("settings", "Settings", Icons.Filled.Settings),
)

@Composable
fun MixtapeAppUi(container: AppContainer) {
    val nav = rememberNavController()
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var pickerFor by remember { mutableStateOf<Track?>(null) }
    var bulkPicker by remember { mutableStateOf<Pair<List<Track>, Long?>?>(null) }
    var cleanAsk by remember { mutableStateOf<Pair<String, List<Track>>?>(null) }
    var renaming by remember { mutableStateOf<Track?>(null) }
    var cleanHidden by remember { mutableStateOf(false) }
    val cleanJob by container.clean.state.collectAsStateWithLifecycle()
    val playerState by container.player.state.collectAsStateWithLifecycle()
    val playlistsFlow = remember { container.library.playlists() }

    LaunchedEffect(Unit) {
        container.player.errors.collect { snackbar.showSnackbar(it) }
    }

    val actions = remember {
        object : TrackActions {
            override fun play(list: List<Track>, index: Int, playlistId: Long?) {
                // Tracks must exist in the library so history, likes and Spotify matching work.
                scope.launch { container.library.saveTracks(list) }
                container.player.playTracks(list, index, playlistId = playlistId)
            }
            override fun playNext(track: Track) {
                scope.launch { container.library.saveTracks(listOf(track)) }
                container.player.playNext(track)
                scope.launch { snackbar.showSnackbar("Playing next: ${track.title}") }
            }
            override fun addToQueue(track: Track) {
                scope.launch { container.library.saveTracks(listOf(track)) }
                container.player.addToQueue(track)
                scope.launch { snackbar.showSnackbar("Added to queue") }
            }
            override fun toggleLike(track: Track, liked: Boolean) {
                scope.launch { container.library.setLiked(track, liked) }
            }
            override fun download(tracks: List<Track>) {
                container.downloads.enqueue(tracks)
                scope.launch {
                    snackbar.showSnackbar(if (tracks.size == 1) "Downloading ${tracks[0].title}" else "Downloading ${tracks.size} tracks")
                }
            }
            override fun addToPlaylist(track: Track) {
                pickerFor = track
            }
            override fun addAllToPlaylist(tracks: List<Track>, excludePlaylistId: Long?) {
                if (tracks.isEmpty()) {
                    scope.launch { snackbar.showSnackbar("Nothing to add") }
                } else bulkPicker = tracks to excludePlaylistId
            }
            override fun openLink(text: String) {
                scope.launch {
                    val wait = launch { snackbar.showSnackbar("Opening link...") }
                    runCatching { container.links.resolve(text) }
                        .onSuccess { r ->
                            wait.cancel()
                            when (r) {
                                is LinkResult.Single -> {
                                    container.library.saveTracks(listOf(r.track))
                                    container.player.playTracks(listOf(r.track), 0)
                                    snackbar.showSnackbar("Playing ${r.track.title}")
                                }
                                is LinkResult.Collection -> openCollection(r.detail.info.url)
                            }
                        }
                        .onFailure {
                            wait.cancel()
                            snackbar.showSnackbar(it.message ?: "Couldn't open that link")
                        }
                }
            }
            override fun watchVideo(track: Track) {
                scope.launch { container.library.saveTracks(listOf(track)) }
                nav.navigate("video/" + URLEncoder.encode(track.sourceId, "UTF-8"))
            }
            override fun downloadVideo(track: Track) {
                val video = track.copy(source = SourceType.YOUTUBE_VIDEO)
                container.downloads.enqueue(listOf(video))
                scope.launch {
                    snackbar.showSnackbar("Downloading video (up to ${container.settings.videoQuality.value}p): ${track.title}")
                }
            }
            override fun openCollection(url: String) {
                nav.navigate("collection/" + URLEncoder.encode(url, "UTF-8"))
            }
            override fun startRadio(track: Track) {
                scope.launch { container.library.saveTracks(listOf(track)) }
                container.player.startRadio(track)
                scope.launch { snackbar.showSnackbar("Radio: songs like ${track.title}") }
            }
            override fun makeClean(name: String, tracks: List<Track>) {
                when {
                    tracks.isEmpty() -> scope.launch { snackbar.showSnackbar("Nothing to clean") }
                    container.clean.state.value?.finished == false ->
                        scope.launch { snackbar.showSnackbar("Already making a clean version, one at a time") }
                    else -> cleanAsk = name to tracks
                }
            }
            override fun rename(track: Track) {
                scope.launch {
                    container.library.saveTracks(listOf(track))
                    renaming = container.library.getTrack(track.key) ?: track
                }
            }
            override fun openOriginal(track: Track) {
                // Opens the YouTube / Spotify / SoundCloud / Deezer app if it's installed, otherwise the website.
                runCatching {
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(track.originalUrl()))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { scope.launch { snackbar.showSnackbar("Couldn't open ${track.originalAppName()}") } }
            }
            override fun editClean(track: Track) {
                scope.launch {
                    container.library.saveTracks(listOf(track))
                    nav.navigate("censor/" + URLEncoder.encode(track.key, "UTF-8"))
                }
            }
            override fun fixMatch(track: Track) {
                scope.launch {
                    container.library.saveTracks(listOf(track))
                    nav.navigate("match/" + URLEncoder.encode(track.key, "UTF-8"))
                }
            }
        }
    }

    // Links shared into the app (Share > Mixtape) open as soon as the UI is up.
    val pendingLink by container.pendingLink.collectAsStateWithLifecycle()
    LaunchedEffect(pendingLink) {
        val link = pendingLink ?: return@LaunchedEffect
        container.pendingLink.value = null
        actions.openLink(link)
    }

    CompositionLocalProvider(LocalContainer provides container, LocalTrackActions provides actions) {
        val backStack by nav.currentBackStackEntryAsState()
        val route = backStack?.destination?.route
        val showChrome = route != "nowplaying" && route?.startsWith("censor/") != true && route != "shorts"

        fun switchTab(r: String) {
            nav.navigate(r) {
                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }

        Box(Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                if (showChrome) {
                    // In Videos there's no app tab bar under the music player, so it keeps itself
                    // clear of the phone's back / home buttons.
                    Column(if (route == "videos") Modifier.navigationBarsPadding() else Modifier) {
                        if (playerState.nowPlaying != null) {
                            MiniPlayer(playerState, onOpen = { nav.navigate("nowplaying") })
                        }
                        // The Videos section draws its own YouTube-style bar.
                        if (route != "videos") NavigationBar {
                            tabs.forEach { tab ->
                                NavigationBarItem(
                                    selected = backStack?.destination?.route == tab.route,
                                    onClick = {
                                        nav.navigate(tab.route) {
                                            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = { Icon(tab.icon, tab.label) },
                                    label = { Text(tab.label) },
                                )
                            }
                        }
                    }
                }
            },
        ) { padding ->
            NavHost(
                navController = nav,
                startDestination = "home",
                modifier = Modifier.padding(padding).consumeWindowInsets(padding),
            ) {
                composable("home") {
                    HomeScreen(
                        openPlaylist = { nav.navigate("playlist/$it") },
                        openSubscriptions = { nav.navigate("subs") },
                        openBrowse = { nav.navigate("browse") },
                        openCharts = { nav.navigate("charts") },
                    )
                }
                composable("videos") {
                    VideosScreen(
                        openVideo = { nav.navigate("video/" + URLEncoder.encode(it, "UTF-8")) },
                        openChannel = { nav.navigate("channel/$it") },
                        openSubscriptions = { nav.navigate("subs") },
                        openShorts = { nav.navigate("shorts") },
                        openMusic = { switchTab("home") },
                        openDownloads = { switchTab("downloads") },
                        openSettings = { switchTab("settings") },
                        openCharts = { nav.navigate("charts/videos") },
                    )
                }
                composable("shorts") {
                    ShortsScreen(
                        onBack = { nav.popBackStack() },
                        openVideo = { nav.navigate("video/" + URLEncoder.encode(it, "UTF-8")) },
                        openChannel = { nav.navigate("channel/$it") },
                    )
                }
                composable("browse") {
                    BrowseScreen(
                        onBack = { nav.popBackStack() },
                        openCategory = { nav.navigate("browse/cat/$it") },
                        openSearch = { nav.navigate("browse/q/" + URLEncoder.encode(it, "UTF-8")) },
                    )
                }
                composable("browse/cat/{id}") { entry ->
                    BrowseCategoryScreen(entry.arguments?.getString("id"), null, onBack = { nav.popBackStack() })
                }
                composable("browse/q/{q}") { entry ->
                    BrowseCategoryScreen(
                        null,
                        java.net.URLDecoder.decode(entry.arguments?.getString("q") ?: "", "UTF-8"),
                        onBack = { nav.popBackStack() },
                    )
                }
                composable("subs") {
                    SubscriptionsScreen(onBack = { nav.popBackStack() }, openChannel = { nav.navigate("channel/$it") })
                }
                composable("channel/{id}") { entry ->
                    ChannelScreen(channelId = entry.arguments?.getString("id") ?: "", onBack = { nav.popBackStack() })
                }
                composable("search") { SearchScreen(openCollection = { actions.openCollection(it) }, openChannel = { nav.navigate("channel/$it") }) }
                composable("collection/{url}") { entry ->
                    CollectionScreen(
                        url = java.net.URLDecoder.decode(entry.arguments?.getString("url") ?: "", "UTF-8"),
                        onBack = { nav.popBackStack() },
                        openSavedPlaylist = { nav.navigate("playlist/$it") },
                    )
                }
                composable("library") {
                    LibraryScreen(
                        openPlaylist = { nav.navigate("playlist/$it") },
                        openLiked = { nav.navigate("smart/liked") },
                        openRecent = { nav.navigate("smart/recent") },
                        openSpotify = { nav.navigate("spotify") },
                        openCharts = { nav.navigate("charts") },
                    )
                }
                composable("charts") {
                    app.mixtape.ui.screens.ChartsScreen(
                        onBack = { nav.popBackStack() },
                        openPlaylist = { nav.navigate("playlist/$it") },
                        openVideo = { VideoSession.open(it) },
                        openChannel = { nav.navigate("channel/$it") },
                    )
                }
                composable("charts/videos") {
                    app.mixtape.ui.screens.ChartsScreen(
                        onBack = { nav.popBackStack() },
                        openPlaylist = { nav.navigate("playlist/$it") },
                        openVideo = { VideoSession.open(it) },
                        openChannel = { nav.navigate("channel/$it") },
                        startOnVideos = true,
                    )
                }
                composable("downloads") {
                    DownloadsScreen(
                        openVideo = { id -> nav.navigate("video/" + URLEncoder.encode(id, "UTF-8")) },
                        openPlaylist = { id -> nav.navigate("playlist/$id?downloaded=true") },
                    )
                }
                composable("settings") { SettingsScreen() }
                composable("spotify") {
                    SpotifyScreen(
                        openPlaylist = { nav.navigate("playlist/$it") },
                        onBack = { nav.popBackStack() },
                    )
                }
                composable(
                    "playlist/{id}?downloaded={downloaded}",
                    arguments = listOf(
                        navArgument("id") { type = NavType.LongType },
                        navArgument("downloaded") { type = NavType.BoolType; defaultValue = false },
                    ),
                ) { entry ->
                    PlaylistScreen(
                        playlistId = entry.arguments?.getLong("id") ?: 0L,
                        onBack = { nav.popBackStack() },
                        startDownloadedOnly = entry.arguments?.getBoolean("downloaded") ?: false,
                    )
                }
                composable("smart/{kind}") { entry ->
                    SmartListScreen(kind = entry.arguments?.getString("kind") ?: "liked", onBack = { nav.popBackStack() })
                }
                composable("match/{key}") { entry ->
                    MatchScreen(
                        spotifyKey = java.net.URLDecoder.decode(entry.arguments?.getString("key") ?: "", "UTF-8"),
                        onBack = { nav.popBackStack() },
                    )
                }
                composable("video/{id}") { entry ->
                    // Videos open in the floating player above the app; this page just hands over.
                    val id = java.net.URLDecoder.decode(entry.arguments?.getString("id") ?: "", "UTF-8")
                    LaunchedEffect(id) {
                        VideoSession.open(id)
                        nav.popBackStack()
                    }
                }
                composable("censor/{key}") { entry ->
                    CensorScreen(
                        trackKey = java.net.URLDecoder.decode(entry.arguments?.getString("key") ?: "", "UTF-8"),
                        onBack = { nav.popBackStack() },
                    )
                }
                composable("nowplaying") {
                    NowPlayingScreen(
                        onBack = { nav.popBackStack() },
                        onWatchVideo = { id -> nav.navigate("video/" + URLEncoder.encode(id, "UTF-8")) },
                        onFixMatch = { key ->
                            nav.navigate("match/" + URLEncoder.encode(key, "UTF-8"))
                        },
                    )
                }
            }
        }

        // The video player floats above every screen: full size, or shrunk into the corner.
        val sessionVideo = VideoSession.videoId
        if (sessionVideo != null) {
            androidx.compose.runtime.key(sessionVideo) {
                VideoScreen(
                    videoId = sessionVideo,
                    minimized = VideoSession.minimized,
                    miniBottomPadding = when {
                        route == "videos" && playerState.nowPlaying != null -> 136.dp
                        route == "videos" -> 64.dp
                        playerState.nowPlaying != null && showChrome -> 152.dp
                        showChrome -> 88.dp
                        else -> 16.dp
                    },
                    onBack = { VideoSession.minimize() },
                    onMinimize = { VideoSession.minimize() },
                    onExpand = { VideoSession.expand() },
                    onClose = { VideoSession.close() },
                    openChannel = { VideoSession.minimize(); nav.navigate("channel/$it") },
                    openVideo = { VideoSession.open(it) },
                )
            }
        }
        }

        UpdateDialogs()

        renaming?.let { t ->
            RenameDialog(
                track = t,
                onSave = { title, artist ->
                    renaming = null
                    scope.launch {
                        container.library.renameTrack(t.key, title, artist)
                        snackbar.showSnackbar(if (title == null && artist == null) "Back to the original name" else "Renamed")
                    }
                },
                onDismiss = { renaming = null },
            )
        }

        cleanAsk?.let { (name, tracks) ->
            CleanStartDialog(
                name = name,
                count = tracks.size,
                onStart = { keep ->
                    cleanAsk = null
                    cleanHidden = false
                    container.clean.start(name, tracks, keep)
                },
                onDismiss = { cleanAsk = null },
            )
        }

        cleanJob?.let { job ->
            // While you're making your own edit from the summary, the summary waits until you come back.
            val editing = route?.startsWith("censor/") == true
            if ((!cleanHidden || job.finished) && !editing) {
                CleanProgressDialog(
                    job = job,
                    onCancel = { container.clean.cancel() },
                    onClose = {
                        if (job.finished) container.clean.dismiss() else cleanHidden = true
                    },
                    onOpen = { id ->
                        container.clean.dismiss()
                        nav.navigate("playlist/$id")
                    },
                    onEdit = { t ->
                        // You're making it clean yourself, so it belongs in the clean playlist.
                        job.playlistId?.let { id -> scope.launch { container.library.addAllToPlaylist(id, listOf(t)) } }
                        actions.editClean(t)
                    },
                    onDownload = { id ->
                        container.clean.dismiss()
                        scope.launch {
                            val list = container.library.playlistTracksOnce(id)
                            actions.download(list)
                            nav.navigate("playlist/$id")
                        }
                    },
                )
            }
        }

        bulkPicker?.let { (tracks, exclude) ->
            val all by playlistsFlow.collectAsStateWithLifecycle(emptyList())
            // Imported playlists (Spotify, links, CSV) are re-synced from their source, which
            // would wipe merged songs, so merge into playlists you made yourself.
            val own = all.filter { it.playlist.origin == PlaylistOrigin.LOCAL && it.playlist.id != exclude }
            fun report(added: Int, name: String) {
                val skipped = tracks.map { it.key }.distinct().size - added
                scope.launch {
                    snackbar.showSnackbar(
                        "Added $added songs to $name" + if (skipped > 0) " ($skipped were already there)" else ""
                    )
                }
            }
            PlaylistPickerDialog(
                playlists = own,
                title = "Add ${tracks.size} songs to…",
                note = "Pick one of your playlists to merge into, or make a new one. Songs already in it are skipped.",
                onPick = { id ->
                    val name = own.firstOrNull { it.playlist.id == id }?.playlist?.name ?: "playlist"
                    scope.launch { report(container.library.addAllToPlaylist(id, tracks), name) }
                    bulkPicker = null
                },
                onCreate = { name ->
                    scope.launch {
                        val id = container.library.createPlaylist(name)
                        report(container.library.addAllToPlaylist(id, tracks), name)
                    }
                    bulkPicker = null
                },
                onDismiss = { bulkPicker = null },
            )
        }

        pickerFor?.let { track ->
            val playlists by playlistsFlow.collectAsStateWithLifecycle(emptyList())
            PlaylistPickerDialog(
                playlists = playlists,
                onPick = { id ->
                    scope.launch {
                        container.library.addToPlaylist(id, track)
                        snackbar.showSnackbar("Added to playlist")
                    }
                    pickerFor = null
                },
                onCreate = { name ->
                    scope.launch {
                        val id = container.library.createPlaylist(name)
                        container.library.addToPlaylist(id, track)
                        snackbar.showSnackbar("Added to $name")
                    }
                    pickerFor = null
                },
                onDismiss = { pickerFor = null },
            )
        }
    }
}

@Composable
private fun MiniPlayer(state: PlayerUiState, onOpen: () -> Unit) {
    val container = LocalContainer.current
    val np = state.nowPlaying ?: return
    Surface(tonalElevation = 3.dp) {
        Column {
            if (state.durationMs > 0) {
                LinearProgressIndicator(
                    progress = { (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpen)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(np.artworkUrl, 42)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(np.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when {
                            state.isBuffering -> "Loading..."
                            kotlin.math.abs(state.speed - 1f) > 0.001f ->
                                np.artist + " · " + app.mixtape.player.formatSpeed(state.speed)
                            else -> np.artist
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { container.player.togglePlay() }) {
                    Icon(if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play/pause")
                }
                IconButton(onClick = { container.player.next() }, enabled = state.hasNext) {
                    Icon(Icons.Filled.SkipNext, "Next")
                }
            }
        }
    }
}
