package com.weworkshop.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.app.WallpaperManager
import android.widget.Toast
import android.content.Intent as AndroidIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.weworkshop.app.R
import com.weworkshop.app.scene.NativeScene
import com.weworkshop.app.scene.SceneAssetsImporter
import com.weworkshop.app.scene.SceneWallpaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import java.io.File

fun setSceneWallpaper(ctx: Context, project: File) {
    val intent = SceneWallpaper.prepare(ctx, project)
    try {
        ctx.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        try {
            ctx.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            Toast.makeText(ctx, ctx.getString(R.string.pick_in_list), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, ctx.getString(R.string.live_unsupported), Toast.LENGTH_LONG).show()
        }
    }
}

/** Explains what the native renderer needs (assets folder) and what it cannot draw for this scene yet. */
@Composable
fun SceneNativeNotes(ctx: Context, project: File) {
    var fontsPicked by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val issues by produceState<List<String>?>(null, project, fontsPicked) {
        value = withContext(Dispatchers.IO) {
            if (!NativeScene.available) emptyList()
            else NativeScene.check(project.absolutePath, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val small = MaterialTheme.typography.bodySmall
        val dim = MaterialTheme.colorScheme.onSurfaceVariant
        if (!NativeScene.available) {
            Text(stringResource(R.string.scene_native_unavailable), style = small, color = MaterialTheme.colorScheme.error)
            return@Column
        }
        Text(stringResource(R.string.scene_native_note), style = small, color = dim)
        if (!SceneWallpaper.assetsReady(ctx)) {
            Text(
                stringResource(R.string.scene_assets_missing, SceneWallpaper.assetsDir(ctx).absolutePath),
                style = small, color = MaterialTheme.colorScheme.error,
            )
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) {
                    runCatching {
                        ctx.contentResolver.takePersistableUriPermission(uri, AndroidIntent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    SceneAssetsImporter.import(ctx, uri)
                }
            }
            val importState by SceneAssetsImporter.state.collectAsState()
            OutlinedButton(
                onClick = { picker.launch(null) },
                enabled = importState !is SceneAssetsImporter.State.Running,
            ) { Text(stringResource(R.string.scene_assets_import)) }
            when (val st = importState) {
                is SceneAssetsImporter.State.Running ->
                    Text(stringResource(R.string.scene_assets_importing, st.done), style = small, color = dim)
                is SceneAssetsImporter.State.Done ->
                    Text(stringResource(R.string.scene_assets_imported, st.count), style = small, color = dim)
                is SceneAssetsImporter.State.Failed ->
                    Text(stringResource(R.string.scene_assets_import_failed, st.msg), style = small, color = MaterialTheme.colorScheme.error)
                else -> {}
            }
        }
        val all = issues.orEmpty()
        val list = all.filterNot { it.startsWith("font:") }
        // WE-ANDROID: fonts the wallpaper names but doesn't ship; the user picks a file for each once.
        for (font in all.filter { it.startsWith("font:") }.map { it.removePrefix("font:").trim() }) {
            val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null && !font.contains("..")) {
                    val ok = runCatching {
                        val target = File(SceneWallpaper.assetsDir(ctx), font).apply { parentFile?.mkdirs() }
                        ctx.contentResolver.openInputStream(uri)?.use { i -> target.outputStream().use { i.copyTo(it) } }
                    }.isSuccess
                    Toast.makeText(ctx, ctx.getString(if (ok) R.string.font_picked else R.string.font_pick_failed), Toast.LENGTH_LONG).show()
                    fontsPicked++
                }
            }
            Text(stringResource(R.string.font_missing, font.substringAfterLast('/')), style = small, color = dim)
            OutlinedButton(onClick = { fontPicker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.font_pick)) }
        }
        val err = list.firstOrNull { it.startsWith("ERROR:") }
        if (err != null) {
            Text(stringResource(R.string.scene_cannot_open, err.removePrefix("ERROR:").trim()), style = small, color = MaterialTheme.colorScheme.error)
        } else if (list.isNotEmpty()) {
            Text(stringResource(R.string.scene_unsupported, list.joinToString(", ")), style = small, color = dim)
        }
    }
}


/** Framing controls: the global ones (project == null) or one wallpaper's own, with its layer list. */
@Composable
fun SceneFrameControls(ctx: Context, project: File?) {
    val path = project?.absolutePath
    var rev by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val own = path != null && androidx.compose.runtime.remember(rev) { SceneWallpaper.hasOverride(ctx, path) }
    val f = androidx.compose.runtime.remember(rev, own) { SceneWallpaper.framing(ctx, path ?: "", own) }
    val names by produceState<List<String>>(emptyList(), path) {
        value = if (path == null) emptyList() else withContext(Dispatchers.IO) {
            NativeScene.layerNames(path, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath)
        }
    }
    fun set(field: String, v: Any) { SceneWallpaper.put(ctx, path, field, v); rev++ }
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(androidx.compose.ui.Modifier.weight(1f)) {
                Text(stringResource(R.string.frame_clamp))
                Text(stringResource(R.string.frame_clamp_info), style = small, color = dim)
            }
            androidx.compose.material3.Switch(checked = f.clamp, onCheckedChange = { set("clamp", it) })
        }
        FrameSlider(R.string.frame_shift, f.dx, -100..100, 0, own) { set("dx", it) }
        FrameSlider(R.string.frame_zoom, f.zoom, 50..200, 100, own) { set("zoom", it) }
        if (path != null && names.isNotEmpty()) {
            var open by androidx.compose.runtime.remember(path) { androidx.compose.runtime.mutableStateOf(false) }
            androidx.compose.material3.TextButton(onClick = { open = !open }) {
                Text(stringResource(R.string.frame_layers) + " (" + names.count { it in f.hidden } + "/" + names.size + ")" + if (open) "  ▲" else "  ▼")
            }
            if (open) names.forEach { n ->
                androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(n in f.hidden, onCheckedChange = {
                        SceneWallpaper.setHidden(ctx, path, if (it) f.hidden + n else f.hidden - n); rev++
                    })
                    Text(n, style = small)
                }
            }
        }
    }
}

/** A labelled slider whose value can also be tapped and typed, with a reset to [default]. */
@Composable
private fun FrameSlider(label: Int, value: Int, range: IntRange, default: Int, key: Any, onCommit: (Int) -> Unit) {
    var live by androidx.compose.runtime.remember(value, key) { androidx.compose.runtime.mutableFloatStateOf(value.toFloat()) }
    var editing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        androidx.compose.material3.TextButton(onClick = { editing = true }) {
            Text(stringResource(label, live.toInt()))
        }
        androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.weight(1f))
        androidx.compose.material3.TextButton(onClick = { live = default.toFloat(); onCommit(default) }, enabled = live.toInt() != default) {
            Text(stringResource(R.string.frame_reset))
        }
    }
    androidx.compose.material3.Slider(live, { live = it }, valueRange = range.first.toFloat()..range.last.toFloat(),
        onValueChangeFinished = { onCommit(live.toInt()) })
    if (editing) {
        var text by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(value.toString()) }
        val parsed = text.trim().toIntOrNull()
        val valid = parsed != null && parsed in range
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.frame_enter_value, range.first, range.last)) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true, isError = !valid,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(enabled = valid, onClick = { live = parsed!!.toFloat(); onCommit(parsed); editing = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { editing = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

/** Crop, zoom and flips of one video, saved per video; opens the crop editor over the page. */
@Composable
fun VideoTransformControl(ctx: Context, video: File) {
    val W = com.weworkshop.app.wallpaper.WallpaperPrefs
    var look by androidx.compose.runtime.remember(video.absolutePath) { androidx.compose.runtime.mutableStateOf(W.lookOf(ctx, video.absolutePath)) }
    var editing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val aspect = androidx.compose.runtime.remember { com.weworkshop.app.wallpaper.screenAspect(ctx) }
    val frame by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(null, video.absolutePath) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.weworkshop.app.wallpaper.loadPreviewFrame(video) }
    }
    com.weworkshop.app.wallpaper.TransformCard(frame, look, aspect, onEdit = { editing = true }) {
        look = look.copy(rotation = 0, flipH = false, flipV = false, zoom = 1f, panX = 0f, panY = 0f)
        W.setGeometry(ctx, video.absolutePath, look)
    }
    if (editing) androidx.compose.ui.window.Dialog(
        onDismissRequest = { editing = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        com.weworkshop.app.wallpaper.CropEditorScreen(
            frame, look, aspect,
            onDone = { look = it; W.setGeometry(ctx, video.absolutePath, it); editing = false },
            onCancel = { editing = false },
        )
    }
}

/** WE-ANDROID: sound, status-bar text color and shade/blur/saturation/upscale of ONE video wallpaper (nothing global). */
@Composable
fun VideoLookControl(ctx: Context, video: File) {
    val W = com.weworkshop.app.wallpaper.WallpaperPrefs
    val path = video.absolutePath
    var muted by androidx.compose.runtime.remember(path) { androidx.compose.runtime.mutableStateOf(W.muted(ctx, path)) }
    var text by androidx.compose.runtime.remember(path) { androidx.compose.runtime.mutableStateOf(W.statusText(ctx, path)) }
    var look by androidx.compose.runtime.remember(path) { androidx.compose.runtime.mutableStateOf(W.lookOf(ctx, path)) }
    fun save(l: com.weworkshop.app.wallpaper.WallpaperLook) { look = l; W.setEffects(ctx, path, l) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().clickable { muted = !muted; W.setMuted(ctx, path, muted) }, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.wp_muted), Modifier.weight(1f))
            androidx.compose.material3.Switch(checked = muted, onCheckedChange = { muted = it; W.setMuted(ctx, path, it) })
        }
        Text(stringResource(R.string.wp_status_text), style = MaterialTheme.typography.titleSmall)
        androidx.compose.foundation.layout.Row(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(W.TEXT_AUTO to R.string.wp_status_auto, W.TEXT_DARK to R.string.wp_status_dark, W.TEXT_LIGHT to R.string.wp_status_light).forEach { (v, l) ->
                androidx.compose.material3.FilterChip(selected = text == v, onClick = { text = v; W.setStatusText(ctx, path, v) }, label = { Text(stringResource(l)) })
            }
        }
        Text(stringResource(R.string.wp_effects), style = MaterialTheme.typography.titleSmall)
        @Composable fun slider(label: Int, v: Int, r: IntRange, set: (Int) -> com.weworkshop.app.wallpaper.WallpaperLook) {
            var d by androidx.compose.runtime.remember(path, v) { androidx.compose.runtime.mutableFloatStateOf(v.toFloat()) }
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(stringResource(label), Modifier.weight(1f)); Text("${d.toInt()}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            androidx.compose.material3.Slider(value = d, onValueChange = { d = it }, onValueChangeFinished = { save(set(d.toInt())) }, valueRange = r.first.toFloat()..r.last.toFloat())
        }
        slider(R.string.wp_shade, look.shade, 0..100) { look.copy(shade = it) }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false to R.string.wp_shade_black, true to R.string.wp_shade_white).forEach { (w, l) ->
                androidx.compose.material3.FilterChip(selected = look.shadeWhite == w, onClick = { save(look.copy(shadeWhite = w)) }, label = { Text(stringResource(l)) })
            }
        }
        Text(stringResource(R.string.wp_shade_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        slider(R.string.wp_blur, look.blur, 0..100) { look.copy(blur = it) }
        slider(R.string.wp_saturation, look.saturation, 0..200) { look.copy(saturation = it) }
        androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().clickable { save(look.copy(upscale = !look.upscale)) }, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.wp_upscale))
                Text(stringResource(if (look.blur > 0) R.string.wp_upscale_blur else R.string.wp_upscale_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            androidx.compose.material3.Switch(checked = look.upscale, onCheckedChange = { save(look.copy(upscale = it)) })
        }
    }
}

/** One collapsible place for everything that adjusts how a downloaded wallpaper looks or reacts. */
@Composable
fun AdjustPanel(content: @Composable () -> Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.adjust_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(if (open) "\u25B2" else "\u25BC", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // WE-ANDROID: smaller type inside the panel (a wallpaper can have well over a hundred properties).
        if (open) {
            val t = MaterialTheme.typography
            val sm = { st: androidx.compose.ui.text.TextStyle, sp: Float -> st.copy(fontSize = sp.sp, lineHeight = (sp + 4).sp) }
            MaterialTheme(typography = t.copy(
                titleSmall = sm(t.titleSmall, 13f), bodyLarge = sm(t.bodyLarge, 13f), bodyMedium = sm(t.bodyMedium, 12f),
                bodySmall = sm(t.bodySmall, 10.5f), labelLarge = sm(t.labelLarge, 12f), labelMedium = sm(t.labelMedium, 11f),
            )) {
                androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
                }
            }
        }
    }
}

/** Brightness of one wallpaper (any type) in percent, 50..300; tap the value to type it. */
@Composable
fun BrightnessControl(ctx: Context, id: String) {
    val O = com.weworkshop.app.wallpaper.Orientation
    var value by androidx.compose.runtime.remember(id) { androidx.compose.runtime.mutableIntStateOf(O.brightness(ctx, id)) }
    var typing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var text by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.bright_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            androidx.compose.material3.TextButton(onClick = { text = value.toString(); typing = true }) { Text("$value%") }
            androidx.compose.material3.TextButton(onClick = { value = 100; O.setBrightness(ctx, id, 100) }, enabled = value != 100) { Text(stringResource(R.string.bright_reset)) }
        }
        androidx.compose.material3.Slider(
            value = value.toFloat(), onValueChange = { value = it.toInt() },
            onValueChangeFinished = { O.setBrightness(ctx, id, value) },
            valueRange = 50f..300f,
        )
    }
    if (typing) androidx.compose.material3.AlertDialog(
        onDismissRequest = { typing = false },
        title = { Text(stringResource(R.string.bright_title)) },
        text = { androidx.compose.material3.OutlinedTextField(value = text, onValueChange = { text = it.filter(Char::isDigit).take(3) }, singleLine = true, suffix = { Text("%") }) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = {
            text.toIntOrNull()?.let { value = it.coerceIn(50, 300); O.setBrightness(ctx, id, value) }
            typing = false
        }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { typing = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
}

/** Render orientation of one wallpaper (any type): 0/90/180/270 degrees or follow the phone. */
@Composable
fun OrientationControl(ctx: Context, id: String) {
    var value by androidx.compose.runtime.remember(id) { androidx.compose.runtime.mutableIntStateOf(com.weworkshop.app.wallpaper.Orientation.get(ctx, id)) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.orient_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.orient_info), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.layout.Row(
            Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            com.weworkshop.app.wallpaper.Orientation.CHOICES.forEach { o ->
                androidx.compose.material3.FilterChip(
                    selected = value == o,
                    onClick = { value = o; com.weworkshop.app.wallpaper.Orientation.set(ctx, id, o) },
                    label = {
                        Text(stringResource(when (o) {
                            0 -> R.string.orient_0
                            90 -> R.string.orient_90
                            180 -> R.string.orient_180
                            270 -> R.string.orient_270
                            else -> R.string.orient_auto
                        }))
                    },
                )
            }
        }
    }
}


/** Whether touches reach a Web wallpaper's page (per wallpaper, on by default). */
@Composable
fun WebTouchControl(ctx: Context, id: String, info: Int = R.string.web_touch_info) {
    var on by androidx.compose.runtime.remember(id) { androidx.compose.runtime.mutableStateOf(com.weworkshop.app.wallpaper.WebWallpaper.touchEnabled(ctx, id)) }
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.web_touch_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(info), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Switch(checked = on, onCheckedChange = { on = it; com.weworkshop.app.wallpaper.WebWallpaper.setTouchEnabled(ctx, id, it) })
    }
}

/** The wallpaper's own user properties (colours, switches, sliders, choices), collapsed by default. */
@Composable
fun SceneProperties(ctx: Context, project: File) {
    val path = project.absolutePath
    val list by produceState<List<org.json.JSONObject>>(emptyList(), path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val a = org.json.JSONArray(NativeScene.properties(path, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath))
                List(a.length()) { a.getJSONObject(it) }
            }.getOrDefault(emptyList())
        }
    }
    if (list.isEmpty()) return
    var rev by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var open by androidx.compose.runtime.remember(path) { androidx.compose.runtime.mutableStateOf(false) }
    val edits = androidx.compose.runtime.remember(rev) { runCatching { org.json.JSONObject(SceneWallpaper.props(ctx, path) ?: "{}") }.getOrDefault(org.json.JSONObject()) }
    fun save(o: org.json.JSONObject) { SceneWallpaper.setProps(ctx, path, o.toString()); rev++ }
    fun put(k: String, v: Any?) { val o = org.json.JSONObject(edits.toString()); o.put(k, v); save(o) }
    fun clear(k: String) { val o = org.json.JSONObject(edits.toString()); o.remove(k); save(o) }
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.material3.TextButton(onClick = { open = !open }) {
            Text(stringResource(R.string.props_title) + " (" + edits.length() + "/" + list.size + ")" + if (open) "  ▲" else "  ▼")
        }
        if (open) {
            Text(stringResource(R.string.props_info), style = small, color = dim)
            androidx.compose.material3.TextButton(onClick = { save(org.json.JSONObject()) }, enabled = edits.length() > 0) {
                Text(stringResource(R.string.props_reset_all))
            }
            list.forEach { pr ->
                val key = pr.getString("key")
                val label = cleanLabel(pr.optString("label"), key)
                val def = pr.opt("def")
                val cur = if (edits.has(key)) edits.get(key) else def
                val edited = edits.has(key)
                when (pr.getString("kind")) {
                    "bool" -> androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        androidx.compose.material3.Switch(checked = cur == true, onCheckedChange = { put(key, it) })
                    }
                    "slider" -> {
                        val lo = pr.getDouble("min"); val hi = pr.getDouble("max"); val frac = pr.optBoolean("frac")
                        val v = (cur as? Number)?.toDouble() ?: lo
                        var live by androidx.compose.runtime.remember(v, rev) { androidx.compose.runtime.mutableFloatStateOf(v.toFloat()) }
                        var editing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        fun fmt(x: Double) = if (frac) "%.2f".format(x) else x.toLong().toString()
                        fun commit(x: Double) { val c = x.coerceIn(lo, hi); put(key, if (frac) c else c.toLong()) }
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            androidx.compose.material3.TextButton(onClick = { editing = true }) { Text(label + ": " + fmt(live.toDouble())) }
                            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                            androidx.compose.material3.TextButton(onClick = { clear(key) }, enabled = edited) { Text(stringResource(R.string.frame_reset)) }
                        }
                        androidx.compose.material3.Slider(live, { live = it }, valueRange = lo.toFloat()..hi.toFloat(),
                            onValueChangeFinished = { commit(if (frac) live.toDouble() else Math.round(live).toDouble()) })
                        if (editing) {
                            var text by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(fmt(v)) }
                            val parsed = text.trim().toDoubleOrNull()
                            val ok = parsed != null && parsed in lo..hi && (frac || parsed == Math.floor(parsed))
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { editing = false },
                                title = { Text(stringResource(R.string.frame_enter_value, lo.toInt(), hi.toInt())) },
                                text = { androidx.compose.material3.OutlinedTextField(text, { text = it }, singleLine = true, isError = !ok,
                                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal)) },
                                confirmButton = { androidx.compose.material3.TextButton(enabled = ok, onClick = { commit(parsed!!); editing = false }) { Text(stringResource(android.R.string.ok)) } },
                                dismissButton = { androidx.compose.material3.TextButton(onClick = { editing = false }) { Text(stringResource(android.R.string.cancel)) } },
                            )
                        }
                    }
                    "color" -> {
                        val rgb = (cur as? String)?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size >= 3 } ?: listOf(0f, 0f, 0f)
                        fun hex(f: Float) = "%02X".format((f.coerceIn(0f, 1f) * 255f + 0.5f).toInt())
                        val shown = "#" + hex(rgb[0]) + hex(rgb[1]) + hex(rgb[2])
                        var text by androidx.compose.runtime.remember(shown, rev) { androidx.compose.runtime.mutableStateOf(shown) }
                        val parsed = Regex("^#?([0-9a-fA-F]{6})$").matchEntire(text.trim())?.groupValues?.get(1)
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.foundation.layout.Box(Modifier.size(28.dp).background(androidx.compose.ui.graphics.Color(rgb[0], rgb[1], rgb[2])))
                            Text(label, Modifier.weight(1f))
                            androidx.compose.material3.OutlinedTextField(text, {
                                text = it
                                Regex("^#?([0-9a-fA-F]{6})$").matchEntire(it.trim())?.groupValues?.get(1)?.let { h ->
                                    val c = { i: Int -> "%.4f".format(h.substring(i, i + 2).toInt(16) / 255f) }
                                    put(key, c(0) + " " + c(2) + " " + c(4))
                                }
                            }, singleLine = true, isError = parsed == null, modifier = Modifier.width(130.dp))
                            androidx.compose.material3.TextButton(onClick = { clear(key) }, enabled = edited) { Text(stringResource(R.string.frame_reset)) }
                        }
                    }
                    "combo" -> {
                        val ch = pr.getJSONArray("choices")
                        var menu by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        val now = (0 until ch.length()).map { ch.getJSONObject(it) }.firstOrNull { it.get("value").toString() == cur.toString() }?.optString("label")?.let { cleanLabel(it) } ?: cur.toString()
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            androidx.compose.foundation.layout.Box {
                                androidx.compose.material3.OutlinedButton(onClick = { menu = true }) { Text(now) }
                                androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                                    for (i in 0 until ch.length()) {
                                        val c = ch.getJSONObject(i)
                                        androidx.compose.material3.DropdownMenuItem(text = { Text(cleanLabel(c.optString("label"))) }, onClick = { put(key, c.get("value")); menu = false })
                                    }
                                }
                            }
                        }
                    }
                    "text" -> {
                        var text by androidx.compose.runtime.remember(cur, rev) { androidx.compose.runtime.mutableStateOf(cur?.toString() ?: "") }
                        androidx.compose.material3.OutlinedTextField(text, { text = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            trailingIcon = { androidx.compose.material3.TextButton(onClick = { put(key, text) }, enabled = text != (cur?.toString() ?: "")) { Text(stringResource(android.R.string.ok)) } })
                    }
                }
            }
        }
    }
}


/**
 * WE-ANDROID: a property/option name as shown to the user. Workshop labels carry HTML ("<br />中文<br />English<br />"),
 * bilingual lines, or the editor's own keys ("ui_browse_properties_scheme_color"); this strips the markup, picks the line
 * that matches the phone's language, and turns a "ui_*" key into words.
 */
fun cleanLabel(raw: String, key: String = ""): String {
    var t = raw.replace(Regex("(?i)<\\s*(br|/p|/h\\d|/div|/li)\\s*/?>"), "\n").replace(Regex("<[^>]*>"), "")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
    val lines = t.lines().map { it.replace(Regex("^[\\s\\u25CF\\u2022*\\-]+"), "").trim() }.filter { it.isNotEmpty() }
    val zh = java.util.Locale.getDefault().language == "zh"
    val cjk = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uff00-\\uffef]")
    t = when {
        lines.isEmpty() -> ""
        lines.size in 2..3 -> (if (zh) lines.firstOrNull { cjk.containsMatchIn(it) } else lines.firstOrNull { !cjk.containsMatchIn(it) }) ?: lines.first()
        else -> lines.joinToString(" ")
    }.trim()
    if (t.startsWith("ui_")) {
        val zhNames = mapOf("scheme_color" to "\u4e3b\u9898\u8272", "playback_rate" to "\u64ad\u653e\u901f\u5ea6", "volume" to "\u97f3\u91cf", "speed" to "\u901f\u5ea6", "color" to "\u989c\u8272")
        val bare = t.removePrefix("ui_browse_properties_").removePrefix("ui_editor_properties_").removePrefix("ui_")
        t = if (zh) zhNames[bare] ?: bare.replace('_', ' ') else bare.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
    return t.ifBlank { key }
}

/** WE-ANDROID: a Web wallpaper's user properties (all seven types) from project.json; edits are stored per wallpaper id and pushed live to the page. */
@Composable
fun WebProperties(ctx: Context, id: String, page: File, preset: File?) {
    val root = remember(page) { com.weworkshop.app.wallpaper.WebMusicDriver.rootOf(page) }
    val list = remember(root, preset) { com.weworkshop.app.wallpaper.WebMusicDriver.uiProperties(root, preset) }
    if (list.isEmpty()) return
    var rev by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var open by androidx.compose.runtime.remember(id) { androidx.compose.runtime.mutableStateOf(false) }
    val edits = androidx.compose.runtime.remember(rev) { com.weworkshop.app.wallpaper.WebMusicDriver.edits(ctx, id) }
    fun save(o: org.json.JSONObject) { com.weworkshop.app.wallpaper.WebMusicDriver.setEdits(ctx, id, o); rev++ }
    fun put(k: String, v: Any?) { val o = org.json.JSONObject(edits.toString()); o.put(k, v); save(o) }
    fun clear(k: String) { val o = org.json.JSONObject(edits.toString()); o.remove(k); save(o) }
    var pickKey by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun imported(key: String, v: String?) { if (v != null) put(key, v) else Toast.makeText(ctx, R.string.web_prop_import_failed, Toast.LENGTH_SHORT).show() }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val k = pickKey; if (uri != null && k != null) scope.launch { imported(k, withContext(Dispatchers.IO) { com.weworkshop.app.wallpaper.WebMusicDriver.importFile(ctx, id, k, uri) }) }
    }
    val dirPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val k = pickKey; if (uri != null && k != null) scope.launch { imported(k, withContext(Dispatchers.IO) { com.weworkshop.app.wallpaper.WebMusicDriver.importTree(ctx, id, k, uri) }) }
    }
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.material3.TextButton(onClick = { open = !open }) {
            Text(stringResource(R.string.props_title) + " (" + edits.length() + "/" + list.size + ")" + if (open) "  ▲" else "  ▼")
        }
        if (open) {
            Text(stringResource(R.string.web_props_info), style = small, color = dim)
            androidx.compose.material3.TextButton(onClick = { save(org.json.JSONObject()) }, enabled = edits.length() > 0) { Text(stringResource(R.string.props_reset_all)) }
            list.forEach { pr ->
                val key = pr.getString("key")
                val label = cleanLabel(pr.optString("text"), key)
                val cur = if (edits.has(key)) edits.get(key) else pr.opt("value")
                val edited = edits.has(key)
                when (pr.optString("type")) {
                    "bool" -> androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        androidx.compose.material3.Switch(checked = cur == true, onCheckedChange = { put(key, it) })
                    }
                    "slider" -> {
                        val lo = pr.optDouble("min", 0.0); val hi = pr.optDouble("max", 100.0).coerceAtLeast(lo + 1e-6)
                        val step = pr.optDouble("step", 0.0)
                        val v = (cur as? Number)?.toDouble() ?: lo
                        var live by androidx.compose.runtime.remember(v, rev) { androidx.compose.runtime.mutableFloatStateOf(v.toFloat()) }
                        fun snap(x: Double) = (if (step > 0) lo + Math.round((x - lo) / step) * step else x).coerceIn(lo, hi)
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label + ": " + "%.2f".format(java.util.Locale.US, live.toDouble()).trimEnd('0').trimEnd('.'), Modifier.weight(1f))
                            androidx.compose.material3.TextButton(onClick = { clear(key) }, enabled = edited) { Text(stringResource(R.string.frame_reset)) }
                        }
                        androidx.compose.material3.Slider(live, { live = it }, valueRange = lo.toFloat()..hi.toFloat(), onValueChangeFinished = { put(key, snap(live.toDouble())) })
                    }
                    "color" -> {
                        val rgb = (cur as? String)?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size >= 3 } ?: listOf(0f, 0f, 0f)
                        fun hex(f: Float) = "%02X".format((f.coerceIn(0f, 1f) * 255f + 0.5f).toInt())
                        val shown = "#" + hex(rgb[0]) + hex(rgb[1]) + hex(rgb[2])
                        var text by androidx.compose.runtime.remember(shown, rev) { androidx.compose.runtime.mutableStateOf(shown) }
                        val re = Regex("^#?([0-9a-fA-F]{6})$")
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.foundation.layout.Box(Modifier.size(28.dp).background(androidx.compose.ui.graphics.Color(rgb[0].coerceIn(0f, 1f), rgb[1].coerceIn(0f, 1f), rgb[2].coerceIn(0f, 1f))))
                            Text(label, Modifier.weight(1f))
                            androidx.compose.material3.OutlinedTextField(text, {
                                text = it
                                re.matchEntire(it.trim())?.groupValues?.get(1)?.let { h ->
                                    val c = { i: Int -> "%.4f".format(java.util.Locale.US, h.substring(i, i + 2).toInt(16) / 255f) }
                                    put(key, c(0) + " " + c(2) + " " + c(4))
                                }
                            }, singleLine = true, isError = re.matchEntire(text.trim()) == null, modifier = Modifier.width(130.dp))
                            androidx.compose.material3.TextButton(onClick = { clear(key) }, enabled = edited) { Text(stringResource(R.string.frame_reset)) }
                        }
                    }
                    "combo" -> {
                        val ch = pr.optJSONArray("options") ?: org.json.JSONArray()
                        var menu by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        val now = (0 until ch.length()).map { ch.getJSONObject(it) }.firstOrNull { it.opt("value").toString() == cur.toString() }?.optString("label")?.let { cleanLabel(it) } ?: cur.toString()
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            androidx.compose.foundation.layout.Box {
                                androidx.compose.material3.OutlinedButton(onClick = { menu = true }) { Text(now) }
                                androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                                    for (i in 0 until ch.length()) {
                                        val c = ch.getJSONObject(i)
                                        androidx.compose.material3.DropdownMenuItem(text = { Text(cleanLabel(c.optString("label"))) }, onClick = { put(key, c.get("value")); menu = false })
                                    }
                                }
                            }
                        }
                    }
                    "textinput" -> {
                        var text by androidx.compose.runtime.remember(cur, rev) { androidx.compose.runtime.mutableStateOf(cur?.toString() ?: "") }
                        androidx.compose.material3.OutlinedTextField(text, { text = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            trailingIcon = { androidx.compose.material3.TextButton(onClick = { put(key, text) }, enabled = text != (cur?.toString() ?: "")) { Text(stringResource(android.R.string.ok)) } })
                    }
                    "file", "directory" -> {
                        val dir = pr.optString("type") == "directory"
                        val shown = cur?.toString().orEmpty().let { if (it.startsWith(com.weworkshop.app.wallpaper.WebMusicDriver.USER_PREFIX)) it.substringAfterLast('/').let { n -> if (dir) stringResource(R.string.web_prop_picked_folder) else n } else it }
                        Column {
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            if (shown.isNotBlank()) Text(shown, style = small, color = dim)
                            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { pickKey = key; if (dir) dirPicker.launch(null) else filePicker.launch(arrayOf("*/*")) }) {
                                    Text(stringResource(if (dir) R.string.web_prop_choose_folder else R.string.web_prop_choose_file))
                                }
                                androidx.compose.material3.TextButton(onClick = { clear(key) }, enabled = edited) { Text(stringResource(R.string.frame_reset)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
