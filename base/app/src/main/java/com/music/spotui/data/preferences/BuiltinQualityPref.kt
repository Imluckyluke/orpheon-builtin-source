package com.music.spotui.data.preferences

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.spotui.di.Graph

/** How the built-in source picks the audio: the default mix, higher bitrate, or lossless first. */
object BuiltinQualityPref {
    enum class Q { AUTO, HIGH, LOSSLESS }

    private const val PREF = "settings_prefs"
    private const val KEY = "builtin_quality"

    var value by mutableStateOf(initial(Graph.app))
        private set

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun initial(c: Context): Q = runCatching { Q.valueOf(prefs(c).getString(KEY, Q.AUTO.name)!!) }.getOrDefault(Q.AUTO)

    fun set(c: Context, q: Q) {
        if (q == value) return
        value = q
        prefs(c).edit().putString(KEY, q.name).apply()
    }
}
