package com.poolline.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF

/** Thin wrapper around SharedPreferences (all data stays on device). */
class Settings(context: Context) {
    val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("poolline", Context.MODE_PRIVATE)

    /** Object ball path (Branch A) color: 0 = Bright Orange (#F57C00), 1 = Yellow (#FFD600). */
    var objectColorIndex: Int
        get() = sp.getInt("obj_color", 0)
        set(v) = sp.edit().putInt("obj_color", v).apply()

    /** Cue ball deflection path (Branch B) color: 0 = Cyan (#00E5FF), 1 = White (#FFFFFF). */
    var cueColorIndex: Int
        get() = sp.getInt("cue_color", 0)
        set(v) = sp.edit().putInt("cue_color", v).apply()

    var showCuePath: Boolean
        get() = sp.getBoolean("show_cue", true)
        set(v) = sp.edit().putBoolean("show_cue", v).apply()

    /** Maximum cushion reflections: 0 = straight line to rail, 1..6 = multi-cushion bank prediction. */
    var maxBounces: Int
        get() = sp.getInt("max_bounces", 3).coerceIn(0, 6)
        set(v) = sp.edit().putInt("max_bounces", v.coerceIn(0, 6)).apply()

    /** Line thickness in dp. */
    var thickness: Float
        get() = sp.getFloat("thickness", 2.5f)
        set(v) = sp.edit().putFloat("thickness", v).apply()

    var opacity: Float
        get() = sp.getFloat("opacity", 0.85f)
        set(v) = sp.edit().putFloat("opacity", v).apply()

    var fps: Int
        get() = sp.getInt("fps", 6)
        set(v) = sp.edit().putInt("fps", v).apply()

    /** Minimum value of the weakest RGB channel for a pixel to count as "white". */
    var whiteThreshold: Int
        get() = sp.getInt("white", 200)
        set(v) = sp.edit().putInt("white", v).apply()

    val objectColor: Int get() = OBJECT_COLORS[objectColorIndex.coerceIn(0, 1)]
    val cueColor: Int get() = CUE_COLORS[cueColorIndex.coerceIn(0, 1)]
    val isCueWhite: Boolean get() = cueColorIndex.coerceIn(0, 1) == 1

    /** Table rect is stored per screen size so portrait/landscape each keep their own. */
    fun loadRect(w: Int, h: Int): RectF? {
        val key = "rect_${w}x$h"
        if (!sp.contains("$key.l")) return null
        return RectF(
            sp.getFloat("$key.l", 0f), sp.getFloat("$key.t", 0f),
            sp.getFloat("$key.r", 0f), sp.getFloat("$key.b", 0f)
        )
    }

    fun saveRect(w: Int, h: Int, r: RectF) {
        val key = "rect_${w}x$h"
        sp.edit().putFloat("$key.l", r.left).putFloat("$key.t", r.top)
            .putFloat("$key.r", r.right).putFloat("$key.b", r.bottom).apply()
    }

    companion object {
        val OBJECT_COLORS = intArrayOf(0xFFF57C00.toInt(), 0xFFFFD600.toInt())
        val OBJECT_COLOR_NAMES = listOf("Orange", "Yellow")
        val CUE_COLORS = intArrayOf(0xFF00E5FF.toInt(), 0xFFFFFFFF.toInt())
        val CUE_COLOR_NAMES = listOf("Cyan", "White")
    }
}
