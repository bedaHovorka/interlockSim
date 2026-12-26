/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1581 (ADR part 1 P4, part 2 §2.5): the commit-time far-side check of a give-way hold at the drain D reads
 * the state after the earlier commands of the same drain, not the snapshot published before the drain.
 *
 * The drains carry low-level commands straight to the executor (no translation at N), so the check at D is what
 * decides. On `shuntingLoop` (`vyhybna.xml`) the second generated train T (A -> B) is admitted first and stops at
 * `doB2` on station track 2; then the first generated train X (B -> A) is admitted at `B`. While X still runs to
 * `zB`, its route `doA1 -> A` (over the switch `vA`) is two routes ahead of its head, so its release is immediate,
 * and the route `zB -> doA1` right ahead of its head is approach-locked, so its release is deferred. T is held at
 * `doB2` for X, clear of a point of X's way.
 *
 * With [RouteTable.EMPTY] only X's live routes and origins say whether X will pass the point; with the table of
 * [RouteTableBuilder.build] a chain from X's origin to its exit `A` does too.
 */
class HoldFarSideDrainStateTest : CommonKoinTestBase() {
	/** What a run of [runCrossing] saw. */
	private class Seen {
		val commits = mutableListOf<CommandCommit>()

		/** Whether the published snapshot and the arm's perception snapshot were the same objects after each drain. */
		val publishedUnchanged = mutableListOf<Boolean>()

		fun holdResult(): CommitResult? = commits.lastOrNull { it.command is LowLevelCommand.Hold }?.result

		fun releaseResult(): CommitResult? = commits.lastOrNull { it.command is LowLevelCommand.ReleaseRoute }?.result
	}

	/**
	 * Runs the crossing on `vyhybna.xml` with [routeTable]. [whenXEntered] gives the drain of the tick at which X
	 * first holds a route (its entry route `B -> zB`), [nextTick] the drain of the tick after it; both get the
	 * published snapshot of their tick and the names of T and X.
	 */
	private fun runCrossing(
		routeTable: (DefaultSimulationContext) -> RouteTable,
		whenXEntered: (DispatchLoopSnapshot, String, String) -> List<LowLevelCommand>,
		nextTick: (DispatchLoopSnapshot, String, String) -> List<LowLevelCommand> = { _, _, _ -> emptyList() }
	): Seen {
		val context: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		val table = routeTable(context)
		val actuator = DefaultNetworkActuatorPort(env = context)
		// The arm factory every production wiring uses (Issue #1582), so its hold port reads the drain state too.
		val execution = loop.armCommandExecution(context, table, actuator)
		val queue = LowLevelCommandQueue()
		val drain = LowLevelDrain(queue, execution.executor)
		val perception = DefaultNetworkPerceptionPort(env = context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perception::captureSnapshot
		val trains = GeneratedTrains()
		val seen = Seen()
		var stage = 0

		// The one control step of the crossing (Issue #1581 review): extracted from the ControlStepListener
		// closure, behavior identical by pure statement movement.
		fun controlStep() {
			val planning = loop.latestDispatchLoopSnapshot()
			trains.observe(planning)
			val commands = crossingStep(stage, planning, trains, whenXEntered, nextTick)
			if (commands.isNotEmpty()) {
				stage++
				val numbered = commands.mapIndexed { index, command -> command.withParentSeq(index.toLong()) }
				queue.post(LowLevelBatch(planning.tick, planning.tick, planning.tick, numbered))
			}
			val publishedBefore = loop.latestDispatchLoopSnapshot().snapshot
			val perceivedBefore: SimulationSnapshot = perception.snapshot()
			drain.drainAt(planning.tick) { commit ->
				seen.commits += commit
				loop.applyInlineCommit(commit)
			}
			if (commands.isNotEmpty()) {
				seen.publishedUnchanged +=
					loop.latestDispatchLoopSnapshot().snapshot === publishedBefore &&
					perception.snapshot() === perceivedBefore
			}
		}
		loop.controlStepListener = ControlStepListener { controlStep() }
		context.setMainProcess(loop)
		context.run()
		return seen
	}

	/** The commands of [stage] at [planning]: empty while the stage's condition does not hold yet. */
	private fun crossingStep(
		stage: Int,
		planning: DispatchLoopSnapshot,
		trains: GeneratedTrains,
		whenXEntered: (DispatchLoopSnapshot, String, String) -> List<LowLevelCommand>,
		nextTick: (DispatchLoopSnapshot, String, String) -> List<LowLevelCommand>
	): List<LowLevelCommand> {
		if (trains.count < 2) return emptyList()
		val x = trains.nameOf(1)
		val t = trains.nameOf(2)
		val routes = planning.snapshot.routes
		val ofT = routes.filter { it.trainId == t }
		return when (stage) {
			0 -> {
				listOf(admit(t))
			}

			1 -> {
				if (ofT.isNotEmpty()) listOf(setRoute(t, "zA", "doB2")) else emptyList()
			}

			// T stands on station track 2: only its last route is left, with no point behind its head.
			2 -> {
				if (ofT.size == 1 && ofT.single().fromName == "zA" && ofT.single().innerPointNames.isEmpty()) {
					listOf(admit(x))
				} else {
					emptyList()
				}
			}

			3 -> {
				if (routes.any { it.trainId == x }) whenXEntered(planning, t, x) else emptyList()
			}

			4 -> {
				nextTick(planning, t, x)
			}

			else -> {
				emptyList()
			}
		}
	}

	private fun admit(train: String) = LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, 0L)

	private fun setRoute(
		train: String,
		from: String,
		to: String
	) = LowLevelCommand.SetRoute(
		train,
		from,
		to,
		routeKey = null,
		precondition = null,
		countsBlockTransition = true,
		author = ActionAuthor.LLM,
		parentSeq = 0L
	)

	private fun holdFor(
		t: String,
		x: String,
		point: String
	) = LowLevelCommand.Hold(t, HoldRelease.AfterTrainClears(x, point), ActionAuthor.LLM, 0L)

	private fun release(
		planning: DispatchLoopSnapshot,
		x: String,
		from: String
	) = LowLevelCommand.ReleaseRoute(
		planning.snapshot.routes
			.single { it.trainId == x && it.fromName == from }
			.routeId,
		ActionAuthor.LLM,
		0L
	)

	private fun LowLevelCommand.withParentSeq(seq: Long): LowLevelCommand =
		when (this) {
			is LowLevelCommand.AdmitTrain -> copy(parentSeq = seq)
			is LowLevelCommand.SetRoute -> copy(parentSeq = seq)
			is LowLevelCommand.Hold -> copy(parentSeq = seq)
			is LowLevelCommand.ReleaseRoute -> copy(parentSeq = seq)
			else -> this
		}

	/** X sets both routes to `A` at once; on the next tick the route over `vA` is cancelled, then T is held. */
	private fun immediateReleaseThenHold(routeTable: (DefaultSimulationContext) -> RouteTable): Seen =
		runCrossing(
			routeTable,
			whenXEntered = { _, _, x -> listOf(setRoute(x, "zB", "doA1"), setRoute(x, "doA1", "A")) },
			nextTick = { planning, t, x -> listOf(release(planning, x, "doA1"), holdFor(t, x, "vA")) }
		)

	/** X's routes over `vA` are set in the same drain as the hold, before it. */
	private fun setThenHold(routeTable: (DefaultSimulationContext) -> RouteTable): Seen =
		runCrossing(
			routeTable,
			whenXEntered = { _, t, x -> listOf(setRoute(x, "zB", "doA1"), setRoute(x, "doA1", "A"), holdFor(t, x, "vA")) }
		)

	private fun assertImmediateRelease(seen: Seen) {
		val release = seen.releaseResult()
		assertThat(release, name = "the cancel of X's route over vA")
			.isNotNull()
			.isInstanceOf(CommitResult.RouteReleased::class)
		assertThat((release as CommitResult.RouteReleased).release.deferredBlockIds, name = "deferred blocks").isEmpty()
	}

	@Test
	fun `with the empty table an immediate release of X's only route over P earlier in the drain drops the hold`() {
		val seen = immediateReleaseThenHold { RouteTable.EMPTY }

		assertImmediateRelease(seen)
		val hold = seen.holdResult()
		assertThat(hold, name = "the hold at D").isNotNull().isInstanceOf(CommitResult.Refused::class)
		val denial = (hold as CommitResult.Refused).denial
		assertThat(denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(denial.detail).contains("can no longer pass 'vA'")
	}

	@Test
	fun `with the empty table a route of X over P set earlier in the drain lets the hold stand`() {
		val seen = setThenHold { RouteTable.EMPTY }

		assertThat(seen.holdResult(), name = "the hold at D").isEqualTo(CommitResult.Held)
	}

	@Test
	fun `with the route table X can still set its way over P again after the release and the hold stands`() {
		val seen = immediateReleaseThenHold { RouteTableBuilder.build(it) }

		assertImmediateRelease(seen)
		assertThat(seen.holdResult(), name = "the hold at D").isEqualTo(CommitResult.Held)
	}

	@Test
	fun `with the route table a route of X over P set earlier in the drain lets the hold stand`() {
		val seen = setThenHold { RouteTableBuilder.build(it) }

		assertThat(seen.holdResult(), name = "the hold at D").isEqualTo(CommitResult.Held)
	}

	@Test
	fun `a deferred release keeps X's route live and the hold for a point on it stands`() {
		val seen =
			runCrossing(
				{ RouteTable.EMPTY },
				whenXEntered = { _, _, x -> listOf(setRoute(x, "zB", "doA1")) },
				nextTick = { planning, t, x -> listOf(release(planning, x, "zB"), holdFor(t, x, "doB1")) }
			)

		val release = seen.releaseResult()
		assertThat(release, name = "the cancel of X's route ahead of its head")
			.isNotNull()
			.isInstanceOf(CommitResult.RouteReleased::class)
		assertThat((release as CommitResult.RouteReleased).release.deferredBlockIds, name = "deferred blocks")
			.isNotEmpty()
		assertThat(seen.holdResult(), name = "the hold at D").isEqualTo(CommitResult.Held)
	}

	@Test
	fun `the far-side read at D leaves the published snapshot and the arm's perception snapshot as they were`() {
		val seen = immediateReleaseThenHold { RouteTable.EMPTY }

		assertThat(seen.publishedUnchanged, name = "drains with commands").isNotEmpty()
		assertThat(seen.publishedUnchanged.all { it }, name = "unchanged after every drain").isEqualTo(true)
	}

	@Test
	fun `the published snapshot is the same object before and after a drain with a hold`() {
		val seen = setThenHold { RouteTable.EMPTY }

		assertThat(seen.holdResult()).isSameInstanceAs(CommitResult.Held)
		assertThat(seen.publishedUnchanged.all { it }, name = "unchanged after every drain").isEqualTo(true)
	}
}
