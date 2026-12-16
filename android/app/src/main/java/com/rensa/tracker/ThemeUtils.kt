package com.rensa.tracker

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/** Single source of truth for theme colours. Keeps the AppCompat look intact. */
object ThemeUtils {
    private const val PREFS = "rensa_theme"
    private const val GREEN = 0xFF2E7D32.toInt()
    private const val RED = 0xFFC62828.toInt()

    fun dark(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("dark", false)

    fun bg(ctx: Context) = if (dark(ctx)) 0xFF0E1117.toInt() else 0xFFFFFFFF.toInt()
    fun text(ctx: Context) = if (dark(ctx)) 0xFFE8EDF7.toInt() else 0xFF161B26.toInt()
    fun muted(ctx: Context) = if (dark(ctx)) 0xFF93A2BF.toInt() else 0xFF666666.toInt()
    fun card(ctx: Context) = if (dark(ctx)) 0xFF253047.toInt() else 0xFFEEEEEE.toInt()
    fun added() = GREEN
    fun removed() = RED

    fun accent(ctx: Context): Int {
        val i = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("accent", 0)
        return intArrayOf(0xFF7C5CFF.toInt(), 0xFFE5484D.toInt(),
            0xFF0096C7.toInt(), 0xFFF59F00.toInt())[i.coerceIn(0, 3)]
    }

    /** Must be called before setContentView so XML ?attr colours resolve correctly. */
    fun apply(activity: Activity) {
        activity.setTheme(if (dark(activity)) R.style.RensaTheme_Dark else R.style.RensaTheme)
    }

    fun toggle(activity: Activity) {
        val p = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putBoolean("dark", !dark(activity)).apply()
        AppCompatDelegate.setDefaultNightMode(
            if (dark(activity)) AppCompatDelegate.MODE_NIGHT_NO else AppCompatDelegate.MODE_NIGHT_YES)
    }
}
