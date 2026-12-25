package com.candlesense.ai

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class CropArea(val label: String, val left: Float, val top: Float, val width: Float, val height: Float) {
    PORTRAIT("Portrait", 0.01f, 0.19f, 0.84f, 0.53f),
    LANDSCAPE("Landscape", 0.06f, 0.12f, 0.80f, 0.72f),
    FULL("Full", 0.02f, 0.08f, 0.90f, 0.82f);

    fun next(): CropArea {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

enum class BinaryTimeframe(val label: String, val totalSec: Int, val entryWindowSec: Int) {
    S5("5s", 5, 3),
    S10("10s", 10, 5),
    S15("15s", 15, 7),
    S30("30s", 30, 15),
    M1("1m", 60, 30),
    M2("2m", 120, 60),
    M5("5m", 300, 150);

    fun next(): BinaryTimeframe {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

data class DetectedCandle(
    val open: Float,
    val close: Float,
    val high: Float,
    val low: Float,
    val isGreen: Boolean
)

data class ScanSnapshot(
    val chartVisible: Boolean,
    val totalBars: Int,
    val greenBars: Int,
    val redBars: Int,
    val isLightTheme: Boolean,
    val direction: String, // "CALL", "PUT", "WAIT"
    val strategyName: String,
    val reason: String,
    val confidence: Int
)

/**
 * Port of the verified Pocket Option & Quotex light/dark theme 1px column
 * candle scanner + 6-strategy confluence engine.
 */
object CandleStrategyEngine {

    fun scan(bitmap: Bitmap, crop: CropArea): ScanSnapshot {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * crop.left).toInt().coerceIn(0, w - 2)
        val y0 = (h * crop.top).toInt().coerceIn(0, h - 2)
        val rw = (w * crop.width).toInt().coerceIn(1, w - x0)
        val rh = (h * crop.height).toInt().coerceIn(1, h - y0)

        val pixels = IntArray(rw * rh)
        bitmap.getPixels(pixels, 0, rw, x0, y0, rw, rh)

        val lightTheme = detectLightTheme(pixels, rw, rh)
        val rawCols = IntArray(rw) // 0=none, 1=green, 2=red
        val bodyTop = IntArray(rw) { rh }
        val bodyBot = IntArray(rw) { 0 }

        for (x in 0 until rw) {
            var curColor = 0
            var curStart = 0
            var bestColor = 0
            var bestLen = 0
            var bestStart = 0
            var bestEnd = 0

            for (y in 0 until rh) {
                val c = pixels[y * rw + x]
                val cls = classifyPixel(c, lightTheme)
                if (cls != 0 && cls == curColor) {
                    val len = y - curStart + 1
                    if (len > bestLen) {
                        bestLen = len
                        bestColor = cls
                        bestStart = curStart
                        bestEnd = y
                    }
                } else {
                    curColor = cls
                    curStart = y
                }
            }

            // Require >= 6 vertical body pixels to reject thin moving-average lines
            if (bestLen >= 6) {
                rawCols[x] = bestColor
                bodyTop[x] = bestStart
                bodyBot[x] = bestEnd
            }
        }

        // Group contiguous columns into candle bodies (reject wide BUY/SELL buttons)
        val candles = mutableListOf<DetectedCandle>()
        var greenCount = 0
        var redCount = 0
        val maxBodyWidth = max(14, (rw * 0.08f).toInt())

        var x = 0
        while (x < rw) {
            val colType = rawCols[x]
            if (colType == 0) {
                x++
                continue
            }
            val startX = x
            var minTop = bodyTop[x]
            var maxBot = bodyBot[x]
            while (x < rw && rawCols[x] == colType) {
                minTop = min(minTop, bodyTop[x])
                maxBot = max(maxBot, bodyBot[x])
                x++
            }
            val bodyW = x - startX
            val bodyH = maxBot - minTop + 1
            if (bodyW in 2..maxBodyWidth && bodyH >= 6 && bodyW <= rh * 1.15f) {
                val midX = startX + bodyW / 2
                var wickTop = minTop
                var wickBot = maxBot

                // Extend connected wick upward/downward from body center
                var uy = minTop - 1
                while (uy >= 0 && classifyPixel(pixels[uy * rw + midX], lightTheme) == colType) {
                    wickTop = uy
                    uy--
                }
                var dy = maxBot + 1
                while (dy < rh && classifyPixel(pixels[dy * rw + midX], lightTheme) == colType) {
                    wickBot = dy
                    dy++
                }

                // Invert Y so higher value = higher price
                val high = (rh - wickTop).toFloat()
                val low = (rh - wickBot).toFloat()
                val isGreen = colType == 1
                val open = if (isGreen) (rh - maxBot).toFloat() else (rh - minTop).toFloat()
                val close = if (isGreen) (rh - minTop).toFloat() else (rh - maxBot).toFloat()

                candles.add(DetectedCandle(open, close, high, low, isGreen))
                if (isGreen) greenCount++ else redCount++
            }
        }

        val visible = candles.size >= 4
        if (!visible) {
            return ScanSnapshot(
                chartVisible = false,
                totalBars = candles.size,
                greenBars = greenCount,
                redBars = redCount,
                isLightTheme = lightTheme,
                direction = "WAIT",
                strategyName = "Scanning",
                reason = "ચાર્ટ દેખાતો નથી — Pocket Option ખોલો અથવા Area બદલો",
                confidence = 0
            )
        }

        // Evaluate closed candles (skip actively forming rightmost bar)
        val closed = if (candles.size >= 5) candles.dropLast(1) else candles
        return evaluateStrategies(closed, candles.size, greenCount, redCount, lightTheme)
    }

    private fun detectLightTheme(pixels: IntArray, w: Int, h: Int): Boolean {
        var sumLum = 0L
        var samples = 0
        val step = max(4, (w * h) / 600)
        var i = 0
        while (i < pixels.size) {
            val c = pixels[i]
            val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            sumLum += lum
            samples++
            i += step
        }
        return samples > 0 && (sumLum / samples) > 165
    }

    private fun classifyPixel(c: Int, lightTheme: Boolean): Int {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        return if (lightTheme) {
            when {
                // Pocket Option coral-red candles
                r > 185 && g < 140 && b < 130 && (r - g) > 55 -> 2
                // Pocket Option emerald/lime candles (excluding pale background)
                g > 140 && g > r + 24 && g > b + 30 && r < 185 -> 1
                else -> 0
            }
        } else {
            when {
                g > 110 && g > r + 28 && g > b + 20 -> 1
                r > 125 && r > g + 35 && r > b + 28 -> 2
                else -> 0
            }
        }
    }

    private fun evaluateStrategies(
        closed: List<DetectedCandle>,
        totalBars: Int,
        greenCount: Int,
        redCount: Int,
        lightTheme: Boolean
    ): ScanSnapshot {
        val c1 = closed.last()
        val c2 = closed[closed.size - 2]

        var callScore = 0
        var putScore = 0
        val callReasons = mutableListOf<String>()
        val putReasons = mutableListOf<String>()

        fun range(c: DetectedCandle) = max(1f, c.high - c.low)
        fun body(c: DetectedCandle) = abs(c.close - c.open)
        fun lowerWick(c: DetectedCandle) = min(c.open, c.close) - c.low
        fun upperWick(c: DetectedCandle) = c.high - max(c.open, c.close)

        // 1. 2-Candle Wick Reversal
        if (!c2.isGreen && !c1.isGreen && lowerWick(c2) / range(c2) >= 0.16f && lowerWick(c1) / range(c1) >= 0.16f && c2.low > c1.low) {
            callScore += 32
            callReasons.add("2-Candle Wick Reversal")
        }
        if (c2.isGreen && c1.isGreen && upperWick(c2) / range(c2) >= 0.16f && upperWick(c1) / range(c1) >= 0.16f && c2.high < c1.high) {
            putScore += 32
            putReasons.add("2-Candle Wick Reversal")
        }

        // 2. Pin Bar Rejection
        val b1 = max(1f, body(c1))
        if (lowerWick(c1) >= b1 * 2.0f && upperWick(c1) <= b1 * 0.9f) {
            callScore += 28
            callReasons.add("Hammer Pin Bar")
        }
        if (upperWick(c1) >= b1 * 2.0f && lowerWick(c1) <= b1 * 0.9f) {
            putScore += 28
            putReasons.add("Shooting Star")
        }

        // 3. Engulfing
        if (!c2.isGreen && c1.isGreen && c1.close >= c2.open && c1.open <= c2.close && body(c1) > body(c2) * 1.05f) {
            callScore += 26
            callReasons.add("Bullish Engulfing")
        }
        if (c2.isGreen && !c1.isGreen && c1.close <= c2.open && c1.open >= c2.close && body(c1) > body(c2) * 1.05f) {
            putScore += 26
            putReasons.add("Bearish Engulfing")
        }

        // 4. 3-Bar Momentum
        if (closed.size >= 3) {
            val c3 = closed[closed.size - 3]
            if (c3.isGreen && c2.isGreen && c1.isGreen && c1.close > c2.close && c2.close > c3.close) {
                callScore += 20
                callReasons.add("3-Bar Momentum")
            }
            if (!c3.isGreen && !c2.isGreen && !c1.isGreen && c1.close < c2.close && c2.close < c3.close) {
                putScore += 20
                putReasons.add("3-Bar Momentum")
            }
        }

        // Conflict or low confidence -> WAIT
        val dir: String
        val name: String
        val reason: String
        val conf: Int
        when {
            callScore >= 26 && callScore > putScore + 10 -> {
                dir = "CALL"
                name = callReasons.first()
                reason = callReasons.joinToString(" + ")
                conf = min(92, 48 + callScore)
            }
            putScore >= 26 && putScore > callScore + 10 -> {
                dir = "PUT"
                name = putReasons.first()
                reason = putReasons.joinToString(" + ")
                conf = min(92, 48 + putScore)
            }
            else -> {
                dir = "WAIT"
                name = "Multi-Strategy"
                reason = "ચાર્ટ ઓન · સ્પષ્ટ પેટર્નની રાહ જુઓ"
                conf = 0
            }
        }

        return ScanSnapshot(
            chartVisible = true,
            totalBars = totalBars,
            greenBars = greenCount,
            redBars = redCount,
            isLightTheme = lightTheme,
            direction = dir,
            strategyName = name,
            reason = reason,
            confidence = conf
        )
    }
}
