/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.denial.Denial

/**
 * What [CommandTranslator.translate] made of one high-level batch (command-model ADR part 1 §2).
 *
 * @property batch the low-level commands of the routing batch, to post to the low-level queue in one call;
 *   its `snapshotTick` is N, the tick of the snapshot the translation read
 * @property refusals the commands the translator refused against snapshot N, in command order. Each is a
 *   pre-check (`DenialStage.PRE_CHECK`) recorded with `tick` = N (ADR part 1 §1, "How requirement 2 is
 *   read"); the rest of the batch is still translated.
 * @property emergency the restricting commands of the batch (`cancel_route` with `emergency`). They are
 *   not part of the routing batch (ADR part 2 §2.6); they go to the emergency queue of #1484, and until
 *   that channel exists the translation refuses a produced emergency command instead, so no arm holds one.
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class Translation(
	val batch: LowLevelBatch,
	val refusals: List<TranslationRefusal>,
	val emergency: List<LowLevelCommand.Restricting>
)

/**
 * One high-level command the translator refused.
 *
 * @property parentSeq the command's 0-based position in its cycle's high-level batch
 * @property command the refused command
 * @property tick the tick of the snapshot the refusal was decided on: O for a tool's pre-check, N for
 *   the translation
 * @property denial the typed refusal (#1463)
 * @since Issue #1480 (Goal 9B SP5.7)
 */
data class TranslationRefusal(
	val parentSeq: Long,
	val command: HighLevelCommand,
	val tick: Long,
	val denial: Denial
)
