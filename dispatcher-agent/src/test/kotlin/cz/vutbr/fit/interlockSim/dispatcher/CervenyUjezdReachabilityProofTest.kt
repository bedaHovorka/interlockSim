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
import assertk.assertions.contains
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
import cz.vutbr.fit.interlockSim.context.navigation.buildConflictingRoutesView
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.ExitPassBars
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ExcludedAutomaticsRecord
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ExcludedAutomaticsRecorder
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ExcludedEvent
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ExcludedRow
import cz.vutbr.fit.interlockSim.dispatcher.testutil.Predecessor
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutesView
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.ScriptedCommand
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The R6 reachability proof on `cervenyUjezd`, Issue #1584 (Goal 9B SP6.1): the scripted perfect dispatcher
 * ([ScriptedPlannerScripts.cervenyUjezdPerfect]) writes every command, with author `LLM`, on the inline scripted
 * twin ([wireScriptedThroughQueue], O = N = D) with the `OrphanReservationSweeper` wired as in production. If this
 * run is not clean, no LLM can pass the R6 bar on this station.
 *
 * All four clauses of ADR part 1b §1b.6:
 * - the run ends by natural completion, is clean by [CleanRunRule], and every [CountedAutomatic] row stays 0 (the
 *   eight rows: C1-C6, C13, C14), no action carries an author outside the allowed set (C8-C15 by construction,
 *   C7 keeps its author by design);
 * - every excluded automatic E1–E9 is recorded with its predecessor ([ExcludedAutomaticsRecorder], PR 2), and an
 *   event with a missing predecessor fails the proof;
 * - `phantomReleaseCount == 0` and `phantomActCount == 0` on the wired sweeper, which never called
 *   `releaseRouteDetailed` (R38);
 * - `EntryProbeSingleTargetTest` (`:core`) is green: it runs in the same gate.
 *
 * PR 2 adds the per-section E2 check and the no-residue check (ADR part 1b O2) for every exited train, and the R40
 * (1) assertion after the drain of every control step, read through the public view of #1592: the perfect script
 * never makes a not-enforced conflicting pair live at once, and the control arm's rule without that guard does.
 *
 * The exit floor is the ruling of 2026-12-08: the horizon is 600 simulated seconds and the bar is the
 * [ExitPassBars] entry of `cervenyUjezd`, written here before the script was tuned. That bar was measured on the
 * rule-based control arm, which sets the scissors pairs of limitation B6 (conflicting-routes rows not enforced,
 * Goal 4 issue #1540); the guarded perfect script still exits all 19 trains.
 *
 * Deterministic: simulated time only, no wall clock, no Ollama.
 *
 * @since Issue #1584 (Goal 9B SP6.1)
 */
@Tag("integration-test")
@DisplayName("R6 reachability proof: the scripted perfect dispatcher runs cervenyUjezd clean (Issue #1584)")
class CervenyUjezdReachabilityProofTest : DispatcherKoinTestBase() {
	/**
	 * One scripted run on a fresh `cervenyUjezd` context, with every command the drain committed and the record of
	 * the excluded automatics (PR 2).
	 */
	private class ProofRun(
		val run: ScriptedQueueRun,
		val commits: List<CommandCommit>,
		val record: ExcludedAutomaticsRecord
	)

	/** The tables the perfect script reads, built at wiring on the run's own context (R40 (1)). */
	private class Tables(
		val routeTable: RouteTable,
		val conflicts: ConflictingRoutesView
	)

	private fun run(planner: (Tables) -> ScriptedPlanner): ProofRun {
		val context = TestFixtures.newCervenyUjezdSimulationContext().tracked()
		context.getInOuts()
		val tables = Tables(buildRouteTable(context), buildConflictingRoutesView(context))
		val commits = mutableListOf<CommandCommit>()
		var loop: ShuntingLoop? = null
		val recorder =
			ExcludedAutomaticsRecorder(
				context,
				admitted = { checkNotNull(loop).getApprovedTrains().map { it.name } },
				conflictingRoutes = tables.conflicts
			).attach()
		val wiring =
			wireScriptedThroughQueue(
				context = context,
				planner = planner(tables),
				endTime = HORIZON_SECONDS,
				commitObserver = { commits += it },
				stepObserver = recorder
			)
		loop = wiring.loop
		val run = wiring.run()
		return ProofRun(run, commits, recorder.record())
	}

	/** The perfect script on [tables]. */
	private fun perfect(tables: Tables): ScriptedPlanner =
		ScriptedPlannerScripts.cervenyUjezdPerfect(tables.routeTable, tables.conflicts)

	/**
	 * A planner that runs the perfect script and records each tick's commands by train ordinal into [into], so a
	 * second run can replay them as a fixed list and two runs can be compared although their train names differ.
	 */
	private fun recordingPerfectScript(
		tables: Tables,
		into: MutableMap<Long, List<ScriptedCommand>>
	): ScriptedPlanner {
		val perfect = perfect(tables)
		return ScriptedPlanner.ruleDriven(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT) { observation, trains ->
			perfect.commandsAt(observation).also { commands ->
				if (commands.isNotEmpty()) into[observation.tick] = commands.map { it.byOrdinal(trains) }
			}
		}
	}

	@Test
	fun `the perfect script runs cervenyUjezd to natural completion, clean, with every counted automatic at zero`() {
		val proof = run(::perfect)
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

		val outcome = run(::perfect).run.snapshot.railwayOutcome
		val exitsByOwnInOut = checkNotNull(outcome.trainsExited) - checkNotNull(outcome.wrongExits)

		assertThat(exitsByOwnInOut, name = "exits by the timetabled InOut").isGreaterThanOrEqualTo(bar)
	}

	@Test
	fun `the wired sweeper swept every control step and reclaimed no phantom route`() {
		val run = run(::perfect).run
		val sweeper = checkNotNull(run.sweeper) { "The proof runs with the sweeper wired" }

		// Clause 3 of §1b.6. The sweep count shows the sweeper ran, so the zeros are not those of an unwired one.
		assertThat(sweeper.sweepCount, name = "sweeps").isEqualTo(run.controlTicks)
		assertThat(sweeper.phantomReleaseCount, name = "phantomReleaseCount").isZero()
		assertThat(sweeper.phantomActCount, name = "phantomActCount").isZero()
		// R38 (ruling of 2026-12-12): the spy on the sweeper's actuator shows it never asked for a release, so no
		// refusal can hide behind the zeros either.
		assertThat(run.sweeperReleaseCalls, name = "releaseRouteDetailed calls of the sweeper").isZero()
	}

	@Test
	fun `every excluded automatic E1-E9 of the run is recorded with a chained predecessor`() {
		val record = run(::perfect).record

		// Clause 2 of §1b.6. The record is a list the test reads, never log text.
		assertThat(record.events, name = "excluded automatics").isNotEmpty()
		assertThat(record.chainViolations(), name = "events without a chained predecessor").isEmpty()
		assertThat(record.unchained, name = "state changes no command and no E-row explains").isEmpty()
		// The rows the perfect run exercises: release on passage, signal drops, switch claims with their release
		// and every admitted train's entry probe.
		for (row in listOf(ExcludedRow.E1, ExcludedRow.E3, ExcludedRow.E4, ExcludedRow.E9)) {
			assertThat(record.eventsOf(row), name = "$row events").isNotEmpty()
		}
		assertThat(record.eventsOf(ExcludedRow.E7), name = "E7 events (the script holds no train)").isEmpty()
	}

	@Test
	fun `an excluded automatic whose predecessor is missing fails the proof`() {
		val record = run(::perfect).record
		val firstProbe = record.eventsOf(ExcludedRow.E9).first()
		val admission = firstProbe.predecessor as Predecessor.Command

		// The first train's entry probe names its approve_train. Without that command in the run, the probe and
		// every event chained to it through the grant have no predecessor, and the proof fails.
		val violations = record.chainViolations(record.withoutCommand(admission))
		assertThat(violations, name = "violations without the first admission").isNotEmpty()
		assertThat(violations.first(), name = "first violation").contains("E9")

		// An event recorded with no predecessor at all fails the same check.
		val orphan =
			ExcludedAutomaticsRecord(
				events = listOf(ExcludedEvent(0, ExcludedRow.E1, 1.0, "Train #1", "(0,0)-(1,0)", predecessor = null)),
				llmCommands = emptySet(),
				unchained = emptyList(),
				e2OutsideRoute = emptyList(),
				residue = emptyList(),
				tornDown = emptySet(),
				notEnforcedLive = emptyList(),
				steps = 1
			)
		assertThat(orphan.chainViolations(), name = "violations of an event without predecessor").isNotEmpty()
	}

	@Test
	fun `every exited train frees only its travelled route at exit and leaves no residue`() {
		val proof = run(::perfect)
		val record = proof.record

		// ADR part 1b O2 and the per-section E2 check of §1b.6.
		assertThat(record.e2OutsideRoute, name = "E2 releases outside the travelled route").isEmpty()
		assertThat(record.residue, name = "sections or switch claims held after the exit").isEmpty()
		// The no-residue check ran for every train that exited, so its empty list covers them all.
		val exited = checkNotNull(proof.run.snapshot.railwayOutcome.trainsExited)
		assertThat(record.tornDown.size.toLong(), name = "exited trains checked after their teardown").isEqualTo(exited)
	}

	@Test
	fun `no not-enforced conflicting pair is live after the drain of any control step`() {
		val proof = run(::perfect)

		// R40 (1), read through the public view of #1592 (ConflictingRoutePair.enforced == false).
		assertThat(proof.record.steps, name = "control steps checked").isEqualTo(proof.run.controlTicks)
		assertThat(proof.record.notEnforcedLive, name = "not-enforced pairs live at once").isEmpty()
	}

	@Test
	fun `the R40 assertion fails for a script that sets a not-enforced pair`() {
		// The control arm's rule without the guard sets the scissors pair homeW1->e32 | homeW2->e31 at once.
		val record = run { ScriptedPlannerScripts.cervenyUjezdControlRule() }.record

		assertThat(record.notEnforcedLive, name = "not-enforced pairs live at once").isNotEmpty()
		assertThat(record.notEnforcedLive.joinToString("\n"), name = "the scissors pair")
			.contains("homeW1→e32[vW1:BRANCH,vW4:BRANCH,vW6:MAIN]|homeW2→e31[vW2:BRANCH,vW3:BRANCH,vW5:MAIN]")
	}

	@Test
	fun `the run holds no RenewRoute command`() {
		val recorded = mutableMapOf<Long, List<ScriptedCommand>>()
		val proof = run { recordingPerfectScript(it, recorded) }

		assertThat(recorded, name = "scripted ticks").isNotEmpty()
		assertThat(proof.commits.filter { it.command is LowLevelCommand.RenewRoute }, name = "renewals").isEmpty()
		assertThat(proof.commits, name = "committed commands").isNotEmpty()
	}

	@Test
	fun `two runs are byte-equal in railway outcome and in the commands written`() {
		val firstCommands = mutableMapOf<Long, List<ScriptedCommand>>()
		val secondCommands = mutableMapOf<Long, List<ScriptedCommand>>()
		val first = run { recordingPerfectScript(it, firstCommands) }.run
		val second = run { recordingPerfectScript(it, secondCommands) }.run

		assertThat(second.snapshot.railwayOutcome.withoutWallClock(), name = "railway outcome")
			.isEqualTo(first.snapshot.railwayOutcome.withoutWallClock())
		assertThat(second.railwayOutcome, name = "scripted railway outcome").isEqualTo(first.railwayOutcome)
		assertThat(second.snapshot.actionsByAuthor, name = "actions by author").isEqualTo(first.snapshot.actionsByAuthor)
		assertThat(secondCommands, name = "commands by tick and train ordinal").isEqualTo(firstCommands)
	}

	@Test
	fun `the same script with one command removed is not clean`() {
		val recorded = mutableMapOf<Long, List<ScriptedCommand>>()
		run { recordingPerfectScript(it, recorded) }
		// The replay of the recorded commands is the perfect run again: the fixed list is the script, unrolled.
		val replay = run { ScriptedPlanner.fixedList(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT, recorded) }.run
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
		val broken = run { ScriptedPlanner.fixedList(ScriptedPlannerScripts.CERVENY_UJEZD_PERFECT, withoutFirstHop) }.run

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
				is HighLevelCommand.ApproveTrain -> {
					ScriptedCommand.ApproveTrain(trains.ordinalOrFail(train))
				}

				is HighLevelCommand.ReservePath -> {
					ScriptedCommand.ReservePath(trains.ordinalOrFail(train), fromSemaphoreName, toTargetName)
				}

				else -> {
					error("The perfect script writes only admissions and reservations; got $this")
				}
			}

		fun GeneratedTrains.ordinalOrFail(name: String): Int =
			checkNotNull(ordinalOf(name)) { "Train '$name' was not seen in the queue before its command" }
	}
}
