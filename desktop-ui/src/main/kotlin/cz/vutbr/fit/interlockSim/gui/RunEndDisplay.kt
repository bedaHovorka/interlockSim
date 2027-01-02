/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.SemiAutoRowView
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActObserver
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActObservers
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActRow
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.SweepActObserver
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import io.github.oshai.kotlinlogging.KotlinLogging
import javax.swing.SwingUtilities

/**
 * The operator display of a run's counted acts and its end (Issue #1622, Goal 9B SP10.7): the dashboard's
 * run-health lines ([MetricsDashboardPanel.showRunEnd]) and the run notices of the Warnings tab ([RunNoticeLog]).
 *
 * ## Threading
 *
 * [expiryObserver] and [sweepObserver] run on the simulation thread: each only hands an immutable act to the EDT
 * ([toEdt], `SwingUtilities.invokeLater` in production) and reads nothing else, so no new code reads live `Train`
 * state, or any simulation object, on the EDT. Everything else here is **EDT-only**. The two observers are the same
 * instances for every run, so a context started again installs them again without a refusal.
 *
 * ## Generations
 *
 * A manual stop's handed-off run end delivers its snapshot up to a second later, when the next run may already have
 * started or the context been replaced. Each run and each replaced context opens a new [generation]; a run end
 * delivered for an older one is dropped, so it never shows its lines, its notices or its summaries (built against the
 * next run's counts) on the next run's display. Only the display drops it: the run JSON is written all the same.
 *
 * No entry and no line opens a dialog: every notice is [CollisionWarning.Severity.WARNING], which the presenter only
 * lists.
 *
 * @param showNotice lists one notice in the Warnings tab (the presenter's `show`, with no pause and no sound)
 * @param toEdt hands a task from the simulation thread to the EDT
 * @since Issue #1622 (Goal 9B SP10.7)
 */
internal class RunEndDisplay(
	private val dashboard: MetricsDashboardPanel,
	private val showNotice: (CollisionWarning.RunNotice) -> Unit,
	private val toEdt: (() -> Unit) -> Unit = { SwingUtilities.invokeLater(it) }
) {
	private val logger = KotlinLogging.logger {}
	private val log = RunNoticeLog()

	/** The display generation (EDT-only): opened anew by [runStarting] and [contextReplaced]. */
	var generation: Long = 0L
		private set

	/** Sees the reservation expiry's counted acts (rows C1-C3), on the simulation thread. */
	val expiryObserver: ExpiryActObserver =
		ExpiryActObserver { trainId, row, simTime -> toEdt { listAct(rowOf(row), trainId, simTime) } }

	/** Sees the orphan sweeper's counted acts (rows C4-C6), on the simulation thread. */
	val sweepObserver: SweepActObserver =
		SweepActObserver { owner, row, simTime -> toEdt { listAct(row, owner, simTime) } }

	/**
	 * Before [context] runs: forget the previous run's acts, clear the run-health lines and install the observers on
	 * the context's expiry slot and on its published sweeper, when it has them.
	 */
	fun runStarting(context: SimulationContext) {
		generation++
		log.reset()
		dashboard.clearRunEnd()
		context.scope.getOrNull<ExpiryActObservers>()?.install(expiryObserver)
		context.scope
			.publishedOrNull<OrphanReservationSweeper>()
			?.actObservers
			?.install(sweepObserver)
	}

	/** The shown context was replaced: a run end still handed off for the old one no longer reaches the display. */
	fun contextReplaced() {
		generation++
	}

	/**
	 * The run ended with [cause]: the dashboard shows the run-health lines of [snapshot]. Once the snapshot is
	 * [final] (a manual stop's deferred write delivers it a second time, later), the R9 entries and the summaries of
	 * the kinds past their bound are listed, stamped [runEndTime]. A run end of a [forGeneration] older than the
	 * current [generation] is dropped. [breaches] are the R9 entries ([RunNoticeLog.breachNotices]); a caller off the
	 * EDT builds them before the hand-off, so the EDT only lists them.
	 *
	 * @param failure The wrapped error that ended a failed run; it becomes the one sentence of the failure row
	 *   ([RunFailureSentence], Issue #1957); `null` when no error ended the run.
	 */
	fun runEnded(
		cause: RunEndCause?,
		snapshot: DispatcherRunSnapshot?,
		runEndTime: Double,
		final: Boolean,
		forGeneration: Long = generation,
		breaches: List<CollisionWarning.RunNotice> =
			if (final) RunNoticeLog.breachNotices(snapshot, runEndTime) else emptyList(),
		failure: SimulationException? = null
	) {
		if (forGeneration != generation) {
			logger.debug { "A run end of display generation $forGeneration arrived in generation $generation; dropped" }
			return
		}
		dashboard.showRunEnd(cause, snapshot, log.observed, failure, runEndTime)
		if (final) log.runEnd(snapshot, runEndTime, breaches).forEach(showNotice)
	}

	/**
	 * The LLM run lost Ollama at [since] (Issue #1626): one WARNING entry, "LLM unreachable since T", per outage. It
	 * opens no dialog. EDT only.
	 */
	fun llmUnreachable(since: Double) {
		showNotice(
			CollisionWarning.RunNotice(
				trainId = null,
				author = ActionAuthor.LLM.name,
				kind = LLM_UNREACHABLE_KIND,
				text = "${DispatcherDockLines.LLM_UNREACHABLE} since ${DispatcherDockLines.simClock(since)}",
				time = since
			)
		)
	}

	/**
	 * A SEMI_AUTO row went stale at [time], approved or not (Issue #1619; ADR part 1 §4): one WARNING entry, so a stale
	 * approved row is visible to the operator. It opens no dialog. EDT only.
	 */
	fun staleRow(
		view: SemiAutoRowView,
		time: Double
	) {
		showNotice(
			CollisionWarning.RunNotice(
				trainId = null,
				author = ActionAuthor.OPERATOR.name,
				kind = STALE_ROW_KIND,
				text = "SEMI_AUTO row stale, replanned: ${view.summary} (planned at tick ${view.snapshotTick})",
				time = time
			)
		)
	}

	private fun listAct(
		row: CountedAutomatic,
		trainId: String,
		simTime: Double
	) {
		log.act(row, trainId, simTime)?.let(showNotice)
	}

	companion object {
		/** The kind of the Warnings entry of an LLM outage (Issue #1626). */
		const val LLM_UNREACHABLE_KIND: String = "LLM_UNREACHABLE"

		/** The kind of the Warnings entry of a stale SEMI_AUTO row (Issue #1619). */
		const val STALE_ROW_KIND: String = "SEMI_AUTO_ROW_STALE"
	}

	private fun rowOf(row: ExpiryActRow): CountedAutomatic =
		when (row) {
			ExpiryActRow.WHOLE_HOLDING -> CountedAutomatic.EXPIRY_WHOLE_HOLDING
			ExpiryActRow.OCCUPYING_TAIL -> CountedAutomatic.EXPIRY_OCCUPYING_TAIL
			ExpiryActRow.ON_REQUEST -> CountedAutomatic.EXPIRY_ON_REQUEST
		}
}
