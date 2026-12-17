package app.plainpod

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.util.Xml
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var controller by mutableStateOf<MediaController?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val lib = Library.get(this)
        RefreshWorker.schedule(this, lib.autoDownload)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme) {
                Surface(Modifier.fillMaxSize()) { App(lib, controller) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({ controller = runCatching { future.get() }.getOrNull() }, MoreExecutors.directExecutor())
    }

    override fun onStop() {
        controller?.release()
        controller = null
        super.onStop()
    }
}

private val lightScheme = lightColorScheme(
    primary = Color(0xFF1F2A44), secondary = Color(0xFFB37800), tertiary = Color(0xFFFFB000),
)
private val darkScheme = darkColorScheme(
    primary = Color(0xFFFFB000), secondary = Color(0xFFFFCF66), tertiary = Color(0xFFFFB000),
    background = Color(0xFF10141F), surface = Color(0xFF10141F),
)

private sealed interface Screen {
    data object Home : Screen
    data object Search : Screen
    data class Show(val feedUrl: String) : Screen
    data class Details(val guid: String) : Screen
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(lib: Library, controller: MediaController?) {
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    val screen = stack.last()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var progress by remember { mutableStateOf(emptyMap<String, DownloadState>()) }
    var settings by remember { mutableStateOf(false) }
    if (settings) SettingsDialog(lib) { settings = false }
    var refreshing by remember { mutableStateOf(false) }

    BackHandler(stack.size > 1) { stack.removeAt(stack.lastIndex) }

    // Watch running downloads.
    LaunchedEffect(Unit) {
        while (true) {
            progress = lib.pollDownloads()
            delay(1000)
        }
    }

    fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            val failed = lib.refreshAll()
            refreshing = false
            if (failed > 0) snack.showSnackbar("$failed feed(s) couldn't be refreshed")
        }
    }

    // Refresh feeds once when the app opens.
    LaunchedEffect(Unit) { if (lib.podcasts.isNotEmpty()) refresh() }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val urls = readOpml(lib, uri)
            launch { snack.showSnackbar("Importing ${urls.size} shows…") }
            var ok = 0
            for (u in urls) if (runCatching { lib.subscribe(u) }.isSuccess) ok++
            snack.showSnackbar("Added $ok of ${urls.size} shows")
        }
    }

    fun play(e: Episode) {
        startEpisode(controller ?: return, lib, e)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (screen) {
                            Screen.Home -> "Podcasts"
                            Screen.Search -> "Add a show"
                            is Screen.Show -> lib.podcast(screen.feedUrl)?.title ?: ""
                            is Screen.Details -> lib.episodes[screen.guid]?.title ?: ""
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (stack.size > 1) IconButton({ stack.removeAt(stack.lastIndex) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    when (screen) {
                        Screen.Home -> {
                            if (refreshing) CircularProgressIndicator(Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.dp)
                            else IconButton(::refresh) { Icon(Icons.Default.Refresh, "Refresh") }
                            IconButton({ stack.add(Screen.Search) }) { Icon(Icons.Default.Add, "Add a show") }
                            IconButton({ settings = true }) { Icon(Icons.Default.Settings, "Settings") }
                        }
                        Screen.Search -> IconButton({ importer.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Default.FileOpen, "Import OPML file")
                        }
                        is Screen.Show -> {
                            var confirm by remember { mutableStateOf(false) }
                            var skips by remember { mutableStateOf(false) }
                            IconButton({ skips = true }) { Icon(Icons.Default.Tune, "Skip intro and outro") }
                            if (skips) lib.podcast(screen.feedUrl)?.let { p -> SkipDialog(p, { skips = false }) { a, b -> lib.setSkips(p.feedUrl, a, b) } }
                            IconButton({ confirm = true }) { Icon(Icons.Default.Delete, "Unsubscribe") }
                            if (confirm) AlertDialog(
                                onDismissRequest = { confirm = false },
                                title = { Text("Unsubscribe?") },
                                text = { Text("This also deletes its downloaded episodes.") },
                                confirmButton = {
                                    TextButton({
                                        confirm = false
                                        lib.unsubscribe(screen.feedUrl)
                                        stack.removeAt(stack.lastIndex)
                                    }) { Text("Unsubscribe") }
                                },
                                dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
                            )
                        }
                        else -> {}
                    }
                },
            )
        },
        bottomBar = { PlayerBar(lib, controller) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (screen) {
                Screen.Home -> Home(lib, progress, onAdd = { stack.add(Screen.Search) }, onImport = { importer.launch(arrayOf("*/*")) },
                    onShow = { stack.add(Screen.Show(it)) },
                    onEpisode = { stack.add(Screen.Details(it.guid)) }, onPlay = ::play)
                Screen.Search -> SearchScreen(lib, onImport = { importer.launch(arrayOf("*/*")) }, onAdded = { stack.removeAt(stack.lastIndex); stack.add(Screen.Show(it)) })
                is Screen.Show -> EpisodeList(lib, lib.episodesOf(screen.feedUrl), progress, showPodcast = false,
                    onOpen = { stack.add(Screen.Details(it.guid)) }, onPlay = ::play)
                is Screen.Details -> lib.episodes[screen.guid]?.let { Details(lib, it, progress, ::play) }
            }
        }
    }
}

@Composable
private fun Home(
    lib: Library, progress: Map<String, DownloadState>, onAdd: () -> Unit, onImport: () -> Unit,
    onShow: (String) -> Unit, onEpisode: (Episode) -> Unit, onPlay: (Episode) -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column {
        ScrollableTabRow(tab, edgePadding = 0.dp) {
            listOf("Latest", "Queue", "Downloads", "Subscriptions").forEachIndexed { i, t ->
                Tab(tab == i, { tab = i }, text = { Text(t, maxLines = 1) })
            }
        }
        if (lib.podcasts.isEmpty()) Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("No shows yet.", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(16.dp))
            Button(onAdd) { Icon(Icons.Default.Search, null); Spacer(Modifier.width(8.dp)); Text("Find a show") }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onImport) { Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(8.dp)); Text("Import a list (OPML)") }
        }
        else when (tab) {
            3 -> LazyColumn {
                items(lib.podcasts.sortedBy { it.title.lowercase() }, key = { it.feedUrl }) { p ->
                    val unplayed = lib.episodes.values.count { it.feedUrl == p.feedUrl && !it.played }
                    Row(
                        Modifier.fillMaxWidth().clickable { onShow(p.feedUrl) }.padding(16.dp, 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Art(p.imageUrl, 56)
                        Column(Modifier.padding(start = 14.dp).weight(1f)) {
                            Text(p.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (p.author.isNotEmpty()) Text(p.author, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                        Text("$unplayed", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            0 -> EpisodeList(lib, lib.latest(), progress, showPodcast = true, onOpen = onEpisode, onPlay = onPlay)
            1 -> QueueList(lib, onOpen = onEpisode, onPlay = onPlay)
            2 -> {
                val d = lib.downloaded()
                if (d.isEmpty()) Empty("Nothing downloaded yet. New episodes download automatically; change that in Settings.")
                else EpisodeList(lib, d, progress, showPodcast = true, onOpen = onEpisode, onPlay = onPlay)
            }
            else -> {}
        }
    }
}

@Composable
private fun SkipDialog(p: Podcast, onDismiss: () -> Unit, onSave: (Int, Int) -> Unit) {
    var intro by remember { mutableStateOf(if (p.skipIntroSec > 0) "${p.skipIntroSec}" else "") }
    var outro by remember { mutableStateOf(if (p.skipOutroSec > 0) "${p.skipOutroSec}" else "") }
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Skip for this show") },
        text = {
            Column {
                Text("Seconds to skip at the start and end of every episode, where pre-roll ads and credits usually sit.")
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(intro, { intro = it.filter(Char::isDigit).take(4) }, label = { Text("Skip intro (seconds)") },
                    keyboardOptions = numbers, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(outro, { outro = it.filter(Char::isDigit).take(4) }, label = { Text("Skip outro (seconds)") },
                    keyboardOptions = numbers, singleLine = true)
            }
        },
        confirmButton = {
            TextButton({ onSave(intro.toIntOrNull() ?: 0, outro.toIntOrNull() ?: 0); onDismiss() }) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun EpisodeList(
    lib: Library, list: List<Episode>, progress: Map<String, DownloadState>, showPodcast: Boolean,
    onOpen: (Episode) -> Unit, onPlay: (Episode) -> Unit,
) {
    LazyColumn {
        items(list, key = { it.guid }) { e ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(e) }.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showPodcast) {
                    Art(lib.podcast(e.feedUrl)?.imageUrl.orEmpty(), 44)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        e.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (e.played) FontWeight.Normal else FontWeight.SemiBold,
                        color = if (e.played) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f) else Color.Unspecified,
                    )
                    val st = progress[e.guid]
                    Text(st?.label ?: meta(e), style = MaterialTheme.typography.bodySmall,
                        color = if (st != null) MaterialTheme.colorScheme.secondary else Color.Unspecified)
                }
                QueueButton(lib, e)
                DownloadButton(lib, e, progress[e.guid])
                IconButton({ onPlay(e) }) { Icon(Icons.Default.PlayArrow, "Play") }
            }
        }
    }
}

@Composable
private fun QueueButton(lib: Library, e: Episode) {
    val queued = e.guid in lib.queue
    IconButton({ if (queued) lib.dequeue(e.guid) else lib.enqueue(e.guid) }) {
        if (queued) Icon(Icons.Default.PlaylistAddCheck, "Remove from queue", tint = MaterialTheme.colorScheme.secondary)
        else Icon(Icons.Default.PlaylistAdd, "Add to queue")
    }
}

@Composable
private fun QueueList(lib: Library, onOpen: (Episode) -> Unit, onPlay: (Episode) -> Unit) {
    val items = lib.queue.mapNotNull { lib.episodes[it] }
    if (items.isEmpty()) return Empty("Your queue is empty. Tap the list icon on any episode to add it. When an episode ends, the next one in the queue plays.")
    LazyColumn {
        items(items, key = { it.guid }) { e ->
            val i = lib.queue.indexOf(e.guid)
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(e) }.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${i + 1}", Modifier.width(24.dp), style = MaterialTheme.typography.labelLarge)
                Art(lib.podcast(e.feedUrl)?.imageUrl.orEmpty(), 40)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(e.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Text(meta(e), style = MaterialTheme.typography.bodySmall)
                }
                IconButton({ lib.move(e.guid, -1) }, enabled = i > 0) { Icon(Icons.Default.KeyboardArrowUp, "Move up") }
                IconButton({ lib.move(e.guid, 1) }, enabled = i < lib.queue.lastIndex) { Icon(Icons.Default.KeyboardArrowDown, "Move down") }
                IconButton({ lib.dequeue(e.guid) }) { Icon(Icons.Default.Close, "Remove from queue") }
            }
        }
    }
}

@Composable
private fun SettingsDialog(lib: Library, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var auto by remember { mutableStateOf(lib.autoDownload) }
    var wifi by remember { mutableStateOf(lib.wifiOnly) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Download new episodes automatically", Modifier.weight(1f))
                    Switch(auto, { auto = it })
                }
                Text("Checks your shows every few hours and downloads up to 3 new episodes per show.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Only on Wi-Fi", Modifier.weight(1f))
                    Switch(wifi, { wifi = it }, enabled = auto)
                }
            }
        },
        confirmButton = {
            TextButton({
                lib.autoDownload = auto; lib.wifiOnly = wifi
                RefreshWorker.schedule(ctx, auto)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DownloadButton(lib: Library, e: Episode, state: DownloadState?) {
    val p = state?.fraction
    when {
        e.localPath.isNotEmpty() -> IconButton({ lib.deleteDownload(e.guid) }) {
            Icon(Icons.Default.DownloadDone, "Delete download", tint = MaterialTheme.colorScheme.secondary)
        }
        e.downloadId >= 0 -> IconButton({ lib.deleteDownload(e.guid) }) {
            if (p != null && p > 0f) CircularProgressIndicator({ p }, Modifier.size(22.dp), strokeWidth = 2.dp)
            else CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        else -> IconButton({ lib.download(e.guid) }) { Icon(Icons.Default.Download, "Download") }
    }
}

private fun meta(e: Episode): String {
    val parts = mutableListOf<String>()
    if (e.published > 0) parts += DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.published))
    if (e.durationSec > 0) parts += fmt(e.durationSec * 1000)
    if (e.played) parts += "Played"
    else if (e.positionMs > 0 && e.durationSec > 0) parts += fmt(e.durationSec * 1000 - e.positionMs) + " left"
    return parts.joinToString(" · ")
}

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

@Composable
private fun Details(lib: Library, e: Episode, progress: Map<String, DownloadState>, onPlay: (Episode) -> Unit) {
    val p = lib.podcast(e.feedUrl)
    LazyColumn(Modifier.fillMaxSize().padding(16.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Art(p?.imageUrl.orEmpty(), 72)
                Column(Modifier.padding(start = 14.dp).weight(1f)) {
                    Text(p?.title.orEmpty(), style = MaterialTheme.typography.labelLarge)
                    Text(progress[e.guid]?.label ?: meta(e), style = MaterialTheme.typography.bodySmall)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(e.title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button({ onPlay(e) }) { Icon(Icons.Default.PlayArrow, null); Text("Play") }
                Spacer(Modifier.width(8.dp))
                DownloadButton(lib, e, progress[e.guid])
                QueueButton(lib, e)
                TextButton({ lib.update(e.guid) { it.copy(played = !it.played, positionMs = 0) } }) {
                    Text(if (e.played) "Mark unplayed" else "Mark played")
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(e.description, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SearchScreen(lib: Library, onImport: () -> Unit, onAdded: (String) -> Unit) {
    var q by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SearchResult>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun add(url: String) {
        busy = true; error = ""
        scope.launch {
            try { onAdded(lib.subscribe(url).feedUrl) } catch (ex: Exception) { error = "Couldn't load that feed: ${ex.message}" }
            busy = false
        }
    }

    fun go() {
        val t = q.trim()
        if (t.isEmpty()) return
        if (t.startsWith("http://") || t.startsWith("https://")) return add(t)
        busy = true; error = ""
        scope.launch {
            try { results = lib.search(t); if (results.isEmpty()) error = "No shows found." } catch (ex: Exception) { error = "Search failed: ${ex.message}" }
            busy = false
        }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            q, { q = it }, Modifier.fillMaxWidth().padding(16.dp),
            placeholder = { Text("Show name or feed URL") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { go() }),
            trailingIcon = { IconButton(::go) { Icon(Icons.Default.Search, "Search") } },
        )
        if (results.isEmpty() && !busy) OutlinedButton(onImport, Modifier.padding(horizontal = 16.dp)) {
            Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(8.dp)); Text("Import a list of shows (OPML file)")
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        LazyColumn {
            items(results, key = { it.feedUrl }) { r ->
                val subscribed = lib.podcasts.any { it.feedUrl == r.feedUrl }
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy && !subscribed) { add(r.feedUrl) }.padding(16.dp, 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Art(r.imageUrl, 52)
                    Column(Modifier.padding(start = 14.dp).weight(1f)) {
                        Text(r.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(r.author, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                    Icon(if (subscribed) Icons.Default.Check else Icons.Default.Add, null)
                }
            }
        }
    }
}

@Composable
private fun PlayerBar(lib: Library, c: MediaController?) {
    if (c == null) return
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(c) {
        val l = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { tick++ }
        }
        c.addListener(l)
        onDispose { c.removeListener(l) }
    }
    LaunchedEffect(c) { while (true) { delay(500); tick++ } }
    if (tick < 0) return
    val item = c.currentMediaItem ?: return
    val e = lib.episodes[item.mediaId]
    val pos = c.currentPosition
    val dur = c.duration.takeIf { it > 0 } ?: ((e?.durationSec ?: 0) * 1000)
    var dragging by remember { mutableStateOf<Float?>(null) }
    val speeds = listOf(1f, 1.25f, 1.5f, 1.75f, 2f)

    Surface(tonalElevation = 6.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Art(e?.let { lib.podcast(it.feedUrl)?.imageUrl }.orEmpty(), 40)
                Text(
                    item.mediaMetadata.title?.toString() ?: "", Modifier.padding(start = 12.dp).weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold,
                )
                TextButton({
                    val i = speeds.indexOf(c.playbackParameters.speed)
                    c.setPlaybackSpeed(speeds[(i + 1) % speeds.size])
                }) { Text("${c.playbackParameters.speed}×".replace(".0×", "×")) }
            }
            if (dur > 0) {
                Slider(
                    value = dragging ?: (pos.toFloat() / dur).coerceIn(0f, 1f),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { c.seekTo((it * dur).toLong()) }; dragging = null },
                    modifier = Modifier.height(28.dp),
                )
                Row {
                    Text(fmt(dragging?.let { (it * dur).toLong() } ?: pos), style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.weight(1f))
                    Text("-" + fmt(dur - pos), style = MaterialTheme.typography.labelSmall)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                IconButton({ c.seekBack() }) { Icon(Icons.Default.Replay10, "Back 10 seconds") }
                FilledIconButton({ if (c.isPlaying) c.pause() else c.play() }, Modifier.size(52.dp)) {
                    Icon(if (c.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (c.isPlaying) "Pause" else "Play")
                }
                IconButton({ c.seekForward() }) { Icon(Icons.Default.Forward30, "Forward 30 seconds") }
            }
        }
    }
}

// ---------- artwork, loaded without any image library ----------

private val artCache = LruCache<String, Bitmap>(80)

@Composable
private fun Art(url: String, sizeDp: Int) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var bmp by remember(url) { mutableStateOf<ImageBitmap?>(artCache.get(url)?.asImageBitmap()) }
    LaunchedEffect(url) {
        if (bmp != null || url.isEmpty()) return@LaunchedEffect
        bmp = withContext(Dispatchers.IO) { loadArt(ctx.cacheDir, url) }?.asImageBitmap()
    }
    val m = Modifier.size(sizeDp.dp).clip(RoundedCornerShape(8.dp))
    val b = bmp
    if (b != null) Image(b, null, m, contentScale = ContentScale.Crop)
    else Box(m.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)))
}

private fun loadArt(cacheDir: File, url: String): Bitmap? = try {
    val dir = File(cacheDir, "art").apply { mkdirs() }
    val f = File(dir, Integer.toHexString(url.hashCode()) + ".png")
    var bmp = if (f.exists()) BitmapFactory.decodeFile(f.path) else null
    if (bmp == null) {
        val bytes = Library.open(url).inputStream.use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= 200) sample *= 2
        val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        if (full != null) {
            val scaled = Bitmap.createScaledBitmap(full, 200, 200 * full.height / full.width.coerceAtLeast(1), true)
            f.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp = scaled
        }
    }
    bmp?.also { artCache.put(url, it) }
} catch (_: Exception) {
    null
}

// ---------- OPML import (lists of feeds exported from other podcast apps) ----------

private suspend fun readOpml(lib: Library, uri: Uri): List<String> = withContext(Dispatchers.IO) {
    val urls = mutableListOf<String>()
    try {
        lib.context.contentResolver.openInputStream(uri)?.use { input ->
            val x = Xml.newPullParser()
            x.setInput(input, null)
            while (x.next() != XmlPullParser.END_DOCUMENT) {
                if (x.eventType == XmlPullParser.START_TAG && x.name == "outline") {
                    x.getAttributeValue(null, "xmlUrl")?.takeIf { it.isNotBlank() }?.let { urls += it.trim() }
                }
            }
        }
    } catch (_: Exception) {
    }
    urls.distinct().filter { u -> lib.podcasts.none { it.feedUrl == u } }
}

