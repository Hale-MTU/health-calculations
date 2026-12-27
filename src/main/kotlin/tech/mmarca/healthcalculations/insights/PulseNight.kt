package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import tech.mmarca.healthcalculations.model.HeartRateSample
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearMinuteFlags
import tech.mmarca.healthcalculations.model.WearSleepMinute

/**
 * A night from a pulse about once a minute and the steps, for a tracker that hands over no
 * movement: [WearSleepEstimator]'s pipeline with what such a recording can tell it.
 *
 * - The night's window is the heart rate method's alone (Posa and colleagues 2022, PMC9106748; see
 *   [SptWindowDetector]). The share of the recording expected asleep follows its length, between the
 *   paper's own two: 0.325 of a day, 0.80 of a night.
 * - A lowest stretch there always is, also in an evening on a sofa before the tracker went on its
 *   charger, or in a morning at a desk. So one that ends in the evening is no night, and the night's
 *   pulse must lie clearly under the wearer's waking level; without enough waking minutes to know
 *   that level there is no night either.
 * - Steps make a minute awake. The rest of the stages, and where in the window sleep begins and ends,
 *   are [PulseStageModel]'s.
 *
 * Tried on the 31 polysomnography nights of Walch 2019 (sleep-accel), their pulse thinned to one in
 * 68 seconds and the days before them, sampled every few minutes, drawn on a line. Of the 25 that
 * were recorded whole and with a day before, 20 were found: the onset 4 minutes early in the median
 * (21 off in the mean), the end 1 late (19 off). With the same people's nights cut out, no evening
 * (92) and no morning (111) was taken for one, though only 18 of them held a stretch long enough to
 * be. The level and the drop were chosen on these nights.
 *
 * The model learned from other people's nights, and none of these: 63% of the 30-second epochs right
 * in four classes, kappa 0.43 (the rules of [SleepStageEstimator] on the same nights: 50%, 0.20). Of what it calls REM
 * 59% is, of deep sleep 42%, with a night's deep sleep 39 minutes off in the mean. Of the time awake in
 * bed it sees a third: the rest reads as sleep.
 *
 * The thresholds not named above are app heuristics. Pure and deterministic.
 */
object PulseNight {

    /** [steps] counted somewhere in `[from, to)`. */
    data class Walked(val from: Instant, val to: Instant, val steps: Long)

    data class Config(
        /** A pulse missing for no longer than this is one the tracker was unsure of, or out of reach with, not a bare wrist. */
        val pulseGapToleranceMinutes: Int = 10,
        /** 0.325 of a day, as in the paper. */
        val expectedSleepMinutes: Int = 468,
        val minSleepShare: Float = 0.325f,
        val maxSleepShare: Float = 0.80f,
        /** A lowest stretch that ends before this hour is an evening the tracker came off after. */
        val earliestEndHour: Int = 3,
        /** The hours the waking level is read in, outside the night, and how many of their minutes it takes. */
        val dayStartHour: Int = 6,
        val dayEndHour: Int = 22,
        val minWakingMinutes: Int = 90,
        /** Where in the waking pulses, sorted, the level sits: the wearer at rest, not on the move. */
        val wakingQuantile: Float = 0.35f,
        /** How far under the waking level the night's median pulse must lie. */
        val dropBpm: Float = 8f,
        /** How long before the night's window the waking level is read from. */
        val wakingLookback: Duration = Duration.ofHours(12),
        /** The share of the night's minutes with a pulse the stages take. The nights the model learned from all had it. */
        val minStagedPulseShare: Float = 0.6f,
        /** The night begins and ends with this many minutes asleep in a row. */
        val settledMinutes: Int = 3,
    )

    /** Why there is no night. */
    enum class Reason {
        /** No pulse in the night's window. */
        NO_PULSE,

        /** No stretch of it is long and low enough. */
        NO_WINDOW,

        /** It is not over yet. */
        RUNS_ON,

        /** It ended before the night did. */
        EVENING,

        /** Too few waking minutes to know the wearer's waking level. */
        NO_WAKING_LEVEL,

        /** The lowest stretch is no lower than the wearer is when awake. */
        NO_DROP,
    }

    sealed interface Result {
        /** A night that is over, and its resting heart rate where enough minutes had a pulse ([NocturnalRestingHeartRate]). */
        data class Found(val session: EstimatedSleepSession, val restingHeartRate: Int?) : Result

        data class None(val reason: Reason) : Result
    }

    /** From when [estimate] wants the pulses and the steps of [night]. */
    fun readFrom(night: LocalDate, offset: ZoneOffset, config: Config = Config()): Instant =
        sleepNightWindow(night, offset).first - config.wakingLookback

    /** The night that ended on [night], from what was recorded up to [now]. */
    fun estimate(
        pulses: List<HeartRateSample>,
        walked: List<Walked>,
        night: LocalDate,
        offset: ZoneOffset,
        now: Instant,
        config: Config = Config(),
    ): Result {
        val (from, to) = sleepNightWindow(night, offset)
        val until = minOf(now, to)
        val byMinute = pulses.filter { it.beatsPerMinute > 0 && it.time < until && it.time >= from - config.wakingLookback }
            .groupBy({ minuteOf(it.time) }, { it.beatsPerMinute })
            .mapValues { (_, said) -> said.average().toFloat() }
        val rows = rows(byMinute, walked, from, until, offset)
        val grid = WearMinuteGrid.of(rows) ?: return Result.None(Reason.NO_PULSE)
        val wear = WearStateDetector.Config(pulseGapToleranceMinutes = config.pulseGapToleranceMinutes)
        val worn = WearStateDetector.detect(grid, wear).wornMinutes
        if (worn == 0) return Result.None(Reason.NO_PULSE)
        val found = WearSleepEstimator.estimate(
            rows,
            WearSleepEstimator.Config(
                wear = wear,
                window = SptWindowDetector.Config(
                    heartRateQuantile = (config.expectedSleepMinutes.toFloat() / worn).coerceIn(config.minSleepShare, config.maxSleepShare),
                    maxOnsetExtensionMinutes = 0,
                ),
                // The defaults leave the stages to the heart rate alone: there is no movement to help.
                stages = SleepEstimatorConfig(),
                // Both models are a watch's, with its movement; the stages come from [PulseStageModel] after.
                sleepWakeModel = false,
                stageModel = false,
            ),
        ) ?: return Result.None(Reason.NO_WINDOW)
        val session = found.session
        if (session.inProgress && now < to) return Result.None(Reason.RUNS_ON)

        if (session.end < night.atTime(config.earliestEndHour, 0).toInstant(offset)) return Result.None(Reason.EVENING)

        val waking = byMinute.filterKeys { minute ->
            val time = timeOf(minute)
            time.atOffset(offset).hour in config.dayStartHour until config.dayEndHour && (time < found.bedTime || time >= found.bedTimeEnd)
        }.values.sorted()
        if (waking.size < config.minWakingMinutes) return Result.None(Reason.NO_WAKING_LEVEL)
        val asleep = byMinute.filterKeys { timeOf(it) >= session.onset && timeOf(it) < session.end }.values.sorted()
        val limit = quantile(waking, config.wakingQuantile) - config.dropBpm
        if (asleep.isEmpty() || quantile(asleep, 0.5f) > limit) return Result.None(Reason.NO_DROP)
        val staged = staged(session, grid, config)
        return Result.Found(staged, NocturnalRestingHeartRate.of(rows, staged.onset, staged.end))
    }

    /**
     * [session] with [PulseStageModel]'s stages, from its first minutes asleep to its last. The minutes with
     * steps stay awake and those without a tracker on the wrist unknown, as they were. With too little pulse
     * for the model the night keeps the stages it had.
     */
    private fun staged(session: EstimatedSleepSession, grid: WearMinuteGrid, config: Config): EstimatedSleepSession {
        val onset = grid.indexOf(session.onset) ?: return session
        val end = grid.indexOf(session.end) ?: grid.size
        val pulsed = (onset until end).count { grid.hasPulse(it) }
        if (pulsed < config.minStagedPulseShare * (end - onset)) return session
        val said = PulseStageModel.stages(grid.heartRate, onset, end) ?: return session
        val stages = said.mapIndexed { index, stage ->
            val at = grid.timeAt(onset + index)
            val before = session.stages.firstOrNull { at >= it.start && at < it.end }?.stage
            if (before == EstimatedStage.AWAKE || before == EstimatedStage.UNKNOWN) before else stage
        }
        val asleep = stages.windowed(config.settledMinutes) { minutes -> minutes.all { it in ASLEEP } }
        if (true !in asleep) return session
        val from = asleep.indexOf(true)
        val to = asleep.lastIndexOf(true) + config.settledMinutes
        val spans = mutableListOf<EstimatedStageSpan>()
        for (index in from until to) {
            val until = grid.timeAt(onset + index + 1)
            val last = spans.lastOrNull()
            if (last?.stage == stages[index]) spans[spans.lastIndex] = last.copy(end = until)
            else spans += EstimatedStageSpan(grid.timeAt(onset + index), until, stages[index])
        }
        val kept = stages.subList(from, to)
        return session.copy(
            onset = grid.timeAt(onset + from),
            end = grid.timeAt(onset + to),
            stages = spans,
            sleepMinutes = kept.count { it in ASLEEP },
            awakeMinutes = kept.count { it == EstimatedStage.AWAKE },
            unknownMinutes = kept.count { it == EstimatedStage.UNKNOWN },
        )
    }

    /**
     * A row for every minute from the first pulse in `[from, until)` on: one without a pulse says so, and
     * the wear state makes it a gap where it lasts. So a night is over once the tracker has been off the
     * wrist for a while, not only once it was seen awake.
     */
    private fun rows(
        byMinute: Map<Long, Float>,
        walked: List<Walked>,
        from: Instant,
        until: Instant,
        offset: ZoneOffset,
    ): List<WearSleepMinute> {
        val first = byMinute.keys.filter { timeOf(it) >= from }.minOrNull() ?: return emptyList()
        val steps = FloatArray((minuteOf(until) - first + 1).toInt())
        for (stretch in walked) spread(stretch, first, steps)
        return steps.indices.map { index ->
            val bpm = byMinute[first + index]
            WearSleepMinute(
                time = timeOf(first + index),
                zoneOffset = offset,
                kind = SleepMinuteKind.RAW,
                flags = PULSE_RECORDED,
                sampleCount = 0,
                // A step a minute counts as one of movement: three a minute kept up, or eight in one, are awake.
                movement = steps[index],
                heartRate = bpm,
                heartRateSd = null,
                heartRateSamples = if (bpm == null) 0 else 1,
                meanG = NO_AXES,
                sdG = NO_AXES,
                zAngleMin = null,
                zAngleMax = null,
                zAngleDelta = null,
            )
        }
    }

    /** Adds [stretch]'s steps to the minutes it covers, evenly: nobody knows when in it they were taken. */
    private fun spread(stretch: Walked, first: Long, steps: FloatArray) {
        val seconds = Duration.between(stretch.from, stretch.to).seconds
        if (seconds <= 0) return
        for (index in steps.indices) {
            val start = timeOf(first + index)
            val shared = Duration.between(maxOf(start, stretch.from), minOf(start.plusSeconds(SECONDS_PER_MINUTE), stretch.to)).seconds
            if (shared > 0) steps[index] += stretch.steps.toFloat() * shared / seconds
        }
    }

    private fun quantile(sorted: List<Float>, share: Float): Float =
        sorted[(sorted.size * share).toInt().coerceIn(0, sorted.size - 1)]

    private fun minuteOf(time: Instant): Long = Math.floorDiv(time.epochSecond, SECONDS_PER_MINUTE)

    private fun timeOf(minute: Long): Instant = Instant.ofEpochSecond(minute * SECONDS_PER_MINUTE)

    private const val SECONDS_PER_MINUTE = 60L
    private val ASLEEP = setOf(EstimatedStage.LIGHT, EstimatedStage.DEEP, EstimatedStage.REM)
    private val PULSE_RECORDED = WearMinuteFlags(WearMinuteFlags.HR_RECORDING)
    private val NO_AXES = FloatArray(3)
}
