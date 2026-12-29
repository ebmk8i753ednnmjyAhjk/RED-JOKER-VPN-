package com.redjoker.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class UsageTotals(val received: Long, val sent: Long)

class UsageStore(context: Context) {
    private val preferences = context.getSharedPreferences("usage_history", Context.MODE_PRIVATE)
    private var lastRx = 0L
    private var lastTx = 0L

    @Synchronized
    fun recordCounters(received: Long, sent: Long) {
        val rxDelta = if (received >= lastRx) received - lastRx else received
        val txDelta = if (sent >= lastTx) sent - lastTx else sent
        lastRx = received
        lastTx = sent
        if (rxDelta == 0L && txDelta == 0L) return

        val samples = readSamples()
        val day = System.currentTimeMillis() / TimeUnit.DAYS.toMillis(1)
        val sample = samples.optJSONObject(samples.length() - 1)
        if (sample != null && sample.optLong("day") == day) {
            sample.put("rx", sample.optLong("rx") + rxDelta)
            sample.put("tx", sample.optLong("tx") + txDelta)
        } else {
            samples.put(JSONObject().put("day", day).put("rx", rxDelta).put("tx", txDelta))
        }
        while (samples.length() > MAX_DAYS) samples.remove(0)
        preferences.edit().putString(KEY_SAMPLES, samples.toString()).apply()
    }

    @Synchronized
    fun totals(periodDays: Int?): UsageTotals {
        val samples = readSamples()
        val firstDay = periodDays?.let {
            System.currentTimeMillis() / TimeUnit.DAYS.toMillis(1) - it + 1
        } ?: Long.MIN_VALUE
        var rx = 0L
        var tx = 0L
        for (index in 0 until samples.length()) {
            val sample = samples.optJSONObject(index) ?: continue
            if (sample.optLong("day") >= firstDay) {
                rx += sample.optLong("rx")
                tx += sample.optLong("tx")
            }
        }
        return UsageTotals(rx, tx)
    }

    @Synchronized
    fun graph(periodDays: Int?): List<UsageTotals> {
        val samples = readSamples()
        val lastDay = System.currentTimeMillis() / TimeUnit.DAYS.toMillis(1)
        val byDay = HashMap<Long, UsageTotals>()
        for (index in 0 until samples.length()) {
            val sample = samples.optJSONObject(index) ?: continue
            byDay[sample.optLong("day")] = UsageTotals(
                sample.optLong("rx"),
                sample.optLong("tx")
            )
        }
        val firstDay = periodDays?.let { lastDay - it + 1 }
            ?: (byDay.keys.minOrNull() ?: lastDay)
        return (firstDay..lastDay).map { byDay[it] ?: UsageTotals(0, 0) }
    }

    private fun readSamples(): JSONArray = try {
        JSONArray(preferences.getString(KEY_SAMPLES, "[]"))
    } catch (_: org.json.JSONException) {
        JSONArray()
    }

    private companion object {
        const val KEY_SAMPLES = "daily_samples"
        const val MAX_DAYS = 400
    }
}
