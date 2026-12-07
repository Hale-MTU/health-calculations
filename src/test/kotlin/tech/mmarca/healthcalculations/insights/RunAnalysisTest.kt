package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunAnalysisTest {

    private val start = Instant.parse("2026-11-29T10:00:00Z")

    /** [count] whole kilometres, kilometre i in `seconds[i]`, 150 bpm rising by [driftBpm] a kilometre. */
    private fun run(seconds: List<Long>, bpm: Double = 150.0, driftBpm: Double = 0.0, climb: Double = 0.0): ActivitySplits {
        var at = start
        return ActivitySplits(
            SplitSource.ROUTE,
            seconds.mapIndexed { i, s ->
                val split = ActivitySplit(
                    index = i + 1, distanceMeters = 1000.0, elapsedMs = s * 1000, startTime = at, endTime = at.plusSeconds(s),
                    isPartial = false, averageHeartRateBpm = bpm + driftBpm * i, elevationGainMeters = climb, elevationLossMeters = 0.0,
                )
                at = at.plusSeconds(s)
                split
            },
        )
    }

    /** A steady [cadence] a minute over [minutes] from the start. */
    private fun steps(minutes: Int, cadence: Int) = List(minutes) { StepsInMinute(start.plusSeconds(60L * it), cadence) }

    @Test
    fun `cadence and stride come from the step minutes over the split`() {
        val analysis = RunAnalyzer.analyze(run(List(3) { 300L }), steps(15, 170), weightKg = null)!!

        // 300 s = 5 minutes at 170 a minute = 850 steps over 1000 m.
        assertEquals(170.0, analysis.splits[0].cadenceStepsPerMinute!!, 0.5)
        assertEquals(1000.0 / 850, analysis.splits[0].strideLengthMeters!!, 0.01)
        assertEquals(170.0, analysis.averageCadenceStepsPerMinute!!, 0.5)
        assertNull(analysis.averagePowerWatts)
    }

    @Test
    fun `a split without step minutes has no cadence`() {
        val analysis = RunAnalyzer.analyze(run(listOf(300L, 300L)), steps = emptyList(), weightKg = 70.0)!!

        assertNull(analysis.splits[0].cadenceStepsPerMinute)
        assertNull(analysis.splits[0].strideLengthMeters)
        assertNull(analysis.averageCadenceStepsPerMinute)
    }

    @Test
    fun `a split whose step minutes have a gap has no cadence rather than a slow one`() {
        // Minutes 2 and 3 of the first split did not reach the phone: 3 of its 5 minutes are covered.
        val gappy = steps(15, 170).filterIndexed { i, _ -> i != 2 && i != 3 }
        val analysis = RunAnalyzer.analyze(run(List(3) { 300L }), gappy, weightKg = null)!!

        assertNull(analysis.splits[0].cadenceStepsPerMinute)
        assertNull(analysis.splits[0].strideLengthMeters)
        assertEquals(170.0, analysis.splits[1].cadenceStepsPerMinute!!, 0.5)
        assertEquals(170.0, analysis.averageCadenceStepsPerMinute!!, 0.5)
    }

    @Test
    fun `without altitudes there is no grade adjusted pace, and the decoupling reads the pace`() {
        val flat = run(List(6) { 300L }, driftBpm = 3.0)
        val noAltitude = flat.copy(splits = flat.splits.map { it.copy(elevationGainMeters = null, elevationLossMeters = null) })

        val analysis = RunAnalyzer.analyze(noAltitude, emptyList(), null)!!

        assertNull(analysis.splits[0].gradeAdjustedPaceSecondsPerKilometer)
        assertEquals(RunAnalyzer.analyze(flat, emptyList(), null)!!.aerobicDecouplingPercent!!, analysis.aerobicDecouplingPercent!!, 1e-9)
    }

    @Test
    fun `a climb costs power and the grade adjusted pace is faster than the pace`() {
        val flat = RunAnalyzer.analyze(run(List(4) { 300L }), emptyList(), 70.0)!!
        val hill = RunAnalyzer.analyze(run(List(4) { 300L }, climb = 50.0), emptyList(), 70.0)!!

        assertTrue(hill.averagePowerWatts!! > flat.averagePowerWatts!!)
        assertTrue(hill.splits[0].gradeAdjustedPaceSecondsPerKilometer!! < 300.0)
        assertEquals(5.0, hill.splits[0].gradePercent!!, 0.01)
        // 70 kg at 3.33 m/s on the flat: 25% of 3.6 J/kg/m, about 210 W.
        assertEquals(210.0, flat.averagePowerWatts!!, 5.0)
    }

    @Test
    fun `the best split and the half difference`() {
        val analysis = RunAnalyzer.analyze(run(listOf(310L, 305L, 295L, 290L)), emptyList(), null)!!

        assertEquals(4, analysis.bestSplitIndex)
        // First half 307.5 s/km, second half 292.5: a negative split of 15 s/km.
        assertEquals(-15.0, analysis.secondHalfPaceDeltaSecondsPerKilometer!!, 0.01)
    }

    @Test
    fun `a heart rate that climbs at the same pace shows as decoupling`() {
        val steady = RunAnalyzer.analyze(run(List(6) { 300L }), emptyList(), null)!!
        val drifting = RunAnalyzer.analyze(run(List(6) { 300L }, driftBpm = 3.0), emptyList(), null)!!

        assertEquals(0.0, steady.aerobicDecouplingPercent!!, 0.01)
        assertTrue("${drifting.aerobicDecouplingPercent}", drifting.aerobicDecouplingPercent!! in 5.0..15.0)
    }

    @Test
    fun `a half with most of its heart rate missing gives no decoupling`() {
        fun withoutHeartRate(splits: ActivitySplits, missing: Set<Int>) =
            ActivitySplits(splits.source, splits.splits.mapIndexed { i, s -> if (i in missing) s.copy(averageHeartRateBpm = null) else s })
        val six = run(List(6) { 300L }, driftBpm = 3.0)

        // Halves of three: two of three with a heart rate is a majority, one of three is not.
        val oneMissing = RunAnalyzer.analyze(withoutHeartRate(six, setOf(4)), emptyList(), null)!!
        val twoMissing = RunAnalyzer.analyze(withoutHeartRate(six, setOf(3, 4)), emptyList(), null)!!

        assertNotNull(oneMissing.aerobicDecouplingPercent)
        assertNull(twoMissing.aerobicDecouplingPercent)
    }

    @Test
    fun `fewer than four whole splits give no halves`() {
        val analysis = RunAnalyzer.analyze(run(listOf(300L, 300L, 300L)), emptyList(), null)!!

        assertNull(analysis.secondHalfPaceDeltaSecondsPerKilometer)
        assertNull(analysis.aerobicDecouplingPercent)
        assertNotNull(analysis.bestSplitIndex)
    }

    @Test
    fun `no splits give no analysis`() {
        assertNull(RunAnalyzer.analyze(ActivitySplits.none(), emptyList(), 70.0))
    }
}
