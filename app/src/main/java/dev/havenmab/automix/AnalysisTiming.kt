package dev.havenmab.automix

internal class AnalysisTiming {
    enum class Stage { DECODE, BEATS, FEATURES, VOCAL }

    data class Result(
        val decodeMs: Long,
        val beatsMs: Long,
        val featuresMs: Long,
        val vocalMs: Long,
        val totalMs: Long
    ) {
        fun statusLine(): String =
            "analysis: decode=${decodeMs}ms beats=${beatsMs}ms features=${featuresMs}ms vocal=${vocalMs}ms total=${totalMs}ms"
    }

    private val started = System.nanoTime()
    private val elapsed = LongArray(Stage.entries.size)

    fun <T> measure(stage: Stage, action: () -> T): T {
        val start = System.nanoTime()
        try {
            return action()
        } finally {
            elapsed[stage.ordinal] += System.nanoTime() - start
        }
    }

    fun result(): Result = Result(
        elapsed[Stage.DECODE.ordinal] / 1_000_000,
        elapsed[Stage.BEATS.ordinal] / 1_000_000,
        elapsed[Stage.FEATURES.ordinal] / 1_000_000,
        elapsed[Stage.VOCAL.ordinal] / 1_000_000,
        (System.nanoTime() - started) / 1_000_000
    )
}
