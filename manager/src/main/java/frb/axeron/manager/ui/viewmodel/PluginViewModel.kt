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
import frb.axeron.manager.ui.component.prefetchPluginBanners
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
    private class Row(val plugin: PluginInfo) {
        private val prop = plugin.prop
        val id = prop.id
        val name = prop.name
        val pinyin = HanziToPinyin.getInstance().toPinyinString(name)
        val hasBanner = prop.banner.isNotBlank()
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

    val pluginList by derivedStateOf {
        val query = search
        sortedRows.filter {
            query.isEmpty() || it.id.contains(query, true) || it.name.contains(query, true) ||
                it.pinyin.contains(query, true)
        }.map { it.plugin }
    }

    internal var banners by mutableStateOf<Map<PluginInfo, PluginBannerSource>>(emptyMap())
        private set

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

    fun fetchModuleList() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            isRefreshing = true
            val listing = try {
                withContext(Dispatchers.IO) {
                    val root = Axeron.getAxeronInfo().isRoot()
                    val loaded = Axeron.getPlugins().map(::Row).distinctBy { it.id }
                    val sources = loaded.filter { it.hasBanner }.associate {
                        it.plugin to PluginBannerSource(it.plugin, root)
                    }
                    loaded to sources
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Cannot fetch plugins", e)
                isRefreshing = false
                return@launch
            }
            val loaded = listing.first.map { it.plugin }
            rows = listing.first
            banners = listing.second
            plugins = loaded
            isNeedReignite = loaded.any { it.update }
            pluginEnabledCount = loaded.count { it.enabled }
            isNeedRefresh = false
            isRefreshing = false
            updates = emptyMap()
            pluginUpdateCount = 0

            // Local results are ready. Never queue the first frame behind HTTP checks.
            launch(Dispatchers.IO) {
                try {
                    prefetchPluginBanners(getApplication<Application>(), listing.second.values)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot prefetch banners", e)
                }
            }
            val results = loaded.map { plugin ->
                async(Dispatchers.IO) {
                    plugin to networkGate.withPermit { checkUpdate(plugin) }
                }
            }.awaitAll()
            updates = results.filter { it.second.first.isNotEmpty() }.toMap()
            pluginUpdateCount = updates.size
        }
    }

    private fun sanitizeVersionString(version: String): String {
        return version.replace(Regex("[^a-zA-Z0-9.\\-_]"), "_")
    }

    private fun checkUpdate(pluginInfo: PluginInfo): Triple<String, String, String> {
        val empty = noUpdate
        val prop = pluginInfo.prop
        if (prop.updateJson.isEmpty() || pluginInfo.remove || pluginInfo.update || !pluginInfo.enabled) {
            return empty
        }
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