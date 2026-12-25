
package com.goldtradingpro

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var lastNotified = "WAIT"
    private var lastCandle = 0L

    private val poll = object : Runnable {
        override fun run() {
            executor.execute {
                val result = try {
                    fetchAndAnalyse()
                } catch (e: Exception) {
                    JSONObject()
                        .put("ok", false)
                        .put("error", e.message ?: "Market data unavailable")
                }

                runOnUiThread {
                    if (::web.isInitialized) {
                        web.evaluateJavascript(
                            "renderData(${result})",
                            null
                        )

                        if (result.optBoolean("ok")) {
                            maybeNotify(result)
                        }
                    }
                }
            }

            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        createNotificationChannel()

        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                77
            )
        }

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(AppBridge(), "AndroidApp")

        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        handler.post(poll)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        executor.shutdownNow()

        if (::web.isInitialized) {
            web.destroy()
        }

        super.onDestroy()
    }

    private inner class AppBridge {
        @JavascriptInterface
        fun appVersion(): String = "1.1"
    }

    private fun fetchAndAnalyse(): JSONObject {
        val url = URL(
            "https://query1.finance.yahoo.com/v8/finance/chart/GC=F?range=2d&interval=5m"
        )

        val conn = url.openConnection() as HttpURLConnection

        conn.connectTimeout = 12000
        conn.readTimeout = 12000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")

        val body = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(body).getJSONObject("chart")

        if (root.has("error") && !root.isNull("error")) {
            throw Exception("Market provider error")
        }

        val item = root.getJSONArray("result").optJSONObject(0)
            ?: throw Exception("No market data")

        val timestamps = item.getJSONArray("timestamp")
        val quote = item.getJSONObject("indicators")
            .getJSONArray("quote")
            .getJSONObject(0)

        val closes = mutableListOf<Double>()
        val highs = mutableListOf<Double>()
        val lows = mutableListOf<Double>()
        val opens = mutableListOf<Double>()
        val times = mutableListOf<Long>()

        for (i in 0 until timestamps.length()) {
            if (
                quote.getJSONArray("close").isNull(i) ||
                quote.getJSONArray("high").isNull(i) ||
                quote.getJSONArray("low").isNull(i) ||
                quote.getJSONArray("open").isNull(i)
            ) continue

            times.add(timestamps.getLong(i))
            closes.add(quote.getJSONArray("close").getDouble(i))
            highs.add(quote.getJSONArray("high").getDouble(i))
            lows.add(quote.getJSONArray("low").getDouble(i))
            opens.add(quote.getJSONArray("open").getDouble(i))
        }

        if (closes.size < 30) {
            throw Exception("Not enough 5-minute candles")
        }

        val ageMin =
            (System.currentTimeMillis() / 1000.0 - times.last()) / 60.0

        if (ageMin > 10) {
            throw Exception("Stale feed: ${"%.1f".format(ageMin)} minutes. No signal.")
        }

        val e9 = ema(closes, 9)
        val e21 = ema(closes, 21)
        val rsiValue = rsi(closes)
        val atrValue = atr(highs, lows, closes)

        val price = closes.last()
        val priorHigh = highs.takeLast(4).dropLast(1).maxOrNull() ?: price
        val priorLow = lows.takeLast(4).dropLast(1).minOrNull() ?: price

        var signal = "WAIT"

        if (
            e9 > e21 &&
            rsiValue in 52.0..70.0 &&
            price > priorHigh &&
            price > opens.last()
        ) {
            signal = "BUY"
        }

        if (
            e9 < e21 &&
            rsiValue in 30.0..48.0 &&
            price < priorLow &&
            price < opens.last()
        ) {
            signal = "SELL"
        }

        val distance = atrValue * 1.5

        val stop = when (signal) {
            "BUY" -> price - distance
            "SELL" -> price + distance
            else -> 0.0
        }

        val target = when (signal) {
            "BUY" -> price + distance * 1.5
            "SELL" -> price - distance * 1.5
            else -> 0.0
        }

        val arr = org.json.JSONArray()
        closes.takeLast(60).forEach { arr.put(it) }

        return JSONObject()
            .put("ok", true)
            .put("symbol", "GC=F")
            .put("price", price)
            .put("signal", signal)
            .put("rsi", rsiValue)
            .put("ema9", e9)
            .put("ema21", e21)
            .put("atr", atrValue)
            .put("entry", price)
            .put("stop", stop)
            .put("target", target)
            .put("age", ageMin)
            .put("candleTime", times.last())
            .put(
                "updated",
                java.text.SimpleDateFormat(
                    "HH:mm:ss 'local'",
                    java.util.Locale.getDefault()
                ).format(java.util.Date())
            )
            .put("closes", arr)
    }

    private fun ema(v: List<Double>, period: Int): Double {
        val k = 2.0 / (period + 1)
        var out = v.first()

        for (x in v.drop(1)) {
            out = x * k + out * (1 - k)
        }

        return out
    }

    private fun rsi(v: List<Double>): Double {
        var gain = 0.0
        var loss = 0.0

        for (i in (v.size - 14) until v.size) {
            val d = v[i] - v[i - 1]
            if (d >= 0) gain += d else loss -= d
        }

        gain /= 14.0
        loss /= 14.0

        return if (loss == 0.0) {
            100.0
        } else {
            100.0 - 100.0 / (1.0 + gain / loss)
        }
    }

    private fun atr(
        h: List<Double>,
        l: List<Double>,
        c: List<Double>
    ): Double {
        val tr = mutableListOf<Double>()

        for (i in 1 until h.size) {
            tr.add(
                maxOf(
                    h[i] - l[i],
                    abs(h[i] - c[i - 1]),
                    abs(l[i] - c[i - 1])
                )
            )
        }

        return tr.takeLast(14).average()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                "signals",
                "Trading signals",
                NotificationManager.IMPORTANCE_DEFAULT
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun maybeNotify(d: JSONObject) {
        val signal = d.optString("signal", "WAIT")
        val candle = d.optLong("candleTime", 0L)

        if (
            signal == "WAIT" ||
            signal == lastNotified ||
            candle == lastCandle
        ) return

        lastNotified = signal
        lastCandle = candle

        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return

        val notification = NotificationCompat.Builder(this, "signals")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("GOLD TRADING PRO · $signal")
            .setContentText(
                "New M5 scanner signal on COMEX gold futures proxy. Verify price before any manual trade."
            )
            .setAutoCancel(true)
            .build()

        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        manager.notify(1001, notification)
    }
}
