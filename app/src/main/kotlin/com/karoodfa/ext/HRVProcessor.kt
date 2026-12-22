package com.karoodfa.ext

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

class HRVProcessor(
    private val windowMs: Long = 120_000L,
    private val computeIntervalMs: Long = 2_000L,
) {
    private data class RrEntry(val tMs: Long, val rrMs: Double, var isArtifact: Boolean)
    private data class DetrendResult(val stationary: DoubleArray, val isTransient: Boolean)
    private data class RespResult(val rateBrpm: Double, val snr: Double, val minSnr: Double)

    private val lock = Any()
    private val rawWindow = ArrayDeque<RrEntry>()
    private var lastComputeMs: Long = 0L
    private var lastHighArtLogMs: Long = 0L
    private var respFailStreak: Int = 0

    @Volatile var dfaAlpha1: Double = Double.NaN
    @Volatile var respirationRate: Double = Double.NaN
    @Volatile var dfaLowQuality: Boolean = false
    @Volatile var respirationLowQuality: Boolean = false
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
        return (60 - elapsed).coerceIn(0, 60)
    }

    fun respWarmupRemainingSec(): Int {
        val first = firstBeatMs
        if (first == 0L) return 30
        val elapsed = ((System.currentTimeMillis() - first) / 1000L).toInt()
        return (30 - elapsed).coerceIn(0, 30)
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
                dfaLowQuality = false
                respirationLowQuality = false
                respFailStreak = 0
            }
            if (firstBeatMs == 0L) {
                firstBeatMs = now
            }
            lastBeatMs = now

            val rr = rrMs.toDouble()
            val isPhysValid = rr in 260.0..2000.0
            var isArt = !isPhysValid

            if (isPhysValid) {
                val recentValid = rawWindow.asReversed().asSequence()
                    .filter { !it.isArtifact && (now - it.tMs) <= 10_000L }
                    .take(11)
                    .map { it.rrMs }
                    .toList()
                if (recentValid.size >= 5) {
                    val sorted = recentValid.sorted()
                    val med = sorted[sorted.size / 2]
                    val relTol = ((med - 450.0) / 300.0).coerceIn(0.0, 1.0) * 0.05 + 0.15
                    if (abs(rr - med) / med > relTol) {
                        isArt = true
                        if (rawWindow.size >= 4) {
                            val tail4 = rawWindow.takeLast(4)
                            if (tail4.all { (now - it.tMs) <= 6_000L && it.rrMs in 260.0..2000.0 }) {
                                val cand = ArrayList<Double>(5)
                                for (e in tail4) cand.add(e.rrMs)
                                cand.add(rr)
                                cand.sort()
                                val cMed = cand[2]
                                if (cMed > 0.0 && cand.all { abs(it - cMed) / cMed <= 0.12 }) {
                                    for (e in tail4) e.isArtifact = false
                                    isArt = false
                                }
                            }
                        }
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
                recompute(rawWindow.toList(), validRrs, sessionElapsedSec, now)
            }
        }
    }

    private fun recompute(entries: List<RrEntry>, validRrs: List<Double>, sessionElapsedSec: Int, nowMs: Long) {
        val n = validRrs.size
        if (n < 10) return

        val mean = validRrs.sum() / n
        meanRR = mean

        var sumSqDiff = 0.0
        var diffCnt = 0
        for (i in 1 until entries.size) {
            if (!entries[i].isArtifact && !entries[i - 1].isArtifact) {
                val d = entries[i].rrMs - entries[i - 1].rrMs
                sumSqDiff += d * d
                diffCnt++
            }
        }
        rmssd = if (diffCnt > 0) sqrt(sumSqDiff / diffCnt) else 0.0

        if (windowFillSec >= 30 && artifactPct >= 15.0 && (nowMs - lastHighArtLogMs) >= 60_000L) {
            lastHighArtLogMs = nowMs
            DiagLogger.w(
                "HRV",
                String.format(Locale.US, "HIGH_ARTIFACTS art=%.1f%% validBeats=%d win=%ds meanRR=%.0fms", artifactPct, n, windowFillSec, mean)
            )
        }

        if (sessionElapsedSec >= 60 && n >= 48) {
            if (artifactPct > 25.0) {
                dfaAlpha1 = Double.NaN
                dfaLowQuality = true
            } else {
                val wasNan = dfaAlpha1.isNaN()
                val det = detrendSmoothnessPriors(validRrs, mean, lambda = 500.0)
                val a1 = computeDfaAlpha1(det.stationary)
                if (!a1.isNaN()) {
                    dfaAlpha1 = a1.coerceIn(0.10, 2.50)
                    dfaLowQuality = det.isTransient || artifactPct > 5.0
                    if (wasNan) {
                        DiagLogger.i("HRV", String.format(Locale.US, "DFA_READY first a1=%.2f beats=%d art=%.1f%%", dfaAlpha1, n, artifactPct))
                    }
                }
            }
        }

        if (sessionElapsedSec >= 30 && n >= 24) {
            val resp = computeRespirationRate(entries, mean)
            if (!resp.rateBrpm.isNaN()) {
                val prevWasLow = respirationLowQuality
                respFailStreak = 0
                respirationRate = if (respirationRate.isNaN()) {
                    resp.rateBrpm
                } else {
                    val maxStep = if (prevWasLow) 10.0 else 6.0
                    val clamped = resp.rateBrpm.coerceIn(respirationRate - maxStep, respirationRate + maxStep)
                    0.35 * clamped + 0.65 * respirationRate
                }
                respirationLowQuality = (resp.snr < resp.minSnr * 1.35) || (artifactPct > 5.0)
            } else {
                respFailStreak++
                respirationLowQuality = true
                if (respFailStreak >= 6) {
                    respirationRate = Double.NaN
                }
            }
        }
    }

    private fun detrendSmoothnessPriors(rrs: List<Double>, mean: Double, lambda: Double = 500.0): DetrendResult {
        val n = rrs.size
        val b = DoubleArray(n) { i -> rrs[i] - mean }
        if (n < 10) return DetrendResult(b, false)

        val mu = lambda * lambda
        val d = DoubleArray(n)
        val l1 = DoubleArray(n)
        val l2 = DoubleArray(n)

        for (i in 0 until n) {
            val a0 = when (i) {
                0, n - 1 -> 1.0 + mu
                1, n - 2 -> 1.0 + 5.0 * mu
                else -> 1.0 + 6.0 * mu
            }
            val a1 = when (i) {
                0 -> 0.0
                1, n - 1 -> -2.0 * mu
                else -> -4.0 * mu
            }
            val a2 = if (i >= 2) mu else 0.0

            val v2 = if (i >= 2) a2 / d[i - 2] else 0.0
            val v1 = if (i >= 1) (a1 - a2 * l1[i - 1]) / d[i - 1] else 0.0
            val p1 = if (i >= 1) v1 * v1 * d[i - 1] else 0.0
            val p2 = if (i >= 2) v2 * v2 * d[i - 2] else 0.0
            val di = a0 - p1 - p2
            if (di <= 1e-12) return DetrendResult(b, false)

            l1[i] = v1
            l2[i] = v2
            d[i] = di
        }

        val u = DoubleArray(n)
        for (i in 0 until n) {
            var s = b[i]
            if (i >= 1) s -= l1[i] * u[i - 1]
            if (i >= 2) s -= l2[i] * u[i - 2]
            u[i] = s
        }

        val trend = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var s = u[i] / d[i]
            if (i + 1 < n) s -= l1[i + 1] * trend[i + 1]
            if (i + 2 < n) s -= l2[i + 2] * trend[i + 2]
            trend[i] = s
        }

        var sumStat = 0.0
        for (i in 0 until n) sumStat += (b[i] - trend[i])
        val statMean = sumStat / n
        val stat = DoubleArray(n) { i -> (b[i] - trend[i]) - statMean }

        var locMin = Double.POSITIVE_INFINITY
        var locMax = Double.NEGATIVE_INFINITY
        if (n >= 15) {
            var wSum = 0.0
            for (i in 0 until 15) wSum += rrs[i]
            locMin = wSum / 15.0
            locMax = locMin
            for (i in 15 until n) {
                wSum += rrs[i] - rrs[i - 15]
                val m15 = wSum / 15.0
                if (m15 < locMin) locMin = m15
                if (m15 > locMax) locMax = m15
            }
        }
        val isTransient = mean > 0.0 && n >= 30 && ((locMax - locMin) / mean > 0.18)
        return DetrendResult(stat, isTransient)
    }

    private fun computeDfaAlpha1(stat: DoubleArray): Double {
        val nTotal = stat.size
        val y = DoubleArray(nTotal)
        var acc = 0.0
        for (i in 0 until nTotal) {
            acc += stat[i]
            y[i] = acc
        }

        val logN = ArrayList<Double>(13)
        val logF = ArrayList<Double>(13)

        for (box in 4..16) {
            val numBoxes = nTotal / box
            if (numBoxes < 3) continue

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

    private fun movingAverageCentered(src: DoubleArray, halfWidth: Int): DoubleArray {
        val m = src.size
        val out = DoubleArray(m)
        for (k in 0 until m) {
            val lo = (k - halfWidth).coerceAtLeast(0)
            val hi = (k + halfWidth).coerceAtMost(m - 1)
            var s = 0.0
            for (j in lo..hi) s += src[j]
            out[k] = s / (hi - lo + 1)
        }
        return out
    }

    private fun computeRespirationRate(entries: List<RrEntry>, fallbackMeanRr: Double): RespResult {
        val totalEntries = entries.size
        if (totalEntries < 20) return RespResult(Double.NaN, 0.0, 4.0)

        val fallbackSec = (fallbackMeanRr.takeIf { it in 260.0..2000.0 } ?: 600.0) / 1000.0
        val tAll = DoubleArray(totalEntries)
        var accSec = 0.0
        for (i in 0 until totalEntries) {
            val rr = entries[i].rrMs
            val dt = if (rr in 260.0..2500.0) rr / 1000.0 else fallbackSec
            accSec += dt
            tAll[i] = accSec
        }

        val tEnd = tAll[totalEntries - 1]
        val tCut = (tEnd - 40.0).coerceAtLeast(0.0)

        var winTotal = 0
        var winArt = 0
        val tValid = ArrayList<Double>(totalEntries)
        val rrValid = ArrayList<Double>(totalEntries)
        for (i in 0 until totalEntries) {
            if (tAll[i] >= tCut) {
                winTotal++
                if (entries[i].isArtifact) {
                    winArt++
                } else {
                    tValid.add(tAll[i])
                    rrValid.add(entries[i].rrMs)
                }
            }
        }

        val nv = tValid.size
        if (nv < 18 || winTotal <= 0) return RespResult(Double.NaN, 0.0, 4.0)
        val winArtPct = (winArt * 100.0) / winTotal
        if (winArtPct > 12.0) return RespResult(Double.NaN, 0.0, 4.0)

        var maxGapSec = 0.0
        for (i in 1 until nv) {
            val g = tValid[i] - tValid[i - 1]
            if (g > maxGapSec) maxGapSec = g
        }
        if (maxGapSec > 6.0) return RespResult(Double.NaN, 0.0, 4.0)

        val tStart = tValid[0]
        val tStop = tValid[nv - 1]
        val span = tStop - tStart
        if (span < 20.0) return RespResult(Double.NaN, 0.0, 4.0)

        val fs = 4.0
        val m = (span * fs).toInt().coerceAtMost(160)
        if (m < 80) return RespResult(Double.NaN, 0.0, 4.0)

        val x = DoubleArray(m)
        var idx = 0
        for (k in 0 until m) {
            val tk = tStart + k / fs
            while (idx < nv - 2 && tValid[idx + 1] < tk) idx++
            val t0 = tValid[idx]
            val t1 = tValid[idx + 1]
            val frac = if (t1 > t0) ((tk - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
            x[k] = rrValid[idx] + frac * (rrValid[idx + 1] - rrValid[idx])
        }

        val kMean = (m - 1) / 2.0
        val xMean = x.sum() / m
        var sxy = 0.0
        var sxx = 0.0
        for (k in 0 until m) {
            val dk = k - kMean
            sxy += dk * (x[k] - xMean)
            sxx += dk * dk
        }
        val slope = if (sxx > 1e-12) sxy / sxx else 0.0
        val xLin = DoubleArray(m) { k -> (x[k] - xMean) - slope * (k - kMean) }

        val lp1 = movingAverageCentered(xLin, halfWidth = 14)
        val lp2 = movingAverageCentered(lp1, halfWidth = 14)
        var hpSum = 0.0
        for (k in 0 until m) hpSum += (xLin[k] - lp2[k])
        val hpMean = hpSum / m

        var sumSqHp = 0.0
        val xHp = DoubleArray(m)
        for (k in 0 until m) {
            val v = (xLin[k] - lp2[k]) - hpMean
            xHp[k] = v
            sumSqHp += v * v
        }
        val rmsMs = sqrt(sumSqHp / m)
        if (rmsMs < 0.40) return RespResult(Double.NaN, 0.0, 5.0)

        for (k in 0 until m) {
            val w = 0.5 * (1.0 - cos(2.0 * PI * k / (m - 1)))
            xHp[k] *= w
        }

        val localMeanRrMs = rrValid.sum() / nv
        val hrBpm = if (localMeanRrMs > 0.0) 60_000.0 / localMeanRrMs else 90.0
        val hrHz = hrBpm / 60.0
        val fMin = when {
            hrBpm < 95.0 -> 0.09
            hrBpm >= 125.0 -> 0.16
            else -> 0.09 + ((hrBpm - 95.0) / 30.0) * 0.07
        }
        val fMax = (0.44 * hrHz).coerceAtMost(1.00)
        if (fMax < fMin + 0.12) return RespResult(Double.NaN, 0.0, 4.0)

        val stepHz = 0.01
        val numBins = ((fMax - fMin) / stepHz).toInt() + 1
        if (numBins < 12) return RespResult(Double.NaN, 0.0, 4.0)

        val minSnr = when {
            rmsMs >= 5.0 -> 2.3
            rmsMs <= 1.2 -> 5.0
            else -> 5.0 - ((rmsMs - 1.2) / 3.8) * 2.7
        }

        val powers = DoubleArray(numBins)
        for (b in 0 until numBins) {
            val f = fMin + b * stepHz
            val omega = 2.0 * PI * f / fs
            val coeff = 2.0 * cos(omega)
            var s1 = 0.0
            var s2 = 0.0
            for (k in 0 until m) {
                val s0 = xHp[k] + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            powers[b] = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
        }

        var bestIdx = -1
        var bestPower = -1.0
        for (b in 1 until (numBins - 1)) {
            val p = powers[b]
            if (p >= powers[b - 1] && p >= powers[b + 1] && p > bestPower) {
                bestPower = p
                bestIdx = b
            }
        }
        if (bestIdx < 0) return RespResult(Double.NaN, 0.0, minSnr)

        val peak3Mean = (powers[bestIdx - 1] + powers[bestIdx] + powers[bestIdx + 1]) / 3.0

        val outside = ArrayList<Double>(numBins)
        for (b in 2 until numBins) {
            if (abs(b - bestIdx) > 3) outside.add(powers[b])
        }
        if (outside.size < 5) return RespResult(Double.NaN, 0.0, minSnr)
        outside.sort()
        val mid = outside.size / 2
        val outsideMed = if (outside.size % 2 == 1) outside[mid] else 0.5 * (outside[mid - 1] + outside[mid])
        val noiseFloor = outsideMed.coerceAtLeast(peak3Mean * 1e-4).coerceAtLeast(1e-12)
        val snr = peak3Mean / noiseFloor
        if (snr < minSnr) return RespResult(Double.NaN, snr, minSnr)

        var refinedFreq = fMin + bestIdx * stepHz
        val pPrev = powers[bestIdx - 1]
        val pCurr = powers[bestIdx]
        val pNext = powers[bestIdx + 1]
        val denom = pPrev - 2.0 * pCurr + pNext
        if (abs(denom) > 1e-12) {
            val delta = (0.5 * (pPrev - pNext) / denom).coerceIn(-0.5, 0.5)
            refinedFreq += delta * stepHz
        }

        return RespResult(refinedFreq * 60.0, snr, minSnr)
    }

    fun reset() {
        synchronized(lock) {
            DiagLogger.i("HRV", "Manual HRV buffer reset")
            rawWindow.clear()
            lastComputeMs = 0L
            lastHighArtLogMs = 0L
            respFailStreak = 0
            firstBeatMs = 0L
            lastBeatMs = 0L
            dfaAlpha1 = Double.NaN
            respirationRate = Double.NaN
            dfaLowQuality = false
            respirationLowQuality = false
            artifactPct = 0.0
            rmssd = 0.0
            meanRR = 0.0
            validBeatCount = 0
            windowFillSec = 0
        }
    }
}
