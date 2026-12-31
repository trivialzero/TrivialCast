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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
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
            val now = lib.pollDownloads()
            if (now != progress) progress = now
            if (lib.adDetect) lib.modelStatus = AdScan.pollModel(lib.context, lib)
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

    LaunchedEffect(Unit) { lib.recheckAllIfRulesChanged() }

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

    var expanded by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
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
                            IconButton({ skips = true }) { Icon(Icons.Default.Tune, "Show settings") }
                            if (skips) lib.podcast(screen.feedUrl)?.let { p -> SkipDialog(lib, p, { skips = false }) { a, b, sp ->
                                lib.setSkips(p.feedUrl, a, b); lib.setShowSpeed(p.feedUrl, sp)
                                val cur = controller?.currentMediaItem?.mediaId?.let { lib.episodes[it]?.feedUrl }
                                if (cur == p.feedUrl) controller?.setPlaybackSpeed(lib.speedFor(p.feedUrl))
                            } }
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
        bottomBar = { PlayerBar(lib, controller, transcriptShown = false) { expanded = true } },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (screen) {
                Screen.Home -> Home(lib, progress, onAdd = { stack.add(Screen.Search) }, onImport = { importer.launch(arrayOf("*/*")) },
                    onShow = { stack.add(Screen.Show(it)) },
                    onEpisode = { stack.add(Screen.Details(it.guid)) }, onPlay = ::play)
                Screen.Search -> SearchScreen(lib, onImport = { importer.launch(arrayOf("*/*")) }, onAdded = { stack.removeAt(stack.lastIndex); stack.add(Screen.Show(it)) })
                is Screen.Show -> EpisodeList(lib, remember(screen.feedUrl) { derivedStateOf { lib.episodesOf(screen.feedUrl) } }.value, progress, showPodcast = false,
                    onOpen = { stack.add(Screen.Details(it.guid)) }, onPlay = ::play)
                is Screen.Details -> lib.episodes[screen.guid]?.let {
                    Details(lib, it, progress, ::play) { e, ms -> startEpisode(controller ?: return@Details, lib, e, ms) }
                }
            }
        }
    }
    val c = controller
    if (expanded && c != null && c.currentMediaItem != null) NowPlaying(lib, c) { expanded = false }
    }
}

/** Full-screen player: drag the play bar up to open, down to close. Shows the transcript in time with the audio. */
@Composable
private fun NowPlaying(lib: Library, c: MediaController, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var pos by remember { mutableLongStateOf(c.currentPosition) }
    LaunchedEffect(c) { while (true) { pos = c.currentPosition; delay(150) } }
    val guid = c.currentMediaItem?.mediaId.orEmpty()
    val e = lib.episodes[guid]
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var transcript by remember(guid) { mutableStateOf<Transcript?>(null) }
    LaunchedEffect(guid, e?.adStatus, e?.adCutMs, lib.adProgress[guid]) {
        transcript = withContext(Dispatchers.IO) { AdStore.load(ctx, guid) }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth()
                    .pointerInput(Unit) { detectVerticalDragGestures { _, d -> if (d > 25) onClose() } }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClose) { Icon(Icons.Default.KeyboardArrowDown, "Close player") }
                Art(e?.let { lib.podcast(it.feedUrl)?.imageUrl }.orEmpty(), 48)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(e?.title ?: c.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty(),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Text(e?.let { lib.podcast(it.feedUrl)?.title }.orEmpty(), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
            HorizontalDivider()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val t = transcript
                if (t != null && t.segments.isNotEmpty()) LiveTranscript(t, pos) { c.seekTo(it) }
                else Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val msg = when {
                        e == null -> "No transcript for this episode."
                        e.localPath.isEmpty() -> "Download this episode to get a transcript."
                        !lib.adDetect -> "Transcripts come from the ad finder. Turn on \"Find ads in downloads\" in Settings."
                        else -> adLabel(lib, e).ifEmpty { "No transcript yet." }
                    }
                    Text(msg, style = MaterialTheme.typography.bodyLarge)
                    if (e != null && e.localPath.isNotEmpty() && lib.adDetect && e.adStatus != "scanning" && e.guid !in lib.nowRequested) {
                        Spacer(Modifier.height(12.dp))
                        Button({ AdScan.runNow(ctx, lib, e.guid) }) { Text("Transcribe now") }
                    }
                }
            }
            PlayerBar(lib, c, transcriptShown = true, onToggle = onClose)
        }
    }
}

@Composable
private fun LiveTranscript(t: Transcript, pos: Long, onSeek: (Long) -> Unit) {
    val segs = t.segments
    val cur = segs.indexOfLast { it.t0 <= pos }.coerceAtLeast(0)
    val list = rememberLazyListState()
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var userAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(dragged) { while (dragged) { userAt = System.currentTimeMillis(); delay(500) } }
    val follow = System.currentTimeMillis() - userAt > 6_000
    LaunchedEffect(cur, follow) { if (follow) list.animateScrollToItem((cur - 2).coerceAtLeast(0)) }
    val hi = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    val adBg = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f)
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(16.dp)) {
            items(segs.size) { i ->
                val s = segs[i]
                val ad = t.ads.firstOrNull { s.t0 < it.end && s.t1 > it.start }
                val now = i == cur
                val text = if (!now) AnnotatedString(s.text) else buildAnnotatedString {
                    val words = s.timedWords()
                    val w = words.indexOfLast { it.t0 <= pos }
                    words.forEachIndexed { k, word ->
                        if (k > 0) append(" ")
                        if (k == w) withStyle(SpanStyle(background = hi, fontWeight = FontWeight.Bold)) { append(word.text) }
                        else append(word.text)
                    }
                }
                Column(
                    Modifier.fillMaxWidth()
                        .then(if (ad != null) Modifier.background(adBg) else Modifier)
                        .clickable { userAt = 0; onSeek(s.t0) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    if (ad != null && (i == 0 || segs[i - 1].let { p -> !(p.t0 < ad.end && p.t1 > ad.start) })) {
                        Text("Ad, skipped", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Text(
                        text,
                        style = if (now) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                        color = when {
                            now -> MaterialTheme.colorScheme.onSurface
                            i < cur -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        },
                    )
                }
            }
            if (!t.complete) item {
                Text("Still transcribing, ${fmt(t.doneMs)} done so far", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!follow) SmallFloatingActionButton(
            { userAt = 0 }, Modifier.align(Alignment.BottomEnd).padding(16.dp),
        ) { Icon(Icons.Default.MyLocation, "Back to what's playing") }
    }
}

@Composable
private fun Home(
    lib: Library, progress: Map<String, DownloadState>, onAdd: () -> Unit, onImport: () -> Unit,
    onShow: (String) -> Unit, onEpisode: (Episode) -> Unit, onPlay: (Episode) -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Recomputed only when episodes change, not on every redraw.
    val latest by remember { derivedStateOf { lib.latest() } }
    val downloaded by remember { derivedStateOf { lib.downloaded() } }
    val unplayedCounts by remember { derivedStateOf { lib.episodes.values.filter { !it.played }.groupingBy { it.feedUrl }.eachCount() } }
    val subs by remember { derivedStateOf { lib.podcasts.sortedBy { it.title.lowercase() } } }
    Column {
        ScrollableTabRow(tab, edgePadding = 0.dp) {
            listOf("Queue", "Downloads", "Latest", "Subscriptions").forEachIndexed { i, t ->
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
                items(subs, key = { it.feedUrl }) { p ->
                    val unplayed = unplayedCounts[p.feedUrl] ?: 0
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
            2 -> EpisodeList(lib, latest, progress, showPodcast = true, onOpen = onEpisode, onPlay = onPlay)
            0 -> QueueList(lib, onOpen = onEpisode, onPlay = onPlay)
            1 -> {
                val d = downloaded
                if (d.isEmpty()) Empty("Nothing downloaded yet. New episodes download automatically; change that in Settings.")
                else EpisodeList(lib, d, progress, showPodcast = true, onOpen = onEpisode, onPlay = onPlay)
            }
            else -> {}
        }
    }
}

@Composable
private fun SkipDialog(lib: Library, p: Podcast, onDismiss: () -> Unit, onSave: (Int, Int, Float) -> Unit) {
    var showSpeed by remember { mutableFloatStateOf(p.speed) }
    var learned by remember { mutableStateOf(lib.learnedCount(p.feedUrl)) }
    var intro by remember { mutableStateOf(if (p.skipIntroSec > 0) "${p.skipIntroSec}" else "") }
    var outro by remember { mutableStateOf(if (p.skipOutroSec > 0) "${p.skipOutroSec}" else "") }
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Show settings") },
        text = {
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                Text("Playback speed", style = MaterialTheme.typography.titleSmall)
                val def = "${lib.speed}×".replace(".0×", "×")
                Row(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState())) {
                    listOf(0f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { s ->
                        FilterChip(
                            selected = showSpeed == s, onClick = { showSpeed = s },
                            label = { Text(if (s == 0f) "Default ($def)" else "${s}×".replace(".0×", "×")) },
                            modifier = Modifier.padding(end = 6.dp),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Skip intro and outro", style = MaterialTheme.typography.titleSmall)
                Text("Seconds to skip at the start and end of every episode, where pre-roll ads and credits usually sit.")
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(intro, { intro = it.filter(Char::isDigit).take(4) }, label = { Text("Skip intro (seconds)") },
                    keyboardOptions = numbers, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(outro, { outro = it.filter(Char::isDigit).take(4) }, label = { Text("Skip outro (seconds)") },
                    keyboardOptions = numbers, singleLine = true)
                if (lib.adDetect) {
                    Spacer(Modifier.height(12.dp))
                    Text("Ad finder has learned ${learned.first} ad phrases and ${learned.second} show phrases from your edits to this show.",
                        style = MaterialTheme.typography.bodySmall)
                    if (learned.first + learned.second > 0) TextButton({
                        lib.forgetLearned(p.feedUrl); learned = lib.learnedCount(p.feedUrl)
                    }) { Text("Forget what it learned") }
                }
            }
        },
        confirmButton = {
            TextButton({ onSave(intro.toIntOrNull() ?: 0, outro.toIntOrNull() ?: 0, showSpeed); onDismiss() }) { Text("Save") }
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
                    val ad = adLabel(lib, e)
                    if (ad.isNotEmpty()) Text(ad, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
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
    var ads by remember { mutableStateOf(lib.adDetect) }
    var queueTop by remember { mutableStateOf(lib.queueNewAtTop) }
    var skipAds by remember { mutableStateOf(lib.adSkip) }
    var charging by remember { mutableStateOf(lib.chargingOnly) }
    // Re-read when Settings opens again after Android's prompt.
    val unrestricted = remember(lib.modelStatus, lib.adThrottled) { AdScan.unrestricted(ctx) }
    val modelStatus = lib.modelStatus
    var trainMsg by remember { mutableStateOf("") }
    var backupMsg by remember { mutableStateOf("") }
    var confirmRestore by remember { mutableStateOf<Uri?>(null) }
    val restorer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> confirmRestore = uri }
    confirmRestore?.let { uri ->
        AlertDialog(
            onDismissRequest = { confirmRestore = null },
            title = { Text("Restore this backup?") },
            text = { Text("It replaces the shows, queue and progress on this phone. Downloaded audio isn't in backups, so episodes will need downloading again.") },
            confirmButton = {
                TextButton({
                    confirmRestore = null
                    backupMsg = try {
                        "Restored ${Backup.restore(ctx, lib, uri)} shows"
                    } catch (ex: Exception) {
                        "Couldn't restore: ${ex.message}"
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton({ confirmRestore = null }) { Text("Cancel") } },
        )
    }
    val trainImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) trainMsg = try {
            val n = Training.import(ctx, lib, uri); "Imported training for $n show${if (n == 1) "" else "s"}"
        } catch (ex: Exception) {
            "Couldn't read that file: ${ex.message}"
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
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
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("Backup: your shows, queue, progress, settings, transcripts and ad training in one file (not the audio).",
                    style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({ runCatching { Backup.export(ctx, lib) }.onFailure { backupMsg = "Backup failed: ${it.message}" } }) {
                        Text("Back up")
                    }
                    TextButton({ restorer.launch(arrayOf("*/*")) }) { Text("Restore") }
                }
                if (backupMsg.isNotEmpty()) Text(backupMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("Finished downloads go into the queue at the")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(!queueTop, { queueTop = false }); Text("Bottom", Modifier.clickable { queueTop = false })
                    Spacer(Modifier.width(16.dp))
                    RadioButton(queueTop, { queueTop = true }); Text("Top", Modifier.clickable { queueTop = true })
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Find ads in downloads", Modifier.weight(1f))
                    Switch(ads, { ads = it })
                }
                Text("Transcribes downloaded episodes on your phone to find sponsor reads. Needs a one-time 57 MB download. English shows only.",
                    style = MaterialTheme.typography.bodySmall)
                if (modelStatus.isNotEmpty()) Text(modelStatus, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Only while charging", Modifier.weight(1f))
                    Switch(charging, { charging = it }, enabled = ads)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Skip found ads while playing", Modifier.weight(1f))
                    Switch(skipAds, { skipAds = it }, enabled = ads)
                }
                if (ads && !unrestricted) {
                    Text("Android slows ad finding to a crawl when the app is closed unless battery use is set to Unrestricted.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    TextButton({ AdScan.askUnrestricted(ctx) }) { Text("Allow background running") }
                }
                Spacer(Modifier.height(8.dp))
                Text("Ad training: what the ad finder learned from your edits, as a file you can back up or add to the app's repo.",
                    style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({ runCatching { Training.export(ctx, lib) }.onFailure { trainMsg = "Export failed: ${it.message}" } }) {
                        Text("Export")
                    }
                    TextButton({ trainImporter.launch(arrayOf("*/*")) }) { Text("Import") }
                }
                if (trainMsg.isNotEmpty()) Text(trainMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = {
            TextButton({
                lib.autoDownload = auto; lib.wifiOnly = wifi
                RefreshWorker.schedule(ctx, auto)
                lib.adSkip = skipAds; lib.chargingOnly = charging; lib.queueNewAtTop = queueTop
                if (ads != lib.adDetect) {
                    lib.adDetect = ads
                    if (ads) { AdScan.ensureModel(ctx, lib); AdScan.queueAll(ctx, lib); AdScan.askUnrestricted(ctx) }
                } else if (ads) AdScan.schedule(ctx, lib)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DownloadButton(lib: Library, e: Episode, state: DownloadState?) {
    val p = state?.fraction
    var confirm by remember(e.guid) { mutableStateOf(false) }
    if (confirm) {
        val downloading = e.localPath.isEmpty()
        val mb = if (downloading) 0L else File(e.localPath).length() / 1_048_576
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (downloading) "Cancel this download?" else "Delete this download?") },
            text = {
                Text(
                    (if (downloading) e.title else "${e.title}\n\nFrees $mb MB and takes it out of the queue.") +
                        if (e.adStatus == "done") " The transcript and ad cuts are kept." else ""
                )
            },
            confirmButton = {
                TextButton({ confirm = false; lib.deleteDownload(e.guid) }) { Text(if (downloading) "Cancel download" else "Delete") }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("Keep") } },
        )
    }
    when {
        e.localPath.isNotEmpty() -> IconButton({ confirm = true }) {
            Icon(Icons.Default.Delete, "Delete download")
        }
        e.downloadId >= 0 -> IconButton({ confirm = true }) {
            if (p != null && p > 0f) CircularProgressIndicator({ p }, Modifier.size(22.dp), strokeWidth = 2.dp)
            else CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        else -> IconButton({ lib.download(e.guid) }) { Icon(Icons.Default.Download, "Download") }
    }
}

private fun meta(e: Episode): String {
    val parts = mutableListOf<String>()
    if (e.published > 0) parts += DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.published))
    if (e.lengthMs > 0) parts += fmt(e.lengthMs)
    if (e.played) parts += "Played"
    else if (e.positionMs > 0 && e.lengthMs > e.positionMs) parts += fmt(e.lengthMs - e.positionMs) + " left"
    return parts.joinToString(" · ")
}

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

@Composable
private fun Details(
    lib: Library, e: Episode, progress: Map<String, DownloadState>,
    onPlay: (Episode) -> Unit, onPlayAt: (Episode, Long) -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var transcript by remember(e.guid) { mutableStateOf<Transcript?>(null) }
    LaunchedEffect(e.guid, e.adStatus, e.adCount, e.adCutMs, lib.adProgress[e.guid]) {
        transcript = withContext(Dispatchers.IO) { AdStore.load(ctx, e.guid) }
    }
    var editing by remember(e.guid) { mutableStateOf(false) }
    var selA by remember(e.guid) { mutableStateOf<Int?>(null) }
    var selB by remember(e.guid) { mutableStateOf<Int?>(null) }
    val p = lib.podcast(e.feedUrl)
    val sel: IntRange? = selA?.let { a -> val b = selB ?: a; minOf(a, b)..maxOf(a, b) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), state = listState, contentPadding = PaddingValues(top = 16.dp, bottom = if (editing) 140.dp else 16.dp)) {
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
                TextButton({ if (e.played) lib.update(e.guid) { it.copy(played = false, positionMs = 0) } else lib.markFinished(e.guid) }) {
                    Text(if (e.played) "Mark unplayed" else "Mark played")
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(e.description, style = MaterialTheme.typography.bodyMedium)
            if ((e.localPath.isNotEmpty() || e.adStatus == "done") && lib.adDetect) {
                Spacer(Modifier.height(20.dp))
                Text("Transcript and ads", style = MaterialTheme.typography.titleMedium)
                val label = adLabel(lib, e)
                if (label.isNotEmpty()) Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                if (e.adStatus == "scanning" || e.guid in lib.nowRequested) {
                    val f = lib.adProgress[e.guid]
                    Spacer(Modifier.height(6.dp))
                    if (f != null && f > 0f) LinearProgressIndicator({ f }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                }
                if (e.adStatus != "done" && e.adStatus != "scanning") {
                    if (e.guid !in lib.nowRequested) OutlinedButton({ AdScan.runNow(ctx, lib, e.guid) }) {
                        Text(if (e.adStatus == "failed") "Try again" else "Find ads now")
                    }
                }
                if (transcript?.complete == true && !editing && e.localPath.isNotEmpty()) {
                    var confirmRedo by remember { mutableStateOf(false) }
                    TextButton({ confirmRedo = true }) { Text("Redo transcript") }
                    if (confirmRedo) AlertDialog(
                        onDismissRequest = { confirmRedo = false },
                        title = { Text("Redo the transcript?") },
                        text = { Text("Transcribes the episode again with the latest fixes and finds ads from scratch. Your hand edits to this episode's cuts are lost, but what the show learned from them is kept.") },
                        confirmButton = { TextButton({ confirmRedo = false; lib.redoTranscript(e.guid) }) { Text("Redo") } },
                        dismissButton = { TextButton({ confirmRedo = false }) { Text("Cancel") } },
                    )
                }
                if (transcript?.complete == true) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (editing) Text("Tap the first and last line of a section, then choose Ad or Not an ad. Your edits teach the ad finder for this show.",
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        else Spacer(Modifier.weight(1f))
                        TextButton({ editing = !editing; selA = null; selB = null }) {
                            Icon(if (editing) Icons.Default.Check else Icons.Default.Edit, null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (editing) "Done" else "Edit ad cuts")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        val t = transcript
        if (t != null) {
            val ads = t.ads
            items(t.segments.size) { i ->
                val seg = t.segments[i]
                val ad = ads.firstOrNull { seg.t0 < it.end && seg.t1 > it.start }
                val firstOfAd = ad != null && (i == 0 || t.segments[i - 1].let { p -> !(p.t0 < ad.end && p.t1 > ad.start) })
                if (firstOfAd && ad != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp)
                            .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.25f), RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Ad cut · ${fmt(ad.start)}–${fmt(ad.end)} · ${ad.reason}", Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        if (!editing) TextButton({ lib.notAnAd(e.guid, ad) }) { Text("Not an ad") }
                    }
                }
                val selected = sel != null && i in sel
                Row(
                    Modifier.fillMaxWidth()
                        .then(
                            when {
                                selected -> Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f))
                                ad != null -> Modifier.background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f))
                                else -> Modifier
                            }
                        )
                        .clickable {
                            if (!editing) onPlayAt(e, seg.t0)
                            else if (selA == null || selB != null) { selA = i; selB = null }
                            else selB = i
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(fmt(seg.t0), Modifier.width(56.dp), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary)
                    Text(seg.text, style = MaterialTheme.typography.bodyMedium,
                        color = if (ad != null) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f) else Color.Unspecified)
                }
            }
            if (!t.complete) item {
                Text("Transcribing… ${fmt(t.doneMs)} done so far", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val t = transcript
    if (editing && t != null) Surface(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth(), tonalElevation = 8.dp, shadowElevation = 8.dp,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            // List item 0 is the episode header, so transcript line i is item i + 1.
            val adItems = t.ads.mapNotNull { ad -> t.segments.indexOfFirst { it.t1 > ad.start }.takeIf { it >= 0 }?.plus(1) }.distinct()
            fun go(item: Int) = scope.launch { listState.animateScrollToItem(item.coerceAtLeast(0)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ go(1) }) { Icon(Icons.Default.VerticalAlignTop, "Top of transcript") }
                IconButton({
                    adItems.lastOrNull { it < listState.firstVisibleItemIndex }?.let { go(it) }
                }, enabled = adItems.any { it < listState.firstVisibleItemIndex }) {
                    Icon(Icons.Default.KeyboardArrowUp, "Previous ad cut")
                }
                Text(if (adItems.isEmpty()) "No ad cuts" else "Ad cuts", style = MaterialTheme.typography.labelMedium)
                IconButton({
                    adItems.firstOrNull { it > listState.firstVisibleItemIndex }?.let { go(it) }
                }, enabled = adItems.any { it > listState.firstVisibleItemIndex }) {
                    Icon(Icons.Default.KeyboardArrowDown, "Next ad cut")
                }
                IconButton({ go(t.segments.size) }) { Icon(Icons.Default.VerticalAlignBottom, "End of transcript") }
            }
            if (sel == null || sel.last >= t.segments.size) {
                Text("Tap the first line of the section you want to change.", style = MaterialTheme.typography.bodyMedium)
            } else {
                val start = t.segments[sel.first].t0
                val end = t.segments[sel.last].t1
                Text(
                    (if (selB == null) "Now tap the last line · " else "") +
                        "${sel.last - sel.first + 1} line${if (sel.last > sel.first) "s" else ""} · ${fmt(start)}–${fmt(end)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ lib.editAds(e.guid, start, end, isAd = true); selA = null; selB = null }) { Text("Ad") }
                    OutlinedButton({ lib.editAds(e.guid, start, end, isAd = false); selA = null; selB = null }) { Text("Not an ad") }
                    TextButton({ selA = null; selB = null }) { Text("Clear") }
                }
            }
        }
    }
    }
}

private fun adLabel(lib: Library, e: Episode): String {
    if (e.localPath.isEmpty() && e.adStatus != "done" || !lib.adDetect) return ""
    return when (e.adStatus) {
        "queued" -> when {
            e.guid in lib.nowRequested && !lib.modelReady -> "Step 1 of 3: Getting speech model · " + lib.modelStatus
            e.guid in lib.nowRequested -> lib.adStep[e.guid] ?: "Starting…"
            lib.chargingOnly -> "Ads: will check next time you charge"
            else -> "Ads: waiting to check"
        }
        "scanning" -> (lib.adStep[e.guid] ?: "Finding ads…") +
            (if (lib.adThrottled) " · slowed by Android, allow background running in Settings" else "")
        "done" -> if (e.adCount == 0) "No ads found" else "${e.adCount} ad${if (e.adCount > 1) "s" else ""} cut · ${fmt(e.adCutMs)}"
        "failed" -> "Ad check failed" + (lib.adStep[e.guid]?.let { ": $it" } ?: "")
        else -> ""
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
private fun PlayerBar(lib: Library, c: MediaController?, transcriptShown: Boolean, onToggle: () -> Unit) {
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
    // The player only knows an MP3's length once it has read the whole file, so fall back to the measured
    // file length, then the feed's claim. Never show a length shorter than where we already are.
    val dur = (c.duration.takeIf { it > 0 } ?: e?.lengthMs ?: 0L).let { if (it in 1..pos) 0L else it }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val speeds = listOf(1f, 1.25f, 1.5f, 1.75f, 2f)
    val skip = lib.lastSkip?.takeIf { it.guid == item.mediaId && System.currentTimeMillis() - it.at < 10_000 }

    Column(
        Modifier.fillMaxWidth().pointerInput(transcriptShown) {
            // Drag up to show the transcript, down to hide it.
            detectVerticalDragGestures { _, d -> if (!transcriptShown && d < -25 || transcriptShown && d > 25) onToggle() }
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
    // A tab that grows out of the top of the player.
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        tonalElevation = 6.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 18.dp, top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (transcriptShown) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp, null, Modifier.size(20.dp))
            Spacer(Modifier.width(4.dp))
            Text(if (transcriptShown) "Hide transcript" else "Show transcript", style = MaterialTheme.typography.labelLarge)
        }
    }
    Surface(tonalElevation = 6.dp) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            if (skip != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Skipped ad (${fmt(skip.ad.end - skip.ad.start)})", Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)
                TextButton({
                    lib.allowAd(skip.guid, skip.ad.start)
                    lib.lastSkip = null
                    c.seekTo(skip.ad.start)
                }) { Text("Undo") }
            }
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
            } else Text(fmt(pos), Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelSmall)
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

