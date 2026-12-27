package com.frankey.bilicache

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Source { DIRECT, IMPORT }

data class ExportUiState(
    val source: Source? = null,
    val isScanning: Boolean = false,
    val importBytes: Long? = null,
    val videos: List<CachedVideo> = emptyList(),
    val warnings: List<String> = emptyList(),
    val exportingId: String? = null,
    val exportProgress: Int = 0,
    val exported: Map<String, Uri> = emptyMap(),
    val error: String? = null,
) {
    val busy: Boolean get() = isScanning || exportingId != null
    val path: String get() = when (source) {
        Source.DIRECT -> BiliCacheParser.CACHE_PATH
        Source.IMPORT -> "手机导入的副本"
        null -> ""
    }
}

internal const val NEED_ALL_FILES = "需要开启“所有文件访问权限”才能直接读取原目录。"
private const val NEED_STORAGE = "需要授予存储权限才能直接读取原目录。"

class ExportViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("bili-cache-exporter", 0)
    private val resolver = application.contentResolver
    private val archives = ArchiveStore(application, preferences)
    private val cleanup = viewModelScope.launch(Dispatchers.IO) {
        forgetRemovedSources()
        archives.cleanUnused()
    }
    var hasCopy by mutableStateOf(archives.hasCopy)
        private set
    private val _state = MutableStateFlow(ExportUiState())
    val state = _state.asStateFlow()

    init { scanOriginal() }

    /** Releases up to 1.0.5 could keep a grant for a folder picked in the system file picker. */
    private fun forgetRemovedSources() {
        val resolver = getApplication<Application>().contentResolver
        for (grant in resolver.persistedUriPermissions) {
            runCatching {
                resolver.releasePersistableUriPermission(grant.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        preferences.edit().remove("source").remove("source_uri").apply()
    }

    fun scanOriginal() = startScan(Source.DIRECT)

    fun importArchive(uri: Uri) {
        if (_state.value.busy) return
        val old = _state.value
        _state.value = ExportUiState(Source.IMPORT, isScanning = true, importBytes = 0L)
        viewModelScope.launch {
            try {
                cleanup.join()
                val result = withContext(Dispatchers.IO) {
                    archives.load(uri) { bytes -> _state.update { it.copy(importBytes = bytes) } }
                }
                hasCopy = true
                _state.value = ExportUiState(Source.IMPORT, videos = result.videos, warnings = result.warnings)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BiliCache", "Failed to import folder", e)
                val message = when (e) {
                    is SecurityException -> "无法读取压缩包，请在文件管理器中重新分享缓存文件夹。"
                    is IllegalArgumentException, is IllegalStateException -> e.message
                    else -> null
                }
                _state.value = old.copy(error = message ?: "导入失败，请检查压缩包是否完整、手机剩余空间是否充足。")
            }
        }
    }

    fun clearArchive() {
        val old = _state.value
        if (old.busy) return
        _state.update { it.copy(isScanning = true) }
        viewModelScope.launch {
            try {
                cleanup.join()
                withContext(Dispatchers.IO) { archives.clear() }
                hasCopy = false
                _state.value = if (old.source == Source.IMPORT) ExportUiState() else old
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = old.copy(error = "无法清除副本，请重试。")
            }
        }
    }

    fun report(text: String) = _state.update { it.copy(error = text) }

    fun refresh() {
        val current = _state.value
        current.source?.let { startScan(it) }
    }

    fun scan(source: Source) = startScan(source)

    private fun canScanOriginal(): Boolean {
        val app = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else app.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScan(source: Source) {
        if (_state.value.busy) return
        if (source == Source.DIRECT && !canScanOriginal()) {
            _state.value = ExportUiState(Source.DIRECT,
                error = if (Build.VERSION.SDK_INT >= 30) NEED_ALL_FILES else NEED_STORAGE)
            return
        }
        val old = _state.value
        _state.value = ExportUiState(source, isScanning = true)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    when (source) {
                        Source.IMPORT -> archives.scan()
                        Source.DIRECT -> BiliCacheParser.scanDefault(getApplication())
                    }
                }
                val empty = if (result.videos.isEmpty() && result.warnings.isEmpty()) {
                    if (source == Source.DIRECT) "原目录里没有找到完整的音视频，请确认下载已完成。"
                    else "导入的副本里没有完整的缓存视频，请确认视频已下载完成，并重新分享缓存文件夹。"
                } else null
                _state.update {
                    it.copy(isScanning = false, videos = result.videos, error = empty, warnings = result.warnings,
                        exported = old.exported.filterKeys { id ->
                            result.videos.any { video -> video.id == id }
                        })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BiliCache", "Failed to scan ${if (source == Source.DIRECT) "the original directory" else "the imported copy"}", e)
                val error = if (source == Source.DIRECT) originalReadError(e)
                    else e.message ?: "无法读取导入的副本，请重新导入。"
                _state.value = if (source == Source.IMPORT && old.videos.isNotEmpty() && old.source != source) {
                    old.copy(error = error)
                } else ExportUiState(source, error = error)
            }
        }
    }

    fun export(video: CachedVideo) {
        val current = _state.value
        if (current.busy || current.videos.none { it.id == video.id }) return
        _state.value = current.copy(exportingId = video.id, exportProgress = 0, error = null)
        viewModelScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    MediaRemuxer(resolver).export(video) { progress ->
                        _state.update { it.copy(exportProgress = progress) }
                    }
                }
                _state.update { it.copy(exportingId = null, exportProgress = 100, exported = it.exported + (video.id to uri)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BiliCache", "Failed to export both tracks", e)
                val detail = when (e) {
                    is SecurityException -> "系统拒绝读取缓存，请重新扫描原目录。"
                    is java.io.FileNotFoundException -> "无法打开文件，请检查缓存是否已删除。"
                    else -> e.message ?: "请检查缓存文件是否完整以及设备的剩余空间。"
                }
                _state.update { it.copy(exportingId = null, exportProgress = 0, error = "《${video.title}》导出失败。$detail") }
            }
        }
    }
}
