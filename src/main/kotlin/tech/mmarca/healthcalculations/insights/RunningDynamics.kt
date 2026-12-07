package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.floor
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.signal.bandPass
import tech.mmarca.healthcalculations.signal.findPeaks
import tech.mmarca.healthcalculations.signal.highPass
import tech.mmarca.healthcalculations.signal.lowPass
import tech.mmarca.healthcalculations.signal.magnitude
import tech.mmarca.healthcalculations.signal.refinePeak
import tech.mmarca.healthcalculations.signal.resample
import tech.mmarca.healthcalculations.stats.medianOrNull

/**
 * One motion sensor's samples: epoch milliseconds, non-decreasing, and the three axes in the
 * platform's device frame (Android's: x to the right of the screen, y to its top, z out of it).
 * Accelerometer values in m/s² including gravity, gyroscope values in rad/s.
 */
class MotionSeries(val millis: LongArray, val x: FloatArray, val y: FloatArray, val z: FloatArray) {
    init {
        require(x.size == millis.size && y.size == millis.size && z.size == millis.size) { "axes differ in length" }
    }

    val size: Int get() = millis.size
}

/**
 * One minute of a run, as a wrist-worn watch's accelerometer and gyroscope see it. A minute starts
 * at the workout's start plus whole minutes. Every figure is a wrist estimate, app heuristic unless
 * its KDoc names a source; contact and flight time are the roughest (see [RunningDynamics]).
 */
data class DynamicsMinute(
    val minuteStart: Instant,
    /** Impacts counted in the minute, outside pauses. */
    val steps: Int,
    /** 60 over the mean time between consecutive impacts. */
    val cadenceSpm: Double,
    /** The step times' coefficient of variation: lower is steadier. */
    val stepTimeCvPercent: Double,
    /** Estimated ground contact per step, median; null when too few steps gave an estimate. */
    val contactMs: Double?,
    /** Step time minus contact, median, never below zero (an overlong contact estimate leaves none); null with [contactMs]. */
    val flightMs: Double?,
    /** The acceleration's magnitude at impact, median, in g (9.81 m/s²). */
    val impactG: Double,
    /** The arm swing's range per step, median; null without a gyroscope. */
    val swingDeg: Double?,
    /** The forearm's angle from horizontal, from the minute's mean gravity direction. */
    val forearmTiltDeg: Double?,
    /** |left − right| over their mean, for impact; which side is which is not known. Null without a gyroscope. */
    val impactAsymmetryPercent: Double?,
    /** As [impactAsymmetryPercent], for contact time. */
    val contactAsymmetryPercent: Double?,
)

/** A run's dynamics in one line, the step-weighted means of its minutes. */
data class DynamicsSummary(
    val minutes: Int,
    val steps: Int,
    val cadenceSpm: Double,
    val stepTimeCvPercent: Double,
    val contactMs: Double?,
    val flightMs: Double?,
    val impactG: Double,
    val swingDeg: Double?,
    val forearmTiltDeg: Double?,
    val impactAsymmetryPercent: Double?,
    val contactAsymmetryPercent: Double?,
)

/**
 * Running dynamics from a wrist watch's motion sensors.
 *
 * Each step shows as a sharp peak in the acceleration's magnitude when the foot lands; the peak's
 * time, refined between samples with a parabola, gives the step time. Contact is taken as the time
 * around that peak during which the acceleration along gravity (gravity's direction low-passed at
 * 0.3 Hz, the projection low-passed at 8 Hz) is positive, the stance phase in which the ground holds
 * the body up. The wrist damps and delays the impact and adds the arm's own motion, so contact and
 * flight are app heuristics: their trend over runs is meaningful, their absolute values are not
 * calibrated against a force plate or a foot pod. The arm swings once per stride, so the sign of
 * the swing (the gyroscope's dominant axis band-passed at 0.6–2 Hz) at a step tells the two feet
 * apart; the watch is on one wrist, so part of any asymmetry is the arm's, not the legs'.
 */
object RunningDynamics {

    /**
     * The minutes of a run from [accel] and [gyro] (gyro may be empty), with minutes counted from
     * [startMillis]. Steps inside [pauses] are left out; a minute with fewer than
     * [MIN_STEPS_PER_MINUTE] steps (walking, standing) is left out, so a walk gives none.
     */
    fun analyze(accel: MotionSeries, gyro: MotionSeries, startMillis: Long, pauses: List<LongRange> = emptyList()): List<DynamicsMinute> {
        if (accel.size < FS * MIN_SECONDS) return emptyList()
        val t0 = accel.millis.first()
        val n = ((accel.millis.last() - t0) / STEP_MILLIS).toInt() + 1
        val ax = resample(accel.millis, accel.x, t0, STEP_MILLIS, n)
        val ay = resample(accel.millis, accel.y, t0, STEP_MILLIS, n)
        val az = resample(accel.millis, accel.z, t0, STEP_MILLIS, n)
        val mag = magnitude(ax, ay, az)
        val vertical = vertical(ax, ay, az)
        val swing = if (gyro.size >= FS * MIN_SECONDS) swing(gyro, t0, n) else null

        val steps = findPeaks(mag, PEAK_MIN, (MIN_STEP_SECONDS * FS).toInt(), PEAK_PROMINENCE, FS)
            .filter { p -> pauses.none { (t0 + p * STEP_MILLIS).toLong() in it } }
            .map { p -> step(p, mag, vertical, swing, t0) }
        val withTimes = steps.zipWithNext { a, b -> b.copy(stepSeconds = (b.atMillis - a.atMillis) / 1000.0) }
        val all = listOfNotNull(steps.firstOrNull()) + withTimes
        // floor, not toLong: a step up to a minute before the start would round toward zero into minute 0.
        return all.groupBy { floor((it.atMillis - startMillis) / MINUTE_MILLIS).toLong() }
            .filterKeys { it >= 0 }
            .mapNotNull { (minute, inMinute) ->
                val from = startMillis + minute * MINUTE_MILLIS
                minute(Instant.ofEpochMilli(from), inMinute, tilt(ax, ay, az, t0, from))
            }
            .sortedBy { it.minuteStart }
    }

    /** The step-weighted means of [minutes]; null for none, or for minutes without a step. */
    fun summarize(minutes: List<DynamicsMinute>): DynamicsSummary? {
        if (minutes.sumOf { it.steps } <= 0) return null
        fun weighted(value: (DynamicsMinute) -> Double?): Double? {
            val known = minutes.mapNotNull { m -> value(m)?.let { it to m.steps } }
            val weight = known.sumOf { it.second }
            return if (weight == 0) null else known.sumOf { it.first * it.second } / weight
        }
        return DynamicsSummary(
            minutes = minutes.size,
            steps = minutes.sumOf { it.steps },
            cadenceSpm = weighted { it.cadenceSpm }!!,
            stepTimeCvPercent = weighted { it.stepTimeCvPercent }!!,
            contactMs = weighted { it.contactMs },
            flightMs = weighted { it.flightMs },
            impactG = weighted { it.impactG }!!,
            swingDeg = weighted { it.swingDeg },
            forearmTiltDeg = weighted { it.forearmTiltDeg },
            impactAsymmetryPercent = weighted { it.impactAsymmetryPercent },
            contactAsymmetryPercent = weighted { it.contactAsymmetryPercent },
        )
    }

    private data class Step(
        val atMillis: Double,
        val impactG: Double,
        val contactMs: Double?,
        val side: Int,
        val swingDeg: Double?,
        val stepSeconds: Double? = null,
    )

    private class Swing(val band: DoubleArray, val angle: DoubleArray)

    /** The specific force along gravity's direction, in m/s², low-passed. */
    private fun vertical(ax: DoubleArray, ay: DoubleArray, az: DoubleArray): DoubleArray {
        val gx = ax.lowPass(GRAVITY_HZ, FS.toDouble())
        val gy = ay.lowPass(GRAVITY_HZ, FS.toDouble())
        val gz = az.lowPass(GRAVITY_HZ, FS.toDouble())
        val v = DoubleArray(ax.size) {
            val norm = sqrt(gx[it] * gx[it] + gy[it] * gy[it] + gz[it] * gz[it])
            if (norm == 0.0) 0.0 else (ax[it] * gx[it] + ay[it] * gy[it] + az[it] * gz[it]) / norm
        }
        return v.lowPass(STANCE_HZ, FS.toDouble())
    }

    /**
     * The arm swing on the gyroscope axis that carries most of it: band-passed for the side of a
     * step, and integrated to an angle with only the drift taken out (high-passed at
     * [DRIFT_HZ]), so the range keeps its size.
     */
    private fun swing(gyro: MotionSeries, t0: Long, n: Int): Swing {
        val axes = listOf(gyro.x, gyro.y, gyro.z).map { resample(gyro.millis, it, t0, STEP_MILLIS, n) }
        val bands = axes.map { it.bandPass(SWING_LOW_HZ, SWING_HIGH_HZ, FS.toDouble()) }
        val main = bands.indices.maxBy { i -> bands[i].sumOf { abs(it) } }
        val rate = axes[main].highPass(DRIFT_HZ, FS.toDouble())
        val angle = DoubleArray(n)
        var sum = 0.0
        for (i in 0 until n) { sum += rate[i] / FS; angle[i] = sum }
        return Swing(bands[main], angle.highPass(DRIFT_HZ, FS.toDouble()))
    }

    private fun step(p: Int, mag: DoubleArray, vertical: DoubleArray, swing: Swing?, t0: Long): Step {
        val (offset, height) = refinePeak(mag, p)
        val on = crossing(vertical, p, -1)
        val off = crossing(vertical, p, +1)
        val contact = if (on != null && off != null) (off - on) * STEP_MILLIS else null
        val swingDeg = swing?.let { s ->
            val from = maxOf(0, p - SWING_HALF_WINDOW)
            val to = minOf(s.angle.size, p + SWING_HALF_WINDOW)
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (i in from until to) { lo = minOf(lo, s.angle[i]); hi = maxOf(hi, s.angle[i]) }
            Math.toDegrees(hi - lo)
        }
        return Step(
            atMillis = t0 + (p + offset) * STEP_MILLIS,
            impactG = height / G,
            contactMs = contact?.takeIf { it in CONTACT_MIN_MS..CONTACT_MAX_MS },
            side = if (swing == null) 0 else if (swing.band[p] >= 0) 1 else -1,
            swingDeg = swingDeg,
        )
    }

    /** Where [v] last crosses zero going from [p] in [direction], in fractional samples; null when it never does. */
    private fun crossing(v: DoubleArray, p: Int, direction: Int): Double? {
        if (v[p] <= 0) return null
        var j = p
        while (j in 1 until v.size - 1 && v[j] > 0 && abs(j - p) < CROSSING_LIMIT) j += direction
        if (v[j] > 0) return null
        val inside = j - direction
        return inside + direction * v[inside] / (v[inside] - v[j])
    }

    /** The forearm's angle from horizontal: the device y axis (along the forearm on a wrist) against gravity. */
    private fun tilt(ax: DoubleArray, ay: DoubleArray, az: DoubleArray, t0: Long, fromMillis: Long): Double? {
        val from = ((fromMillis - t0) / STEP_MILLIS).toInt().coerceAtLeast(0)
        val to = ((fromMillis + MINUTE_MILLIS - t0) / STEP_MILLIS).toInt().coerceAtMost(ax.size)
        if (to - from < FS * MIN_SECONDS) return null
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (i in from until to) { sx += ax[i]; sy += ay[i]; sz += az[i] }
        val norm = sqrt(sx * sx + sy * sy + sz * sz)
        if (norm == 0.0) return null
        return Math.toDegrees(asin((abs(sy) / norm).coerceAtMost(1.0)))
    }

    private fun minute(start: Instant, steps: List<Step>, tilt: Double?): DynamicsMinute? {
        if (steps.size < MIN_STEPS_PER_MINUTE) return null
        val times = steps.mapNotNull { it.stepSeconds }.filter { it in MIN_STEP_SECONDS..MAX_STEP_SECONDS }
        if (times.size < MIN_STEPS_PER_MINUTE / 2) return null
        val mean = times.average()
        val sd = sqrt(times.sumOf { (it - mean) * (it - mean) } / times.size)
        val contact = steps.mapNotNull { it.contactMs }.takeIf { it.size >= MIN_STEPS_PER_MINUTE / 2 }?.medianOrNull()
        // Contact and step time are estimated apart, so a long contact can pass a short step: no flight then, not a negative one.
        val flight = steps.mapNotNull { s -> s.contactMs?.let { c -> s.stepSeconds?.takeIf { it in MIN_STEP_SECONDS..MAX_STEP_SECONDS }?.let { (it * 1000 - c).coerceAtLeast(0.0) } } }
            .takeIf { contact != null && it.size >= MIN_STEPS_PER_MINUTE / 2 }?.medianOrNull()
        val left = steps.filter { it.side > 0 }
        val right = steps.filter { it.side < 0 }
        return DynamicsMinute(
            minuteStart = start,
            steps = steps.size,
            cadenceSpm = 60 / mean,
            stepTimeCvPercent = sd / mean * 100,
            contactMs = contact,
            flightMs = flight,
            impactG = steps.map { it.impactG }.medianOrNull()!!,
            swingDeg = steps.mapNotNull { it.swingDeg }.medianOrNull(),
            forearmTiltDeg = tilt,
            impactAsymmetryPercent = asymmetry(left.map { it.impactG }, right.map { it.impactG }),
            contactAsymmetryPercent = asymmetry(left.mapNotNull { it.contactMs }, right.mapNotNull { it.contactMs }),
        )
    }

    private fun asymmetry(a: List<Double>, b: List<Double>): Double? {
        if (a.size < MIN_STEPS_PER_SIDE || b.size < MIN_STEPS_PER_SIDE) return null
        val ma = a.medianOrNull()!!
        val mb = b.medianOrNull()!!
        return if (ma + mb == 0.0) null else 200 * abs(ma - mb) / (ma + mb)
    }

    /** The rate the samples are put on before filtering; the watch logs at it. */
    const val FS: Int = 50
    const val MIN_STEPS_PER_MINUTE: Int = 60
    private const val STEP_MILLIS = 1000.0 / FS
    private const val MINUTE_MILLIS = 60_000L
    private const val MIN_SECONDS = 10
    private const val G = 9.80665
    private const val PEAK_MIN = 22.0
    private const val PEAK_PROMINENCE = 12.0
    private const val MIN_STEP_SECONDS = 0.25
    private const val MAX_STEP_SECONDS = 0.6
    private const val GRAVITY_HZ = 0.3
    private const val STANCE_HZ = 8.0
    private const val SWING_LOW_HZ = 0.6
    private const val SWING_HIGH_HZ = 2.0
    private const val DRIFT_HZ = 0.3
    private const val SWING_HALF_WINDOW = 25
    private const val CROSSING_LIMIT = 25
    private const val CONTACT_MIN_MS = 120.0
    private const val CONTACT_MAX_MS = 400.0
    private const val MIN_STEPS_PER_SIDE = 20
}
