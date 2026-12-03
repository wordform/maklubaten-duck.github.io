package com.personal.claudeprofiles

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import kotlin.math.roundToInt

const val EXT_URL = "resource://android/assets/ext/"
const val EXT_ID = "dropper@callistra.local"

data class FileRef(val uri: Uri, val name: String)

fun mimeFor(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "html", "htm" -> "text/html"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}

fun displayName(ctx: Context, uri: Uri): String {
    var n = "file"
    try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { n = it }
        }
    } catch (e: Throwable) { }
    return n
}

fun copyNamed(ctx: Context, uri: Uri, name: String): Uri? = try {
    val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "file" }
    val dir = java.io.File(java.io.File(ctx.cacheDir, "picked"), newId())
    dir.mkdirs()
    val out = java.io.File(dir, clean)
    val input = ctx.contentResolver.openInputStream(uri)
    if (input == null) null else {
        input.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        Uri.fromFile(out)
    }
} catch (e: Throwable) {
    null
}

object AppSettings {
    private lateinit var sp: android.content.SharedPreferences
    var showSettings by mutableStateOf(false)
    var showLast by mutableStateOf(true)
    var deviceSource by mutableStateOf(false)
    var keepArmed by mutableStateOf(false)
    var sizeDp by mutableStateOf(64)
    var rightSide by mutableStateOf(true)
    var pinned by mutableStateOf<List<FileRef>>(emptyList())
    var lastTick by mutableStateOf(0)

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.getSharedPreferences("bubble_settings", Context.MODE_PRIVATE)
        showLast = sp.getBoolean("showLast", true)
        deviceSource = sp.getBoolean("deviceSource", false)
        keepArmed = sp.getBoolean("keepArmed", false)
        sizeDp = sp.getInt("sizeDp", 64)
        rightSide = sp.getBoolean("rightSide", true)
        pinned = try {
            val a = JSONArray(sp.getString("pinned", "[]"))
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                FileRef(Uri.parse(o.getString("uri")), o.getString("name"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun setShowLast(v: Boolean) { showLast = v; sp.edit().putBoolean("showLast", v).apply() }
    fun setDeviceSource(v: Boolean) { deviceSource = v; sp.edit().putBoolean("deviceSource", v).apply() }
    fun setKeepArmed(v: Boolean) { keepArmed = v; sp.edit().putBoolean("keepArmed", v).apply() }
    fun setSize(v: Int) { sizeDp = v; sp.edit().putInt("sizeDp", v).apply() }
    fun setRight(v: Boolean) { rightSide = v; sp.edit().putBoolean("rightSide", v).apply() }
    fun savePinned(list: List<FileRef>) {
        pinned = list
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("uri", it.uri.toString()).put("name", it.name)) }
        sp.edit().putString("pinned", a.toString()).apply()
    }

    // Called by the download code every time a file is saved.
    fun recordDownload(uri: String, name: String) {
        sp.edit().putString("lastUri", uri).putString("lastName", name).apply()
        Handler(Looper.getMainLooper()).post { lastTick++ }
    }

    fun hasAllFiles(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    private fun canOpen(ctx: Context, uri: Uri): Boolean = try {
        ctx.contentResolver.openInputStream(uri)?.use { true } ?: false
    } catch (e: Throwable) {
        false
    }

    fun resolveLast(ctx: Context): FileRef? {
        if (deviceSource && hasAllFiles()) {
            try {
                val skip = listOf(".crdownload", ".tmp", ".part", ".download", ".pending", ".trashed")
                val f = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    .listFiles()
                    ?.filter { it.isFile && !it.name.startsWith(".") && skip.none { s -> it.name.lowercase().endsWith(s) } }
                    ?.maxByOrNull { it.lastModified() }
                if (f != null) return FileRef(Uri.fromFile(f), f.name)
            } catch (e: Throwable) { }
        }
        val u = sp.getString("lastUri", null) ?: return null
        val n = sp.getString("lastName", "file") ?: "file"
        val uri = Uri.parse(u)
        return if (canOpen(ctx, uri)) FileRef(uri, n) else null
    }
}

object DropBridge {
    @Volatile var port: WebExtension.Port? = null
    @Volatile var status: ((String?) -> Unit)? = null
    val armed = mutableStateOf<FileRef?>(null)
    private val main = Handler(Looper.getMainLooper())

    private fun say(s: String) {
        main.post { status?.invoke(s) }
    }

    // Installs the built-in extension, wires the message channel, then loads the page.
    fun attach(rt: GeckoRuntime, s: GeckoSession, setStatus: (String?) -> Unit, load: () -> Unit) {
        status = setStatus
        val delegate = object : WebExtension.MessageDelegate {
            override fun onConnect(p: WebExtension.Port) {
                port = p
                p.setDelegate(object : WebExtension.PortDelegate {
                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                        val o = message as? JSONObject ?: return
                        if (o.optString("type") == "error") say("Drop error: " + o.optString("message"))
                    }

                    override fun onDisconnect(port: WebExtension.Port) {
                        if (DropBridge.port === port) DropBridge.port = null
                    }
                })
            }
        }
        rt.webExtensionController.ensureBuiltIn(EXT_URL, EXT_ID).accept({ ext ->
            try {
                if (ext != null) s.webExtensionController.setMessageDelegate(ext, delegate, "browser")
            } catch (e: Throwable) {
                say("Drop engine error: $e")
            }
            load()
        }, { e ->
            say("Drop engine could not load ($e). Tap-to-arm still works.")
            load()
        })
    }

    // If a bubble is armed, answer Claude's file picker with it directly.
    fun handleArmed(
        ctx: Context,
        prompt: GeckoSession.PromptDelegate.FilePrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
        val a = armed.value ?: return null
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        Thread {
            val u = copyNamed(ctx, a.uri, a.name)
            main.post {
                try {
                    result.complete(if (u != null) prompt.confirm(ctx, u) else prompt.dismiss())
                } catch (e: Throwable) {
                    try { result.complete(prompt.dismiss()) } catch (e2: Throwable) { }
                }
                if (!AppSettings.keepArmed) armed.value = null
                status?.invoke(if (u != null) "Attached ${a.name}" else "Could not read ${a.name}")
            }
        }.start()
        return result
    }

    fun sendDrop(ctx: Context, f: FileRef, px: Float, py: Float) {
        val p = port
        if (p == null) {
            status?.invoke("Drop engine not connected. Reload the page, or tap the bubble and press Attach.")
            return
        }
        val app = ctx.applicationContext
        Thread {
            try {
                val bytes = app.contentResolver.openInputStream(f.uri)!!.use { it.readBytes() }
                if (bytes.size > 20 * 1024 * 1024) {
                    say("File is over 20 MB. Use tap-to-arm instead.")
                    return@Thread
                }
                val msg = JSONObject()
                    .put("type", "drop")
                    .put("name", f.name)
                    .put("mime", mimeFor(f.name))
                    .put("x", px.toDouble())
                    .put("y", py.toDouble())
                    .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                main.post {
                    try {
                        p.postMessage(msg)
                        status?.invoke("Dropped ${f.name}")
                    } catch (e: Throwable) {
                        status?.invoke("Drop failed: $e")
                    }
                }
            } catch (e: Throwable) {
                say("Could not read ${f.name}: $e")
            }
        }.start()
    }
}

// The web view with the file bubbles floating on top.
@Composable
fun AccountWeb(
    account: Account,
    sessionHolder: MutableState<GeckoSession?>,
    modifier: Modifier = Modifier,
    setProgress: (Int) -> Unit,
    setStatus: (String?) -> Unit,
    setCanBack: (Boolean) -> Unit
) {
    val ctx = LocalContext.current
    var last by remember { mutableStateOf<FileRef?>(null) }
    var box by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(AppSettings.lastTick, AppSettings.deviceSource) {
        while (true) {
            last = withContext(Dispatchers.IO) { AppSettings.resolveLast(ctx) }
            delay(3000)
        }
    }
    DisposableEffect(Unit) { onDispose { DropBridge.armed.value = null } }

    Box(modifier.onSizeChanged { box = it }) {
        GeckoAccount(
            account = account,
            sessionHolder = sessionHolder,
            modifier = Modifier.fillMaxSize(),
            setProgress = setProgress,
            setStatus = setStatus,
            setCanBack = setCanBack
        )
        val items = ArrayList<Pair<String, FileRef>>()
        if (AppSettings.showLast) last?.let { items.add("LAST" to it) }
        AppSettings.pinned.forEach { items.add("PIN" to it) }
        items.forEachIndexed { i, item ->
            key(item.first + item.second.uri.toString()) {
                FileBubble(item.first, item.second, i, box) { f, x, y -> DropBridge.sendDrop(ctx, f, x, y) }
            }
        }
    }
}

@Composable
fun FileBubble(
    kind: String,
    file: FileRef,
    index: Int,
    box: IntSize,
    onDrop: (FileRef, Float, Float) -> Unit
) {
    val density = LocalDensity.current
    val size = AppSettings.sizeDp
    val sizePx = with(density) { size.dp.toPx() }
    val rowPx = with(density) { (size + 34).dp.toPx() }
    val marginPx = with(density) { 8.dp.toPx() }
    val homeX = if (AppSettings.rightSide) box.width - sizePx - marginPx else marginPx
    val homeY = box.height * 0.28f + index * rowPx
    var drag by remember { mutableStateOf<Offset?>(null) }
    val pos = drag ?: Offset(homeX, homeY)
    val isArmed = DropBridge.armed.value?.uri == file.uri
    val ext = file.name.substringAfterLast('.', "").take(5).uppercase().ifEmpty { "FILE" }
    val bg = if (kind == "LAST") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer

    Column(
        Modifier
            .offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
            .zIndex(if (drag != null) 2f else 1f)
            .pointerInput(file.uri) {
                detectTapGestures(onTap = {
                    val armedNow = DropBridge.armed.value?.uri == file.uri
                    DropBridge.armed.value = if (armedNow) null else file
                    DropBridge.status?.invoke(
                        if (armedNow) "Disarmed." else "Armed: ${file.name}. Now tap Attach in Claude."
                    )
                })
            }
            .pointerInput(file.uri, homeX, homeY) {
                detectDragGestures(
                    onDragStart = { drag = Offset(homeX, homeY) },
                    onDragEnd = {
                        val p = drag
                        drag = null
                        if (p != null) {
                            val dx = p.x - homeX
                            val dy = p.y - homeY
                            if (dx * dx + dy * dy > sizePx * sizePx) {
                                onDrop(file, p.x + sizePx / 2, p.y + sizePx / 2)
                            }
                        }
                    },
                    onDragCancel = { drag = null }
                ) { change, amount ->
                    change.consume()
                    val c = drag ?: return@detectDragGestures
                    drag = Offset(
                        (c.x + amount.x).coerceIn(0f, (box.width - sizePx).coerceAtLeast(0f)),
                        (c.y + amount.y).coerceIn(0f, (box.height - sizePx).coerceAtLeast(0f))
                    )
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = CircleShape,
            color = bg,
            shadowElevation = if (drag != null) 12.dp else 4.dp,
            border = if (isArmed) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else null,
            modifier = Modifier.size(size.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(ext, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(if (isArmed) "ARMED" else kind, fontSize = 8.sp)
                }
            }
        }
        Text(
            file.name,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .width((size + 20).dp)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
        )
    }
}

@Composable
fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(sub, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onClick() }, verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    BackHandler { AppSettings.showSettings = false }
    var allFiles by remember { mutableStateOf(AppSettings.hasAllFiles()) }
    LaunchedEffect(Unit) {
        while (true) {
            allFiles = AppSettings.hasAllFiles()
            delay(1000)
        }
    }

    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val uris = ArrayList<Uri>()
            val cd = res.data?.clipData
            if (cd != null) {
                for (k in 0 until cd.itemCount) cd.getItemAt(k).uri?.let { uris.add(it) }
            } else {
                res.data?.data?.let { uris.add(it) }
            }
            val list = AppSettings.pinned.toMutableList()
            uris.forEach { u ->
                try {
                    ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Throwable) { }
                if (list.none { it.uri == u }) list.add(FileRef(u, displayName(ctx, u)))
            }
            AppSettings.savePinned(list)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { TextButton(onClick = { AppSettings.showSettings = false }) { Text("Back") } }
            )
        }
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(horizontal = 16.dp).verticalScroll(rememberScrollState())
        ) {
            Text("File bubbles", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(4.dp))
            Text(
                "Drag a bubble onto the Claude page and let go to drop the file in, like on a PC. " +
                    "Or tap a bubble to arm it: the next Attach press fills the file automatically.",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(12.dp))

            SwitchRow("Last downloaded file bubble", "Always shows your newest download.", AppSettings.showLast) {
                AppSettings.setShowLast(it)
            }
            Text("Where \"last downloaded\" comes from", style = MaterialTheme.typography.titleSmall)
            RadioRow("Downloads made inside this app", !AppSettings.deviceSource) { AppSettings.setDeviceSource(false) }
            RadioRow("Whole phone Downloads folder", AppSettings.deviceSource) { AppSettings.setDeviceSource(true) }
            if (AppSettings.deviceSource && !allFiles) {
                Text(
                    "This needs \"All files access\" for the app (Android 11 or newer).",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(onClick = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        try {
                            ctx.startActivity(
                                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))
                            )
                        } catch (e: Throwable) {
                            try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (e2: Throwable) { }
                        }
                    }
                }) { Text("Grant file access") }
            }
            if (AppSettings.deviceSource && allFiles) {
                Text("File access granted.", style = MaterialTheme.typography.bodySmall)
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            Text("Pinned file bubbles", style = MaterialTheme.typography.titleMedium)
            Text("Each pinned file gets its own bubble that never changes.", style = MaterialTheme.typography.bodySmall)
            AppSettings.pinned.forEach { f ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(f.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { AppSettings.savePinned(AppSettings.pinned.filterNot { it.uri == f.uri }) }) {
                        Text("Remove")
                    }
                }
            }
            Button(onClick = {
                pickLauncher.launch(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                )
            }) { Text("+ Pin a file") }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            SwitchRow(
                "Keep file armed after attaching",
                "Handy when you attach the same file in many chats.",
                AppSettings.keepArmed
            ) { AppSettings.setKeepArmed(it) }

            Text("Bubble size: ${AppSettings.sizeDp} dp", style = MaterialTheme.typography.titleSmall)
            Slider(
                value = AppSettings.sizeDp.toFloat(),
                onValueChange = { AppSettings.setSize(it.roundToInt()) },
                valueRange = 44f..96f
            )
            Text("Bubble side", style = MaterialTheme.typography.titleSmall)
            RadioRow("Right", AppSettings.rightSide) { AppSettings.setRight(true) }
            RadioRow("Left", !AppSettings.rightSide) { AppSettings.setRight(false) }
            Spacer(Modifier.height(32.dp))
        }
    }
}