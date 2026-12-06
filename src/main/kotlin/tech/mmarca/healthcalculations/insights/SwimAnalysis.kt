package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.signal.MovementRhythm

/** A swimming stroke, as a wrist sees it; [segmentType] is Health Connect's segment for it. */
enum class SwimStyle(val segmentType: Int) {
    FREESTYLE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_FREESTYLE),
    BREASTSTROKE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BREASTSTROKE),
    BACKSTROKE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BACKSTROKE),
    BUTTERFLY(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BUTTERFLY),
    ;

    companion object {
        /** The style of Health Connect's swimming segment [segmentType], null for any other segment. */
        fun ofSegmentType(segmentType: Int): SwimStyle? = entries.firstOrNull { it.segmentType == segmentType }
    }
}

/**
 * One length of a pool swim: when it began and ended, in seconds from the recording's start, its
 * stroke, and the strokes of the arm that wears the watch (a stroke cycle, as a watch counts them).
 */
data class SwimLength(
    val startSeconds: Double,
    val endSeconds: Double,
    val style: SwimStyle,
    val strokes: Int,
    /** Strokes a minute while swimming the length; by default its strokes over its time. */
    val strokeRate: Double = if (endSeconds > startSeconds) strokes * 60.0 / (endSeconds - startSeconds) else 0.0,
) {
    val seconds: Double get() = endSeconds - startSeconds

    /** Seconds plus strokes, the usual efficiency figure; lower is better at the same pool length. */
    val swolf: Int get() = (seconds + strokes).toInt()
}

/** A pool swim's lengths and its totals; [distanceMeters] only with a pool length. */
data class SwimSummary(
    val lengths: List<SwimLength>,
    val strokes: Int,
    val swimmingSeconds: Double,
    val distanceMeters: Double?,
    /** The style most of the swimming time was in, null without a length. */
    val mainStyle: SwimStyle?,
) {
    val meanSwolf: Double? get() = lengths.takeIf { it.isNotEmpty() }?.map { it.swolf }?.average()

    companion object {
        /**
         * The totals of [lengths], whoever found them: the watch after the swim, or the phone from the
         * lengths the watch sent, so both give the same figures. The distance needs [poolLengthMeters].
         */
        fun of(lengths: List<SwimLength>, poolLengthMeters: Double? = null): SwimSummary = SwimSummary(
            lengths = lengths,
            strokes = lengths.sumOf { it.strokes },
            swimmingSeconds = lengths.sumOf { it.seconds },
            distanceMeters = poolLengthMeters?.let { it * lengths.size },
            mainStyle = lengths.groupBy { it.style }.maxByOrNull { (_, l) -> l.sumOf { it.seconds } }?.key,
        )
    }
}

/**
 * A pool swim from the wrist's accelerometer at [MovementRhythm.HZ], in g.
 *
 * Lengths: a length is a stretch of strokes; the push-off and the turn's glide leave the wrist
 * nearly still, so the magnitude's standard deviation over [WINDOW_SECONDS] falls below
 * [STROKING_SD_G]. Stretches apart by less than [MAX_GAP_SECONDS] are one; a stretch shorter than
 * [MIN_LENGTH_SECONDS] is no length. Strokes: the length's time over the median stroke period of
 * its ten-second windows ([MovementRhythm]'s autocorrelation). Style: each window by the wrist's
 * mean gravity direction and how hard it moves (freestyle and butterfly hold the forearm along
 * x, backstroke along y, breaststroke facing up along z; butterfly moves it hardest), the length
 * by most of its windows; which wrist wears the watch flips x and y, so their size counts, not
 * their sign.
 *
 * App heuristic: the thresholds were set on the smartwatch recordings of Brunner and colleagues
 * (ISWC 2019, 40 swimmers, 206 sessions, resampled to 25 Hz). Lengths: 964 found for 993 swum,
 * the count exact in 66 % of the sessions and within one in 88 %. Style, per length found:
 * freestyle 498 of 580, breaststroke 51 of 65, backstroke 184 of 197, butterfly 82 of 94; a hard
 * freestyle passes for butterfly most often. The strokes could not be checked: the recordings do
 * not count them. Pure.
 */
object SwimAnalysis {

    const val WINDOW_SECONDS: Double = 1.5
    const val STROKING_SD_G: Double = 0.35
    const val MAX_GAP_SECONDS: Double = 1.0
    const val MIN_LENGTH_SECONDS: Double = 12.0

    /** The style rules' bounds: the share of gravity on an axis, and the magnitude's spread in g. */
    const val BREASTSTROKE_MIN_GZ: Double = 0.45
    const val BACKSTROKE_MIN_GY: Double = 0.4
    const val BUTTERFLY_MIN_SD_G: Double = 0.8

    private const val STEP = MovementRhythm.HZ / 5
    private const val STYLE_WINDOW = 10 * MovementRhythm.HZ

    fun analyse(x: DoubleArray, y: DoubleArray, z: DoubleArray, poolLengthMeters: Double? = null): SwimSummary {
        val n = minOf(x.size, y.size, z.size)
        val magnitude = DoubleArray(n) { sqrt(x[it] * x[it] + y[it] * y[it] + z[it] * z[it]) }
        val lengths = stretches(magnitude).map { (from, to) -> length(x, y, z, magnitude, from, to) }
        return SwimSummary.of(lengths, poolLengthMeters)
    }

    /** The stretches of strokes, as reading indices [from, to). */
    private fun stretches(magnitude: DoubleArray): List<Pair<Int, Int>> {
        val k = (WINDOW_SECONDS * MovementRhythm.HZ).toInt()
        if (magnitude.size < k) return emptyList()
        val sum = DoubleArray(magnitude.size + 1)
        val squares = DoubleArray(magnitude.size + 1)
        for (i in magnitude.indices) {
            sum[i + 1] = sum[i] + magnitude[i]
            squares[i + 1] = squares[i] + magnitude[i] * magnitude[i]
        }
        val runs = ArrayList<IntArray>()
        var i = 0
        while (i + k <= magnitude.size) {
            val mean = (sum[i + k] - sum[i]) / k
            val sd = sqrt(maxOf((squares[i + k] - squares[i]) / k - mean * mean, 0.0))
            if (sd >= STROKING_SD_G) {
                val last = runs.lastOrNull()
                if (last != null && (i - last[1]) < MAX_GAP_SECONDS * MovementRhythm.HZ) last[1] = i + STEP else runs += intArrayOf(i, i + STEP)
            }
            i += STEP
        }
        return runs.filter { (it[1] - it[0]) >= MIN_LENGTH_SECONDS * MovementRhythm.HZ }
            .map { it[0] to minOf(it[1] + k, magnitude.size) }
    }

    private fun length(x: DoubleArray, y: DoubleArray, z: DoubleArray, magnitude: DoubleArray, from: Int, to: Int): SwimLength {
        val periods = ArrayList<Double>()
        val votes = HashMap<SwimStyle, Int>()
        var start = from
        while (start + STYLE_WINDOW <= to) {
            periods += MovementRhythm.windowRhythm(magnitude, start, STYLE_WINDOW).second
            val style = styleOf(x, y, z, magnitude, start, start + STYLE_WINDOW)
            votes[style] = (votes[style] ?: 0) + 1
            start += STYLE_WINDOW / 2
        }
        if (periods.isEmpty()) {
            periods += MovementRhythm.windowRhythm(magnitude, from, to - from).second
            votes[styleOf(x, y, z, magnitude, from, to)] = 1
        }
        val period = periods.sorted()[periods.size / 2]
        val seconds = (to - from).toDouble() / MovementRhythm.HZ
        return SwimLength(
            startSeconds = from.toDouble() / MovementRhythm.HZ,
            endSeconds = to.toDouble() / MovementRhythm.HZ,
            style = votes.maxBy { it.value }.key,
            strokes = (seconds / period).toInt(),
            strokeRate = 60.0 / period,
        )
    }

    private fun styleOf(x: DoubleArray, y: DoubleArray, z: DoubleArray, magnitude: DoubleArray, from: Int, to: Int): SwimStyle {
        val count = to - from
        var gx = 0.0
        var gy = 0.0
        var gz = 0.0
        for (i in from until to) {
            gx += x[i]
            gy += y[i]
            gz += z[i]
        }
        val norm = sqrt(gx * gx + gy * gy + gz * gz) + 1e-9
        val ax = abs(gx) / norm
        val ay = abs(gy) / norm
        val az = gz / norm
        val mean = (from until to).sumOf { magnitude[it] } / count
        val sd = sqrt((from until to).sumOf { (magnitude[it] - mean) * (magnitude[it] - mean) } / count)
        return when {
            az >= BREASTSTROKE_MIN_GZ && az > ax -> SwimStyle.BREASTSTROKE
            ay >= BACKSTROKE_MIN_GY && ay > ax -> SwimStyle.BACKSTROKE
            sd >= BUTTERFLY_MIN_SD_G -> SwimStyle.BUTTERFLY
            else -> SwimStyle.FREESTYLE
        }
    }
}
