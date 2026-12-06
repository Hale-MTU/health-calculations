package tech.mmarca.healthcalculations.signal

import com.google.common.truth.Truth.assertThat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Test
import tech.mmarca.healthcalculations.signal.MovementRhythm.Kind

class MovementRhythmTest {

    private val n = 60 * MovementRhythm.HZ

    /**
     * A wrist whose acceleration's magnitude swings at [hz] by [amplitudeG] around gravity (a standard
     * deviation of amplitude / sqrt 2: PAMAP2's walking median is 0.28 g, its running 1.41 g), plus [noiseG] of white noise.
     */
    private fun swing(hz: Double, amplitudeG: Double, noiseG: Double = 0.02, seed: Int = 1): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val random = Random(seed)
        val x = DoubleArray(n) { noiseG * random.nextDouble(-1.0, 1.0) }
        val y = DoubleArray(n) { noiseG * random.nextDouble(-1.0, 1.0) }
        val z = DoubleArray(n) { 1.0 + amplitudeG * sin(2 * PI * hz * it / MovementRhythm.HZ) + noiseG * random.nextDouble(-1.0, 1.0) }
        return Triple(x, y, z)
    }

    private fun kind(axes: Triple<DoubleArray, DoubleArray, DoubleArray>): Kind =
        MovementRhythm.kindOf(MovementRhythm.of(axes.first, axes.second, axes.third)!!)

    @Test
    fun `a steady swing near a step a second is a walk`() {
        val axes = swing(1.0, 0.4)
        val minute = MovementRhythm.of(axes.first, axes.second, axes.third)!!
        assertThat(minute.rhythm).isGreaterThan(MovementRhythm.WALK_MIN_RHYTHM)
        assertThat(minute.periodSeconds).isWithin(0.1).of(1.0)
        assertThat(MovementRhythm.kindOf(minute)).isEqualTo(Kind.WALK)
    }

    @Test
    fun `a hard fast swing is a run`() {
        assertThat(kind(swing(1.4, 2.0))).isEqualTo(Kind.RUN)
    }

    @Test
    fun `fine shaking with no rhythm on a still wrist is a ride`() {
        assertThat(kind(swing(1.0, 0.0, noiseG = 0.5))).isEqualTo(Kind.RIDE)
    }

    @Test
    fun `a wrist at rest is nothing`() {
        assertThat(kind(swing(1.0, 0.0, noiseG = 0.01))).isEqualTo(Kind.OTHER)
    }

    @Test
    fun `a gentle swing is too weak for a walk`() {
        assertThat(kind(swing(1.0, 0.05))).isEqualTo(Kind.OTHER)
    }

    @Test
    fun `shaking while the wrist turns is no ride`() {
        val random = Random(3)
        val x = DoubleArray(n) { sin(2 * PI * it / (20.0 * MovementRhythm.HZ)) + 0.5 * random.nextDouble(-1.0, 1.0) }
        val y = DoubleArray(n) { 0.5 * random.nextDouble(-1.0, 1.0) }
        val z = DoubleArray(n) { kotlin.math.cos(2 * PI * it / (20.0 * MovementRhythm.HZ)) + 0.5 * random.nextDouble(-1.0, 1.0) }
        val minute = MovementRhythm.of(x, y, z)!!
        assertThat(minute.tiltSdDegrees).isGreaterThan(MovementRhythm.RIDE_MAX_TILT_SD)
        assertThat(MovementRhythm.kindOf(minute)).isNotEqualTo(Kind.RIDE)
    }

    @Test
    fun `too few readings give no minute`() {
        val few = DoubleArray(MovementRhythm.MIN_SECONDS * MovementRhythm.HZ - 1) { 1.0 }
        assertThat(MovementRhythm.of(few, few, few)).isNull()
    }

    @Test
    fun `a slower stroke still reads at its own period, not the shortest lag`() {
        // A smooth repeat of 2.6 s correlates more at 0.24 s than at 2.6 s: only a peak is a period.
        val hz = 1 / 2.6
        val x = DoubleArray(n) { 0.6 * sin(2 * PI * hz * it / MovementRhythm.HZ) }
        val y = DoubleArray(n) { 0.0 }
        val z = DoubleArray(n) { 1.0 + 0.8 * sin(2 * PI * hz * it / MovementRhythm.HZ) }
        val minute = MovementRhythm.of(x, y, z)!!
        assertThat(minute.periodSeconds).isWithin(0.2).of(2.6)
        assertThat(MovementRhythm.kindOf(minute)).isEqualTo(Kind.SWIM)
    }

    @Test
    fun `a sway slower than any period has no rhythm, so it is no walk`() {
        assertThat(kind(swing(0.3, 0.3))).isNotEqualTo(Kind.WALK)
    }

    @Test
    fun `a slow stroke that turns the wrist is a swim, never a walk`() {
        val hz = 1 / 2.2
        val x = DoubleArray(n) { 0.6 * sin(2 * PI * hz * it / MovementRhythm.HZ) }
        val y = DoubleArray(n) { 0.0 }
        val z = DoubleArray(n) { 1.0 + 0.8 * sin(2 * PI * hz * it / MovementRhythm.HZ) }
        val minute = MovementRhythm.of(x, y, z)!!
        assertThat(minute.periodSeconds).isWithin(0.2).of(2.2)
        assertThat(MovementRhythm.kindOf(minute)).isEqualTo(Kind.SWIM)
    }
}
