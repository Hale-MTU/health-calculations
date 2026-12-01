package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.minutes
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.table
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.worn
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearMinuteFlags
import tech.mmarca.healthcalculations.model.WearSleepMinute

class SptWindowDetectorTest {

    private val start: Instant = Instant.parse("2026-10-07T20:30:00Z")

    private fun detect(rows: List<WearSleepMinute>, config: SptWindowDetector.Config = SptWindowDetector.Config()): SptWindowDetector.SptWindow? {
        val grid = WearMinuteGrid.of(rows)!!
        return SptWindowDetector.detect(grid, WearStateDetector.detect(grid), config)
    }

    @Test
    fun `the still stretch of a worn night is the window`() {
        val window = detect(WearSleepFixtures.wornNight(start))

        assertNotNull(window)
        window!!
        // Thirty restless minutes, 450 still ones, an hour of restlessness: the window covers the still ones.
        assertTrue("onset ${window.onset}", window.onset in 25..40)
        assertTrue("end ${window.end}", window.end in 460..485)
    }

    @Test
    fun `a short restless break inside the night is merged, a long one is not`() {
        val short = minutes(start, 600) { index, time ->
            if (index in 30 until 270 || index in 300 until 540) worn(time, 0f, 52f) else worn(time, 9f, 66f)
        }
        val long = minutes(start, 600) { index, time ->
            if (index in 30 until 240 || index in 330 until 540) worn(time, 0f, 52f) else worn(time, 9f, 66f)
        }

        val merged = SptWindowDetector.angleWindow(WearMinuteGrid.of(short)!!, WearStateDetector.detect(WearMinuteGrid.of(short)!!), SptWindowDetector.Config())
        val split = SptWindowDetector.angleWindow(WearMinuteGrid.of(long)!!, WearStateDetector.detect(WearMinuteGrid.of(long)!!), SptWindowDetector.Config())

        assertEquals(30..539, merged)
        // Two blocks of the same length: the earlier one wins.
        assertEquals(30..239, split)
    }

    @Test
    fun `a charger gap breaks the window even when short`() {
        val rows = minutes(start, 600) { index, time ->
            when (index) {
                in 30 until 270 -> worn(time, 0f, 52f)
                in 270 until 290 -> table(time, charging = true)
                in 290 until 540 -> worn(time, 0f, 52f)
                else -> worn(time, 9f, 66f)
            }
        }

        val window = detect(rows)

        assertNotNull(window)
        assertEquals(290, window!!.onset)
    }

    @Test
    fun `without a pulse the angle alone finds the window`() {
        val rows = minutes(start, 600) { index, time ->
            val movement = if (index in 30 until 540) 0f else 9f
            worn(time, movement, 0f, flags = 0).copy(heartRate = null, heartRateSamples = 0, heartRateSd = null)
        }

        val window = detect(rows)

        assertEquals(SptWindowDetector.Source.ANGLE, window?.source)
    }

    @Test
    fun `the heart rate tightens the end of the angle window, never its onset`() {
        // The arm is still from minute 30 to 540; the pulse settles only at 60 and rises again at 500.
        val rows = minutes(start, 600) { index, time ->
            when {
                index < 30 -> worn(time, 9f, 66f)
                index < 60 -> worn(time, 0f, 66f)
                index < 500 -> worn(time, 0f, 50f)
                index < 540 -> worn(time, 0f, 66f)
                else -> worn(time, 9f, 66f)
            }
        }

        // Three quarters of the minutes carry the low rate: a quantile under that share cuts between the two levels.
        val window = detect(rows, SptWindowDetector.Config(useHeartRateWindow = true, heartRateQuantile = 0.6f))

        assertNotNull(window)
        assertEquals(SptWindowDetector.Source.BOTH, window!!.source)
        assertTrue("onset ${window.onset}", window.onset in 28..34)
        assertTrue("end ${window.end}", window.end in 496..506)
    }

    @Test
    fun `a window with too few worn minutes is none`() {
        val rows = minutes(start, 400) { index, time ->
            if (index in 30 until 150) worn(time, 0f, 52f) else table(time)
        }

        assertNull(detect(rows))
    }

    /** A thin recording: the movement finds only a short still stretch, the pulse sinks for hours. */
    private fun thinNight(stillFrom: Int, stillTo: Int): List<WearSleepMinute> = minutes(start, 600) { index, time ->
        val asleepPulse = index in 100 until 500
        worn(time, movement = 0f, heartRate = if (asleepPulse) 50f else 75f, zAngleDelta = if (index in stillFrom until stillTo) 0.4f else 6f)
    }

    @Test
    fun `an angle window too short for a night gives way to the heart rate window it touches`() {
        // 120 still minutes inside a pulse that sinks for 400: the angle window alone is no night.
        val window = detect(thinNight(stillFrom = 100, stillTo = 220))

        assertNotNull(window)
        window!!
        assertTrue("onset ${window.onset}", window.onset in 95..110)
        assertTrue("end ${window.end}", window.end in 495..510)
        assertEquals(SptWindowDetector.Source.BOTH, window.source)
    }

    @Test
    fun `a short angle window far from the heart rate window leaves the heart rate window alone`() {
        // The still stretch is at the evening's start, over 90 minutes before the sinking pulse.
        val window = detect(thinNight(stillFrom = 0, stillTo = 3))

        assertNotNull(window)
        window!!
        assertTrue("onset ${window.onset}", window.onset in 95..110)
        assertTrue("end ${window.end}", window.end in 495..510)
        assertEquals(SptWindowDetector.Source.HEART_RATE, window.source)
    }

    /** The pulse sampled every [every] minutes only, as the watch's power save keeps it. */
    private fun thinPulse(every: Int): List<WearSleepMinute> = thinNight(stillFrom = 100, stillTo = 220).mapIndexed { index, row ->
        if (index % every == 0) row else row.copy(heartRate = null, heartRateSamples = 0, heartRateSd = null, flags = WearMinuteFlags(row.flags.bits and WearMinuteFlags.HR_RECORDING.inv()))
    }

    @Test
    fun `a pulse every ten minutes still finds the night the pulse sinks in`() {
        val window = detect(thinPulse(every = 10))

        assertNotNull(window)
        window!!
        assertTrue("onset ${window.onset}", window.onset in 90..130)
        assertTrue("end ${window.end}", window.end in 480..520)
    }

    @Test
    fun `a pulse every half hour still gives the night's span, within a few minutes`() {
        val grid = WearMinuteGrid.of(thinPulse(every = 30))!!

        val window = SptWindowDetector.heartRateWindow(grid, WearStateDetector.detect(grid), SptWindowDetector.Config())

        assertNotNull(window)
        assertTrue("window $window", window!!.first in 90..130 && window.last in 480..520)
    }

    @Test
    fun `one extreme pulse sample does not cut the night in two`() {
        // A pulse every ten minutes, one sample in the middle of the night at 140 (an arm lifted).
        val rows = thinPulse(every = 10).mapIndexed { index, row -> if (index == 300) row.copy(heartRate = 140f) else row }

        val window = detect(rows)

        assertNotNull(window)
        assertTrue("onset ${window!!.onset} end ${window.end}", window.onset in 90..130 && window.end in 480..520)
    }

    /**
     * The pulse sinks from minute 100, the arm is measured and still from minute 250 (the hold began late). Before it
     * the minutes are sparse, one in [turnEvery] measured and moving: a turn in bed, or a wearer who is up.
     */
    private fun lateHold(turnEvery: Int, turnsFrom: Int = 0): List<WearSleepMinute> = thinNight(stillFrom = 250, stillTo = 500).mapIndexed { index, row ->
        when {
            index >= 250 -> row
            index >= turnsFrom && index % turnEvery == 0 ->
                row.copy(sampleCount = 100, movement = 5f, zAngleDelta = 30f, flags = WearMinuteFlags(row.flags.bits and WearMinuteFlags.SPARSE.inv()))
            else -> row.copy(
                sampleCount = 0, movement = 0f, zAngleMin = null, zAngleMax = null, zAngleDelta = null,
                flags = WearMinuteFlags(row.flags.bits or WearMinuteFlags.SPARSE),
            )
        }
    }

    @Test
    fun `an onset in minutes the arm was barely measured follows the pulse back`() {
        // One minute in five is a measured turn: the angle window starts at 250, the pulse says the night began at 100.
        val window = detect(lateHold(turnEvery = 5))!!

        assertTrue("onset ${window.onset}", window.onset in 90..130)
    }

    @Test
    fun `an onset does not run back through minutes where the pulse is up`() {
        val window = detect(lateHold(turnEvery = 5))!!

        assertTrue("onset ${window.onset}", window.onset >= 95)
    }

    @Test
    fun `a wearer who is up is not taken into the night`() {
        // Every second minute from 200 is measured and moving: the onset stops there, not at the pulse's minute 100.
        val window = detect(lateHold(turnEvery = 2, turnsFrom = 200))!!

        assertTrue("onset ${window.onset}", window.onset >= 190)
    }

    @Test
    fun `an onset does not run back through a minute the watch marked awake`() {
        // No turn before the hold; the arm never moves at minute 150, only the screen did, and the pulse there
        // is as low as the window's own - resting quietly awake looks the same as early sleep by pulse alone.
        val rows = lateHold(turnEvery = 1000).mapIndexed { index, row ->
            if (index == 150) row.copy(kind = SleepMinuteKind.AWAKE) else row
        }

        val window = detect(rows)!!

        assertTrue("onset ${window.onset}", window.onset >= 151)
    }
}
