package com.weworkshop.app.wallpaper

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.weworkshop.app.AppSettings
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Loads a web wallpaper and feeds it the JavaScript API Wallpaper Engine's desktop runtime provides:
 * wallpaperRegisterAudioListener (128 floats, 64 left + 64 right), the wallpaperRegisterMedia*Listener family,
 * and wallpaperPropertyListener.applyUserProperties with the defaults from project.json.
 *
 * The page is served from a virtual https origin ([HOST]) backed by the wallpaper's folder instead of file://,
 * because file:// pages cannot fetch() / XHR their own assets ("Failed to fetch"). The shim is injected into the page's HTML before its own scripts run.
 */
class WebMusicDriver(private val web: WebView) {
    private val main = Handler(Looper.getMainLooper())
    private var root: File? = null
    private var presetDir: File? = null
    private var properties: String? = null
    private var userDir: File? = null // WE-ANDROID: files the user picked for file/directory properties
    private var uid: String? = null
    private var watching = false
    private val editListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == editKey()) main.post { refreshProps() } }
    private var running = false
    private var lastVersion = -1
    private var lastSpectrum: FloatArray? = null
    private var tick = 0
    private var wasEnabled: Boolean? = null

    init {
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val r = root ?: return null
                if (request.url.host != HOST || request.method != "GET") return null
                return serve(r, request.url.path.orEmpty(), request.requestHeaders["Range"], presetDir, userDir)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                lastVersion = -1; wasEnabled = null; lastSpectrum = null
            }

            override fun onPageFinished(view: WebView, url: String?) {
                android.util.Log.i("WebConsole", "pageFinished $url title=${view.title}")
                val p = properties ?: return
                // WE-ANDROID: applyGeneralProperties fps (display refresh rate, default 60)
                val fps = runCatching { view.display?.refreshRate?.let { Math.round(it) } }.getOrNull()?.takeIf { it in 1..240 } ?: 60
                val call = "window.__weProps&&__weProps($p);window.__weGen&&__weGen($fps)"
                view.evaluateJavascript(call, null)
                // The page often registers its listener late / after assets load.
                for (d in longArrayOf(1000, 3000)) main.postDelayed({ view.evaluateJavascript(call, null) }, d)
            }
        }
    }

    /** [preset]: a preset's folder (its project.json "preset" values override the wallpaper's defaults). */
    fun load(file: File, preset: File? = null) {
        val r = rootOf(file)
        root = r
        presetDir = preset
        // WE-ANDROID: the user's edits (details page) override defaults and are pushed live afterwards.
        uid = Orientation.idOf(preset?.absolutePath) ?: Orientation.idOf(r.absolutePath)
        userDir = uid?.let { userDir(web.context, it) }
        properties = readProperties(r, preset, uid?.let { edits(web.context, it) })
        if (running) watch(true)
        val rel = file.relativeTo(r).path.replace(File.separatorChar, '/').split('/').joinToString("/") { android.net.Uri.encode(it) }
        web.loadUrl("https://$HOST/$rel")
    }

    private fun editKey() = uid?.let { EDIT_PREFIX + it }

    private fun watch(on: Boolean) {
        val p = Orientation.prefs(web.context)
        p.unregisterOnSharedPreferenceChangeListener(editListener); watching = false
        if (on && uid != null) { p.registerOnSharedPreferenceChangeListener(editListener); watching = true }
    }

    /** WE-ANDROID: pushes only the properties whose value changed to the live page (no reload). */
    private fun refreshProps() {
        val r = root ?: return
        val id = uid ?: return
        val old = runCatching { JSONObject(properties ?: return) }.getOrNull() ?: return
        val now = readProperties(r, presetDir, edits(web.context, id))?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        val delta = JSONObject()
        for (k in now.keys()) if (old.optJSONObject(k)?.opt("value")?.toString() != now.getJSONObject(k).opt("value")?.toString()) delta.put(k, now.getJSONObject(k))
        properties = now.toString()
        if (delta.length() > 0) web.evaluateJavascript("window.__weProps&&__weProps($delta)", null)
    }

    fun start() {
        if (running) return
        running = true
        watch(true); refreshProps()
        MusicBridge.acquire(web.context)
        main.post(loop)
        web.evaluateJavascript("window.__weSetPaused&&__weSetPaused(false)", null) // WE-ANDROID
    }

    fun stop() {
        if (!running) return
        running = false
        watch(false)
        main.removeCallbacks(loop)
        web.evaluateJavascript("window.__weSetPaused&&__weSetPaused(true)", null) // WE-ANDROID
        MusicBridge.release()
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            main.postDelayed(this, 33)
        }
    }

    private fun step() {
        tick++
        val enabled = AppSettings.musicReactive.value
        if (tick % 60 == 0) MusicBridge.ensure(web.context) // picks up permissions granted meanwhile
        val t = MusicBridge.track
        val status = enabled && t != null
        if (status != wasEnabled) {
            wasEnabled = status
            js("__weMedia('status',{enabled:$status})")
        }
        if (!enabled) return

        val spec = MusicBridge.spectrum
        if (lastSpectrum == null || !spec.contentEquals(lastSpectrum!!)) {
            lastSpectrum = spec
            val sb = StringBuilder("__weAudio([")
            for (i in spec.indices) { if (i > 0) sb.append(','); sb.append("%.3f".format(java.util.Locale.US, spec[i])) }
            js(sb.append("])").toString())
        }

        val v = MusicBridge.version
        if (v != lastVersion) {
            lastVersion = v
            if (t == null) {
                js("__weMedia('playback',{state:0})")
            } else {
                js("__weMedia('properties',${JSONObject().put("title", t.title).put("artist", t.artist).put("albumTitle", t.album).put("albumArtist", t.artist).put("subTitle", "").put("genres", "").put("contentType", "music")})")
                if (t.thumbnail != null) {
                    val c = t.color
                    val hex = "#%06X".format(c and 0xFFFFFF)
                    val dark = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000 < 128
                    val text = if (dark) "#FFFFFF" else "#000000"
                    js("__weMedia('thumbnail',${JSONObject().put("thumbnail", t.thumbnail).put("primaryColor", hex).put("secondaryColor", hex).put("tertiaryColor", hex).put("textColor", text).put("highContrastColor", text)})")
                }
                js("__weMedia('playback',{state:${t.state}})")
            }
        }
        if (t != null && tick % 15 == 0) {
            js("__weMedia('timeline',{position:${t.positionNowMs() / 1000.0},duration:${t.durationMs / 1000.0}})")
        }
    }

    private fun js(code: String) {
        web.evaluateJavascript("window.__weMedia&&(function(){$code})()", null)
    }

    companion object {
        const val HOST = "we.local"

        /** window.__weAudio(arr) / __weMedia(kind, obj) are called natively; pages register via wallpaperRegister*Listener. */
        const val SHIM = """(function(){if(window.__weShim)return;window.__weShim=true;
// A <video> whose src was set to null (-> .../null) must stay invisible, as in Wallpaper Engine; Chrome would paint a grey error box over the page.
try{var st=document.createElement('style');st.textContent='video[src="null"],video[src=""],video[src$="/null"],video:not([src]){display:none!important}';(document.head||document.documentElement).appendChild(st)}catch(e){}
// Wallpapers size text as screenHeight/300*N, tuned for a landscape PC. On a portrait phone that is huge, so scale it down by width (relative to 16:9).
document.addEventListener('DOMContentLoaded',function(){try{var ids=['clock','oDate','weather'],busy=false;
function fix(e){if(busy)return;var w=innerWidth,h=innerHeight;if(w>=h)return;var px=parseFloat(e.style.fontSize);if(!(px>0))return;var k=w/(h*16/9);if(e.__k===e.style.fontSize)return;busy=true;e.style.fontSize=Math.max(1,Math.round(px*k))+'px';e.__k=e.style.fontSize;busy=false}
ids.forEach(function(i){var e=document.getElementById(i);if(!e)return;fix(e);new MutationObserver(function(){fix(e)}).observe(e,{attributes:true,attributeFilter:['style']})})}catch(e){}});
// WE-ANDROID: p may be a delta (live edit from the details page). fetchall directory properties are NOT passed to applyUserProperties, they go to userDirectoryFiles*.
window.__weProps=function(p){try{var w=window.__weLastProps=window.__weLastProps||{},q={},n=0;Object.keys(p).forEach(function(k){var o=p[k];w[k]=o;if(!(o&&o.type==='directory'&&o.mode==='fetchall')){q[k]=o;n++}});var l=window.wallpaperPropertyListener;if(l&&l.applyUserProperties&&n)l.applyUserProperties(q);__weDirs(l,p)}catch(e){}};
// WE-ANDROID: file:/// is blocked from the https origin; hand pages https://we.local/__f/<rel> (segments percent-encoded) instead.
function weUrl(f){try{return 'https://we.local/__f/'+String(f).replace(/^\/+/,'').split('/').map(encodeURIComponent).join('/')}catch(e){return 'file:///'+f}}
// WE-ANDROID: directory helpers. __ls/<dir> (served natively) lists files in a wallpaper-relative (or __user/) folder as relative paths.
function weList(v,cb){try{v=String(v==null?'':v).replace(/\\/g,'/').replace(/^file:\/\/\//,'').replace(/^\/+/,'').replace(/\/+$/,'');
if(!v||/^[A-Za-z]:/.test(v)||v.indexOf('..')>=0){cb([]);return}
fetch('https://we.local/__ls/'+v.split('/').map(encodeURIComponent).join('/')).then(function(r){return r.ok?r.json():[]}).then(function(a){cb(Array.isArray(a)?a:[])},function(){cb([])})}catch(e){try{cb([])}catch(e2){}}}
// WE-ANDROID: fetchall directory properties: userDirectoryFilesAddedOrChanged(prop, files) for new files, userDirectoryFilesRemoved(prop, files) for ones gone since the previously delivered list.
function __weDirs(l,p){if(!l||!p||!(l.userDirectoryFilesAddedOrChanged||l.userDirectoryFilesRemoved))return;var v=l.__weDv=l.__weDv||{},pr=l.__weDp=l.__weDp||{};
Object.keys(p).forEach(function(k){try{var o=p[k];if(!o||o.type!=='directory'||o.mode!=='fetchall')return;var val=String(o.value==null?'':o.value);if(v[k]===val)return;v[k]=val;
weList(val,function(a){try{if(v[k]!==val)return;var n=a.map(weUrl),old=pr[k]||[];pr[k]=n;var rem=old.filter(function(x){return n.indexOf(x)<0}),add=n.filter(function(x){return old.indexOf(x)<0});
if(rem.length&&l.userDirectoryFilesRemoved)l.userDirectoryFilesRemoved(k,rem);if(add.length&&l.userDirectoryFilesAddedOrChanged)l.userDirectoryFilesAddedOrChanged(k,add)}catch(e){}})}catch(e){}})}
// WE-ANDROID: wallpaperRequestRandomFileForProperty(prop, cb): random file from the folder the directory property points to, else cb(prop,'').
window.wallpaperRequestRandomFileForProperty=function(n,cb){try{if(typeof cb!=='function')return;var o=(window.__weLastProps||{})[n];
weList(o&&o.value,function(a){try{cb(n,a.length?weUrl(a[Math.floor(Math.random()*a.length)]):'')}catch(e){}})}catch(e){}};
// WE-ANDROID: applyGeneralProperties({fps}) once per listener, setPaused(bool) from native start()/stop().
window.__weGen=function(fps){try{var l=window.wallpaperPropertyListener;if(l&&l.applyGeneralProperties&&!l.__weGenDone){l.__weGenDone=1;l.applyGeneralProperties({fps:fps})}}catch(e){}};
window.__weSetPaused=function(b){try{var l=window.wallpaperPropertyListener;if(l&&l.setPaused)l.setPaused(!!b)}catch(e){}};
var L={audio:[],status:[],properties:[],thumbnail:[],playback:[],timeline:[]},last={};
function reg(k,cb){if(typeof cb!=='function')return;L[k].push(cb);if(last[k]!==undefined){try{cb(last[k])}catch(e){}}}
window.wallpaperRegisterAudioListener=function(cb){reg('audio',cb)};
window.wallpaperRegisterMediaStatusListener=function(cb){reg('status',cb)};
window.wallpaperRegisterMediaPropertiesListener=function(cb){reg('properties',cb)};
window.wallpaperRegisterMediaThumbnailListener=function(cb){reg('thumbnail',cb)};
window.wallpaperRegisterMediaPlaybackListener=function(cb){reg('playback',cb)};
window.wallpaperRegisterMediaTimelineListener=function(cb){reg('timeline',cb)};
function fire(k,v){last[k]=v;L[k].forEach(function(f){try{f(v)}catch(e){}})}
window.__weAudio=function(a){fire('audio',a)};
window.__weMedia=function(k,o){fire(k,o)};
// WE-ANDROID safety net: rewrite runtime-built 'file:///' URLs (img/video/audio src, fetch, XHR) to the virtual origin.
function weFix(u){try{if(typeof u==='string'&&u.indexOf('file:///')===0)return 'https://we.local/__f/'+u.substring(8);if(u&&typeof u==='object'&&typeof u.url==='string'&&u.url.indexOf('file:///')===0)return 'https://we.local/__f/'+u.url.substring(8)}catch(e){}return u}
try{[HTMLMediaElement,HTMLImageElement,HTMLSourceElement].forEach(function(C){try{var d=Object.getOwnPropertyDescriptor(C.prototype,'src');if(d&&d.set)Object.defineProperty(C.prototype,'src',{configurable:true,enumerable:d.enumerable,get:d.get,set:function(v){d.set.call(this,weFix(v))}})}catch(e){}})}catch(e){}
try{var sa=Element.prototype.setAttribute;Element.prototype.setAttribute=function(n,v){try{if(String(n).toLowerCase()==='src')v=weFix(v)}catch(e){}return sa.call(this,n,v)}}catch(e){}
try{var of=window.fetch;if(of)window.fetch=function(u,o){return of.call(this,weFix(u),o)}}catch(e){}
try{var ox=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){var a=Array.prototype.slice.call(arguments);a[1]=weFix(u);return ox.apply(this,a)}}catch(e){}
window.__weMedia('status',{enabled:false});
})();"""

        private val HEAD = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        private val HTML = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)

        /** Puts the shim right after <head> (or <html>) so they apply before any page script. */
        /** Pages build local-file URLs as 'file:///' + property value; point those at the virtual origin instead. */
        const val FILE_PREFIX = "__f/"
        private fun fixFileUrls(s: String) = if (s.contains("file:///")) s.replace("file:///", "https://$HOST/$FILE_PREFIX") else s

        fun injectInto(html: String): String {
            val clean = fixFileUrls(html)
            val tag = "<script>$SHIM</script>"
            val m = HEAD.find(clean) ?: HTML.find(clean)
            return if (m != null) clean.substring(0, m.range.last + 1) + tag + clean.substring(m.range.last + 1) else tag + clean
        }

        /** The wallpaper's folder: the nearest ancestor holding project.json, else the page's own folder. */
        fun rootOf(page: File): File {
            var d = page.parentFile
            var i = 0
            while (d != null && i < 8) {
                if (File(d, "project.json").isFile) return d
                d = d.parentFile; i++
            }
            return page.parentFile ?: page
        }

        /** project.json's general.properties, as the object WE passes to applyUserProperties. */
        fun readProperties(root: File, preset: File? = null, edits: JSONObject? = null): String? = runCatching {
            val j = JSONObject(File(root, "project.json").readText().trimStart('\uFEFF'))
            val props = j.optJSONObject("general")?.optJSONObject("properties") ?: return null
            val out = JSONObject()
            for (k in props.keys()) {
                val p = props.optJSONObject(k) ?: continue
                if (p.has("value")) out.put(k, JSONObject().put("value", p.get("value")).put("type", p.optString("type")).put("text", p.optString("text")).put("mode", p.optString("mode")))
            }
            val over = preset?.let {
                runCatching { JSONObject(File(it, "project.json").readText().trimStart('\uFEFF')).optJSONObject("preset") }.getOrNull()
            }
            if (over != null) for (k in over.keys()) {
                val v = over.opt(k) ?: continue
                val cur = out.optJSONObject(k)
                if (cur != null) cur.put("value", v) else out.put(k, JSONObject().put("value", v).put("type", "").put("text", ""))
            }
            // WE-ANDROID: the user's own values win over defaults and preset values.
            if (edits != null) for (k in edits.keys()) out.optJSONObject(k)?.put("value", edits.get(k))
            out.toString()
        }.getOrNull()

        /** WE-ANDROID: user-edited property values per wallpaper id ({key: value}), kept in Orientation's prefs. */
        const val EDIT_PREFIX = "wp."
        const val USER_PREFIX = "__user/"
        fun edits(ctx: android.content.Context, id: String): JSONObject =
            runCatching { JSONObject(Orientation.prefs(ctx).getString(EDIT_PREFIX + id, null) ?: "{}") }.getOrDefault(JSONObject())
        fun setEdits(ctx: android.content.Context, id: String, o: JSONObject) {
            val e = Orientation.prefs(ctx).edit()
            if (o.length() == 0) e.remove(EDIT_PREFIX + id) else e.putString(EDIT_PREFIX + id, o.toString())
            e.apply()
        }
        fun userDir(ctx: android.content.Context, id: String) = File(ctx.filesDir, "web_user/$id")

        /** WE-ANDROID: property definitions (key,type,text,value,min,max,step,mode,options[label,value]) for the details page, in project.json "order". */
        fun uiProperties(root: File, preset: File? = null): List<JSONObject> = runCatching {
            val props = JSONObject(File(root, "project.json").readText().trimStart('\uFEFF')).optJSONObject("general")?.optJSONObject("properties")
                ?: return emptyList()
            val over = preset?.let { runCatching { JSONObject(File(it, "project.json").readText().trimStart('\uFEFF')).optJSONObject("preset") }.getOrNull() }
            props.keys().asSequence().mapNotNull { k ->
                val p = props.optJSONObject(k) ?: return@mapNotNull null
                if (p.optString("type") !in setOf("color", "slider", "bool", "combo", "textinput", "file", "directory")) return@mapNotNull null
                if (p.optBoolean("visible", true).not()) return@mapNotNull null
                JSONObject(p.toString()).put("key", k).also { if (over?.has(k) == true) it.put("value", over.get(k)) }
            }.sortedBy { it.optDouble("order", 0.0) }.toList()
        }.getOrDefault(emptyList())

        /** WE-ANDROID: copies a picked file into a fresh user dir folder; returns the "__user/..." value for the property (or null). */
        fun importFile(ctx: android.content.Context, id: String, key: String, uri: android.net.Uri): String? = runCatching {
            val name = (ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?: "file").replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val sub = freshDir(ctx, id, key)
            ctx.contentResolver.openInputStream(uri)!!.use { i -> File(sub, name).outputStream().use { o -> i.copyTo(o) } }
            USER_PREFIX + sub.name + "/" + name
        }.getOrNull()

        /** WE-ANDROID: copies the files directly inside a picked SAF folder (max 2000) into a fresh user dir folder; returns the "__user/<dir>" value. */
        fun importTree(ctx: android.content.Context, id: String, key: String, tree: android.net.Uri): String? = runCatching {
            val sub = freshDir(ctx, id, key)
            val treeId = android.provider.DocumentsContract.getTreeDocumentId(tree)
            val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
            val found = ArrayList<Pair<String, android.net.Uri>>()
            ctx.contentResolver.query(kids, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME, android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext() && found.size < 2000) {
                    if (c.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) continue
                    found.add(c.getString(1) to android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)))
                }
            }
            for ((name, uri) in found) {
                val n = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                ctx.contentResolver.openInputStream(uri)?.use { i -> File(sub, n).outputStream().use { o -> i.copyTo(o) } }
            }
            USER_PREFIX + sub.name
        }.getOrNull()

        private fun freshDir(ctx: android.content.Context, id: String, key: String): File {
            val base = userDir(ctx, id).also { it.mkdirs() }
            val safe = key.replace(Regex("[^A-Za-z0-9_-]"), "_")
            base.listFiles()?.filter { it.name.startsWith(safe + "-") }?.forEach { it.deleteRecursively() }
            return File(base, safe + "-" + System.currentTimeMillis()).also { it.mkdirs() }
        }

        private val MIME = mapOf(
            "html" to "text/html", "htm" to "text/html", "js" to "text/javascript", "mjs" to "text/javascript",
            "css" to "text/css", "json" to "application/json", "wasm" to "application/wasm", "svg" to "image/svg+xml",
            "woff" to "font/woff", "woff2" to "font/woff2", "ttf" to "font/ttf", "otf" to "font/otf",
            "mp4" to "video/mp4", "webm" to "video/webm", "ogg" to "audio/ogg", "mp3" to "audio/mpeg", "wav" to "audio/wav",
            "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp",
            "txt" to "text/plain", "xml" to "text/xml", "glsl" to "text/plain", "frag" to "text/plain", "vert" to "text/plain",
        )

        private fun mimeOf(f: File): String {
            val ext = f.extension.lowercase()
            return MIME[ext] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }

        private fun notFound() = WebResourceResponse(
            "text/plain", "utf-8", 404, "Not Found", mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0)),
        )

        /** WE-ANDROID: "__ls/<dir>" returns a JSON array of the files directly in that wallpaper-relative folder (as wallpaper-relative paths). */
        const val LS_PREFIX = "__ls/"
        private fun listDir(root: File, rel0: String, userDir: File?): WebResourceResponse {
            val user = rel0.startsWith(USER_PREFIX) // WE-ANDROID
            val rel = if (user) rel0.removePrefix(USER_PREFIX) else rel0
            val prefix = if (user) USER_PREFIX else ""
            val base = runCatching { (if (user) userDir ?: return notFound() else root).canonicalFile }.getOrNull() ?: return notFound()
            val d = runCatching { File(base, android.net.Uri.decode(rel)).canonicalFile }.getOrNull() ?: return notFound()
            if (!(d.path.startsWith(base.path + File.separator)) || !d.isDirectory) return notFound()
            val arr = org.json.JSONArray()
            d.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.take(5000)?.forEach {
                arr.put(prefix + it.relativeTo(base).path.replace(File.separatorChar, '/'))
            }
            return WebResourceResponse(
                "application/json", "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache"),
                ByteArrayInputStream(arr.toString().toByteArray(Charsets.UTF_8)),
            )
        }

        /** Serves a file under [root] for the virtual origin, with CORS and Range support (needed by <video> / <audio>). */
        fun serve(root: File, urlPath: String, range: String?, preset: File? = null, userDir: File? = null): WebResourceResponse {
            val rel0 = urlPath.trimStart('/')
            if (rel0.startsWith(LS_PREFIX)) return listDir(root, rel0.removePrefix(LS_PREFIX), userDir)
            val viaFileUrl = rel0.startsWith(FILE_PREFIX)
            val rel1 = if (viaFileUrl) rel0.removePrefix(FILE_PREFIX) else rel0
            // WE-ANDROID: "__user/x" is a file the user picked for a file/directory property.
            val userRel = rel1.startsWith(USER_PREFIX) && userDir != null
            val rel = if (userRel) rel1.removePrefix(USER_PREFIX) else rel1
            // 'file:///x' lookups: the preset's own folder first, then the wallpaper it belongs to.
            val bases = if (userRel) listOf(userDir!!) else if (viaFileUrl) listOfNotNull(preset, root) else listOf(root)
            var f: File? = null
            for (b in bases) {
                val base = runCatching { b.canonicalFile }.getOrNull() ?: continue
                val c = runCatching { File(base, rel).canonicalFile }.getOrNull() ?: continue
                if ((c.path == base.path || c.path.startsWith(base.path + File.separator)) && c.isFile) { f = c; break }
            }
            if (f == null) return notFound()
            val mime = mimeOf(f)
            val text = mime.startsWith("text/") || mime == "application/json"
            val headers = mutableMapOf("Access-Control-Allow-Origin" to "*", "Accept-Ranges" to "bytes", "Cache-Control" to "no-cache")
            val enc = if (text) "utf-8" else null
            return try {
                if (mime == "text/html") {
                    val bytes = injectInto(f.readText(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
                    return WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(bytes))
                }
                if (mime == "text/javascript" && f.length() < 8_000_000) {
                    val src = f.readText(Charsets.UTF_8)
                    if (src.contains("file:///")) {
                        val bytes = fixFileUrls(src).toByteArray(Charsets.UTF_8)
                        return WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(bytes))
                    }
                }
                val len = f.length()
                val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
                if (m != null && len > 0) {
                    val a = m.groupValues[1]; val b = m.groupValues[2]
                    val start = if (a.isEmpty()) (len - (b.toLongOrNull() ?: 0)).coerceAtLeast(0) else a.toLong()
                    val end = if (a.isEmpty() || b.isEmpty()) len - 1 else b.toLong().coerceAtMost(len - 1)
                    if (start > end || start >= len) return WebResourceResponse(
                        mime, enc, 416, "Range Not Satisfiable", headers + ("Content-Range" to "bytes */$len"), ByteArrayInputStream(ByteArray(0)),
                    )
                    headers["Content-Range"] = "bytes $start-$end/$len"
                    headers["Content-Length"] = (end - start + 1).toString()
                    WebResourceResponse(mime, enc, 206, "Partial Content", headers, slice(f, start, end - start + 1))
                } else {
                    headers["Content-Length"] = len.toString()
                    WebResourceResponse(mime, enc, 200, "OK", headers, f.inputStream())
                }
            } catch (_: Throwable) { notFound() }
        }

        private fun slice(f: File, start: Long, length: Long): InputStream {
            val raf = RandomAccessFile(f, "r")
            raf.seek(start)
            return object : InputStream() {
                var left = length
                override fun read(): Int {
                    if (left <= 0) return -1
                    left--; return raf.read()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) return -1
                    val n = raf.read(b, off, minOf(len.toLong(), left).toInt())
                    if (n > 0) left -= n
                    return n
                }
                override fun close() = raf.close()
            }
        }
    }
}
