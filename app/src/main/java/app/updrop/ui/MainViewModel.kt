package app.updrop.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.updrop.data.DeviceInfo
import app.updrop.data.Installed
import app.updrop.data.PageInfo
import app.updrop.data.SearchHit
import app.updrop.install.Installer
import app.updrop.install.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import app.updrop.data.Repo
import app.updrop.data.Settings
import app.updrop.data.TrackedApp
import app.updrop.data.Versions
import app.updrop.work.CheckWorker
import app.updrop.work.AppUpdate
import app.updrop.work.Downloads
import app.updrop.work.SelfUpdate
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class SearchState(
    val query: String = "",
    val hits: List<SearchHit> = emptyList(),
    val loading: Boolean = false,
    val searched: Boolean = false,
    val error: String? = null,
    val page: Int = 1,
    val hasMore: Boolean = false,
    val generation: Int = 0,
)

data class Peek(val hit: SearchHit, val info: PageInfo? = null, val error: String? = null, val adding: Boolean = false)

enum class Status { UPDATE, NEW_BUILD, CURRENT, NOT_INSTALLED, ERROR }

fun statusOf(app: TrackedApp, installed: Installed?): Status = when {
    app.lastError != null && app.variants.isEmpty() -> Status.ERROR
    installed != null && Versions.compare(app.latestVersion, installed.versionName) > 0 -> Status.UPDATE
    app.hasUnseen -> Status.NEW_BUILD
    installed == null -> Status.NOT_INSTALLED
    else -> Status.CURRENT
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val repo = Repo.get(app)
    val apps: StateFlow<List<TrackedApp>> = repo.apps
    val settings: StateFlow<Settings> = repo.settings

    private val _installed = MutableStateFlow<Map<String, Installed?>>(emptyMap())
    val installed = _installed.asStateFlow()

    private val _checking = MutableStateFlow<Set<String>>(emptySet())
    val checking = _checking.asStateFlow()

    /** Bumped when a manual check finds a new build: drives the burst effect. */
    private val _burst = MutableStateFlow(0)
    val burst = _burst.asStateFlow()

    private val _open = MutableStateFlow<String?>(null)
    val open = _open.asStateFlow()

    // ── search ──
    private val _searching = MutableStateFlow(false)
    val searching = _searching.asStateFlow()
    private val _search = MutableStateFlow(SearchState())
    val search = _search.asStateFlow()
    private val _peek = MutableStateFlow<Peek?>(null)
    val peek = _peek.asStateFlow()
    private var searchJob: Job? = null
    private var peekJob: Job? = null

    fun openSearch() { _searching.value = true }
    fun closeSearch() { _searching.value = false; closePeek() }

    /** Searches a moment after typing stops. */
    fun typeQuery(q: String) {
        _search.value = _search.value.copy(query = q)
        searchJob?.cancel()
        if (q.trim().length < 2) {
            _search.value = SearchState(query = q, generation = _search.value.generation)
            return
        }
        searchJob = viewModelScope.launch { delay(650); fetchHits(q.trim(), 1) }
    }

    fun runSearch() {
        val q = _search.value.query.trim()
        if (q.isEmpty()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch { fetchHits(q, 1) }
    }

    fun loadMore() {
        val s = _search.value
        if (s.loading || !s.hasMore) return
        searchJob = viewModelScope.launch { fetchHits(s.query.trim(), s.page + 1) }
    }

    private suspend fun fetchHits(q: String, page: Int) {
        _search.value = _search.value.copy(loading = true, error = null)
        try {
            val hits = repo.search(q, page)
            val old = if (page == 1) emptyList() else _search.value.hits
            val merged = (old + hits).distinctBy { it.url }
            _search.value = _search.value.copy(
                hits = merged, loading = false, searched = true, page = page,
                hasMore = hits.size >= 20 && merged.size > old.size && page < 8,
                generation = if (page == 1) _search.value.generation + 1 else _search.value.generation,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _search.value = _search.value.copy(loading = false, searched = true, hasMore = false, error = e.message ?: "Network error")
        }
    }

    fun peek(hit: SearchHit) {
        _peek.value = Peek(hit)
        peekJob?.cancel()
        peekJob = viewModelScope.launch {
            try {
                val info = repo.fetch(hit.url)
                _peek.value = _peek.value?.copy(info = info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _peek.value = _peek.value?.copy(error = "Couldn't read this page: ${e.message}")
            }
        }
    }

    fun closePeek() { peekJob?.cancel(); _peek.value = null }

    fun watchPeeked() {
        val p = _peek.value ?: return
        if (p.adding) return
        _peek.value = p.copy(adding = true)
        add(p.hit.url) { err ->
            if (err == null) _peek.value = null
            else _peek.value = _peek.value?.copy(adding = false, error = err)
        }
    }

    /** Newer Updrop release on GitHub, if any. */
    private val _selfUpdate = MutableStateFlow<AppUpdate?>(null)
    val selfUpdate = _selfUpdate.asStateFlow()
    /** null = idle, 0..1 = downloading Updrop's update. */
    private val _selfProgress = MutableStateFlow<Float?>(null)
    val selfProgress = _selfProgress.asStateFlow()
    private val _selfError = MutableStateFlow<String?>(null)
    val selfError = _selfError.asStateFlow()
    private var downloadedSelf: java.io.File? = null

    fun checkSelf() {
        viewModelScope.launch {
            try { _selfUpdate.value = SelfUpdate.check() } catch (_: Exception) { /* offline: try again later */ }
        }
    }

    fun installSelf(ctx: android.content.Context) {
        val u = _selfUpdate.value ?: return
        if (_selfProgress.value != null) return
        downloadedSelf?.takeIf { it.exists() && it.name.contains(u.version) }?.let { Installer.install(ctx, Source.Path(it), it.name); return }
        _selfError.value = null
        _selfProgress.value = 0f
        viewModelScope.launch {
            try {
                val f = SelfUpdate.download(ctx, u) { p -> _selfProgress.value = p }
                downloadedSelf = f
                _selfProgress.value = null
                Installer.install(ctx, Source.Path(f), f.name)
            } catch (e: Exception) {
                _selfProgress.value = null
                _selfError.value = e.message ?: "Update failed"
            }
        }
    }

    init {
        refreshInstalled()
        CheckWorker.schedule(app, repo.settings.value)
        checkSelf()
        Downloads.prune(app)
    }

    fun refreshInstalled() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _installed.value = repo.apps.value.associate { it.pageUrl to DeviceInfo.installed(getApplication(), it.packageName) }
        }
    }

    fun openApp(url: String?) {
        _open.value = url
        if (url != null) repo.markSeen(url)
    }

    fun checkAll() {
        if (_checking.value.isNotEmpty()) return
        val urls = repo.apps.value.map { it.pageUrl }
        checkSelf()
        if (urls.isEmpty()) return
        _checking.value = urls.toSet()
        viewModelScope.launch {
            val gate = Semaphore(3)
            val found = urls.map { u ->
                async {
                    gate.withPermit {
                        val r = repo.check(u)
                        _checking.value = _checking.value - u
                        r?.newBuild == true
                    }
                }
            }.awaitAll()
            if (found.any { it }) _burst.value++
            refreshInstalled()
        }
    }

    fun check(url: String) {
        if (url in _checking.value) return
        _checking.value = _checking.value + url
        viewModelScope.launch {
            val r = repo.check(url)
            _checking.value = _checking.value - url
            if (r?.newBuild == true) _burst.value++
            if (_open.value == url) repo.markSeen(url)
            refreshInstalled()
        }
    }

    /** Adds a page; [done] gets null on success or an error message. */
    fun add(text: String, done: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                val a = repo.add(text)
                refreshInstalled()
                done(null)
                _open.value = a.pageUrl
            } catch (e: Exception) {
                done(e.message ?: "Could not read that page")
            }
        }
    }

    fun remove(url: String) {
        if (_open.value == url) _open.value = null
        repo.remove(url)
    }

    fun setPreferred(url: String, kind: String?) = repo.setPreferred(url, kind)
    fun learnSigner(url: String, flavour: String, sha: String) = repo.learnSigner(url, flavour, sha)

    /** Called when the app comes back to the front. */
    fun onResume(ctx: android.content.Context) {
        refreshInstalled()
        Installer.onResume(ctx)
    }

    fun saveSettings(s: Settings) {
        repo.saveSettings(s)
        CheckWorker.schedule(getApplication(), s)
    }
}
