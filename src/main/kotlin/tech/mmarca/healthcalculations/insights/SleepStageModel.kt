package tech.mmarca.healthcalculations.insights

import java.nio.ByteBuffer
import java.util.Base64
import tech.mmarca.healthcalculations.model.SleepMinuteKind

/**
 * The stages of a night from gradient-boosted trees, in place of [SleepStageEstimator]'s rules.
 * The night's onset and end and the wear state are settled before; the trees decide, per worn
 * minute of the night, deep, light, REM or awake, and so how much of it was sleep.
 *
 * Trained on polysomnography-labelled nights (sleep-accel: Walch et al. 2019, SLEEP 42(12),
 * doi:10.1093/sleep/zsz180; each model's file names all its sets) whose
 * raw acceleration ran through the watch's own minute aggregation. Three models:
 * - [SleepStageTreesMotion]: movement, arm angle and heart rate, for a night with movement.
 * - [SleepStageTreesHeart]: heart rate alone, for a night without it.
 * - [SleepStageTreesCount]: one movement count and one pulse a minute, for a Garmin that leaves the stages to
 *   Garmin's servers. Its count is not in our unit, so the movement is ranked within the night as well.
 * Each heart rate feature is ranked within the night, so the trees read "high for this night",
 * not a pulse in beats per minute: that is what carries a model across people and devices.
 * On the 31 sleep-accel nights, each by trees that had not seen the person, the stages [WearSleepEstimator]
 * gives with them reach a Cohen's kappa of 0.42 with movement and heart rate, against 0.31 with the rules.
 * How they are trained and tested is in Hale-MTU/sleep-models.
 * The thresholds below (when a night counts as having movement or a pulse) are app heuristics.
 */
object SleepStageModel {

    /** At least this share of the night's worn minutes with accelerometer samples picks the movement model. App heuristic. */
    private const val MOTION_SHARE = 0.5

    /** Fewer worn minutes with a pulse than this share leaves the night to the rules. App heuristic. */
    private const val PULSE_SHARE = 0.3

    private val motion by lazy { Trees.decode(SleepStageTreesMotion.DATA) }
    private val heart by lazy { Trees.decode(SleepStageTreesHeart.DATA) }
    private val count by lazy { Trees.decode(SleepStageTreesCount.DATA) }

    /**
     * The stage of each minute in `[onset, end)` of [grid]; a minute that is not [known] (not worn)
     * stays [EstimatedStage.UNKNOWN]. Null when the night has too little heart rate for the trees.
     */
    fun stages(grid: WearMinuteGrid, onset: Int, end: Int, known: BooleanArray): Array<EstimatedStage>? {
        require(end > onset && known.size == end - onset) { "known must cover the night" }
        val worn = known.count { it }
        if (worn == 0) return null
        var pulsed = 0
        var moved = 0
        for (offset in known.indices) {
            if (!known[offset]) continue
            if (grid.hasPulse(onset + offset)) pulsed++
            if (grid.sampleCount[onset + offset] > 0) moved++
        }
        if (pulsed < PULSE_SHARE * worn) return null
        val features = SleepStageFeatures.of(
            SleepStageFeatures.Input(
                movement = grid.movement,
                heartRate = grid.heartRate,
                heartRateSd = grid.heartRateSd,
                zAngleDelta = grid.zAngleDelta,
                zAngleMin = grid.zAngleMin,
                zAngleMax = grid.zAngleMax,
            ),
            onset,
            end,
            known,
        )
        return classify(features, known, if (moved >= MOTION_SHARE * worn) Model.MOTION else Model.HEART)
    }

    /**
     * The same for a watch that gives one movement count and one pulse a minute. A minute the watch itself
     * called awake stays awake, and is to the minutes around it as much movement as the night's most.
     */
    internal fun stages(grid: MinuteGrid, onset: Int, end: Int): Array<EstimatedStage>? {
        require(end > onset) { "the night is empty" }
        val known = BooleanArray(end - onset) { grid.kinds[onset + it] != SleepMinuteKind.UNMEASURABLE }
        val worn = known.count { it }
        val pulsed = known.indices.count { known[it] && !grid.heartRate[onset + it].isNaN() }
        if (worn == 0 || pulsed < PULSE_SHARE * worn) return null
        val most = (onset until end).maxOf { grid.movement[it] }
        val none = FloatArray(grid.size) { Float.NaN }
        val movement = FloatArray(grid.size) { if (grid.kinds[it] == SleepMinuteKind.AWAKE) most else grid.movement[it] }
        val input = SleepStageFeatures.Input(movement, grid.heartRate, none, none, none, none)
        val stages = classify(SleepStageFeatures.of(input, onset, end, known, rankMovement = true), known, Model.COUNT)
        for (offset in stages.indices) if (grid.kinds[onset + offset] == SleepMinuteKind.AWAKE) stages[offset] = EstimatedStage.AWAKE
        return stages
    }

    internal enum class Model(val columns: List<String>) {
        MOTION(SleepStageFeatures.MOTION_COLUMNS),
        HEART(SleepStageFeatures.HEART_COLUMNS),
        COUNT(SleepStageFeatures.COUNT_COLUMNS),
    }

    private fun treesOf(model: Model) = when (model) {
        Model.MOTION -> motion
        Model.HEART -> heart
        Model.COUNT -> count
    }

    /** Per-minute stages from [features] (rows `[0, end - onset)`) by [model]'s trees. */
    internal fun classify(features: SleepStageFeatures, known: BooleanArray, model: Model): Array<EstimatedStage> {
        val trees = treesOf(model)
        val columns = model.columns
        val row = DoubleArray(columns.size)
        return Array(known.size) { offset ->
            if (!known[offset]) return@Array EstimatedStage.UNKNOWN
            for (i in columns.indices) row[i] = features.value(columns[i], offset)
            CLASSES[argmax(trees.raw(row))]
        }
    }

    /** The trees' raw scores for one row, for the parity test. */
    internal fun raw(features: SleepStageFeatures, offset: Int, model: Model): DoubleArray {
        val row = DoubleArray(model.columns.size) { features.value(model.columns[it], offset) }
        return treesOf(model).raw(row)
    }

    private fun argmax(values: DoubleArray): Int {
        var best = 0
        for (i in 1 until values.size) if (values[i] > values[best]) best = i
        return best
    }

    /** The classes in the trees' order. */
    private val CLASSES = arrayOf(EstimatedStage.DEEP, EstimatedStage.LIGHT, EstimatedStage.REM, EstimatedStage.AWAKE)

    /**
     * The decoded trees: per class a baseline, then rounds of one tree per class. A node is inner
     * (a feature, a threshold, where a missing value goes, the right child; the left child is the
     * next node) or a leaf (a value), as scikit-learn's HistGradientBoostingClassifier keeps them.
     */
    private class Trees(
        private val classes: Int,
        private val baseline: DoubleArray,
        private val roots: IntArray,
        private val feature: IntArray,
        private val missingLeft: BooleanArray,
        private val value: DoubleArray,
        private val right: IntArray,
    ) {
        fun raw(row: DoubleArray): DoubleArray {
            val scores = baseline.copyOf()
            for ((tree, root) in roots.withIndex()) {
                var node = root
                while (feature[node] >= 0) {
                    val x = row[feature[node]]
                    val left = if (x.isNaN()) missingLeft[node] else x <= value[node]
                    node = if (left) node + 1 else root + right[node]
                }
                scores[tree % classes] += value[node]
            }
            return scores
        }

        companion object {
            private const val LEAF = 0xFF

            fun decode(data: String): Trees {
                val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(data))
                val classes = buffer.get().toInt() and 0xFF
                val rounds = buffer.short.toInt() and 0xFFFF
                buffer.get() // feature count, checked by the parity test
                val baseline = DoubleArray(classes) { buffer.double }
                val roots = IntArray(rounds * classes)
                val feature = ArrayList<Int>()
                val missingLeft = ArrayList<Boolean>()
                val value = ArrayList<Double>()
                val right = ArrayList<Int>()
                for (tree in roots.indices) {
                    roots[tree] = feature.size
                    var open = 1 // nodes of this tree still to read: a tree is complete when none are
                    while (open > 0) {
                        val kind = buffer.get().toInt() and 0xFF
                        open--
                        if (kind == LEAF) {
                            feature += -1
                            missingLeft += false
                            value += buffer.double
                            right += 0
                        } else {
                            feature += kind
                            missingLeft += buffer.get().toInt() != 0
                            value += buffer.double
                            right += buffer.short.toInt() and 0xFFFF
                            open += 2
                        }
                    }
                }
                return Trees(
                    classes,
                    baseline,
                    roots,
                    feature.toIntArray(),
                    missingLeft.toBooleanArray(),
                    value.toDoubleArray(),
                    right.toIntArray(),
                )
            }
        }
    }
}
