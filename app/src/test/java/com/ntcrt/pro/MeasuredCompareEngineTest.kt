package com.ntcrt.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasuredCompareEngineTest {

    @Test
    fun verifyTenPointLinearRegressionRecoversExactParameters() {
        val nominalSpec = NtcMathEngine.defaultSpec() // R25=5.0, B=4100, ±17%
        val trueR25 = 5.35 // +7% 漂移
        val trueB = 4220.0
        val temps = listOf(20.0, 21.5, 23.0, 25.0, 26.5, 28.0, 30.0, 32.0, 34.0, 36.5)
        val rows = temps.map { t ->
            val r = NtcMathEngine.nominalResistance(t, trueR25, trueB)
            MeasuredInputRow(t.toString(), String.format(java.util.Locale.US, "%.6f", r))
        }

        val summary = MeasuredCompareEngine.evaluate(rows, nominalSpec)
        assertEquals(10, summary.validCount)
        assertEquals(10, summary.passCount)
        assertEquals(trueR25, summary.fittedR25Ohm!!, 1e-3)
        assertEquals(trueB, summary.fittedBValue!!, 0.5)
        assertEquals(1.0, summary.rSquared!!, 1e-6)
    }

    @Test
    fun verifyPassFailBoundaryAndBatchParsing() {
        val spec = NtcSpec(r25Ohm = 5.0, bValue = 4100.0, r25TolPlusPct = 10.0, r25TolMinusPct = 10.0)
        val parsed = MeasuredCompareEngine.parseBatchText(
            """
            20.0℃: 6.32Ω
            25.0, 5.50
            30.0  4.90
            """.trimIndent()
        )
        assertEquals(3, parsed.size)
        val summary = MeasuredCompareEngine.evaluate(parsed, spec)
        assertEquals(3, summary.validCount)
        assertTrue(summary.evaluatedPoints[0].isPass)
        assertTrue(summary.evaluatedPoints[1].isPass) // 5.50 == 5.0 * 1.10 边界 PASS
        assertFalse(summary.evaluatedPoints[2].isPass) // 30℃ 标称 ~3.985, 上限 ~4.384, 4.90 FAIL
        assertEquals("超上限", summary.evaluatedPoints[2].boundNote)
    }
}
