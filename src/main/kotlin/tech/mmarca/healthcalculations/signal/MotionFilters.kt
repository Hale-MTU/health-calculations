package tech.mmarca.healthcalculations.signal

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A second-order Butterworth section after Bristow-Johnson's "Audio EQ Cookbook" (Q = 1/√2),
 * run forward and then backward so the output has no phase lag, as `scipy.signal.filtfilt` does
 * with an odd reflection at both ends and the start state of a steady input (`lfilter_zi`).
 */
internal class Biquad private constructor(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {

    /** The zero-phase response to [x]. An input shorter than four samples comes back as a copy. */
    fun filtfilt(x: DoubleArray): DoubleArray {
        if (x.size < 4) return x.copyOf()
        val pad = minOf(PAD_SAMPLES, x.size - 1)
        val ext = DoubleArray(x.size + 2 * pad)
        for (i in 0 until pad) ext[i] = 2 * x[0] - x[pad - i]
        x.copyInto(ext, pad)
        for (i in 0 until pad) ext[pad + x.size + i] = 2 * x[x.size - 1] - x[x.size - 2 - i]
        run(ext)
        ext.reverse()
        run(ext)
        ext.reverse()
        return ext.copyOfRange(pad, pad + x.size)
    }

    /** Direct form II transposed, in place, from the state a constant input equal to the first sample leaves. */
    private fun run(x: DoubleArray) {
        val gain = (b0 + b1 + b2) / (1 + a1 + a2)
        val y0 = gain * x[0]
        var z2 = b2 * x[0] - a2 * y0
        var z1 = b1 * x[0] - a1 * y0 + z2
        for (i in x.indices) {
            val input = x[i]
            val out = b0 * input + z1
            z1 = b1 * input - a1 * out + z2
            z2 = b2 * input - a2 * out
            x[i] = out
        }
    }

    companion object {
        /** Long enough for the slowest section used here (0.3 Hz at 50 Hz) to settle before the data. */
        private const val PAD_SAMPLES = 300
        private const val Q = 0.7071067811865476

        fun lowPass(cutoffHz: Double, sampleHz: Double): Biquad {
            val w0 = 2 * PI * cutoffHz / sampleHz
            val alpha = sin(w0) / (2 * Q)
            val c = cos(w0)
            val a0 = 1 + alpha
            return Biquad((1 - c) / 2 / a0, (1 - c) / a0, (1 - c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
        }

        fun highPass(cutoffHz: Double, sampleHz: Double): Biquad {
            val w0 = 2 * PI * cutoffHz / sampleHz
            val alpha = sin(w0) / (2 * Q)
            val c = cos(w0)
            val a0 = 1 + alpha
            return Biquad((1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
        }
    }
}

internal fun DoubleArray.lowPass(cutoffHz: Double, sampleHz: Double): DoubleArray =
    Biquad.lowPass(cutoffHz, sampleHz).filtfilt(this)

internal fun DoubleArray.highPass(cutoffHz: Double, sampleHz: Double): DoubleArray =
    Biquad.highPass(cutoffHz, sampleHz).filtfilt(this)

/** A high-pass at [lowHz] followed by a low-pass at [highHz], both zero-phase. */
internal fun DoubleArray.bandPass(lowHz: Double, highHz: Double, sampleHz: Double): DoubleArray =
    Biquad.lowPass(highHz, sampleHz).filtfilt(Biquad.highPass(lowHz, sampleHz).filtfilt(this))

/**
 * [values] at [millis] read off a uniform grid that starts at [startMillis] with [stepMillis]
 * between samples, by linear interpolation; outside the samples it holds the nearest one.
 * [millis] must be non-decreasing.
 */
internal fun resample(millis: LongArray, values: FloatArray, startMillis: Long, stepMillis: Double, size: Int): DoubleArray {
    val out = DoubleArray(size)
    if (millis.isEmpty()) return out
    var j = 0
    for (i in 0 until size) {
        val at = startMillis + i * stepMillis
        while (j < millis.size - 1 && millis[j + 1] <= at) j++
        out[i] = when {
            at <= millis[0] -> values[0].toDouble()
            j >= millis.size - 1 -> values[millis.size - 1].toDouble()
            else -> {
                val span = (millis[j + 1] - millis[j]).toDouble()
                val f = if (span <= 0) 0.0 else (at - millis[j]) / span
                values[j] + f * (values[j + 1] - values[j])
            }
        }
    }
    return out
}

internal fun magnitude(x: DoubleArray, y: DoubleArray, z: DoubleArray): DoubleArray =
    DoubleArray(x.size) { sqrt(x[it] * x[it] + y[it] * y[it] + z[it] * z[it]) }

/**
 * The local maxima of [x] at least [minHeight] high, at least [minDistance] samples apart (the
 * higher one wins) and standing at least [minProminence] above the deeper of the two lowest points
 * between them and the next higher sample on each side, searched no further than [window] samples.
 * The order of `scipy.signal.find_peaks`: height, then distance, then prominence.
 */
internal fun findPeaks(x: DoubleArray, minHeight: Double, minDistance: Int, minProminence: Double, window: Int): IntArray {
    val candidates = (1 until x.size - 1).filter { x[it] >= minHeight && x[it] > x[it - 1] && x[it] >= x[it + 1] }
    val kept = BooleanArray(x.size)
    val taken = BooleanArray(x.size)
    for (p in candidates.sortedByDescending { x[it] }) {
        val from = maxOf(0, p - minDistance + 1)
        val to = minOf(x.size - 1, p + minDistance - 1)
        if ((from..to).any { taken[it] }) continue
        kept[p] = true
        taken[p] = true
    }
    return candidates.filter { kept[it] && prominence(x, it, window) >= minProminence }.toIntArray()
}

private fun prominence(x: DoubleArray, p: Int, window: Int): Double {
    var leftMin = x[p]
    var i = p - 1
    while (i >= maxOf(0, p - window) && x[i] <= x[p]) { leftMin = minOf(leftMin, x[i]); i-- }
    var rightMin = x[p]
    i = p + 1
    while (i <= minOf(x.size - 1, p + window) && x[i] <= x[p]) { rightMin = minOf(rightMin, x[i]); i++ }
    return x[p] - maxOf(leftMin, rightMin)
}

/** The vertex of the parabola through the peak at [p] and its neighbours: its offset in samples (−0.5..0.5) and its height. */
internal fun refinePeak(x: DoubleArray, p: Int): Pair<Double, Double> {
    if (p <= 0 || p >= x.size - 1) return 0.0 to x[p]
    val y0 = x[p - 1]
    val y1 = x[p]
    val y2 = x[p + 1]
    val den = y0 - 2 * y1 + y2
    if (den >= 0) return 0.0 to y1
    val offset = (0.5 * (y0 - y2) / den).coerceIn(-0.5, 0.5)
    return offset to y1 - 0.25 * (y0 - y2) * offset
}
