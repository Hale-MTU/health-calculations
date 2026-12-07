package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunningDynamicsTest {

    private val start = 1_800_000_000_000L

    /**
     * A wrist running at one step every [stepSeconds], sampled at 50 Hz for [minutes]. The force
     * along gravity is −[floor] m/s² in flight and rises in a raised-cosine stance pulse of half
     * width [halfStance] s that averages to 1 g over a step, so it crosses zero [contactSeconds]
     * apart. The forearm is [tiltDeg] from horizontal; the arm swings [swingAmplitude] rad/s on the
     * gyroscope's x axis at half the step rate; every other pulse is [oddScale] times as strong.
     */
    private class Run(
        val stepSeconds: Double = 0.4,
        val halfStance: Double = 0.2,
        val floor: Double = 4.0,
        val tiltDeg: Double = 70.0,
        val swingAmplitude: Double = 3.0,
        val oddScale: Double = 1.0,
        val minutes: Int = 3,
        val withGyro: Boolean = true,
    ) {
        val peak = (9.80665 + floor) * stepSeconds / halfStance

        /** Where the pulse falls back to zero on each side of the impact, in seconds apart. */
        val contactSeconds: Double get() = 2 * halfStance / PI * acos(2 * floor / peak - 1)

        fun vertical(t: Double): Double {
            val k = Math.round(t / stepSeconds)
            val dt = t - k * stepSeconds
            val scale = if (k % 2 == 0L) 1.0 else oddScale
            val pulse = if (abs(dt) < halfStance) peak * scale * (0.5 + 0.5 * cos(PI * dt / halfStance)) else 0.0
            return -floor + pulse
        }

        fun series(startMillis: Long): Pair<MotionSeries, MotionSeries> {
            val n = minutes * 60 * 50
            val millis = LongArray(n) { startMillis + it * 20L }
            val gy = -sin(Math.toRadians(tiltDeg))
            val gz = -cos(Math.toRadians(tiltDeg))
            val v = DoubleArray(n) { vertical(it * 0.02) }
            val accel = MotionSeries(millis, FloatArray(n), FloatArray(n) { (-v[it] * gy).toFloat() }, FloatArray(n) { (-v[it] * gz).toFloat() })
            val w = PI / stepSeconds
            val gyro = if (withGyro) {
                MotionSeries(millis, FloatArray(n) { (swingAmplitude * cos(w * it * 0.02)).toFloat() }, FloatArray(n), FloatArray(n))
            } else {
                MotionSeries(LongArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
            }
            return accel to gyro
        }
    }

    private fun analyze(run: Run, pauses: List<LongRange> = emptyList()): List<DynamicsMinute> {
        val (accel, gyro) = run.series(start)
        return RunningDynamics.analyze(accel, gyro, start, pauses)
    }

    /** The middle minute, clear of the filters' edges. */
    private fun List<DynamicsMinute>.middle(): DynamicsMinute = single { it.minuteStart == Instant.ofEpochMilli(start + 60_000) }

    @Test
    fun `cadence, contact, flight, tilt and swing come back from a known run`() {
        val run = Run()
        val m = analyze(run).middle()
        assertEquals(150, m.steps)
        assertEquals(150.0, m.cadenceSpm, 0.1)
        assertTrue(m.stepTimeCvPercent < 0.5)
        assertEquals(run.contactSeconds * 1000, m.contactMs!!, 15.0)
        assertEquals(400 - m.contactMs!!, m.flightMs!!, 1.0)
        assertEquals(run.peak - run.floor, m.impactG * 9.80665, 1.0)
        assertEquals(70.0, m.forearmTiltDeg!!, 0.5)
        // The swing angle's range is 2·A/ω.
        assertEquals(Math.toDegrees(2 * 3.0 / (PI / 0.4)), m.swingDeg!!, 2.0)
        assertTrue(m.impactAsymmetryPercent!! < 1.0)
    }

    @Test
    fun `a wider stance gives a longer contact`() {
        val short = analyze(Run(halfStance = 0.15)).middle().contactMs!!
        val long = analyze(Run(halfStance = 0.19)).middle().contactMs!!
        assertTrue("short $short long $long", long - short > 20)
    }

    @Test
    fun `a step time between samples is measured between samples`() {
        // 0.41 s is no whole number of 20 ms samples; whole-sample peaks would read 146.3 as 150 or 142.9.
        val m = analyze(Run(stepSeconds = 0.41)).middle()
        assertEquals(60 / 0.41, m.cadenceSpm, 0.3)
    }

    @Test
    fun `one foot landing harder shows as impact asymmetry`() {
        val m = analyze(Run(oddScale = 1.2)).middle()
        assertTrue("asymmetry ${m.impactAsymmetryPercent}", m.impactAsymmetryPercent!! > 10)
    }

    @Test
    fun `steps in a pause are left out`() {
        val minutes = analyze(Run(), pauses = listOf(start + 60_000L..start + 90_000L))
        assertEquals(75, minutes.middle().steps, 1)
    }

    @Test
    fun `steps before the start count in no minute`() {
        // The sensors run from thirty seconds before the workout's start: those steps are no part
        // of it, so its first minute holds a minute's steps, not a minute and a half's.
        val (accel, gyro) = Run().series(start - 30_000L)
        val from = RunningDynamics.analyze(accel, gyro, start)
        val first = from.single { it.minuteStart == Instant.ofEpochMilli(start) }

        val whole = analyze(Run()).middle()
        assertTrue("${first.steps} steps against ${whole.steps} in a whole minute", first.steps <= whole.steps)
        assertTrue(from.none { it.minuteStart.toEpochMilli() < start })
    }

    @Test
    fun `without a gyroscope there is no swing and no side`() {
        val m = analyze(Run(withGyro = false)).middle()
        assertNull(m.swingDeg)
        assertNull(m.impactAsymmetryPercent)
        assertNotNull(m.contactMs)
    }

    @Test
    fun `standing still and too little data give no minutes`() {
        val n = 3 * 60 * 50
        val still = MotionSeries(LongArray(n) { start + it * 20L }, FloatArray(n), FloatArray(n) { 9.81f }, FloatArray(n))
        assertTrue(RunningDynamics.analyze(still, still, start).isEmpty())
        val (accel, gyro) = Run(minutes = 1).series(start)
        val few = MotionSeries(accel.millis.copyOf(100), accel.x.copyOf(100), accel.y.copyOf(100), accel.z.copyOf(100))
        assertTrue(RunningDynamics.analyze(few, gyro, start).isEmpty())
    }

    @Test
    fun `the summary weighs each minute by its steps`() {
        fun minute(steps: Int, cadence: Double, contact: Double?) = DynamicsMinute(
            Instant.ofEpochMilli(start), steps, cadence, 4.0, contact, contact?.let { 400 - it }, 5.0, 40.0, 70.0, null, null,
        )
        val summary = RunningDynamics.summarize(listOf(minute(150, 150.0, 240.0), minute(50, 170.0, null)))!!
        assertEquals(200, summary.steps)
        assertEquals(155.0, summary.cadenceSpm, 1e-9)
        assertEquals(240.0, summary.contactMs!!, 1e-9)
        assertNull(summary.impactAsymmetryPercent)
        assertNull(RunningDynamics.summarize(emptyList()))
        assertNull(RunningDynamics.summarize(listOf(minute(0, 150.0, 240.0))))
    }

    private fun assertEquals(expected: Int, actual: Int, tolerance: Int) =
        assertTrue("expected $expected ± $tolerance, was $actual", abs(expected - actual) <= tolerance)
}
