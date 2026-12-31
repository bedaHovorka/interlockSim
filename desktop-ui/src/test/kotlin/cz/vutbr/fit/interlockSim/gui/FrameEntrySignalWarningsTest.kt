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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.testutil.LayoutVariants
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.test.get
import java.io.File
import java.util.concurrent.TimeUnit

/** The warning about a line end without an entry signal in the editor (Issue #1956): on open and on save, never blocking. */
@DisplayName("Frame warns about a missing entry signal in the editor (#1956)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FrameEntrySignalWarningsTest : AbstractFrameTestBase() {
	private companion object {
		const val WARNING = "Line end A has no entry signal before switch vA. Signal zA faces the other way."
	}

	@TempDir
	lateinit var directory: File

	private lateinit var frame: Frame

	@BeforeEach
	override fun setUp() {
		super.setUp()
		runOnEDT {
			frame = getKoin().get<Frame>()
			frames.add(frame)
		}
	}

	private fun fileOf(
		name: String,
		xml: String
	): File = File(directory, name).apply { writeText(xml) }

	private fun open(file: File) {
		val context = get<JvmEditingContextFactory>().createContext(file) as EditingContext
		runOnEDT {
			frame.setContext(context.tracked())
			frame.modificationTracker.setCurrentFile(file)
			frame.modificationTracker.markClean()
		}
	}

	/** The signals, switches and line ends of [xml], and its number of tracks: a save fixes neither order nor track ends. */
	private fun elementsOf(xml: String): Pair<List<String>, Int> {
		val (tracks, nodes) = xml.lines().map { it.trim() }.partition { it.startsWith("<SimpleTrackBlock") }
		return nodes.filter { it.isNotEmpty() }.sorted() to tracks.size
	}

	/** Each named element of [xml] with its orientation, and the number of tracks. */
	private fun namesOf(xml: String): Pair<Set<String>, Int> =
		Regex("<(?:RailSemaphore|RailSwitch|InOut)[^>]*>")
			.findAll(xml)
			.map { tag -> listOf("name", "orientation", "X", "Y").joinToString { attribute(tag.value, it) } }
			.toSet() to Regex("<SimpleTrackBlock").findAll(xml).count()

	private fun attribute(
		tag: String,
		name: String
	): String =
		Regex("\\b$name=\"([^\"]*)\"")
			.find(tag)
			?.groupValues
			?.get(1)
			.orEmpty()

	private fun turnedSignalFile(): File =
		fileOf("turned.xml", LayoutVariants.fixture("station-home-signal-facing-away.xml"))

	private fun assertWarningShown() {
		assertThat(frame.warningPanel.warningCount, name = "entries").isEqualTo(1)
		assertThat(
			frame.warningPanel.listModel
				.getElementAt(0)
				.toString(),
			name = "entry"
		).contains(WARNING)
		assertThat(frame.bottomTabs.isEnabledAt(BottomPane.TAB_WARNINGS), name = "Warnings tab is on").isTrue()
		assertThat(frame.bottomTabs.selectedIndex, name = "selected tab").isEqualTo(BottomPane.TAB_WARNINGS)
		assertThat(frame.statusBar.text, name = "status bar").contains(WARNING)
	}

	@Test
	fun `a layout with a turned entry signal opens with the warning`() {
		open(turnedSignalFile())

		runOnEDT { assertWarningShown() }
	}

	@Test
	fun `the next layout without a fault takes the warning away and turns the tab off`() {
		open(turnedSignalFile())
		open(fileOf("good.xml", LayoutVariants.vyhybna()))

		runOnEDT {
			assertThat(frame.warningPanel.warningCount, name = "entries").isEqualTo(0)
			assertThat(frame.statusBar.text, name = "status bar").doesNotContain("entry signal")
			assertThat(frame.bottomTabs.isEnabledAt(BottomPane.TAB_WARNINGS), name = "Warnings tab is on").isFalse()
			assertThat(frame.bottomTabs.selectedIndex, name = "selected tab").isEqualTo(BottomPane.TAB_PATH_PREVIEW)
		}
	}

	@Test
	fun `a save shows the warning again and writes the same layout`() {
		val file = turnedSignalFile()
		open(file)
		runOnEDT { assertThat((frame.jMenuBar as MenuBar).triggerSave(), name = "first save").isTrue() }
		val firstSave = file.readText()
		open(file)
		runOnEDT {
			frame.warningPanel.clearWarnings()
			assertThat((frame.jMenuBar as MenuBar).triggerSave(), name = "second save").isTrue()

			assertWarningShown()
			assertThat(frame.statusBar.text, name = "status bar").contains("Saved: turned.xml")
			assertThat(frame.modificationTracker.isDirty(), name = "changed").isFalse()
		}
		assertThat(elementsOf(file.readText()), name = "elements after the second save").isEqualTo(elementsOf(firstSave))
		val original = LayoutVariants.fixture("station-home-signal-facing-away.xml")
		assertThat(namesOf(firstSave), name = "elements of the original file").isEqualTo(namesOf(original))
	}

	@Test
	fun `a layout with two tracks at one end opens and saves`() {
		val file = fileOf("double.xml", LayoutVariants.withTwoTracksAtOneEnd())
		open(file)
		runOnEDT { assertThat((frame.jMenuBar as MenuBar).triggerSave(), name = "saved").isTrue() }
	}

	@Test
	fun `a save of a layout without a fault shows no warning`() {
		open(fileOf("good.xml", LayoutVariants.vyhybna()))
		runOnEDT {
			assertThat((frame.jMenuBar as MenuBar).triggerSave()).isTrue()
			assertThat(frame.statusBar.text).contains("Saved: good.xml")
			assertThat(frame.statusBar.text).doesNotContain("entry signal")
		}
	}
}
