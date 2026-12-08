package com.flatcam.app

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Keeps what is recorded or saved at the brightness the screen was showing.
 *
 * Some phones process the video and still pipelines differently from the preview pipeline, so the same
 * ISO and shutter come out brighter in a clip or darker in a photo. The app cannot see inside the phone's
 * processing, but it can see the result: it compares the average brightness of the screen just before the
 * shot with the average brightness of what came out, and corrects the difference. The correction is only
 * made when both measurements are steady, so a moving subject or a changing light is never mistaken for a
 * processing difference.
 */
object ExposureHold {
    /** Differences smaller than this (in stops of light) are left alone for video. */
    const val DEADBAND = 0.12
    /** Tighter tolerance for still photos so saved shots match what the user exposed. */
    const val PHOTO_DEADBAND = 0.04
    /** A bigger gap in video is probably the scene changing, not the phone, so nothing is corrected. */
    const val LIMIT = 1.5
    /** Still pipelines can differ from preview by 2-3 stops when ISP boost/DRC is bypassed. */
    const val PHOTO_LIMIT = 3.5

    /** Average screen brightness (0..1, display encoded) turned into relative light. */
    fun lin(mean: Float): Double = mean.coerceIn(0.002f, 1f).toDouble().pow(2.2)

    fun median(v: List<Float>): Float {
        if (v.isEmpty()) return -1f
        val s = v.sorted()
        return s[s.size / 2]
    }

    /** True when the readings agree with each other closely enough to trust. */
    fun steady(v: List<Float>, minCount: Int = 4, tol: Double = 0.12): Boolean {
        if (v.size < minCount) return false
        val lo = v.min(); val hi = v.max()
        val avg = v.average()
        return (hi - lo) <= tol * max(avg, 0.05)
    }

    /** The brightness to match: the median of the recent screen readings, or -1 if they were not steady. */
    fun reference(recent: List<Float>, count: Int = 8): Float {
        val tail = if (recent.size > count) recent.subList(recent.size - count, recent.size) else recent
        if (!steady(tail, 5)) return -1f
        return median(tail)
    }

    /**
     * Stops of light to add so that [got] looks like [want] (negative darkens).
     * 0 when the difference is small, when either picture is too dark or too bright to compare, or when
     * the gap is so large that the scene must have changed.
     */
    fun correction(want: Float, got: Float): Float {
        if (want < 0.04f || got < 0.04f || want > 0.96f || got > 0.96f) return 0f
        val stops = ln(lin(want) / lin(got)) / ln(2.0)
        if (abs(stops) < DEADBAND || abs(stops) > LIMIT) return 0f
        return stops.toFloat()
    }

    /** A 256-entry table that adds [stops] of light to display-encoded 8-bit values, with a smooth highlight shoulder when brightening. */
    fun gainTable(stops: Float): IntArray {
        val g = 2.0.pow(stops.toDouble())
        val knee = 0.80
        val head = 1.0 - knee
        return IntArray(256) { i ->
            val l = (i / 255.0).pow(2.2) * g
            val mapped = if (g > 1.0 && l > knee) {
                val over = l - knee
                knee + head * (over / (over + head))
            } else {
                min(1.0, l)
            }
            (mapped.coerceIn(0.0, 1.0).pow(1.0 / 2.2) * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
    }

    /**
     * Exact stops of light to add to a photo (represented by its 256-bin luma [hist]) so its mean
     * brightness after [gainTable] matches [wantMean] (0..1). Accounts for highlight shoulder roll-off.
     */
    fun matchHistogramStops(hist: IntArray, total: Long, wantMean: Float): Float {
        if (total <= 0L || wantMean < 0.03f || wantMean > 0.97f) return 0f
        var rawSum = 0L
        for (i in 0 until 256) rawSum += i.toLong() * hist[i]
        val gotMean = (rawSum.toDouble() / (total * 255.0)).toFloat()
        if (gotMean < 0.01f || gotMean > 0.98f) return 0f
        val rough = ln(lin(wantMean) / lin(gotMean)) / ln(2.0)
        if (abs(rough) < PHOTO_DEADBAND) return 0f
        var lo = -PHOTO_LIMIT
        var hi = PHOTO_LIMIT
        val target = wantMean.toDouble()
        repeat(18) {
            val mid = (lo + hi) * 0.5
            val table = gainTable(mid.toFloat())
            var sum = 0L
            for (i in 0 until 256) sum += table[i].toLong() * hist[i]
            val mean = sum.toDouble() / (total * 255.0)
            if (mean < target) lo = mid else hi = mid
        }
        val best = ((lo + hi) * 0.5).toFloat()
        return if (abs(best) < PHOTO_DEADBAND) 0f else best
    }

    /** ISO and shutter after adding [stops] of light, ISO first, then shutter once ISO runs out of range. */
    fun applyToManual(iso: Int, ns: Long, stops: Float, isoLo: Int, isoHi: Int, nsLo: Long, nsHi: Long): Pair<Int, Long> {
        if (stops == 0f) return iso to ns
        val g = 2.0.pow(stops.toDouble())
        var i = iso * g
        var t = ns.toDouble()
        if (i > isoHi) { t = min(t * i / isoHi, nsHi.toDouble()); i = isoHi.toDouble() }
        else if (i < isoLo) { t = max(t * i / isoLo, nsLo.toDouble()); i = isoLo.toDouble() }
        return i.toInt().coerceIn(isoLo, isoHi) to t.toLong().coerceIn(nsLo, nsHi)
    }
}
