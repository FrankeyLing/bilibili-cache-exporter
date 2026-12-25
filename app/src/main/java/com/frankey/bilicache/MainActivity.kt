package com.frankey.bilicache

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import java.util.Locale

private val Ink = Color(0xFF18283D)
private val Muted = Color(0xFF52667E)
private val Blue = Color(0xFF006D9D)
private val Paper = Color(0xFFF4F7FB)
private val SoftBlue = Color(0xFFE1F3FB)
private val Panel = RoundedCornerShape(20.dp)

class MainActivity : ComponentActivity() {
    private val model by viewModels<ExportViewModel>()

    private var incoming by mutableStateOf<Uri?>(null)

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val uri = runCatching {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        }.getOrNull()
        if (uri?.scheme == "content") incoming = uri
        else model.report("请用文件管理器分享缓存文件夹生成的压缩包。")
    }

    override fun onResume() {
        super.onResume()
        model.checkReader()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            receive(intent)
        } else {
            incoming = savedInstanceState?.getString("incoming")?.let(Uri::parse)
        }
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(primary = Blue, onPrimary = Color.White, background = Paper,
                    surface = Color.White, onSurface = Ink, onBackground = Ink),
            ) {
                ExportScreen(model, incoming) { incoming = null }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("incoming", incoming?.toString())
        super.onSaveInstanceState(outState)
    }
}

private fun initialFolder(path: String) =
    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$path")

@Composable
private fun ExportScreen(model: ExportViewModel, shared: Uri?, dismissShare: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val online by model.readerOnline.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<Source?>(null) }
    var menu by remember { mutableStateOf(false) }
    var help by rememberSaveable { mutableStateOf(false) }
    var clearing by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Uri?>(null) }
    val archivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        selected = it
    }
    fun chooseArchive() {
        runCatching { archivePicker.launch(arrayOf("application/zip", "application/x-zip-compressed")) }
            .onFailure { model.report("无法打开系统文件选择器，请从文件管理器分享缓存文件夹。") }
    }
    val archive = shared ?: selected
    if (archive != null) {
        fun dismiss() { selected = null; dismissShare() }
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text("导入缓存文件夹？") },
            text = {
                Text("应用会在手机上保存一份缓存副本，下次打开就能直接导出。" +
                    if (model.hasCopy) "本次导入成功后，应用会替换上次导入的副本。已导出的视频会保留。" else
                        "导出后可以从右上角菜单清除副本。")
            },
            confirmButton = { TextButton(enabled = !state.busy, onClick = {
                dismiss()
                model.importArchive(archive)
            }) { Text(if (state.busy) "请等待当前任务完成" else "导入") } },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("取消") } },
        )
    }
    if (clearing) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            title = { Text("清除导入的副本？") },
            text = { Text("哔哩哔哩的原始缓存和已导出的视频都会保留。再次导出时可以重新分享文件夹。") },
            confirmButton = { TextButton(onClick = { clearing = false; model.clearArchive() }) { Text("清除副本") } },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text("取消") } },
        )
    }
    fun cxLauncher() = context.packageManager.getLaunchIntentForPackage("com.cxinventor.file.explorer")
    var cx by remember(context) { mutableStateOf(cxLauncher()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { cx = cxLauncher() }
    fun openCx() {
        // Ask Cx to navigate to the parent so "download" can be selected in one long press.
        // It opens the location with its own permissions. No read grant is requested here.
        val folder = Intent(Intent.ACTION_VIEW).apply {
            setPackage("com.cxinventor.file.explorer")
            setDataAndType(initialFolder(CACHE_PATH.substringBeforeLast('/')), "resource/folder")
        }
        runCatching { context.startActivity(folder) }
            .recoverCatching { context.startActivity(requireNotNull(cx)) }
            .onFailure { model.report("未能打开 Cx 文件管理器，请手动打开后分享文件夹。") }
    }
    fun findCx() {
        val page = Uri.parse("https://play.google.com/store/apps/details?id=com.cxinventor.file.explorer")
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, page)) }
            .onFailure { model.report("无法打开下载页。可以用其他文件管理器分享缓存压缩包。") }
    }
    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("连接只读助手") },
            text = { Text("请在已安装安卓平台工具的电脑上下载本版本发布页的 Start-BiliCache.ps1。连接手机并允许调试后，在 PowerShell 中运行脚本。\n\n应用显示“只读助手已连接”后，可以断开电脑。助手只向本应用提供哔哩哔哩缓存。\n\n重启手机、升级应用或关闭助手后，请重新运行脚本。") },
            confirmButton = { TextButton(onClick = { help = false; model.scan(Source.READER) }) { Text("连接只读助手") } },
            dismissButton = { TextButton(onClick = { help = false }) { Text("关闭") } },
        )
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.scan(Source.TREE, uri)
    }
    fun pick(path: String) {
        runCatching { picker.launch(initialFolder(path)) }
            .onFailure { model.report("系统无法打开文件选择器。请确认系统的“文件”应用已启用。") }
    }
    fun allowed() = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    fun resumeScan() {
        val source = pending ?: return
        pending = null
        if (allowed()) model.scan(source)
        else model.report("本次没有授予存储权限。你可以通过系统文件选择器授权单个目录。")
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { resumeScan() }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumeScan() }
    fun scanStorage(source: Source) {
        if (allowed()) {
            model.scan(source)
            return
        }
        pending = source
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                settings.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")))
            }.onFailure {
                pending = null
                model.report("系统没有提供所有文件访问设置，请选择单个缓存目录。")
            }
        } else legacy.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    fun play(uri: Uri) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure { model.report("没有找到可用的播放器。导出文件已保存在下载目录的 BiliCacheExport 文件夹中。") }
    }
    Surface(color = Paper, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 780.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.app_icon), null, Modifier.size(38.dp), tint = Color.Unspecified)
                        Spacer(Modifier.width(10.dp))
                        Text("缓存导出", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold, color = Ink)
                        if (state.source != null && state.source != Source.IMPORT) {
                            IconButton(onClick = model::refresh, enabled = !state.busy) {
                                Icon(Icons.Outlined.Refresh, "重新扫描")
                            }
                        }
                        Box {
                            IconButton(onClick = { menu = true }, enabled = !state.busy) {
                                Icon(Icons.Outlined.MoreVert, "更多扫描方式")
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                if (cx != null) DropdownMenuItem(text = { Text("在 Cx 中打开缓存目录") },
                                    onClick = { menu = false; openCx() })
                                DropdownMenuItem(text = { Text("导入缓存压缩包") },
                                    onClick = { menu = false; chooseArchive() })
                                if (model.hasCopy) {
                                    if (state.source != Source.IMPORT) DropdownMenuItem(text = { Text("查看已导入的缓存") },
                                        onClick = { menu = false; model.scan(Source.IMPORT) })
                                    DropdownMenuItem(text = { Text("清除导入的副本") },
                                        onClick = { menu = false; clearing = true })
                                }
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("授权读取哔哩哔哩缓存") },
                                    onClick = { menu = false; pick(CACHE_PATH) })
                                DropdownMenuItem(text = { Text("选择其他文件夹") },
                                    onClick = { menu = false; pick("Download") })
                                DropdownMenuItem(text = { Text(if (online) "使用只读助手扫描" else "连接只读助手") },
                                    onClick = { menu = false; if (online) model.scan(Source.READER) else help = true })
                                if (online) DropdownMenuItem(text = { Text("关闭只读助手") },
                                    onClick = { menu = false; model.stopReader() })
                                HorizontalDivider()
                                Text(if (Build.VERSION.SDK_INT >= 30) "以下方式需要管理所有文件权限" else "以下方式需要存储权限",
                                    Modifier.padding(14.dp), color = Muted, style = MaterialTheme.typography.labelMedium)
                                DropdownMenuItem(text = { Text("扫描下载目录") },
                                    onClick = { menu = false; scanStorage(Source.DOWNLOADS) })
                                DropdownMenuItem(text = { Text("直接扫描哔哩哔哩目录") },
                                    onClick = { menu = false; scanStorage(Source.DIRECT) })
                            }
                        }
                    }
                }
                item {
                    Surface(shape = Panel, color = Color.White) {
                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val active = state.videos.isNotEmpty() || state.isScanning
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(if (state.source == null || state.path == CACHE_PATH || state.source == Source.IMPORT) "哔哩哔哩缓存" else "缓存目录",
                                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                    if (state.path.isNotEmpty()) {
                                        Text(state.path, color = Muted, style = MaterialTheme.typography.bodySmall,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (state.source == Source.READER && online) {
                                    Text("只读助手已连接", color = Blue, style = MaterialTheme.typography.labelMedium)
                                } else if (active && state.source == Source.IMPORT) {
                                    TextButton(onClick = { if (cx != null) openCx() else chooseArchive() },
                                        enabled = !state.busy) { Text(if (cx != null) "从 Cx 导入" else "重新导入") }
                                } else if (active) TextButton(onClick = { pick(CACHE_PATH) }, enabled = !state.busy) { Text("重新授权") }
                            }
                            if (!active) {
                                Text("在 Cx 文件管理器中长按 download 文件夹。如果只想导入单条视频，可以进入 download 后长按对应的文件夹。",
                                    style = MaterialTheme.typography.bodyMedium, color = Muted)
                                Text(CACHE_PATH, fontWeight = FontWeight.Medium, color = Blue,
                                    style = MaterialTheme.typography.bodyMedium)
                                Text("依次点击「更多」→「分享」→「哔哩哔哩缓存导出」，然后确认导入。",
                                    style = MaterialTheme.typography.bodyMedium, color = Muted)
                                Button(onClick = { if (cx != null) openCx() else findCx() },
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(if (cx != null) "在 Cx 中打开缓存目录" else "获取 Cx 文件管理器")
                                }
                                if (cx == null) Text("如果已有压缩包，或系统允许直接选择缓存目录，可以使用以下方式。",
                                    style = MaterialTheme.typography.bodySmall, color = Muted)
                                OutlinedButton(onClick = ::chooseArchive, modifier = Modifier.fillMaxWidth()) {
                                    Text("选择缓存压缩包")
                                }
                                TextButton(onClick = { pick(CACHE_PATH) }, modifier = Modifier.fillMaxWidth()) {
                                    Text("授权读取哔哩哔哩缓存")
                                }
                                if (online) TextButton(onClick = { model.scan(Source.READER) },
                                    modifier = Modifier.fillMaxWidth()) { Text("使用只读助手扫描") }
                            }
                            if (state.isScanning) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                state.importBytes?.let {
                                    Text("正在导入，已读取 ${it / 1048576} 兆字节。请保持应用在前台。", color = Muted,
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            } else if (state.source == Source.IMPORT && active) {
                                Text(if (cx != null) "更新列表时，请在 Cx 中长按 download，点击「更多」→「分享」→「哔哩哔哩缓存导出」。"
                                    else "新增缓存后，请重新分享文件夹。导入成功后会替换当前列表。",
                                    style = MaterialTheme.typography.bodySmall, color = Muted)
                            }
                            HorizontalDivider(color = Paper)
                            Text("保存位置  ·  下载 / BiliCacheExport", color = Blue, style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium)
                        }
                    }
                }
                val notices = listOfNotNull(state.error) + state.warnings
                if (notices.isNotEmpty()) item {
                    var expanded by remember(notices) { mutableStateOf(false) }
                    Surface(shape = Panel, color = Color(0xFFFFF1DA)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            (if (expanded) notices else notices.take(2)).forEach {
                                Text(it, color = Color(0xFF794600), style = MaterialTheme.typography.bodyMedium)
                            }
                            if (notices.size > 2) TextButton(onClick = { expanded = !expanded }) {
                                Text(if (expanded) "收起" else "显示全部 ${notices.size} 条提示")
                            }
                        }
                    }
                }
                if (state.source != null) item {
                    Text(if (state.isScanning) "正在扫描缓存…" else "缓存视频（${state.videos.size}）",
                        color = Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                items(state.videos, key = { it.id }) { item ->
                    VideoCard(item, state, { model.export(item) }, ::play)
                }
            }
        }
    }
}

@Composable
private fun VideoCard(video: CachedVideo, state: ExportUiState, export: () -> Unit, play: (Uri) -> Unit) {
    Surface(shape = Panel, color = Color.White) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width((androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.32f).coerceIn(84f, 176f).dp).aspectRatio(16 / 9f)
                    .clip(RoundedCornerShape(12.dp)).background(SoftBlue)) {
                    Icon(Icons.Outlined.PlayArrow, null, Modifier.align(Alignment.Center), tint = Blue)
                    if (video.coverUri != null) AsyncImage(
                        model = video.coverUri, contentDescription = "视频封面",
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    )
                    video.durationMs?.let {
                        val seconds = it / 1000
                        Text(String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60),
                            modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                                .background(Color(0xB3000000), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 2.dp),
                            color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(video.title, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(video.bvid ?: "未记录视频编号", color = Blue, style = MaterialTheme.typography.bodyMedium)
                    Text(video.relativePath, color = Muted, style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (state.exportingId == video.id) {
                LinearProgressIndicator(progress = { state.exportProgress / 100f }, modifier = Modifier.fillMaxWidth())
                Text("正在合并音视频  ${state.exportProgress}%", style = MaterialTheme.typography.bodySmall, color = Muted)
            } else {
                val uri = state.exported[video.id]
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    if (uri != null) {
                        Text("已导出", color = Blue, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = export, enabled = !state.busy) { Text("再导出一份") }
                        Button(onClick = { play(uri) }) { Text("播放") }
                    } else {
                        Button(onClick = export, enabled = !state.busy) {
                            Icon(painterResource(R.drawable.download), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导出视频")
                        }
                    }
                }
            }
        }
    }
}
