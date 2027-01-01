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

import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.gui.animation.clockText
import cz.vutbr.fit.interlockSim.sim.StandstillDetails

/**
 * The one sentence that says why a run failed (Issue #1957), pure formatting. A watchdog stop has no sentence: its
 * fixed failure line already names the cause.
 */
internal object RunFailureSentence {
	private val ISSUE_REFERENCE = Regex("""\s*\(Issue #\d+\)""")

	/** The name a loaded layout gives an unnamed signal, which holds its position. */
	private val GENERATED_SIGNAL = Regex("""S_(\d+)_(\d+)""")
	private val GENERATED_SIGNAL_IN_TEXT = Regex("""'?\bS_(\d+)_(\d+)\b'?""")

	/** The object text of a layout element, `Dynamic[S1, signal=STOP]`; the groups are its name and first field. */
	private val OBJECT_TEXT = Regex("""Dynamic\[([^,=\[\]]*)(?:, (signal|conf)=[^\]]*)?]""")

	/** The object text of a static node, `RailSemaphore:S1`. */
	private val NODE_PREFIX = Regex("""\b(?:RailSemaphore|RailSwitch|InOut):""")

	/** A retry-cap message starts with "Train " and the train's name, which starts with "Train " itself. */
	private val DOUBLED_TRAIN = Regex("""\bTrain (?=Train #)""")

	/** The sentence for [failure]; [fallbackTime] stands for a failure that carries no simulated time. */
	fun of(
		failure: SimulationException,
		fallbackTime: Double?
	): String? {
		if (failure is WatchdogStopException) return null
		// errorStop wraps the error that stopped the run; a watchdog stop nested in it keeps its own fixed line.
		val error = if (failure is ProcessFailedException) failure else failure.cause as? SimulationException ?: failure
		if (error is WatchdogStopException || error.cause is WatchdogStopException) return null
		val time = error.time.takeUnless { it.isNaN() } ?: fallbackTime
		val start = if (time == null) "Run failed" else "Run failed at ${clockText(time)}"
		val details = error.getObject() as? StandstillDetails
		return "$start: " + (details?.let(::standstill) ?: ownCause(error))
	}

	private fun standstill(details: StandstillDetails): String {
		val place = place(details.place, details.atEntry)
		val waited = "${details.train} waited ${details.waitedSeconds} s at $place"
		val cycle = details.cycle.orEmpty()
		val others = "${cycle.dropLast(1).joinToString(", ")} and ${cycle.lastOrNull()} wait for each other"
		val main =
			when {
				cycle.size < 2 -> {
					"$waited and no route was set"
				}

				details.train in cycle -> {
					"$others, and $waited where no route was set"
				}

				// The stopped train is no part of the cycle; it only waits for one of its trains.
				else -> {
					"$others; ${details.train} waited behind them ${details.waitedSeconds} s at $place " +
						"and no route was set"
				}
			}
		val clause =
			when {
				details.routeFree -> ", although a route was free"
				details.freeRouteTrain != null -> ", and a route was free for ${details.freeRouteTrain} ahead"
				details.signalTrain != null -> ", and ${details.signalTrain} ahead stood at a signal at STOP with its route set"
				else -> ""
			}
		return "$main$clause."
	}

	/** [place] by its layout name; an unnamed signal by the position its generated name holds. */
	private fun place(
		place: String,
		atEntry: Boolean
	): String {
		val kind = if (atEntry) "entry" else "signal"
		val name = place.replace(OBJECT_TEXT) { it.groupValues[1] }.replace(NODE_PREFIX, "")
		GENERATED_SIGNAL.matchEntire(name)?.let { return unnamedSignal(it, kind) }
		return if (name.isBlank()) "an unnamed $kind" else "$kind $name"
	}

	private fun unnamedSignal(
		generated: MatchResult,
		kind: String = "signal"
	): String {
		val (column, row) = generated.destructured
		return "the unnamed $kind at column $column, row $row"
	}

	private fun ownCause(error: SimulationException): String {
		val text =
			if (error is ProcessFailedException) {
				val process = error.processFailure
				"the process ${process.processName} failed: ${process.message ?: process.exceptionType}"
			} else {
				error.message?.takeIf { it.isNotBlank() }
					?: error.cause?.message
					?: "the simulation reported an error with no description"
			}
		return layoutNames(text).trimEnd().removeSuffix(".") + "."
	}

	/** [text] of an error with layout names, or positions, in place of object texts and generated names. */
	private fun layoutNames(text: String): String =
		text
			.replace(ISSUE_REFERENCE, "")
			.replace(DOUBLED_TRAIN, "")
			.replace(OBJECT_TEXT) { match ->
				val (name, field) = match.destructured
				name.ifBlank {
					when (field) {
						"signal" -> "an unnamed signal"
						"conf" -> "an unnamed switch"
						else -> "an unnamed element"
					}
				}
			}.replace("InOut ''", "an unnamed entry")
			.replace(NODE_PREFIX, "")
			.replace(GENERATED_SIGNAL_IN_TEXT) { unnamedSignal(it) }
}
