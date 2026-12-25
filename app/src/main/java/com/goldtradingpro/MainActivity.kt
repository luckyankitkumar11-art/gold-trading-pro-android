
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val fetching = AtomicBoolean(false)

    private var pageReady = false
    private var lastNotified = "WAIT"
    private var lastCandle = 0L

    private val poll = object : Runnable {
        override fun run() {
            if (pageReady) {
                fetchMarketData()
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
        web.settings.allowFileAccess = true

        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)

                pageReady = true
                showStatus("Connecting to gold market data...")
                fetchMarketData()
            }
        }

        web.addJavascriptInterface(AppBridge(), "AndroidApp")

        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        handler.postDelayed(poll, 30_000)
    }

    override fun onDestroy() {
        pageReady = false
        handler.removeCallbacks(poll)
        executor.shutdownNow()

        if (::web.isInitialized) {
            web.stopLoading()
            web.destroy()
        }

        super.onDestroy()
    }

    private inner class AppBridge {

        @JavascriptInterface
        fun appVersion(): String = "1.2"

        @JavascriptInterface
        fun refresh() {
            runOnUiThread {
                showStatus("Refreshing market data...")
                fetchMarketData()
            }
        }
    }

    private fun showStatus(message: String) {
        if (!pageReady || !::web.isInitialized) return

        val safeMessage = JSONObject.quote(message)

        web.evaluateJavascript(
            "document.getElementById('status').textContent=$safeMessage",
            null
        )
    }

    private fun fetchMarketData() {
        if (!pageReady || !fetching.compareAndSet(false, true)) return

        showStatus("Loading 5-minute gold data...")

        executor.execute {
            val result = try {
                fetchAndAnalyse()
            } catch (e: Exception) {
                JSONObject()
                    .put("ok", false)
                    .put("error", e.message ?: "Market data unavailable")
            }

            runOnUiThread {
                if (pageReady && ::web.isInitialized) {
                    web.evaluateJavascript(
                        "renderData(${result.toString()})",
                        null
                    )

                    if (result.optBoolean("ok")) {
                        maybeNotify(result)
                    }
                }

                fetching.set(false)
            }
        }
    }

    private fun fetchAndAnalyse(): JSONObject {

        val url = URL(
            "https://query1.finance.yahoo.com/v8/finance/chart/GC=F?range=2d&interval=5m"
        )

        val conn = url.openConnection() as HttpURLConnection

        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        conn.setRequestProperty("Accept", "application/json")

        val body = try {
            val responseCode = conn.responseCode

            val stream = if (responseCode in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream
            }

            val response = stream?.bufferedReader()?.use {
                it.readText()
            } ?: ""

            if (responseCode !in 200..299) {
                throw Exception("Market provider HTTP error: $responseCode")
            }

            response
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(body).getJSONObject("chart")

        if (root.has("error") && !root.isNull("error")) {
            throw Exception("Yahoo Finance returned a market error")
        }

        val results = root.optJSONArray("result")
            ?: throw Exception("Market provider returned no results")

        val item = results.optJSONObject(0)
            ?: throw Exception("No gold market data available")

        val timestamps = item.getJSONArray("timestamp")

        val quote = item.getJSONObject("indicators")
            .getJSONArray("quote")
            .getJSONObject(0)

        val closeArray = quote.getJSONArray("close")
        val highArray = quote.getJSONArray("high")
        val lowArray = quote.getJSONArray("low")
        val openArray = quote.getJSONArray("open")

        val closes = mutableListOf<Double>()
        val highs = mutableListOf<Double>()
        val lows = mutableListOf<Double>()
        val opens = mutableListOf<Double>()
        val times = mutableListOf<Long>()

        for (i in 0 until timestamps.length()) {

            if (
                timestamps.isNull(i) ||
                closeArray.isNull(i) ||
                highArray.isNull(i) ||
                lowArray.isNull(i) ||
                openArray.isNull(i)
            ) continue

            times.add(timestamps.getLong(i))
            closes.add(closeArray.getDouble(i))
            highs.add(highArray.getDouble(i))
            lows.add(lowArray.getDouble(i))
            opens.add(openArray.getDouble(i))
        }

        if (closes.size < 30) {
            throw Exception("Not enough 5-minute candles")
        }

        val ageMin =
            (System.currentTimeMillis() / 1000.0 - times.last()) / 60.0

        if (ageMin < -2) {
            throw Exception("Market timestamp is invalid")
        }

        if (ageMin > 10) {
            throw Exception(
                "Stale market feed: ${"%.1f".format(Locale.US, ageMin)} minutes"
            )
        }

        val e9 = ema(closes, 9)
        val e21 = ema(closes, 21)
        val rsiValue = rsi(closes)
        val atrValue = atr(highs, lows, closes)

        val price = closes.last()

        val priorHigh = highs
            .takeLast(4)
            .dropLast(1)
            .maxOrNull() ?: price

        val priorLow = lows
            .takeLast(4)
            .dropLast(1)
            .minOrNull() ?: price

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

        val candles = org.json.JSONArray()

        closes.takeLast(60).forEach {
            candles.put(it)
        }

        val updated = SimpleDateFormat(
            "HH:mm:ss",
            Locale.getDefault()
        ).format(Date())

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
            .put("updated", updated)
            .put("closes", candles)
    }

    private fun ema(v: List<Double>, period: Int): Double {
        val k = 2.0 / (period + 1)
        var output = v.first()

        for (value in v.drop(1)) {
            output = value * k + output * (1 - k)
        }

        return output
    }

    private fun rsi(v: List<Double>): Double {
        var gain = 0.0
        var loss = 0.0

        for (i in (v.size - 14) until v.size) {
            val change = v[i] - v[i - 1]

            if (change >= 0) {
                gain += change
            } else {
                loss -= change
            }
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
        highs: List<Double>,
        lows: List<Double>,
        closes: List<Double>
    ): Double {

        val trueRanges = mutableListOf<Double>()

        for (i in 1 until highs.size) {
            trueRanges.add(
                maxOf(
                    highs[i] - lows[i],
                    abs(highs[i] - closes[i - 1]),
                    abs(lows[i] - closes[i - 1])
                )
            )
        }

        return trueRanges.takeLast(14).average()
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

    private fun maybeNotify(data: JSONObject) {

        val signal = data.optString("signal", "WAIT")
        val candle = data.optLong("candleTime", 0L)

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
