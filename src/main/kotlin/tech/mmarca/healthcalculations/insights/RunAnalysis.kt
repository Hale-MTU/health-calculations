package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A run read from what the watch and the route give: the splits' pace and heart rate ([ActivitySplits]),
 * the steps of the watch's step minutes, the wearer's weight. No sensor is added for it; every figure
 * here is a calculation, and the two that rest on a model say so ([RunSplitAnalysis.powerWatts] is an
 * estimate of the effort on that grade, not a measurement as a power meter makes it).
 *
 * Both rest on the metabolic cost of running ([RunAnalyzer.runningCost]); a walk's gait follows its own
 * curve, about half as high on the flat, so for a walk or a hike the caller passes no weight (no power).
 * The grade adjusted pace keeps the running curve for every sport; the decoupling, a ratio of two halves
 * on the same curve, is no less fair for it. "Stride" is the distance a step covers, as watches name it.
 *
 * Ground contact time and vertical oscillation need the accelerometer's raw readings during the run,
 * which the watch does not keep; they are not here.
 */

/** The steps the watch counted in the minute that starts at [minuteStart]. */
data class StepsInMinute(val minuteStart: Instant, val steps: Int)

data class RunSplitAnalysis(
    val index: Int,
    val paceSecondsPerKilometer: Double?,
    val averageHeartRateBpm: Double?,
    /** Steps a minute while moving, or null with no step minutes over the split. */
    val cadenceStepsPerMinute: Double?,
    /** Metres a step, or null without steps. */
    val strideLengthMeters: Double?,
    /** Net climb over the split's distance, in percent; null without altitude data. */
    val gradePercent: Double?,
    /** The pace the same effort would give on the flat (Minetti and colleagues 2002), s/km. */
    val gradeAdjustedPaceSecondsPerKilometer: Double?,
    /** Estimated mechanical power, W; null without the wearer's weight or a pace. */
    val powerWatts: Double?,
)

data class RunAnalysis(
    val splits: List<RunSplitAnalysis>,
    /** Index of the fastest whole split. */
    val bestSplitIndex: Int?,
    /** Pace of the second half minus the first, s/km: negative is a negative split. Needs four whole splits. */
    val secondHalfPaceDeltaSecondsPerKilometer: Double?,
    /** The spread of the whole splits' speeds, in percent of their mean (the coefficient of variation). */
    val paceVariationPercent: Double?,
    /**
     * How far the heart rate rose against the pace over the run: the fall of speed per heartbeat
     * from the first half to the second, in percent (Friel's aerobic decoupling, on the grade-adjusted speed).
     * Under 5 is a steady effort. Needs four whole splits with a heart rate.
     */
    val aerobicDecouplingPercent: Double?,
    val averageCadenceStepsPerMinute: Double?,
    val averageStrideLengthMeters: Double?,
    val averagePowerWatts: Double?,
)

object RunAnalyzer {

    /** Minetti and colleagues (J Appl Physiol 2002): the metabolic cost of running, J/kg/m, on a grade as a fraction. */
    internal fun runningCost(grade: Double): Double {
        val g = grade.coerceIn(-0.45, 0.45)
        return 155.4 * g.pow(5) - 30.4 * g.pow(4) - 43.3 * g.pow(3) + 46.3 * g.pow(2) + 19.5 * g + 3.6
    }

    /** The share of the metabolic cost that becomes mechanical work, as in the usual 25% of muscle efficiency. */
    private const val EFFICIENCY = 0.25

    private const val MIN_WHOLE_SPLITS_FOR_HALVES = 4

    fun analyze(splits: ActivitySplits, steps: List<StepsInMinute>, weightKg: Double?): RunAnalysis? {
        val rows = splits.splits
        if (rows.isEmpty()) return null
        val perSplit = rows.map { analyzeSplit(it, steps, weightKg) }
        val whole = rows.indices.filter { !rows[it].isPartial && perSplit[it].paceSecondsPerKilometer != null }
        val best = whole.minByOrNull { perSplit[it].paceSecondsPerKilometer!! }?.let { perSplit[it].index }
        val halves = if (whole.size >= MIN_WHOLE_SPLITS_FOR_HALVES) whole.chunkedHalves() else null
        return RunAnalysis(
            splits = perSplit,
            bestSplitIndex = best,
            secondHalfPaceDeltaSecondsPerKilometer = halves?.let { (a, b) -> halfPace(rows, b) - halfPace(rows, a) },
            paceVariationPercent = variation(whole.map { 1000.0 / perSplit[it].paceSecondsPerKilometer!! }),
            aerobicDecouplingPercent = halves?.let { (a, b) -> decoupling(rows, perSplit, a, b) },
            averageCadenceStepsPerMinute = weighted(rows, perSplit) { it.cadenceStepsPerMinute },
            averageStrideLengthMeters = weighted(rows, perSplit) { it.strideLengthMeters },
            averagePowerWatts = weighted(rows, perSplit) { it.powerWatts },
        )
    }

    private fun analyzeSplit(split: ActivitySplit, steps: List<StepsInMinute>, weightKg: Double?): RunSplitAnalysis {
        val pace = split.paceSecondsPerUnit(1000.0)
        val movingMinutes = split.elapsedMs / 60_000.0
        val counted = stepsIn(steps, split.startTime, split.endTime)
        val cadence = counted?.takeIf { movingMinutes > 0 }?.let { it / movingMinutes }
        val stride = counted?.takeIf { it > 0 && split.distanceMeters > 0 }?.let { split.distanceMeters / it }
        val gain = split.elevationGainMeters
        val loss = split.elevationLossMeters
        val grade = if (gain != null && loss != null && split.distanceMeters > 0) (gain - loss) / split.distanceMeters else null
        val speed = pace?.let { 1000.0 / it }
        val cost = grade?.let { runningCost(it) }
        val flatPace = if (pace != null && cost != null) pace * runningCost(0.0) / cost else null
        val power = if (weightKg != null && speed != null) EFFICIENCY * (cost ?: runningCost(0.0)) * weightKg * speed else null
        return RunSplitAnalysis(
            index = split.index,
            paceSecondsPerKilometer = pace,
            averageHeartRateBpm = split.averageHeartRateBpm,
            cadenceStepsPerMinute = cadence,
            strideLengthMeters = stride,
            gradePercent = grade?.let { it * 100 },
            gradeAdjustedPaceSecondsPerKilometer = flatPace ?: pace,
            powerWatts = power,
        )
    }

    /** The steps in [from, to): each minute counts by its overlap; null when no minute overlaps. */
    private fun stepsIn(steps: List<StepsInMinute>, from: Instant, to: Instant): Double? {
        var total = 0.0
        var seen = false
        for (minute in steps) {
            val start = minute.minuteStart.toEpochMilli()
            val overlap = min(to.toEpochMilli(), start + 60_000) - max(from.toEpochMilli(), start)
            if (overlap <= 0) continue
            seen = true
            total += minute.steps * (overlap / 60_000.0)
        }
        return total.takeIf { seen }
    }

    private fun List<Int>.chunkedHalves(): Pair<List<Int>, List<Int>> = take(size / 2) to takeLast(size / 2)

    private fun halfPace(rows: List<ActivitySplit>, indices: List<Int>): Double =
        indices.sumOf { rows[it].elapsedMs } / 1000.0 / (indices.sumOf { rows[it].distanceMeters } / 1000.0)

    private fun decoupling(rows: List<ActivitySplit>, analysis: List<RunSplitAnalysis>, first: List<Int>, second: List<Int>): Double? {
        fun efficiency(indices: List<Int>): Double? {
            val usable = indices.filter { analysis[it].averageHeartRateBpm != null && analysis[it].gradeAdjustedPaceSecondsPerKilometer != null }
            if (usable.size < indices.size / 2 + 1) return null
            val speed = usable.sumOf { 1000.0 / analysis[it].gradeAdjustedPaceSecondsPerKilometer!! } / usable.size
            val bpm = usable.sumOf { analysis[it].averageHeartRateBpm!! } / usable.size
            return speed / bpm
        }
        val a = efficiency(first) ?: return null
        val b = efficiency(second) ?: return null
        return (a - b) / a * 100
    }

    private fun variation(speeds: List<Double>): Double? {
        if (speeds.size < 3) return null
        val mean = speeds.average()
        return sqrt(speeds.sumOf { (it - mean).pow(2) } / speeds.size) / mean * 100
    }

    /** The mean of a figure over the splits that have it, weighted by their moving time. */
    private fun weighted(rows: List<ActivitySplit>, analysis: List<RunSplitAnalysis>, figure: (RunSplitAnalysis) -> Double?): Double? {
        var sum = 0.0
        var weight = 0.0
        for (i in rows.indices) {
            val value = figure(analysis[i]) ?: continue
            sum += value * rows[i].elapsedMs
            weight += rows[i].elapsedMs
        }
        return if (weight > 0) sum / weight else null
    }
}
