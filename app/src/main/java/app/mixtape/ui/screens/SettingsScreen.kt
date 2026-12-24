package app.mixtape.ui.screens

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mixtape.BuildConfig
import app.mixtape.source.StreamQuality
import app.mixtape.data.RadioSource
import app.mixtape.ui.components.LocalContainer
import app.mixtape.ui.components.SectionTitle
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen() {
    val container = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quality by container.settings.quality.collectAsStateWithLifecycle()
    val wifiOnly by container.settings.wifiOnlyDownloads.collectAsStateWithLifecycle()
    val videoQuality by container.settings.videoQuality.collectAsStateWithLifecycle()
    val hiResMp4 by container.settings.hiResAsMp4.collectAsStateWithLifecycle()
    val autoplay by container.settings.autoplay.collectAsStateWithLifecycle()
    val radioSource by container.settings.radioSource.collectAsStateWithLifecycle()
    val videoAutoplay by container.settings.videoAutoplay.collectAsStateWithLifecycle()
    val backgroundPlay by container.settings.videoBackgroundPlay.collectAsStateWithLifecycle()
    val sponsorCats by container.settings.sponsorCategories.collectAsStateWithLifecycle()
    val autoSync by container.settings.autoSyncPlaylists.collectAsStateWithLifecycle()
    val savedWords by container.settings.cleanWords.collectAsStateWithLifecycle()
    val autoClean by container.settings.autoClean.collectAsStateWithLifecycle()
    val hideCovers by container.settings.hideAdultCovers.collectAsStateWithLifecycle()
    val feedPreviews by container.settings.feedPreviews.collectAsStateWithLifecycle()
    val autoCleanMode by container.settings.autoCleanMode.collectAsStateWithLifecycle()
    var words by remember { mutableStateOf(savedWords) }
    var checking by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // Updates, at the top so they're easy to find.
        ListItem(
            headlineContent = { Text("Mixtape ${container.updater.currentVersion}") },
            supportingContent = { Text(updateStatus ?: "Tap to check for updates. Updates install over this version and keep your downloads.") },
            modifier = Modifier.clickable {
                updateStatus = "Checking..."
                scope.launch {
                    updateStatus = runCatching { container.updater.check(force = true) }.fold(
                        { if (it == null) "You're on the latest version" else "Version ${it.versionName} is available" },
                        { e -> "Couldn't check: " + (e.message?.takeIf { m -> m.isNotBlank() } ?: e.javaClass.simpleName) },
                    )
                }
            },
        )
        ListItem(
            headlineContent = { Text("Download the latest version in your browser") },
            supportingContent = { Text("Another way to update: open the file and tap Update. Your downloads stay.") },
            modifier = Modifier.clickable {
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://github.com/rickbesada-netizen/mixtape-2/releases/download/latest/Mixtape.apk"),
                        )
                    )
                }
            },
        )
        HorizontalDivider()

        AccountSection()
        HorizontalDivider(Modifier.padding(top = 8.dp))
        BackupSection()
        HorizontalDivider(Modifier.padding(top = 8.dp))
        SectionTitle("Settings")

        Text("Streaming quality", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp))
        listOf(
            StreamQuality.HIGH to "High (best available)",
            StreamQuality.DATA_SAVER to "Data saver (lowest bitrate)",
        ).forEach { (q, label) ->
            ListItem(
                headlineContent = { Text(label) },
                leadingContent = { RadioButton(selected = quality == q, onClick = null) },
                modifier = Modifier.clickable {
                    container.settings.setQuality(q)
                    container.resolver.invalidateAll()
                },
            )
        }
        HorizontalDivider()

        Text("Video quality", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        Text(
            "Highest quality for watching and MP4 downloads (uses the next one down if a video doesn't have it)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        listOf(360, 480, 720, 1080, 1440, 2160).forEach { h ->
            ListItem(
                headlineContent = { Text(if (h == 2160) "4K (2160p)" else "${h}p") },
                supportingContent = if (h >= 1440) {
                    { Text("Needs a phone that can play VP9 at this size. Downloads save as WebM unless converted below.") }
                } else null,
                leadingContent = { RadioButton(selected = videoQuality == h, onClick = null) },
                modifier = Modifier.clickable { container.settings.setVideoQuality(h) },
            )
        }
        ListItem(
            headlineContent = { Text("Convert 1440p / 4K downloads to MP4") },
            supportingContent = {
                Text(
                    "Off: saved as WebM straight away, original quality. On: re-encoded to MP4 on your phone " +
                        "after downloading, slower and uses battery, but plays in any app."
                )
            },
            trailingContent = { Switch(checked = hiResMp4, onCheckedChange = { container.settings.setHiResAsMp4(it) }) },
        )
        HorizontalDivider()

        ListItem(
            headlineContent = { Text("Download on Wi-Fi only") },
            supportingContent = { Text("Applies to downloads queued from now on") },
            trailingContent = { Switch(checked = wifiOnly, onCheckedChange = { container.settings.setWifiOnlyDownloads(it) }) },
        )
        HorizontalDivider()

        HorizontalDivider()
        Text("Videos", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        ListItem(
            headlineContent = { Text("Autoplay next video") },
            supportingContent = { Text("When a video ends, play the next one in Up next") },
            trailingContent = { Switch(checked = videoAutoplay, onCheckedChange = { container.settings.setVideoAutoplay(it) }) },
        )
        ListItem(
            headlineContent = { Text("Background play") },
            supportingContent = { Text("Keep a video's sound going when you leave the app or lock your phone") },
            trailingContent = { Switch(checked = backgroundPlay, onCheckedChange = { container.settings.setVideoBackgroundPlay(it) }) },
        )
        Text(
            "Skip automatically (SponsorBlock)",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp),
        )
        listOf(
            "sponsor" to "Sponsors", "selfpromo" to "Self-promotion", "interaction" to "Like / subscribe reminders",
            "intro" to "Intros", "outro" to "End cards and credits", "preview" to "Previews and recaps",
            "filler" to "Off-topic filler", "music_offtopic" to "Non-music parts of music videos",
        ).forEach { (cat, label) ->
            ListItem(
                headlineContent = { Text(label) },
                trailingContent = { Switch(checked = cat in sponsorCats, onCheckedChange = { container.settings.setSponsorCategory(cat, it) }) },
            )
        }
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("Autoplay similar songs") },
            supportingContent = { Text("When your queue ends (or you play one song from search), keep going with songs like it") },
            trailingContent = { Switch(checked = autoplay, onCheckedChange = { container.player.setAutoplay(it) }) },
        )
        if (autoplay) {
            Text("Autoplay songs come from", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            RadioSource.entries.forEach { src ->
                ListItem(
                    headlineContent = { Text(src.label) },
                    supportingContent = { Text(src.detail) },
                    leadingContent = { RadioButton(selected = radioSource == src, onClick = null) },
                    modifier = Modifier.clickable { container.player.setRadioSource(src) },
                )
            }
        }
        ListItem(
            headlineContent = { Text("Auto-download new playlist songs") },
            supportingContent = {
                Text(
                    "When a song is added to a YouTube, Spotify or SoundCloud playlist you've downloaded, " +
                        "it's added and downloaded here too. Checks every few hours."
                )
            },
            trailingContent = {
                Switch(checked = autoSync, onCheckedChange = {
                    container.settings.setAutoSyncPlaylists(it)
                    container.playlistSync.schedule()
                })
            },
        )
        ListItem(
            headlineContent = { Text(if (checking) "Checking playlists..." else "Check playlists for new songs now") },
            modifier = Modifier.clickable(enabled = !checking) {
                checking = true
                scope.launch {
                    val r = runCatching { container.playlistSync.syncAll() }.getOrDefault(emptyList())
                    val n = r.sumOf { it.added.size }
                    Toast.makeText(
                        context,
                        if (n == 0) "No new songs" else "$n new songs from ${r.size} playlists, downloading",
                        Toast.LENGTH_LONG,
                    ).show()
                    checking = false
                }
            },
        )
        HorizontalDivider()

        Text("Song names", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        ListItem(
            headlineContent = { Text("Write non-English song names in English letters") },
            supportingContent = {
                Text(
                    "For songs in Arabic and other alphabets: adds an English-letter name so they're easy to read and search. " +
                        "The original name is kept (and still searchable). To rename one song, use its ⋮ menu > Rename."
                )
            },
            modifier = Modifier.clickable {
                scope.launch {
                    val n = container.library.latinizeLibrary()
                    Toast.makeText(context, if (n == 0) "No non-English song names found" else "Added English letters to $n songs", Toast.LENGTH_LONG).show()
                }
            },
        )
        HorizontalDivider()

        Text("Clean versions", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        ListItem(
            headlineContent = { Text("Play videos in feeds") },
            supportingContent = { Text("When you stop scrolling Home or Subscriptions, the top video plays silently in its card, like YouTube") },
            trailingContent = { Switch(checked = feedPreviews, onCheckedChange = { container.settings.setFeedPreviews(it) }) },
        )
        ListItem(
            headlineContent = { Text("Hide adult covers") },
            supportingContent = {
                Text(
                    "Song covers and video thumbnails showing nudity or sexual content are blurred. " +
                        "Checked on your phone, nothing is sent anywhere. Takes effect on newly loaded images."
                )
            },
            trailingContent = { Switch(checked = hideCovers, onCheckedChange = { container.settings.setHideAdultCovers(it) }) },
        )
        // DJ mode
        val djVoice by container.settings.djVoice.collectAsStateWithLifecycle()
        val djFade by container.settings.djFadeSec.collectAsStateWithLifecycle()
        ListItem(
            headlineContent = { Text("DJ voice") },
            supportingContent = { Text("In DJ mode (Home), the DJ shouts out a song now and then, with the music turned down while it talks") },
            trailingContent = { Switch(checked = djVoice, onCheckedChange = { container.settings.setDjVoice(it) }) },
        )
        val djPart by container.settings.djPartSec.collectAsStateWithLifecycle()
        Text("DJ plays each song for", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        androidx.compose.foundation.layout.Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            listOf(45 to "45 s", 60 to "1 min", 90 to "1.5 min", 0 to "Whole song").forEach { (sec, label) ->
                androidx.compose.material3.FilterChip(selected = djPart == sec, onClick = { container.settings.setDjPartSec(sec) }, label = { Text(label) })
            }
        }
        Text(
            "Party style: each song starts at its best part (usually the chorus) and the DJ switches to the next one after that long.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text("DJ fades between songs", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        androidx.compose.foundation.layout.Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            listOf(0 to "Off", 3 to "3 s", 6 to "6 s", 10 to "10 s").forEach { (sec, label) ->
                androidx.compose.material3.FilterChip(selected = djFade == sec, onClick = { container.settings.setDjFadeSec(sec) }, label = { Text(label) })
            }
        }
        HorizontalDivider(Modifier.padding(top = 8.dp))
        ListItem(
            headlineContent = { Text("Clean mode") },
            supportingContent = {
                Text(
                    "Every song is cleaned as it plays: Mixtape reads the song's time-synced lyrics and covers each swear " +
                        "word right when it's sung. Your own clean edits always come first. Songs without timed lyrics play as they are."
                )
            },
            trailingContent = { Switch(checked = autoClean, onCheckedChange = { container.settings.setAutoClean(it) }) },
        )
        if (autoClean) {
            Text("Cover swear words with", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            app.mixtape.player.CensorMode.entries.forEach { m ->
                ListItem(
                    headlineContent = { Text(m.label) },
                    leadingContent = { RadioButton(selected = autoCleanMode == m, onClick = null) },
                    modifier = Modifier.clickable { container.settings.setAutoCleanMode(m) },
                )
            }
        }
        if (autoClean) {
            val skipUnclean by container.settings.skipUncleanable.collectAsStateWithLifecycle()
            ListItem(
                headlineContent = { Text("Skip songs it can't clean") },
                supportingContent = {
                    Text("Some songs swear but their lyrics have no timings, so there's no way to know where. Skip those instead of playing them uncut.")
                },
                trailingContent = { Switch(checked = skipUnclean, onCheckedChange = { container.settings.setSkipUncleanable(it) }) },
            )
        }
        Text(
            "Your own words to bleep",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
        )
        Text(
            "Clean mode and \"Clean version\" already catch common swear words, slurs and starred-out words " +
                "(f**k, sh*t). Add any other words you don't want to hear, separated by commas. Each one also " +
                "catches its endings (\"hate\" catches \"hater\", \"hates\").",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        OutlinedTextField(
            value = words,
            onValueChange = { words = it },
            label = { Text("Words to bleep, e.g. drugs, kill, weed") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        if (words != savedWords) {
            TextButton(
                onClick = {
                    container.settings.setCleanWords(words.trim())
                    container.censor.clearAuto()
                    Toast.makeText(context, "Saved. Songs will be re-checked for these words as they play.", Toast.LENGTH_LONG).show()
                },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) { Text("Save words") }
        }
        HorizontalDivider()

        ListItem(
            headlineContent = { Text("Re-match Spotify songs") },
            supportingContent = { Text("Clears automatic YouTube matches (your manual fixes are kept)") },
            modifier = Modifier.clickable {
                scope.launch {
                    container.matcher.clearAutomaticMatches()
                    container.resolver.invalidateAll()
                    Toast.makeText(context, "Automatic matches cleared", Toast.LENGTH_SHORT).show()
                }
            },
        )
        ListItem(
            headlineContent = { Text("Clear listening history") },
            modifier = Modifier.clickable {
                scope.launch {
                    container.library.clearHistory()
                    Toast.makeText(context, "History cleared", Toast.LENGTH_SHORT).show()
                }
            },
        )
        HorizontalDivider()

        SectionTitle("About")
        Text(
            "Mixtape ${BuildConfig.VERSION_NAME}\n\n" +
                "Streams audio from YouTube, YouTube Music and SoundCloud using NewPipeExtractor. Spotify is " +
                "used for playlist metadata only. Offline files are encrypted and play only inside this app.\n\n" +
                "Downloading from these services may break their terms of service. Use it for personal listening.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}
