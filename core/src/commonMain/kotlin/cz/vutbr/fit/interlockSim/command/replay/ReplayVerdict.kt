/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

/**
 * What a replay of a recorded command stream came to (Issue #1482).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
sealed interface ReplayVerdict {
	/** The English one-line summary. */
	val message: String

	/** The header did not match the running build: nothing was replayed or compared. */
	data class Refused(
		val mismatch: HeaderMismatch
	) : ReplayVerdict {
		override val message: String get() = mismatch.message
	}

	/** The replay could not go on ([ReplayFailure]); nothing was compared. */
	data class Failed(
		val failure: ReplayFailure
	) : ReplayVerdict {
		override val message: String get() = failure.message
	}

	/** The replay gave the recorded railway outcome, byte for byte. */
	data class Equal(
		val outcome: ReplayOutcome
	) : ReplayVerdict {
		override val message: String
			get() = "Replay byte-equal: ${outcome.events.size} railway events, ${outcome.exits.size} exits"
	}

	/** The replay gave another railway outcome; [difference] is the first place it differs. */
	data class Different(
		val difference: ReplayDifference,
		val outcome: ReplayOutcome
	) : ReplayVerdict {
		override val message: String get() = "Replay differs: ${difference.describe()}"
	}

	companion object {
		/**
		 * The verdict of a finished replay: [Failed] when [failure] stopped it, else [Equal] or [Different] by
		 * comparing [recorded] with [replayed].
		 */
		fun of(
			recorded: ReplayOutcome,
			replayed: ReplayOutcome,
			failure: ReplayFailure?
		): ReplayVerdict {
			if (failure != null) return Failed(failure)
			val difference = ReplayComparator.firstDifference(recorded, replayed)
			return if (difference == null) Equal(replayed) else Different(difference, replayed)
		}
	}
}
