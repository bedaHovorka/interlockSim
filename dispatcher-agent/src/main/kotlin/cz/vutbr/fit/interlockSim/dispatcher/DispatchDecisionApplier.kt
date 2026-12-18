/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.InlineCommandPipeline
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.armCommandExecution
import cz.vutbr.fit.interlockSim.command.commandExecutorWithoutContext
import cz.vutbr.fit.interlockSim.command.rowSummary
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.dispatcher.planner.AuthoredAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.RefusalPoint
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingRun
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionKind
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListener
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ToolDrivenOutcome
import cz.vutbr.fit.interlockSim.sim.applyToolDrivenToActuator
import cz.vutbr.fit.interlockSim.sim.logRequestRouteResult
import cz.vutbr.fit.interlockSim.sim.logRouteRelease
import cz.vutbr.fit.interlockSim.sim.toHighLevelCommand
import cz.vutbr.fit.interlockSim.sim.toRationaleLogSuffix
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicLong

/**
 * Sim-thread applier that drains [ActuatorCommandQueue] at each simulation control
 * step and applies every [DispatchDecision] through the actuator ports.
 *
 * Registered as a [ControlStepListener] on [ShuntingLoop][cz.vutbr.fit.interlockSim.sim.ShuntingLoop]
 * before the simulation starts.  [onControlStep] is called synchronously by
 * [ShuntingLoop.iteration][cz.vutbr.fit.interlockSim.sim.ShuntingLoop] at the
 * beginning of every control step, which is always on the single kDisco simulation
 * thread.  All simulation-state mutation therefore originates on the sim thread
 * regardless of which thread posted the decisions into the queue.
 *
 * ## Decision routing
 *
 * | Decision | Applied via |
 * |---|---|
 * | [DispatchDecision.ApproveTrain] | [onApproveTrain] callback (into [ShuntingLoop.approveQueuedTrain][cz.vutbr.fit.interlockSim.sim.ShuntingLoop.approveQueuedTrain]) |
 * | [DispatchDecision.ReservePath] | [NetworkActuatorPort.requestRoute] |
 * | [DispatchDecision.NoAction] | no-op |
 *
 * Decisions are applied in FIFO order matching the posting order on the driver thread.
 *
 * ## Through the translator (Issue #1480)
 *
 * Every decision with a command form ([toHighLevelCommand]) is carried out the way of every arm: the
 * translator against the tick's published snapshot ([snapshotSource]), the low-level queue and its drain,
 * all inside this control step ([InlineCommandPipeline]), so O = N = D; the port calls are the
 * [NetworkCommandExecutor]'s. Each drained decision is its own one-command batch, so the mode gate, the
 * SEMI_AUTO row and the apply-time cap check still run per decision, in drain order, as before.
 * The table above names the port each command reaches. [DispatchDecision.SetSignalAspect] and
 * [DispatchDecision.SetSwitchPosition] have no command form and keep today's direct port call. A CI twin
 * hands its [HighLevelCommand]s in directly through [applyCommands], with no `ActuatorCommandQueue`.
 *
 * ## The routed path of the LLM arm (Issue #1481)
 *
 * With [routed] set, the arm's commands arrive translated: the dispatcher thread hands each cycle to the
 * routing thread, which translates it against one snapshot N and posts it to [RoutedPipeline.queue]. Each
 * control step, after the `ActuatorCommandQueue` drain (empty on this arm), drains that queue at D = the tick's
 * published snapshot: a batch with D − N above K is refused whole with `STALE_SNAPSHOT` (an
 * [AppliedOutcome.Stale] for the next observation), and every other command goes through the same per-decision
 * path as the inline one (mode gate, apply-time cap, duplicate guard, outcomes), whose port call carries out
 * the routed low-level command instead of translating again. Every drained command is stamped (seq, cycle id,
 * O, N, D) into [RoutedPipeline.stamps]. The drain never waits for the routing thread.
 *
 * ## Mode gating
 *
 * When a [DispatcherModeState] is wired (default: `null`, gate disabled) every drained
 * decision is filtered through the effective [DispatcherMode] before it reaches the
 * actuator ports:
 *
 * - [DispatcherMode.AUTO] — apply directly.
 * - [DispatcherMode.SEMI_AUTO] — hold it as a non-modal row in the wired [SemiAutoRowHolder] (Issue #1619); it
 *   commits at the first drain after the operator approves it, with author `OPERATOR`, or is refused
 *   `STALE_SNAPSHOT` past K; nothing waits. If no holder is wired, drop with a warning.
 * - [DispatcherMode.MANUAL] — drop every actuating decision (a debug line is logged) except an
 *   [ActionAuthor.OPERATOR] one: under MANUAL the operator may end any hold (owner ruling R36, #1484).
 *   [DispatchDecision.NoAction] is unaffected — it is a no-op regardless of mode.
 *
 * The high-level commands a caller hands in through [applyCommands] meet the MANUAL drop too (Issue #1483: a
 * hold arrives only as a command, never as a decision); they hold no SEMI_AUTO row (Issue #1619: only a decision of the queue does).
 *
 * ## Wiring (before `context.run()`)
 *
 * ```kotlin
 * val queue          = ActuatorCommandQueue()
 * val networkActuator = DefaultNetworkActuatorPort(context)
 * val loop           = ShuntingLoop(context, endTime)
 * val applier        = DispatchDecisionApplier(queue, networkActuator, loop::approveQueuedTrain,
 *     routeTable = RouteTable.EMPTY) // a rule-based arm; an arm that can hold passes buildRouteTable(context)
 * loop.controlStepListener = applier
 * context.run()
 * ```
 *
 * To hold trains, build the arm's executor and hold port with the shared factory, which makes the hold port the
 * loop's hold evaluator (Issues #1483, #1582):
 * ```kotlin
 * val table = buildRouteTable(context) // at wiring, before run()
 * val execution = armCommandExecution(
 *     context, table, networkActuator,
 *     ArmLoopHooks(
 *         admitTrain = loop::approveQueuedTrain,
 *         approvedTrains = loop::getApprovedTrains,
 *         snapshotSource = loop::latestDispatchLoopSnapshot,
 *         installHoldEvaluator = { loop.holdEvaluator = it }
 *     ),
 *     idleWatchdogStepArmed = false
 * )
 * val applier = DispatchDecisionApplier(queue, networkActuator, loop::approveQueuedTrain,
 *     commandExecution = execution, routeTable = table)
 * ```
 *
 * @param queue             Where the decisions to apply come from, drained on each control step: the
 *   [ActuatorCommandQueue], or a rule-based arm's [DirectDecisionHandOff] (Issue #1483).
 * @param networkActuator   Network actuator port used to apply path-reservation commands.
 * @param onApproveTrain    Callback invoked (on the sim thread) to admit a queued train.
 *   Typically [ShuntingLoop.approveQueuedTrain][cz.vutbr.fit.interlockSim.sim.ShuntingLoop.approveQueuedTrain].
 *
 *   Kept as a `(String) -> Unit` callback for backward compatibility; a hold goes through
 *   [trainLifecyclePort] instead, the dedicated port symmetric with [NetworkActuatorPort].
 * @param activeTrainCountProvider Optional callback (on the sim thread) that returns the
 *   **live** number of currently approved trains. When non-null, the applier checks
 *   `activeTrainCountProvider() >= maxConcurrentTrains` before invoking [onApproveTrain]:
 *   if the cap is already reached, [onApproveTrain] is **not** called and an
 *   [AppliedOutcome.Approved] with `admitted = false` and reason [ApplyFailureCode.CAP_EXCEEDED_APPLY]
 *   is published through [outcomeSink]. When `null` (the default), no apply-time cap check
 *   is performed — existing callers that rely on the inner [ShuntingLoop.approveQueuedTrain]
 *   guard are unaffected. The provider **must not throw** — an exception escapes into
 *   [onControlStep] and crashes the kDisco simulation thread (the production provider
 *   `{ loop.getApprovedTrains().size }` is safe).
 * @param maxConcurrentTrains Maximum concurrent trains allowed; only consulted when
 *   [activeTrainCountProvider] is non-null. Defaults to
 *   [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS], matching the constant used by
 *   [cz.vutbr.fit.interlockSim.sim.ShuntingLoop]'s own admission gate and
 *   [cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ApproveTrainTool]'s pre-queue check.
 * @param trainLifecyclePort The port of the low-level `Hold` and `ReleaseHold` commands (Issue #1483) of an
 *   applier with no [commandExecution] (a unit test with no simulation context). `null` by default for callers
 *   that do not hold trains: a hold is then `CommitResult.NoTrainLifecyclePort` and changes nothing.
 */
class DispatchDecisionApplier(
	private val queue: DecisionSource,
	private val networkActuator: NetworkActuatorPort,
	private val onApproveTrain: (trainId: String) -> Unit,
	/**
	 * Optional provider for the live active-train count on the sim thread. When non-null,
	 * the cap check [maxConcurrentTrains] is enforced at apply time.
	 */
	private val activeTrainCountProvider: (() -> Int)? = null,
	/**
	 * Optional callback invoked with the train id on the kDisco simulation thread, once per refused
	 * ask, before an apply-time capacity refusal (an `approve_train` denied with
	 * [ApplyFailureCode.CAP_EXCEEDED_APPLY]) is produced (Issue #1627). Typically
	 * [ShuntingLoop.recordCapacityRefusedEntry][cz.vutbr.fit.interlockSim.sim.ShuntingLoop]
	 * — the Start side of the loop's capacity gate, which keeps the INFO line, the wait events and
	 * the capacity-refused record — so a refusal this applier produces before its callback reaches the
	 * gate opens the gate's wait record as if the gate had refused; the gate's admission side ends the
	 * wait at the eventual approval. `null` (the default) changes nothing: a caller with no loop in
	 * scope delegates nothing. The callback must not throw — an exception escapes into
	 * [onControlStep] and crashes the simulation thread, like the provider's contract.
	 */
	private val onApplyTimeCapacityRefusal: ((trainId: String) -> Unit)? = null,
	/**
	 * Maximum concurrent trains allowed (only consulted when [activeTrainCountProvider]
	 * is non-null).
	 */
	private val maxConcurrentTrains: Int = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS,
	/**
	 * Callback invoked on the sim thread when a path reservation succeeds. Increments
	 * [ShuntingLoop.incrementBlockTransition].
	 */
	private val onBlockTransition: (trainId: String) -> Unit = {},
	/**
	 * Callback invoked on the sim thread when a path reservation fails (any refusal of
	 * [RouteRequestResult]), with the train and the refusal. Increments
	 * [ShuntingLoop.incrementFailedReservation], which counts the refusal by kind for the metrics
	 * since Issue #1304.
	 */
	private val onFailedReservation: (trainId: String, result: RouteRequestResult) -> Unit = { _, _ -> },
	/**
	 * The port of the low-level hold commands (Issue #1483) of an applier with no [commandExecution]. Null by
	 * default for callers that do not hold trains; must be null when [commandExecution] is given, whose hold
	 * port is the applier's.
	 */
	trainLifecyclePort: TrainLifecyclePort? = null,
	/**
	 * The executor and the hold port of the arm, built by [armCommandExecution] (Issue #1582): the hold port is
	 * the loop's hold evaluator and the executor refuses a produced `SetSwitch` on the live switch reading of the
	 * context. Every wiring on a simulation context passes it. `null` (the default, a unit test with no context)
	 * builds the executor with [commandExecutorWithoutContext] on [networkActuator], [onApproveTrain] and
	 * [trainLifecyclePort], with no switch reading: a produced `SetSwitch` is refused `CONFLICT`. The direct port
	 * call of today's `SetSwitchPosition` decisions is unaffected either way.
	 */
	private val commandExecution: ArmCommandExecution? = null,
	/**
	 * Dispatcher operating-mode state that gates decision application.
	 *
	 * When `null` (the default), the applier behaves as if the mode gate did not exist —
	 * every drained decision is applied.  When non-null, the effective mode
	 * ([DispatcherModeState.getEffectiveMode]) is consulted on every drained
	 * decision and controls whether it is applied, held as a SEMI_AUTO row in [semiAutoRows] for
	 * the operator, or dropped:
	 *
	 * | Effective mode | Behaviour |
	 * |---|---|
	 * | [DispatcherMode.AUTO] | Apply directly. |
	 * | [DispatcherMode.SEMI_AUTO] | Hold it as a row in [semiAutoRows] (Issue #1619); it commits at the first drain after the operator's approval. If no holder is wired, the decision is dropped with a warning. |
	 * | [DispatcherMode.MANUAL] | Drop the decision without invoking the actuator port; a debug line is logged. [DispatchDecision.NoAction] passes through as a no-op regardless of mode. |
	 *
	 * The mode is read once per decision via [DispatcherModeState.getEffectiveMode], so
	 * a mode change becomes effective on the next drained decision.
	 */
	private val modeState: DispatcherModeState? = null,
	/**
	 * The context's SEMI_AUTO row holder (Issue #1619; ADR part 1 §4), consulted when the effective [DispatcherMode]
	 * is [DispatcherMode.SEMI_AUTO]. An inline arm holds each actuating decision there as a row, translated at
	 * O = N = D (ruling F2); the routed arm's rows were held by the routing thread at post time (ruling F1). At each
	 * control step the drain takes the approved rows, which commit with author `OPERATOR`, the rows past K, refused
	 * `STALE_SNAPSHOT` with that author, and the rejected rows ([operatorRejectionSink]). Nothing waits for the
	 * operator. `null` in headless contexts: every actuating inline decision is then dropped with a warning while in
	 * SEMI_AUTO mode.
	 */
	private val semiAutoRows: SemiAutoRowHolder? = null,
	/** Receives each parent the operator rejected in its SEMI_AUTO row (Issue #1619, ruling F4); `null` for none. */
	private val operatorRejectionSink: OperatorRejectionSink? = null,
	/**
	 * Optional observer notified (on the kDisco simulation thread) for each applied,
	 * non-[DispatchDecision.NoAction] decision.
	 *
	 * When `null` (the default) the applier does not surface applied decisions to any
	 * listener. When non-null (e.g. a
	 * [cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub] pulled from the
	 * per-context Koin scope), every gated, non-`NoAction` decision is forwarded
	 * so a GUI ("Why this route?" panel) can display its rationale.
	 *
	 * Dropped decisions (under [DispatcherMode.MANUAL]), [DispatchDecision.NoAction], and
	 * apply-time refusals (an [DispatchDecision.ApproveTrain] refused with
	 * [ApplyFailureCode.CAP_EXCEEDED_APPLY] — see [applyApproveTrain]) do not trigger the listener:
	 * it fires only for decisions that were actually applied.
	 *
	 * @see cz.vutbr.fit.interlockSim.sim.DispatchDecisionListener
	 */
	private val onDecisionApplied: DispatchDecisionListener? = null,
	/**
	 * Identity-keyed side map used to correlate each drained [DispatchDecision]
	 * back to the [CommandId] and tick index assigned at post time.
	 *
	 * When `null` (the default) no correlation is performed and [outcomeSink] is never
	 * called — existing callers that do not need the feedback channel are unaffected.
	 */
	private val correlationMap: CommandCorrelationMap? = null,
	/**
	 * Sink that receives an [AppliedOutcome] for each decision applied on the sim
	 * thread. Populated outcomes are drained by [DispatcherObservationProjector] and included
	 * in the next tick's pushed observation so the agent learns what actually happened.
	 *
	 * Implementations **must** be allocation-light and **must not** call any `logger.*`
	 * method — a log call on the sim thread injects latency into the physics loop.
	 *
	 * When `null` (the default) no outcomes are published — existing callers that do not
	 * need the feedback channel are unaffected.
	 */
	private val outcomeSink: AppliedOutcomeSink? = null,
	/**
	 * Optional sink notified (on the kDisco simulation thread) for each applied
	 * or apply-failed [cz.vutbr.fit.interlockSim.dispatcher.DispatchAction] with full
	 * author attribution.
	 *
	 * **Must not log** — see [ActionOutcomeSink] contract. A log call on the sim thread
	 * injects latency into the physics loop.
	 *
	 * When `null` (the default) no action outcomes are published — existing callers that
	 * do not need attribution at apply granularity are unaffected.
	 */
	private val actionOutcomeSink: ActionOutcomeSink? = null,
	/**
	 * The #1471 route table the translator reads (Issue #1480). Only V2 commands read it. No default (Issue #1588,
	 * owner ruling R44): an arm that can send a V2 command or a hold passes the table built at wiring
	 * (`buildRouteTable`), a rule-based arm the empty table.
	 */
	private val routeTable: RouteTable,
	/**
	 * The tick's published planning snapshot, read on the simulation thread at the drain (Issue #1480):
	 * `ShuntingLoop.latestDispatchLoopSnapshot` in production. Its tick is N = D of every command. The empty
	 * snapshot (tick 0) of the default suits only an applier without a loop (a unit test), whose commands
	 * read no snapshot.
	 */
	private val snapshotSource: () -> DispatchLoopSnapshot = { DispatchLoopSnapshot.EMPTY },
	/** Sees every drained low-level command with its O, N and D stamps (Issue #1480); tests pin O = N = D. */
	private val commitObserver: (CommandCommit) -> Unit = {},
	/**
	 * The off-thread command path of the LLM arm (Issue #1481), drained at every control step; `null` for every
	 * other arm, whose commands keep the inline translator.
	 */
	private val routed: RoutedPipeline? = null
) : ControlStepListener {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** Log prefix this applier passes to the shared [applyToolDrivenToActuator] helper. */
		private const val TOOL_DRIVEN_LOG_PREFIX = "DispatchDecisionApplier"

		/** Fallback drop message when an [IllegalArgumentException] carries no message of its own. */
		private const val INVALID_ARGUMENT_MESSAGE = "invalid argument"
	}

	/**
	 * Fails fast at wiring time when the apply-time cap is misconfigured. With a non-null
	 * [activeTrainCountProvider], a `maxConcurrentTrains <= 0` would silently refuse every
	 * `approve_train` (live count `>= 0` is always true) with only a debug log — mirroring
	 * [RuleBasedDispatcher]'s own `require(maxConcurrentTrains > 0)` guard.
	 */
	init {
		require(commandExecution == null || trainLifecyclePort == null) {
			"Pass the hold port either inside commandExecution or as trainLifecyclePort, not both"
		}
		if (activeTrainCountProvider != null) {
			require(maxConcurrentTrains > 0) {
				"maxConcurrentTrains must be > 0 when activeTrainCountProvider is wired, but was $maxConcurrentTrains"
			}
		}
	}

	/** The port calls of every low-level command, inline or routed. */
	private val commandExecutor: NetworkCommandExecutor =
		commandExecution?.executor ?: commandExecutorWithoutContext(networkActuator, onApproveTrain, trainLifecyclePort)

	/** The inline pipeline every command goes through (Issue #1480): translator, low-level queue, drain. */
	private val pipeline =
		InlineCommandPipeline(
			routeTable = routeTable,
			executor = commandExecutor,
			commitObserver = commitObserver,
			// Issue #1484: the arm's emergency queue; without one an emergency command is refused at translation. The
			// commit-time author gate of the routed arm applies here too (review): a post accepted in AUTO is dropped
			// when the operator has switched to MANUAL before its drain.
			emergency = commandExecution?.emergencyQueue?.let { EmergencyChannel(it, ::executeRoutedEmergency) }
		)

	/** The simulation thread's side of the SEMI_AUTO rows (Issue #1619); `null` without a holder. */
	private val rowDrain: SemiAutoRowDrain? = semiAutoRows?.let { SemiAutoRowDrain(it, operatorRejectionSink) }

	/** The held batch of the inline SEMI_AUTO row being carried out (Issue #1619); [commit] posts it. */
	private var heldRowBatch: LowLevelBatch? = null

	/**
	 * The drain of the routed low-level queue of the run it was built for (Issue #1481): rebuilt when [routed]
	 * starts a new run, whose queue and ledger are fresh. Simulation thread only.
	 */
	private var routedDrain: RoutedDrain? = null

	private class RoutedDrain(
		val run: RoutingRun,
		val drain: LowLevelDrain
	)

	/**
	 * The routed command being carried out right now, with its N and D (Issue #1481): [commit] carries it out in
	 * place of a fresh translation. Simulation thread only.
	 */
	private var routedInFlight: RoutedInFlight? = null

	/**
	 * The parent decision of the routed command [executeRouted] carried out last (Issue #1482): the drain stamps
	 * it as the command's parent, which the replay translates again. Simulation thread only.
	 */
	private var lastRoutedParent: RoutedDecision? = null

	/** The routed parents of several parts in the drain (Issue #1572), each reported once. Simulation thread only. */
	private val parentTally = ParentOutcomeTally()

	/**
	 * One routed command on its way through the per-decision path, and what came of it: [result] when its port
	 * was reached, [denial] when the path refused it before the port (apply-time cap, bad argument), [notCarried]
	 * when the path stopped before the port: the mode gate, with no refusal, or the duplicate guard, whose
	 * `ROUTE_ALREADY_HELD_TO_SAME_TARGET` is in [denial] too (Issue #1572).
	 */
	private class RoutedInFlight(
		val command: LowLevelCommand,
		val snapshotTick: Long,
		val drainTick: Long
	) {
		var result: CommitResult? = null
		var denial: Denial? = null
		var notCarried: CommitResult? = null

		/**
		 * The stamp: what really came of the command. A duplicate skip sets both [notCarried] and [denial] (Issue
		 * #1572); it was not carried out, so its stamp is the [notCarried] one.
		 */
		fun outcome(): CommitResult =
			result
				?: notCarried
				?: denial?.let { CommitResult.Refused(it) }
				// Unreachable: every branch of the per-decision path either reaches the port or says why not.
				?: CommitResult.NotCarried(
					Denial.Plain(DenialCode.DROPPED_INVALID, "${command::class.simpleName} reached no port")
				)
	}

	/**
	 * Whether the last inline [commit] was refused by the translator (Issue #1572); read and cleared by the V2 branch
	 * of [applyCommand] and, since a V1 route command can be refused there too (Issue #1657), by [refusedV1Route].
	 * Simulation thread only.
	 */
	private var refusedAtTranslation = false

	/** Ids of the commands a CI twin hands in through [applyCommands] (they have no queue correlation). */
	private val inlineCommandIds = AtomicLong(0L)

	/**
	 * Key for one train's hop/endpoint-pair reservation, used by [appliedReservations] and
	 * [appliedRequestRoutes] to guard against re-applying an in-flight duplicate.
	 *
	 * A structured key (rather than a manually delimited `"$trainId|$from|$to"` string) is
	 * used for two reasons:
	 *
	 * 1. **Correctness for [evictReservationsFor]**: that method needs to remove every entry
	 *    belonging to one `trainId` without touching entries for any other train. A prefix
	 *    scan over a joined string (`startsWith("$trainId|")`) is unsound for this: evicting
	 *    `trainId = "T1"` would also wrongly evict entries for a distinct train literally
	 *    named `"T1|zB"`, since its joined key also starts with `"T1|"`. Exact structural
	 *    equality on the three fields (`it.trainId == trainId`) has no such false-positive.
	 * 2. **Defense-in-depth**: [from]/[to] are today always validated network element names
	 *    (`[a-zA-Z0-9_-]{1,50}` per `data.xsd`, and pre-checked against `validEndpointNames`
	 *    for the LLM tool path — see `RequestRouteTool`), so they can never contain `|` and a
	 *    delimiter-joined string key would in practice be unambiguous. [trainId], however, is
	 *    externally supplied and not similarly constrained. Should endpoint-name validation
	 *    ever be relaxed, a string-concatenation key could silently become ambiguous (e.g.
	 *    `trainId="T1|zB", from="doA1"` vs. `trainId="T1", from="zB|doA1"` — see
	 *    `delimiterStraddlingTriples_notConflated` in `DispatchDecisionApplierTest`, which
	 *    exercises exactly that shape). The structured key removes the dependency on that
	 *    upstream invariant entirely, rather than relying on it never changing.
	 */
	private data class ReservationKey(
		val trainId: String,
		val from: String,
		val to: String
	)

	/**
	 * Reservation keys already successfully applied via [applyReservePath], for the
	 * duplicate-suppression guard documented on that function.
	 *
	 * Entries are evicted via [evictReservationsFor] once the wiring layer observes a
	 * block release for that train (see [evictReservationsFor] KDoc) — this set must
	 * NOT be permanent: interlockSim supports bidirectional train operation (a train
	 * can reverse and later legitimately need to reserve an identical hop it already
	 * traversed once), which would otherwise collide with an entry left over from the
	 * first pass and silently stall the train.
	 */
	private val appliedReservations: MutableSet<ReservationKey> = mutableSetOf()

	/**
	 * Request-route keys already successfully applied via [applyRequestRoute], for the
	 * duplicate-suppression guard symmetric to [appliedReservations] (see
	 * [applyRequestRoute] KDoc).
	 *
	 * Evicted together with [appliedReservations] by [evictReservationsFor] — the same
	 * bidirectional-operation rationale applies: a train that reverses and re-approaches
	 * an endpoint pair it already traversed must not stay suppressed.
	 *
	 * This is an anchor for a future `ActionValidator` relaxation; see [applyRequestRoute]
	 * for why this guard is dormant today but load-bearing once the validator conflict
	 * rule permits forward extensions.
	 */
	private val appliedRequestRoutes: MutableSet<ReservationKey> = mutableSetOf()

	/**
	 * Evicts every [appliedReservations] entry recorded for [trainId].
	 *
	 * ## Why eviction is needed
	 *
	 * [appliedReservations] exists to suppress a *duplicate* [DispatchDecision.ReservePath]
	 * decided twice before its first application is reflected back (see [applyReservePath]).
	 * That in-flight race is only possible while the reservation is still active. Once ANY
	 * block release happens for [trainId] (e.g. after a reversal re-approaches a hop it
	 * already traversed once, or simply as it completes its journey and exits), a later
	 * identical [DispatchDecision.ReservePath] is by construction a fresh request, not a
	 * stale duplicate in flight — so it must not stay suppressed.
	 *
	 * This is intentionally coarse (it clears every recorded hop for [trainId], not just the
	 * one whose block was released): the dedup guard is a best-effort in-flight-race filter,
	 * not an ownership ledger, and re-issuing an already-owned reservation is already a
	 * harmless no-op at the [NetworkActuatorPort]/registry level. Callers should invoke this
	 * from a [cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyListener] subscribed to
	 * [cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType.BLOCK_RELEASED] events.
	 *
	 * Clears both [appliedReservations] (per-hop `ReservePath`) and [appliedRequestRoutes]
	 * (destination-level `RequestRoute`) so a single block-release event re-enables either
	 * vocabulary's dedup guard for that train.
	 */
	fun evictReservationsFor(trainId: String) {
		appliedReservations.removeAll { it.trainId == trainId }
		appliedRequestRoutes.removeAll { it.trainId == trainId }
	}

	/**
	 * Result of applying one [DispatchDecision] — decouples two independent signals that used
	 * to be conflated into a single `Boolean`.
	 *
	 * @property decisionApplied Whether [onDecisionApplied] should fire for this decision.
	 *   `false` only for [DispatchDecision.NoAction], an [DispatchDecision.ApproveTrain]
	 *   refused at apply time ([ApplyFailureCode.CAP_EXCEEDED_APPLY]) and a V1 route command refused before the
	 *   port ([refusedV1Route], Issue #1657).
	 * @property denial The typed refusal to report to [actionOutcomeSink] (Issue #1464), or `null`
	 *   on success.
	 * @property refusedAt [RefusalPoint.TRANSLATION] when the inline translator refused the command (Issue #1572).
	 */
	private data class ApplyResult(
		val decisionApplied: Boolean,
		val denial: Denial? = null,
		val refusedAt: RefusalPoint? = null
	)

	/**
	 * Drains [queue] and applies each pending [DispatchDecision] via the actuator ports.
	 *
	 * Always called on the kDisco simulation thread from
	 * [ShuntingLoop.iteration][cz.vutbr.fit.interlockSim.sim.ShuntingLoop].
	 * All simulation-state mutations performed here are serialised with all other
	 * sim-thread operations by kDisco's single-threaded scheduler.
	 *
	 * ## Per-decision exception isolation
	 *
	 * Tool-driven decisions ([DispatchDecision.RequestRoute] etc.) can carry
	 * LLM-hallucinated string arguments (for example a blank train name). An unknown endpoint
	 * name no longer throws: [NetworkActuatorPort.requestRoute] returns
	 * `RouteRequestResult.UnresolvedEndpoint` for it (Issue #973). Other argument checks still
	 * throw [IllegalArgumentException], which for the LLM tool path is a routine, expected
	 * external-input error, not a bug. Without the guard below, such an
	 * exception propagated out of this method and killed the entire kDisco simulation
	 * thread (confirmed via a live local-model run), after which the simulation stopped
	 * dispatching anything at all. Each decision is applied in its own try/catch so one
	 * bad LLM argument only drops that single decision — every other decision in the same
	 * drained batch is still applied, and the simulation keeps running. Only
	 * [IllegalArgumentException] is caught here: it is the specific, established idiom
	 * this codebase uses for "caller violated an API precondition"; anything else (e.g. a
	 * `NullPointerException` from a genuine bug) still propagates and crashes loud,
	 * preserving today's dev-time bug visibility.
	 */
	override fun onControlStep() {
		// Issue #1484: the emergency channel is drained at every control step, first. The routed arm's drain takes it
		// with its batches; every other arm drains it here (a no-op when nothing is posted).
		if (routed == null) pipeline.drainEmergency(snapshotSource().tick)
		// Issue #1619: the SEMI_AUTO rows the operator decided on, and the ones past K, before the queues.
		rowDrain?.drainAt(snapshotSource().tick, routed?.current?.takeUnless { it.closed }, heldRowActions)
		val decisions = queue.drain()
		if (decisions.isNotEmpty()) {
			logger.debug { "onControlStep: applying ${decisions.size} pending decision(s)" }
			for (decision in decisions) {
				// Look up the CommandId and tick index assigned at post time. Evicts the
				// entry so the map doesn't grow unboundedly.
				val correlation = correlationMap?.correlate(decision)
				if (holdsRow(decision, correlation)) continue
				if (shouldApply(decision, correlation?.author)) applyOne(decision, correlation)
			}
		}
		val pipeline = routed ?: return
		// A closed run is skipped whole: between the end of one run and its driver thread's start of the next,
		// no refusal is reported, no batch is drained and nothing is stamped (RoutedPipeline, "Per run").
		val run = pipeline.current
		if (run.closed) return
		drainRouted(routedDrainOf(run))
	}

	/**
	 * Whether [decision] of an inline arm waits as a SEMI_AUTO row (Issue #1619, ruling F2): in SEMI_AUTO with a holder
	 * wired, an actuating decision that is not the operator's own is translated now (O = N = D) and held. A decision
	 * the translator refuses, or one that gives an emergency command (ruling E: the emergency channel never waits for
	 * approval), is not held and takes the per-decision path. A decision with no command form has no row; it is
	 * dropped with a WARN only, accepted as is: no production producer emits one (`SetSignalAspect` and
	 * `SetSwitchPosition`, see the routing thread's `translateOne`), so nothing reaches the operator or the run
	 * record for it.
	 */
	private fun holdsRow(
		decision: DispatchDecision,
		correlation: CommandCorrelationMap.CommandAndTick?
	): Boolean {
		val drain = rowDrain ?: return false
		if (decision is DispatchDecision.NoAction || correlation?.author == ActionAuthor.OPERATOR) return false
		if (modeState?.getEffectiveMode() != DispatcherMode.SEMI_AUTO) return false
		val command =
			decision.toHighLevelCommand() ?: run {
				logger.warn { "Dropping ${decision::class.simpleName} under SEMI_AUTO: it has no command form for a row" }
				return true
			}
		val translation =
			CommandTranslator.translate(
				snapshotSource(),
				routeTable,
				listOf(command),
				correlation?.author,
				cycleId = correlation?.tickIndex ?: 0L
			)
		if (translation.refusals.isNotEmpty() || translation.emergency.isNotEmpty() || translation.batch.commands.isEmpty()) {
			return false
		}
		drain.holdInline(decision, correlation, translation.batch, command.rowSummary())
		return true
	}

	/** What the row drain does with a due inline row (Issue #1619). */
	private val heldRowActions =
		object : SemiAutoRowDrain.InlineActions {
			override fun commitHeld(
				row: SemiAutoRowDrain.InlineRow,
				batch: LowLevelBatch,
				correlation: CommandCorrelationMap.CommandAndTick
			): Denial? {
				heldRowBatch = batch
				try {
					return applyOne(row.decision, correlation)
				} finally {
					heldRowBatch = null
				}
			}

			override fun reportStale(
				row: SemiAutoRowDrain.InlineRow,
				correlation: CommandCorrelationMap.CommandAndTick,
				denial: Denial.Stale
			) {
				val decision = row.decision
				publishOutcome(correlation) {
					AppliedOutcome.Stale(decision.commandTypeName(), decision.extractTrainId(), denial, it.id, it.tickIndex)
				}
				reportActionOutcome(decision.recordedKind(), decision.subject(), correlation, denial)
			}
		}

	/** The drain of [run], built once per run (Issue #1481). */
	private fun routedDrainOf(run: RoutingRun): RoutedDrain {
		val cached = routedDrain
		if (cached != null && cached.run === run) return cached
		val emergency = commandExecution?.emergencyQueue?.let { EmergencyChannel(it, ::executeRoutedEmergency) }
		return RoutedDrain(run, LowLevelDrain(run.queue, ::executeRouted, emergency = emergency))
			.also { routedDrain = it }
	}

	/**
	 * A command of the emergency channel, on the routed and on the inline arm (Issue #1484): under MANUAL an LLM
	 * emergency command is dropped and logged (the author table of [manualDrops]; `EMERGENCY_SYSTEM` is never
	 * mode-gated), else it goes to the executor's emergency path.
	 */
	private fun executeRoutedEmergency(
		command: LowLevelCommand,
		drainTick: Long
	): CommitResult {
		if (manualDrops(command.author, command::class.simpleName, restricting = command is LowLevelCommand.Restricting)) {
			return CommitResult.NotCarried(
				Denial.Plain(
					DenialCode.DROPPED_INVALID,
					"${command::class.simpleName} was dropped by the dispatcher mode gate and not carried out"
				)
			)
		}
		return commandExecutor.executeEmergency(command, drainTick)
	}

	/**
	 * The routed drain of the LLM arm (Issue #1481) at D, the tick of the published snapshot: first the decisions
	 * the translator refused at N, then every queued batch through [LowLevelDrain]. Each drained command is
	 * stamped. A command the drain did not hand to [executeRouted] is reported here: one refused whole
	 * (`STALE_SNAPSHOT`) and a reroute replacement whose cancellation did not complete (`NotCarried`,
	 * `PRECONDITION_CHANGED`, as [denialOf] maps it on the inline path; the cancellation's own outcome was
	 * reported at its own commit). Every other one was reported by [executeRouted].
	 */
	private fun drainRouted(routedDrain: RoutedDrain) {
		val run = routedDrain.run
		// Every ledger refusal was decided by the routing thread at N (Issue #1572: counted apart in the run JSON).
		for (refusal in run.ledger.drainRefusals()) {
			run.stamps.noteRefusedAtTranslation(refusal.cycleId)
			reportRoutedRefusal(refusal.parent, refusal.denial, RefusalPoint.TRANSLATION)
		}
		routedDrain.drain.drainAt(snapshotSource().tick) { commit ->
			rowDrain?.noteCommit(commit)
			if (commit.isEmergency) {
				// Issue #1484: posted straight to the emergency queue, with no routed parent decision.
				run.stamps.record(commit)
				commitObserver(commit)
				return@drainAt
			}
			val unexecuted = run.ledger.take(commit.command)
			val parent = unexecuted ?: lastRoutedParent
			lastRoutedParent = null
			run.stamps.record(commit, parent?.command)
			commitObserver(commit)
			val parts = parent?.let(run.ledger::partsOf) ?: 0
			if (parent != null && parts > 1) {
				parentTally.note(parent, parts, commit)?.let { report -> reportParent(run, report) }
			} else {
				parent?.let(run.ledger::forgetParts)
				if (unexecuted != null) reportRoutedRefusal(unexecuted, refusalOf(commit.result))
			}
		}
		parentTally.unfinished().forEach { report -> reportParent(run, report) }
		rowDrain?.settleRouted()
	}

	/** The refusal of a routed command the drain did not hand to [executeRouted] (stale, or a held replacement). */
	private fun refusalOf(result: CommitResult): Denial =
		when (result) {
			is CommitResult.Refused -> result.denial
			is CommitResult.NotCarried -> result.denial
			else -> error("A routed command was neither carried out nor refused: $result")
		}

	/**
	 * Reports a routed parent of several parts once (Issue #1572, ruling R37 Q1), unless the mode gate dropped it:
	 * one action outcome with its first refusal in drain order (or none when every part was carried out) and one
	 * [AppliedOutcome.ParentOutcome] naming what its carried-out parts still changed. A partly applied parent is
	 * not `APPLIED`, so it does not restart the idle-work clock (R3).
	 */
	private fun reportParent(
		run: RoutingRun,
		report: ParentReport
	) {
		run.ledger.forgetParts(report.parent)
		if (report.gateDropped) return
		val parent = report.parent
		val correlation = parent.correlation
		val denial = report.denial
		publishOutcome(correlation) {
			AppliedOutcome.ParentOutcome(
				commandType = parent.commandTypeName(),
				trainId = parent.trainIdOf(),
				applied = denial == null,
				denial = denial,
				stillChanged = report.stillChanged.toList(),
				id = it.id,
				tickIndex = it.tickIndex,
				call = parent.command?.takeIf { parent.decision == null }?.let(CommandOutcomeText::callOf),
				firstRefusedTo = report.firstRefusedTo,
				standsAt = report.standsAt
			)
		}
		if (denial == null) parent.decision?.let { onDecisionApplied?.onDecisionApplied(it) }
		reportActionOutcome(parent.recordedKindOf(), parent.subjectOf(), correlation, denial)
	}

	/**
	 * Carries out the routed [command] (Issue #1481) through the per-decision path of its parent decision, which
	 * reaches [commit] at most once, and returns what really came of it, the command's stamp:
	 *
	 * - the port's result when the path reached the port;
	 * - [CommitResult.Refused] with the denial the action outcome carries when the path refused it before the
	 *   port: the apply-time cap (`CAP_EXCEEDED_APPLY`) or a bad argument (`DROPPED_INVALID`, also one thrown by
	 *   the executor itself);
	 * - [CommitResult.NotCarried] when the path stopped before the port: the mode gate (a MANUAL drop or a
	 *   SEMI_AUTO rejection, no refusal, which publish no outcome, as on the inline path) or the duplicate guard of
	 *   a route already applied (a `ROUTE_ALREADY_HELD_TO_SAME_TARGET` refusal its action outcome carries too,
	 *   Issue #1572);
	 * - [CommitResult.NoTrainLifecyclePort] for a hold on an applier without a lifecycle port.
	 *
	 * A parent of several commands (Issue #1572; a V2 `reroute` is `ReleaseRoute` + `SetRoute`; every V1 decision
	 * translates to one) does not run the per-decision path, which is the V1 decision's: [executePart] asks the
	 * mode gate once for the parent and carries out each part through the one fail-closed executor, and
	 * [drainRouted] reports the parent once ([reportParent]). `OutcomePerParentTest` pins it.
	 */
	private fun executeRouted(
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult {
		val run = checkNotNull(routedDrain).run
		val parent: RoutedDecision =
			checkNotNull(run.ledger.take(command)) { "A routed command has no parent decision" }
		lastRoutedParent = parent
		val parts = run.ledger.partsOf(parent)
		if (parts > 1) return executePart(parent, parts, command, snapshotTick, drainTick)
		val inFlight = RoutedInFlight(command, snapshotTick, drainTick)
		routedInFlight = inFlight
		val decision = parent.decision
		try {
			if (decision == null) {
				applyRoutedCommand(parent, inFlight)
			} else if (shouldApply(decision, parent.correlation.author, routed = true)) {
				applyOne(decision, parent.correlation)
			} else {
				inFlight.notCarried = CommitResult.NotCarried(gateDenial(parent))
			}
		} finally {
			routedInFlight = null
		}
		val outcome = inFlight.outcome()
		if (decision == null && inFlight.notCarried == null) publishCommandOutcome(parent, outcome)
		return outcome
	}

	/**
	 * Carries out a routed V2 [parent] (Issue #1588: a command with no V1 decision) through [applyCommand], which
	 * reaches the one fail-closed executor through [inFlight], and records it under its command name
	 * ([recordedAs]; a `renew_route` keeps [RENEW_ROUTE_COMMAND], which the idle clock skips). The mode gate is
	 * [commandGateOpen].
	 */
	private fun applyRoutedCommand(
		parent: RoutedDecision,
		inFlight: RoutedInFlight
	) {
		val command = checkNotNull(parent.command)
		val correlation = parent.correlation
		if (!commandGateOpen(command, correlation.author)) {
			inFlight.notCarried = CommitResult.NotCarried(gateDenial(parent))
			return
		}
		val result =
			try {
				applyCommand(command, correlation, emptyList())
			} catch (e: IllegalArgumentException) {
				logger.warn(e) { "Dropping routed ${command::class.simpleName} — invalid argument(s): ${e.message}" }
				ApplyResult(true, Denial.Plain(DenialCode.DROPPED_INVALID, e.message ?: INVALID_ARGUMENT_MESSAGE))
			}
		inFlight.denial = inFlight.denial ?: result.denial
		command.recordedAs()?.let { (kind, subject) ->
			reportActionOutcome(kind, subject, correlation, result.denial, result.refusedAt)
		}
	}

	/**
	 * The mode gate of a routed V2 command (Issue #1588): AUTO carries it out; MANUAL drops it by
	 * [ManualModeAuthority]'s author table; SEMI_AUTO carries it out (Issue #1619, ruling F3): the mode at post time
	 * decided for the parent, so a SEMI_AUTO parent reaches the drain only as a row the operator approved (author
	 * `OPERATOR`), and the drain does not gate SEMI_AUTO again (ruling F1).
	 */
	private fun commandGateOpen(
		command: HighLevelCommand,
		author: ActionAuthor?
	): Boolean =
		when (modeState?.getEffectiveMode()) {
			null, DispatcherMode.AUTO -> true
			DispatcherMode.MANUAL -> !manualDrops(author, command::class.simpleName, command.isRestricting())
			DispatcherMode.SEMI_AUTO -> true
		}

	/** Publishes the one outcome line of a routed V2 [parent] that came to [result] (Issue #1588). */
	private fun publishCommandOutcome(
		parent: RoutedDecision,
		result: CommitResult
	) {
		val command = parent.command ?: return
		val call = CommandOutcomeText.callOf(command) ?: return
		publishOutcome(parent.correlation) {
			commandOutcomeOf(call, command, result, networkActuator, it.id, it.tickIndex)
		}
	}

	/** The live active-train count if a provider is wired, else `null` (no live cap is in effect). */
	private fun liveAdmissionCount(): Int? = activeTrainCountProvider?.invoke()

	/**
	 * Carries out one part of a routed [parent] of [parts] commands (Issue #1572): the mode gate is asked once for
	 * the parent; a gate drop stamps every part `NotCarried`, as for a single command. A bad argument refuses only
	 * this part (`DROPPED_INVALID`), as the per-decision path drops only its decision.
	 */
	private fun executePart(
		parent: RoutedDecision,
		parts: Int,
		command: LowLevelCommand,
		snapshotTick: Long,
		drainTick: Long
	): CommitResult {
		val gateOpen =
			parentTally.gateOpen(parent, parts) {
				parent.decision?.let { shouldApply(it, parent.correlation.author, routed = true) }
					?: commandGateOpen(checkNotNull(parent.command), parent.correlation.author)
			}
		if (!gateOpen) return CommitResult.NotCarried(gateDenial(parent))
		// Issue #1572 review: an admission part consults the LIVE cap before each admission, the same
		// guard [applyApproveTrain] applies at apply time; part one's admission counts into the cap a
		// part two of the same parent must still respect.
		if (command is LowLevelCommand.AdmitTrain) {
			val liveCount = liveAdmissionCount()
			if (liveCount != null && liveCount >= maxConcurrentTrains) {
				// Issue #1627: the refusal's Start side is the loop's gate record, delegated before refusing.
				onApplyTimeCapacityRefusal?.invoke(command.train)
				logger.debug {
					"AdmitTrain CAP_EXCEEDED_APPLY at apply time (routed parent part): " +
						"trainId=${command.train} live=$liveCount max=$maxConcurrentTrains — admission refused"
				}
				return CommitResult.Refused(
					Denial.Plain(
						DenialCode.CAP_EXCEEDED_APPLY,
						"train ${command.train} would exceed the concurrent-trains cap " +
							"($liveCount >= $maxConcurrentTrains)"
					)
				)
			}
		}
		return try {
			// Issue #1639 review: a part that reached the kernel is counted like a single set_route.
			commandExecutor.execute(command, snapshotTick, drainTick).also {
				if (command is LowLevelCommand.SetRoute && parent.command.countsItsRouteParts()) {
					countRouteRequest(command.train, it)
				}
			}
		} catch (e: IllegalArgumentException) {
			logger.warn(e) { "executePart: dropping ${command::class.simpleName} — invalid argument(s): ${e.message}" }
			CommitResult.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, e.message ?: INVALID_ARGUMENT_MESSAGE))
		}
	}

	/**
	 * The record of a routed command the mode gate dropped (Issue #1481): the stamp's only, never reported.
	 *
	 * Interim value: `NotCarried` with a `DROPPED_INVALID` detail, because the vocabulary has no gate code and a
	 * new code would reshape the per-code rows (schema bump). A gate drop is NOT a denial (ADR part 1 §3.2): when
	 * #1482 persists the stamps it must not count this stamp as a denial or a `DROPPED_INVALID` refusal; it is
	 * recognised by its `NotCarried` result with this detail. `RoutedStampTruthTest` pins the exact value, so a
	 * change here is deliberate.
	 */
	private fun gateDenial(parent: RoutedDecision): Denial =
		Denial.Plain(
			DenialCode.DROPPED_INVALID,
			"${parent.recordedKindOf()} was dropped by the dispatcher mode gate and not carried out"
		)

	/**
	 * The denial of a route request the duplicate guard skipped, after recording it on the routed command in flight,
	 * if any, as not carried out (Issue #1481). Ruling R37 of #1572 (B1): a skipped duplicate is not a command
	 * carried out, so the action outcome carries the same denial as the stamp and never reads `APPLIED` (it does not
	 * restart the idle-work clock). It counts no failed reservation and publishes no [AppliedOutcome].
	 */
	private fun skippedDuplicate(train: String): Denial =
		Denial
			.Plain(
				DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
				"The same route of train '$train' was applied already; not carried out again"
			).also { routedInFlight?.notCarried = CommitResult.NotCarried(it) }

	/**
	 * Reports a routed decision that was refused before it reached a port (Issue #1481): to the action outcome
	 * sink with [denial], and to the next observation, as [AppliedOutcome.Stale] for `STALE_SNAPSHOT` and as
	 * [AppliedOutcome.DroppedInvalid] otherwise.
	 */
	private fun reportRoutedRefusal(
		parent: RoutedDecision,
		denial: Denial,
		refusedAt: RefusalPoint? = null
	) {
		val correlation = parent.correlation
		val call = parent.command?.takeIf { parent.decision == null }?.let(CommandOutcomeText::callOf)
		publishOutcome(correlation) {
			when {
				// Issue #1588: a V2 call's one outcome line, headed by the call as the model made it.
				call != null -> AppliedOutcome.CommandOutcome(call, false, denial, id = it.id, tickIndex = it.tickIndex)
				denial is Denial.Stale ->
					AppliedOutcome.Stale(parent.commandTypeName(), parent.trainIdOf(), denial, it.id, it.tickIndex)
				else ->
					AppliedOutcome.DroppedInvalid(
						parent.commandTypeName(),
						parent.trainIdOf(),
						denial.detail,
						it.id,
						it.tickIndex
					)
			}
		}
		reportActionOutcome(parent.recordedKindOf(), parent.subjectOf(), correlation, denial, refusedAt)
	}

	/**
	 * Applies one gated [decision] with its [correlation] and reports it: the per-decision body of
	 * [onControlStep], shared by the routed drain (Issue #1481). Runs inside the per-decision exception
	 * guard described on [onControlStep]: an [IllegalArgumentException] drops only this decision (see
	 * [dropInvalid]).
	 */
	private fun applyOne(
		decision: DispatchDecision,
		correlation: CommandCorrelationMap.CommandAndTick?
	): Denial? {
		try {
			val result = applyDecision(decision, correlation)
			// Surface applied decisions to a GUI observer so the "Why this route?"
			// panel can display the rationale. NoAction carries no rationale, and
			// dropped/refused decisions (under MANUAL, or an apply-time
			// CAP_EXCEEDED_APPLY refusal — see applyApproveTrain) are not "applied",
			// so applyDecision returns decisionApplied=false and the listener is not
			// invoked.
			if (result.decisionApplied) {
				onDecisionApplied?.onDecisionApplied(decision)
			}
			routedInFlight?.let { it.denial = it.denial ?: result.denial }
			// Notify the action outcome sink with author attribution. No logging
			// here — this runs on the sim thread and log calls inject latency.
			if (decision !is DispatchDecision.NoAction) {
				reportActionOutcome(decision.recordedKind(), decision.subject(), correlation, result.denial, result.refusedAt)
			}
			return result.denial
		} catch (e: IllegalArgumentException) {
			dropInvalid(decision, correlation, e)
			return Denial.Plain(DenialCode.DROPPED_INVALID, e.message ?: INVALID_ARGUMENT_MESSAGE)
		}
	}

	/**
	 * Drops [decision] whose arguments failed a precondition check ([e]): logs it, publishes
	 * [AppliedOutcome.DroppedInvalid] and reports a `DROPPED_INVALID` denial to the action outcome sink.
	 */
	private fun dropInvalid(
		decision: DispatchDecision,
		correlation: CommandCorrelationMap.CommandAndTick?,
		e: IllegalArgumentException
	) {
		logger.warn(e) {
			"onControlStep: dropping decision ${decision::class.simpleName} — invalid " +
				"argument(s): ${e.message}"
		}
		val message = e.message ?: INVALID_ARGUMENT_MESSAGE
		routedInFlight?.denial = Denial.Plain(DenialCode.DROPPED_INVALID, message)
		// Publish DroppedInvalid so the agent learns that its command was
		// dropped — a silently lost outcome is how this class of bug hides.
		publishOutcome(correlation) {
			AppliedOutcome.DroppedInvalid(
				commandType = decision.commandTypeName(),
				trainId = decision.extractTrainId(),
				message = message,
				id = it.id,
				tickIndex = it.tickIndex
			)
		}
		// Notify the action outcome sink about the drop. No logging here —
		// this runs on the sim thread.
		if (decision !is DispatchDecision.NoAction) {
			reportActionOutcome(
				decision.recordedKind(),
				decision.subject(),
				correlation,
				Denial.Plain(DenialCode.DROPPED_INVALID, message)
			)
		}
	}

	/**
	 * Publishes the [ActionOutcome] for one applied/failed command, recorded as [decisionKind] with
	 * [subject], to [actionOutcomeSink]. No-logging — runs on the sim thread; a log call here would inject
	 * latency into the physics loop (see [ActionOutcomeSink] contract).
	 *
	 * No-op when [actionOutcomeSink] is null; the callers never report a `NoAction` / `no_op`, which
	 * carries no author attribution. The [denial] argument drives the
	 * phase: `null` → [ActionPhase.APPLIED]; a COMMIT denial → [ActionPhase.APPLIED_THEN_FAILED] (Issue #1464); a
	 * PRE_CHECK denial (a skipped duplicate, a refusal at translation) → [ActionPhase.REJECTED_BY_VALIDATOR], the
	 * phase the [ActionOutcome] stage invariant requires for it (Issue #1572). Neither refusal phase is `APPLIED`,
	 * so neither restarts the idle-work clock. The catch path passes a `DROPPED_INVALID` denial. The outcome names
	 * the decision's command, train and endpoints ([ActionSubject]).
	 *
	 * (Extracted from [onControlStep] to keep that method within the detekt LongMethod budget.)
	 */
	private fun reportActionOutcome(
		decisionKind: String,
		subject: ActionSubject,
		correlation: CommandCorrelationMap.CommandAndTick?,
		denial: Denial?,
		refusedAt: RefusalPoint? = null
	) {
		if (actionOutcomeSink == null) return
		val authored =
			AuthoredAction(
				// Issue #1477: no correlation means no known author. The outcome carries a null
				// author and is counted as unattributed, never under LLM.
				author = correlation?.author,
				reason = correlation?.reason ?: "",
				decisionKind = decisionKind,
				tickIndex = correlation?.tickIndex ?: AuthoredAction.UNATTRIBUTED_TICK_INDEX
			)
		val phase =
			when {
				denial == null -> ActionPhase.APPLIED
				denial.stage == DenialStage.PRE_CHECK -> ActionPhase.REJECTED_BY_VALIDATOR
				else -> ActionPhase.APPLIED_THEN_FAILED
			}
		actionOutcomeSink.onActionOutcome(
			ActionOutcome(phase, denial, authored, subject, refusedAt = refusedAt?.takeIf { denial != null })
		)
	}

	/**
	 * Consults [modeState] (if wired) to decide whether [decision] should be applied or dropped outright; a
	 * SEMI_AUTO decision of an inline arm was held as a row before ([holdsRow], Issue #1619).
	 *
	 * Returns `true` when the caller should proceed to [applyDecision], `false` when
	 * the decision has been dropped by the mode gate (a debug/warn line has been
	 * logged and no actuator side effect must occur).
	 *
	 * [DispatchDecision.NoAction] always returns `true` — applying it is a no-op
	 * regardless of mode, and short-circuiting it here would suppress the exhaustive-
	 * `when` guarantee in [applyDecision]. Under MANUAL only an [ActionAuthor.OPERATOR] decision passes
	 * ([manualDrops], owner ruling R36 on #1484).
	 */
	private fun shouldApply(
		decision: DispatchDecision,
		author: ActionAuthor?,
		routed: Boolean = false
	): Boolean {
		val state = modeState ?: return true
		if (decision is DispatchDecision.NoAction) return true
		return when (state.getEffectiveMode()) {
			DispatcherMode.AUTO -> true
			DispatcherMode.MANUAL -> !manualDrops(author, decision::class.simpleName)
			// Issue #1619: an inline decision reaches here in SEMI_AUTO only when it holds no row (an approved row of
			// author OPERATOR, an emergency command, a translator refusal); a routed one was decided at post time.
			DispatcherMode.SEMI_AUTO ->
				if (routed || author == ActionAuthor.OPERATOR || semiAutoRows != null) {
					true
				} else {
					logger.warn {
						"Dropping decision under DispatcherMode.SEMI_AUTO: no row holder wired " +
							"(${decision::class.simpleName})"
					}
					false
				}
		}
	}

	// Returns `true` when the decision was actually applied (so [onDecisionApplied] should fire); `false`
	// for [DispatchDecision.NoAction] and for an [DispatchDecision.ApproveTrain] refused at apply time
	// (CAP_EXCEEDED_APPLY) — those are not "applied" and must not surface to the GUI "Why this route?"
	// observer. Every decision with a command form goes through the translator (Issue #1480).
	private fun applyDecision(
		decision: DispatchDecision,
		correlation: CommandCorrelationMap.CommandAndTick?
	): ApplyResult =
		when (decision) {
			// ── Tool-driven subtypes with no command form: today's direct port call ──────
			// SetSignalAspect and SetSwitchPosition publish no outcome (no AppliedOutcome is defined for them).
			// A routed parent never takes the direct port call: its low-level command goes through the one
			// fail-closed executor (the routing thread refuses these two decisions before they get here).
			is DispatchDecision.SetSignalAspect ->
				routedInFlight?.let { ApplyResult(true, denialOf(executeInFlight(it))) } ?: run {
					val applied = applyThroughSharedHelper<ToolDrivenOutcome.SignalSet>(decision).applied
					ApplyResult(true, if (applied) null else refusedSignal(decision))
				}
			is DispatchDecision.SetSwitchPosition ->
				routedInFlight?.let { ApplyResult(true, denialOf(executeInFlight(it))) } ?: run {
					val applied = applyThroughSharedHelper<ToolDrivenOutcome.SwitchSet>(decision).applied
					ApplyResult(true, if (applied) null else refusedSwitch(decision))
				}
			else -> applyCommand(checkNotNull(decision.toHighLevelCommand()), correlation, decision.rationale)
		}

	/**
	 * Carries out one [command] through the translator and the drain, with today's bookkeeping and outcomes
	 * per command type (Issue #1480). [rationale] is the decision's, for the log lines; empty for a command a
	 * CI twin hands in.
	 */
	private fun applyCommand(
		command: HighLevelCommand,
		correlation: CommandCorrelationMap.CommandAndTick?,
		rationale: List<String>
	): ApplyResult =
		when (command) {
			is HighLevelCommand.ApproveTrain -> {
				val admitted = applyApproveTrain(command.train, rationale, correlation)
				ApplyResult(admitted, if (!admitted) capExceededDenial(command.train) else null)
			}
			// Same decisionApplied convention as the RequestRoute branch below: the actuator was reached
			// either way, only the denial — driving the actionOutcomeSink's phase/code — varies with the
			// reservation result (Issue #1365). A translator refusal never reached it ([refusedV1Route]).
			is HighLevelCommand.ReservePath -> applyReservePath(command, correlation)
			is HighLevelCommand.NoOp -> ApplyResult(false)
			// Issue #1258: a refused release is this dispatcher-authored command's denial; a deferral is not.
			is HighLevelCommand.CancelTrainRoutes -> ApplyResult(true, applyReleaseRoute(command, correlation, rationale))
			// decisionApplied stays true regardless of RouteRequestResult: the actuator was reached and the
			// attempt is surfaced to the GUI "Why this route?" observer either way. Only the denial — which
			// drives actionOutcomeSink's phase/code — varies with the actual result. A translator refusal
			// never reached the actuator, so it is not applied ([refusedV1Route]).
			is HighLevelCommand.RequestRoute -> applyRequestRoute(command, correlation, rationale)
			// V2 commands, carried out with their typed denial. A set_route the port answered is counted like a V1
			// route request: a grant as a block transition, a refusal as a failed reservation ([countRouteRequest]).
			is HighLevelCommand.SetRoute,
			is HighLevelCommand.Reroute,
			is HighLevelCommand.CancelRoute,
			is HighLevelCommand.RenewRoute,
			is HighLevelCommand.HoldTrain,
			is HighLevelCommand.ReleaseHold -> {
				// [commit] counts each set part that reached the kernel ([countSetRoutes]).
				val result = commit(command, correlation)
				val refusedAt = RefusalPoint.TRANSLATION.takeIf { refusedAtTranslation }
				refusedAtTranslation = false
				ApplyResult(true, denialOf(result), refusedAt)
			}
		}

	/**
	 * The run bookkeeping of a V2 `set_route` of [train] that [committed] (review of #1588 PR 2): a reservation the
	 * port granted counts one block transition and one it refused counts one failed reservation, as the V1
	 * `ReservePath` and `RequestRoute` paths count theirs. A refusal before the port counts neither.
	 */
	private fun countRouteRequest(
		train: String,
		committed: CommitResult
	) {
		when (val result = (committed as? CommitResult.RouteRequested)?.result) {
			null -> Unit
			is RouteRequestResult.Reserved -> onBlockTransition(train)
			is RouteRequestResult.Denied -> onFailedReservation(train, result)
		}
	}

	/**
	 * Carries out the high-level [commands] a CI twin hands in directly, inline and in order, each with
	 * author [author] (Issue #1480; ADR part 1 §3.4: an inline arm has no high-level queue, so the commands go
	 * to the translator with no `ActuatorCommandQueue` and no correlation map). Each command is recorded like
	 * the same decision posted through the queue ([recordedAs]), with [reason] and [tickIndex]. A bad
	 * argument drops only that command, as in [onControlStep]. A `no_op` is applied and never recorded. Under
	 * [DispatcherMode.MANUAL] every other command is dropped unrecorded, as a decision is (Issue #1483), unless its
	 * [author] is [ActionAuthor.OPERATOR] (owner ruling R36 on #1484: the operator may end any hold).
	 *
	 * Called on the simulation thread, inside the control step.
	 */
	fun applyCommands(
		commands: List<HighLevelCommand>,
		author: ActionAuthor,
		reason: String,
		tickIndex: Long
	) {
		for (command in commands) {
			if (command !is HighLevelCommand.NoOp && manualDrops(author, command::class.simpleName, command.isRestricting())) {
				continue
			}
			val correlation =
				CommandCorrelationMap.CommandAndTick(CommandId(inlineCommandIds.incrementAndGet()), tickIndex, author, reason)
			val recorded = command.recordedAs()
			val result =
				try {
					applyCommand(command, correlation, emptyList())
				} catch (e: IllegalArgumentException) {
					logger.warn(e) { "applyCommands: dropping ${command::class.simpleName} — invalid argument(s): ${e.message}" }
					ApplyResult(true, Denial.Plain(DenialCode.DROPPED_INVALID, e.message ?: INVALID_ARGUMENT_MESSAGE))
				}
			if (recorded != null) {
				reportActionOutcome(recorded.first, recorded.second, correlation, result.denial, result.refusedAt)
			}
		}
	}

	/**
	 * Whether the effective mode is MANUAL and drops the action [what] of [author] (a debug line is logged): the one
	 * author table of [ManualModeAuthority] (owner ruling R36, traffic-simulation-expert rulings M1 and M2 on #1484).
	 * The operator may end any hold, whoever set it; `EMERGENCY_SYSTEM` passes with a [restricting] action only; every
	 * other author is dropped (the caller lets `no_op` through first). A change of mode itself touches no hold.
	 */
	private fun manualDrops(
		author: ActionAuthor?,
		what: String?,
		restricting: Boolean = false
	): Boolean {
		if (!ManualModeAuthority.drops(modeState?.getEffectiveMode(), author, restricting)) return false
		logger.debug { "Dropping $what of $author under DispatcherMode.MANUAL" }
		return true
	}

	/**
	 * Translates [command] against the tick's published snapshot, posts it and drains it (Issue #1480): the
	 * result of its one low-level command, or the translator's refusal (a V1 route command too, since Issue #1657:
	 * its callers hand that to [refusedV1Route]). A translation that produced neither
	 * a refusal nor a command (a produced emergency command is refused from the #1480 fix round, so this
	 * cannot come from it) is refused rather than left without a result: the applier never crashes on empty
	 * commits.
	 */
	private fun commit(
		command: HighLevelCommand,
		correlation: CommandCorrelationMap.CommandAndTick?
	): CommitResult {
		val countsRouteParts = command.countsItsRouteParts()
		routedInFlight?.let { return executeInFlight(it, countsRouteParts) }
		heldRowBatch?.let { held ->
			heldRowBatch = null
			val commits = pipeline.runTranslated(held, snapshotSource().tick)
			if (countsRouteParts) countSetRoutes(commits)
			return commits.lastOrNull()?.result
				?: CommitResult.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, "The held row drained no command"))
		}
		val planning = snapshotSource()
		val cycle = pipeline.run(planning, listOf(command), correlation?.author, cycleId = correlation?.tickIndex ?: 0L)
		cycle.refusals.firstOrNull()?.let {
			refusedAtTranslation = true
			return CommitResult.Refused(it.denial)
		}
		if (countsRouteParts) countSetRoutes(cycle.commits)
		return cycle.commits.lastOrNull()?.result
			?: CommitResult.Refused(
				Denial.Plain(DenialCode.DROPPED_INVALID, "${command::class.simpleName} translated to no command")
			)
	}

	/** Carries out the routed command [inFlight] through the one fail-closed executor (Issue #1481). */
	private fun executeInFlight(
		inFlight: RoutedInFlight,
		countsRouteParts: Boolean = false
	): CommitResult {
		check(inFlight.result == null) { "A routed command reached its port twice" }
		return commandExecutor.execute(inFlight.command, inFlight.snapshotTick, inFlight.drainTick).also {
			inFlight.result = it
			if (countsRouteParts) {
				(inFlight.command as? LowLevelCommand.SetRoute)?.let { route -> countRouteRequest(route.train, it) }
			}
		}
	}

	/**
	 * Counts every V2 `SetRoute` part of an inline cycle's [commits] that reached the kernel (Issue #1639 review: one
	 * LLM command per tool call, the kernel figures per part): a reroute's set part, and each route of a set_route
	 * chain; a later route of a broken chain, not carried out, counts nothing ([countRouteRequest]).
	 */
	private fun countSetRoutes(commits: List<CommandCommit>) {
		commits.forEach { commit ->
			(commit.command as? LowLevelCommand.SetRoute)?.let { countRouteRequest(it.train, commit.result) }
		}
	}

	/**
	 * The route-request result a V1 route command committed to, or `null` when it did not reach the port: since
	 * Issue #1657 the translator can refuse a V1 `ReservePath` / `RequestRoute` (`ORIGIN_NOT_AT_TRAIN_POSITION`),
	 * and [commit] refuses a translation to no command. The caller hands that to [refusedV1Route].
	 */
	private fun routeResultOf(result: CommitResult): RouteRequestResult? =
		when (result) {
			is CommitResult.RouteRequested -> result.result
			is CommitResult.Refused, is CommitResult.NotCarried -> null
			else -> error("A route request committed to $result")
		}

	/**
	 * Reports a V1 route [command] that [committed] to a refusal before the port (ruling of the #1584a / #1657
	 * fork): recorded the way the routed path records a translator refusal ([reportRoutedRefusal]). The denial is
	 * refused at [RefusalPoint.TRANSLATION] when the translator decided it, [AppliedOutcome.DroppedInvalid] is
	 * published, and the decision is not applied (the actuator was never reached). No failed reservation and no
	 * block transition is counted, and the duplicate guard does not record the route, so a correct retry is
	 * carried out.
	 */
	private fun refusedV1Route(
		command: HighLevelCommand,
		committed: CommitResult,
		correlation: CommandCorrelationMap.CommandAndTick?
	): ApplyResult {
		val denial = checkNotNull(denialOf(committed)) { "A refused route request carries no denial: $committed" }
		val refusedAt = RefusalPoint.TRANSLATION.takeIf { refusedAtTranslation }
		refusedAtTranslation = false
		val subject = command.recordedAs()?.second
		logger.debug { "${subject?.command}: refused before the port for ${subject?.trainId}: ${denial.detail}" }
		publishOutcome(correlation) {
			AppliedOutcome.DroppedInvalid(
				subject?.command.orEmpty(),
				subject?.trainId.orEmpty(),
				denial.detail,
				it.id,
				it.tickIndex
			)
		}
		return ApplyResult(false, denial, refusedAt)
	}

	/**
	 * The denial of a refused [DispatchDecision.SetSignalAspect]: the port answered `false` (Issue #1485), so
	 * the command was not carried out and must not restart the idle-work clock. Reuses
	 * [DenialCode.DROPPED_INVALID]; a new code would reshape the per-code rows (schema bump).
	 */
	private fun refusedSignal(decision: DispatchDecision.SetSignalAspect): Denial =
		Denial.Plain(DenialCode.DROPPED_INVALID, "Signal '${decision.semaphoreName}' does not exist or is constant")

	/**
	 * The denial of a refused [DispatchDecision.SetSwitchPosition], as [refusedSignal]. A "locked" switch is
	 * really WAIT-class rather than NEVER; a future `set_switch` tool leaf owns a dedicated code.
	 */
	private fun refusedSwitch(decision: DispatchDecision.SetSwitchPosition): Denial =
		Denial.Plain(DenialCode.DROPPED_INVALID, "Switch '${decision.switchName}' does not exist or is locked")

	/**
	 * Publishes an [AppliedOutcome] built by [outcome] to [outcomeSink] when [correlation] is
	 * non-null; a no-op otherwise.
	 *
	 * Every apply-time branch that reports an outcome (approve, release, reserve, and each
	 * `RequestRoute` result variant) repeats the same "only publish when correlated, using the
	 * correlation's `id`/`tickIndex`" shape — this collapses that repeated boilerplate into one
	 * place. [outcome] receives the non-null [CommandCorrelationMap.CommandAndTick] so callers
	 * that have nothing to publish ([correlation] `== null`) never construct the [AppliedOutcome]
	 * instance.
	 */
	private inline fun publishOutcome(
		correlation: CommandCorrelationMap.CommandAndTick?,
		outcome: (CommandCorrelationMap.CommandAndTick) -> AppliedOutcome
	) {
		if (correlation != null) {
			outcomeSink?.publish(outcome(correlation))
		}
	}

	/**
	 * Admits [train] (through the translator and the drain, Issue #1480) after checking the live active-train count (if
	 * [activeTrainCountProvider] is wired) and either admitting the train or refusing
	 * with [ApplyFailureCode.CAP_EXCEEDED_APPLY].
	 *
	 * ## Cap enforcement at apply time
	 *
	 * When [activeTrainCountProvider] is non-null, this method reads the **live** count
	 * from the sim thread before invoking [onApproveTrain].  Because both the read and
	 * the admission callback are on the same kDisco thread, two `ApproveTrain` commands
	 * drained in the same tick see the updated count after the first admission: the first
	 * command is admitted (count goes from N to N+1), and if N+1 equals [maxConcurrentTrains]
	 * the second command receives [ApplyFailureCode.CAP_EXCEEDED_APPLY] — the stale-snapshot race
	 * that was possible with [ActionValidator]'s pre-queue check alone is closed.
	 *
	 * When [activeTrainCountProvider] is `null`, no apply-time cap check is performed and
	 * [onApproveTrain] is always invoked (the behaviour for callers that rely on
	 * [ShuntingLoop.approveQueuedTrain]'s own inner guard).
	 *
	 * @return `true` when the train was admitted ([onApproveTrain] invoked); `false` when the
	 *   cap was already reached and the admission was refused with [ApplyFailureCode.CAP_EXCEEDED_APPLY].
	 *   The Boolean lets [onControlStep] skip [onDecisionApplied] for a refusal — a refused
	 *   admission was not "applied" and must not surface to the GUI "Why this route?" observer.
	 */
	private fun applyApproveTrain(
		train: String,
		rationale: List<String>,
		correlation: CommandCorrelationMap.CommandAndTick?
	): Boolean {
		val liveCount = liveAdmissionCount()
		if (liveCount != null && liveCount >= maxConcurrentTrains) {
			// Issue #1627: the refusal's Start side is the loop's gate record, delegated before refusing.
			onApplyTimeCapacityRefusal?.invoke(train)
			logger.debug {
				"ApproveTrain CAP_EXCEEDED_APPLY at apply time: trainId=$train " +
					"live=$liveCount max=$maxConcurrentTrains — admission refused"
			}
			publishOutcome(correlation) {
				AppliedOutcome.Approved(
					trainId = train,
					admitted = false,
					reason = ApplyFailureCode.CAP_EXCEEDED_APPLY,
					id = it.id,
					tickIndex = it.tickIndex
				)
			}
			return false
		}
		logger.debug {
			"Applying ApproveTrain: trainId=$train" +
				rationale.toRationaleLogSuffix()
		}
		commit(HighLevelCommand.ApproveTrain(train), correlation)
		publishOutcome(correlation) {
			AppliedOutcome.Approved(
				trainId = train,
				admitted = true,
				id = it.id,
				tickIndex = it.tickIndex
			)
		}
		return true
	}

	/**
	 * Applies [command] through the translator and the drain (Issue #1480), whose port call is
	 * [NetworkActuatorPort.requestRoute], guarding against
	 * duplicate application of an already-successfully-reserved hop.
	 *
	 * ## Duplicate-decision race
	 *
	 * [AgentLoopDriver][cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver] runs on its
	 * own thread, decoupled from the sim thread that applies its decisions. Because
	 * headless runs are not wall-clock throttled, several sim ticks can elapse before the
	 * driver thread is scheduled again — so it can legitimately decide the *same*
	 * `ReservePath` more than once before its first application is reflected back into
	 * the observation it reads next.
	 *
	 * Re-applying an already-owned hop is not a harmless no-op: it corrupts
	 * `PathReservationRegistry`'s merge logic (the incoming path's `start` no longer
	 * overlaps the already-advanced registered `target`), splicing a stale segment back
	 * into the train's registered path and permanently stalling its position tracking.
	 *
	 * Skipping a triple already recorded in [appliedReservations] restores "at most one
	 * real application per reservation need", without touching the shared
	 * navigation/registry code that other callers (e.g. `InOutWorker`) also depend on.
	 *
	 * @return The typed denial of the reservation result (Issue #1464) — `null` for a success; the
	 *   `ROUTE_ALREADY_HELD_TO_SAME_TARGET` denial of a duplicate skipped before the actuator was consulted (Issue
	 *   #1572, [skippedDuplicate]); the port's own denial otherwise,
	 *   mirroring the mapping in [applyRequestRoute] (Issue #1365 — a refused `ReservePath` must
	 *   reach the run recorder under its code, like a refused `RequestRoute` does).
	 */
	private fun applyReservePath(
		command: HighLevelCommand.ReservePath,
		correlation: CommandCorrelationMap.CommandAndTick?
	): ApplyResult {
		val reservationKey = ReservationKey(command.train, command.fromSemaphoreName, command.toTargetName)
		if (reservationKey in appliedReservations) {
			logger.debug {
				"Skipping duplicate ReservePath: trainId=${command.train} " +
					"${command.fromSemaphoreName} → ${command.toTargetName} (already applied)"
			}
			return ApplyResult(true, skippedDuplicate(command.train))
		}

		logger.debug {
			"Applying ReservePath: trainId=${command.train} " +
				"${command.fromSemaphoreName} → ${command.toTargetName}"
		}
		val committed = commit(command, correlation)
		val result = routeResultOf(committed) ?: return refusedV1Route(command, committed, correlation)
		return ApplyResult(true, reservePathDenial(command, reservationKey, result))
	}

	/**
	 * The bookkeeping and the typed denial of a [ReservePath][HighLevelCommand.ReservePath] the port answered with
	 * [result] (extracted from [applyReservePath] when a translator refusal got its own branch, Issue #1657).
	 */
	private fun reservePathDenial(
		command: HighLevelCommand.ReservePath,
		reservationKey: ReservationKey,
		result: RouteRequestResult
	): Denial? {
		// Exhaustive `when` *expression* over the sealed RouteRequestResult type —
		// returning the `when` forces the compiler to enforce coverage, so a future
		// subtype addition fails to compile here instead of being silently ignored
		// (matches the pattern in DefaultNetworkActuatorPort.requestRoute).
		return when (result) {
			is RouteRequestResult.Reserved -> {
				logger.debug {
					"ReservePath: reserved ${result.blocksCount} block(s) for ${command.train}"
				}
				appliedReservations.add(reservationKey)
				onBlockTransition(command.train)
				null
			}
			is RouteRequestResult.AllPathsBlocked -> {
				logger.warn {
					"ReservePath: all paths blocked for ${command.train} " +
						"(${command.fromSemaphoreName} → ${command.toTargetName}); " +
						"attempted: ${result.attemptedPaths}"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.Conflict -> {
				logger.warn {
					"ReservePath: conflict for ${command.train} — " +
						"block '${result.blockName ?: "unnamed"}' owned by '${result.existingOwner}'"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			// Issue #1464: an over-budget search logs like no route but reports its own denial
			// (ROUTE_SEARCH_INCONCLUSIVE, which has no legacy apply failure).
			is RouteRequestResult.NoRouteExists,
			is RouteRequestResult.RouteSearchInconclusive -> {
				logger.warn {
					"ReservePath: no route exists " +
						"${command.fromSemaphoreName} → ${command.toTargetName} " +
						"for ${command.train}"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.UnresolvedEndpoint -> {
				logger.warn {
					"ReservePath: unresolved endpoint '${result.endpointName}' for ${command.train} " +
						"(${command.fromSemaphoreName} → ${command.toTargetName})"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.OriginNotContiguous -> {
				logger.warn {
					"ReservePath: origin '${command.fromSemaphoreName}' is not contiguous " +
						"with ${command.train}: ${result.reason}"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.GeometricallyImpossible -> {
				logger.warn {
					"ReservePath: geometrically impossible for ${command.train} " +
						"(${command.fromSemaphoreName} → ${command.toTargetName}): ${result.reason}"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.DivergesFromHeldRoute -> {
				logger.warn {
					"ReservePath: route diverges from the held route for ${command.train} " +
						"(${command.fromSemaphoreName} → ${command.toTargetName}, " +
						"held target ${result.heldTarget}): ${result.reason}"
				}
				onFailedReservation(command.train, result)
				result.denial
			}
			is RouteRequestResult.UnknownTrain -> reservePathForUnknownTrain(command, result)
			// Issue #1465: unreachable, ReservePath passes no precondition.
			is RouteRequestResult.PreconditionChanged -> {
				logger.warn { "ReservePath: precondition changed for ${command.train}: ${result.denial.detail}" }
				onFailedReservation(command.train, result)
				result.denial
			}
		}
	}

	/**
	 * The [RouteRequestResult.UnknownTrain] branch of [applyReservePath] (Issue #1459), extracted for
	 * the detekt LongMethod budget: counted as a failed reservation and reported with the port's
	 * `UNRESOLVED_TRAIN` denial (Issue #1464 ruling R2.1; `DROPPED_INVALID` before). The command is one
	 * the validator should have refused.
	 */
	private fun reservePathForUnknownTrain(
		command: HighLevelCommand.ReservePath,
		result: RouteRequestResult.UnknownTrain
	): Denial {
		logger.warn {
			"ReservePath: unknown train '${result.trainName}' " +
				"(${command.fromSemaphoreName} → ${command.toTargetName}): neither approved nor queued"
		}
		onFailedReservation(command.train, result)
		return result.denial
	}

	/**
	 * Applies the V1 by-train release [command] through the translator and the drain (Issue #1480), whose
	 * port call is [NetworkActuatorPort.releaseRouteDetailed], logs it as before, and publishes an
	 * [AppliedOutcome.Released] built from the reported [RouteRelease] when a [correlation] is available.
	 * Returns [RouteRelease.refused], the `RELEASE_REFUSED` denial of a refused release (Issue #1258), or
	 * `null`.
	 */
	private fun applyReleaseRoute(
		command: HighLevelCommand.CancelTrainRoutes,
		correlation: CommandCorrelationMap.CommandAndTick?,
		rationale: List<String>
	): Denial? {
		logger.debug {
			"$TOOL_DRIVEN_LOG_PREFIX: applying ReleaseRoute trainName=${command.train}" + rationale.toRationaleLogSuffix()
		}
		val result = commit(command, correlation)
		check(result is CommitResult.RouteReleased) { "A by-train release committed to $result" }
		val release = result.release
		logRouteRelease(TOOL_DRIVEN_LOG_PREFIX, command.train, release)
		publishOutcome(correlation) {
			AppliedOutcome.Released(
				trainId = command.train,
				anyReleased = release.anyReleased,
				deferredBlockIds = release.deferredBlockIds,
				id = it.id,
				tickIndex = it.tickIndex,
				refused = release.refused
			)
		}
		return release.refused
	}

	/**
	 * Applies the tool-driven [decision] through [applyToolDrivenToActuator] — the single
	 * source of its actuator call and logging — and returns the [ToolDrivenOutcome] the helper
	 * reported, which must be a [T] for this decision subtype.
	 *
	 * @since Issue #960
	 */
	private inline fun <reified T : ToolDrivenOutcome> applyThroughSharedHelper(decision: DispatchDecision): T {
		var reported: ToolDrivenOutcome? = null
		decision.applyToolDrivenToActuator(networkActuator, TOOL_DRIVEN_LOG_PREFIX) { reported = it }
		val outcome = reported
		check(outcome is T) { "applyToolDrivenToActuator reported $outcome for $decision" }
		return outcome
	}

	/**
	 * Applies the V1 route request [command] through the translator and the drain (Issue #1480), whose port
	 * call is [NetworkActuatorPort.requestRoute] (once), logs the result as before, and publishes the
	 * [AppliedOutcome] matching the reported [RouteRequestResult] ([requestRouteOutcome]) when a [correlation]
	 * is available.
	 *
	 * ## Duplicate-suppression guard
	 *
	 * Symmetric to [applyReservePath]: an exact `trainName|fromEndpointName|toEndpointName` triple
	 * already successfully applied is skipped on re-entry. The guard is **dormant today** because
	 * `ActionValidator.validateRequestRouteConflict` rejects any second `RequestRoute` for a train
	 * that already holds a reservation before it reaches this applier — so a duplicate never gets
	 * this far. It becomes **load-bearing once a future validator fix** lets the validator accept
	 * a contiguous forward extension (`from == existing.target`): at that point a train may
	 * legitimately re-emit the *same* `RequestRoute` while its first application is still in
	 * flight, and re-applying it would corrupt the `PathReservationRegistry` merge exactly as
	 * `applyReservePath`'s guard prevents for `ReservePath`. Recording the triple only on
	 * `Reserved` keeps the guard aligned with actual successful application. A grant also counts a block
	 * transition, restoring that count for the [DispatchTickLoop]-emitted `RequestRoute` path.
	 */
	private fun applyRequestRoute(
		command: HighLevelCommand.RequestRoute,
		correlation: CommandCorrelationMap.CommandAndTick?,
		rationale: List<String>
	): ApplyResult {
		val reservationKey = ReservationKey(command.train, command.fromName, command.toName)
		if (reservationKey in appliedRequestRoutes) {
			logger.debug {
				"DispatchDecisionApplier: skipping duplicate RequestRoute: " +
					"trainName=${command.train} ${command.fromName} → ${command.toName} (already applied)"
			}
			return ApplyResult(true, skippedDuplicate(command.train))
		}
		logger.debug {
			"$TOOL_DRIVEN_LOG_PREFIX: applying RequestRoute trainName=${command.train}, from=${command.fromName}, " +
				"to=${command.toName}" + rationale.toRationaleLogSuffix()
		}
		val committed = commit(command, correlation)
		val result = routeResultOf(committed) ?: return refusedV1Route(command, committed, correlation)
		logRequestRouteResult(TOOL_DRIVEN_LOG_PREFIX, command.train, command.fromName, command.toName, result)
		if (result is RouteRequestResult.Reserved) {
			appliedRequestRoutes.add(reservationKey)
			onBlockTransition(command.train)
		} else {
			// Issue #1304: a refusal of an LLM request_route counts like a refused ReservePath, once.
			onFailedReservation(command.train, result)
		}
		publishOutcome(correlation) { requestRouteOutcome(command, result, it.id, it.tickIndex) }
		return ApplyResult(true, (result as? RouteRequestResult.Denied)?.denial)
	}

	/** The `CAP_EXCEEDED_APPLY` denial of an admission refused at apply time (Issue #1464). */
	private fun capExceededDenial(train: String): Denial =
		Denial.Plain(
			DenialCode.CAP_EXCEEDED_APPLY,
			"Admission of train $train refused at apply time: the station already holds " +
				"$maxConcurrentTrains concurrent trains"
		)
}

/**
 * Returns the tool name for this decision type, used in
 * [AppliedOutcome.DroppedInvalid.commandType] to identify which tool was attempted.
 *
 * Top-level `internal` so the mapping can be asserted directly by tests without constructing
 * a [DispatchDecisionApplier]. Reads [DispatchDecisionKind.commandType] since Issue #969.
 */
internal fun DispatchDecision.commandTypeName(): String = kind.commandType

/**
 * The command, train and endpoints of this decision, as an [ActionOutcome] names them (Issue #1464): the
 * route endpoints of [DispatchDecision.RequestRoute] and [DispatchDecision.ReservePath], none otherwise.
 */
internal fun DispatchDecision.subject(): ActionSubject =
	when (this) {
		is DispatchDecision.RequestRoute -> ActionSubject(commandTypeName(), trainName, fromEndpointName, toEndpointName)
		is DispatchDecision.ReservePath -> ActionSubject(commandTypeName(), trainId, fromSemaphoreName, toTargetName)
		else -> ActionSubject(commandTypeName(), extractTrainId())
	}

/**
 * Returns the train identifier carried by this decision, or an empty string when no train
 * identifier is applicable (e.g. [DispatchDecision.NoAction]). Reads
 * [DispatchDecision.trainName] since Issue #969, except for [DispatchDecision.SetSignalAspect].
 *
 * Top-level `internal` for the same reason as [commandTypeName] — pure projection, no
 * applier state, exhaustively testable.
 */
internal fun DispatchDecision.extractTrainId(): String =
	// SetSignalAspect keeps the empty identifier it had before #969 even when it carries a
	// trainName: the value reaches the model through AppliedOutcome.DroppedInvalid, and the
	// trainName on SetSignalAspect is attribution for the reservation tracker, not the
	// command's subject. Changing it would change what the agent is told.
	if (kind == DispatchDecisionKind.SET_SIGNAL_ASPECT) "" else trainName ?: ""

/** The decision kind an [ActionOutcome] records for this decision: its simple name, as always. */
internal fun DispatchDecision.recordedKind(): String = this::class.simpleName ?: "Unknown"

/** Whether this high-level command travels on the emergency channel (Issue #1484): `cancel_route` with `emergency`. */
internal fun HighLevelCommand.isRestricting(): Boolean = this is HighLevelCommand.CancelRoute && emergency

/** The typed denial a commit carries, or `null` for one that succeeded (Issue #1480). */
internal fun denialOf(result: CommitResult): Denial? =
	when (result) {
		is CommitResult.EmergencyStopped -> result.releaseDenial
		is CommitResult.Refused -> result.denial
		is CommitResult.NotCarried -> result.denial
		is CommitResult.RouteRequested -> (result.result as? RouteRequestResult.Denied)?.denial
		is CommitResult.RouteReleased -> result.release.refused
		CommitResult.Admitted, CommitResult.Done, CommitResult.Held, CommitResult.NoTrainLifecyclePort -> null
	}

/**
 * Whether the run bookkeeping counts this parent's low-level `SetRoute` parts (Issue #1639 review): only the V2
 * route parents, `set_route` and `reroute`. The V1 family (`ReservePath`, `RequestRoute`) counts its own route
 * request in its own branch, so counting its parts here as well would count each grant twice.
 */
private fun HighLevelCommand?.countsItsRouteParts(): Boolean =
	this is HighLevelCommand.SetRoute || this is HighLevelCommand.Reroute
