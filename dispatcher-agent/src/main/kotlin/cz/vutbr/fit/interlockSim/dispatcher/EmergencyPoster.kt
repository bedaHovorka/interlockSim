/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The MANUAL author table of the dispatcher (owner ruling R36; traffic-simulation-expert rulings M1 and M2 on #1484),
 * one table for every gate: the applier's decisions and commands and a post to the emergency channel.
 *
 * | Author | Passes under MANUAL |
 * |---|---|
 * | `OPERATOR` | every action: the operator (*výpravčí*) may end any hold, whoever set it |
 * | `EMERGENCY_SYSTEM` | a restricting action only (the emergency channel), never mode-gated |
 * | `LLM` and every other author | none (a `no_op` is let through by its caller); an LLM emergency post is dropped |
 *
 * Outside MANUAL nothing is dropped here.
 *
 * @since Issue #1484 (Goal 9B SP5.11)
 */
internal object ManualModeAuthority {
	/** Whether [mode] drops an action of [author]; [restricting] when it travels on the emergency channel. */
	fun drops(
		mode: DispatcherMode?,
		author: ActionAuthor?,
		restricting: Boolean
	): Boolean =
		mode == DispatcherMode.MANUAL &&
			author != ActionAuthor.OPERATOR &&
			!(author == ActionAuthor.EMERGENCY_SYSTEM && restricting)
}

/**
 * The dispatcher's way onto the emergency channel (Issue #1484; command-model ADR part 2 §2.6): a restricting command
 * is posted to the arm's [queue] as soon as its tool runs, outside the routing batch, unless the MANUAL author table
 * ([ManualModeAuthority]) drops it; a dropped post is logged and never reaches the queue, so it is not counted as the
 * cycle's act (the `TIMEOUT_WITH_EMERGENCY` ruling, pin 9). No V1 tool posts yet; the `emergency` argument of
 * `cancel_route` is SP11's (R34).
 *
 * Any thread.
 *
 * @param queue the arm's emergency queue (`ArmCommandExecution.emergencyQueue`)
 * @param modeState the dispatcher mode; `null`: AUTO
 * @since Issue #1484 (Goal 9B SP5.11)
 */
class EmergencyPoster(
	private val queue: EmergencyCommandQueue,
	private val modeState: DispatcherModeState? = null
) {
	/** Posts [command] of [cycle]; `true` when the queue accepted it, `false` when the mode gate dropped it. */
	fun post(
		command: LowLevelCommand.Restricting,
		cycle: EmergencyCycle? = null
	): Boolean {
		if (ManualModeAuthority.drops(modeState?.getEffectiveMode(), command.author, restricting = true)) {
			logger.info { "Emergency post dropped under DispatcherMode.MANUAL: $command of ${command.author}" }
			return false
		}
		queue.post(command, cycle)
		return true
	}

	private companion object {
		val logger = KotlinLogging.logger {}
	}
}
