package com.weworkshop.app.wallpaper

import android.content.Context
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.view.Display

/**
 * Which way a wallpaper is drawn. The wallpaper is rendered on a canvas turned by this many
 * degrees (clockwise) and then turned back to fit the screen, so a landscape canvas shows on a
 * portrait phone held on its side. Kept per wallpaper (by Workshop id), shared by all engines.
 */
object Orientation {
    /** Follow the phone: turn by the display rotation while the wallpaper surface stays portrait. */
    const val AUTO = -1
    val CHOICES = listOf(0, 90, 180, 270, AUTO)

    private const val PREFS = "orientation"
    private val ID = Regex("^\\d{6,}$")

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Workshop id found in a path (the last all-digit folder name), or null. */
    fun idOf(path: String?): String? = path?.split('/', '\\')?.lastOrNull { ID.matches(it) }

    fun get(ctx: Context, id: String?): Int = if (id == null) 0 else prefs(ctx).getInt("o.$id", 0)

    fun set(ctx: Context, id: String, value: Int) {
        val e = prefs(ctx).edit()
        if (value == 0) e.remove("o.$id") else e.putInt("o.$id", value)
        e.apply()
    }

    fun isKey(key: String?) = key != null && (key.startsWith("o.") || key.startsWith("b.") || key.startsWith("g.") || key.startsWith("e.") || key.startsWith("m.") || key.startsWith("x."))

    /** Brightness of one wallpaper in percent (100 = as drawn), 50..300. */
    fun brightness(ctx: Context, id: String?): Int = if (id == null) 100 else prefs(ctx).getInt("b.$id", 100)

    fun setBrightness(ctx: Context, id: String, value: Int) {
        val e = prefs(ctx).edit()
        if (value == 100) e.remove("b.$id") else e.putInt("b.$id", value.coerceIn(50, 300))
        e.apply()
    }

    /** The turn to apply now: 0, 90, 180 or 270. [w] x [h] is the wallpaper surface (0 when unknown). */
    fun effective(ctx: Context, setting: Int, w: Int, h: Int): Int {
        if (setting != AUTO) return setting
        if (w > h) return 0 // the system already turned the wallpaper with the display
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        return (dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0) * 90
    }
}
