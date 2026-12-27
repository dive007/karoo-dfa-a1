package com.karoodfa.ext

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

class HRVProcessor(
    private val windowMs: Long = 120_000L,
    private val computeIntervalMs: Long = 5_000L,
) {
    private data class RawBeat(val tMs: Long, val rrMs: Double)
    private data class CleanWindow(
        val rawArtifactFlags: BooleanArray,
        val artifactCount: Int,
        val correctedRrs: DoubleArray,
        val rmssdClean: Double,
        val meanRrClean: Double,
        val shortTransient20s: Boolean,
    )
    private data class DfaEval(val alpha1: Double, val rSquared: Double)
    private data class RespEval(
        val rateBrpm: Double,
        val snr: Double,
        val peakFreqHz: Double,
        val hrSurgeBpm: Double = 0.0,
    )
    private data class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private val lock = Any()
    private val rawWindow = ArrayDeque<RawBeat>()
    private val pendingFitRrs = ArrayDeque<Int>()
    private val dfaMedBuf = DoubleArray(3) { Double.NaN }
    private var dfaMedCount: Int = 0
    private var dfaMedIdx: Int = 0
    private var dfaEma: Double = Double.NaN

    private var lastComputeMs: Long = 0L
    private var lastHighArtLogMs: Long = 0L
    private var respFailStreak: Int = 0
    private var prevRespFreqHz: Double = Double.NaN
    private var prevRespLockMs: Long = 0L
    private var respSlewDir: Int = 0
    private var respSlewStreak: Int = 0
    private var lastArt60 = 0.0

    @Volatile var dfaAlpha1: Double = Double.NaN
    @Volatile var dfaRSquared: Double = Double.NaN
    @Volatile var respirationRate: Double = Double.NaN
    @Volatile var dfaLowQuality: Boolean = false
    @Volatile var dfaTransient: Boolean = false
    @Volatile var respirationLowQuality: Boolean = false
    @Volatile var artifactPct: Double = 0.0
    @Volatile var rmssd: Double = 0.0
    @Volatile var meanRR: Double = 0.0
    @Volatile var validBeatCount: Int = 0
    @Volatile var windowFillSec: Int = 0
    @Volatile var firstBeatMs: Long = 0L
    @Volatile var lastBeatMs: Long = 0L

    companion object {
        // 30-element logarithmically spaced scale sequence (FatMaxxer / Watchletic 3.2.0 standard)
        private val DFA_LOG_SCALES = intArrayOf(
            3, 4, 4, 4, 4, 5, 5, 5, 5, 6,
            6, 6, 7, 7, 7, 8, 8, 9, 9, 9,
            10, 10, 11, 12, 12, 13, 13, 14, 15, 15
        )
        private const val MAX_PENDING_FIT_RRS = 32
        private const val RESP_SNR_BASE = 2.20
        private const val RESP_SNR_NEAR = 1.70
        private const val RESP_ANCHOR_MEM_MS = 180_000L
        private const val DFA_ADAPT_THRESH = 1.05
    }

    fun hasRecentBeats(maxAgeMs: Long = 15_000L): Boolean {
        val last = lastBeatMs
        return last > 0L && (System.currentTimeMillis() - last) <= maxAgeMs
    }

    fun dfaWarmupRemainingSec(): Int {
        val first = firstBeatMs
        if (first == 0L) return 114
        val fill = windowFillSec
        return (114 - fill).coerceIn(0, 114)
    }

    fun respWarmupRemainingSec(): Int {
        val first = firstBeatMs
        if (first == 0L) return 45
        val fill = windowFillSec
        return (45 - fill).coerceIn(0, 45)
    }

    fun drainPendingFitRrs(maxCount: Int = 4): IntArray {
        if (maxCount <= 0) return IntArray(0)
        synchronized(lock) {
            val k = min(maxCount, pendingFitRrs.size)
            if (k == 0) return IntArray(0)
            val out = IntArray(k)
            for (i in 0 until k) {
                out[i] = pendingFitRrs.removeFirst()
            }
            return out
        }
    }

    fun clearPendingFitRrs() {
        synchronized(lock) {
            pendingFitRrs.clear()
        }
    }

    fun addRR(rrMs: Int) {
        addRR(rrMs.toDouble(), System.currentTimeMillis())
    }

    fun addRR(rrMs: Double, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (lastBeatMs > 0L && (nowMs - lastBeatMs) > 30_000L) {
                val gapSec = (nowMs - lastBeatMs) / 1000L
                DiagLogger.w("HRV", "WINDOW_RESET: Beat-Pause ${gapSec}s (>30s) -> 120s-Puffer geleert")
                clearStateLocked(keepPendingFit = false)
            }
            if (firstBeatMs == 0L) {
                firstBeatMs = nowMs
            }
            lastBeatMs = nowMs

            val roundedMs = rrMs.roundToInt().coerceIn(1, 65_534)
            if (pendingFitRrs.size >= MAX_PENDING_FIT_RRS) {
                pendingFitRrs.removeFirst()
            }
            pendingFitRrs.addLast(roundedMs)

            rawWindow.addLast(RawBeat(nowMs, rrMs))
            while (rawWindow.isNotEmpty() && (nowMs - rawWindow.first().tMs) > windowMs) {
                rawWindow.removeFirst()
            }

            if (rawWindow.size >= 2) {
                val spanFromTimestamps = ((nowMs - rawWindow.first().tMs) / 1000L).toInt()
                var sumRrSec = 0.0
                for (b in rawWindow) {
                    if (b.rrMs in 240.0..2500.0) sumRrSec += b.rrMs / 1000.0
                }
                val effSec = max(spanFromTimestamps, sumRrSec.toInt())
                windowFillSec = effSec.coerceIn(0, 120)
            } else {
                windowFillSec = 0
            }

            val total = rawWindow.size
            val readyFirstDfa = dfaAlpha1.isNaN() && windowFillSec >= 114 && total >= 100
            val readyFirstResp = respirationRate.isNaN() && windowFillSec >= 45 && total >= 45

            if (readyFirstDfa || readyFirstResp || (nowMs - lastComputeMs >= computeIntervalMs)) {
                lastComputeMs = nowMs
                recomputeLocked(nowMs)
            }
        }
    }

    private fun recomputeLocked(nowMs: Long) {
        val nRaw = rawWindow.size
        if (nRaw < 16) return

        val beats = rawWindow.toList()
        val cleaned = cleanAndCorrectWindow(beats, nowMs)
        val nValid = nRaw - cleaned.artifactCount
        validBeatCount = nValid
        artifactPct = if (nRaw > 0) (cleaned.artifactCount * 100.0) / nRaw else 0.0
        meanRR = cleaned.meanRrClean
        rmssd = cleaned.rmssdClean
        dfaTransient = cleaned.shortTransient20s

        if (windowFillSec >= 30 && artifactPct >= 15.0 && (nowMs - lastHighArtLogMs) >= 60_000L) {
            lastHighArtLogMs = nowMs
            DiagLogger.w(
                "HRV",
                String.format(
                    Locale.US,
                    "HIGH_ARTIFACTS art=%.1f%% validBeats=%d win=%ds meanRR=%.0fms",
                    artifactPct, nValid, windowFillSec, meanRR
                )
            )
        }

        val corr = cleaned.correctedRrs
        val dfaReady = (windowFillSec >= 114 && corr.size >= 160) || (windowFillSec >= 118 && corr.size >= 100)
        if (dfaReady) {
            if (artifactPct > 15.0) {
                dfaAlpha1 = Double.NaN
                dfaRSquared = Double.NaN
                dfaLowQuality = true
                resetDfaSmoothingLocked()
            } else {
                val wasNan = dfaAlpha1.isNaN()
                val stat = detrendSmoothnessPriors(corr, lambda = 500.0)
                var dfaEv = computeDfaAlpha1Log30(stat)
                if (!dfaEv.alpha1.isNaN() && dfaEv.alpha1 > DFA_ADAPT_THRESH) {
                    val adEv = computeAdaptiveRampDfaLog30(corr, dfaEv)
                    if (!adEv.alpha1.isNaN()) {
                        dfaEv = adEv
                    }
                }
                if (!dfaEv.alpha1.isNaN()) {
                    val clampedRaw = dfaEv.alpha1.coerceIn(0.10, 2.50)
                    val smoothed = pushDfaSmoothingLocked(clampedRaw)
                    dfaAlpha1 = smoothed
                    dfaRSquared = dfaEv.rSquared
                    dfaLowQuality = (artifactPct > 5.0) || (dfaEv.rSquared < 0.35) || cleaned.shortTransient20s
                    if (wasNan) {
                        DiagLogger.i(
                            "HRV",
                            String.format(
                                Locale.US,
                                "DFA_READY first a1=%.2f r2=%.3f beats=%d art=%.1f%%",
                                dfaAlpha1, dfaEv.rSquared, corr.size, artifactPct
                            )
                        )
                    }
                }
            }
        }

        if (windowFillSec >= 45 && corr.size >= 45) {
            val nowBeatMs = beats.last().tMs
            if (!prevRespFreqHz.isNaN() && prevRespLockMs > 0L && (nowBeatMs - prevRespLockMs) > RESP_ANCHOR_MEM_MS) {
                prevRespFreqHz = Double.NaN
                prevRespLockMs = 0L
            }
            if (artifactPct > 15.0) {
                respFailStreak = max(respFailStreak + 1, 9)
                respirationRate = Double.NaN
                respirationLowQuality = true
                respSlewDir = 0
                respSlewStreak = 0
            } else {
                val hasAnchor = !prevRespFreqHz.isNaN() && prevRespLockMs > 0L &&
                    nowBeatMs >= prevRespLockMs && (nowBeatMs - prevRespLockMs) <= RESP_ANCHOR_MEM_MS
                val anchorHz = if (hasAnchor) prevRespFreqHz else Double.NaN
                val dtSec = if (hasAnchor) (nowBeatMs - prevRespLockMs) / 1000.0 else Double.POSITIVE_INFINITY
                val prevFail = respFailStreak

                val resp = computeRespirationWelch60s(
                    rawBeats = beats,
                    rawArtFlags = cleaned.rawArtifactFlags,
                    corrRrs = corr,
                    anchorHz = anchorHz,
                    failStreak = prevFail,
                )
                if (!resp.rateBrpm.isNaN()) {
                    respFailStreak = 0
                    val rBrpm = resp.rateBrpm
                    val rHz = resp.peakFreqHz
                    var leadStage = 0

                    respirationRate = if (respirationRate.isNaN()) {
                        respSlewDir = 0
                        respSlewStreak = 0
                        if (hasAnchor) {
                            val anchorBrpm = anchorHz * 60.0
                            val relockLim = min(15.0, 6.0 + 0.20 * dtSec)
                            rBrpm.coerceIn(anchorBrpm - relockLim, anchorBrpm + relockLim)
                        } else {
                            rBrpm
                        }
                    } else if (prevFail > 0 && dtSec > 7.5) {
                        respSlewDir = 0
                        respSlewStreak = 0
                        val curr = respirationRate
                        val downBlocked = (rBrpm < curr) && (resp.hrSurgeBpm > 3.5)
                        val relockLim = if (downBlocked) 5.0 else min(15.0, 6.0 + 0.20 * dtSec)
                        val alpha = if (downBlocked) 0.40 else 0.50
                        val clamped = rBrpm.coerceIn(curr - relockLim, curr + relockLim)
                        alpha * clamped + (1.0 - alpha) * curr
                    } else {
                        val curr = respirationRate
                        val diff = rBrpm - curr
                        if (abs(diff) > 5.5) {
                            val dir = if (diff > 0.0) 1 else -1
                            if (dir == respSlewDir) {
                                respSlewStreak++
                            } else {
                                respSlewDir = dir
                                respSlewStreak = 1
                            }
                        } else {
                            respSlewDir = 0
                            respSlewStreak = 0
                        }
                        val downBlocked = (diff < 0.0) && (resp.hrSurgeBpm > 3.5)
                        val effStreak = if (downBlocked) min(1, respSlewStreak) else respSlewStreak
                        val maxStep: Double
                        val alpha: Double
                        when {
                            effStreak >= 3 || (effStreak == 2 && resp.snr >= 5.0) -> {
                                maxStep = 15.0
                                alpha = 0.65
                                leadStage = 3
                            }
                            effStreak == 2 -> {
                                maxStep = 9.5
                                alpha = 0.52
                                leadStage = 2
                            }
                            else -> {
                                maxStep = 5.0
                                alpha = 0.40
                                leadStage = 1
                            }
                        }
                        val clamped = rBrpm.coerceIn(curr - maxStep, curr + maxStep)
                        alpha * clamped + (1.0 - alpha) * curr
                    }

                    prevRespLockMs = nowBeatMs
                    prevRespFreqHz = if (leadStage >= 2) {
                        0.5 * (respirationRate / 60.0) + 0.5 * rHz
                    } else {
                        respirationRate / 60.0
                    }
                    respirationLowQuality = (lastArt60 > 8.0)
                } else {
                    respFailStreak++
                    respSlewDir = 0
                    respSlewStreak = 0
                    if (respFailStreak >= 4) {
                        respirationLowQuality = true
                    }
                    if (respFailStreak >= 9) {
                        respirationRate = Double.NaN
                    }
                }
            }
        }
    }

    private fun pushDfaSmoothingLocked(rawVal: Double): Double {
        dfaMedBuf[dfaMedIdx] = rawVal
        dfaMedIdx = (dfaMedIdx + 1) % 3
        if (dfaMedCount < 3) dfaMedCount++

        val med = when (dfaMedCount) {
            1 -> rawVal
            2 -> 0.5 * (dfaMedBuf[0] + dfaMedBuf[1])
            else -> {
                val a = dfaMedBuf[0]
                val b = dfaMedBuf[1]
                val c = dfaMedBuf[2]
                max(min(a, b), min(max(a, b), c))
            }
        }
        dfaEma = if (dfaEma.isNaN()) med else (0.45 * med + 0.55 * dfaEma)
        return dfaEma
    }

    private fun resetDfaSmoothingLocked() {
        dfaMedBuf.fill(Double.NaN)
        dfaMedCount = 0
        dfaMedIdx = 0
        dfaEma = Double.NaN
    }

    private fun cleanAndCorrectWindow(beats: List<RawBeat>, nowMs: Long): CleanWindow {
        val n = beats.size
        val rrs = DoubleArray(n) { beats[it].rrMs }
        val isArt = BooleanArray(n)
        val absDrr = DoubleArray(n)
        for (i in 1 until n) {
            absDrr[i] = abs(rrs[i] - rrs[i - 1])
        }

        val scratch = DoubleArray(96)
        val medArr = DoubleArray(n) { k -> var c = 0; for (u in max(0, k-5)..min(n-1, k+5)) if (u != k && rrs[u] in 260.0..2000.0) scratch[c++] = rrs[u]; if (c > 0) medianInPlace(scratch, c) else rrs[k] }
        for (i in 0 until n) {
            val r = rrs[i]
            if (r < 260.0 || r > 2000.0) {
                isArt[i] = true
                continue
            }

            // Local 11-beat median excluding index i
            var mCnt = 0
            val mLo = max(0, i - 5)
            val mHi = min(n - 1, i + 5)
            for (j in mLo..mHi) {
                if (j != i && rrs[j] in 260.0..2000.0) {
                    scratch[mCnt++] = rrs[j]
                }
            }
            val med = if (mCnt > 0) medianInPlace(scratch, mCnt) else r

            // Rolling 91-beat quartile deviation of |dRR| (Lipponen & Tarvainen 2019)
            var dCnt = 0
            val dLo = max(1, i - 45)
            val dHi = min(n - 1, i + 45)
            for (j in dLo..dHi) {
                if (absDrr[j] < 600.0 && dCnt < scratch.size) {
                    scratch[dCnt++] = absDrr[j]
                }
            }
            val qd = if (dCnt >= 8) {
                scratch.sort(0, dCnt)
                val q1 = scratch[dCnt / 4]
                val q3 = scratch[(3 * dCnt) / 4]
                0.5 * (q3 - q1)
            } else {
                3.0
            }

            // FatMaxxer HR-dependent relative cap: 5% at >=95 bpm, 25% at <=80 bpm
            val hrLoc = if (med > 0.0) 60_000.0 / med else 120.0
            val relCap = when {
                hrLoc >= 115.0 -> 0.06
                hrLoc <= 85.0 -> 0.25
                else -> 0.25 - ((hrLoc - 85.0) / 30.0) * 0.19
            }

            var mc = 0; for (j in max(0, i-45)..dHi) { val dv = abs(rrs[j] - medArr[j]); if (dv < 600.0 && mc < 96) scratch[mc++] = dv }
            val qdM = if (mc >= 8) { scratch.sort(0, mc); 0.5 * (scratch[(3*mc)/4] - scratch[mc/4]) } else 6.0
            val thMed = max(15.0, min(max(18.0, 5.2 * max(qd, qdM) * 1.35), med * relCap))
            val thDrr = max(12.0, min(max(14.0, 5.2 * qd), med * relCap * 1.15))

            val devMed = abs(r - med)
            val devPrev = if (i > 0) abs(r - rrs[i - 1]) else 0.0
            val devNext = if (i + 1 < n) abs(rrs[i + 1] - r) else 0.0

            if (devMed > thMed || (i > 0 && i + 1 < n && (r - rrs[i-1]) * (r - rrs[i+1]) > 0.0 && devPrev > thDrr && devNext > thDrr)) {
                isArt[i] = true
            }
        }

        var artCount = 0
        var sumClean = 0.0
        var cntClean = 0
        var sumSqDiff = 0.0
        var diffCnt = 0
        for (i in 0 until n) {
            if (isArt[i]) {
                artCount++
            } else {
                sumClean += rrs[i]
                cntClean++
                if (i > 0 && !isArt[i - 1]) {
                    val d = rrs[i] - rrs[i - 1]
                    sumSqDiff += d * d
                    diffCnt++
                }
            }
        }
        val meanClean = if (cntClean > 0) sumClean / cntClean else 600.0
        val rmssdClean = if (diffCnt > 0) sqrt(sumSqDiff / diffCnt) else 0.0

        // Short-term non-stationarity check over the last 20 seconds (>12 bpm HR shift -> transient flag for ~20s only)
        var recentEarlySum = 0.0; var recentEarlyCnt = 0
        var recentLateSum = 0.0; var recentLateCnt = 0
        for (i in n - 1 downTo 0) {
            val ageMs = nowMs - beats[i].tMs
            if (ageMs > 20_000L) break
            if (!isArt[i]) {
                if (ageMs <= 7_000L) {
                    recentLateSum += rrs[i]; recentLateCnt++
                } else if (ageMs >= 13_000L) {
                    recentEarlySum += rrs[i]; recentEarlyCnt++
                }
            }
        }
        val shortTransient = if (recentEarlyCnt >= 4 && recentLateCnt >= 4) {
            val hrEarly = 60_000.0 / (recentEarlySum / recentEarlyCnt)
            val hrLate = 60_000.0 / (recentLateSum / recentLateCnt)
            abs(hrLate - hrEarly) > 15.0
        } else {
            false
        }

        // Time-axis preserving correction (Merge extra, Split missed, Equalize ectopic pair, Linear interp)
        val corr = ArrayList<Double>(n + 8)
        var idx = 0
        while (idx < n) {
            val r = rrs[idx]
            if (!isArt[idx]) {
                corr.add(r)
                idx++
                continue
            }

            var nCnt = 0
            val nLo = max(0, idx - 6)
            val nHi = min(n - 1, idx + 6)
            for (j in nLo..nHi) {
                if (!isArt[j] && nCnt < scratch.size) scratch[nCnt++] = rrs[j]
            }
            val locMed = if (nCnt > 0) medianInPlace(scratch, nCnt) else meanClean

            if (r in (1.65 * locMed)..(2.45 * locMed)) {
                val half = 0.5 * r
                corr.add(half)
                corr.add(half)
                idx++
            } else if (idx + 1 < n && r < 0.72 * locMed && (r + rrs[idx + 1]) in (0.78 * locMed)..(1.25 * locMed)) {
                corr.add(r + rrs[idx + 1])
                idx += 2
            } else if (idx + 1 < n && isArt[idx + 1] && (r + rrs[idx + 1]) in (1.75 * locMed)..(2.25 * locMed)) {
                val half = 0.5 * (r + rrs[idx + 1])
                corr.add(half)
                corr.add(half)
                idx += 2
            } else {
                val left = if (corr.isNotEmpty()) corr.last() else locMed
                var right = locMed
                for (k in (idx + 1) until min(n, idx + 10)) {
                    if (!isArt[k]) {
                        right = rrs[k]
                        break
                    }
                }
                corr.add(0.5 * (left + right))
                idx++
            }
        }

        val corrArr = DoubleArray(corr.size) { corr[it] }
        return CleanWindow(
            rawArtifactFlags = isArt,
            artifactCount = artCount,
            correctedRrs = corrArr,
            rmssdClean = rmssdClean,
            meanRrClean = meanClean,
            shortTransient20s = shortTransient,
        )
    }

    private fun detrendSmoothnessPriors(rrs: DoubleArray, lambda: Double = 500.0): DoubleArray {
        val n = rrs.size
        if (n < 10) return DoubleArray(0)
        var sum = 0.0
        for (v in rrs) sum += v
        val mean = sum / n
        val b = DoubleArray(n) { i -> rrs[i] - mean }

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
            if (di <= 1e-12) return b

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
        return DoubleArray(n) { i -> (b[i] - trend[i]) - statMean }
    }

    private fun detrendSmoothnessPriorsWeighted(rrs: DoubleArray, weights: DoubleArray): DoubleArray {
        val n = rrs.size
        if (n < 10 || weights.size < n - 2) return DoubleArray(0)
        var sum = 0.0
        for (v in rrs) sum += v
        val mean = sum / n
        val b = DoubleArray(n) { i -> rrs[i] - mean }

        val d = DoubleArray(n)
        val l1 = DoubleArray(n)
        val l2 = DoubleArray(n)

        for (i in 0 until n) {
            var a0 = 1.0
            if (i <= n - 3) a0 += weights[i]
            if (i in 1..(n - 2)) a0 += 4.0 * weights[i - 1]
            if (i >= 2) a0 += weights[i - 2]

            var a1 = 0.0
            if (i in 1..(n - 2)) a1 -= 2.0 * weights[i - 1]
            if (i >= 2) a1 -= 2.0 * weights[i - 2]

            val a2 = if (i >= 2) weights[i - 2] else 0.0

            val v2 = if (i >= 2) a2 / d[i - 2] else 0.0
            val v1 = if (i >= 1) (a1 - a2 * l1[i - 1]) / d[i - 1] else 0.0
            val p1 = if (i >= 1) v1 * v1 * d[i - 1] else 0.0
            val p2 = if (i >= 2) v2 * v2 * d[i - 2] else 0.0
            val di = a0 - p1 - p2
            if (di <= 1e-12) return b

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
        return DoubleArray(n) { i -> (b[i] - trend[i]) - statMean }
    }

    private fun computeAdaptiveRampDfaLog30(corrRrs: DoubleArray, baseEv: DfaEval): DfaEval {
        val n = corrRrs.size
        if (n < 60) return baseEv

        val hrRaw = DoubleArray(n) { i -> 60_000.0 / corrRrs[i].coerceAtLeast(200.0) }
        val hrMed = DoubleArray(n)
        val medScratch = DoubleArray(13)
        for (i in 0 until n) {
            val lo = max(0, i - 6)
            val hi = min(n - 1, i + 6)
            var cnt = 0
            for (j in lo..hi) {
                medScratch[cnt++] = hrRaw[j]
            }
            hrMed[i] = medianInPlace(medScratch, cnt)
        }

        val rawEx = DoubleArray(n)
        var anyEx = false
        for (i in 0 until n) {
            val hrLo = hrMed[max(0, i - 9)]
            val hrMid = hrMed[i]
            val hrHi = hrMed[min(n - 1, i + 9)]
            val dSlope = abs(hrHi - hrLo)
            val dKink = 1.35 * abs(hrHi - 2.0 * hrMid + hrLo)
            val exVal = max(0.0, max(dSlope, dKink) - 8.5)
            rawEx[i] = exVal
            if (exVal > 0.0) anyEx = true
        }
        if (!anyEx) return baseEv

        val dilEx = DoubleArray(n)
        for (j in 0 until n) {
            val v = rawEx[j]
            if (v > 0.0) {
                val kLo = max(0, j - 7)
                val kHi = min(n - 1, j + 9)
                for (k in kLo..kHi) {
                    if (v > dilEx[k]) dilEx[k] = v
                }
            }
        }

        val weights = DoubleArray(n - 2)
        for (r in 0 until (n - 2)) {
            val e = dilEx[r + 1]
            val lamK = max(8.0, 500.0 / (1.0 + 1.8 * e * e))
            weights[r] = lamK * lamK
        }

        val statAd = detrendSmoothnessPriorsWeighted(corrRrs, weights)
        val adEv = computeDfaAlpha1Log30(statAd, winsorMult = 3.8)
        if (adEv.alpha1.isNaN()) return baseEv

        val a1Final = max(DFA_ADAPT_THRESH, min(baseEv.alpha1, adEv.alpha1))
        val r2Final = max(baseEv.rSquared, adEv.rSquared)
        return DfaEval(a1Final, r2Final)
    }

    private fun computeDfaAlpha1Log30(stat: DoubleArray, winsorMult: Double = 0.0): DfaEval {
        val nTotal = stat.size
        if (nTotal < 60) return DfaEval(Double.NaN, Double.NaN)

        val y = DoubleArray(nTotal)
        var acc = 0.0
        for (i in 0 until nTotal) {
            acc += stat[i]
            y[i] = acc
        }

        val cachedLogF = DoubleArray(17) { Double.NaN }
        val boxErrBuf = if (winsorMult > 0.0) DoubleArray(2 * (nTotal / 3) + 2) else DoubleArray(0)
        for (box in 3..15) {
            val numBoxes = nTotal / box
            if (numBoxes < 4) continue
            val tMean = (box - 1) / 2.0
            val stt = box.toDouble() * (box.toDouble() * box.toDouble() - 1.0) / 12.0
            var sqErrSum = 0.0
            var points = 0

            if (winsorMult <= 0.0) {
                for (b in 0 until numBoxes) {
                    sqErrSum += blockDetrendSqErr(y, b * box, box, tMean, stt)
                    points += box
                }
                for (b in 0 until numBoxes) {
                    sqErrSum += blockDetrendSqErr(y, nTotal - (b + 1) * box, box, tMean, stt)
                    points += box
                }
            } else {
                var cnt = 0
                for (b in 0 until numBoxes) {
                    boxErrBuf[cnt++] = blockDetrendSqErr(y, b * box, box, tMean, stt)
                }
                for (b in 0 until numBoxes) {
                    boxErrBuf[cnt++] = blockDetrendSqErr(y, nTotal - (b + 1) * box, box, tMean, stt)
                }
                val tmpSort = boxErrBuf.copyOf(cnt)
                val medErr = medianInPlace(tmpSort, cnt).coerceAtLeast(1e-12)
                val capErr = (winsorMult * winsorMult) * medErr
                for (idx in 0 until cnt) {
                    sqErrSum += min(boxErrBuf[idx], capErr)
                    points += box
                }
            }
            if (points > 0 && sqErrSum > 1e-12) {
                cachedLogF[box] = ln(sqrt(sqErrSum / points))
            }
        }

        val xs = ArrayList<Double>(DFA_LOG_SCALES.size)
        val ys = ArrayList<Double>(DFA_LOG_SCALES.size)
        for (box in DFA_LOG_SCALES) {
            val lf = cachedLogF[box]
            if (!lf.isNaN()) {
                xs.add(ln(box.toDouble()))
                ys.add(lf)
            }
        }
        if (xs.size < 12) return DfaEval(Double.NaN, Double.NaN)

        val m = xs.size
        val xm = xs.sum() / m
        val ym = ys.sum() / m
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (i in 0 until m) {
            val dx = xs[i] - xm
            val dy = ys[i] - ym
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        if (sxx <= 1e-12) return DfaEval(Double.NaN, Double.NaN)
        val slope = sxy / sxx
        val r2 = if (syy > 1e-12) ((sxy * sxy) / (sxx * syy)).coerceIn(0.0, 1.0) else 0.0
        return DfaEval(slope, r2)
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
            val diff = y[start + j] - (intercept + slope * j)
            err += diff * diff
        }
        return err
    }

    private fun computeRespirationWelch60s(
        rawBeats: List<RawBeat>,
        rawArtFlags: BooleanArray,
        corrRrs: DoubleArray,
        anchorHz: Double,
        failStreak: Int,
    ): RespEval {
        val nCorr = corrRrs.size
        if (nCorr < 45) return RespEval(Double.NaN, 0.0, Double.NaN, 0.0)

        val tCorr = DoubleArray(nCorr)
        var accSec = 0.0
        for (i in 0 until nCorr) {
            accSec += corrRrs[i] / 1000.0
            tCorr[i] = accSec
        }
        val tEnd = tCorr[nCorr - 1]
        val tCut = (tEnd - 60.0).coerceAtLeast(tCorr[0])
        val span = tEnd - tCut
        if (span < 35.0) return RespEval(Double.NaN, 0.0, Double.NaN, 0.0)

        // Check artifact ratio & gaps in the last 60 seconds on raw beats
        val nowRawEnd = rawBeats.last().tMs
        var rawWinTot = 0
        var rawWinArt = 0
        var prevValidT = 0L
        var maxGapMs = 0L
        for (i in rawBeats.indices) {
            val bt = rawBeats[i].tMs
            if (nowRawEnd - bt <= 60_000L) {
                rawWinTot++
                if (rawArtFlags[i]) {
                    rawWinArt++
                } else {
                    if (prevValidT > 0L) {
                        val g = bt - prevValidT
                        if (g > maxGapMs) maxGapMs = g
                    }
                    prevValidT = bt
                }
            }
        }
        if (rawWinTot < 30 || run { lastArt60 = rawWinArt * 100.0 / rawWinTot; lastArt60 > 15.0 } || maxGapMs > 6_000L) {
            return RespEval(Double.NaN, 0.0, Double.NaN, 0.0)
        }

        val fs = 4.0
        val m = (span * fs).toInt().coerceAtMost(240)
        if (m < 140) return RespEval(Double.NaN, 0.0, Double.NaN, 0.0)

        var startIdx = 0
        while (startIdx < nCorr - 2 && tCorr[startIdx + 1] < tCut) startIdx++

        val tCut30 = (tEnd - 30.0).coerceAtLeast(tCut)
        var rrSum60 = 0.0
        var rrCnt60 = 0
        var rrSum30 = 0.0
        var rrCnt30 = 0
        for (i in startIdx until nCorr) {
            val r = corrRrs[i]
            rrSum60 += r
            rrCnt60++
            if (tCorr[i] >= tCut30) {
                rrSum30 += r
                rrCnt30++
            }
        }
        val meanRr60 = if (rrCnt60 > 0) rrSum60 / rrCnt60 else 500.0
        val meanRr30 = if (rrCnt30 >= 8) rrSum30 / rrCnt30 else meanRr60
        val hr60 = (60_000.0 / meanRr60).coerceIn(40.0, 220.0)
        val hr30 = (60_000.0 / meanRr30).coerceIn(40.0, 220.0)
        val hrSurgeBpm = hr30 - hr60
        val hrHz = hr30 / 60.0

        val fLow = when {
            hr30 <= 80.0 -> 0.11
            hr30 < 105.0 -> 0.11 + ((hr30 - 80.0) / 25.0) * 0.09
            hr30 <= 152.0 -> 0.20
            hr30 < 180.0 -> 0.20 + ((hr30 - 152.0) / 28.0) * 0.18
            else -> 0.38
        }
        val fhBrpm = when {
            hr30 <= 95.0 -> 26.0
            hr30 <= 152.0 -> 26.0 + ((hr30 - 95.0) / 57.0) * 13.5
            hr30 < 180.0 -> 39.5 + ((hr30 - 152.0) / 28.0) * 18.5
            else -> 58.0
        }
        val fHigh = max(fLow + 0.15, min(fhBrpm / 60.0, 0.44 * hrHz))
        if (fHigh < fLow + 0.14) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)

        val x = DoubleArray(m)
        var idx = startIdx
        for (k in 0 until m) {
            val tk = tCut + k / fs
            while (idx < nCorr - 2 && tCorr[idx + 1] < tk) idx++
            val t0 = tCorr[idx]
            val t1 = tCorr[idx + 1]
            val frac = if (t1 > t0) ((tk - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
            x[k] = corrRrs[idx] + frac * (corrRrs[idx + 1] - corrRrs[idx])
        }
        val xMean = x.sum() / m
        for (k in 0 until m) x[k] -= xMean

        val biquads = designButterworth4Bandpass(fLow, min(fHigh, 1.80), fs)
        val xBp = filtfiltBiquads(x, biquads)

        var sqBp = 0.0
        for (v in xBp) sqBp += v * v
        val rmsBp = sqrt(sqBp / m)
        if (rmsBp < 0.055) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)

        // Welch PSD: 30s subwindows (120 samples), 75% overlap (step 30), Hann window, 512-point FFT
        val nFft = 512
        val segLen = min(120, m)
        val step = 30
        val psd = DoubleArray(nFft / 2 + 1)
        val hann = DoubleArray(segLen) { k -> 0.5 * (1.0 - cos(2.0 * PI * k / (segLen - 1))) }
        val re = DoubleArray(nFft)
        val im = DoubleArray(nFft)
        var nSeg = 0
        var st = 0
        while (st + segLen <= m) {
            re.fill(0.0)
            im.fill(0.0)
            var segMean = 0.0
            for (k in 0 until segLen) segMean += xBp[st + k]
            segMean /= segLen
            for (k in 0 until segLen) {
                re[k] = (xBp[st + k] - segMean) * hann[k]
            }
            fftRadix2(re, im)
            for (k in 0..(nFft / 2)) {
                psd[k] += re[k] * re[k] + im[k] * im[k]
            }
            nSeg++
            st += step
        }
        if (nSeg == 0) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)
        for (k in psd.indices) psd[k] /= nSeg

        val df = fs / nFft
        val kMin = max(2, (fLow / df).toInt())
        val kMax = min(nFft / 2 - 2, (fHigh / df).toInt())
        if (kMax - kMin < 14) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)

        val expBrpm = if (hr30 <= 152.0) {
            14.0 + 0.22 * (hr30 - 90.0)
        } else {
            27.6 + 0.45 * (hr30 - 152.0)
        }
        val expHz = (expBrpm / 60.0).coerceIn(fLow, fHigh)
        val hasAnchor = !anchorHz.isNaN()
        val priorCenterHz: Double
        val sigmaHz: Double
        val floorW: Double
        if (hasAnchor) {
            var phz = anchorHz.coerceIn(fLow, fHigh)
            if (hr30 > 156.0 && phz < expHz) {
                val wHr = min(0.55, (hr30 - 156.0) / 35.0)
                phz = (1.0 - wHr) * phz + wHr * expHz
            }
            priorCenterHz = phz
            sigmaHz = if (failStreak >= 3 || hr30 > 158.0) 0.16 else 0.12
            floorW = if (hr30 > 158.0) 0.34 else 0.25
        } else {
            priorCenterHz = expHz
            sigmaHz = 0.20
            floorW = 0.55
        }

        val weighted = DoubleArray(psd.size)
        for (k in (kMin - 1)..(kMax + 1)) {
            val fk = k * df
            val z = (fk - priorCenterHz) / sigmaHz
            val wPrior = floorW + (1.0 - floorW) * exp(-0.5 * z * z)
            weighted[k] = psd[k] * wPrior
        }

        var bestK = -1
        var bestScore = -1.0
        for (k in kMin..kMax) {
            val s = weighted[k]
            if (s >= weighted[k - 1] && s >= weighted[k + 1] && s > bestScore) {
                bestScore = s
                bestK = k
            }
        }
        if (bestK < 0) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)

        val peakFreqRough = bestK * df
        val peakPower = (psd[bestK - 1] + psd[bestK] + psd[bestK + 1]) / 3.0

        val outside = DoubleArray(kMax - kMin + 1)
        var outCnt = 0
        for (k in kMin..kMax) {
            val fk = k * df
            if (abs(fk - peakFreqRough) > 0.08) {
                outside[outCnt++] = psd[k]
            }
        }
        if (outCnt < 6) return RespEval(Double.NaN, 0.0, Double.NaN, hrSurgeBpm)

        var refinedK = bestK.toDouble()
        val pPrev = psd[bestK - 1]
        val pCurr = psd[bestK]
        val pNext = psd[bestK + 1]
        val denom = pPrev - 2.0 * pCurr + pNext
        if (abs(denom) > 1e-12) {
            val delta = (0.5 * (pPrev - pNext) / denom).coerceIn(-0.5, 0.5)
            refinedK += delta
        }
        val refinedHz = (refinedK * df).coerceIn(fLow, fHigh)
        val brpm = refinedHz * 60.0

        val outNoise = percentileInPlace(outside, outCnt, 0.40).coerceAtLeast(1e-12)
        val effSnr = max(psd[bestK] / outNoise, peakPower / outNoise)
        val isNear = hasAnchor && (abs(brpm - anchorHz * 60.0) <= 7.0)
        val minSnr = if (isNear || hr30 >= 162.0) RESP_SNR_NEAR else RESP_SNR_BASE
        if (effSnr < minSnr) return RespEval(Double.NaN, effSnr, Double.NaN, hrSurgeBpm)

        if (brpm !in 6.5..65.0) return RespEval(Double.NaN, effSnr, Double.NaN, hrSurgeBpm)
        return RespEval(brpm, effSnr, refinedHz, hrSurgeBpm)
    }

    private fun designButterworth4Bandpass(fLow: Double, fHigh: Double, fs: Double): List<Biquad> {
        val c = 2.0 * fs
        val w1 = c * tan(PI * fLow / fs)
        val w2 = c * tan(PI * fHigh / fs)
        val bw = w2 - w1
        val w0Sq = w1 * w2

        val out = ArrayList<Biquad>(4)
        val angles = doubleArrayOf(PI / 8.0, 3.0 * PI / 8.0)
        for (th in angles) {
            val pr = -cos(th)
            val pi = sin(th)
            // (p * bw)^2 - 4 * w0^2
            val pbwR = pr * bw
            val pbwI = pi * bw
            val discR = (pbwR * pbwR - pbwI * pbwI) - 4.0 * w0Sq
            val discI = 2.0 * pbwR * pbwI
            val discMag = sqrt(discR * discR + discI * discI)
            val discAng = atan2(discI, discR)
            val rootMag = sqrt(discMag)
            val rootR = rootMag * cos(0.5 * discAng)
            val rootI = rootMag * sin(0.5 * discAng)

            val saR = 0.5 * (pbwR + rootR)
            val saI = 0.5 * (pbwI + rootI)
            val sbR = 0.5 * (pbwR - rootR)
            val sbI = 0.5 * (pbwI - rootI)

            val daSq = (c - saR) * (c - saR) + saI * saI
            val dbSq = (c - sbR) * (c - sbR) + sbI * sbI
            val g = (bw * c) / sqrt(daSq * dbSq)

            for (pole in arrayOf(doubleArrayOf(saR, saI), doubleArrayOf(sbR, sbI))) {
                val sr = pole[0]
                val si = pole[1]
                val den = (c - sr) * (c - sr) + si * si
                val zr = ((c + sr) * (c - sr) - si * si) / den
                val zi = (2.0 * c * si) / den
                val a1 = -2.0 * zr
                val a2 = zr * zr + zi * zi
                out.add(Biquad(g, 0.0, -g, a1, a2))
            }
        }
        return out
    }

    private fun filtfiltBiquads(src: DoubleArray, biquads: List<Biquad>): DoubleArray {
        val m = src.size
        val pad = min(48, m - 2)
        val lenP = m + 2 * pad
        var buf = DoubleArray(lenP)
        val left0 = src[0]
        val right0 = src[m - 1]
        for (i in 0 until pad) {
            buf[i] = 2.0 * left0 - src[pad - i]
        }
        for (i in 0 until m) {
            buf[pad + i] = src[i]
        }
        for (i in 0 until pad) {
            buf[pad + m + i] = 2.0 * right0 - src[m - 2 - i]
        }

        for (bq in biquads) {
            buf = runBiquad(buf, bq)
        }
        buf.reverse()
        for (bq in biquads) {
            buf = runBiquad(buf, bq)
        }
        buf.reverse()
        return DoubleArray(m) { i -> buf[pad + i] }
    }

    private fun runBiquad(x: DoubleArray, bq: Biquad): DoubleArray {
        val y = DoubleArray(x.size)
        var z1 = 0.0
        var z2 = 0.0
        for (i in x.indices) {
            val xi = x[i]
            val yi = bq.b0 * xi + z1
            z1 = bq.b1 * xi - bq.a1 * yi + z2
            z2 = bq.b2 * xi - bq.a2 * yi
            y[i] = yi
        }
        return y
    }

    private fun fftRadix2(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang)
            val wlenIm = sin(ang)
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nwRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nwRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun medianInPlace(arr: DoubleArray, len: Int): Double {
        arr.sort(0, len)
        val mid = len / 2
        return if (len % 2 == 1) arr[mid] else 0.5 * (arr[mid - 1] + arr[mid])
    }

    private fun percentileInPlace(arr: DoubleArray, len: Int, q: Double): Double {
        if (len <= 0) return 0.0
        arr.sort(0, len)
        if (len == 1) return arr[0]
        val pos = (q * (len - 1)).coerceIn(0.0, (len - 1).toDouble())
        val lo = pos.toInt()
        val hi = min(len - 1, lo + 1)
        val frac = pos - lo
        return arr[lo] + frac * (arr[hi] - arr[lo])
    }

    private fun clearStateLocked(keepPendingFit: Boolean) {
        rawWindow.clear()
        if (!keepPendingFit) {
            pendingFitRrs.clear()
        }
        resetDfaSmoothingLocked()
        lastComputeMs = 0L
        lastHighArtLogMs = 0L
        respFailStreak = 0
        prevRespFreqHz = Double.NaN
        prevRespLockMs = 0L
        respSlewDir = 0
        respSlewStreak = 0
        lastArt60 = 0.0
        firstBeatMs = 0L
        lastBeatMs = 0L
        dfaAlpha1 = Double.NaN
        dfaRSquared = Double.NaN
        respirationRate = Double.NaN
        dfaLowQuality = false
        dfaTransient = false
        respirationLowQuality = false
        artifactPct = 0.0
        rmssd = 0.0
        meanRR = 0.0
        validBeatCount = 0
        windowFillSec = 0
    }

    fun reset() {
        synchronized(lock) {
            DiagLogger.i("HRV", "Manual HRV buffer reset")
            clearStateLocked(keepPendingFit = false)
        }
    }
}
