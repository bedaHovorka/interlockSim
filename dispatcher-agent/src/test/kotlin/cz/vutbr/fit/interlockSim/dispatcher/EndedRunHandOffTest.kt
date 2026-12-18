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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.single
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandEmission
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * Run identity by context (Issue #1585 PR 2, closing #1571, path 3): a hand-off belongs to one context, and one
 * context runs once (owner ruling R43). Once its run has ended, a hand-off refuses every post, counts it and logs
 * it, so an entry offered after the end (the race of the simulation thread reading a run just before it closes,
 * or a late cycle of a driver that outlived its simulation) is dropped, never carried into anything.
 */
class EndedRunHandOffTest {
	private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private val appender = ListAppender<ILoggingEvent>()

	@BeforeEach
	fun attach() {
		appender.start()
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detach() {
		rootLogger.detachAppender(appender)
	}

	private fun refusalWarnings(): List<String> =
		appender.list
			.filter { it.level == Level.WARN && it.formattedMessage.startsWith(EndedRunRefusals.LOG_PREFIX) }
			.map { it.formattedMessage }

	@Test
	fun `the routing hand-off of an ended run refuses a post, counts it and logs it`() {
		val handOff = RoutingHandOff()
		val inbox = handOff.openRun()
		handOff.endRun()

		val accepted = handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.LLM, "late")

		assertThat(accepted, name = "post accepted").isFalse()
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(1L)
		assertThat(refusalWarnings()).single().contains("1 decision(s) by LLM")
		assertThat(handOff.pendingBatches(), name = "batches handed over").isEqualTo(0)
		assertThat(inbox.isEmpty(), name = "inbox of the ended run").isTrue()
	}

	@Test
	fun `a cycle handed over after the end of its run is dropped, counted and logged`() {
		val handOff = RoutingHandOff()
		handOff.openRun()
		handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.LLM, "collected before the end")
		handOff.endRun()

		val batch = handOff.handOverCycle(7L, listOf(DispatchDecision.ApproveTrain("T2")), ActionAuthor.LLM, "")

		assertThat(batch, name = "batch handed over").isNull()
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(1L)
		assertThat(refusalWarnings()).single().contains("1 decision(s) by LLM")
		assertThat(handOff.pendingBatches(), name = "batches handed over").isEqualTo(0)
	}

	/**
	 * Issue #1588 review: the V2 tools' path refuses like [RoutingHandOff.postAll] once the run has ended, and the
	 * tools' [SinkHolder] reports the command as not handed over and gives its cap slot back.
	 */
	@Test
	fun `the routing hand-off of an ended run refuses a V2 command and the sink holder reports it`() {
		val handOff = RoutingHandOff()
		val inbox = handOff.openRun()
		val holder = SinkHolder(maxActionsPerTick = 1)
		holder.commandSink = { handOff.postCommands(listOf(it), ActionAuthor.LLM) }
		handOff.endRun()

		val emission = holder.emitCommand(HighLevelCommand.SetRoute("T1", "k1"))

		assertThat(emission, name = "emission").isEqualTo(CommandEmission.NOT_HANDED_OVER)
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(1L)
		assertThat(refusalWarnings()).single().contains("1 decision(s) by LLM")
		assertThat(holder.actionsThisCycle(), name = "cap slot given back").isEqualTo(0)
		assertThat(holder.emittedCommandsThisCycle(), name = "commands emitted").isEmpty()
		assertThat(handOff.postCommands(listOf(HighLevelCommand.NoOp()), ActionAuthor.LLM), name = "no_op").isTrue()
		assertThat(handOff.refusedPosts, name = "a no_op is not counted").isEqualTo(1L)
		assertThat(handOff.pendingBatches(), name = "batches handed over").isEqualTo(0)
		assertThat(inbox.isEmpty(), name = "inbox of the ended run").isTrue()
		// The Boolean form refuses alike, and the holder keeps the reason for the tool's result text.
		assertThat(holder.tryEmitCommand(HighLevelCommand.SetRoute("T1", "k2")), name = "Boolean form").isFalse()
		assertThat(holder.lastCommandEmission, name = "its reason").isEqualTo(CommandEmission.NOT_HANDED_OVER)
		assertThat(handOff.refusedPosts, name = "refused posts after the Boolean form").isEqualTo(2L)
	}

	@Test
	fun `a V2 command posted before the end is accepted and none is counted`() {
		val handOff = RoutingHandOff()
		handOff.openRun()
		val holder = SinkHolder(maxActionsPerTick = 1)
		holder.commandSink = { handOff.postCommands(listOf(it), ActionAuthor.LLM) }

		assertThat(holder.emitCommand(HighLevelCommand.RenewRoute("R1"))).isEqualTo(CommandEmission.EMITTED)
		assertThat(holder.emitCommand(HighLevelCommand.RenewRoute("R2"))).isEqualTo(CommandEmission.CAP_EXCEEDED)
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(0L)
		assertThat(handOff.handOverCycle(1L, emptyList(), ActionAuthor.LLM, "")?.entries?.size).isEqualTo(1)
	}

	@Test
	fun `a routing hand-off opens one run only`() {
		val handOff = RoutingHandOff()
		handOff.openRun()

		assertFailure { handOff.openRun() }.isInstanceOf(IllegalStateException::class)
	}

	@Test
	fun `ending the routed pipeline's run ends its hand-off and a second start of the pipeline throws`() {
		val pipeline = RoutedPipeline(snapshotSource = { DispatchLoopSnapshot.EMPTY }, routeTable = RouteTable.EMPTY)
		val run = pipeline.start()
		try {
			pipeline.endRun()

			assertThat(run.closed, name = "routing run closed").isTrue()
			assertThat(pipeline.handOff.isRunEnded, name = "hand-off run ended").isTrue()
			assertThat(
				pipeline.handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.LLM, ""),
				name = "post after the end"
			).isFalse()
			assertFailure { pipeline.start() }.isInstanceOf(IllegalStateException::class)
		} finally {
			pipeline.close()
		}
	}

	@Test
	fun `the direct hand-off of an ended run refuses a post, counts it, logs it and registers nothing`() {
		val correlationMap = CommandCorrelationMap()
		val handOff = DirectDecisionHandOff(correlationMap)
		handOff.endRun()

		val accepted = handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.RULE_BASED, "late")

		assertThat(accepted, name = "post accepted").isFalse()
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(1L)
		assertThat(refusalWarnings()).single().contains("1 decision(s) by RULE_BASED")
		assertThat(handOff.drain(), name = "drained after the end").isEmpty()
		assertThat(correlationMap.size(), name = "decisions registered").isEqualTo(0)
	}

	@Test
	fun `a post before the end is accepted and none is counted`() {
		val handOff = DirectDecisionHandOff()

		val accepted = handOff.postAll(listOf(DispatchDecision.ApproveTrain("T1")), ActionAuthor.RULE_BASED, "")

		assertThat(accepted, name = "post accepted").isTrue()
		assertThat(handOff.refusedPosts, name = "refused posts").isEqualTo(0L)
		assertThat(refusalWarnings()).isEmpty()
	}
}
