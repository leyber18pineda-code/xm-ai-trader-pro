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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject
import org.json.JSONArray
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

    // RSI de Wilder: suaviza ganancias y pérdidas para evitar saltos por una sola vela.
    private fun rsi(values: List<Double>, period: Int = 14): Double {
        if (values.size <= period) return 50.0
        var averageGain = 0.0
        var averageLoss = 0.0
        for (i in 1..period) {
            val change = values[i] - values[i - 1]
            if (change > 0.0) averageGain += change else averageLoss -= change
        }
        averageGain /= period
        averageLoss /= period
        for (i in (period + 1) until values.size) {
            val change = values[i] - values[i - 1]
            val gain = max(0.0, change)
            val loss = max(0.0, -change)
            averageGain = ((averageGain * (period - 1)) + gain) / period
            averageLoss = ((averageLoss * (period - 1)) + loss) / period
        }
        if (averageLoss == 0.0) return if (averageGain == 0.0) 50.0 else 100.0
        if (averageGain == 0.0) return 0.0
        val relativeStrength = averageGain / averageLoss
        return 100.0 - (100.0 / (1.0 + relativeStrength))
    }

    private fun trueRange(bar: EurUsdBar, previousClose: Double): Double =
        max(bar.high - bar.low, max(abs(bar.high - previousClose), abs(bar.low - previousClose)))

    // ATR de Wilder usando suavizado recursivo, como en el indicador estándar.
    private fun atr(bars: List<EurUsdBar>, period: Int = 14): Double {
        if (bars.size <= period) return 0.0
        var smoothedTr = 0.0
        for (i in 1..period) {
            smoothedTr += trueRange(bars[i], bars[i - 1].close)
        }
        for (i in (period + 1) until bars.size) {
            val tr = trueRange(bars[i], bars[i - 1].close)
            smoothedTr = smoothedTr - (smoothedTr / period) + tr
        }
        return smoothedTr / period
    }

    // ADX de Wilder: suaviza TR, +DM y -DM antes de calcular DI, DX y ADX.
    // El cálculo anterior promediaba DX sin el suavizado de Wilder y podía saturarse en 100.
    private fun adx(bars: List<EurUsdBar>, period: Int = 14): Double {
        if (bars.size < (period * 2) + 1) return 0.0

        var smoothedTr = 0.0
        var smoothedPlusDm = 0.0
        var smoothedMinusDm = 0.0

        for (i in 1..period) {
            val current = bars[i]
            val previous = bars[i - 1]
            val upMove = current.high - previous.high
            val downMove = previous.low - current.low
            smoothedPlusDm += if (upMove > downMove && upMove > 0.0) upMove else 0.0
            smoothedMinusDm += if (downMove > upMove && downMove > 0.0) downMove else 0.0
            smoothedTr += trueRange(current, previous.close)
        }

        val dxValues = mutableListOf<Double>()
        for (i in period until bars.size) {
            if (i > period) {
                val current = bars[i]
                val previous = bars[i - 1]
                val upMove = current.high - previous.high
                val downMove = previous.low - current.low
                val plusDm = if (upMove > downMove && upMove > 0.0) upMove else 0.0
                val minusDm = if (downMove > upMove && downMove > 0.0) downMove else 0.0
                smoothedTr = smoothedTr - (smoothedTr / period) + trueRange(current, previous.close)
                smoothedPlusDm = smoothedPlusDm - (smoothedPlusDm / period) + plusDm
                smoothedMinusDm = smoothedMinusDm - (smoothedMinusDm / period) + minusDm
            }

            if (smoothedTr <= 0.0) continue
            val plusDi = 100.0 * smoothedPlusDm / smoothedTr
            val minusDi = 100.0 * smoothedMinusDm / smoothedTr
            val diSum = plusDi + minusDi
            val dx = if (diSum <= 0.0) 0.0 else 100.0 * abs(plusDi - minusDi) / diSum
            dxValues.add(dx)
        }

        if (dxValues.size < period) return 0.0
        var adxValue = dxValues.take(period).average()
        for (i in period until dxValues.size) {
            adxValue = ((adxValue * (period - 1)) + dxValues[i]) / period
        }
        return adxValue.coerceIn(0.0, 100.0)
    }

    private fun analyzeEurUsd(): String {
        val quote = openJson("https://biquote.io/api/EURUSD")
        val quoteAge = quote.optDouble("quoteAgeSeconds", 999999.0)
        if (quote.optBoolean("stale", true) || quoteAge > 10.0 || quote.optString("marketState") != "open") {
            return "EUR/USD · M1\nSEÑAL: WAIT\nMercado cerrado o cotización antigua.\nNo se genera señal con datos desactualizados."
        }
        val mid = quote.optDouble("mid", Double.NaN)
        val bid = quote.optDouble("bid", Double.NaN)
        val ask = quote.optDouble("ask", Double.NaN)
        if (!mid.isFinite() || !bid.isFinite() || !ask.isFinite() || mid <= 0.0 || ask < bid) {
            return "EUR/USD · M1\nSEÑAL: WAIT\nLa cotización recibida no es válida."
        }

        // Exigir una referencia Bid reciente introducida desde MT5 antes de habilitar señales.
        val referencePrefs = getSharedPreferences("xm_ai_trader_pro", MODE_PRIVATE)
        val mt5Bid = referencePrefs.getString("mt5_bid_reference", null)?.toDoubleOrNull()
        val mt5SavedAt = referencePrefs.getLong("mt5_bid_reference_time", 0L)
        val mt5ReferenceAge = System.currentTimeMillis() - mt5SavedAt
        if (mt5Bid == null || mt5Bid <= 0.0 || mt5ReferenceAge !in 0L..30000L) {
            return "EUR/USD · M1\\nSEÑAL: WAIT\\nPrimero escribe el precio BID que ves en MT5 y pulsa GUARDAR BID.\\nLa referencia debe tener menos de 30 segundos."
        }
        val mt5DifferencePips = abs(bid - mt5Bid) * 10000.0
        if (mt5DifferencePips > 1.5) {
            return "EUR/USD · M1\\nSEÑAL: WAIT\\nDiferencia con MT5: " +
                String.format(Locale.US, "%.1f", mt5DifferencePips) +
                " pips. Supera el límite de 1.5 pips; no se permite señal.\\nActualiza el BID de MT5 y vuelve a analizar."
        }

        val candleData = openJson("https://biquote.io/api/EURUSD/ohlc?interval=1m&limit=100")
        val barsJson = candleData.optJSONArray("bars") ?: throw Exception("La API no devolvió velas M1")
        val parsed = mutableListOf<EurUsdBar>()
        val nowMillis = System.currentTimeMillis()
        for (i in 0 until barsJson.length()) {
            val bar = barsJson.optJSONObject(i) ?: continue
            if (bar.optBoolean("isOpen", false)) continue
            val time = parseUtcMillis(bar.optString("openTime"))
            // Admitir solo velas cuyo minuto completo terminó hace al menos 2 segundos.
            if (time <= 0L || time + 62000L > nowMillis) continue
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

        val latestAgeSeconds = (nowMillis - (bars.last().time + 60000L)) / 1000.0
        if (latestAgeSeconds > 90.0 || latestAgeSeconds < 0.0) {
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
        val analysisPrefs = getSharedPreferences("xm_ai_trader_pro", MODE_PRIVATE)

        // Evaluación simulada a cinco minutos, usando Bid/Ask para incluir el spread.
        val pendingSignals = JSONArray(analysisPrefs.getString("eurusd_pending_signals", "[]") ?: "[]")
        var simulatedWins = analysisPrefs.getInt("eurusd_sim_wins", 0)
        var simulatedLosses = analysisPrefs.getInt("eurusd_sim_losses", 0)
        var simulatedExpired = analysisPrefs.getInt("eurusd_sim_expired", 0)
        for (index in pendingSignals.length() - 1 downTo 0) {
            val pending = pendingSignals.optJSONObject(index) ?: continue
            val signalAge = nowMillis - pending.optLong("createdAt", nowMillis)
            if (signalAge >= 300000L) {
                // Solo contabilizar el resultado si se revisa dentro de los 30 s
                // posteriores al horizonte de 5 minutos. Si llega tarde, expira.
                if (signalAge <= 330000L) {
                    val direction = pending.optString("direction")
                    val entryPrice = pending.optDouble("entryPrice", Double.NaN)
                    val simulatedPips = when (direction) {
                        "BUY" -> (bid - entryPrice) * 10000.0
                        "SELL" -> (entryPrice - ask) * 10000.0
                        else -> Double.NaN
                    }
                    if (simulatedPips.isFinite()) {
                        if (simulatedPips > 0.0) simulatedWins++ else simulatedLosses++
                    } else {
                        simulatedExpired++
                    }
                } else {
                    simulatedExpired++
                }
                pendingSignals.remove(index)
            }
        }
        analysisPrefs.edit()
            .putString("eurusd_pending_signals", pendingSignals.toString())
            .putInt("eurusd_sim_wins", simulatedWins)
            .putInt("eurusd_sim_losses", simulatedLosses)
            .putInt("eurusd_sim_expired", simulatedExpired)
            .apply()
        val simulatedTotal = simulatedWins + simulatedLosses
        val simulatedWinRate = if (simulatedTotal > 0) simulatedWins * 100.0 / simulatedTotal else 0.0
        val simulatedStats = "\nPrueba simulada (5 min, revisión con 30 s de margen): $simulatedWins aciertos / $simulatedLosses fallos (" +
            String.format(Locale.US, "%.1f", simulatedWinRate) + "%); expiradas: $simulatedExpired; pendientes: " + pendingSignals.length()

        val lastAnalyzedCandle = analysisPrefs.getLong("last_eurusd_m1_candle", 0L)
        if (last.time <= lastAnalyzedCandle) {
            return "EUR/USD · M1\nSEÑAL: WAIT\nEsta vela M1 cerrada ya fue analizada. Espera al cierre de la siguiente vela para una nueva señal."
        }
        val atrPips = atrValue * 10000.0
        val spreadPips = (ask - bid) * 10000.0
        // En M1 no se permite una señal si el spread consume una parte excesiva
        // del rango medio: evita recomendar entradas con coste mayor que el movimiento esperado.
        val maxAllowedSpreadPips = min(0.8, atrPips * 0.5)
        val spreadAcceptable = spreadPips <= maxAllowedSpreadPips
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
            !spreadAcceptable -> "WAIT"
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
                !spreadAcceptable -> "Spread demasiado alto para el ATR actual: se evita la entrada."
                !buyCore && !sellCore -> "Falta alineación de tendencia y fuerza."
                adxValue < 18.0 -> "Movimiento débil o lateral: ADX inferior a 18."
                rsiValue > 68.0 -> "Impulso alto: evita perseguir una posible sobrecompra."
                rsiValue < 32.0 -> "Impulso bajo: evita perseguir una posible sobreventa."
                else -> "Las confirmaciones no están suficientemente alineadas."
            }
        }
        val candleClose = last.close
        val midToClosePips = (mid - candleClose) * 10000.0
        // Guardar BUY/SELL como señal simulada; no se ejecutan operaciones reales.
        if (signal == "BUY" || signal == "SELL") {
            val newPending = JSONObject()
                .put("direction", signal)
                .put("entryPrice", if (signal == "BUY") ask else bid)
                .put("createdAt", nowMillis)
                .put("candleTime", last.time)
            pendingSignals.put(newPending)
        }
        // Recordar la vela evaluada para impedir repetir señales en la misma vela.
        analysisPrefs.edit()
            .putLong("last_eurusd_m1_candle", last.time)
            .putString("eurusd_pending_signals", pendingSignals.toString())
            .apply()
        return "EUR/USD · M1\nSEÑAL: $signal\nVela M1 cerrada: confirmada\nPrecio medio externo: " + String.format(Locale.US, "%.5f", mid) +
            "\nBid externo: " + String.format(Locale.US, "%.5f", bid) +
            "\nAsk externo: " + String.format(Locale.US, "%.5f", ask) +
            "\nÚltimo cierre M1: " + String.format(Locale.US, "%.5f", candleClose) +
            "\nDiferencia medio/cierre: " + String.format(Locale.US, "%.1f", midToClosePips) + " pips" +
            "\nEdad cotización: " + String.format(Locale.US, "%.1f", quoteAge) + " s" +
            "\nEMA 9: " + String.format(Locale.US, "%.5f", ema9) +
            "\nEMA 21: " + String.format(Locale.US, "%.5f", ema21) +
            "\nRSI 14: " + String.format(Locale.US, "%.1f", rsiValue) +
            "\nADX 14: " + String.format(Locale.US, "%.1f", adxValue) +
            "\nATR 14: " + String.format(Locale.US, "%.1f", atrPips) + " pips" +
            "\nConfirmaciones: $score/7" +
            "\nSpread externo: " + String.format(Locale.US, "%.1f", spreadPips) + " pips" +
            "\n$reason" +
            simulatedStats +
            "\n\nFuente externa BiQuote; no es una conexión directa a tu cuenta XM. Compara Bid externo con el precio de MT5. Las señales no garantizan resultados."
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
        val mt5BidInput = EditText(this).apply {
            hint = "Introduce aquí el BID de EUR/USD que muestra MT5"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
        }
        val saveMt5Bid = Button(this).apply {
            text = "GUARDAR BID MT5"
            setOnClickListener {
                val value = mt5BidInput.text.toString().trim().toDoubleOrNull()
                if (value == null || value <= 0.0) {
                    subtitle.text = "Precio no válido. Escribe el BID de MT5 con punto decimal."
                } else {
                    getSharedPreferences("xm_ai_trader_pro", MODE_PRIVATE).edit()
                        .putString("mt5_bid_reference", value.toString())
                        .putLong("mt5_bid_reference_time", System.currentTimeMillis())
                        .apply()
                    subtitle.text = "BID MT5 guardado. Pulsa ANALIZAR ahora."
                }
            }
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
        box.addView(title); box.addView(subtitle); box.addView(mt5BidInput); box.addView(saveMt5Bid); box.addView(analyze); box.addView(close)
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
