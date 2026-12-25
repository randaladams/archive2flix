package com.randaladams.archive2flix

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                App(incoming.value) { incoming.value = null }
            }
        }
    }

    /** Text or a link shared from another app (Chrome's Share menu) or opened with this app. */
    private val incoming = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        if (!text.isNullOrBlank()) incoming.value = text
    }
}

private enum class Tab(val label: String) { Search("Search"), Downloads("Downloads"), Settings("Settings") }

/** Search state lives above the screens so it survives opening a movie and coming back. */
private class SearchState {
    var query by mutableStateOf("")
    val results = mutableStateListOf<ArchiveResult>()
    var page by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var endReached by mutableStateOf(false)
    var scope by mutableStateOf(SearchScope.All)
    var sort by mutableStateOf(SearchSort.Views)
    /** Kept here (not inside the screen) so the list stays where you left it after opening a movie. */
    val listState = LazyListState()
    /** Set when results come from an archive.org search link instead of the search box. */
    var link by mutableStateOf<LinkTarget.Search?>(null)
    /** Asks the Search screen to run a fresh search (used when a link arrives). */
    var loadRequested by mutableStateOf(false)
}

@Composable
private fun App(incoming: String?, onIncomingHandled: () -> Unit) {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    var tab by rememberSaveable { mutableStateOf(Tab.Search) }
    var selected by remember { mutableStateOf<ArchiveResult?>(null) }
    val search = remember { SearchState().apply { scope = settings.searchScope; sort = settings.searchSort } }

    fun runLinkSearch(t: LinkTarget.Search) {
        selected = null
        tab = Tab.Search
        search.link = t
        search.query = t.label
        search.loadRequested = true
    }

    /** Handles a shared, pasted or opened link. Plain text (no link) becomes a normal search. */
    fun openLink(text: String) {
        when (val t = ArchiveLinks.parse(text)) {
            is LinkTarget.Item -> {
                tab = Tab.Search
                selected = ArchiveResult(id = t.id, title = t.id, year = null, description = "", downloads = 0)
            }
            is LinkTarget.Search -> runLinkSearch(t)
            is LinkTarget.NotArchive ->
                Toast.makeText(ctx, "That link isn't an archive.org page.", Toast.LENGTH_LONG).show()
            null -> {
                selected = null
                tab = Tab.Search
                search.link = null
                search.query = text.trim().take(200)
                search.loadRequested = true
            }
        }
    }

    LaunchedEffect(incoming) {
        if (incoming != null) {
            openLink(incoming)
            onIncomingHandled()
        }
    }

    AskForNotifications()

    Scaffold(
        bottomBar = {
            if (selected == null) {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = {
                                Icon(
                                    when (t) {
                                        Tab.Search -> Icons.Filled.Search
                                        Tab.Downloads -> Icons.AutoMirrored.Filled.List
                                        Tab.Settings -> Icons.Filled.Settings
                                    },
                                    contentDescription = null,
                                )
                            },
                            label = { Text(t.label) },
                        )
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            val sel = selected
            if (sel != null) {
                BackHandler { selected = null }
                DetailScreen(sel, settings, onBack = { selected = null }, onQueued = {
                    selected = null
                    tab = Tab.Downloads
                }, onBrowse = { runLinkSearch(it) })
            } else {
                when (tab) {
                    Tab.Search -> SearchScreen(search, settings, onLink = { openLink(it) }) { selected = it }
                    Tab.Downloads -> DownloadsScreen(settings)
                    Tab.Settings -> SettingsScreen(settings)
                }
            }
        }
    }
}

@Composable
private fun AskForNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

// ---------------------------------------------------------------- Search

@Composable
private fun SearchScreen(
    st: SearchState,
    settings: Settings,
    onLink: (String) -> Unit,
    onOpen: (ArchiveResult) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    fun load(reset: Boolean) {
        if (st.loading) return
        st.loading = true
        st.error = null
        val page = if (reset) 1 else st.page + 1
        scope.launch {
            try {
                val link = st.link
                val r = withContext(Dispatchers.IO) {
                    if (link != null) ArchiveApi.searchRaw(link.query, link.apiSort, page)
                    else ArchiveApi.search(st.query, st.scope, st.sort, page)
                }
                if (reset) {
                    st.results.clear()
                    st.listState.scrollToItem(0)
                }
                val seen = st.results.map { it.id }.toHashSet()
                st.results.addAll(r.filter { seen.add(it.id) })
                st.page = page
                st.endReached = r.size < ArchiveApi.PAGE_SIZE
            } catch (e: Exception) {
                st.error = "Search failed: ${e.message ?: e}"
            } finally {
                st.loading = false
            }
        }
    }

    LaunchedEffect(Unit) { if (st.results.isEmpty() && st.page == 0 && !st.loadRequested) load(true) }
    LaunchedEffect(st.loadRequested) {
        if (st.loadRequested) {
            st.loadRequested = false
            st.loading = false
            load(true)
        }
    }

    /** Search box submit: a pasted link is opened, anything else is a normal search. */
    fun submit() {
        val text = st.query.trim()
        if (ArchiveLinks.containsUrl(text)) {
            onLink(text)
        } else {
            st.link = null
            load(true)
        }
    }

    fun pasteLink() {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
        if (text.isNullOrBlank()) {
            Toast.makeText(ctx, "Copy an archive.org link first, then tap Paste link.", Toast.LENGTH_LONG).show()
        } else {
            onLink(text)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            OutlinedTextField(
                value = st.query,
                onValueChange = { st.query = it },
                singleLine = true,
                placeholder = { Text("Search, or paste an archive.org link") },
                trailingIcon = {
                    if (st.query.isNotEmpty() || st.link != null) {
                        IconButton(onClick = {
                            st.query = ""
                            // Leaving a link search goes back to the normal list.
                            if (st.link != null) {
                                st.link = null
                                load(true)
                            }
                        }) { Icon(Icons.Filled.Clear, contentDescription = "Clear search") }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { submit() }) { Icon(Icons.Filled.Search, contentDescription = "Search") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { pasteLink() }) { Text("Paste link") }
            Spacer(Modifier.width(8.dp))
            Text(
                "Or share any archive.org page from Chrome to archive2flix.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
        }
        st.link?.let { link ->
            Card(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text("Results from your archive.org link", style = MaterialTheme.typography.labelLarge)
                        Text(link.query, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = {
                        st.link = null
                        st.query = ""
                        load(true)
                    }) { Text("Clear") }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchScope.entries.forEach { sc ->
                FilterChip(
                    selected = st.scope == sc,
                    onClick = {
                        if (st.scope != sc || st.link != null) {
                            st.scope = sc
                            settings.searchScope = sc
                            if (st.link != null) { st.link = null; st.query = "" }
                            load(true)
                        }
                    },
                    label = { Text(sc.label) },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Sort:", style = MaterialTheme.typography.labelLarge)
            SearchSort.entries.forEach { so ->
                FilterChip(
                    selected = st.sort == so,
                    onClick = {
                        if (st.sort != so) {
                            st.sort = so
                            settings.searchSort = so
                            st.link = st.link?.copy(apiSort = so.apiSort)
                            load(true)
                        }
                    },
                    label = { Text(so.label) },
                )
            }
        }
        st.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(4.dp)) }
        TextButton(onClick = { openInBrowser(ctx, st.link?.url ?: ArchiveApi.searchPageUrl(st.query, st.scope, st.sort)) }) {
            Text(if (st.query.isBlank()) "Browse movies on archive.org ↗" else "Open this search on archive.org ↗")
        }
        LazyColumn(Modifier.fillMaxSize(), state = st.listState) {
            items(st.results, key = { it.id }) { r -> ResultRow(r) { onOpen(r) } }
            item {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    when {
                        st.loading -> CircularProgressIndicator()
                        st.results.isEmpty() && st.page > 0 -> Text("No playable movies found. Try other words.")
                        !st.endReached && st.results.isNotEmpty() -> TextButton(onClick = { load(false) }) { Text("Load more") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultRow(r: ArchiveResult, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        AsyncImage(
            model = r.thumbUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(width = 64.dp, height = 90.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(r.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(r.year?.toString(), "${"%,d".format(r.downloads)} views").joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            if (r.description.isNotBlank()) {
                Text(r.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---------------------------------------------------------------- Detail

@Composable
private fun DetailScreen(
    r: ArchiveResult,
    settings: Settings,
    onBack: () -> Unit,
    onQueued: () -> Unit,
    onBrowse: (LinkTarget.Search) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val tmdbKey = settings.tmdbKey

    var item by remember { mutableStateOf<ArchiveItem?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<ArchiveFile?>(null) }
    var title by remember { mutableStateOf(cleanTitle(r.title)) }
    var yearText by remember { mutableStateOf(r.year?.toString() ?: "") }
    var matches by remember { mutableStateOf<List<TmdbMatch>>(emptyList()) }
    var match by remember { mutableStateOf<TmdbMatch?>(null) }
    var tmdbMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val already = remember(r.id) { JobStore.all(ctx).any { it.archiveId == r.id } }
    var previewing by remember { mutableStateOf<ArchiveFile?>(null) }

    fun tmdbSearch() {
        if (tmdbKey.isBlank() || title.isBlank()) return
        tmdbMsg = "Looking up TMDB…"
        scope.launch {
            try {
                val m = withContext(Dispatchers.IO) { TmdbApi(tmdbKey).search(title.trim(), yearText.toIntOrNull()) }
                matches = m
                match = m.firstOrNull()
                tmdbMsg = if (m.isEmpty()) "No TMDB match. archive.org details and thumbnail will be used." else null
            } catch (e: HttpError) {
                tmdbMsg = if (e.code == 401) "TMDB rejected your key. Check it in Settings." else "TMDB error: ${e.message}"
            } catch (e: Exception) {
                tmdbMsg = "TMDB error: ${e.message}"
            }
        }
    }

    LaunchedEffect(r.id) {
        try {
            val loaded = withContext(Dispatchers.IO) { ArchiveApi.item(r.id) }
            item = loaded
            chosen = loaded.playable.firstOrNull()
            title = cleanTitle(loaded.title)
            loaded.year?.let { y -> yearText = y.toString() }
            tmdbSearch()
        } catch (e: Exception) {
            error = "Couldn't load details: ${e.message ?: e}"
        }
    }

    previewing?.let { f ->
        BackHandler { previewing = null }
        PreviewScreen(item?.title ?: r.title, ArchiveApi.downloadUrl(r.id, f.name)) { previewing = null }
        return
    }

    val finalTitle = match?.title ?: title.trim()
    val finalYear = match?.year ?: yearText.toIntOrNull()
    val baseName = kodiBaseName(finalTitle, finalYear)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp).imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Text(item?.title ?: r.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val itm = item
        if (itm == null) {
            if (error == null) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }

        TextButton(onClick = { openInBrowser(ctx, itm.detailsUrl) }) {
            Text("Open on archive.org ↗")
        }

        // A collection page (e.g. a channel or series) holds other items rather than videos.
        if (itm.mediatype == "collection") {
            Text("This is a collection, not a single video.", style = MaterialTheme.typography.bodyMedium)
            Button(
                onClick = {
                    onBrowse(LinkTarget.Search(
                        query = "collection:\"${itm.id}\" AND mediatype:movies",
                        apiSort = settings.searchSort.apiSort ?: "downloads desc",
                        label = itm.title,
                        url = itm.detailsUrl,
                    ))
                },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) { Text("Show the videos in this collection") }
            return@Column
        }

        Row(Modifier.padding(vertical = 8.dp)) {
            AsyncImage(
                model = match?.posterThumb ?: r.thumbUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 110.dp, height = 160.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    listOfNotNull(itm.year?.toString(), itm.runtimeMinutes?.let { m -> "$m min" }).joinToString(" · "),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    match?.overview?.takeIf { o -> o.isNotBlank() } ?: itm.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 9,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        SectionTitle("Video file")
        Text("Tap Preview to stream it first and make sure it's the right movie.", style = MaterialTheme.typography.bodySmall)
        if (itm.playable.isEmpty()) {
            Text("This item has no MP4/H.264 file, so your Firestick app might not play it.", color = MaterialTheme.colorScheme.error)
        } else {
            val multi = itm.groups.size > 1
            if (multi) {
                Text(
                    "This item holds ${itm.groups.size} different videos (parts or episodes). Pick one, and give it " +
                        "its own title below (e.g. add \"Part 2\") so downloads don't overwrite each other.",
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            itm.groups.forEachIndexed { gi, g ->
                if (multi) {
                    Text(
                        "${gi + 1}. ${g.label}" + (g.lengthSec?.let { " · ${formatDuration(it)}" } ?: ""),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                g.files.forEach { f ->
                    FileRow(f, selected = chosen == f, onSelect = { chosen = f }, onPreview = { chosen = f; previewing = f })
                }
            }
        }

        SectionTitle("Name, artwork & details")
        Text(
            "Edit the title or year if TMDB found the wrong movie, then tap Search TMDB.",
            style = MaterialTheme.typography.bodySmall,
        )
        // Wraps onto several lines so the whole title is visible and easy to edit.
        OutlinedTextField(
            value = title,
            onValueChange = { v -> title = v.replace("\n", " ") },
            label = { Text("Title") },
            singleLine = false,
            minLines = 2,
            maxLines = 5,
            textStyle = MaterialTheme.typography.titleMedium,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { tmdbSearch() }),
            trailingIcon = {
                if (title.isNotEmpty()) {
                    IconButton(onClick = { title = "" }) { Icon(Icons.Filled.Clear, contentDescription = "Clear title") }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                yearText, { v -> yearText = v.filter { c -> c.isDigit() }.take(4) },
                label = { Text("Year") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { tmdbSearch() }),
                trailingIcon = {
                    if (yearText.isNotEmpty()) {
                        IconButton(onClick = { yearText = "" }) { Icon(Icons.Filled.Clear, contentDescription = "Clear year") }
                    }
                },
                modifier = Modifier.width(130.dp),
            )
            if (tmdbKey.isNotBlank()) {
                Button(onClick = { tmdbSearch() }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Search, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Search TMDB")
                }
            }
        }
        TextButton(onClick = { title = cleanTitle(itm.title); yearText = itm.year?.toString() ?: "" }) {
            Text("Reset to archive.org title")
        }
        if (tmdbKey.isBlank()) {
            Text(
                "Add a free TMDB key in Settings to get real posters, fan art and full movie details.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp),
            )
        }
        tmdbMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        matches.forEach { m ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = match == m, onClick = { match = m }).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = match == m, onClick = { match = m })
                AsyncImage(model = m.posterThumb, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.size(width = 46.dp, height = 69.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("${m.title} (${m.year ?: "?"})", fontWeight = FontWeight.SemiBold)
                    Text(m.overview, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (matches.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().selectable(selected = match == null, onClick = { match = null }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = match == null, onClick = { match = null })
                Text("None of these. Use archive.org info.")
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 10.dp))
        Text("Saved on the NAS as:", style = MaterialTheme.typography.labelLarge)
        Text("${settings.smbPath.trim('/', '\\').ifBlank { "(share root)" }}/$baseName/", fontWeight = FontWeight.SemiBold)
        Text(
            "$baseName.${chosen?.extension ?: "mp4"}\n$baseName.nfo\n$baseName-poster.jpg" +
                if (match != null) "\n$baseName-fanart.jpg" else "",
            style = MaterialTheme.typography.bodySmall,
        )
        NasSpaceLabel(settings, needBytes = chosen?.size ?: 0L, modifier = Modifier.padding(top = 6.dp))
        if (already) Text("You've already queued this one.", color = MaterialTheme.colorScheme.tertiary)

        Button(
            enabled = chosen != null && !busy && finalTitle.isNotBlank(),
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            onClick = {
                busy = true
                scope.launch {
                    try {
                        val job = withContext(Dispatchers.IO) {
                            JobStore.create(ctx, itm, chosen!!, title, yearText.toIntOrNull(), match, tmdbKey)
                        }
                        Transfers.start(ctx, job, settings)
                        Toast.makeText(ctx, "Queued ${job.baseName}", Toast.LENGTH_SHORT).show()
                        onQueued()
                    } catch (e: Exception) {
                        error = "Couldn't queue it: ${e.message ?: e}"
                        busy = false
                    }
                }
            },
        ) { Text(if (busy) "Preparing…" else "Download & send to NAS") }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun FileRow(f: ArchiveFile, selected: Boolean, onSelect: () -> Unit, onPreview: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onSelect).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Text(listOfNotNull(f.format, f.resolutionLabel).joinToString(" · "), fontWeight = FontWeight.Medium)
            Text(
                listOfNotNull(
                    f.sizeLabel,
                    f.durationLabel,
                    f.bitrateLabel,
                    if (f.isOriginal) "uploader's original" else "archive.org copy",
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                f.name.substringAfterLast('/'),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onPreview) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null)
            Text("Preview")
        }
    }
}

/** "NAS: 1.2 TB free of 3.6 TB" — or the last known value when you're away from home. */
@Composable
private fun NasSpaceLabel(
    settings: Settings,
    modifier: Modifier = Modifier,
    needBytes: Long = 0L,
    refreshKey: Any? = Unit,
) {
    if (!settings.nasConfigured) return
    var state by remember { mutableStateOf<NasSpace?>(null) }
    LaunchedEffect(refreshKey) { state = withContext(Dispatchers.IO) { Nas.checkSpace(settings) } }

    val (text, free) = when (val s = state) {
        null -> "Checking NAS free space…" to null
        NasSpace.NotSetUp -> "NAS not set up" to null
        is NasSpace.Ok -> "NAS: ${formatBytes(s.free)} free of ${formatBytes(s.total)}" to s.free
        is NasSpace.Away ->
            if (s.lastFree != null) {
                val ago = DateUtils.getRelativeTimeSpanString(s.lastCheckedAt).toString().lowercase()
                "NAS not reachable. ${formatBytes(s.lastFree)} free when last checked ($ago)" to s.lastFree
            } else {
                "NAS not reachable right now" to null
            }
        is NasSpace.Failed -> "NAS: ${s.message}" to null
    }
    Column(modifier) {
        Text(text, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        if (free != null && needBytes > 0 && free < needBytes) {
            Text("Not enough free space on the NAS for this file.", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun openInBrowser(ctx: android.content.Context, url: String) {
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(ctx, "No web browser found", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
}

// ---------------------------------------------------------------- Downloads

private data class JobStatus(
    val label: String,
    val progress: Float? = null,
    val running: Boolean = false,
    val canCancel: Boolean = false,
    val canRetry: Boolean = false,
    val canCopyNow: Boolean = false,
    val canRemove: Boolean = false,
)

private fun statusOf(ctx: android.content.Context, job: MovieJob, infos: List<WorkInfo>): JobStatus {
    val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
    if (running != null) {
        val done = running.progress.getLong(Transfers.KEY_DONE, 0)
        val total = running.progress.getLong(Transfers.KEY_TOTAL, 0)
        val stage = if (Transfers.STAGE_COPY in running.tags) "Copying to NAS" else "Downloading"
        val amount = if (total > 0) " · ${formatBytes(done)} of ${formatBytes(total)}" else ""
        return JobStatus("$stage$amount", if (total > 0) done.toFloat() / total else null, running = true, canCancel = true)
    }
    if (JobStore.isCopied(ctx, job.jobId)) return JobStatus("On your NAS ✓", canRemove = true)

    val note = JobStore.note(ctx, job.jobId)
    val pending = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    if (pending) {
        return if (JobStore.videoReady(ctx, job)) {
            JobStatus(note ?: "Downloaded. Will copy when you're on home Wi-Fi.", canCopyNow = true, canCancel = true)
        } else {
            JobStatus(note ?: "Queued, waiting for a network connection.", canCancel = true)
        }
    }
    infos.firstOrNull { it.state == WorkInfo.State.FAILED }?.let {
        return JobStatus("Failed: ${it.outputData.getString(Transfers.KEY_ERROR) ?: "unknown error"}", canRetry = true, canRemove = true)
    }
    if (infos.any { it.state == WorkInfo.State.CANCELLED }) return JobStatus("Cancelled", canRetry = true, canRemove = true)
    return if (JobStore.videoReady(ctx, job)) JobStatus("Downloaded, not copied yet", canRetry = true, canRemove = true)
    else JobStatus("Not started", canRetry = true, canRemove = true)
}

@Composable
private fun DownloadsScreen(settings: Settings) {
    val ctx = LocalContext.current
    val wm = remember { WorkManager.getInstance(ctx) }
    val infos by wm.getWorkInfosByTagFlow(Transfers.TAG).collectAsState(initial = emptyList())
    var refresh by remember { mutableIntStateOf(0) }
    val jobs = remember(infos, refresh) { JobStore.all(ctx) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                JobStore.clearCopied(ctx)
                wm.pruneWork()
                refresh++
            }) { Text("Clear finished") }
        }
        if (!settings.nasConfigured) {
            Text("Set up your NAS in Settings so finished movies can be copied.", color = MaterialTheme.colorScheme.error)
        } else {
            val copiedCount = jobs.count { JobStore.isCopied(ctx, it.jobId) }
            NasSpaceLabel(settings, refreshKey = copiedCount to refresh)
        }
        if (jobs.isEmpty()) {
            Text("Nothing here yet. Find a movie in Search.", modifier = Modifier.padding(top = 24.dp))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            items(jobs, key = { it.jobId }) { job ->
                val st = statusOf(ctx, job, infos.filter { Transfers.jobTag(job.jobId) in it.tags })
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(job.baseName, style = MaterialTheme.typography.titleMedium)
                        Text(st.label, style = MaterialTheme.typography.bodySmall)
                        if (st.running) {
                            val p = st.progress
                            if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                        }
                        Row {
                            if (st.canCopyNow) TextButton(onClick = { Transfers.copyNow(ctx, job.jobId) }) { Text("Copy now") }
                            if (st.canRetry) TextButton(onClick = { Transfers.retry(ctx, job, settings); refresh++ }) { Text("Retry") }
                            if (st.canCancel) TextButton(onClick = { Transfers.cancel(ctx, job.jobId) }) { Text("Cancel") }
                            if (st.canRemove) TextButton(onClick = { JobStore.remove(ctx, job); refresh++ }) { Text("Remove") }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Settings

@Composable
private fun SettingsScreen(s: Settings) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(s.smbHost) }
    var share by remember { mutableStateOf(s.smbShare) }
    var path by remember { mutableStateOf(s.smbPath) }
    var user by remember { mutableStateOf(s.smbUser) }
    var pass by remember { mutableStateOf(s.smbPass) }
    var domain by remember { mutableStateOf(s.smbDomain) }
    var tmdb by remember { mutableStateOf(s.tmdbKey) }
    var wifiOnly by remember { mutableStateOf(s.wifiOnlyDownloads) }
    var deleteLocal by remember { mutableStateOf(s.deleteLocalAfterCopy) }
    var msg by remember { mutableStateOf<String?>(null) }

    fun save() {
        s.smbHost = host; s.smbShare = share; s.smbPath = path; s.smbUser = user
        s.smbPass = pass; s.smbDomain = domain; s.tmdbKey = tmdb
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp).imePadding()) {
        Text("NAS (SMB share on your Pi)", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(host, { host = it }, label = { Text("NAS address, e.g. 192.168.1.50") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(share, { share = it }, label = { Text("Share name, e.g. media") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(path, { path = it }, label = { Text("Folder inside the share, e.g. Movies") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(user, { user = it }, label = { Text("Username (blank for guest)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            pass, { pass = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(domain, { domain = it }, label = { Text("Workgroup (usually leave blank)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { save(); msg = "Saved" }) { Text("Save") }
            OutlinedButton(onClick = {
                save()
                msg = "Testing…"
                scope.launch { msg = withContext(Dispatchers.IO) { Nas.test(s) } }
            }) { Text("Test connection") }
        }
        msg?.let { Text(it) }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text("TMDB (posters, fan art, cast, plot)", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(tmdb, { tmdb = it }, label = { Text("TMDB API key or read access token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Text(
            "Free: sign up at themoviedb.org, then Settings → API. Without a key the app uses archive.org's details and thumbnail.",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = { save(); msg = "Saved" }, modifier = Modifier.padding(top = 6.dp)) { Text("Save") }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        SwitchRow("Download only on Wi-Fi", wifiOnly) { wifiOnly = it; s.wifiOnlyDownloads = it }
        SwitchRow("Delete from phone after copying to NAS", deleteLocal) { deleteLocal = it; s.deleteLocalAfterCopy = it }

        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        Text(
            "Tip: in Android Settings → Apps → archive2flix → Battery, choose \"Unrestricted\" so Samsung doesn't pause long downloads.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text("Version ${BuildConfigInfo.versionName(LocalContext.current)}", style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private object BuildConfigInfo {
    fun versionName(ctx: android.content.Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
}
