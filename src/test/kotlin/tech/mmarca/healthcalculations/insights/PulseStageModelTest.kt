package tech.mmarca.healthcalculations.insights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Holds the Kotlin to what the training computed: `pulse-stage-parity.csv` is a made-up night it scored. */
class PulseStageModelTest {

    private val rows = checkNotNull(javaClass.getResource("/pulse-stage-parity.csv")).readText().lines().drop(1).filter { it.isNotEmpty() }.map { it.split(',') }
    private val pulse = FloatArray(rows.size) { rows[it][0].toFloatOrNull() ?: Float.NaN }
    private val onset = rows.indexOfFirst { it[5].isNotEmpty() }
    private val end = rows.indexOfLast { it[5].isNotEmpty() } + 1

    @Test
    fun `the trees give the scores they gave in training`() {
        val scores = checkNotNull(PulseStageModel.scores(pulse, onset, end))

        for ((row, said) in scores.withIndex()) {
            for (c in said.indices) assertEquals("minute $row, class $c", rows[onset + row][c + 1].toDouble(), said[c], 1e-3)
        }
    }

    @Test
    fun `and the stages`() {
        val letters = mapOf("D" to EstimatedStage.DEEP, "L" to EstimatedStage.LIGHT, "R" to EstimatedStage.REM, "W" to EstimatedStage.AWAKE)

        assertEquals(rows.subList(onset, end).map { letters.getValue(it[5]) }, PulseStageModel.stages(pulse, onset, end))
    }

    @Test
    fun `beats per minute are nothing to it, only where they stand in the night`() {
        val quicker = FloatArray(pulse.size) { pulse[it] + 20f }

        assertEquals(PulseStageModel.stages(pulse, onset, end), PulseStageModel.stages(quicker, onset, end))
    }

    @Test
    fun `without a pulse there are no stages`() {
        assertNull(PulseStageModel.stages(FloatArray(300) { Float.NaN }, 0, 300))
    }
}
