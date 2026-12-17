package com.music.spotui.data.preferences

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.spotui.di.Graph

/**
 * Off by default: the app is fully client-side. Turned on, songs that the on-device sources
 * cannot play are fetched through our own relay server (which resolves and streams them).
 */
object ServerRelayPref {
    private const val PREF = "settings_prefs"
    private const val KEY = "server_relay_on"

    var on by mutableStateOf(initial(Graph.app))
        private set

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    private fun initial(c: Context) = prefs(c).getBoolean(KEY, false)

    fun set(c: Context, value: Boolean) {
        if (value == on) return
        on = value
        prefs(c).edit().putBoolean(KEY, value).apply()
    }
}
