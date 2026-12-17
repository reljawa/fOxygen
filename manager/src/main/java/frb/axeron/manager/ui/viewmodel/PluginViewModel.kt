package frb.axeron.manager.ui.viewmodel

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import frb.axeron.manager.ui.component.BannerWatch
import frb.axeron.api.Axeron
import frb.axeron.manager.AxeronApplication.Companion.axeronApp
import frb.axeron.manager.ui.util.HanziToPinyin
import frb.axeron.server.PluginInfo
import frb.axeron.server.PluginInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import frb.axeron.manager.ui.component.PluginBannerSource
import frb.axeron.api.AxeronPluginService
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import frb.axeron.manager.ui.util.PluginFiles
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

class PluginViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("plugin_settings", Context.MODE_PRIVATE)

    companion object {
        const val TAG = "PluginsViewModel"
    }

    var search by mutableStateOf("")

    var expandedPluginId by mutableStateOf<String?>(null)

    var getSelectedAsc by mutableIntStateOf(
        prefs.getInt("selected_asc", 0)
    )
        private set
    var getSelectedSort by mutableIntStateOf(
        prefs.getInt("selected_sort", 0)
    )
        private set

    fun setSelectedAsc(value: Int) {
        getSelectedAsc = value
        prefs.edit { putInt("selected_asc", value) }
    }

    fun setSelectedSort(value: Int) {
        getSelectedSort = value
        prefs.edit { putInt("selected_sort", value) }
    }

    // PluginInfo.prop reconstructs a ModuleProp via Gson. Read it once per
    // listing, outside sorting and the main-thread search loop.
    internal class Row(val plugin: PluginInfo, isRoot: () -> Boolean) {
        val prop = plugin.prop
        val id = prop.id
        val name = prop.name
        val pinyin = HanziToPinyin.getInstance().toPinyinString(name)
        val banner = if (prop.banner.isNotBlank()) PluginBannerSource(prop, isRoot()) else null
    }

    private var rows by mutableStateOf<List<Row>>(emptyList())
    private val sortedRows by derivedStateOf {
        val order: Comparator<Row> = when (getSelectedSort) {
            1 -> compareBy { it.plugin.size }
            2 -> compareBy { it.plugin.enabled }
            3 -> compareBy { it.plugin.hasActionScript }
            4 -> compareBy { it.plugin.hasWebUi }
            else -> compareBy { it.name }
        }
        rows.sortedWith((if (getSelectedAsc == 0) order else order.reversed()).thenBy { it.id })
    }

    internal val pluginList by derivedStateOf {
        val query = search
        if (query.isEmpty()) sortedRows
        else sortedRows.filter {
            it.id.contains(query, true) || it.name.contains(query, true) ||
                it.pinyin.contains(query, true)
        }
    }

    // File contents do not change the path set. Rebuild this index only when
    // metadata changes, never for a frame update or a write to a single file.
    private val locals by derivedStateOf {
        buildMap {
            for (row in rows) {
                val banner = row.banner ?: continue
                if (banner.localPath != null) put(row.id, banner)
            }
        }
    }

    val watchedPaths by derivedStateOf {
        locals.values.mapNotNull { it.localPath }.sorted().take(256)
    }

    private val bannerWatch by lazy {
        BannerWatch(viewModelScope) { paths, gap ->
            if (gap) locals.values.forEach { it.invalidate() }
            val subscribed = paths.toHashSet()
            PluginFiles.changes(paths).buffer(256)
                .catch { Log.w(TAG, "Banner observer unavailable", it) }
                .collect { id ->
                    val source = locals[id] ?: return@collect
                    if (source.localPath in subscribed) source.invalidate()
                }
        }
    }

    suspend fun watchBanners(paths: List<String>) {
        if (paths.isNotEmpty() && getApplication<Application>().getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("use_banner", true)) bannerWatch.observe(paths)
    }

    private var refreshJob: Job? = null
    private val networkGate = Semaphore(3)
    private val noUpdate = Triple("", "", "")
    private var updates by mutableStateOf<Map<PluginInfo, Triple<String, String, String>>>(emptyMap())

    fun updateFor(plugin: PluginInfo) = updates[plugin] ?: noUpdate

    var plugins by mutableStateOf<List<PluginInfo>>(ArrayList())
        private set

    var isNeedReignite by mutableStateOf(false)
        private set

    var isRefreshing by mutableStateOf(false)
        private set

    var isNeedRefresh by mutableStateOf(false)
        private set

    var pluginUpdateCount by mutableIntStateOf(0)
        private set

    var pluginEnabledCount by mutableIntStateOf(0)
        private set

    fun markNeedRefresh() {
        isNeedRefresh = true
    }

    var pluginInstalers by mutableStateOf<List<PluginInstaller>>(emptyList())

    fun updateZipUris(installers: List<PluginInstaller>) {
        pluginInstalers = installers
    }

    fun clearZipUris() {
        pluginInstalers = emptyList()
    }

    private val listingLock = Mutex()
    private val pending = mutableStateMapOf<String, Boolean>()
    fun requested(id: String) = pending[id]
    private var loadedOnce = false
    fun ensureLoaded() {
        if (!isRefreshing && (!loadedOnce || isNeedRefresh)) fetchModuleList()
    }

    private fun publish(next: List<Row>) {
        rows = next
        plugins = next.map { it.plugin }
        isNeedReignite = plugins.any { it.update }
        pluginEnabledCount = plugins.count { it.enabled }
        pluginUpdateCount = updates.size
    }

    // The HTTP check may finish after a refresh or a switch. Never attach its
    // result to a different version of a row, even if the ID is unchanged.
    private suspend fun checkRows(items: List<Row>) = kotlinx.coroutines.coroutineScope {
        val results = items.mapNotNull { row ->
            val plugin = row.plugin
            if (row.prop.updateJson.isEmpty() || plugin.remove || plugin.update || !plugin.enabled) null
            else async(Dispatchers.IO) {
                plugin to networkGate.withPermit { checkUpdate(row) }
            }
        }.awaitAll()
        if (results.isEmpty()) return@coroutineScope
        val current = plugins.toHashSet()
        updates = updates + results.filter { it.first in current && it.second.first.isNotEmpty() }
        pluginUpdateCount = updates.size
    }

    fun toggle(plugin: PluginInfo, onFailure: () -> Unit) {
        val id = plugin.dirId
        if (id in pending || plugins.none { it === plugin }) return
        val desired = !plugin.enabled
        pending[id] = desired
        refreshOne(id, desired, onFailure)
    }

    // Keep the operation alive across recycling/navigation. Serialize only
    // local reads and publication, never wait for the network inside the lock.
    fun refreshOne(id: String, desired: Boolean? = null, onFailure: () -> Unit = {}) {
        viewModelScope.launch {
            var failed = false
            val fresh = try {
                listingLock.withLock {
                    val old = rows.firstOrNull { it.id == id } ?: error("Unknown plugin")
                    val row = withContext(Dispatchers.IO) {
                        if (desired != null) {
                            check(!old.plugin.remove && !old.plugin.updateInstall)
                            if (old.plugin.enabled != desired) {
                                failed = !AxeronPluginService.togglePlugin(id, desired)
                            }
                        }
                        val next = Row(checkNotNull(Axeron.getPluginById(id))) { Axeron.getAxeronInfo().isRoot() }
                        check(next.id == id)
                        next
                    }
                    if (desired != null && row.plugin.enabled != desired) failed = true
                    updates = updates - old.plugin
                    publish(rows.map { if (it === old) row else it })
                    row
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Cannot refresh plugin $id", e)
                failed = true
                // A disconnected daemon or externally removed directory is ambiguous.
                // Reconcile once, never issue a second toggle.
                fetchModuleList()
                null
            } finally {
                if (desired != null) pending.remove(id)
            }
            if (failed) onFailure()
            if (fresh != null) checkRows(listOf(fresh))
        }
    }

    fun fetchModuleList() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            isRefreshing = true
            val listing = try {
                listingLock.withLock {
                    val result = withContext(Dispatchers.IO) {
                        val root = Axeron.getAxeronInfo().isRoot()
                        Axeron.requireService().plugins.list.mapNotNull { plugin ->
                            plugin?.let { Row(it) { root } }
                        }.distinctBy { it.id }
                    }
                    updates = emptyMap()
                    publish(result)
                    loadedOnce = true
                    isNeedRefresh = false
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Cannot fetch plugins", e)
                isRefreshing = false
                return@launch
            }
            isRefreshing = false
            checkRows(listing)
        }
    }

    private fun sanitizeVersionString(version: String): String {
        return version.replace(Regex("[^a-zA-Z0-9.\\-_]"), "_")
    }

    private fun checkUpdate(row: Row): Triple<String, String, String> {
        val empty = noUpdate
        val prop = row.prop
        val result = runCatching {
            axeronApp.okhttpClient.newCall(Request.Builder().url(prop.updateJson).build())
                .execute().use { response ->
                    if (response.isSuccessful) response.body?.string().orEmpty() else ""
                }
        }.getOrDefault("")

        if (result.isEmpty()) {
            return empty
        }

        val updateJson = kotlin.runCatching {
            JSONObject(result)
        }.getOrNull() ?: return empty

        var version = updateJson.optString("version", "")
        version = sanitizeVersionString(version)
        val versionCode = updateJson.optInt("versionCode", 0)
        val zipUrl = updateJson.optString("zipUrl", "")
        val changelog = updateJson.optString("changelog", "")
        if (versionCode <= prop.versionCode || zipUrl.isEmpty()) {
            return empty
        }

        return Triple(zipUrl, version, changelog)
    }

}