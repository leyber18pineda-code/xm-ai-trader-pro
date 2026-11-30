package com.xmaitrader.pro

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class FloatingService : Service() {
    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var panel: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        showBubble()
        return START_STICKY
    }

    private fun startAsForeground() {
        val channelId = "xm_ai_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "XM AI floating assistant", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId).setContentTitle("XM AI TRADER PRO")
                .setContentText("La burbuja flotante está activa").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setContentTitle("XM AI TRADER PRO")
                .setContentText("La burbuja flotante está activa").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        }
        startForeground(1001, notification)
    }

    private fun params(width: Int, height: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; x = 24; y = 220 }

    private fun rounded(color: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = 28f }

    private fun showBubble() {
        if (bubble != null) return
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val b = TextView(this).apply {
            text = "XM\nAI"; textSize = 14f; setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = rounded(Color.rgb(21, 101, 192)); setPadding(18, 12, 18, 12)
            setOnClickListener { showPanel() }
        }
        val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        b.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { startX = p.x; startY = p.y; touchX = event.rawX; touchY = event.rawY; false }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (event.rawX - touchX).toInt()
                    p.y = startY + (event.rawY - touchY).toInt()
                    wm.updateViewLayout(b, p); true
                }
                else -> false
            }
        }
        wm.addView(b, p); bubble = b
    }

    private fun ema(values: List<Double>, period: Int): Double {
        val multiplier = 2.0 / (period + 1.0)
        var value = values.take(period).average()
        for (i in period until values.size) value = (values[i] - value) * multiplier + value
        return value
    }

    private fun rsi(values: List<Double>, period: Int = 14): Double {
        var gains = 0.0
        var losses = 0.0
        for (i in values.size - period until values.size) {
            val change = values[i] - values[i - 1]
            if (change > 0) gains += change else losses -= change
        }
        if (losses == 0.0) return 100.0
        val averageGain = gains / period
        val averageLoss = losses / period
        return 100.0 - (100.0 / (1.0 + averageGain / averageLoss))
    }

    private fun parseUtcMillis(value: String): Long {
        val normalized = value.take(19) + "Z"
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.parse(normalized)?.time ?: 0L
    }

    private fun analyzeEurUsd(): String {
        val quoteConn = URL("https://biquote.io/api/EURUSD").openConnection() as HttpURLConnection
        quoteConn.connectTimeout = 10000
        quoteConn.readTimeout = 10000
        quoteConn.requestMethod = "GET"
        val quoteStatus = quoteConn.responseCode
        if (quoteStatus != 200) throw Exception("Cotización HTTP " + quoteStatus)
        val quote = JSONObject(quoteConn.inputStream.bufferedReader().use { it.readText() })
        quoteConn.disconnect()

        val quoteAge = quote.optDouble("quoteAgeSeconds", 999999.0)
        if (quote.optBoolean("stale", true) || quoteAge > 180.0 || quote.optString("marketState") != "open") {
            return "WAIT — mercado cerrado o cotización antigua. No se genera señal."
        }

        val candleConn = URL("https://biquote.io/api/EURUSD/ohlc?interval=1m&limit=100").openConnection() as HttpURLConnection
        candleConn.connectTimeout = 10000
        candleConn.readTimeout = 10000
        candleConn.requestMethod = "GET"
        val candleStatus = candleConn.responseCode
        if (candleStatus != 200) throw Exception("Velas M1 HTTP " + candleStatus)
        val candleData = JSONObject(candleConn.inputStream.bufferedReader().use { it.readText() })
        candleConn.disconnect()

        val bars = candleData.optJSONArray("bars") ?: throw Exception("La API no devolvió velas")
        val closed = mutableListOf<Pair<Long, Double>>()
        for (i in 0 until bars.length()) {
            val bar = bars.optJSONObject(i) ?: continue
            if (bar.optBoolean("isOpen", false)) continue
            val time = parseUtcMillis(bar.optString("openTime"))
            val close = bar.optDouble("close", Double.NaN)
            if (time > 0 && close.isFinite() && close > 0) closed.add(Pair(time, close))
        }
        val sorted = closed.sortedBy { it.first }
        if (sorted.size < 30) return "WAIT — solo llegaron ${sorted.size} velas cerradas; necesitamos al menos 30."

        val latestAgeSeconds = (System.currentTimeMillis() - (sorted.last().first + 60000L)) / 1000.0
        if (latestAgeSeconds > 180.0 || latestAgeSeconds < -60.0) {
            return "WAIT — las velas M1 no están suficientemente actualizadas."
        }

        val closes = sorted.map { it.second }
        val ema9 = ema(closes, 9)
        val ema21 = ema(closes, 21)
        val current = closes.last()
        val previous = closes[closes.size - 2]
        val rsiValue = rsi(closes)
        val direction = when {
            ema9 > ema21 && current > ema9 && current > previous && rsiValue in 52.0..68.0 -> "BUY"
            ema9 < ema21 && current < ema9 && current < previous && rsiValue in 32.0..48.0 -> "SELL"
            else -> "WAIT"
        }
        val confidence = when (direction) {
            "BUY", "SELL" -> "Condiciones técnicas alineadas"
            else -> "No hay confirmación suficiente"
        }
        return "EUR/USD · M1\nSeñal: $direction\nPrecio: " + String.format(Locale.US, "%.5f", quote.optDouble("mid")) +
            "\nEMA 9: " + String.format(Locale.US, "%.5f", ema9) +
            "\nEMA 21: " + String.format(Locale.US, "%.5f", ema21) +
            "\nRSI 14: " + String.format(Locale.US, "%.1f", rsiValue) +
            "\nVelas cerradas: " + sorted.size +
            "\n$confidence\nDatos externos de referencia; confirma el precio en XM. No garantiza resultados ni predice 60 segundos."
    }

    private fun showPanel() {
        if (panel != null) {
            try { wm.removeView(panel) } catch (_: Exception) {}
            panel = null
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(28, 24, 28, 24)
            background = rounded(Color.rgb(15, 23, 42))
        }
        val title = TextView(this).apply {
            text = "XM AI TRADER PRO"; textSize = 18f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
        }
        val subtitle = TextView(this).apply {
            text = "Analizador técnico EUR/USD · M1"; textSize = 13f
            setTextColor(Color.LTGRAY); setPadding(0, 8, 0, 16)
        }
        val analyze = Button(this).apply {
            text = "ANALIZAR"
            setOnClickListener {
                this.isEnabled = false
                subtitle.text = "Consultando cotización y velas M1..."
                Thread {
                    val result = try { analyzeEurUsd() }
                    catch (e: Exception) { "WAIT — no se pudo completar el análisis: " + (e.message ?: "error de conexión") }
                    mainHandler.post {
                        subtitle.text = result
                        this.isEnabled = true
                    }
                }.start()
            }
        }
        val close = Button(this).apply {
            text = "CERRAR"
            setOnClickListener {
                try { wm.removeView(panel) } catch (_: Exception) {}
                panel = null
            }
        }
        box.addView(title); box.addView(subtitle); box.addView(analyze); box.addView(close)
        val p = params(680, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            width = (resources.displayMetrics.widthPixels * 0.88f).toInt()
            x = (resources.displayMetrics.widthPixels * 0.06f).toInt()
            y = (resources.displayMetrics.heightPixels * 0.25f).toInt()
            flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        wm.addView(box, p); panel = box
    }

    override fun onDestroy() {
        try { bubble?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        bubble = null; panel = null
        super.onDestroy()
    }
}
