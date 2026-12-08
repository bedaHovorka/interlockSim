/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): ADR part 1 "Named tests", row R4, and the schema-22 read-back.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamFigures
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * ADR part 1, "Named tests", row R4 (`RunRecordTimingDistributionsReadBackTest`, Issue #1482): a routed
 * `shuntingLoop` run with seeded routing delays is recorded into the run recorder, written as run JSON and read
 * back. The D − N and D − O distributions count every drained command once (undrained ones are left out), the stale
 * refusals by author sum to the total and match the stream, `commitRefusalsByCode` leaves `STALE_SNAPSHOT` out, the
 * cycle counters match the stream, and the command stream reads back equal to the recording. A schema-21 file
 * without the new keys still decodes, with them absent.
 */
class RunRecordTimingDistributionsReadBackTest : DispatcherKoinTestBase() {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	@Test
	fun `the stream's distributions counters and commands read back from the run JSON`(
		@TempDir root: Path
	) {
		val recorder = DefaultDispatcherRunRecorder("timing", DispatcherArm.LLM_TOOL_CALLING, params)
		val recording = RoutedReplayRuns().recordWithDelays(seed = STALE_SEED, recorder = recorder)
		DefaultRunSnapshotStore(root).write(recorder.finish(RunEndCause.NATURAL_COMPLETION))

		val loaded = DefaultRunSnapshotStore(root).readAll(root).single()

		val drained = recording.commands.size.toLong()
		val stale = recording.commands.count { it.result == STALE }.toLong()
		val figures = CommandStreamFigures.of(recording.commands)
		assertThat(loaded.schemaVersion).isEqualTo(DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM)
		assertThat(stale, name = "stale commands of the seed").isGreaterThan(0L)
		assertThat(checkNotNull(loaded.drainLagDnDistribution).values.sum(), name = "D - N count").isEqualTo(drained)
		assertThat(checkNotNull(loaded.drainLagDoDistribution).values.sum(), name = "D - O count").isEqualTo(drained)
		assertThat(loaded.drainLagDnDistribution).isEqualTo(figures.drainLagDn.mapKeys { it.key.toString() })
		assertThat(loaded.staleRefusals, name = "staleRefusals").isEqualTo(stale)
		assertThat(checkNotNull(loaded.staleRefusalsByAuthor).values.sum(), name = "by author").isEqualTo(stale)
		assertThat(checkNotNull(loaded.staleRefusalsByAuthor).keys.toList()).isEqualTo(ActionAuthor.entries.map { it.name })
		assertThat(checkNotNull(loaded.commitRefusalsByCode).keys, name = "commit refusal keys").doesNotContain(STALE)
		assertThat(loaded.cyclesStale).isEqualTo(figures.cyclesStale)
		assertThat(loaded.cyclesPartial).isEqualTo(figures.cyclesPartial)
		assertThat(loaded.cyclesRefused).isEqualTo(figures.cyclesRefused)
		assertThat(loaded.cyclesUndrained).isNotNull()
		assertThat(loaded.cyclesTimedOut).isEqualTo(0L)
		assertThat(checkNotNull(loaded.commandStream).toRecording(), name = "command stream").isEqualTo(recording)
	}

	@Test
	fun `a schema 21 file without the stream keys still decodes with them absent`(
		@TempDir root: Path
	) {
		val recorder = DefaultDispatcherRunRecorder("older", DispatcherArm.LLM_TOOL_CALLING, params)
		RoutedReplayRuns().recordWithDelays(seed = STALE_SEED, recorder = recorder)
		val current = recorder.finish(RunEndCause.NATURAL_COMPLETION)
		DefaultRunSnapshotStore(root).write(
			current.copy(
				schemaVersion = DispatcherRunSnapshot.SCHEMA_VERSION_INTRODUCING_COMMAND_STREAM - 1,
				drainLagDnDistribution = null,
				drainLagDoDistribution = null,
				cyclesPartial = null,
				cyclesRefused = null,
				cyclesStale = null,
				cyclesUndrained = null,
				cyclesTimedOut = null,
				commandStream = null
			)
		)

		val loaded = DefaultRunSnapshotStore(root).readAll(root).single()

		assertThat(loaded.schemaVersion).isEqualTo(21)
		assertThat(loaded.commandStream).isNull()
		assertThat(loaded.drainLagDnDistribution).isNull()
		assertThat(loaded.cyclesStale).isNull()
		assertThat(loaded.staleRefusals).isEqualTo(current.staleRefusals)
	}

	@Test
	fun `a run that recorded no stream keeps every stream key absent`() {
		val snapshot =
			DefaultDispatcherRunRecorder(
				"none",
				DispatcherArm.RULE_BASED,
				params
			).finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.commandStream).isNull()
		assertThat(snapshot.drainLagDoDistribution).isNull()
		assertThat(snapshot.cyclesUndrained).isNull()
	}

	private companion object {
		const val STALE = "STALE_SNAPSHOT"

		/** A seed whose delays refuse at least one batch as stale (asserted). */
		const val STALE_SEED = 3L
	}
}
