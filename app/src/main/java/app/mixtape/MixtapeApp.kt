package app.mixtape

import android.app.Application
import android.content.Context
import app.mixtape.cloud.CloudSync
import app.mixtape.core.net.NewPipeDownloader
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import app.mixtape.core.net.buildHttpClient
import app.mixtape.data.BackupManager
import app.mixtape.data.LibraryRepository
import app.mixtape.data.Settings
import app.mixtape.data.ResumeStore
import app.mixtape.data.db.AppDatabase
import app.mixtape.download.CryptoManager
import app.mixtape.download.DownloadController
import app.mixtape.matcher.TrackMatcher
import app.mixtape.player.CastRelay
import app.mixtape.player.PlayerConnection
import app.mixtape.player.StreamResolver
import app.mixtape.download.PlaylistSync
import app.mixtape.source.CleanConverter
import app.mixtape.source.HomeFeedRepository
import app.mixtape.source.RadioEngine
import app.mixtape.source.LyricsClient
import app.mixtape.source.MadeForYou
import app.mixtape.player.CensorStore
import app.mixtape.source.LinkResolver
import app.mixtape.source.SoundCloudSource
import app.mixtape.source.SourceRegistry
import app.mixtape.source.SubscriptionRepository
import app.mixtape.source.YouTubeSource
import app.mixtape.spotify.SpotifyApi
import app.mixtape.spotify.SpotifyAuth
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale

class MixtapeApp : Application(), coil.ImageLoaderFactory {
    /** Every image in the app goes through the adult-image check. */
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .components { add(app.mixtape.core.CoverGuard(this@MixtapeApp) { container.settings.hideAdultCovers.value }) }
        .build()

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        val locale = Locale.getDefault()
        NewPipe.init(
            NewPipeDownloader(container.http),
            Localization.fromLocale(locale),
            ContentCountry(locale.country.ifBlank { "US" }),
        )
        DownloadController.createChannel(this)

        val c = container
        c.songIds.runSoon() // real artists / merged copies for your charts
        c.youtubeSync // starts keeping YouTube and Mixtape in step
        c.library.onPlaylistDeleted = { syncId -> c.cloud.onPlaylistDeleted(syncId) }
        c.downloads.onDeleted = { key -> c.cloud.onDownloadDeleted(key) }
        c.cloud.start(
            merge(
                c.library.likedKeys().map { it as Any },
                c.library.playlists().map { it as Any },
                c.downloads.doneKeys().map { it as Any },
                c.subscriptions.subscriptions().map { it as Any },
                c.censor.edits.map { it as Any },
                // New plays / watches, so your charts reach your other phones.
                c.charts.musicChanges().map { it as Any },
                c.charts.videoChanges().map { it as Any },
            )
        )
        runCatching { c.playlistSync.schedule() }
    }
}

/** Manual dependency container: one instance of each service for the whole process. */
class AppContainer(context: Context) {
    init { app.mixtape.player.VideoCache.init(context) }

    val http: OkHttpClient = buildHttpClient()
    val db: AppDatabase = AppDatabase.build(context)
    val settings = Settings(context)
    val library = LibraryRepository(db)
    val crypto = CryptoManager(context)

    val sources = SourceRegistry(
        youtube = YouTubeSource(quality = { settings.quality.value }),
        soundcloud = SoundCloudSource(),
    )
    val matcher = TrackMatcher(sources.youtube, db.matches(), library)
    val downloads = DownloadController(context, db.downloads(), library, settings)
    val resolver = StreamResolver(sources, matcher, downloads)

    val spotifyAuth = SpotifyAuth(context, http)
    val spotify = SpotifyApi(spotifyAuth, http)

    val links = LinkResolver(http, spotify, spotifyAuth)

    val deezer = app.mixtape.source.DeezerApi(http)

    /** The YouTube side: feeds, search, channels, comments, SponsorBlock, captions. */
    val youtubeWatch = app.mixtape.source.YouTubeWatch(http)

    /** Watch history (with resume positions) and Watch later. */
    val videoLibrary = app.mixtape.data.VideoLibrary(context, library, db.videoPlays())

    /** Works out who played songs are really by, in the background, for your charts. */
    val songIds = app.mixtape.data.SongIdentifier(http, db.songMeta())

    /** Your top songs, artists, playlists, videos and channels by day / week / month / quarter / year. */
    val charts = app.mixtape.data.ChartsRepository(db)

    /** Recent searches for each search box. */
    val searchHistory = app.mixtape.data.SearchHistory(context)

    /** In-app updates from the GitHub release. */
    val updater = app.mixtape.core.Updater(context, http)

    /** Hundreds of playlists by genre / mood from Deezer, YouTube Music, Spotify and SoundCloud. */
    val browse = app.mixtape.source.BrowseRepository(deezer, spotify, spotifyAuth)

    val cloud = CloudSync(context, http, db, library)


    val backup = BackupManager(context, db, library, crypto, downloads).also { it.videoHistory = videoLibrary }

    /** Your own YouTube account, if you've signed in (recommendations, subscriptions feed, likes). */
    val youtubeAccount = app.mixtape.source.YouTubeAccount(context, http)

    /** Watch later, Liked videos and playlists kept the same in Mixtape and on YouTube. */
    val youtubeSync by lazy { app.mixtape.source.YouTubeSync(context, youtubeAccount, library).also { it.start() } }

    val subscriptions = SubscriptionRepository(context, db.subscriptions(), http).also { repo ->
        // Subscribing in Mixtape also subscribes on YouTube when you're signed in.
        repo.mirror = { id, on ->
            if (youtubeAccount.signedIn.value) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    runCatching { if (on) youtubeAccount.subscribe(id) else youtubeAccount.unsubscribe(id) }
                }
            }
        }
    }

    val castRelay = CastRelay(context, http, sources, matcher, downloads, crypto)

    /** A link shared into the app from another app, waiting to be opened by the UI. */
    val pendingLink = MutableStateFlow<String?>(null)

    val radio = RadioEngine(sources.youtube, sources.soundcloud, matcher, spotify, spotifyAuth, settings)

    /** Daily Mixes, Discover Weekly, On Repeat... built from what you play. */
    val madeForYou = MadeForYou(context, library, db.history(), radio, sources.youtube).also { m ->
        links.madeForYou = { id -> m.detail(id) }
    }

    val home = HomeFeedRepository(library, db.matches(), spotify, spotifyAuth, madeForYou, http, browse)

    val lyrics = LyricsClient(http)

    /** Your own clean edits (beeped / muted parts of songs). */
    val censor = CensorStore(db.censor(), lyrics, settings, context) { key -> library.getTrack(key) }

    /** "Remember my place" playlists. */
    val resume = ResumeStore(context, library)

    val player = PlayerConnection(context, settings, library, radio, resume, lyrics)

    val playlistSync = PlaylistSync(context, library, db.playlists(), links, spotify, spotifyAuth, downloads, settings)

    val clean = CleanConverter(lyrics, sources.youtube, library, settings, ownEdits = { censor.keys() })
}
