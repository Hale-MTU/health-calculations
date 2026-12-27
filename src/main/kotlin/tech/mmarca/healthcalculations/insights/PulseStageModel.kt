package tech.mmarca.healthcalculations.insights

import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.sqrt

/**
 * The stages of a night from a pulse about once a minute and nothing else, by gradient-boosted trees
 * ([PulseStageTrees]). They read each minute's pulse, how it varies and drifts over 5 to 91 minutes
 * around it and how far into the night it is, every heart rate feature ranked within the night: "high
 * for this night", not beats per minute, which is what carries over to other people and devices.
 *
 * The approach, the ranked features and the way the trees are kept are datend3nker's
 * (health-calculations pull request 18). The features over an hour and more, the ones that look ahead
 * and back, and the training on a reading a minute are this model's.
 *
 * For heart rate and sleep stages see Walch and colleagues 2019, SLEEP 42(12), doi:10.1093/sleep/zsz180.
 * How well it does is in [PulseNight].
 */
internal object PulseStageModel {

    /** The trees' classes, in their order. */
    private val CLASSES = arrayOf(EstimatedStage.DEEP, EstimatedStage.LIGHT, EstimatedStage.REM, EstimatedStage.AWAKE)

    /** The minutes a class's probability is averaged over: a stage lasts longer than one. */
    private const val SMOOTH_MINUTES = 5

    private val trees by lazy { Trees.decode(PulseStageTrees.DATA) }

    /** The stage of each minute in `[onset, end)` of [pulse], a value a minute with NaN for none. Null without any. */
    fun stages(pulse: FloatArray, onset: Int, end: Int): List<EstimatedStage>? {
        val probabilities = scores(pulse, onset, end)?.map(::softmax) ?: return null
        val smoothed = CLASSES.indices.map { c -> Series(DoubleArray(end - onset) { probabilities[it][c] }).mean(SMOOTH_MINUTES) }
        return List(end - onset) { row -> CLASSES[CLASSES.indices.maxBy { smoothed[it][row] }] }
    }

    /** The trees' scores for each minute in `[onset, end)`, by class. */
    fun scores(pulse: FloatArray, onset: Int, end: Int): List<DoubleArray>? {
        require(onset in 0 until end && end <= pulse.size) { "the night must lie in the recording" }
        val columns = features(pulse, onset, end) ?: return null
        return List(end - onset) { row -> trees.scores { columns[it][row] } }
    }

    /** What the trees read, a column each, in the order [PulseStageTrees] lists. */
    private fun features(pulse: FloatArray, onset: Int, end: Int): List<DoubleArray>? {
        val beats = interpolated(pulse) ?: return null
        val x = Series(beats)
        val n = beats.size
        val mean = intArrayOf(5, 11, 21, 31, 61, 91).associateWith { x.mean(it) }
        val sd = intArrayOf(5, 11, 31).associateWith { x.deviation(it) }
        fun apart(a: Int, b: Int) = DoubleArray(n) { mean.getValue(a)[it] - mean.getValue(b)[it] }
        val jumps = Series(DoubleArray(n) { if (it == 0) 0.0 else abs(beats[it] - beats[it - 1]) })
        val lowest = x.lowest(11)
        val low = x.lowest(31)
        val high = x.highest(31)
        val columns = buildList {
            add(beats)
            for (width in intArrayOf(5, 11, 31)) {
                add(mean.getValue(width))
                add(sd.getValue(width))
            }
            val wave = apart(5, 21)
            add(wave)
            add(Series(wave).deviation(11))
            add(DoubleArray(n) { if (it < DRIFT_MINUTES) 0.0 else beats[it] - beats[it - DRIFT_MINUTES] })
            add(mean.getValue(61))
            add(apart(11, 61))
            add(apart(21, 91))
            for (width in intArrayOf(11, 21, 41)) add(jumps.mean(width))
            add(DoubleArray(n) { beats[it] - lowest[it] })
            add(DoubleArray(n) { high[it] - low[it] })
            add(DoubleArray(n) { if (it >= n - DRIFT_MINUTES) 0.0 else beats[it + DRIFT_MINUTES] - beats[it] })
            for (away in intArrayOf(5, 10, 20)) {
                for (series in listOf(sd.getValue(11), mean.getValue(11))) {
                    add(DoubleArray(n) { series[maxOf(it - away, 0)] })
                    add(DoubleArray(n) { series[minOf(it + away, n - 1)] })
                }
            }
        }
        val length = end - onset
        return columns.map { ranked(it, onset, end) } +
            listOf(DoubleArray(length) { it / MINUTES_PER_HOUR }, DoubleArray(length) { (length - it) / MINUTES_PER_HOUR })
    }

    /** [pulse] with the minutes that lack one on a line between their neighbours, the ends as the nearest. */
    private fun interpolated(pulse: FloatArray): DoubleArray? {
        val known = pulse.indices.filter { !pulse[it].isNaN() }
        if (known.isEmpty()) return null
        val out = DoubleArray(pulse.size) { pulse[if (it < known.first()) known.first() else known.last()].toDouble() }
        for ((a, b) in known.zipWithNext()) {
            for (i in a until b) out[i] = pulse[a] + (pulse[b].toDouble() - pulse[a]) * (i - a) / (b - a)
        }
        return out
    }

    /**
     * Where each value of `[onset, end)` ranks among them, from 0 to 1, equal ones alike. Rounded to six
     * decimals first, as in training: what is left over from a sum must not order equal values.
     */
    private fun ranked(values: DoubleArray, onset: Int, end: Int): DoubleArray {
        val night = DoubleArray(end - onset) { round(values[onset + it] * RANK_SCALE) }
        val order = night.indices.sortedBy { night[it] }
        val out = DoubleArray(night.size)
        var from = 0
        while (from < order.size) {
            var last = from
            while (last + 1 < order.size && night[order[last + 1]] == night[order[from]]) last++
            for (k in from..last) out[order[k]] = ((from + last) / 2.0 + 1.0) / night.size
            from = last + 1
        }
        return out
    }

    private fun softmax(scores: DoubleArray): DoubleArray {
        val most = scores.max()
        val parts = DoubleArray(scores.size) { exp(scores[it] - most) }
        val sum = parts.sum()
        return DoubleArray(parts.size) { parts[it] / sum }
    }

    /** A value a minute, and what is made of the minutes around each: a window centred on it, cut at the ends. */
    private class Series(private val values: DoubleArray) {
        fun mean(width: Int) = over(width) { from, to -> meanOf(from, to) }

        fun lowest(width: Int) = over(width) { from, to -> (from until to).minOf { values[it] } }

        fun highest(width: Int) = over(width) { from, to -> (from until to).maxOf { values[it] } }

        /** The standard deviation, with n - 1. */
        fun deviation(width: Int) = over(width) { from, to ->
            val mean = meanOf(from, to)
            if (to - from < 2) 0.0 else sqrt((from until to).sumOf { (values[it] - mean) * (values[it] - mean) } / (to - from - 1))
        }

        private fun meanOf(from: Int, to: Int) = (from until to).sumOf { values[it] } / (to - from)

        private fun over(width: Int, reduce: (Int, Int) -> Double) =
            DoubleArray(values.size) { reduce(maxOf(0, it - width / 2), minOf(values.size, it + width / 2 + 1)) }
    }

    /**
     * What each class starts from, then a tree a class in turn. A node is a leaf with its value, or asks
     * whether a feature is at most a threshold: yes is the next node, no the one [right] of its tree.
     */
    private class Trees(
        private val baseline: DoubleArray,
        private val roots: List<Int>,
        private val feature: IntArray,
        private val value: DoubleArray,
        private val right: IntArray,
    ) {
        fun scores(read: (Int) -> Double): DoubleArray {
            val scores = baseline.copyOf()
            for ((tree, root) in roots.withIndex()) {
                var node = root
                while (feature[node] != LEAF) node = if (read(feature[node]) <= value[node]) node + 1 else root + right[node]
                scores[tree % scores.size] += value[node]
            }
            return scores
        }

        companion object {
            private const val LEAF = 0xFF

            /** The baselines, then the nodes: a feature, its threshold and the right child, or [LEAF] and a value. */
            fun decode(data: String): Trees {
                val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(data))
                val baseline = DoubleArray(CLASSES.size) { buffer.float.toDouble() }
                val roots = mutableListOf<Int>()
                val feature = mutableListOf<Int>()
                val value = mutableListOf<Double>()
                val right = mutableListOf<Int>()
                while (buffer.hasRemaining()) {
                    roots += feature.size
                    var open = 1
                    while (open > 0) {
                        val kind = buffer.get().toInt() and 0xFF
                        feature += kind
                        value += buffer.float.toDouble()
                        right += if (kind == LEAF) 0 else buffer.get().toInt() and 0xFF
                        open += if (kind == LEAF) -1 else 1
                    }
                }
                return Trees(baseline, roots, feature.toIntArray(), value.toDoubleArray(), right.toIntArray())
            }
        }
    }

    private const val DRIFT_MINUTES = 10
    private const val MINUTES_PER_HOUR = 60.0
    private const val RANK_SCALE = 1e6
}
