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
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private data class EurUsdBar(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double
)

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

    private fun openJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 10000
        connection.requestMethod = "GET"
        try {
            val status = connection.responseCode
            if (status != 200) throw Exception("HTTP $status")
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun parseUtcMillis(value: String): Long {
        val normalized = value.take(19) + "Z"
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.parse(normalized)?.time ?: 0L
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
        if (losses == 0.0) return if (gains == 0.0) 50.0 else 100.0
        if (gains == 0.0) return 0.0
        val averageGain = gains / period
        val averageLoss = losses / period
        return 100.0 - (100.0 / (1.0 + averageGain / averageLoss))
    }

    private fun trueRange(bar: EurUsdBar, previousClose: Double): Double =
        max(bar.high - bar.low, max(abs(bar.high - previousClose), abs(bar.low - previousClose)))

    private fun atr(bars: List<EurUsdBar>, period: Int = 14): Double {
        val ranges = (bars.size - period until bars.size).map { i ->
            trueRange(bars[i], bars[i - 1].close)
        }
        return ranges.average()
    }

    private fun adx(bars: List<EurUsdBar>, period: Int = 14): Double {
        val start = max(1, bars.size - period * 2)
        val dxValues = mutableListOf<Double>()
        for (i in start until bars.size) {
            val current = bars[i]
            val previous = bars[i - 1]
            val upMove = current.high - previous.high
            val downMove = previous.low - current.low
            val plusDm = if (upMove > downMove && upMove > 0) upMove else 0.0
            val minusDm = if (downMove > upMove && downMove > 0) downMove else 0.0
            val tr = trueRange(current, previous.close)
            if (tr <= 0.0) continue
            val plusDi = 100.0 * plusDm / tr
            val minusDi = 100.0 * minusDm / tr
            val sum = plusDi + minusDi
            if (sum > 0.0) dxValues.add(100.0 * abs(plusDi - minusDi) / sum)
        }
        return if (dxValues.isEmpty()) 0.0 else dxValues.takeLast(period).average()
    }

    private fun analyzeEurUsd(): String {
        val quote = openJson("https://biquote.io/api/EURUSD")
        val quoteAge = quote.optDouble("quoteAgeSeconds", 999999.0)
        if (quote.optBoolean("stale", true) || quoteAge > 90.0 || quote.optString("marketState") != "open") {
            return "EUR/USD · M1\nSEÑAL: WAIT\nMercado cerrado o cotización antigua.\nNo se genera señal con datos desactualizados."
        }
        val mid = quote.optDouble("mid", Double.NaN)
        val bid = quote.optDouble("bid", Double.NaN)
        val ask = quote.optDouble("ask", Double.NaN)
        if (!mid.isFinite() || !bid.isFinite() || !ask.isFinite() || mid <= 0.0 || ask < bid) {
            return "EUR/USD · M1\nSEÑAL: WAIT\nLa cotización recibida no es válida."
        }

        val candleData = openJson("https://biquote.io/api/EURUSD/ohlc?interval=1m&limit=100")
        val barsJson = candleData.optJSONArray("bars") ?: throw Exception("La API no devolvió velas M1")
        val parsed = mutableListOf<EurUsdBar>()
        for (i in 0 until barsJson.length()) {
            val bar = barsJson.optJSONObject(i) ?: continue
            if (bar.optBoolean("isOpen", false)) continue
            val time = parseUtcMillis(bar.optString("openTime"))
            val open = bar.optDouble("open", Double.NaN)
            val high = bar.optDouble("high", Double.NaN)
            val low = bar.optDouble("low", Double.NaN)
            val close = bar.optDouble("close", Double.NaN)
            if (time > 0 && open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite() &&
                low > 0.0 && high >= max(open, close) && low <= min(open, close) && high >= low) {
                parsed.add(EurUsdBar(time, open, high, low, close))
            }
        }
        val bars = parsed.distinctBy { it.time }.sortedBy { it.time }
        if (bars.size < 40) return "EUR/USD · M1\nSEÑAL: WAIT\nSolo hay ${bars.size} velas M1 válidas; se necesitan al menos 40."

        val latestAgeSeconds = (System.currentTimeMillis() - (bars.last().time + 60000L)) / 1000.0
        if (latestAgeSeconds > 90.0 || latestAgeSeconds < -60.0) {
            return "EUR/USD · M1\nSEÑAL: WAIT\nLas velas están retrasadas o tienen una hora inválida."
        }

        val closes = bars.map { it.close }
        val ema9 = ema(closes, 9)
        val ema21 = ema(closes, 21)
        val ema9Previous = ema(closes.dropLast(3), 9)
        val rsiValue = rsi(closes)
        val atrValue = atr(bars)
        val adxValue = adx(bars)
        if (atrValue <= 0.0 || !atrValue.isFinite()) {
            return "EUR/USD · M1\nSEÑAL: WAIT\nNo se pudo calcular la volatilidad."
        }

        val last = bars.last()
        val previous = bars[bars.size - 2]
        val candleRange = max(0.0000001, last.high - last.low)
        val bodyRatio = abs(last.close - last.open) / candleRange
        val closePosition = (last.close - last.low) / candleRange
        val emaGapAtr = abs(ema9 - ema21) / atrValue

        val buyChecks = listOf(
            ema9 > ema21,
            last.close > ema9,
            ema9 > ema9Previous,
            rsiValue in 52.0..68.0,
            adxValue >= 18.0,
            last.close > previous.close && last.close > last.open,
            bodyRatio >= 0.35 && closePosition >= 0.65 && emaGapAtr >= 0.08
        )
        val sellChecks = listOf(
            ema9 < ema21,
            last.close < ema9,
            ema9 < ema9Previous,
            rsiValue in 32.0..48.0,
            adxValue >= 18.0,
            last.close < previous.close && last.close < last.open,
            bodyRatio >= 0.35 && closePosition <= 0.35 && emaGapAtr >= 0.08
        )
        val buyScore = buyChecks.count { it }
        val sellScore = sellChecks.count { it }
        val buyCore = buyChecks[0] && buyChecks[1] && buyChecks[4]
        val sellCore = sellChecks[0] && sellChecks[1] && sellChecks[4]

        val signal = when {
            buyCore && buyScore >= 6 -> "BUY"
            sellCore && sellScore >= 6 -> "SELL"
            else -> "WAIT"
        }
        val score = when (signal) {
            "BUY" -> buyScore
            "SELL" -> sellScore
            else -> max(buyScore, sellScore)
        }
        val reason = when (signal) {
            "BUY" -> "Tendencia alcista con confirmaciones técnicas."
            "SELL" -> "Tendencia bajista con confirmaciones técnicas."
            else -> when {
                !buyCore && !sellCore -> "Falta alineación de tendencia y fuerza."
                adxValue < 18.0 -> "Movimiento débil o lateral: ADX inferior a 18."
                rsiValue > 68.0 -> "Impulso alto: evita perseguir una posible sobrecompra."
                rsiValue < 32.0 -> "Impulso bajo: evita perseguir una posible sobreventa."
                else -> "Las confirmaciones no están suficientemente alineadas."
            }
        }
        val atrPips = atrValue * 10000.0
        val spreadPips = (ask - bid) * 10000.0
        return "EUR/USD · M1\nSEÑAL: $signal\nPrecio medio: " + String.format(Locale.US, "%.5f", mid) +
            "\nEMA 9: " + String.format(Locale.US, "%.5f", ema9) +
            "\nEMA 21: " + String.format(Locale.US, "%.5f", ema21) +
            "\nRSI 14: " + String.format(Locale.US, "%.1f", rsiValue) +
            "\nADX 14: " + String.format(Locale.US, "%.1f", adxValue) +
            "\nATR 14: " + String.format(Locale.US, "%.1f", atrPips) + " pips" +
            "\nConfirmaciones: $score/7" +
            "\nSpread externo: " + String.format(Locale.US, "%.1f", spreadPips) + " pips" +
            "\n$reason" +
            "\n\nDatos externos de referencia; no son una conexión directa a tu cuenta XM. Confirma precio y spread en MT5. Las señales no garantizan resultados."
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
                    catch (e: Exception) { "EUR/USD · M1\nSEÑAL: WAIT\nNo se pudo completar el análisis: " + (e.message ?: "error de conexión") }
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
            y = (resources.displayMetrics.heightPixels * 0.20f).toInt()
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
