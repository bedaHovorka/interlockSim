/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import assertk.assertions.isZero
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.ExitPassBars
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The R6 reachability proof on `cervenyUjezd`, PR 1 of Issue #1584 (Goal 9B SP6.1): the scripted perfect dispatcher
 * ([ScriptedPlannerScripts.cervenyUjezdPerfect]) writes every command, with author `LLM`, on the inline scripted
 * twin ([runScriptedThroughQueue], O = N = D) with the `OrphanReservationSweeper` wired as in production. If this
 * run is not clean, no LLM can pass the R6 bar on this station.
 *
 * The clauses of ADR part 1b §1b.6 this PR proves:
 * - the run ends by natural completion, is clean by [CleanRunRule], and every [CountedAutomatic] row stays 0 (the
 *   eight rows: C1-C6, C13, C14), no action carries an author outside the allowed set (C8-C15 by construction,
 *   C7 keeps its author by design);
 * - `phantomReleaseCount == 0` and `phantomActCount == 0` on the wired sweeper;
 * - `EntryProbeSingleTargetTest` (`:core`) is green: it runs in the same gate.
 *
 * The exit floor is the ruling of 2026-12-08: the horizon is 600 simulated seconds and the bar is the
 * [ExitPassBars] entry of `cervenyUjezd`, written here before the script was tuned. That bar was measured on the
 * rule-based control arm, which may set the scissors pairs of limitation B6 (conflicting-routes rows not enforced,
 * Goal 4 issue #1540).
 *
 * The record of the excluded automatics E1–E9, the per-section E2 check and the R40 (1) assertion are PR 2 of
 * #1584. Deterministic: simulated time only, no wall clock, no Ollama.
 *
 * @since Issue #1584 (Goal 9B SP6.1)
 */
@Tag("integration-test")
@DisplayName("R6 reachability proof: the scripted perfect dispatcher runs cervenyUjezd clean (Issue #1584)")
class CervenyUjezdReachabilityProofTest : DispatcherKoinTestBase() {
	/** One scripted run on a fresh `cervenyUjezd` context, with every command the drain committed. */
	private class ProofRun(
		val run: ScriptedQueueRun,
		val commits: List<CommandCommit>
	)

	private fun run(planner: ScriptedPlanner): ProofRun {
		val commits = mutableListOf<CommandCommit>()
		val run =
			runScriptedThroughQueue(
				context = TestFixtures.newCervenyUjezdSimulationContext().tracked(),
				planner = planner,
				endTime = HORIZON_SECONDS,
				commitObserver = { commits += it }
			)
		return ProofRun(run, commits)
	}

	/**
	 * A planner that runs the perfect script and records each tick's commands by train ordinal into [into], so a
	 * second run can replay them as a fixed list and two runs can be compared although their train names differ.
	 */
	private fun recordingPerfectScript(into: MutableMap<Long, List<ScriptedCommand>>): ScriptedPlanner {
		val perfect = ScriptedPlannerScripts.cervenyUjezdPerfect()
		return ScriptedPlanner.ruleDriven(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT) { observation, trains ->
			perfect.commandsAt(observation).also { commands ->
				if (commands.isNotEmpty()) into[observation.tick] = commands.map { it.byOrdinal(trains) }
			}
		}
	}

	@Test
	fun `the perfect script runs cervenyUjezd to natural completion, clean, with every counted automatic at zero`() {
		val proof = run(ScriptedPlannerScripts.cervenyUjezdPerfect())
		val snapshot = proof.run.snapshot

		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.NATURAL_COMPLETION)
		assertThat(CleanRunRule.violations(snapshot), name = "clean-run violations").isEmpty()
		assertThat(CleanRunRule.isClean(snapshot), name = "clean").isTrue()
		assertThat(snapshot.commandSource)
			.isEqualTo(CommandSource(CommandSourceKind.SCRIPTED, ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT))
		// Clause 1 of §1b.6: zero counted automatics C1-C14, every row present.
		assertThat(snapshot.countedAutomatics, name = "counted automatics")
			.isEqualTo(CountedAutomatic.entries.associate { it.name to 0L })
		// Every author other than LLM and TIMEOUT_NOOP has zero actions; no action is unattributed.
		val others = snapshot.actionsByAuthor.filterKeys { it !in CleanRunRule.ALLOWED_AUTHORS.map(ActionAuthor::name) }
		assertThat(others.filterValues { it != 0L }, name = "actions of other authors").isEmpty()
		assertThat(
			snapshot.actionsByAuthor[ActionAuthor.LLM.name],
			name = "LLM actions"
		).isNotNull().isGreaterThanOrEqualTo(1L)
		assertThat(snapshot.unattributedApplies, name = "unattributed applies").isZero()
	}

	@Test
	fun `the perfect script meets the exit floor of the horizon ruling`() {
		// Written before the script was tuned (ruling of 2026-12-08): the horizon is the control arm's, 600 s, and the
		// bar is the cervenyUjezd entry of ExitPassBars, so a script that admits one train does not pass.
		assertThat(HORIZON_SECONDS, name = "horizon").isEqualTo(ExitPassBars.CONTROL_ARM_HORIZON_SECONDS.toLong())
		val bar = checkNotNull(ExitPassBars.barFor(ExampleNames.CERVENY_UJEZD)) { "cervenyUjezd has an exit bar" }

		val outcome = run(ScriptedPlannerScripts.cervenyUjezdPerfect()).run.snapshot.railwayOutcome
		val exitsByOwnInOut = checkNotNull(outcome.trainsExited) - checkNotNull(outcome.wrongExits)

		assertThat(exitsByOwnInOut, name = "exits by the timetabled InOut").isGreaterThanOrEqualTo(bar)
	}

	@Test
	fun `the wired sweeper swept every control step and reclaimed no phantom route`() {
		val run = run(ScriptedPlannerScripts.cervenyUjezdPerfect()).run
		val sweeper = checkNotNull(run.sweeper) { "The proof runs with the sweeper wired" }

		// Clause 3 of §1b.6. The sweep count shows the sweeper ran, so the zeros are not those of an unwired one.
		assertThat(sweeper.sweepCount, name = "sweeps").isEqualTo(run.controlTicks)
		assertThat(sweeper.phantomReleaseCount, name = "phantomReleaseCount").isZero()
		assertThat(sweeper.phantomActCount, name = "phantomActCount").isZero()
	}

	@Test
	fun `the run holds no RenewRoute command`() {
		val recorded = mutableMapOf<Long, List<ScriptedCommand>>()
		val proof = run(recordingPerfectScript(recorded))

		assertThat(recorded, name = "scripted ticks").isNotEmpty()
		assertThat(proof.commits.filter { it.command is LowLevelCommand.RenewRoute }, name = "renewals").isEmpty()
		assertThat(proof.commits, name = "committed commands").isNotEmpty()
	}

	@Test
	fun `two runs are byte-equal in railway outcome and in the commands written`() {
		val firstCommands = mutableMapOf<Long, List<ScriptedCommand>>()
		val secondCommands = mutableMapOf<Long, List<ScriptedCommand>>()
		val first = run(recordingPerfectScript(firstCommands)).run
		val second = run(recordingPerfectScript(secondCommands)).run

		assertThat(second.snapshot.railwayOutcome.withoutWallClock(), name = "railway outcome")
			.isEqualTo(first.snapshot.railwayOutcome.withoutWallClock())
		assertThat(second.railwayOutcome, name = "scripted railway outcome").isEqualTo(first.railwayOutcome)
		assertThat(second.snapshot.actionsByAuthor, name = "actions by author").isEqualTo(first.snapshot.actionsByAuthor)
		assertThat(secondCommands, name = "commands by tick and train ordinal").isEqualTo(firstCommands)
	}

	@Test
	fun `the same script with one command removed is not clean`() {
		val recorded = mutableMapOf<Long, List<ScriptedCommand>>()
		run(recordingPerfectScript(recorded))
		// The replay of the recorded commands is the perfect run again: the fixed list is the script, unrolled.
		val replay = run(ScriptedPlanner.fixedList(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT, recorded)).run
		assertThat(CleanRunRule.violations(replay.snapshot), name = "violations of the full replay").isEmpty()

		// Remove train 1's first route hop and keep everything else (ruling of the #1584a / #1657 fork, 2026-12-14):
		// train 1 is admitted and enters, then stands at the first signal it approaches at STOP for the rest of the
		// run, because the dispatcher never sets its departure route. An admitted train still on the network at the
		// end time makes every ending non-natural. The old variant (drop the admission, so the route set at the
		// entry is never travelled and expires as C1) is gone: #1657 refuses that route at translation.
		val firstHopMatch =
			recorded.entries
				.sortedBy { it.key }
				.firstNotNullOfOrNull { (_, commands) ->
					commands.firstOrNull { it is ScriptedCommand.ReservePath && it.ordinal == 1 }
				}
		// Named failure: an edit that drops the first ReservePath must say what the negative variant is missing, not
		// fail with a bare NoSuchElementException.
		val firstHop =
			checkNotNull(firstHopMatch) {
				"train 1 has no first ReservePath in the script: the negative variant needs exactly one to remove"
			}
		// One dispatcher decision: every copy of the same (ordinal, from, to) triple goes (a re-emission after a
		// refused attempt would be one).
		val copies = recorded.values.sumOf { commands -> commands.count { it == firstHop } }
		val withoutFirstHop = recorded.mapValues { (_, commands) -> commands.filter { it != firstHop } }
		val broken = run(ScriptedPlanner.fixedList(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT, withoutFirstHop)).run

		assertThat(firstHop, name = "train 1's first hop").isEqualTo(ScriptedCommand.ReservePath(1, "homeE1", "w33"))
		assertThat(copies, name = "copies of the first hop").isEqualTo(1)
		// Measured (deterministic): train 1 waits at homeE1 at STOP; its later hop w33 -> west_entry_1 is refused by
		// the kernel's contiguity check (not granted, so no C1 expiry), and after 180 s of waiting with no route
		// extension the train's process fails fatally, which ends the run before its end time.
		assertThat(broken.snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(CleanRunRule.violations(broken.snapshot), name = "violations without one command")
			.containsExactly(CleanRunRule.Violation.NOT_NATURAL_COMPLETION)
		assertThat(CleanRunRule.isClean(broken.snapshot), name = "clean without one command").isEqualTo(false)
		// Keeps #1657 visible: no route of train 1 is granted ahead of it and left to expire (row C1).
		assertThat(broken.snapshot.countedAutomatics, name = "counted automatics")
			.isEqualTo(CountedAutomatic.entries.associate { it.name to 0L })
		assertThat(broken.railwayOutcome.trainsExited, name = "trains exited")
			.isLessThan(broken.railwayOutcome.trainsEntered)
	}

	private companion object {
		/** The horizon of the ruling of 2026-12-08, in simulated seconds: the control arm's. */
		const val HORIZON_SECONDS: Long = 600L

		/** The outcome without its wall-clock fields, which differ between two equal runs. */
		fun RailwayOutcome.withoutWallClock(): RailwayOutcome = copy(wallSeconds = null, realTimeRatio = null)

		/** This command as a fixed-list [ScriptedCommand] that names its train by generation ordinal. */
		fun HighLevelCommand.byOrdinal(trains: GeneratedTrains): ScriptedCommand =
			when (this) {
				is HighLevelCommand.ApproveTrain -> ScriptedCommand.ApproveTrain(trains.ordinalOrFail(train))
				is HighLevelCommand.ReservePath ->
					ScriptedCommand.ReservePath(trains.ordinalOrFail(train), fromSemaphoreName, toTargetName)
				else -> error("The perfect script writes only admissions and reservations; got $this")
			}

		fun GeneratedTrains.ordinalOrFail(name: String): Int =
			checkNotNull(ordinalOf(name)) { "Train '$name' was not seen in the queue before its command" }
	}
}
