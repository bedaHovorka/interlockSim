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

import cz.vutbr.fit.interlockSim.context.navigation.ExpiryClockReading
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.BlockOccupancyReading
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.SweeperReleaseKind
import cz.vutbr.fit.interlockSim.sim.emitRunAccountingEvent
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Reclaims track reservations that nothing else in the system can release (Issue #847 round 3,
 * PR #891 defect B).
 *
 * ## The gap this fills
 *
 * `PathReservationRegistry` releases a reservation in exactly three ways: a train's `Tail`
 * physically leaving a block it entered (`unregisterBlock`), the train's journey completing
 * (`releaseTrainReservations`), or an explicit `releasePath`. Every one of them requires the train
 * to *consume* the route. A route that is granted and never travelled was therefore permanent until
 * Issue #1174 (below): the registry itself has no sweeper, timeout or TTL.
 *
 * ## Registration timestamps are a fact, not this sweeper's rule (Issue #975)
 *
 * The registry records when each block was registered (`getRegisteredAtSimTime`). That is a
 * read-only fact; the registry expires nothing by it, and staleness stays this sweeper's own rule
 * (see Policy). The per-block age is deliberately **not** the rule. A route is registered in one
 * call, so all its blocks share one timestamp, and entering a reserved block is not a registry write
 * (only the `Tail` leaving a rear block is, and that removes a timestamp rather than adding one). A
 * train still moving through a long route therefore holds a tail whose newest timestamp is the
 * route's grant time, however far it has advanced: judged by that age it would be swept, and the
 * signals in front of it thrown to STOP, while it is making progress. The held-set-unchanged rule
 * below is the progress signal — it restarts on every block the train enters — and it also keeps
 * the Issue #1025 approach-lock postponement, where a booked tail block restarts the clock.
 *
 * ## The kernel now expires the un-travelled whole-route case too (Issue #1174)
 *
 * Since Issue #1174 `:core` releases a holding whose blocks are all RESERVED and un-entered once the
 * train's newest block registration is `DefaultPathReservationService.DEFAULT_RESERVATION_TTL_SIM_SECONDS`
 * (the same 60 simulated seconds as [DEFAULT_STALE_AFTER_SIM_SECONDS]) old, through the same
 * `releasePathDetailed` this sweeper reaches via [NetworkActuatorPort.releaseRouteDetailed]. Its age
 * judges only trains that occupy nothing, so the progress argument above does not apply to it. It
 * runs at the top of every `reservePath` and once per loop tick, before the control step that calls
 * [sweep], and its clock starts at the registration rather than at the first sweep that saw the
 * holding, so it fires no later than this sweeper would. [staleReleaseCount] therefore falls toward
 * zero in AI runs; phantom owners stay this sweeper's. A sweep that finds a holding the kernel has
 * half-released (approach lock deferral) releases the remainder through the same idempotent call, so
 * the two never conflict -- they only share the work.
 *
 * Since Issue #1220 the kernel also frees the RESERVED tail of a train that stands on part of its
 * route, once the train has made no physical progress for the same TTL: its stall clock restarts on
 * any change of the occupied blocks, the RESERVED blocks or the occupant's `distanceToSemaphore()`
 * reading (by more than 1 cm), so a train moving slowly inside one long block keeps its tail. Its
 * clock restarts on everything that restarts this sweeper's tail clock (a changed RESERVED tail) and
 * on more, so it never starts earlier: the kernel acts **no earlier** than this sweeper. It acts on
 * the same tick only when the train stood still, on the same blocks, from the moment its tail last
 * changed -- and then first, because its loop tick runs before the control step that calls [sweep].
 * A real train brakes to a stand after its last block entry, so its reading keeps changing after
 * this sweeper's clock has started, and with this sweeper wired the sweeper usually still reclaims a
 * stopped train's tail first; [partialReleaseCount] does not fall in general. Phase 2 is the
 * guarantee for the runs without this sweeper (`:fast-sim`, `multiTrainLoop`, the rule-based loops).
 * This sweeper alone also reclaims the tail of a train whose held set is unchanged but which is still
 * moving (it has no progress reading); the kernel does not. A tail whose PathInfo cannot be trimmed
 * after the occupied head (a switch right after it) is kept by both.
 *
 * `MultiTrainLoop` runs `BlockResourceRegistry.releaseFreeResources()` once per iteration as its
 * safety net. `ShuntingLoop` — the loop `shuntingLoopAI` runs — has none, and could not use that
 * one regardless: it holds no kDisco `Resource`s at all, and `BlockResourceRegistry` is `internal`
 * to `:core`. The reclaimable state lives one layer up.
 *
 * Two ways an unconsumable reservation arises, both observed in round-2 verification runs:
 *
 * - **Phantom owner.** `DefaultNetworkActuatorPort.requestRoute` validates endpoint names but
 *   checks the train name only for non-blankness, so an id the model invented reserves real blocks.
 *   No `Train` bears that name, so no tail ever clears it and `cancel_route` rejects the id
 *   precisely because no such train is active. Round 1's `"T1"` cascade was exactly this.
 * - **Stale route.** A route granted to a real train that it never travels, held un-travelled
 *   indefinitely while other trains conflict on those blocks.
 *
 * ## Policy
 *
 * A phantom owner is released on sight. A route held by a known train is released only when it is
 * **entirely un-travelled** — every block RESERVED, none OCCUPIED — and the set of blocks held has
 * not changed for [staleAfterSimSeconds] of simulated time. Any OCCUPIED block, or any change to
 * the held set, means the train is making progress and restarts the clock.
 *
 * ## The occupied-block rule is a safety constraint, not conservatism
 *
 * [NetworkActuatorPort.releaseRouteDetailed] goes through `RouteReleaser.releasePathDetailed`
 * (approach locking on), which itself keeps blocks the train occupies. The whole-route release
 * below is still reserved for a holding with no occupied block, so a train standing on a block is
 * never treated as an abandoned route: the registry must not call a block free while a train sits
 * on it, or the next `request_route` could route another train straight into it. The
 * occupied-block check must not be relaxed to catch more cases.
 *
 * ## A stopped train holding the next block reserved (closed)
 *
 * Measured live in round 3: a train stopped on a block it occupies while holding the next block
 * RESERVED and unoccupied ahead of it (run 1 ended with `Train #1` occupying `kB` and holding `kA`
 * reserved, and 301 sweeps reclaimed nothing). The [partialReleaser] (R4-3), when wired, drops only
 * the un-travelled tail and leaves the occupied block registered, driving the signals that governed
 * the released blocks to STOP; Issue #1220 adds the same tail expiry to the kernel. See
 * `evaluateOccupyingTrain`.
 *
 * Queued trains are swept on the same threshold as active ones. The system prompt tells the model a
 * queued train "stays parked, holding its reservation indefinitely, until you separately call
 * approve_train" — and that licence is exactly what makes a never-approved queued train a deadlock
 * source. Past the threshold the hold is dead weight blocking every other train, so it is cancelled
 * like any other stale route. This is the route-cancellation a real dispatcher performs.
 *
 * ## Why this lives outside `core/`
 *
 * Everything it needs is already public: [NetworkPerceptionPort.snapshot] reports each block's
 * state and owning train id, [DispatchLoopSensorPort.getQueuedTrains] the admission queue, and
 * [NetworkActuatorPort.releaseRoute] performs the same cancel-and-unregister that `cancel_route`
 * does. PR #891's zero-`core/`-changes property is preserved.
 *
 * ## Run-end accounting (Issue #1304)
 *
 * Every counted stale or partial release is also announced as a
 * [RunAccountingEvent.SweeperReleased], so the metrics service counts `staleReleaseCount` and
 * `partialReleaseCount` from events without reading this sweeper. The announcement is a no-op when
 * [sweep] runs outside a simulation (unit tests).
 *
 * ## Threading
 *
 * [sweep] must run on the kDisco simulation thread — it reads live simulation state and mutates
 * reservations. It is called from the `ControlStepListener` that `ShuntingLoop.iteration()` invokes
 * once per tick, alongside [DispatchDecisionApplier.onControlStep]. Not thread-safe, and does not
 * need to be.
 *
 * **Coverage:** wired into all four `wireDispatcherAgent` examples — `shuntingLoop` (console and
 * GUI) and `shuntingLoopAI` (console and GUI). Runs driven by `SynchronousDispatcherWiring`
 * (`:core`, used by `:fast-sim`, `shuntingLoopSync`, `multiTrainLoop`, and `threeTrainLoop`)
 * are unaffected — closing that would require a `core/` change.
 *
 * @property perceptionPort Live network state: block ownership, block state, and active trains.
 * @property dispatchLoopSensorPort Source of the admission queue.
 * @property actuatorPort Used to cancel a reclaimed route.
 * @property staleAfterSimSeconds Simulated seconds an entirely un-travelled route may be held
 *   unchanged before it is cancelled.
 *
 * @since Issue #847 (round 3)
 */
class OrphanReservationSweeper(
	private val perceptionPort: NetworkPerceptionPort,
	private val dispatchLoopSensorPort: DispatchLoopSensorPort,
	private val actuatorPort: NetworkActuatorPort,
	private val staleAfterSimSeconds: Double = DEFAULT_STALE_AFTER_SIM_SECONDS,
	/**
	 * Optional releaser for the un-travelled tail of a route whose train occupies the rest of it
	 * (Issue #847 round 4, R4-3). `null` restores round 3's behaviour exactly: a train holding any
	 * occupied block is skipped entirely.
	 */
	private val partialReleaser: PartialRouteReleaser? = null,
	/**
	 * The context's expiry clocks seam (Issue #1484, ruling C1): while a hold is live on a train its holding clock
	 * stands still (the holding is re-stamped at every sweep and never reclaimed), and after the hold the clock
	 * counts from the end of the hold at the earliest. [ExpiryClockReading.NONE] restores the behaviour before it.
	 */
	private val expiryClocks: ExpiryClockReading = ExpiryClockReading.NONE
) {
	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * Default staleness threshold, in simulated seconds.
		 *
		 * ## What the window actually is: 60 simulated seconds = 30 sweeps
		 *
		 * `ShuntingLoop`'s control step fires every **2.0** simulated seconds, not every 1.0:
		 * `LoopProcess.actions()` runs `iteration()` (which ends in `hold(1.0)`) and *then*
		 * `interLoopSleep()` (another `hold(1.0)`). [sweep] is called once per control step, so
		 * this threshold is a window of **30 sweeps**, not the 60 the earlier justification here
		 * implied. (The same holds for `MultiTrainLoop`, which is paced identically.)
		 *
		 * ## The value is deliberately unchanged
		 *
		 * This is a behavioural constant: raising or lowering it changes *when* reservations are
		 * reclaimed. Only the arithmetic in the old justification was wrong, not the threshold —
		 * 60 simulated seconds is still comfortably longer than a train takes to enter a route it
		 * actually intends to travel on `vyhybna.xml` (a train clears a block in well under a
		 * minute), so a merely slow train is not mistaken for one that has abandoned its route.
		 * Anyone revisiting it should decide in both units — sweeps *and* simulated seconds —
		 * rather than assuming they are the same number.
		 *
		 * @since Issue #847 (round 3); period corrected in Issue #834 (SP2c.11)
		 */
		const val DEFAULT_STALE_AFTER_SIM_SECONDS: Double = 60.0
	}

	/**
	 * One-line account of what this sweeper did, for the end-of-run summary.
	 *
	 * Reports the sweep count alongside the release counts on purpose: without it, "reclaimed
	 * nothing" and "never ran at all" read identically — and the second is exactly the failure that
	 * let round 1's unwired `ThrottlingSimulationController` survive a whole round of measurements
	 * before anyone noticed the runs were empty.
	 */
	fun summaryLine(): String =
		"OrphanReservationSweeper: $sweepCount sweeps, " +
			"${phantomReleaseCount + staleReleaseCount} route(s) reclaimed " +
			"($phantomReleaseCount phantom-owner, $staleReleaseCount stale), " +
			"$partialReleaseCount un-travelled tail(s) reclaimed"

	/** Emits [summaryLine] at INFO. Call once, after the run has ended. */
	fun logSummary() {
		logger.info { summaryLine() }
	}

	/** What a train held, and since when, the last time its holding changed. */
	private data class Holding(
		val blockIds: List<String>,
		val sinceSimTime: Double
	)

	private val holdings = mutableMapOf<String, Holding>()

	/**
	 * Per owner, the simulated second its C4 or C5 clock reaches [staleAfterSimSeconds], as the last [sweep] left the
	 * clocks (Issue #1249). Replaced whole at the end of each sweep, so a reader on another thread (the LLM cycle
	 * message) sees one sweep's values.
	 */
	@Volatile
	private var deadlines: Map<String, Double> = emptyMap()

	/**
	 * The simulated second at which this sweeper acts on [owner]'s holding (C4 for an un-travelled route, C5 for the
	 * tail ahead of a standing train) when nothing else happens, as the last [sweep] left its clock (Issue #1249,
	 * agent-architect ruling D3). `null` when the sweeper tracks no holding of [owner]: a frozen owner (a live hold),
	 * a standing train with no [partialReleaser], or an owner that holds nothing. A pure read; the value lags the
	 * clocks by at most one sweep.
	 */
	fun deadlineOf(owner: String): Double? = deadlines[owner]

	/**
	 * A refused release of one owner (Issue #1258): its held set (block id and state) and the simulated time of
	 * the refusal.
	 */
	private data class Refusal(
		val heldSignature: List<Pair<String, TrackFacility.State>>,
		val sinceSimTime: Double
	)

	/**
	 * The last refused release of each owner (Issue #1258, `RouteRelease.refused`). A refused release changed
	 * nothing and a repeat changes nothing until the train moves, so the sweeper does not call again while the
	 * owner's held set is the same -- for at most [staleAfterSimSeconds] after the refusal: the kernel's refusal
	 * also depends on what the snapshot does not show (an occupant on a block not yet OCCUPIED, signal aspects,
	 * closing booking windows), so the skip is bounded in time. Any change of the held set allows the next call
	 * at once. Forgotten when a release is not refused or the owner holds nothing any more.
	 */
	private val refusals = mutableMapOf<String, Refusal>()

	/**
	 * Owners whose refusal was already logged at INFO (Issue #1258): later refusals of the same owner log at
	 * DEBUG, like `RouteReleaser.logOncePerTrain`. Cleared with [refusals]' owner.
	 */
	private val refusalLogged = mutableSetOf<String>()

	/**
	 * `true` when [owner]'s last release was refused, its held set [blocks] has not changed since, and the
	 * refusal is younger than [staleAfterSimSeconds] at [simTime].
	 */
	private fun isUselessRepeat(
		owner: String,
		blocks: List<BlockOccupancyReading>,
		simTime: Double
	): Boolean {
		val refusal = refusals[owner] ?: return false
		return refusal.heldSignature == heldSignature(blocks) && simTime - refusal.sinceSimTime < staleAfterSimSeconds
	}

	/**
	 * Records the refusal of [release] for [owner] holding [blocks] at [simTime], or forgets an earlier one when
	 * [release] was not refused (Issue #1258). Logs a refusal at INFO once per owner, then at DEBUG.
	 */
	private fun noteRefusal(
		owner: String,
		blocks: List<BlockOccupancyReading>,
		simTime: Double,
		release: RouteRelease
	) {
		val denial = release.refused
		if (denial == null) {
			refusals.remove(owner)
			refusalLogged.remove(owner)
			return
		}
		refusals[owner] = Refusal(heldSignature(blocks), simTime)
		val message = {
			"OrphanReservationSweeper: release of '$owner' refused (${denial.code}): ${denial.detail}; " +
				"not retried until its held blocks change or ${staleAfterSimSeconds}s have passed"
		}
		if (refusalLogged.add(owner)) logger.info(message) else logger.debug(message)
	}

	/**
	 * R38 (Issue #1584): a release counts in [phantomReleaseCount] or [staleReleaseCount] only when it released
	 * something and was not refused; a typed refusal (`RELEASE_REFUSED`) reports its kept route as deferred, which
	 * alone would read as released.
	 */
	private fun RouteRelease.countsAsRelease(): Boolean = anyReleased && refused == null

	private fun heldSignature(blocks: List<BlockOccupancyReading>) =
		blocks
			.map {
				it.blockId to it.state
			}.sortedBy { it.first }

	/**
	 * Routes cancelled because their owner matched no known train.
	 *
	 * R38 (ruling of the traffic-simulation-expert, 2026-12-12, Issue #1584): counts released routes only, a release
	 * with `RouteRelease.anyReleased` and no `RouteRelease.refused` denial. A refused release changes no state, so it
	 * counts in neither release counter nor in any act counter.
	 */
	var phantomReleaseCount: Int = 0
		private set

	/**
	 * Routes cancelled because they were held un-travelled past [staleAfterSimSeconds]. Counted like
	 * [phantomReleaseCount] (R38): a refused release is not counted and emits no STALE
	 * [RunAccountingEvent.SweeperReleased].
	 */
	var staleReleaseCount: Int = 0
		private set

	/**
	 * Un-travelled tails reclaimed from trains that occupy the rest of their route
	 * (Issue #847 round 4, R4-3) — the case round 3 measured most often and could reclaim never.
	 *
	 * Counts tails actually released, not tails offered: [PartialRouteReleaser] may refuse a block
	 * whose interlocking state it cannot make safe, and a summary that counted attempts would
	 * overstate what the sweeper achieved.
	 */
	var partialReleaseCount: Int = 0
		private set

	/**
	 * Acts of the phantom branch (row C6 of the #1475 counted automatics, author `ORPHAN_SWEEP`, Issue
	 * #1476): counted once per episode, on its first release call that changed railway state (a freed
	 * block or a signal set to STOP, `RouteRelease.changedState`; a refused release changes
	 * nothing, so under R38 it is no act either). Unlike [phantomReleaseCount], a
	 * deferred release retried on the next sweep is not counted again. An episode ends when its release
	 * completes or its owner holds nothing any more.
	 */
	var phantomActCount: Int = 0
		private set

	/** Acts of the stale branch (row C4), counted like [phantomActCount]; see [staleReleaseCount]. */
	var staleActCount: Int = 0
		private set

	/** Acts of the partial branch (row C5), counted like [phantomActCount]; see [partialReleaseCount]. */
	var partialActCount: Int = 0
		private set

	/**
	 * Owners whose current episode was already counted as an act, per branch (Issue #1476). An episode
	 * ends where its branch completes the release, restarts or forgets the holding, or hands the owner
	 * to another branch, and when the owner holds nothing any more ([endEpisode]).
	 */
	private val countedEpisodes = mutableMapOf<SweepBranch, MutableSet<String>>()

	/** The three branches that release, one act counter each, with their counted-automatic row. */
	private enum class SweepBranch(
		val row: CountedAutomatic
	) {
		PHANTOM(CountedAutomatic.SWEEP_PHANTOM),
		STALE(CountedAutomatic.SWEEP_STALE),
		PARTIAL(CountedAutomatic.SWEEP_PARTIAL)
	}

	/**
	 * The act observer slot of this sweeper (Issue #1622): its observer, when the GUI installed one before the run,
	 * sees each counted act right after its counter.
	 */
	val actObservers = SweepActObservers()

	/** End the current [branch] episode of [owner]: its next state-changing call is a new act. */
	private fun endEpisode(
		branch: SweepBranch,
		owner: String
	) {
		countedEpisodes[branch]?.remove(owner)
	}

	/**
	 * Count one act of [branch] for [owner] if [changedState] and the episode is not yet counted; end the
	 * episode when [completed]. A counted act goes to the [actObservers] observer with [simTime] (Issue #1622).
	 */
	private fun countAct(
		branch: SweepBranch,
		owner: String,
		changedState: Boolean,
		completed: Boolean,
		simTime: Double
	) {
		val counted = countedEpisodes.getOrPut(branch) { mutableSetOf() }
		if (changedState && counted.add(owner)) {
			when (branch) {
				SweepBranch.PHANTOM -> phantomActCount++
				SweepBranch.STALE -> staleActCount++
				SweepBranch.PARTIAL -> partialActCount++
			}
			// Issue #1622: the observer after the counter; with none installed nothing is evaluated.
			actObservers.observerForRun()?.let { actObservers.notify(it, owner, branch.row, simTime) }
		}
		if (completed) counted.remove(owner)
	}

	/**
	 * Times [sweep] has run. Gives the release counts their denominator in the end-of-run summary,
	 * and distinguishes "swept every tick and found nothing" from "never ran at all" — the latter
	 * being the failure mode that made round 1's controller fix necessary in the first place.
	 */
	var sweepCount: Long = 0
		private set

	init {
		require(staleAfterSimSeconds > 0.0) {
			"staleAfterSimSeconds must be positive, was $staleAfterSimSeconds"
		}
	}

	/**
	 * Examines every held reservation once and cancels those that qualify. Call once per
	 * simulation tick, on the simulation thread.
	 */
	fun sweep() {
		sweepCount++
		val snapshot = perceptionPort.snapshot()
		val knownTrainIds =
			snapshot.trainPositions.map { it.trainId }.toSet() +
				dispatchLoopSensorPort.getQueuedTrains().map { it.trainId }.toSet()

		val heldByTrain: Map<String, List<BlockOccupancyReading>> =
			snapshot.blocks
				.mapNotNull { block -> block.trainId?.let { it to block } }
				.groupBy({ it.first }, { it.second })

		for ((owner, blocks) in heldByTrain) {
			if (owner !in knownTrainIds) {
				releasePhantom(owner, blocks, snapshot.simTime)
			} else {
				endEpisode(SweepBranch.PHANTOM, owner)
				evaluateKnownTrain(owner, blocks, snapshot.simTime)
			}
		}

		// Forget trains that no longer hold anything, so a later route of theirs starts a fresh
		// clock rather than inheriting a stale one.
		holdings.keys.retainAll(heldByTrain.keys)
		refusals.keys.retainAll(heldByTrain.keys)
		refusalLogged.retainAll(heldByTrain.keys)
		// An owner that holds nothing any more ended its episode, however it ended (Issue #1476).
		countedEpisodes.values.forEach { it.retainAll(heldByTrain.keys) }
		deadlines =
			holdings
				.filterKeys { !expiryClocks.isFrozen(it) }
				.mapValues { (owner, holding) -> clockStart(owner, holding) + staleAfterSimSeconds }
	}

	private fun releasePhantom(
		owner: String,
		blocks: List<BlockOccupancyReading>,
		simTime: Double
	) {
		if (isUselessRepeat(owner, blocks, simTime)) return
		logger.warn {
			"OrphanReservationSweeper: releasing route of unknown train '$owner' — no such train is " +
				"active or queued, so nothing can ever consume or cancel it. " +
				"Blocks: ${blocks.joinToString(", ") { it.blockId }}"
		}
		val release = actuatorPort.releaseRouteDetailed(owner)
		noteRefusal(owner, blocks, simTime, release)
		if (release.countsAsRelease()) {
			phantomReleaseCount++
		}
		countAct(SweepBranch.PHANTOM, owner, release.changedState, completed = !release.deferred, simTime)
		// Issue #1050: a deferred release kept blocks reserved; the phantom is offered again next
		// sweep like any unknown owner, so there is no clock to keep -- until a refusal defers
		// the next offer by staleAfterSimSeconds (Issue #1258).
		holdings.remove(owner)
	}

	/** When [owner]'s holding clock started: its [previous] holding's time, or its clock floor if later (#1484). */
	private fun clockStart(
		owner: String,
		previous: Holding
	): Double = expiryClocks.floor(owner)?.let { maxOf(it, previous.sinceSimTime) } ?: previous.sinceSimTime

	private fun evaluateKnownTrain(
		owner: String,
		blocks: List<BlockOccupancyReading>,
		simTime: Double
	) {
		// A train standing on part of its route may still be stranded, holding the rest un-travelled
		// ahead of it. That case has its own path (Issue #847 round 4, R4-3) — it must never reach
		// the whole-route release below, which would drop the occupied block too.
		if (blocks.any { it.state == TrackFacility.State.OCCUPIED }) {
			endEpisode(SweepBranch.STALE, owner)
			evaluateOccupyingTrain(owner, blocks, simTime)
			return
		}
		endEpisode(SweepBranch.PARTIAL, owner)

		val blockIds = blocks.map { it.blockId }.sorted()
		val previous = holdings[owner]
		if (previous == null || previous.blockIds != blockIds || expiryClocks.isFrozen(owner)) {
			// A new holding, or a changed one: a new clock and a new episode (Issue #1476 review).
			endEpisode(SweepBranch.STALE, owner)
			holdings[owner] = Holding(blockIds, simTime)
			return
		}

		if (simTime - clockStart(owner, previous) < staleAfterSimSeconds || isUselessRepeat(owner, blocks, simTime)) return

		logger.warn {
			"OrphanReservationSweeper: cancelling stale route of '$owner' — held un-travelled for " +
				"${simTime - clockStart(owner, previous)}s of simulated time (threshold " +
				"${staleAfterSimSeconds}s). Blocks: ${blockIds.joinToString(", ")}"
		}
		val release = actuatorPort.releaseRouteDetailed(owner)
		noteRefusal(owner, blocks, simTime, release)
		countAct(SweepBranch.STALE, owner, release.changedState, completed = !release.deferred, simTime)
		if (release.countsAsRelease()) {
			staleReleaseCount++
			// Issue #1304: the same release for the metrics' run-end accounting; record only.
			emitRunAccountingEvent(RunAccountingEvent.SweeperReleased(owner, SweeperReleaseKind.STALE, simTime))
		}
		if (release.deferred) {
			// Issue #1050: approach locking kept part of the route reserved (a proceed aspect stood at
			// it, so a train may be committed). The signals are STOP now: keep the staleness clock on
			// what remains, so the next sweep retries at once instead of waiting a full threshold again.
			logger.info {
				"OrphanReservationSweeper: release of '$owner' deferred by approach locking; " +
					"retrying next sweep. Kept: ${release.deferredBlockIds.sorted().joinToString(", ")}"
			}
			holdings[owner] = Holding(release.deferredBlockIds.sorted(), previous.sinceSimTime)
		} else {
			holdings.remove(owner)
		}
	}

	/**
	 * Handles a train that occupies part of its route: releases the un-travelled remainder once it
	 * has stood unchanged past [staleAfterSimSeconds], and leaves the occupied part alone.
	 *
	 * With no [partialReleaser] wired this is exactly round 3's behaviour — forget the holding and
	 * do nothing — because the only alternative available then was a whole-route release that would
	 * have freed the block the train is standing on.
	 *
	 * An approach-lock deferral (Issue #1025) keeps the existing holding so an unchanged tail is
	 * retried on the next sweep. If the committed train books the first tail block before that retry,
	 * the changed tail restarts the clock and postpones reclaiming the remaining tail by a full
	 * [staleAfterSimSeconds] threshold. This prevents the freshly booked block from being re-offered.
	 */
	private fun evaluateOccupyingTrain(
		owner: String,
		blocks: List<BlockOccupancyReading>,
		simTime: Double
	) {
		val releaser = partialReleaser
		if (releaser == null) {
			holdings.remove(owner)
			endEpisode(SweepBranch.PARTIAL, owner)
			return
		}

		// The tail is everything the train holds but is not standing on. RESERVED specifically:
		// a block in any other state is not a reservation this sweeper may reclaim.
		val tailIds = blocks.filter { it.state == TrackFacility.State.RESERVED }.map { it.blockId }.sorted()
		if (tailIds.isEmpty()) {
			holdings.remove(owner)
			endEpisode(SweepBranch.PARTIAL, owner)
			return
		}

		val previous = holdings[owner]
		if (previous == null || previous.blockIds != tailIds || expiryClocks.isFrozen(owner)) {
			endEpisode(SweepBranch.PARTIAL, owner)
			// First sight, or the train advanced and now holds a different tail — restart the clock
			// so a merely slow train is never mistaken for a stalled one.
			holdings[owner] = Holding(tailIds, simTime)
			return
		}

		if (simTime - clockStart(owner, previous) < staleAfterSimSeconds) return

		logger.warn {
			"OrphanReservationSweeper: releasing un-travelled tail of '$owner' — held unchanged for " +
				"${simTime - clockStart(owner, previous)}s of simulated time (threshold " +
				"${staleAfterSimSeconds}s) while the train stands on the rest of its route. " +
				"Tail: ${tailIds.joinToString(", ")}"
		}
		val outcome = releaser.releaseUntravelledTail(owner, tailIds)
		countAct(
			SweepBranch.PARTIAL,
			owner,
			outcome.deferred || outcome.released.isNotEmpty(),
			completed = !outcome.deferred,
			simTime
		)
		if (outcome.deferred) {
			// Approach lock (Issue #1025): the signals are now at STOP but the tail is still held.
			// Keep the holding so the next sweep retries at once instead of waiting another
			// threshold; if the train was committed it will have booked the block by then and the
			// tail will have changed, which restarts the clock above.
			logger.info {
				"OrphanReservationSweeper: tail release of '$owner' deferred by approach locking; " +
					"retrying on the next sweep"
			}
			return
		}
		val released = outcome.released
		if (released.isNotEmpty()) {
			partialReleaseCount++
			emitRunAccountingEvent(RunAccountingEvent.SweeperReleased(owner, SweeperReleaseKind.PARTIAL, simTime))
			logger.warn {
				"OrphanReservationSweeper: reclaimed ${released.joinToString(", ")} from '$owner'"
			}
		}
		holdings.remove(owner)
	}
}
