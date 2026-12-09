package app.mixtape.player

import android.content.Context
import android.net.Uri
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Keeps the bytes of videos you've played (and the start of the one you'll probably play next) on
 * the phone, so videos open instantly, seeking back doesn't buffer and watching again needs no
 * download. Oldest videos are dropped first once it's full.
 */
object VideoCache {
    private const val MAX_BYTES = 512L * 1024 * 1024

    /** How much of a video to fetch ahead of time: a few seconds of picture and sound. */
    private const val PRELOAD_VIDEO_BYTES = 2L * 1024 * 1024
    private const val PRELOAD_AUDIO_BYTES = 384L * 1024

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preloading = HashMap<String, Job>()

    /** Called once when the app starts. */
    fun init(context: Context) { appContext = context.applicationContext }

    private fun get(): SimpleCache = cache ?: synchronized(this) {
        val context = appContext ?: throw IllegalStateException("VideoCache.init not called")
        cache ?: SimpleCache(
            File(context.cacheDir, "video_cache"),
            LeastRecentlyUsedCacheEvictor(MAX_BYTES),
            StandaloneDatabaseProvider(context),
        ).also { cache = it }
    }

    /**
     * YouTube stream addresses change every time a video is opened, so the cache is keyed by what
     * stays the same: the stream format (itag), its exact size (clen) and length (dur).
     */
    fun keyFor(uri: Uri): String? {
        val itag = uri.getQueryParameter("itag") ?: return null
        val clen = uri.getQueryParameter("clen") ?: return null
        val dur = uri.getQueryParameter("dur").orEmpty()
        return "yt:$itag:$clen:$dur"
    }

    /** Wraps [upstream] so reads come from the cache when they can and fill it when they can't. */
    fun factory(upstream: DataSource.Factory): DataSource.Factory {
        if (appContext == null) return upstream
        val cache = runCatching { get() }.getOrNull() ?: return upstream
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheKeyFactory { spec -> spec.key ?: keyFor(spec.uri) ?: spec.uri.toString() }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** Fetch the first seconds of a video's picture and sound in the background. */
    fun preload(upstream: DataSource.Factory, videoUrl: String, audioUrl: String?) {
        if (appContext == null) return
        val key = keyFor(Uri.parse(videoUrl)) ?: return
        synchronized(preloading) {
            if (preloading[key]?.isActive == true) return
            preloading[key] = scope.launch {
                runCatching { write(upstream, videoUrl, PRELOAD_VIDEO_BYTES) }
                if (audioUrl != null) runCatching { write(upstream, audioUrl, PRELOAD_AUDIO_BYTES) }
                synchronized(preloading) { preloading.remove(key) }
            }
        }
    }

    private fun write(upstream: DataSource.Factory, url: String, bytes: Long) {
        val ds = factory(upstream).createDataSource() as? CacheDataSource ?: return
        CacheWriter(ds, DataSpec.Builder().setUri(Uri.parse(url)).setPosition(0).setLength(bytes).build(), null, null).cache()
    }
}
