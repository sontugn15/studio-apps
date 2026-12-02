package com.studioapp.screentranslator

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val FILE = "screen_translator"
    const val TARGET = "target"
    const val ENABLED = "enabled"
    const val OCR = "ocr"
    const val ENGINE = "engine" // "google" (online) or "offline"
    const val BUBBLE_X = "bubble_x"
    const val BUBBLE_Y = "bubble_y"

    fun get(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun target(p: SharedPreferences): String = p.getString(TARGET, "vi") ?: "vi"
}
