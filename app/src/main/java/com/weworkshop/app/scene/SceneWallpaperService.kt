package com.weworkshop.app.scene

import android.app.WallpaperColors
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import com.weworkshop.app.AppSettings
import com.weworkshop.app.wallpaper.ColorReport
import com.weworkshop.app.wallpaper.MusicBridge
import com.weworkshop.app.wallpaper.Orientation
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/**
 * Live wallpaper that renders a Wallpaper Engine scene natively with OpenGL ES 3 (libwe_scene.so).
 * Parallax follows the phone's tilt (or touch / home-screen swipe when no sensor is available).
 */
class SceneWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = SceneEngine()

    private inner class SceneEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener, SensorEventListener {
        private val prefs = SceneWallpaper.prefs(this@SceneWallpaperService)
        private val main = Handler(Looper.getMainLooper())
        private var view: GlView? = null
        private var visible = false

        /** Colours reported to the system (desktop text, status bar), refreshed once per scene. */
        @Volatile private var colors: WallpaperColors? = null

        /** Set when the drawn frame no longer matches [colors]; the GL thread clears it. */
        @Volatile private var needColors = true

        // Parallax input, -1..1 (y up). Written on the main thread, read on the GL thread.
        @Volatile private var px = 0f
        @Volatile private var py = 0f
        private var touchX = 0f
        private var touchY = 0f
        private var swipeX = 0f
        private var holdingMusic = false
        private var tiltX = 0f
        private var tiltY = 0f
        private var baseRoll = Float.NaN
        private var basePitch = Float.NaN
        private var sensors: SensorManager? = null

        @Volatile private var fpsLimit = SceneWallpaper.fps(this@SceneWallpaperService)
        @Volatile private var tiltOn = SceneWallpaper.tilt(this@SceneWallpaperService)
        @Volatile private var strength = SceneWallpaper.tiltStrength(this@SceneWallpaperService) / 100f

        private inner class GlView(ctx: Context) : GLSurfaceView(ctx) {
            override fun getHolder(): SurfaceHolder = surfaceHolder
            fun release() = onDetachedFromWindow()
        }

        private var ticks = 0
        private val tick = Runnable { if (ticks++ % 120 == 0) Log.i(TAG, "[tick] n=$ticks visible=$visible view=${view != null}"); view?.requestRender() }

        @Volatile private var viewDirty = false

        private val renderer = object : GLSurfaceView.Renderer {
            private var scene: NativeScene? = null
            private var videos: VideoTextures? = null
            private var w = 1
            private var h = 1
            private var last = 0L
            private var start = 0L
            private var loadedProps: String? = null
            private var loadedFrom: String? = null
            private var frames = 0
            private var names: List<String> = emptyList()
            private val rotated = RotatedTarget()
            private var lastRot = 0
            private var lastGain = 100

            /** Phones often drop app logs, so the last renderer state is also kept in a file for diagnosis. */
            private fun status(msg: String) {
                Log.i(TAG, "[${System.identityHashCode(this) % 10000} preview=${isPreview}] $msg")
                runCatching { File(filesDir, "scene_status.txt").appendText("${System.currentTimeMillis()} $msg" + System.lineSeparator()) }
            }

            override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                // The EGL context is new (first start or after the context was lost): rebuild everything.
                status("surface created")
                rotated.forget()
                dropScene()
                loadedFrom = null
                start = SystemClock.elapsedRealtime()
                last = 0L
                frames = 0
            }

            override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                w = width; h = height
                status("surface ${width}x$height")
            }

            override fun onDrawFrame(gl: GL10?) {
                val ctx = this@SceneWallpaperService
                val path = prefs.getString(SceneWallpaper.KEY_PROJECT, null)
                val props = path?.let { SceneWallpaper.props(ctx, it) }
                if (path != loadedFrom || props != loadedProps) {
                    dropScene()
                    loadedFrom = path
                    loadedProps = props
                    colors = null
                    needColors = true
                    if (path != null) {
                        scene = try {
                            NativeScene.create(path, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath, props)
                                .also {
                                    status("loaded $path")
                                    runCatching { NativeScene.check(path, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath) }.getOrNull()?.forEach { status("unsupported: $it") }
                                    names = NativeScene.layerNames(path, SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath)
                                    viewDirty = true
                                    videos = VideoTextures.attach(ctx, it, ::status)
                                    if (!visible) videos?.pause()
                                }
                        } catch (t: Throwable) {
                            Log.e(TAG, "scene load failed: ${t.message}", t)
                            status("load failed: $path -> ${t.message}")
                            null
                        }
                    }
                }
                val s = scene
                if (s != null && viewDirty) {
                    viewDirty = false
                    val fr = SceneWallpaper.framing(ctx, loadedFrom ?: "")
                    s.setView(fr.dx / 100f, fr.zoom / 100f, fr.clamp, fr.hidden.filter { it in names })
                }
                if (s == null) {
                    if (frames++ % 120 == 0) status("no scene: path=$path loadedFrom=$loadedFrom")
                    android.opengl.GLES30.glClearColor(0f, 0f, 0f, 1f)
                    android.opengl.GLES30.glClear(android.opengl.GLES30.GL_COLOR_BUFFER_BIT)
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val dt = if (last == 0L) 0.016f else (now - last) / 1000f
                last = now
                videos?.update()
                // Audio-reactive layers: feed the system output spectrum (silence when music is off).
                if (AppSettings.musicReactive.value) {
                    if (frames % 300 == 0) MusicBridge.acquireCheck(ctx)
                    s.setSpectrum(MusicBridge.spectrum)
                } else s.setSpectrum(SILENCE)
                // Rendered on a canvas turned by the wallpaper's orientation, then turned back onto the screen.
                val rot = Orientation.effective(ctx, Orientation.get(ctx, Orientation.idOf(loadedFrom)), w, h)
                if (rot != lastRot) { lastRot = rot; needColors = true }
                val gainNow = Orientation.brightness(ctx, Orientation.idOf(loadedFrom))
                if (gainNow != lastGain) { lastGain = gainNow; needColors = true }
                val t = (now - start) / 1000f
                val drawT0 = SystemClock.elapsedRealtime()
                val gain = Orientation.brightness(ctx, Orientation.idOf(loadedFrom)) / 100f
                if (rot == 0 && gain == 1f) s.setCursor(curX, curY, curDown)
                val animated = if (rot == 0 && gain == 1f) s.draw(w, h, t, dt, px, py) else {
                    val turned = rot == 90 || rot == 270
                    // The pointer moves with the screen, so it is turned into the canvas's own axes.
                    // WE-ANDROID: the finger is turned the same way (x right, y down -> centred, y up).
                    val fu = curX * 2f - 1f; val fv = 1f - curY * 2f
                    val (gu, gv) = when (rot) { 0 -> fu to fv; 90 -> -fv to fu; 180 -> -fu to -fv; else -> fv to -fu }
                    s.setCursor((gu + 1f) / 2f, (1f - gv) / 2f, curDown)
                    val (cx, cy) = when (rot) { 0 -> px to py; 90 -> -py to px; 180 -> -px to -py; else -> py to -px }
                    rotated.bind(if (turned) h else w, if (turned) w else h)
                    s.draw(if (turned) h else w, if (turned) w else h, t, dt, cx, cy).also { rotated.blit(rot, w, h, gain) }
                }
                val drawMs = SystemClock.elapsedRealtime() - drawT0
                if (drawMs > 100) status("slow draw ${drawMs}ms frame=$frames")
                if (frames < 5 || frames % 120 == 0) {
                    val b = java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder())
                    val pts = StringBuilder()
                    for (gy in 1..3) for (gx in 1..3) {
                        android.opengl.GLES30.glReadPixels(w * gx / 4, h * gy / 4, 1, 1, android.opengl.GLES30.GL_RGBA, android.opengl.GLES30.GL_UNSIGNED_BYTE, b)
                        pts.append(b.get(0).toInt() and 0xff).append('/').append(b.get(1).toInt() and 0xff).append('/').append(b.get(2).toInt() and 0xff).append(' ')
                    }
                    status("f=$frames draw=${drawMs}ms vis=$visible grid=$pts")
                }
                if (needColors) {
                    needColors = false
                    runCatching { reportColors(w, h) }.onFailure {
                        Log.w(TAG, "colour readback failed", it)
                        status("colour readback failed: ${it.message}")
                    }
                }
                if (frames++ == 0) status("first frame ${w}x$h animated=$animated")
                // The library's "wants another frame" hint misses scenes that move only through shader time,
                // which would then freeze after one frame. Keep ticking at the frame budget while visible.
                if (visible) {
                    val frameMs = 1000L / fpsLimit.coerceAtLeast(1)
                    val spent = SystemClock.elapsedRealtime() - now
                    main.removeCallbacks(tick)
                    main.postDelayed(tick, (frameMs - spent).coerceAtLeast(0))
                    if (frames % 120 == 0) {
                        val px1 = java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder())
                        android.opengl.GLES30.glReadPixels(w / 2, h / 2, 1, 1, android.opengl.GLES30.GL_RGBA, android.opengl.GLES30.GL_UNSIGNED_BYTE, px1)
                        val c = (0..2).joinToString(",") { (px1.get(it).toInt() and 0xff).toString() }
                        status("frames=$frames fps=$fpsLimit animated=$animated dt=${"%.3f".format(dt)} layers=${names.size} hidden=${SceneWallpaper.framing(ctx, loadedFrom ?: "").hidden.size} centre=$c err=${android.opengl.GLES30.glGetError()}")
                    }
                }
            }

            /**
             * Reads back the frame that was just drawn and reports its colours to the system, so the
             * launcher can pick readable icon, label and status bar colours for this wallpaper.
             */
            private fun reportColors(width: Int, height: Int) {
                if (width <= 0 || height <= 0 || width.toLong() * height > 8_000_000L) return
                val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
                android.opengl.GLES30.glReadPixels(
                    0, 0, width, height,
                    android.opengl.GLES30.GL_RGBA, android.opengl.GLES30.GL_UNSIGNED_BYTE, buf,
                )
                buf.rewind()
                val px = IntArray(width * height)
                buf.asIntBuffer().get(px)
                // GL hands the rows back bottom-up, so copy them into screen order.
                val straight = IntArray(px.size)
                for (y in 0 until height) System.arraycopy(px, y * width, straight, (height - 1 - y) * width, width)
                val full = Bitmap.createBitmap(straight, width, height, Bitmap.Config.ARGB_8888)
                val sample = ColorReport.scaled(full)
                if (sample !== full) full.recycle()
                val (base, top) = ColorReport.analyze(sample)
                sample.recycle()
                val dark = ColorReport.wantsDarkText(top)
                status("colours top=%.2f darkText=$dark".format(top))
                if (base == null) return
                colors = ColorReport.withTextHint(base, dark)
                main.post { runCatching { notifyColorsChanged() } }
            }

            private fun dropScene() {
                videos?.release(); videos = null
                scene?.destroy(); scene = null
            }

            fun setPlaying(on: Boolean) {
                if (on) videos?.resume() else videos?.pause()
            }

            fun release() {
                dropScene()
                rotated.release()
            }
        }

        /** Launchers and the system UI ask for these to decide text and status bar colours. */
        override fun onComputeColors(): WallpaperColors? = colors

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            colors = null
            needColors = true
            setTouchEventsEnabled(true)
            prefs.registerOnSharedPreferenceChangeListener(this)
            Orientation.prefs(this@SceneWallpaperService).registerOnSharedPreferenceChangeListener(this)
            sensors = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            view = GlView(this@SceneWallpaperService).apply {
                setEGLContextClientVersion(3)
                setEGLConfigChooser(8, 8, 8, 8, 0, 0)
                preserveEGLContextOnPause = false
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            }
        }

        override fun onVisibilityChanged(v: Boolean) {
            visible = v
            if (v) {
                if (!holdingMusic) { holdingMusic = true; MusicBridge.acquire(this@SceneWallpaperService) }
                view?.onResume()
                view?.queueEvent { renderer.setPlaying(true) }
                view?.requestRender()
                startTilt()
            } else {
                if (holdingMusic) { holdingMusic = false; MusicBridge.release() }
                stopTilt()
                main.removeCallbacks(tick)
                view?.queueEvent { renderer.setPlaying(false) }
                view?.onPause()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            view?.requestRender()
        }

        override fun onCommand(action: String?, x: Int, y: Int, z: Int, extras: android.os.Bundle?, resultRequested: Boolean): android.os.Bundle? {
            Log.i(TAG, "[command] $action x=$x y=$y z=$z")
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onOffsetsChanged(xOff: Float, yOff: Float, xStep: Float, yStep: Float, xPix: Int, yPix: Int) {
            swipeX = (xOff - 0.5f) * 2f
            combine()
            view?.requestRender()
        }

        override fun onTouchEvent(e: MotionEvent) {
            trackCursor(e)
            if (sensors?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null && tiltOn) return
            val w = surfaceHolder.surfaceFrame.width().coerceAtLeast(1)
            val h = surfaceHolder.surfaceFrame.height().coerceAtLeast(1)
            touchX = e.x / w * 2f - 1f
            touchY = 1f - e.y / h * 2f
            combine()
            view?.requestRender()
        }

        // WE-ANDROID: the touch handed to scripts as the cursor. A gesture that starts in the top or bottom
        // edge belongs to the system (home / recents swipes), so it is ignored until the finger lifts.
        @Volatile private var curX = 0.5f
        @Volatile private var curY = 0.5f
        @Volatile private var curDown = false
        private var edgeGesture = false

        private fun trackCursor(e: MotionEvent) {
            // WE-ANDROID: per-wallpaper switch in its details; off = scripts never see the finger as a cursor.
            if (!com.weworkshop.app.wallpaper.WebWallpaper.touchEnabled(this@SceneWallpaperService, com.weworkshop.app.wallpaper.Orientation.idOf(SceneWallpaper.prefs(this@SceneWallpaperService).getString(SceneWallpaper.KEY_PROJECT, null)))) {
                curDown = false; edgeGesture = false; return
            }
            val w = surfaceHolder.surfaceFrame.width().coerceAtLeast(1)
            val h = surfaceHolder.surfaceFrame.height().coerceAtLeast(1)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    edgeGesture = e.y < h * 0.08f || e.y > h * 0.92f
                    if (!edgeGesture) { curX = e.x / w; curY = e.y / h; curDown = true }
                }
                MotionEvent.ACTION_MOVE -> if (!edgeGesture) { curX = e.x / w; curY = e.y / h }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!edgeGesture) { curX = e.x / w; curY = e.y / h }
                    curDown = false
                    edgeGesture = false
                }
            }
            if (!edgeGesture) view?.requestRender()
        }

        private fun combine() {
            // WE-ANDROID: a NaN here makes every layer vanish (uniform white wallpaper), so never let one through.
            val nx = (touchX + tiltX + swipeX * 0.5f) * strength
            val ny = (touchY + tiltY) * strength
            px = if (nx.isNaN()) 0f else nx.coerceIn(-1f, 1f)
            py = if (ny.isNaN()) 0f else ny.coerceIn(-1f, 1f)
        }

        private fun startTilt() {
            if (!tiltOn) return
            val sm = sensors ?: return
            val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: return
            basePitch = Float.NaN
            baseRoll = Float.NaN
            sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        }

        private fun stopTilt() {
            sensors?.unregisterListener(this)
        }

        private val rot = FloatArray(9)
        private val ori = FloatArray(3)

        override fun onSensorChanged(ev: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rot, ev.values)
            SensorManager.getOrientation(rot, ori)
            val pitch = ori[1]
            val roll = ori[2]
            // The pose when the wallpaper became visible is the neutral position; follow it slowly so
            // lying down or walking doesn't pin the parallax to an edge.
            if (basePitch.isNaN()) { basePitch = pitch; baseRoll = roll }
            basePitch += (pitch - basePitch) * 0.002f
            baseRoll += (roll - baseRoll) * 0.002f
            val range = 0.45f // radians (about 26 degrees) maps to the full parallax range
            val nx = ((roll - baseRoll) / range).coerceIn(-1f, 1f)
            val ny = (-(pitch - basePitch) / range).coerceIn(-1f, 1f)
            if (abs(nx - tiltX) > 0.003f || abs(ny - tiltY) > 0.003f) {
                tiltX = nx; tiltY = ny
                combine()
                view?.requestRender()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
            if (Orientation.isKey(key)) view?.requestRender()
            if (key != null && (key.startsWith("g.") || key.startsWith("p."))) viewDirty = true
            when (key) {
                SceneWallpaper.KEY_FPS -> fpsLimit = SceneWallpaper.fps(this@SceneWallpaperService)
                SceneWallpaper.KEY_TILT_STRENGTH -> strength = SceneWallpaper.tiltStrength(this@SceneWallpaperService) / 100f
                SceneWallpaper.KEY_TILT -> {
                    tiltOn = SceneWallpaper.tilt(this@SceneWallpaperService)
                    stopTilt(); tiltX = 0f; tiltY = 0f
                    if (visible) startTilt()
                    combine()
                }
            }
            view?.requestRender()
        }

        override fun onDestroy() {
            super.onDestroy()
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            Orientation.prefs(this@SceneWallpaperService).unregisterOnSharedPreferenceChangeListener(this)
            if (holdingMusic) { holdingMusic = false; MusicBridge.release() }
            stopTilt()
            main.removeCallbacks(tick)
            // The GL thread owns the context: let it tear the scene down before the thread exits.
            view?.queueEvent { renderer.release() }
            view?.release()
            view = null
        }
    }

    private companion object {
        const val TAG = "SceneWallpaper"
        val SILENCE = FloatArray(128)
    }
}
