package com.karoodfa.ext

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

class HRVProcessor(
    private val windowMs: Long = 120_000L,
    private val computeIntervalMs: Long = 2_000L,
) {
    private data class RrEntry(val tMs: Long, val rrMs: Double, val isArtifact: Boolean)

    private val lock = Any()
    private val rawWindow = ArrayDeque<RrEntry>()
    private var lastComputeMs: Long = 0L
    private var lastHighArtLogMs: Long = 0L

    @Volatile var dfaAlpha1: Double = Double.NaN
    @Volatile var respirationRate: Double = Double.NaN
    @Volatile var artifactPct: Double = 0.0
    @Volatile var rmssd: Double = 0.0
    @Volatile var meanRR: Double = 0.0
    @Volatile var validBeatCount: Int = 0
    @Volatile var windowFillSec: Int = 0
    @Volatile var firstBeatMs: Long = 0L
    @Volatile var lastBeatMs: Long = 0L

    fun hasRecentBeats(maxAgeMs: Long = 15_000L): Boolean {
        val last = lastBeatMs
        return last > 0L && (System.currentTimeMillis() - last) <= maxAgeMs
    }

    fun dfaWarmupRemainingSec(): Int {
        val first = firstBeatMs
        if (first == 0L) return 60
        val elapsed = ((System.currentTimeMillis() - first) / 1000L).toInt()
        return (60 - elapsed).coerceIn(1, 60)
    }

    fun respWarmupRemainingSec(): Int {
        val first = firstBeatMs
        if (first == 0L) return 30
        val elapsed = ((System.currentTimeMillis() - first) / 1000L).toInt()
        return (30 - elapsed).coerceIn(1, 30)
    }

    fun addRR(rrMs: Int) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (lastBeatMs > 0L && (now - lastBeatMs) > 30_000L) {
                val gapSec = (now - lastBeatMs) / 1000L
                DiagLogger.w("HRV", "WINDOW_RESET: Beat-Pause ${gapSec}s (>30s) -> 120s-Puffer geleert, neuer 60s-Warmup")
                rawWindow.clear()
                firstBeatMs = 0L
                dfaAlpha1 = Double.NaN
                respirationRate = Double.NaN
            }
            if (firstBeatMs == 0L) {
                firstBeatMs = now
            }
            lastBeatMs = now

            val rr = rrMs.toDouble()
            val isPhysValid = rr in 300.0..2000.0
            var isArt = !isPhysValid

            if (isPhysValid) {
                val recentValid = rawWindow.asReversed().asSequence()
                    .filter { !it.isArtifact }
                    .take(11)
                    .map { it.rrMs }
                    .toList()
                if (recentValid.size >= 5) {
                    val sorted = recentValid.sorted()
                    val med = sorted[sorted.size / 2]
                    if (abs(rr - med) / med > 0.20) {
                        isArt = true
                    }
                }
            }

            rawWindow.addLast(RrEntry(now, rr, isArt))
            while (rawWindow.isNotEmpty() && (now - rawWindow.first().tMs) > windowMs) {
                rawWindow.removeFirst()
            }

            if (rawWindow.isNotEmpty()) {
                windowFillSec = ((now - rawWindow.first().tMs) / 1000L).toInt().coerceIn(0, 120)
            }

            val total = rawWindow.size
            val artifacts = rawWindow.count { it.isArtifact }
            artifactPct = if (total > 0) (artifacts * 100.0) / total else 0.0

            val validRrs = rawWindow.filter { !it.isArtifact }.map { it.rrMs }
            validBeatCount = validRrs.size

            val sessionElapsedSec = ((now - firstBeatMs) / 1000L).toInt()
            val readyFirstDfa = dfaAlpha1.isNaN() && sessionElapsedSec >= 60 && validRrs.size >= 48
            val readyFirstResp = respirationRate.isNaN() && sessionElapsedSec >= 30 && validRrs.size >= 24

            if (readyFirstDfa || readyFirstResp || (now - lastComputeMs >= computeIntervalMs)) {
                lastComputeMs = now
                recompute(validRrs, sessionElapsedSec, now)
            }
        }
    }

    private fun recompute(validRrs: List<Double>, sessionElapsedSec: Int, nowMs: Long) {
        val n = validRrs.size
        if (n < 10) return

        val mean = validRrs.sum() / n
        meanRR = mean

        var sumSqDiff = 0.0
        for (i in 1 until n) {
            val d = validRrs[i] - validRrs[i - 1]
            sumSqDiff += d * d
        }
        rmssd = sqrt(sumSqDiff / (n - 1))

        if (windowFillSec >= 30 && artifactPct >= 15.0 && (nowMs - lastHighArtLogMs) >= 60_000L) {
            lastHighArtLogMs = nowMs
            DiagLogger.w(
                "HRV",
                String.format(Locale.US, "HIGH_ARTIFACTS art=%.1f%% validBeats=%d win=%ds meanRR=%.0fms", artifactPct, n, windowFillSec, mean)
            )
        }

        if (sessionElapsedSec >= 60 && n >= 48) {
            val wasNan = dfaAlpha1.isNaN()
            val a1 = computeDfaAlpha1(validRrs, mean)
            if (!a1.isNaN()) {
                dfaAlpha1 = a1.coerceIn(0.10, 2.50)
                if (wasNan) {
                    DiagLogger.i("HRV", String.format(Locale.US, "DFA_READY first a1=%.2f beats=%d art=%.1f%%", dfaAlpha1, n, artifactPct))
                }
            }
        }

        if (sessionElapsedSec >= 30 && n >= 24) {
            val rf = computeRespirationRate(validRrs)
            if (!rf.isNaN()) {
                respirationRate = if (respirationRate.isNaN()) rf else (0.35 * rf + 0.65 * respirationRate)
            }
        }
    }

    private fun computeDfaAlpha1(rrs: List<Double>, mean: Double): Double {
        val nTotal = rrs.size
        val y = DoubleArray(nTotal)
        var acc = 0.0
        for (i in 0 until nTotal) {
            acc += (rrs[i] - mean)
            y[i] = acc
        }

        val logN = ArrayList<Double>(13)
        val logF = ArrayList<Double>(13)

        for (box in 4..16) {
            val numBoxes = nTotal / box
            if (numBoxes < 4) continue

            val tMean = (box - 1) / 2.0
            val stt = box.toDouble() * (box.toDouble() * box.toDouble() - 1.0) / 12.0
            var sqErrSum = 0.0
            var points = 0

            for (b in 0 until numBoxes) {
                val start = b * box
                sqErrSum += blockDetrendSqErr(y, start, box, tMean, stt)
                points += box
            }
            for (b in 0 until numBoxes) {
                val start = nTotal - (b + 1) * box
                sqErrSum += blockDetrendSqErr(y, start, box, tMean, stt)
                points += box
            }

            if (points > 0 && sqErrSum > 1e-12) {
                val f = sqrt(sqErrSum / points)
                logN.add(ln(box.toDouble()))
                logF.add(ln(f))
            }
        }

        if (logN.size < 4) return Double.NaN
        return linearSlope(logN, logF)
    }

    private fun blockDetrendSqErr(y: DoubleArray, start: Int, box: Int, tMean: Double, stt: Double): Double {
        var yMean = 0.0
        for (j in 0 until box) yMean += y[start + j]
        yMean /= box

        var sty = 0.0
        for (j in 0 until box) {
            sty += (j - tMean) * (y[start + j] - yMean)
        }
        val slope = sty / stt
        val intercept = yMean - slope * tMean

        var err = 0.0
        for (j in 0 until box) {
            val fit = intercept + slope * j
            val diff = y[start + j] - fit
            err += diff * diff
        }
        return err
    }

    private fun linearSlope(xs: List<Double>, ys: List<Double>): Double {
        val m = xs.size
        val xm = xs.sum() / m
        val ym = ys.sum() / m
        var num = 0.0
        var den = 0.0
        for (i in 0 until m) {
            val dx = xs[i] - xm
            num += dx * (ys[i] - ym)
            den += dx * dx
        }
        return if (den > 1e-12) num / den else Double.NaN
    }

    private fun computeRespirationRate(rrs: List<Double>): Double {
        val n = rrs.size
        val t = DoubleArray(n)
        var accSec = 0.0
        for (i in 0 until n) {
            accSec += rrs[i] / 1000.0
            t[i] = accSec
        }
        val tEnd = t[n - 1]
        val tStart = (tEnd - 60.0).coerceAtLeast(t[0])
        val span = tEnd - tStart
        if (span < 25.0) return Double.NaN

        val fs = 4.0
        val m = (span * fs).toInt().coerceAtMost(240)
        if (m < 64) return Double.NaN

        val x = DoubleArray(m)
        var idx = 0
        for (k in 0 until m) {
            val tk = tStart + k / fs
            while (idx < n - 2 && t[idx + 1] < tk) idx++
            val t0 = t[idx]
            val t1 = t[idx + 1]
            val frac = if (t1 > t0) ((tk - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
            x[k] = rrs[idx] + frac * (rrs[idx + 1] - rrs[idx])
        }

        val mean = x.sum() / m
        for (k in 0 until m) {
            val w = 0.5 * (1.0 - cos(2.0 * PI * k / (m - 1)))
            x[k] = (x[k] - mean) * w
        }

        var bestFreq = Double.NaN
        var bestPower = -1.0
        var f = 0.15
        while (f <= 0.90) {
            val omega = 2.0 * PI * f / fs
            var re = 0.0
            var im = 0.0
            for (k in 0 until m) {
                val ang = omega * k
                re += x[k] * cos(ang)
                im -= x[k] * sin(ang)
            }
            val pwr = re * re + im * im
            if (pwr > bestPower) {
                bestPower = pwr
                bestFreq = f
            }
            f += 0.01
        }
        return if (!bestFreq.isNaN()) bestFreq * 60.0 else Double.NaN
    }

    fun reset() {
        synchronized(lock) {
            DiagLogger.i("HRV", "Manual HRV buffer reset")
            rawWindow.clear()
            lastComputeMs = 0L
            firstBeatMs = 0L
            lastBeatMs = 0L
            dfaAlpha1 = Double.NaN
            respirationRate = Double.NaN
            artifactPct = 0.0
            rmssd = 0.0
            meanRR = 0.0
            validBeatCount = 0
            windowFillSec = 0
        }
    }
}
