package com.frankey.bilicache

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Source { TREE, DIRECT, READER, IMPORT }

data class ExportUiState(
    val source: Source? = null,
    val sourceUri: Uri? = null,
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
        Source.DIRECT, Source.READER -> CACHE_PATH
        Source.IMPORT -> "手机导入的副本"
        Source.TREE -> sourceUri?.let {
            DocumentsContract.getTreeDocumentId(it).removePrefix("primary:")
        }.orEmpty()
        null -> ""
    }
}

private const val RECONNECT = "只读助手未运行。"
internal const val NEED_ALL_FILES = "需要开启“所有文件访问权限”才能直接读取原目录。"
private const val NEED_STORAGE = "需要授予存储权限才能直接读取原目录。"

private fun Uri.originalTreeGrant(): OriginalTreeGrant? {
    if (scheme != "content" || !DocumentsContract.isTreeUri(this) || pathSegments.size != 2) return null
    return OriginalTreeGrant.match(authority, DocumentsContract.getTreeDocumentId(this))
}

class ExportViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("bili-cache-exporter", 0)
    private val resolver = application.contentResolver
    private val archives = ArchiveStore(application, preferences)
    private val cleanup = viewModelScope.launch(Dispatchers.IO) { archives.cleanUnused() }
    var hasCopy by androidx.compose.runtime.mutableStateOf(archives.hasCopy)
        private set
    private val _state = MutableStateFlow(ExportUiState())
    val state = _state.asStateFlow()

    private val _readerOnline = MutableStateFlow(false)
    val readerOnline = _readerOnline.asStateFlow()

    init { scanOriginal() }

    fun scanOriginal() {
        // Do not restore a snapshot, a public copy or a helper connection as the original.
        val volumes = runCatching {
            getApplication<Application>().getSystemService(StorageManager::class.java)
                ?.storageVolumes.orEmpty().mapNotNull { it.uuid }.toSet()
        }.getOrDefault(emptySet())
        val originals = resolver.persistedUriPermissions.mapNotNull { grant ->
            if (!grant.isReadPermission) return@mapNotNull null
            val rank = grant.uri.originalTreeGrant()?.priority(volumes) ?: return@mapNotNull null
            rank to grant.uri
        }.sortedBy { it.first }.map { it.second }
        if (originals.isEmpty()) scan(Source.DIRECT) else startScan(Source.TREE, originals)
    }

    fun onTreePicked(uri: Uri) {
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) {
            report("系统没有返回可读取的文件夹，请重新选择。")
            return
        }
        // After process recreation the initial scan may still be running. Claim the
        // picker grant before waiting, and scan the exact tree returned by the system.
        val persistent = runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        if (persistent && uri.originalTreeGrant() == null) {
            val previous = preferences.getString("source_uri", null)?.let(Uri::parse)
            preferences.edit().putString("source_uri", uri.toString()).apply()
            // Older releases also stored the original tree under this preference.
            if (previous != null && previous != uri && previous.originalTreeGrant() == null) {
                runCatching {
                    resolver.releasePersistableUriPermission(previous, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }
        viewModelScope.launch {
            state.first { !it.busy }
            startScan(Source.TREE, listOf(uri), persistent)
        }
    }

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
                    is SecurityException -> "读取授权已失效，请重新分享缓存文件夹。"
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

    fun checkReader() {
        viewModelScope.launch {
            val available = withContext(Dispatchers.IO) { CacheReaderClient.ready() }
            _readerOnline.value = available
            val current = _state.value
            if (!available && current.source == Source.READER && !current.busy) {
                _state.update { ExportUiState(Source.READER, error = RECONNECT) }
            }
        }
    }

    fun stopReader() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val stopped = withContext(Dispatchers.IO) {
                runCatching { CacheReaderClient.stop() }.isSuccess || !CacheReaderClient.ready()
            }
            if (!stopped) return@launch report("未能关闭只读助手，请重试。")
            _readerOnline.value = false
            if (_state.value.source == Source.READER) {
                preferences.edit().remove("source").apply()
                _state.value = ExportUiState()
            }
        }
    }

    fun report(text: String) = _state.update { it.copy(error = text) }

    fun refresh() {
        val current = _state.value
        current.source?.let { startScan(it, listOfNotNull(current.sourceUri)) }
    }

    fun scan(source: Source) = startScan(source, emptyList())

    private fun canScanOriginal(): Boolean {
        val app = getApplication<Application>()
        return if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScan(source: Source, trees: List<Uri>, persistent: Boolean = true) {
        if (_state.value.busy) return
        require((source == Source.TREE) == trees.isNotEmpty())
        if (source == Source.DIRECT && !canScanOriginal()) {
            _state.value = ExportUiState(Source.DIRECT,
                error = if (Build.VERSION.SDK_INT >= 30) NEED_ALL_FILES else NEED_STORAGE)
            return
        }
        val uri = trees.firstOrNull()
        val old = _state.value
        _state.value = ExportUiState(source, uri, isScanning = true)
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val (usedUri, result) = withContext(Dispatchers.IO) {
                    when (source) {
                        Source.READER -> {
                            _readerOnline.value = CacheReaderClient.ready()
                            check(_readerOnline.value) { RECONNECT }
                            null to BiliCacheParser.scanReader(app)
                        }
                        Source.IMPORT -> null to archives.scan()
                        Source.DIRECT -> null to BiliCacheParser.scanDefault(app)
                        Source.TREE -> readFirstAvailableTree(trees) { BiliCacheParser.scan(app, it) }
                    }
                }
                if (persistent) {
                    preferences.edit().putString("source", source.name).apply()
                }
                val notice = if (persistent) emptyList() else listOf("系统只允许本次读取。下次打开应用时请重新选择目录。")
                val empty = if (result.videos.isEmpty() && result.warnings.isEmpty()) {
                    if (source == Source.DIRECT) "原目录里没有找到完整的音视频，请确认下载已完成。"
                    else "此目录下没有完整的缓存视频。请确认视频已下载完成，并检查所选目录。"
                } else null
                _state.update {
                    it.copy(sourceUri = usedUri, isScanning = false, videos = result.videos, error = empty,
                        warnings = notice + result.warnings, exported = old.exported.filterKeys { id ->
                            result.videos.any { video -> video.id == id }
                        })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BiliCache", "Failed to scan selected directory", e)
                if (source == Source.READER) _readerOnline.value = withContext(Dispatchers.IO) { CacheReaderClient.ready() }
                val error = if (source == Source.READER && !_readerOnline.value) RECONNECT
                    else if (source == Source.DIRECT) originalReadError(e)
                    else if (e is SecurityException) "系统拒绝读取这个目录，请重新授权。"
                    else e.message ?: "无法读取缓存目录，请重新授权。"
                _state.value = if (source != Source.DIRECT && source != Source.TREE && old.videos.isNotEmpty() && old.source != source) {
                    old.copy(error = error)
                } else ExportUiState(source, uri, error = error)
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
                if (current.source == Source.READER) {
                    _readerOnline.value = withContext(Dispatchers.IO) { CacheReaderClient.ready() }
                    if (!_readerOnline.value) {
                        _state.value = ExportUiState(Source.READER, error = RECONNECT)
                        return@launch
                    }
                }
                val detail = when (e) {
                    is SecurityException -> "请重新授权读取缓存目录。"
                    is java.io.FileNotFoundException -> "无法打开文件，请检查缓存是否已删除。"
                    else -> e.message ?: "请检查缓存文件是否完整以及设备的剩余空间。"
                }
                _state.update { it.copy(exportingId = null, exportProgress = 0, error = "《${video.title}》导出失败。$detail") }
            }
        }
    }
}
