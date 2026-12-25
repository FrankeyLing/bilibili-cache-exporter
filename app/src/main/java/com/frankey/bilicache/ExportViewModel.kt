package com.frankey.bilicache

import android.app.Application
import android.content.Intent
import android.net.Uri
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Source { TREE, DIRECT, DOWNLOADS, READER, IMPORT }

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
        Source.DOWNLOADS -> "Download"
        Source.IMPORT -> "手机导入的副本"
        Source.TREE -> sourceUri?.let {
            DocumentsContract.getTreeDocumentId(it).removePrefix("primary:")
        }.orEmpty()
        null -> ""
    }
}

private const val RECONNECT = "只读助手未运行。可以直接从手机文件管理器分享缓存文件夹。"

const val CACHE_PATH = "Android/data/tv.danmaku.bili/download"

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

    init {
        val uri = preferences.getString("source_uri", null)?.let(Uri::parse)
        val saved = preferences.getString("source", null)
        when {
            saved == Source.IMPORT.name -> scan(Source.IMPORT)
            saved == Source.READER.name -> checkReader()
            uri != null && DocumentsContract.isTreeUri(uri) -> scan(Source.TREE, uri)
            saved == Source.DIRECT.name -> scan(Source.DIRECT)
            saved == Source.DOWNLOADS.name -> scan(Source.DOWNLOADS)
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
            val reconnected = available && !_readerOnline.value
            _readerOnline.value = available
            val current = _state.value
            if (reconnected && !current.busy && (current.source == null ||
                    current.source == Source.READER && current.error != null ||
                    current.source == Source.DIRECT && current.videos.isEmpty())) scan(Source.READER)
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
        current.source?.let { scan(it, current.sourceUri) }
    }

    fun scan(source: Source, uri: Uri? = null) {
        if (_state.value.busy) return
        require((source == Source.TREE) == (uri != null))
        val old = _state.value
        _state.value = ExportUiState(source, uri, isScanning = true)
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val result = withContext(Dispatchers.IO) {
                    when (source) {
                        Source.READER -> {
                            _readerOnline.value = CacheReaderClient.ready()
                            check(_readerOnline.value) { RECONNECT }
                            BiliCacheParser.scanReader(app)
                        }
                        Source.IMPORT -> archives.scan()
                        Source.DIRECT -> BiliCacheParser.scanDefault(app)
                        Source.DOWNLOADS -> BiliCacheParser.scanPublicDownload(app)
                        Source.TREE -> BiliCacheParser.scan(app, requireNotNull(uri))
                    }
                }
                val persistent = uri == null || runCatching {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.isSuccess
                if (persistent) {
                    val previous = preferences.getString("source_uri", null)
                    val replaceTree = source != Source.READER && source != Source.IMPORT
                    preferences.edit().putString("source", source.name).apply {
                        if (replaceTree) putString("source_uri", uri?.toString())
                    }.apply()
                    if (replaceTree && previous != null && previous != uri?.toString()) {
                        runCatching {
                            resolver.releasePersistableUriPermission(Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                }
                val notice = if (persistent) emptyList() else listOf("系统只允许本次读取。下次打开应用时请重新选择目录。")
                val empty = if (result.videos.isEmpty() && result.warnings.isEmpty()) {
                    if (source == Source.DIRECT) "直接扫描没有找到缓存。请从文件管理器分享缓存文件夹。"
                    else "此目录下没有完整的缓存视频。请确认视频已下载完成，并检查所选目录。"
                } else null
                _state.update {
                    it.copy(isScanning = false, videos = result.videos, error = empty,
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
                    else if (source == Source.DIRECT) "系统拒绝了直接读取请求。请从文件管理器分享缓存文件夹。"
                    else if (e is SecurityException) "系统拒绝读取这个目录，请重新授权。"
                    else e.message ?: "无法读取缓存目录，请重新授权。"
                _state.value = if (old.videos.isNotEmpty() && (old.source != source || old.sourceUri != uri)) {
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
