package com.poolline.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF

/** Thin wrapper around SharedPreferences (all data stays on device). */
class Settings(context: Context) {
    val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("poolline", Context.MODE_PRIVATE)

    var colorIndex: Int
        get() = sp.getInt("color", 0)
        set(v) = sp.edit().putInt("color", v).apply()

    /** Line thickness in dp. */
    var thickness: Float
        get() = sp.getFloat("thickness", 2f)
        set(v) = sp.edit().putFloat("thickness", v).apply()

    var opacity: Float
        get() = sp.getFloat("opacity", 0.85f)
        set(v) = sp.edit().putFloat("opacity", v).apply()

    var fps: Int
        get() = sp.getInt("fps", 6)
        set(v) = sp.edit().putInt("fps", v).apply()

    /** Minimum value of the weakest RGB channel for a pixel to count as "white". */
    var whiteThreshold: Int
        get() = sp.getInt("white", 225)
        set(v) = sp.edit().putInt("white", v).apply()

    /** Cue-ball path style: 0 = solid cyan, 1 = dashed orange. The object-ball path is always orange. */
    val cueColor: Int get() = COLORS[colorIndex.coerceIn(0, 1)]
    val cueDashed: Boolean get() = colorIndex == 1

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
        val OBJECT_COLOR = 0xFFF57C00.toInt()
        val COLORS = intArrayOf(0xFF00E5FF.toInt(), 0xFFF57C00.toInt())
        val COLOR_NAMES = listOf("Cyan (solid)", "Orange (dashed)")
    }
}
