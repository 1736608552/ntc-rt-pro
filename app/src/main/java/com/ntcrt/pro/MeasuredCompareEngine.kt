package com.ntcrt.pro

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 单条实测输入项
 */
data class MeasuredInputRow(
    val tempText: String = "",
    val resText: String = ""
)

/**
 * 单点对比计算结果
 */
data class MeasuredEvalPoint(
    val index: Int,
    val tempC: Double,
    val rMeasuredOhm: Double,
    val rNomOhm: Double,
    val rMinOhm: Double,
    val rMaxOhm: Double,
    val deltaROhm: Double,
    val relErrorPct: Double,
    val tempErrorC: Double,
    val isPass: Boolean,
    val boundNote: String // "合格" / "超上限" / "低于下限"
)

/**
 * 多点实测整体评估与最小二乘拟合结果
 */
data class MeasuredBatchSummary(
    val evaluatedPoints: List<MeasuredEvalPoint>,
    val validCount: Int,
    val passCount: Int,
    val maxAbsRelErrorPct: Double,
    val avgAbsRelErrorPct: Double,
    val maxAbsTempErrorC: Double,
    val fittedR25Ohm: Double?,
    val fittedBValue: Double?,
    val rSquared: Double?,
    val diagnosisText: String
)

/**
 * 多点真实阻值对比与最小二乘拟合引擎
 */
object MeasuredCompareEngine {

    /**
     * 按当前规格温区均匀生成 N 个温度点的空白输入行
     */
    fun generateTemplateRows(spec: NtcSpec, count: Int = 10): List<MeasuredInputRow> {
        val n = count.coerceIn(2, 30)
        val low = minOf(spec.tMin, spec.tMax)
        val high = maxOf(spec.tMin, spec.tMax)
        return (0 until n).map { i ->
            val t = if (n == 1) low else low + (high - low) * i / (n - 1).toDouble()
            val rounded = ((t * 100.0).roundToInt() / 100.0)
            MeasuredInputRow(tempText = NtcMathEngine.formatTemp(rounded), resText = "")
        }
    }

    /**
     * 解析用户粘贴的任意多行文本（支持空格、Tab、逗号、冒号及带 ℃/Ω 单位）
     */
    fun parseBatchText(rawText: String): List<MeasuredInputRow> {
        val numRegex = Regex("""[-+]?\d+(?:\.\d+)?""")
        val rows = ArrayList<MeasuredInputRow>()
        for (line in rawText.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val matches = numRegex.findAll(trimmed).map { it.value }.toList()
            if (matches.size >= 2) {
                val t = matches[0].toDoubleOrNull()
                val r = matches[1].toDoubleOrNull()
                if (t != null && r != null && t > -273.15 && r > 0.0) {
                    rows.add(MeasuredInputRow(matches[0], matches[1]))
                }
            }
        }
        return rows
    }

    /**
     * 对一组实测点执行逐点对比评估与中心化最小二乘回归
     */
    fun evaluate(rows: List<MeasuredInputRow>, spec: NtcSpec): MeasuredBatchSummary {
        val evalList = ArrayList<MeasuredEvalPoint>()

        rows.forEachIndexed { idx, row ->
            val t = row.tempText.trim().toDoubleOrNull()
            val rMeas = row.resText.trim().toDoubleOrNull()
            if (t != null && t > -273.0 && rMeas != null && rMeas > 0.0) {
                val rNom = NtcMathEngine.nominalResistance(t, spec.r25Ohm, spec.bValue)
                val (rMin, rMax) = NtcMathEngine.resistanceBounds(t, spec)
                val deltaR = rMeas - rNom
                val relErrPct = if (rNom > 0.0) (deltaR / rNom) * 100.0 else 0.0

                val eps = (rMax - rMin).coerceAtLeast(1e-9) * 1e-7 + 1e-12
                val isPass = rMeas >= (rMin - eps) && rMeas <= (rMax + eps)
                val boundNote = when {
                    isPass -> "PASS"
                    rMeas > rMax -> "超上限"
                    else -> "低于下限"
                }

                val inferredT = try {
                    NtcMathEngine.temperatureFromResistance(rMeas, spec.r25Ohm, spec.bValue)
                } catch (_: Throwable) {
                    t
                }
                val tempErr = inferredT - t

                evalList.add(
                    MeasuredEvalPoint(
                        index = idx,
                        tempC = t,
                        rMeasuredOhm = rMeas,
                        rNomOhm = rNom,
                        rMinOhm = rMin,
                        rMaxOhm = rMax,
                        deltaROhm = deltaR,
                        relErrorPct = relErrPct,
                        tempErrorC = tempErr,
                        isPass = isPass,
                        boundNote = boundNote
                    )
                )
            }
        }

        val validCount = evalList.size
        val passCount = evalList.count { it.isPass }
        val maxRel = evalList.maxOfOrNull { abs(it.relErrorPct) } ?: 0.0
        val avgRel = if (validCount > 0) evalList.sumOf { abs(it.relErrorPct) } / validCount else 0.0
        val maxTempErr = evalList.maxOfOrNull { abs(it.tempErrorC) } ?: 0.0

        // 中心化最小二乘回归: ln(R) = a + B * (1/Tk)
        var fitR25: Double? = null
        var fitB: Double? = null
        var r2: Double? = null

        if (validCount >= 2) {
            val xs = evalList.map { 1.0 / (it.tempC + NtcMathEngine.KELVIN_OFFSET) }
            val ys = evalList.map { ln(it.rMeasuredOhm) }
            val xBar = xs.average()
            val yBar = ys.average()

            var sxx = 0.0
            var sxy = 0.0
            var syy = 0.0
            for (i in evalList.indices) {
                val dx = xs[i] - xBar
                val dy = ys[i] - yBar
                sxx += dx * dx
                sxy += dx * dy
                syy += dy * dy
            }

            if (sxx > 1e-18) {
                val bSolved = sxy / sxx
                if (bSolved > 0.0 && bSolved.isFinite()) {
                    val intercept = yBar - bSolved * xBar
                    val r25Solved = exp(intercept + bSolved / NtcMathEngine.T25_KELVIN)
                    if (r25Solved > 0.0 && r25Solved.isFinite()) {
                        fitB = bSolved
                        fitR25 = r25Solved
                        r2 = if (syy > 1e-18) ((sxy * sxy) / (sxx * syy)).coerceIn(0.0, 1.0) else 1.0
                    }
                }
            }
        }

        val diagnosis = buildDiagnosis(spec, validCount, passCount, fitR25, fitB, r2)

        return MeasuredBatchSummary(
            evaluatedPoints = evalList,
            validCount = validCount,
            passCount = passCount,
            maxAbsRelErrorPct = maxRel,
            avgAbsRelErrorPct = avgRel,
            maxAbsTempErrorC = maxTempErr,
            fittedR25Ohm = fitR25,
            fittedBValue = fitB,
            rSquared = r2,
            diagnosisText = diagnosis
        )
    }

    private fun buildDiagnosis(
        spec: NtcSpec,
        validCount: Int,
        passCount: Int,
        fitR25: Double?,
        fitB: Double?,
        r2: Double?
    ): String {
        if (validCount == 0) return "请输入或批量粘贴实测温度与阻值，系统将自动评估偏差与拟合参数。"
        if (validCount == 1) return "已录入 1 点，至少输入 2 个不同温度点可启动最小二乘拟合真实 R25 与 B 值。"
        if (fitR25 == null || fitB == null) return "所输温度点全部相同，无法拟合 B 值斜率，请至少提供 2 个不同温度点。"

        val r25DiffPct = ((fitR25 - spec.r25Ohm) / spec.r25Ohm) * 100.0
        val bDiff = fitB - spec.bValue
        val sb = StringBuilder()

        if (passCount == validCount) {
            sb.append("全部 $validCount 点均在公差带内；")
        } else {
            sb.append("有 ${validCount - passCount}/$validCount 点超出公差带；")
        }

        when {
            abs(r25DiffPct) > 2.0 && abs(bDiff) > 50.0 -> sb.append(
                String.format(
                    Locale.US,
                    "实测 R25 偏移 %+.2f%% 且 B 值偏移 %+.0fK（基线与斜率均存在偏移）。",
                    r25DiffPct, bDiff
                )
            )
            abs(r25DiffPct) > 2.0 -> sb.append(
                String.format(
                    Locale.US,
                    "实测 R25 整体偏移 %+.2f%%，B 值接近标称 (%+.0fK)，主因为基线阻值漂移。",
                    r25DiffPct, bDiff
                )
            )
            abs(bDiff) > 50.0 -> sb.append(
                String.format(
                    Locale.US,
                    "实测 R25 较准 (%+.2f%%)，但 B 值偏移 %+.0fK，温区斜率存在偏差。",
                    r25DiffPct, bDiff
                )
            )
            else -> sb.append("实测特性曲线与标称模型高度吻合。")
        }

        if (r2 != null && r2 < 0.995) {
            sb.append(String.format(Locale.US, " (注意 R²=%.4f 偏低，请排查个别点测温误差)", r2))
        }
        return sb.toString()
    }

    fun exportCompareCsv(spec: NtcSpec, summary: MeasuredBatchSummary): String {
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine("# ${NtcMathEngine.specTitlePrefix(spec)} - 实测阻值对比报告")
        val rTol = NtcMathEngine.formatTolPair(spec.r25TolPlusPct, spec.r25TolMinusPct)
        val bTol = NtcMathEngine.formatTolPair(spec.bTolPlusPct, spec.bTolMinusPct)
        sb.appendLine("# 标称参数,R25=${spec.r25Ohm}Ω($rTol),B=${spec.bValue}K($bTol)")
        if (summary.fittedR25Ohm != null && summary.fittedBValue != null) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "# 实测拟合结果,真实R25=%.4fΩ,真实B=%.1fK,R²=%.5f,合格率=%d/%d",
                    summary.fittedR25Ohm,
                    summary.fittedBValue,
                    summary.rSquared ?: 1.0,
                    summary.passCount,
                    summary.validCount
                )
            )
        }
        sb.appendLine("序号,实测温度 T(℃),实测阻值 R_meas(Ω),理论标称 R_nom(Ω),允许下限 R_min(Ω),允许上限 R_max(Ω),绝对差 ΔR(Ω),相对偏差(%),等效温差(℃),判定")
        summary.evaluatedPoints.forEachIndexed { idx, pt ->
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%d,%s,%.6f,%.6f,%.6f,%.6f,%+.6f,%+.3f,%+.3f,%s",
                    idx + 1,
                    NtcMathEngine.formatTemp(pt.tempC),
                    pt.rMeasuredOhm,
                    pt.rNomOhm,
                    pt.rMinOhm,
                    pt.rMaxOhm,
                    pt.deltaROhm,
                    pt.relErrorPct,
                    pt.tempErrorC,
                    pt.boundNote
                )
            )
        }
        return sb.toString()
    }
}
