/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Integration test for the DispatcherControlPanel wiring seam in Frame
	(Issue #561, SP2b.6 — PR #801 review follow-up).

	Verifies that [cz.vutbr.fit.interlockSim.gui.SimulationRunWiring.wireDispatcherControlPanel] — the seam where the two
	Critical review bugs lived — actually end-to-end wires the panel to the
	scoped [DispatcherModeState] and [DispatchDecisionListenerHub]:
	- setContext(SimulationContext) shows the panel.
	- startSimulation wires modeState, enables the combo + "Why this route?" button.
	- Selecting a mode in the combo propagates to DispatcherModeState.setOverride
	  (Critical 2).
	- The decision hub feeds an applied decision's rationale into the panel so the
	  "Why this route?" button can display it (Critical 1).
	- stopSimulation detaches the hub sink and clears panel state.
	- setContext(EditingContext) hides the panel and clears modeState.

	Requires a non-headless display — skipped automatically in CI.
*/

package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastSilentCycle
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsCollectionService
import cz.vutbr.fit.interlockSim.testutil.findAllComponents
import cz.vutbr.fit.interlockSim.testutil.findComponent
import cz.vutbr.fit.interlockSim.testutil.longRunningShuntingLoop
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.test.get
import org.koin.test.inject
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.SwingUtilities

/**
 * Integration test for the [Frame] ↔ [DispatcherControlPanel] wiring seam (Issue #561, SP2b.6).
 *
 * Uses a real [DefaultSimulationContext] (not a mock — [cz.vutbr.fit.interlockSim.gui.SimulationRunWiring.wireDispatcherControlPanel]
 * casts the runner's context to [DefaultSimulationContext] to reach the Koin scope) with a
 * long-running [ShuntingLoop] main process, mirroring
 * [SimulationControllerAgentPacingLifecycleTest].
 *
 * @see AbstractFrameTestBase
 */
@DisplayName("Frame — DispatcherControlPanel wiring (SP2b.6, #561)")
class FrameDispatcherControlPanelIntegrationTest : AbstractFrameTestBase() {
	private lateinit var frame: Frame
	private val editingContextFactory: EditingContextFactory by inject()

	@BeforeEach
	override fun setUp() {
		super.setUp() // headless check; skips test if no display
		runOnEDT {
			frame = Frame()
			frames.add(frame) // registered for auto-disposal in tearDown()
		}
	}

	@AfterEach
	override fun tearDown() {
		if (this::frame.isInitialized) {
			frame.stopSimulationAndAwaitStopped()
		}
		super.tearDown()
	}

	// ── Helpers ───────────────────────────────────────────────────────────────

	/**
	 * Builds a real [DefaultSimulationContext] with a long-running [ShuntingLoop] main process.
	 * The dispatcher-agent stack is intentionally NOT wired (no controlStepListener) — this
	 * test exercises the GUI wiring seam, not the applier; the loop just needs to keep the
	 * simulation thread alive until [Frame.stopSimulation] is called.
	 */
	private fun buildContext(withDispatcher: Boolean = true): DefaultSimulationContext =
		longRunningShuntingLoop(get<SimulationContextFactory>()).also {
			// A recorded capacity is what makes `DispatcherRunSummaries.wiresDispatcher` count a dispatcher.
			if (withDispatcher) it.scope.get<MetricsCollectionService>().recordCapacity(2, 2)
		}

	private fun indicator(panel: DispatcherControlPanel): JLabel =
		findAllComponents(panel, JLabel::class.java).first { it.text.startsWith("●") }

	private fun findComboBox(panel: DispatcherControlPanel): JComboBox<DispatcherMode> {
		@Suppress("UNCHECKED_CAST")
		val type = JComboBox::class.java as Class<JComboBox<DispatcherMode>>
		return findComponent(panel, type)
			?: error("JComboBox<DispatcherMode> not found in DispatcherControlPanel")
	}

	private fun findWhyButton(panel: DispatcherControlPanel): JButton =
		findAllComponents(panel, JButton::class.java)
			.firstOrNull { it.text == "Why this route?" }
			?: error("'Why this route?' button not found in DispatcherControlPanel")

	// ── Tests ─────────────────────────────────────────────────────────────────

	@Test
	@DisplayName("setContext(SimulationContext) shows the DispatcherControlPanel in the side dock")
	fun setContextShowsDispatcherControlPanel() {
		val context = buildContext()
		context.use {
			runOnEDT {
				frame.setContext(it)
				assertThat(frame.dispatcherControlPanel.isVisible).isTrue()
				// Issue #1421: the panel lives in the side dock, not in the north container
				assertThat(SwingUtilities.isDescendingFrom(frame.dispatcherControlPanel, frame.sideDock)).isTrue()
			}
		}
	}

	@Test
	@DisplayName("startSimulation wires modeState + hub and enables the panel controls")
	fun startSimulationWiresPanel() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					assertThat(panel.modeState).isNotNull()
					assertThat(findComboBox(panel).isEnabled).isTrue()
					assertThat(findWhyButton(panel).isEnabled).isTrue()
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("selecting MANUAL in the combo propagates to DispatcherModeState.setOverride (Critical 2)")
	fun comboSelectionPropagatesToModeState() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					findComboBox(panel).selectedItem = DispatcherMode.MANUAL
				}
				runOnEDT {
					val modeState: DispatcherModeState = frame.dispatcherControlPanel.modeState!!
					assertThat(modeState.getEffectiveMode()).isEqualTo(DispatcherMode.MANUAL)
					assertThat(modeState.hasOverride()).isTrue()
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("decision hub feeds an applied command to the panel, whose rationale is empty (Critical 1, Issue #1634)")
	fun decisionHubFeedsRationaleToPanel() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				val hub = context.scope.get<DispatchDecisionListenerHub>()
				assertThat(hub).isNotNull()

				// Fire an applied decision from the test thread (not the EDT). The hub's sink
				// (installed by wireDispatcherControlPanel) marshals the update onto the EDT
				// via invokeLater. The subsequent runOnEDT (invokeAndWait) is an EDT barrier that
				// lets that queued update run before we override onRationale and click the button.
				hub.onDecisionApplied(HighLevelCommand.ApproveTrain(train = "T1"))

				val captured = AtomicReference<List<String>?>(null)
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					panel.onRationale = { rationale -> captured.set(rationale) }
					findWhyButton(panel).doClick()
				}

				// Issue #1634: a command carries no rationale (the decision-side list retired, no production producer);
				// the wiring still delivers the applied command, and the button shows the empty list.
				assertThat(captured.get()).isEqualTo(emptyList<String>())
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("stopSimulation clears the panel mode state and disables the controls")
	fun stopSimulationClearsPanel() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			runOnEDT {
				// Sanity: controls were enabled while running.
				val panel = frame.dispatcherControlPanel
				assertThat(findComboBox(panel).isEnabled).isTrue()
			}

			frame.stopSimulationAndAwaitStopped()
			runOnEDT {
				// STOPPED transition nulls modeState (which disables the controls) and clears
				// the rationale; it also detaches the hub sink so the sim thread cannot push
				// into a stale panel.
				val panel = frame.dispatcherControlPanel
				assertThat(panel.modeState).isNull()
				assertThat(findComboBox(panel).isEnabled).isFalse()
				assertThat(findWhyButton(panel).isEnabled).isFalse()
			}
		}
	}

	@Test
	@DisplayName("setContext(EditingContext) keeps the panel in place, disables it and clears mode state")
	fun setContextEditingHidesPanelAndClearsModeState() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			frame.stopSimulationAndAwaitStopped()
		}
		// Switch to a fresh editing context.
		val editContext = editingContextFactory.createEmptyContext()
		editContext.use {
			runOnEDT {
				frame.setContext(it)
				// Issue #1421: same frame in both modes; the panel stays visible but its controls are off
				assertThat(frame.dispatcherControlPanel.isVisible).isTrue()
				assertThat(findComboBox(frame.dispatcherControlPanel).isEnabled).isFalse()
				assertThat(frame.dispatcherControlPanel.modeState).isNull()
			}
		}
	}

	@Test
	@DisplayName(
		"startSimulation binds the SEMI_AUTO rows of the context to the dock (Issue #1619; was the approver of #806)"
	)
	fun startSimulationBindsSemiAutoRows() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				val rows = context.scope.get<SemiAutoRowHolder>()
				rows.hold(LowLevelBatch(0L, 0L, 0L, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))), "admit T1")
				runOnEDT { frame.dispatcherControlPanel.semiAutoRows.render() }
				runOnEDT {
					val id = rows.views().single().id
					assertThat(frame.dispatcherControlPanel.semiAutoRows.rowComponents(id)).isNotNull()
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("a waiting SEMI_AUTO row opens no dialog and blocks nothing (Issue #1619; was the modal of #806)")
	fun semiAutoRowOpensNoDialog() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				val rows = context.scope.get<SemiAutoRowHolder>()
				rows.hold(LowLevelBatch(0L, 0L, 0L, listOf(LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L))), "admit T1")
				runOnEDT {
					frame.dispatcherControlPanel.semiAutoRows.render()
					assertThat(
						java.awt.Window
							.getWindows()
							.none { it is javax.swing.JDialog && it.isVisible }
					).isTrue()
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("a run without a dispatcher does not show a green Active indicator, also after a mode change (#1990)")
	fun runWithoutDispatcherShowsNoActiveIndicator() {
		val context = buildContext(withDispatcher = false)
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					findComboBox(panel).selectedItem = DispatcherMode.SEMI_AUTO
					findComboBox(panel).selectedItem = DispatcherMode.AUTO
					assertThat(indicator(panel).text).isEqualTo("● No dispatcher")
					assertThat(indicator(panel).foreground).isEqualTo(java.awt.Color.GRAY)
					assertThat(findComboBox(panel).isEnabled, name = "mode box").isFalse()
					assertThat(findWhyButton(panel).isEnabled, name = "Why button").isFalse()
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("a run with a dispatcher shows a green Active indicator (#1990)")
	fun runWithDispatcherShowsActiveIndicator() {
		val context = buildContext()
		context.use {
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					assertThat(indicator(panel).text).isEqualTo("● Active")
					assertThat(indicator(panel).foreground).isEqualTo(java.awt.Color.GREEN)
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	@Test
	@DisplayName("another context after a run without a dispatcher no longer reads No dispatcher (#1990)")
	fun replacedContextForgetsThatThereWasNoDispatcher() {
		val first = buildContext(withDispatcher = false)
		val second = buildContext()
		second.use {
			runOnEDT { frame.setContext(first) }
			runOnEDT { frame.startSimulation() }
			frame.stopSimulationAndAwaitStopped()
			runOnEDT {
				frame.setContext(it)
				assertThat(indicator(frame.dispatcherControlPanel).text).isEqualTo("● Active")
				assertThat(findComboBox(frame.dispatcherControlPanel).isEnabled, name = "mode box before Start").isFalse()
			}
		}
	}

	/**
	 * Issue #1624: a run binds the dock line to its published values. Before the run publishes anything the lines show
	 * their empty states; after a sample and a silent cycle a refresh shows them, beside the model line, in the side
	 * dock. With `INTERLOCKSIM_DOCK_SCREENSHOT=<png path>` the panel is also painted at the side-dock width with the
	 * longest shipped model tag (the screenshot of the PR).
	 */
	@Test
	@DisplayName("a run binds the dispatcher-dock line to its published queue figures and last silent cycle (#1624)")
	fun runBindsTheDockLine() {
		val context = buildContext()
		context.use {
			val runtime = DispatcherRuntime()
			it.scope.publish(runtime)
			val handOff = RoutingHandOff()
			val low = LowLevelCommandQueue()
			val emergency = EmergencyCommandQueue { 0L }
			runtime.queueGauge.attach(handOff, low, emergency)
			runOnEDT { frame.setContext(it) }
			runOnEDT { frame.startSimulation() }
			try {
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					assertThat(panel.queueText).isEqualTo(DispatcherDockLines.QUEUES_EMPTY)
					assertThat(panel.lastCycleText).isEqualTo(DispatcherDockLines.NO_SILENT_CYCLE)
				}
				handOff.handOverCycle(2L, listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM, "")
				low.post(LowLevelBatch(1L, 1L, 1L, listOf(LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L))))
				emergency.post(LowLevelCommand.EmergencyHold("T3", ActionAuthor.EMERGENCY_SYSTEM, 0L))
				runtime.queueGauge.sample(tick = 5L)
				it.scope.get<CycleHistory>().silentCycleBoard.publish(
					LastSilentCycle(SilentCycleCause.TRANSPORT, simTime = 3_725.0, skippedTrains = 3)
				)
				runOnEDT {
					val panel = frame.dispatcherControlPanel
					panel.showModel(LONGEST_MODEL_LINE)
					panel.refreshDockLines()
					assertThat(panel.queueText).isEqualTo("Queues: high 1 / low 1 +E 1, oldest 4 steps")
					assertThat(panel.lastCycleText)
						.isEqualTo("Last cycle: silent (TRANSPORT) at T=01:02:05, 3 trains skipped")
					assertThat(SwingUtilities.isDescendingFrom(panel, frame.sideDock)).isTrue()
					System.getenv(SCREENSHOT_ENV)?.let { path -> paintAtDockWidth(panel, File(path)) }
				}
			} finally {
				frame.stopSimulationAndAwaitStopped()
			}
		}
	}

	private fun paintAtDockWidth(
		panel: DispatcherControlPanel,
		file: File
	) {
		panel.setSize(SideDock.DOCK_WIDTH, panel.preferredSize.height)
		panel.doLayout()
		panel.components.forEach { it.doLayout() }
		val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
		val graphics = image.createGraphics()
		try {
			panel.printAll(graphics)
		} finally {
			graphics.dispose()
		}
		ImageIO.write(image, "png", file)
	}

	private companion object {
		const val SCREENSHOT_ENV = "INTERLOCKSIM_DOCK_SCREENSHOT"
		const val LONGEST_MODEL_LINE =
			"Model: thinkingcap-qwen-dispatcher:latest - profile thinkingcap-qwen-dispatcher (provisional)"
	}
}
