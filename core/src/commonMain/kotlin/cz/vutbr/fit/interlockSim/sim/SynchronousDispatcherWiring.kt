/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.ArmLoopHooks
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HighLevelCommandSource
import cz.vutbr.fit.interlockSim.command.InlineCommandPipeline
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.metrics.wireConflictOverlapCount
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Wires a [ShuntingLoop] to a [RuleBasedDispatcher] that decides **and applies
 * synchronously on the kDisco sim thread**, once per iteration.
 *
 * ## Why this exists (SP0.11 follow-up)
 *
 * The SP0.11 thin-shell refactor (Issue #733) removed all admission and
 * route-reservation policy from [ShuntingLoop]. The full asynchronous stack
 * (queue + applier + off-kernel driver thread, wired by `:desktop-ui`'s
 * `ExampleRegistry.wireDispatcherAgent`) is JVM-only and lives in
 * `:dispatcher-agent`. Consumers that cannot or need not run the async stack —
 * the `:fast-sim` native CLI and every test that runs a bare `ShuntingLoop` —
 * use this synchronous wiring instead; without it a bare loop admits zero trains.
 *
 * ## Semantics
 *
 * Identical decision logic to production ([RuleBasedDispatcher]). Each
 * [ShuntingLoop.iteration] publishes one fresh observation snapshot, then the
 * control-step listener decides and applies synchronously on the kDisco sim
 * thread in the same tick — admission and path-advancement together, pre-hold
 * (the SP0.11 single-observation-per-tick model, Issue #733). Because
 * observation and application are never decoupled across threads, the
 * duplicate-decision races the async driver needs guards for (PR #740,
 * Issue #742) cannot occur here by construction, and runs are fully deterministic.
 *
 * ## One pipeline on one thread (Issue #1480)
 *
 * Each command goes the way of every arm: the translator
 * against the tick's published snapshot, the low-level queue and its drain, all inside the control step
 * ([InlineCommandPipeline]), so O = N = D. The commands reach the ports through [NetworkCommandExecutor],
 * the executor the agent stack uses too; this wiring keeps only the loop's own counters and the run-end
 * accounting ([applyInlineCommit]), as before. Each decision is translated as its own one-command batch,
 * in decision order, so a bad argument drops only that decision, as before.
 *
 * ## SP4.3 reactive train policy
 *
 * After applying dispatcher decisions (admission, path reservation), the
 * [TrainDecisionPolicy] is applied once per approved train:
 * 1. The train's first-person [cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading]
 *    is read live from the sim thread (after any signal changes from the dispatcher).
 * 2. [TrainDecisionPolicy.decide] computes the [TrainAccelerationDecision], then
 *    [cz.vutbr.fit.interlockSim.ports.TrainActuatorPort.setTargetSpeed] applies it for that train. With STOP
 *    ahead the default policy decides no speed, and the engine keeps its own approach (Issue #2011).
 *
 * Applying the reactive policy AFTER dispatcher decisions ensures the perception
 * reflects the most up-to-date signal aspects for this tick.  Trains with no cleared
 * path ahead are silently skipped by [Train.setTargetSpeed]'s internal safety gate.
 *
 * Usage (before `context.run()`):
 * ```kotlin
 * val loop = ShuntingLoop(context, endTime)
 * wireSynchronousDispatcher(context, loop)
 * context.setMainProcess(loop)
 * context.run()
 * ```
 *
 * @param env The simulation context backing the ports and the switch reading the executor refuses a
 *   `SetSwitch` on
 * @param loop The loop to wire; its [ShuntingLoop.snapshotCaptureHook] and
 *   [ShuntingLoop.controlStepListener] are overwritten
 * @param maxConcurrentTrains Admission cap, defaults to the loop's station capacity
 *   ([ShuntingLoop.stationCapacity]: 2 on `vyhybna.xml`, the topology value elsewhere — the
 *   vyhybna default [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS] does not leak into other
 *   stations, Issue #1162)
 * @param trainDecisionPolicy SP4.3 (Issue #565): per-train reactive acceleration policy,
 *   applied once per approved train after dispatcher decisions.  Defaults to
 *   [AlgorithmicTrainDecisionPolicy].  Pass a custom implementation to spy on or
 *   replace the algorithmic acceleration logic in tests.
 * @param commitObserver sees every drained command with its O, N and D stamps (Issue #1480); tests pin
 *   O = N = D with it
 * @return the wired dispatcher (Issue #1162: lets a caller read the admission cap it got)
 * @since Issue #733 / #742 follow-up (SP0.11 green-up); SP4.3 (#565) adds [trainDecisionPolicy];
 *   Issue #1459 drops the `interlockingFacade` parameter: the port is built as
 *   `DefaultNetworkActuatorPort(env)`, exactly as the dispatcher-agent Koin module builds it, so
 *   `:fast-sim`, the `*Sync` examples and the agent stack run the same code from the endpoint name
 *   to [cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.reservePath] (SP3.1 #1456
 *   Q3). No Koin lookup is made here.
 */
fun wireSynchronousDispatcher(
	env: SimulationContext,
	loop: ShuntingLoop,
	maxConcurrentTrains: Int = loop.stationCapacity,
	trainDecisionPolicy: TrainDecisionPolicy = AlgorithmicTrainDecisionPolicy(),
	commitObserver: (CommandCommit) -> Unit = {}
): RuleBasedDispatcher {
	val perceptionPort =
		DefaultNetworkPerceptionPort(
			env = env,
			activeTrains = loop::getApprovedTrains
		)
	val actuatorPort = DefaultNetworkActuatorPort(env = env)
	// Issue #1483 (ADR part 2 §2.5): the hold port of this arm, evaluated by the loop at every control step. The
	// rule-based dispatcher never holds, so its hold table stays empty and the evaluation is a no-op. Issue #1582:
	// built with the executor by the shared factory. Issue #1588 (owner ruling R44): a rule-based arm sends no V2
	// command and no hold, so it takes no route table and keeps the empty one; no table is built here.
	val pipeline = inlinePipeline(loop, env, actuatorPort, RouteTable.EMPTY, commitObserver)
	val dispatcher = RuleBasedDispatcher(maxConcurrentTrains = maxConcurrentTrains)
	// Issue #1304: the cap this dispatcher decides with, next to the station's topology capacity.
	env
		.getMetricsServices()
		.getMetricsCollectionService()
		.recordCapacity(dispatcher.maxConcurrentTrains, loop.topologyCapacity)
	// Issue #1616: the R40 count, a passive observer of the kernel's events, recorded in the run JSON of every arm.
	wireConflictOverlapCount(env)

	loop.snapshotCaptureHook = perceptionPort::captureSnapshot
	loop.controlStepListener =
		ControlStepListener {
			val observation =
				DispatchObservation(
					snapshot = perceptionPort.snapshot(),
					unapprovedTrains = loop.getQueuedTrains(),
					innerBlockInputs = loop.getInnerBlockInputs(),
					outerBlockInputs = loop.getOuterBlockInputs()
				)
			val planning = loop.latestDispatchLoopSnapshot()
			// Issue #1484: the emergency channel is drained at every control step, first; a no-op when empty.
			pipeline.drainEmergency(planning.tick) { commit -> loop.applyInlineCommit(commit) }
			dispatcher.decide(observation).forEachIndexed { index, decision ->
				// Same per-decision exception isolation as DispatchDecisionApplier
				// (dispatcher-agent) — see that class's onControlStep() KDoc for the full
				// incident. Not reachable via RuleBasedDispatcher today (it emits only admissions and
				// hop reservations, no command an LLM-hallucinated argument could poison), but kept
				// consistent in case this synchronous path is ever wired to an LLM dispatcher.
				try {
					applyDecision(decision, loop, pipeline, planning, index.toLong())
				} catch (e: IllegalArgumentException) {
					logger.warn(e) {
						"wireSynchronousDispatcher: dropping decision ${decision::class.simpleName} — " +
							"invalid argument(s): ${e.message}"
					}
				}
			}
			// SP4.3: apply reactive train decisions for each active train (Issue #565).
			// The perception is read live (post-dispatcher) so signal changes from
			// admission/reservation this tick are visible.
			applyTrainDecisions(loop, perceptionPort, trainDecisionPolicy)
		}
	return dispatcher
}

/**
 * Wires a [HighLevelCommandSource] as [loop]'s only dispatcher, inline (Issue #1480; ADR part 1 §3.4 of
 * #1474): once per control step, on the simulation thread, after the tick's observation is published,
 * the source's commands go to the translator directly, with no high-level hand-off, then through the
 * low-level queue and its drain in the same step, so O = N = D. This is the CI twin of an LLM arm: the
 * scripted source of Issue #1479 runs through it, with author [author] (`LLM`, ruling Q2 of #1474).
 * The loop's counters and the run-end accounting are kept as in [wireSynchronousDispatcher], and so is the
 * hold port ([DefaultTrainLifecyclePort], the loop's hold evaluator, on the same actuator, Issue #1483).
 *
 * @param routeTable the route table the translator and the hold port read: the table built at wiring by
 *   [cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable], before `run()` (Issue #1588, owner ruling R44:
 *   the scripted twin of the LLM arm reads the table the LLM arm reads; it has no empty default)
 * @param commitObserver sees every drained command with its O, N and D stamps
 */
fun wireInlineCommandSource(
	env: SimulationContext,
	loop: ShuntingLoop,
	source: HighLevelCommandSource,
	routeTable: RouteTable,
	author: ActionAuthor = ActionAuthor.LLM,
	commitObserver: (CommandCommit) -> Unit = {}
) {
	val perceptionPort = DefaultNetworkPerceptionPort(env = env, activeTrains = loop::getApprovedTrains)
	val actuatorPort = DefaultNetworkActuatorPort(env = env)
	// Issue #1483: the hold port on the same actuator, evaluated by the loop at every control step, as in
	// wireSynchronousDispatcher, so a scripted hold_train holds and a release_hold ends it (Issue #1582: from the
	// shared factory).
	val pipeline = inlinePipeline(loop, env, actuatorPort, routeTable, commitObserver)
	// Issue #1616: the scripted twin records the R40 count, as the LLM arm does.
	wireConflictOverlapCount(env)
	loop.snapshotCaptureHook = perceptionPort::captureSnapshot
	loop.controlStepListener =
		ControlStepListener {
			val planning = loop.latestDispatchLoopSnapshot()
			val cycle =
				pipeline.run(planning, source.commandsAt(planning), author, cycleId = planning.tick) { commit ->
					loop.applyInlineCommit(commit)
				}
			cycle.refusals.forEach { logger.debug { "wireInlineCommandSource: refused ${it.command}: ${it.denial.detail}" } }
		}
}

/**
 * The inline pipeline of [loop]: the agent stack's executor on [actuatorPort] with the loop's hold port, both
 * built by [armCommandExecution] (Issue #1582): admitting through the loop, holding through the hold port it
 * installs as the loop's hold evaluator, and with the switch reading of [env] wired so a `SetSwitch` is refused
 * unless it is free (Issue #1480).
 */
internal fun inlinePipeline(
	loop: ShuntingLoop,
	env: SimulationContext,
	actuatorPort: DefaultNetworkActuatorPort,
	routeTable: RouteTable,
	commitObserver: (CommandCommit) -> Unit
): InlineCommandPipeline {
	val execution = loop.armCommandExecution(env, routeTable, actuatorPort)
	return InlineCommandPipeline(
		routeTable = routeTable,
		executor = execution.executor,
		commitObserver = commitObserver,
		// Issue #1484: the arm's emergency channel, drained first by the same drain.
		emergency = execution.emergencyChannel
	)
}

/**
 * [armCommandExecution] on this loop's callbacks: the loop admits, its active trains and its published snapshot
 * feed the hold port, and the hold port becomes its hold evaluator (Issue #1582). Public since Issue #1789, so that
 * the arm wirings of other modules' test fixtures build on the same hooks.
 *
 * @param idleWatchdogStepArmed as in [armCommandExecution]; the default `false` is the synchronous and the inline
 *   arm, which do not wrap their step in the idle-work step (Issue #1580)
 */
fun ShuntingLoop.armCommandExecution(
	env: SimulationContext,
	routeTable: RouteTable,
	actuator: NetworkActuatorPort,
	idleWatchdogStepArmed: Boolean = false
): ArmCommandExecution =
	armCommandExecution(
		env = env,
		routeTable = routeTable,
		actuator = actuator,
		loop =
			ArmLoopHooks(
				admitTrain = ::approveQueuedTrain,
				approvedTrains = ::getApprovedTrains,
				snapshotSource = ::latestDispatchLoopSnapshot,
				installHoldEvaluator = { holdEvaluator = it }
			),
		idleWatchdogStepArmed = idleWatchdogStepArmed
	)

/**
 * SP4.3 helper: for each approved train, reads the live perception, decides via
 * [trainDecisionPolicy], and applies the resulting target speed.
 *
 * Called on the kDisco sim thread from [wireSynchronousDispatcher]'s
 * [ControlStepListener], after all dispatcher decisions have been applied for this
 * tick (so signal aspects are current).  A decision without a target speed
 * ([AccelerationTarget.NO_COMMAND], STOP ahead) sends nothing, so the engine keeps the approach it is
 * driving (Issue #2011).  Trains with no cleared path are silently
 * skipped by [Train.setTargetSpeed]'s internal safety gate.
 *
 * @since Issue #565 (SP4.3 — Goal 10 single reactive train end-to-end)
 */
internal fun applyTrainDecisions(
	loop: ShuntingLoop,
	perceptionPort: DefaultNetworkPerceptionPort,
	trainDecisionPolicy: TrainDecisionPolicy
) {
	loop.getApprovedTrains().forEach { train ->
		val reading = perceptionPort.trainPerception(train.name)
		if (reading == null) {
			logger.trace { "applyTrainDecisions: no perception for train ${train.name} — skipping" }
			return@forEach
		}
		val decision = trainDecisionPolicy.decide(reading)
		decision.targetSpeedMps?.let { DefaultTrainActuatorPort(train).setTargetSpeed(it) }
	}
}

/**
 * Issue #1304: tell the run-end accounting about a `RequestRoute` grant or refusal. Only the event is
 * emitted -- the loop's own counters stay untouched, as documented for `HighLevelCommand.RequestRoute`.
 */
private fun announceRouteRequest(
	trainId: String,
	result: RouteRequestResult
) {
	val time = currentSimulationTime()
	val kind = FailedReservationKind.of(result)
	emitRunAccountingEvent(
		if (kind == null) {
			RunAccountingEvent.RouteGranted(trainId, time)
		} else {
			RunAccountingEvent.ReservationRefused(trainId, kind, time)
		}
	)
}

/**
 * Carries out one [command] of the synchronous dispatcher through [pipeline] against the tick's
 * [planning] snapshot (Issue #1480; the seam returns [HighLevelCommand] since Issue #1634).
 */
internal fun applyDecision(
	command: HighLevelCommand,
	loop: ShuntingLoop,
	pipeline: InlineCommandPipeline,
	planning: DispatchLoopSnapshot,
	parentSeq: Long
) {
	pipeline.run(
		planning,
		listOf(command),
		ActionAuthor.RULE_BASED,
		cycleId = planning.tick,
		firstParentSeq = parentSeq
	) { commit -> loop.applyInlineCommit(commit) }
}

private const val SYNC_LOG_PREFIX = "wireSynchronousDispatcher"

/**
 * The bookkeeping of an inline arm for one drained command, exactly what the synchronous wiring did
 * before the translator (Issue #1480):
 *
 * - a `ReservePath` hop (`countsBlockTransition`): a grant counts a block transition, a refusal a failed
 *   reservation by kind (#1304), as `DispatchDecisionApplier` does too (ADR part 2 §2.4);
 * - a V1 route request, or a V2 `SetRoute`: the result is logged and announced to the run-end accounting
 *   (#1304), and the block-transition counter is left alone, as documented for
 *   `HighLevelCommand.RequestRoute`;
 * - a by-train release: its log lines;
 * - a hold on an arm without a train-lifecycle port: ignored with a warning.
 */
fun ShuntingLoop.applyInlineCommit(commit: CommandCommit) {
	val command = commit.command
	when (val result = commit.result) {
		is CommitResult.RouteRequested -> {
			when (command) {
				is LowLevelCommand.SetRoute -> {
					routeRequested(command, result.result)
				}

				is LowLevelCommand.RequestTrainRoute -> {
					logRequestRouteResult(SYNC_LOG_PREFIX, command.train, command.fromName, command.toName, result.result)
					announceRouteRequest(command.train, result.result)
				}

				else -> {}
			}
		}

		is CommitResult.RouteReleased -> {
			if (command is LowLevelCommand.ReleaseTrainRoutes) logRouteRelease(SYNC_LOG_PREFIX, command.train, result.release)
		}

		CommitResult.NoTrainLifecyclePort -> {
			if (command is LowLevelCommand.Hold) {
				logger.warn {
					"$SYNC_LOG_PREFIX: no train-lifecycle port wired; hold ignored " +
						"(trainId=${command.train}, release=${command.release})"
				}
			}
		}

		is CommitResult.Refused -> {
			logger.debug { "$SYNC_LOG_PREFIX: $command refused: ${result.denial.detail}" }
		}

		is CommitResult.NotCarried -> {
			logger.debug { "$SYNC_LOG_PREFIX: $command not carried: ${result.denial.detail}" }
		}

		is CommitResult.EmergencyStopped -> {
			logger.debug { "$SYNC_LOG_PREFIX: $command stopped ${result.signal}: ${result.releaseDenial.detail}" }
		}

		CommitResult.Admitted, CommitResult.Done, CommitResult.Held -> {
			// Carried commands need no log line.
		}
	}
}

private fun ShuntingLoop.routeRequested(
	command: LowLevelCommand.SetRoute,
	result: RouteRequestResult
) {
	if (!command.countsBlockTransition) {
		logRequestRouteResult(SYNC_LOG_PREFIX, command.train, command.fromName, command.toName, result)
		announceRouteRequest(command.train, result)
		return
	}
	when (result) {
		is RouteRequestResult.Reserved -> {
			incrementBlockTransition(command.train)
		}

		else -> {
			// Blocked/conflict outcomes are routine "wait and retry next tick" contention.
			// UnknownTrain is not: it is a dispatcher defect (the port already warned), Issue #1459.
			logger.debug {
				"$SYNC_LOG_PREFIX: ReservePath ${command.fromName} → ${command.toName} for ${command.train} " +
					"not applied: $result"
			}
			incrementFailedReservation(command.train, result)
		}
	}
}
