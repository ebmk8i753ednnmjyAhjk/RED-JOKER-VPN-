package com.redjoker.vpn

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogStore(context: Context) {
    private val preferences = context.getSharedPreferences("vpn_logs", Context.MODE_PRIVATE)

    @Synchronized
    fun add(message: String) {
        val timestamp = SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date())
        val updated = (entries() + "$timestamp  $message").takeLast(MAX_ENTRIES)
        preferences.edit().putString(KEY_ENTRIES, updated.joinToString("\n")).apply()
    }

    @Synchronized
    fun entries(): List<String> = preferences.getString(KEY_ENTRIES, null)
        ?.lineSequence()
        ?.filter(String::isNotBlank)
        ?.toList()
        .orEmpty()

    @Synchronized
    fun clear() {
        preferences.edit().remove(KEY_ENTRIES).apply()
    }

    private companion object {
        const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 100
    }
}
