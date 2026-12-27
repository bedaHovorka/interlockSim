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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.SwitchSetting

/**
 * The run JSON form of the commands of a recorded command stream (Issue #1482): each command is a list of string
 * tokens, its kind first, so the `:core` writer and the JVM recorder spell it alike and the replay reads it back
 * into the same command. A `null` token is an absent optional field. [encode] and [decodeHighLevel] /
 * [decodeLowLevel] are inverse (`CommandCodecTest`).
 *
 * The author and the parent position of a low-level command are separate fields of the record, not tokens.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
object CommandCodec {
	/** The tokens of [command]. */
	fun encode(command: HighLevelCommand): List<String?> =
		when (command) {
			is HighLevelCommand.ApproveTrain -> {
				listOf("ApproveTrain", command.train)
			}

			is HighLevelCommand.SetRoute -> {
				listOf("SetRoute", command.train, command.target, command.via)
			}

			is HighLevelCommand.Reroute -> {
				listOf("Reroute", command.train, command.target, command.via)
			}

			is HighLevelCommand.CancelRoute -> {
				listOf("CancelRoute", command.routeId, command.emergency.toString())
			}

			is HighLevelCommand.RenewRoute -> {
				listOf("RenewRoute", command.routeId)
			}

			is HighLevelCommand.HoldTrain -> {
				listOf("HoldTrain", command.train, command.forTrain, command.clearOf)
			}

			is HighLevelCommand.ReleaseHold -> {
				listOf("ReleaseHold", command.train)
			}

			is HighLevelCommand.NoOp -> {
				listOf("NoOp", command.reason)
			}

			is HighLevelCommand.RequestRoute -> {
				listOf("RequestRoute", command.train, command.fromName, command.toName)
			}

			is HighLevelCommand.CancelTrainRoutes -> {
				listOf("CancelTrainRoutes", command.train)
			}

			is HighLevelCommand.ReservePath -> {
				listOf("ReservePath", command.train, command.fromSemaphoreName, command.toTargetName)
			}
		}

	/**
	 * The high-level command [tokens] spell; fails with an [IllegalArgumentException] on tokens no [encode] call
	 * writes: an unknown kind, too few tokens, a token left over, or a value that does not parse.
	 */
	fun decodeHighLevel(tokens: List<String?>): HighLevelCommand {
		val t = Tokens(tokens)
		return highLevelOf(t).also { t.end() }
	}

	private fun highLevelOf(t: Tokens): HighLevelCommand =
		when (val kind = t.text()) {
			"ApproveTrain" -> HighLevelCommand.ApproveTrain(t.text())
			"SetRoute" -> HighLevelCommand.SetRoute(t.text(), t.text(), t.optional())
			"Reroute" -> HighLevelCommand.Reroute(t.text(), t.text(), t.optional())
			"CancelRoute" -> HighLevelCommand.CancelRoute(t.text(), t.text().toBooleanStrict())
			"RenewRoute" -> HighLevelCommand.RenewRoute(t.text())
			"HoldTrain" -> HighLevelCommand.HoldTrain(t.text(), t.text(), t.text())
			"ReleaseHold" -> HighLevelCommand.ReleaseHold(t.text())
			"NoOp" -> HighLevelCommand.NoOp(t.optional())
			"RequestRoute" -> HighLevelCommand.RequestRoute(t.text(), t.text(), t.text())
			"CancelTrainRoutes" -> HighLevelCommand.CancelTrainRoutes(t.text())
			"ReservePath" -> HighLevelCommand.ReservePath(t.text(), t.text(), t.text())
			else -> throw IllegalArgumentException("Unknown high-level command kind '$kind'")
		}

	/** The tokens of [command], without its author and parent position. */
	fun encode(command: LowLevelCommand): List<String?> =
		when (command) {
			is LowLevelCommand.SetRoute -> {
				listOf(
					"SetRoute",
					command.train,
					command.fromName,
					command.toName,
					command.routeKey,
					command.countsBlockTransition.toString(),
					command.afterReleaseOf,
					command.afterSetRouteOf
				) + encode(command.precondition)
			}

			is LowLevelCommand.ReleaseRoute -> {
				listOf("ReleaseRoute", command.routeId)
			}

			is LowLevelCommand.ReleaseTrainRoutes -> {
				listOf("ReleaseTrainRoutes", command.train)
			}

			is LowLevelCommand.RequestTrainRoute -> {
				listOf("RequestTrainRoute", command.train, command.fromName, command.toName)
			}

			is LowLevelCommand.RenewRoute -> {
				listOf("RenewRoute", command.routeId)
			}

			is LowLevelCommand.AdmitTrain -> {
				listOf("AdmitTrain", command.train)
			}

			is LowLevelCommand.Hold -> {
				listOf("Hold", command.train) + encode(command.release)
			}

			is LowLevelCommand.ReleaseHold -> {
				listOf("ReleaseHold", command.train)
			}

			is LowLevelCommand.SetSwitch -> {
				listOf("SetSwitch", command.switchName, command.conf.name)
			}

			is LowLevelCommand.EmergencyCancel -> {
				listOf("EmergencyCancel", command.routeId)
			}

			is LowLevelCommand.EmergencyHold -> {
				listOf("EmergencyHold", command.train)
			}
		}

	/**
	 * The low-level command [tokens] spell, with [author] and [parentSeq]; fails with an [IllegalArgumentException]
	 * on tokens [encode] never writes: an unknown kind, too few tokens, a token left over, or a value that does not
	 * parse.
	 */
	fun decodeLowLevel(
		tokens: List<String?>,
		author: ActionAuthor?,
		parentSeq: Long
	): LowLevelCommand {
		val t = Tokens(tokens)
		return lowLevelOf(t, author, parentSeq).also { t.end() }
	}

	private fun lowLevelOf(
		t: Tokens,
		author: ActionAuthor?,
		parentSeq: Long
	): LowLevelCommand =
		when (val kind = t.text()) {
			"SetRoute" -> decodeSetRoute(t, author, parentSeq)
			"ReleaseRoute" -> LowLevelCommand.ReleaseRoute(t.text(), author, parentSeq)
			"ReleaseTrainRoutes" -> LowLevelCommand.ReleaseTrainRoutes(t.text(), author, parentSeq)
			"RequestTrainRoute" -> LowLevelCommand.RequestTrainRoute(t.text(), t.text(), t.text(), author, parentSeq)
			"RenewRoute" -> LowLevelCommand.RenewRoute(t.text(), author, parentSeq)
			"AdmitTrain" -> LowLevelCommand.AdmitTrain(t.text(), author, parentSeq)
			"Hold" -> LowLevelCommand.Hold(t.text(), decodeRelease(t), author, parentSeq)
			"ReleaseHold" -> LowLevelCommand.ReleaseHold(t.text(), author, parentSeq)
			"SetSwitch" -> LowLevelCommand.SetSwitch(t.text(), RailSwitch.Conf.valueOf(t.text()), author, parentSeq)
			"EmergencyCancel" -> LowLevelCommand.EmergencyCancel(t.text(), author, parentSeq)
			"EmergencyHold" -> LowLevelCommand.EmergencyHold(t.text(), author, parentSeq)
			else -> throw IllegalArgumentException("Unknown low-level command kind '$kind'")
		}

	/** The `SetRoute` after its kind token; every field by name, so a field added later cannot shift the others. */
	private fun decodeSetRoute(
		t: Tokens,
		author: ActionAuthor?,
		parentSeq: Long
	): LowLevelCommand.SetRoute {
		val train = t.text()
		val from = t.text()
		val to = t.text()
		val routeKey = t.optional()
		val counts = t.text().toBooleanStrict()
		val afterReleaseOf = t.optional()
		val afterSetRouteOf = t.optional()
		return LowLevelCommand.SetRoute(
			train = train,
			fromName = from,
			toName = to,
			routeKey = routeKey,
			precondition = decodePrecondition(t),
			countsBlockTransition = counts,
			afterReleaseOf = afterReleaseOf,
			author = author,
			parentSeq = parentSeq,
			afterSetRouteOf = afterSetRouteOf
		)
	}

	private fun encode(precondition: RoutePrecondition?): List<String?> =
		if (precondition == null) {
			listOf(null)
		} else {
			listOf(
				precondition.snapshotTick.toString(),
				precondition.routeKey,
				precondition.fromName,
				precondition.sectionIds.size.toString()
			) + precondition.sectionIds +
				precondition.switchSettings.size.toString() +
				precondition.switchSettings.flatMap { listOf(it.switchName, it.conf.name) }
		}

	private fun decodePrecondition(t: Tokens): RoutePrecondition? {
		val tick = t.optional() ?: return null
		val routeKey = t.optional()
		val from = t.text()
		val sections = List(t.text().toInt()) { t.text() }
		val switches = List(t.text().toInt()) { SwitchSetting(t.text(), RailSwitch.Conf.valueOf(t.text())) }
		return RoutePrecondition(tick.toLong(), routeKey, from, sections, switches)
	}

	private fun encode(release: HoldRelease): List<String?> =
		when (release) {
			is HoldRelease.AfterTrainClears -> listOf("AfterTrainClears", release.trainId, release.clearOfName)
			is HoldRelease.AtSimTime -> listOf("AtSimTime", release.simTime.toString())
			HoldRelease.OnRelease -> listOf("OnRelease")
		}

	private fun decodeRelease(t: Tokens): HoldRelease =
		when (val kind = t.text()) {
			"AfterTrainClears" -> HoldRelease.AfterTrainClears(t.text(), t.text())
			"AtSimTime" -> HoldRelease.AtSimTime(t.text().toDouble())
			"OnRelease" -> HoldRelease.OnRelease
			else -> throw IllegalArgumentException("Unknown hold release kind '$kind'")
		}

	/** A reader over the tokens of one command. */
	private class Tokens(
		private val tokens: List<String?>
	) {
		private var next = 0

		fun optional(): String? {
			require(next < tokens.size) { "The command tokens $tokens end too early" }
			return tokens[next++]
		}

		fun text(): String = requireNotNull(optional()) { "Token ${next - 1} of $tokens must not be null" }

		/** Fails when a token is left over: [encode] writes none. */
		fun end() = require(next == tokens.size) { "The command tokens $tokens have ${tokens.size - next} left over" }
	}
}
