package com.weworkshop.app.wallpaper

import android.annotation.SuppressLint
import android.app.Presentation
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.ColorMatrix
import android.graphics.Paint
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import com.weworkshop.app.download.DownloadManager
import org.json.JSONObject
import java.io.File

/** Helpers for Wallpaper Engine "Web" wallpapers (an index.html page plus assets). */
object WebWallpaper {
    private const val PREFS = "web_wallpaper"
    const val KEY_PATH = "page_path"
    const val KEY_PRESET = "preset_dir"

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The page to load: project.json's "file", else index.html, else the shallowest .html file. */
    fun entryFile(id: Long): File? {
        val dir = DownloadManager.contentDir(id)
        val name = runCatching {
            JSONObject(File(dir, "project.json").readText().trimStart('\uFEFF')).optString("file")
        }.getOrNull()
        name?.takeIf { it.isNotBlank() }?.let { File(dir, it) }?.takeIf { it.isFile }?.let { return it }
        val html = DownloadManager.contentFiles(id).filter { it.extension.lowercase() in setOf("html", "htm") }
        return html.firstOrNull { it.name.equals("index.html", true) }
            ?: html.minByOrNull { it.absolutePath.length }
    }

    /**
     * What to run for [id]: its own page, or (for a preset) the page of the wallpaper it depends on plus the
     * preset's folder. Null if there is nothing to run (e.g. the dependency is not downloaded).
     */
    fun resolve(id: Long, type: String? = null): Pair<File, File?>? {
        // A preset's project.json has no usable "type", so decide by its "dependency" instead.
        val dep = dependencyId(id)
        if (dep == null) return if (type.equals("Web", true)) entryFile(id)?.let { it to null } else null
        val page = entryFile(dep) ?: return null
        return page to DownloadManager.contentDir(id)
    }

    /** Workshop id of the wallpaper a preset depends on (project.json "dependency"), or null. */
    fun dependencyId(id: Long): Long? = runCatching {
        JSONObject(File(DownloadManager.contentDir(id), "project.json").readText().trimStart('﻿'))
            .optString("dependency").toLongOrNull()
    }.getOrNull()

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    /** Whether touches reach the page of wallpaper [id]; on unless switched off in its details. */
    fun touchEnabled(ctx: Context, id: String?): Boolean = id == null || !Orientation.prefs(ctx).getBoolean("t.$id", false)

    fun setTouchEnabled(ctx: Context, id: String, on: Boolean) {
        val e = Orientation.prefs(ctx).edit()
        if (on) e.remove("t.$id") else e.putBoolean("t.$id", true)
        e.apply()
    }

    fun configure(w: WebView) {
        w.setBackgroundColor(Color.BLACK)
        w.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.i("WebConsole", "${m.messageLevel()} ${m.sourceId()?.substringAfterLast('/')}:${m.lineNumber()} ${m.message()}"); return true
            }
        }
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // WE-ANDROID: pages are served from a virtual https origin, so no local-file access is granted to scripts.
            allowFileAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(false)
            builtInZoomControls = false
        }
    }

    fun component(ctx: Context) = ComponentName(ctx, WebWallpaperService::class.java)

    fun prepare(ctx: Context, page: File, preset: File? = null): Intent {
        prefs(ctx).edit().putString(KEY_PRESET, preset?.absolutePath).putString(KEY_PATH, page.absolutePath).commit()
        return Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component(ctx))
    }
}

/** Preview container: a plain GPU-composited WebView that runs the page at the phone's own viewport, like a browser. */
class VirtualWebView(context: Context) : FrameLayout(context) {
    val web = WebView(context)
    val music: WebMusicDriver

    init {
        setBackgroundColor(Color.BLACK)
        WebWallpaper.configure(web)
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        music = WebMusicDriver(web)
    }
}

/**
 * EXPERIMENTAL live wallpaper for Web wallpapers. The page runs in a WebView inside a Presentation window on a
 * private VirtualDisplay whose output surface is the wallpaper surface itself, so the WebView is composited by
 * the GPU like in an app (no CPU copy). If that is not possible it falls back to software drawing.
 */
class WebWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = WebEngine()

    private inner class WebEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener {
        private val main = Handler(Looper.getMainLooper())
        private val prefs = WebWallpaper.prefs(this@WebWallpaperService)
        private var web: WebView? = null
        private var music: WebMusicDriver? = null
        private var vd: VirtualDisplay? = null
        private var presentation: Presentation? = null
        private var root: View? = null
        private var software = false
        private var loaded: String? = null
        private var w = 0
        private var h = 0
        private var visible = false
        private var rot = 0
        private val orientListener = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (Orientation.isKey(k)) main.post { if (currentRot() != rot) rebuild() else applyBrightness() } }

        private fun currentRot(): Int {
            val id = Orientation.idOf(prefs.getString(WebWallpaper.KEY_PRESET, null) ?: prefs.getString(WebWallpaper.KEY_PATH, null))
            return Orientation.effective(this@WebWallpaperService, Orientation.get(this@WebWallpaperService, id), w, h)
        }

        /** Turns [canvas] so a canvas of the turned size draws onto the w x h screen rotated clockwise by [rot]. */
        private fun turn(canvas: Canvas) {
            when (rot) {
                90 -> { canvas.translate(w.toFloat(), 0f); canvas.rotate(90f) }
                180 -> { canvas.translate(w.toFloat(), h.toFloat()); canvas.rotate(180f) }
                270 -> { canvas.translate(0f, h.toFloat()); canvas.rotate(270f) }
            }
        }

        /** Size of the canvas the page is laid out on: the screen turned by [rot]. */
        private val canvasW get() = if (rot == 90 || rot == 270) h else w
        private val canvasH get() = if (rot == 90 || rot == 270) w else h

        /** Colours reported to the system (desktop text, status bar), refreshed while visible. */
        @Volatile private var colors: WallpaperColors? = null

        /** Pages animate, so keep the reported colours in step with what is on screen. */
        private val colourTick = object : Runnable {
            override fun run() {
                readColors()
                if (visible) main.postDelayed(this, COLOUR_INTERVAL_MS)
            }
        }

        private val frame = object : Runnable {
            override fun run() {
                drawSoftware()
                if (visible && software) main.postDelayed(this, 33)
            }
        }

        /** Launchers and the system UI ask for these to decide text and status bar colours. */
        override fun onComputeColors(): WallpaperColors? = colors

        // WE-ANDROID: test aid. `adb shell am broadcast -a com.weworkshop.app.WEB_EXPORT -p com.weworkshop.app`
        // draws the live page at full size into files/snapshots/web_<w>x<h>.png (no screen capture).
        private val exportReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val view = web
                if (view == null || w <= 0 || h <= 0) { Log.e("WebWallpaper", "export: no page"); return }
                try {
                    // WebGL canvases are not part of View.draw, so read the wallpaper surface itself.
                    val fr = surfaceHolder.surfaceFrame
                    val bmp = Bitmap.createBitmap(fr.width().coerceAtLeast(1), fr.height().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(surfaceHolder.surface, bmp, { r ->
                        try {
                            val dir = File(getExternalFilesDir(null), "snapshots").apply { mkdirs() }
                            val out = File(dir, "web_${bmp.width}x${bmp.height}.png")
                            if (r == android.view.PixelCopy.SUCCESS) {
                                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                Log.i("WebWallpaper", "export saved $out loaded=$loaded")
                            } else Log.e("WebWallpaper", "export PixelCopy result=$r")
                        } catch (t: Throwable) { Log.e("WebWallpaper", "export failed: ${t.message}", t) }
                    }, main)
                } catch (t: Throwable) { Log.e("WebWallpaper", "export failed: ${t.message}", t) }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            registerReceiver(exportReceiver, android.content.IntentFilter("com.weworkshop.app.WEB_EXPORT"), Context.RECEIVER_EXPORTED)
            super.onCreate(surfaceHolder)
            prefs.registerOnSharedPreferenceChangeListener(this)
            Orientation.prefs(this@WebWallpaperService).registerOnSharedPreferenceChangeListener(orientListener)
        }

        override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
            if (key == WebWallpaper.KEY_PATH || key == WebWallpaper.KEY_PRESET) main.post { if (currentRot() != rot) rebuild() else load() }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (web != null && width == w && height == h) return
            w = width; h = height
            rebuild()
        }

        /** Rebuilds the page view for the current size and orientation. A turned page stays on the GPU path: the page view is laid out turned and rotated inside the surface-sized container. */
        private fun rebuild() {
            if (w <= 0 || h <= 0) return
            rot = currentRot()
            teardown()
            loaded = null
            if (!buildHardware(surfaceHolder)) buildSoftware()
            load()
            if (visible) applyVisible(true)
        }

        private fun gain(): Float = Orientation.brightness(this@WebWallpaperService, Orientation.idOf(prefs.getString(WebWallpaper.KEY_PRESET, null) ?: prefs.getString(WebWallpaper.KEY_PATH, null))) / 100f

        /** Hardware: the page view's layer paint scales the colours. Software: [drawSoftware] does it. */
        private fun applyBrightness() {
            val view = web ?: return
            if (software) return
            val g = gain()
            val paint = if (g == 1f) null else Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(g,0f,0f,0f,0f, 0f,g,0f,0f,0f, 0f,0f,g,0f,0f, 0f,0f,0f,1f,0f))) }
            view.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            main.removeCallbacks(colourTick)
            if (visible) main.postDelayed(colourTick, 300)
        }

        private fun buildHardware(holder: SurfaceHolder): Boolean = try {
            val dpi = resources.displayMetrics.densityDpi
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val d = dm.createVirtualDisplay(
                "we-web", w, h, dpi, holder.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            ) ?: throw IllegalStateException("no virtual display")
            vd = d
            val view = WebView(createDisplayContext(d.display)).also { WebWallpaper.configure(it) }
            val pres = Presentation(this@WebWallpaperService, d.display)
            // WE-ANDROID: a landscape canvas is rotated on the GPU (WebGL canvases cannot be software-drawn).
            val box = FrameLayout(createDisplayContext(d.display))
            box.addView(view, FrameLayout.LayoutParams(canvasW, canvasH, android.view.Gravity.CENTER))
            view.rotation = rot.toFloat()
            root = box
            pres.setContentView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            pres.window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            pres.show()
            presentation = pres
            web = view
            music = WebMusicDriver(view)
            software = false
            applyBrightness()
            true
        } catch (t: Throwable) {
            Log.w("WebWallpaper", "virtual display failed, falling back to software", t)
            teardown()
            false
        }

        private fun buildSoftware() {
            web = WebView(applicationContext).also {
                WebWallpaper.configure(it)
                it.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                it.measure(View.MeasureSpec.makeMeasureSpec(canvasW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(canvasH, View.MeasureSpec.EXACTLY))
                it.layout(0, 0, canvasW, canvasH)
            }
            music = WebMusicDriver(web!!)
            software = true
        }

        private fun teardown() {
            main.removeCallbacks(frame)
            music?.stop(); music = null
            try { presentation?.dismiss() } catch (_: Throwable) {}
            presentation = null
            web?.destroy(); web = null; root = null
            vd?.release(); vd = null
        }

        private fun load() {
            val path = prefs.getString(WebWallpaper.KEY_PATH, null) ?: return
            val preset = prefs.getString(WebWallpaper.KEY_PRESET, null)
            if ("$path|$preset" == loaded) return
            val f = File(path)
            if (!f.isFile) return
            loaded = "$path|$preset"
            Log.i("WebWallpaper", "load $path preset=$preset rot=$rot ${w}x$h software=$software")
            colors = null
            music?.load(f, preset?.let(::File))
        }

        private fun applyVisible(v: Boolean) {
            main.removeCallbacks(frame)
            main.removeCallbacks(colourTick)
            if (v) {
                web?.onResume(); web?.resumeTimers(); music?.start()
                if (software) main.post(frame)
                // Give the page a moment to paint before looking at it.
                main.postDelayed(colourTick, COLOUR_INTERVAL_MS / 2)
            } else {
                music?.stop(); web?.onPause(); web?.pauseTimers()
            }
        }

        /**
         * Draws the page small and reports how light it is, so the launcher can pick readable icon,
         * label and status bar colours. A page that renders nothing leaves the last result in place.
         */
        private fun readColors() {
            val view = web ?: return
            val width = w
            val height = h
            if (width <= 0 || height <= 0) return
            try {
                val bmp = Bitmap.createBitmap(
                    (width / COLOUR_DOWNSCALE).coerceAtLeast(1),
                    (height / COLOUR_DOWNSCALE).coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                val canvas = Canvas(bmp)
                canvas.scale(1f / COLOUR_DOWNSCALE, 1f / COLOUR_DOWNSCALE)
                if (software) turn(canvas)
                val g = gain()
                val src = if (software) view else (root ?: view)
                if (g == 1f) src.draw(canvas) else {
                    val p = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(g,0f,0f,0f,0f, 0f,g,0f,0f,0f, 0f,0f,g,0f,0f, 0f,0f,0f,1f,0f))) }
                    val n = canvas.saveLayer(0f, 0f, canvasW.toFloat(), canvasH.toFloat(), p)
                    view.draw(canvas)
                    canvas.restoreToCount(n)
                }
                val (base, top) = ColorReport.analyze(bmp)
                bmp.recycle()
                if (base == null) {
                    status("colours: page drew nothing")
                    return
                }
                val dark = ColorReport.wantsDarkText(top)
                colors = ColorReport.withTextHint(base, dark)
                status("colours top=%.2f darkText=$dark".format(top))
                notifyColorsChanged()
            } catch (t: Throwable) {
                Log.w("WebWallpaper", "colour readback failed", t)
                status("colours failed: ${t.message}")
            }
        }

        /** Phones drop app logs, so the last colour result is also kept on disk for diagnosis. */
        private fun status(msg: String) {
            runCatching { File(filesDir, "web_status.txt").appendText("${System.currentTimeMillis()} $msg" + System.lineSeparator()) }
        }

        // WE-ANDROID: touch goes to the page. A gesture that starts in the top or bottom edge belongs to the
        // system (home / recents swipes), so it is ignored until the finger lifts. No finger, no mouse.
        private var edgeGesture = false

        override fun onTouchEvent(e: MotionEvent) {
            val view = web ?: return
            if (w <= 0 || h <= 0) return
            // WE-ANDROID: the switch is read on every event, so turning touch off stops a running gesture too.
            val id = Orientation.idOf(prefs.getString(WebWallpaper.KEY_PATH, null)) ?: Orientation.idOf(prefs.getString(WebWallpaper.KEY_PRESET, null))
            if (!WebWallpaper.touchEnabled(this@WebWallpaperService, id)) {
                edgeGesture = true
                if (e.actionMasked == MotionEvent.ACTION_DOWN) Log.i("WebWallpaper", "touch off for $id, ignored")
                return
            }
            if (e.actionMasked == MotionEvent.ACTION_DOWN) edgeGesture = e.y < h * 0.08f || e.y > h * 0.92f
            if (edgeGesture) return
            if (!software) {
                (root ?: view).dispatchTouchEvent(e)
                return
            }
            // The page is not on screen (turned canvas): hand it the same gesture as DOM events.
            val sx = e.x; val sy = e.y
            val (cx, cy) = when (rot) {
                90 -> sy to (w - sx)
                180 -> (w - sx) to (h - sy)
                270 -> (h - sy) to sx
                else -> sx to sy
            }
            val (mouse, touch) = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> "mousedown" to "touchstart"
                MotionEvent.ACTION_MOVE -> "mousemove" to "touchmove"
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> "mouseup" to "touchend"
                else -> return
            }
            val js = "(function(x,y,m,t){var r=window.devicePixelRatio||1;x/=r;y/=r;var el=document.elementFromPoint(x,y)||document.body;" +
                "var o={bubbles:true,cancelable:true,clientX:x,clientY:y,screenX:x,screenY:y,view:window,buttons:m=='mouseup'?0:1};" +
                "try{if(t!='touchend'){var tt=new Touch({identifier:1,target:el,clientX:x,clientY:y,pageX:x,pageY:y});" +
                "el.dispatchEvent(new TouchEvent(t,{bubbles:true,cancelable:true,touches:[tt],targetTouches:[tt],changedTouches:[tt]}))}" +
                "else{el.dispatchEvent(new TouchEvent(t,{bubbles:true,cancelable:true}))}}catch(_){}" +
                "el.dispatchEvent(new MouseEvent(m,o));if(m=='mouseup')el.dispatchEvent(new MouseEvent('click',o))})($cx,$cy,'$mouse','$touch')"
            view.evaluateJavascript(js, null)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) edgeGesture = false
        }

        override fun onVisibilityChanged(v: Boolean) {
            visible = v
            applyVisible(v)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            visible = false
            teardown()
            w = 0; h = 0
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            try { unregisterReceiver(exportReceiver) } catch (_: Throwable) {}
            visible = false
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            Orientation.prefs(this@WebWallpaperService).unregisterOnSharedPreferenceChangeListener(orientListener)
            teardown()
            super.onDestroy()
        }

        private fun drawSoftware() {
            if (!software) return
            val view = web ?: return
            val holder = surfaceHolder
            val canvas = try { holder.lockCanvas() } catch (t: Throwable) { null } ?: return
            try {
                canvas.drawColor(Color.BLACK)
                turn(canvas)
                val g = gain()
                if (g == 1f) view.draw(canvas) else {
                    val p = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(g,0f,0f,0f,0f, 0f,g,0f,0f,0f, 0f,0f,g,0f,0f, 0f,0f,0f,1f,0f))) }
                    val n = canvas.saveLayer(0f, 0f, canvasW.toFloat(), canvasH.toFloat(), p)
                    view.draw(canvas)
                    canvas.restoreToCount(n)
                }
            } catch (t: Throwable) {
                Log.w("WebWallpaper", "draw failed", t)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    private companion object {
        /** How often the reported colours are refreshed while the wallpaper is visible. */
        const val COLOUR_INTERVAL_MS = 15_000L

        /** The page is drawn at 1/[COLOUR_DOWNSCALE] size for the analysis. */
        const val COLOUR_DOWNSCALE = 8
    }
}
