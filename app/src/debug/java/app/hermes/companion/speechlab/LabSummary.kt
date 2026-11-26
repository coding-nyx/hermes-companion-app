package app.hermes.companion.speechlab

import java.util.Locale
import kotlin.math.ceil

/** Per-engine figures for one run, in the shape of the research doc's go/no-go bar. */
internal data class EngineSummary(
    val engine: String,
    val utterances: Int,
    val failures: Int,
    val score: WordErrorRate.Score,
    val latencyP50: Long,
    val latencyP95: Long,
    val shortLatencyP95: Long?,
    val meanRtf: Double,
    val peakPssMb: Double,
    val firstPassP95: Long?,
    val lastPassP95: Long?,
    val passes: Int,
) {
    fun line(): String = buildString {
        append("$engine: WER ${pct(score.rate)} (${score.errors}/${score.referenceWords} words) over $utterances")
        if (failures > 0) append(", $failures failed")
        append(" · p50 ${latencyP50} ms · p95 ${latencyP95} ms")
        shortLatencyP95?.let { append(" · p95 ≤8 s ${it} ms") }
        append(" · RTF ${String.format(Locale.ROOT, "%.2f", meanRtf)} · peak PSS ${String.format(Locale.ROOT, "%.0f", peakPssMb)} MB")
        if (passes > 1) append(" · pass 1 p95 ${firstPassP95} ms → pass $passes p95 ${lastPassP95} ms")
    }
}

internal object LabSummary {
    /** Groups [rows] of one run by engine. Failed rows count as failures, not as 100% errors. */
    fun of(rows: List<LabResult>): List<EngineSummary> = rows.groupBy { it.engine }.map { (engine, all) ->
        val ok = all.filter { it.error.isEmpty() }
        val latencies = ok.map { it.latencyMs }
        val byPass = ok.groupBy { it.pass }
        EngineSummary(
            engine = engine,
            utterances = ok.map { it.promptId }.distinct().size,
            failures = all.size - ok.size,
            score = ok.groupBy { it.promptId }.values.map { it.last() }
                .fold(WordErrorRate.Score(0, 0)) { acc, r -> acc + WordErrorRate.Score(r.errors, r.referenceWords) },
            latencyP50 = percentile(latencies, 50.0),
            latencyP95 = percentile(latencies, 95.0),
            shortLatencyP95 = ok.filter { it.durationMs <= 8_000 }.map { it.latencyMs }.takeIf { it.isNotEmpty() }?.let { percentile(it, 95.0) },
            meanRtf = ok.map { it.realTimeFactor }.average().takeIf { !it.isNaN() } ?: 0.0,
            peakPssMb = ok.maxOfOrNull { it.peakPssMb } ?: 0.0,
            firstPassP95 = byPass.minByOrNull { it.key }?.value?.let { p -> percentile(p.map { it.latencyMs }, 95.0) },
            lastPassP95 = byPass.maxByOrNull { it.key }?.value?.let { p -> percentile(p.map { it.latencyMs }, 95.0) },
            passes = byPass.size,
        )
    }

    /** Nearest-rank percentile; 0 for an empty list. */
    fun percentile(values: List<Long>, p: Double): Long {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

}

private fun pct(rate: Double) = String.format(Locale.ROOT, "%.1f%%", rate * 100)
