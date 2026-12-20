/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): test (d), a header mismatch refuses the replay.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.util.BuildIdentity
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Test (d) of Issue #1482: before a replay starts it checks every header field against the running build; a
 * mismatch refuses the replay with an English message that names the field, and nothing is compared.
 */
class ReplayHeaderMismatchTest : CommonKoinTestBase() {
	private var contextsCreated = 0

	private val runs =
		LaggedReplayRuns(
			newContext = {
				contextsCreated++
				CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
			},
			networkXml = NetworkResources.VYHYBNA_XML
		)

	private val running = runs.runningHeader()

	@Test
	fun `the running header carries the build's values`() {
		assertThat(running.dtMax).isEqualTo(Generator.DT_MAX)
		assertThat(running.schemaVersion).isEqualTo(RunRecordJsonWriter.SCHEMA_VERSION)
		assertThat(running.stalenessBound).isEqualTo(LowLevelDrain.STALENESS_BOUND_STEPS)
		assertThat(running.kdiscoVersion).isEqualTo(KDISCO_VERSION)
		assertThat(running.networkFileHash).isEqualTo(ReplayHeader.networkFileHash(NetworkResources.VYHYBNA_XML))
		assertThat(running.build).isEqualTo(BuildIdentity.build)
		assertThat(running.platform).isEqualTo(BuildIdentity.platform)
		assertThat(running.idleBoundSimSeconds).isEqualTo(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
		assertThat(running.firstMismatch(running)).isNull()
	}

	@Test
	fun `a recording made with another DT_MAX is refused naming Generator DT_MAX`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val created = contextsCreated
		val tampered = recording.copy(header = recording.header.copy(dtMax = Generator.DT_MAX * 2))

		val verdict = runs.replay(tampered)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		val mismatch = (verdict as ReplayVerdict.Refused).mismatch
		assertThat(mismatch.field).isEqualTo("Generator.DT_MAX")
		assertThat(verdict.message).contains("Replay refused: the recording's Generator.DT_MAX is 0.002")
		assertThat(verdict.message).contains("nothing was compared")
		assertThat(contextsCreated, name = "contexts created by the refused replay").isEqualTo(created)
	}

	/**
	 * Issue #1572 (schema 23): a schema-22 recording, whose skipped duplicates carry the old `NotCarried` word, is
	 * refused before any command is compared; it must be recorded again under the running schema (54 since #1714).
	 */
	@Test
	fun `a schema-22 recording is refused naming the schema version`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val created = contextsCreated
		val schema22 = recording.copy(header = recording.header.copy(schemaVersion = 22))

		val verdict = runs.replay(schema22)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		val mismatch = (verdict as ReplayVerdict.Refused).mismatch
		assertThat(mismatch.field).isEqualTo(ReplayHeader.FIELD_SCHEMA_VERSION)
		assertThat(mismatch.recorded to mismatch.running, name = "versions").isEqualTo("22" to "54")
		assertThat(contextsCreated, name = "contexts created by the refused replay").isEqualTo(created)
	}

	/**
	 * Issue #1616: the bump to the running schema only added the R40 count, so a recording of the schema before it
	 * (52), whose figures lack the count, is replayed; the comparison takes the count as not recorded.
	 */
	@Test
	fun `a recording of the schema before the R40 count is replayed and compares equal`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val older =
			recording.copy(
				header = recording.header.copy(schemaVersion = RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION),
				outcome =
					recording.outcome.copy(figures = recording.outcome.figures - ReplayOutcome.CONFLICT_OVERLAP_FIGURES)
			)

		assertThat(older.header.schemaVersion, name = "older schema").isEqualTo(52)
		assertThat(
			older.outcome.figures.keys
				.intersect(ReplayOutcome.CONFLICT_OVERLAP_FIGURES),
			name = "R40 figures"
		).isEmpty()
		assertThat(runs.replay(older), name = "verdict").isInstanceOf(ReplayVerdict.Equal::class)
	}

	/** Issue #1714: schema 54 only added counters the replay does not compare, so a schema-53 recording is replayed. */
	@Test
	fun `a recording of the schema before the running one is replayed and compares equal`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val older = recording.copy(header = recording.header.copy(schemaVersion = RunRecordJsonWriter.SCHEMA_VERSION - 1))

		assertThat(older.header.schemaVersion, name = "older schema").isEqualTo(53)
		assertThat(runs.replay(older), name = "verdict").isInstanceOf(ReplayVerdict.Equal::class)
	}

	@Test
	fun `a recording of a schema older than the one before the R40 count is refused`() {
		val older = running.copy(schemaVersion = RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION - 1)

		assertThat(older.firstMismatch(running)?.field, name = "field").isEqualTo(ReplayHeader.FIELD_SCHEMA_VERSION)
	}

	@Test
	fun `a recording made by another build is refused naming both builds`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val created = contextsCreated

		val verdict = runs.replay(recording.copy(header = recording.header.copy(build = "0.9+0000000")))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		assertThat((verdict as ReplayVerdict.Refused).mismatch.field).isEqualTo(ReplayHeader.FIELD_BUILD)
		assertThat(verdict.message)
			.isEqualTo(
				"Replay refused: the recording's build is 0.9+0000000 but the running build has ${BuildIdentity.build}; " +
					"nothing was compared"
			)
		assertThat(contextsCreated, name = "contexts created by the refused replay").isEqualTo(created)
	}

	@Test
	fun `a recording made on another platform is refused naming both platforms`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val other = if (BuildIdentity.platform.startsWith("jvm")) "native/linux/x64" else "jvm/linux/amd64"

		val verdict = runs.replay(recording.copy(header = recording.header.copy(platform = other)))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		assertThat((verdict as ReplayVerdict.Refused).mismatch.field).isEqualTo(ReplayHeader.FIELD_PLATFORM)
		assertThat(verdict.message).contains("the recording's platform is $other")
		assertThat(verdict.message).contains("the running build has ${BuildIdentity.platform}")
	}

	@Test
	fun `a recording made with another idle bound is refused naming both bounds`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val created = contextsCreated

		val verdict = runs.replay(recording.copy(header = recording.header.copy(idleBoundSimSeconds = 600.0)))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		assertThat((verdict as ReplayVerdict.Refused).mismatch.field).isEqualTo(ReplayHeader.FIELD_IDLE_BOUND)
		assertThat(verdict.message)
			.isEqualTo(
				"Replay refused: the recording's idleBoundSimSeconds is 600.0 but the running build has " +
					"${IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS}; nothing was compared"
			)
		assertThat(contextsCreated, name = "contexts created by the refused replay").isEqualTo(created)
	}

	@Test
	fun `a recording without an idle bound is refused as unrecorded`() {
		val unrecorded = running.copy(idleBoundSimSeconds = null)

		val mismatch = unrecorded.firstMismatch(running)

		assertThat(mismatch?.field).isEqualTo(ReplayHeader.FIELD_IDLE_BOUND)
		assertThat(mismatch?.recorded).isEqualTo(ReplayHeader.UNRECORDED)
	}

	@Test
	fun `a recording without an idle bound is refused as unrecorded before any context is created`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val unrecorded = recording.copy(header = recording.header.copy(idleBoundSimSeconds = null))
		val created = contextsCreated

		val verdict = runs.replay(unrecorded)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		val refused = verdict as ReplayVerdict.Refused
		assertThat(refused.mismatch.field).isEqualTo(ReplayHeader.FIELD_IDLE_BOUND)
		assertThat(refused.mismatch.recorded).isEqualTo(ReplayHeader.UNRECORDED)
		assertThat(contextsCreated, name = "contexts created by the refused replay").isEqualTo(created)
	}

	@Test
	fun `a recording made with a non-default idle bound replays under the same bound`() {
		val bound = IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS * 2
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val withBound = recording.copy(header = recording.header.copy(idleBoundSimSeconds = bound))

		val verdict = runs.replay(withBound, running = running.copy(idleBoundSimSeconds = bound))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Equal::class)
	}

	@Test
	fun `a recording with the running build and platform is replayed`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)

		assertThat(runs.replay(recording)).isInstanceOf(ReplayVerdict.Equal::class)
	}

	@Test
	fun `a recording of another network file is refused naming the network file hash`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val otherNetwork = ReplayHeader.networkFileHash(NetworkResources.VYHYBNA_XML + " ")

		val verdict = runs.replay(recording.copy(header = recording.header.copy(networkFileHash = otherNetwork)))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Refused::class)
		assertThat((verdict as ReplayVerdict.Refused).mismatch.field).isEqualTo("networkFileHash")
		assertThat(verdict.message.startsWith("Replay refused: the recording's networkFileHash is $otherNetwork")).isTrue()
	}

	@Test
	fun `every header field is checked`() {
		val mismatches =
			listOf(
				// A newer schema: the one older schema before the R40 count is accepted (Issue #1616).
				running.copy(schemaVersion = running.schemaVersion + 1),
				running.copy(build = "0.9+0000000"),
				running.copy(platform = "other/os/arch"),
				running.copy(kdiscoVersion = "0.0.1"),
				running.copy(seed = running.seed + 1),
				running.copy(dtMax = 1.0),
				running.copy(networkFileHash = "fnv1a64:0"),
				running.copy(controlStepSimSeconds = 1.0),
				running.copy(stalenessBound = running.stalenessBound + 1),
				running.copy(idleBoundSimSeconds = 600.0)
			).map { it.firstMismatch(running)?.field }

		assertThat(mismatches).isEqualTo(
			listOf(
				"schemaVersion",
				"build",
				"platform",
				"kdiscoVersion",
				"seed",
				"Generator.DT_MAX",
				"networkFileHash",
				"controlStepSimSeconds",
				"K",
				"idleBoundSimSeconds"
			)
		)
	}

	@Test
	fun `the control step of the header is the one a shuntingLoop run takes`() {
		val stamps = mutableListOf<Pair<Long, Double>>()
		val recording =
			runs.record(
				HighLevelCommandSource { observation ->
					stamps += observation.tick to observation.snapshot.simTime
					emptyList()
				},
				lag = 0
			)

		val steps = stamps.zipWithNext { (_, earlier), (_, later) -> later - earlier }.distinct()

		assertThat(steps, name = "simulated seconds between published ticks")
			.isEqualTo(listOf(ReplayHeader.CONTROL_STEP_SIM_SECONDS))
		assertThat(recording.header.controlStepSimSeconds).isEqualTo(ReplayHeader.CONTROL_STEP_SIM_SECONDS)
	}

	@Test
	fun `only a build with a clean commit identity is pinned`() {
		assertThat(ReplayHeader.isPinnedBuild("1.0+54fcbc3eaa217fb076a9c2bf2edd7594287e1c54")).isTrue()
		assertThat(ReplayHeader.isPinnedBuild("development")).isFalse()
		assertThat(ReplayHeader.isPinnedBuild("1.0+unknown")).isFalse()
		assertThat(ReplayHeader.isPinnedBuild("1.0+?")).isFalse()
		assertThat(ReplayHeader.isPinnedBuild("1.0+54fcbc3e+dirty")).isFalse()
	}

	@Test
	fun `the network file hash is FNV-1a 64 of the UTF-8 text`() {
		assertThat(ReplayHeader.networkFileHash("")).isEqualTo("fnv1a64:cbf29ce484222325")
		assertThat(ReplayHeader.networkFileHash("a")).isEqualTo("fnv1a64:af63dc4c8601ec8c")
	}
}
