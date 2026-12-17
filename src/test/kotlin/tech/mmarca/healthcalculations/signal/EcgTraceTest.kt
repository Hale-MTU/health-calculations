package tech.mmarca.healthcalculations.signal

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EcgTraceTest {

    @Test
    fun `a trace on the watch's offset is kept around zero, a millivolt and a half at its peaks`() {
        // The Samsung platform's samples: a swing of about 12 on an offset of about 190, as recorded.
        val raw = FloatArray(1_000) { 190f + if (it % 100 == 50) 12f else (it % 7) * 0.2f }
        val kept = EcgTrace.kept(raw)

        assertEquals(1.5f, kept.max(), 0.001f)
        assertTrue("the baseline sits near zero", abs(kept.sorted()[kept.size / 2]) < 0.05f)
    }

    @Test
    fun `keeping leaves missing samples missing and a flat trace only centred`() {
        val kept = EcgTrace.kept(FloatArray(100) { if (it == 7) Float.NaN else 3f })

        assertTrue(kept[7].isNaN())
        assertTrue(kept.filterNot { it.isNaN() }.all { it == 0f })
    }

    @Test
    fun `a drifting trace is flattened and its beats scaled to a typical height`() {
        // 500 Hz, 6 s: a rising drift of 40 units and a beat of 1 unit each second.
        val raw = FloatArray(3_000) { it * 40f / 3_000 + if (it % 500 == 250) 1f else 0f }
        val flat = EcgTrace.flattened(raw, 500)

        assertEquals(3_000, flat.size)
        assertEquals("the beats stand at the typical height", 1.2f, flat.drop(600).take(1_800).max(), 0.15f)
        assertTrue("the drift is gone", flat.drop(600).take(1_800).filterIndexed { i, _ -> (i + 600) % 500 != 250 }.all { abs(it) < 0.2f })
    }

    @Test
    fun `flattening keeps missing samples missing and leaves a flat trace alone`() {
        val raw = FloatArray(1_000) { if (it == 7) Float.NaN else 3f }
        val flat = EcgTrace.flattened(raw, 500)

        assertTrue(flat[7].isNaN())
        assertTrue(flat.filterNot { it.isNaN() }.all { it == 0f })
    }

    @Test
    fun `seconds with no sample do not change the scale of the rest`() {
        // 500 Hz, 10 s, a beat of 1 unit each second; the same trace with six whole seconds missing.
        val whole = FloatArray(5_000) { if (it % 500 == 250) 1f else 0f }
        val gappy = FloatArray(5_000) { if (it in 0 until 3_000) Float.NaN else whole[it] }

        val a = EcgTrace.flattened(whole, 500)
        val b = EcgTrace.flattened(gappy, 500)

        assertEquals(a[3_250], b[3_250], 0.01f)
        assertEquals(a[4_750], b[4_750], 0.01f)
    }
}
