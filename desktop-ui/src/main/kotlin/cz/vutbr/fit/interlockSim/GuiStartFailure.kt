/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.EmptyContextException
import io.github.oshai.kotlinlogging.KotlinLogging
import java.awt.AWTError
import java.awt.GraphicsEnvironment
import java.awt.HeadlessException
import java.io.File
import java.io.FileNotFoundException
import javax.swing.JOptionPane
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/** The exit code of a GUI mode whose window could not open (Issue #1963): a wrong argument or file, or no display. */
internal const val GUI_START_FAILED_EXIT_CODE: Int = 2

internal const val EXAMPLE_GUI_USAGE: String = "Usage: exampleGui <name> <endTime> [seed]"

private val logger = KotlinLogging.logger {}

/** The dialog title when no file and no example is at fault, for example a window that cannot open. */
private const val CANNOT_START = "Cannot Start"
private const val CANNOT_START_EXAMPLE = "Cannot Start Example"
private const val TEXT_ROWS = 8
private const val TEXT_COLUMNS = 60
private const val END_TIME_INDEX = 2
private const val SEED_INDEX = 3

/** What a user reads when a GUI mode cannot start: the [title] of the dialog and its [text]. */
internal data class GuiStartFailure(
	val title: String,
	val text: String
)

/** The failure of `edit` and `simgui`: names the file of [args], if there is one, and the problem. */
internal fun layoutStartFailure(
	args: Array<String>,
	cause: Exception
): GuiStartFailure {
	val path = args.getOrNull(1) ?: return GuiStartFailure(CANNOT_START, "Cannot start: ${problemOf(cause)}")
	val missing = cause.cause is FileNotFoundException && !File(path).exists()
	val problem = if (missing) "The file does not exist." else problemOf(cause)
	return GuiStartFailure("Cannot Open File", "Cannot open file \"$path\": $problem")
}

/** The failure of `exampleGui`: names the argument that is not a number, else the problem, and shows the usage. */
internal fun exampleStartFailure(
	args: Array<String>,
	cause: Exception
): GuiStartFailure {
	val endTime = args.getOrNull(END_TIME_INDEX)
	val seed = args.getOrNull(SEED_INDEX)
	val problem =
		when {
			endTime == null && cause.message == ExampleRegistry.END_TIME_NOT_SPECIFIED -> {
				"The end time must be a whole number of seconds, but it is missing."
			}

			endTime != null && endTime.toLongOrNull() == null -> {
				"The end time must be a whole number of seconds, but it is \"$endTime\"."
			}

			cause is NumberFormatException && seed != null && seed.toLongOrNull() == null -> {
				"The seed must be a whole number, but it is \"$seed\"."
			}

			else -> {
				"Cannot start the example \"${args[1]}\": ${problemOf(cause)}"
			}
		}
	return GuiStartFailure(CANNOT_START_EXAMPLE, "$problem\n$EXAMPLE_GUI_USAGE")
}

/** The failure of `exampleGui` with a [name] that no example has. */
internal fun unknownExampleFailure(
	name: String,
	known: Collection<String>
): GuiStartFailure =
	GuiStartFailure(
		CANNOT_START_EXAMPLE,
		"There is no GUI example \"$name\". The examples: ${known.sorted().joinToString(", ")}\n$EXAMPLE_GUI_USAGE"
	)

/** The failure of a window that cannot open. Koin creates the window and wraps its exception, so the deepest cause reaches the user. */
internal fun windowFailure(cause: Throwable): GuiStartFailure {
	val causes = generateSequence(cause) { it.cause }.toList()
	return if (causes.any { it is HeadlessException || it is AWTError }) {
		GuiStartFailure(CANNOT_START, "Cannot open a window: no display is available.")
	} else {
		GuiStartFailure(CANNOT_START, "Cannot open the window: ${problemOf(causes.last())}")
	}
}

private fun problemOf(cause: Throwable): String =
	when (cause) {
		is EmptyContextException -> "The layout is empty."
		is ContextCreationException -> cause.cause?.message ?: cause.message // not "java.io.FileNotFoundException: ..."
		else -> cause.message
	} ?: cause::class.java.simpleName

/** Shows [text] in a dialog and waits for the user. Without a usable display it does nothing: the console has the text. */
internal fun showGuiStartFailureDialog(
	title: String,
	text: String
) {
	if (GraphicsEnvironment.isHeadless()) return
	val show = {
		val area =
			JTextArea(text, TEXT_ROWS, TEXT_COLUMNS).apply {
				isEditable = false
				lineWrap = true
				wrapStyleWord = true
				caretPosition = 0
			}
		JOptionPane.showMessageDialog(null, JScrollPane(area), title, JOptionPane.ERROR_MESSAGE)
	}
	try {
		if (SwingUtilities.isEventDispatchThread()) show() else SwingUtilities.invokeAndWait(show)
	} catch (e: Exception) {
		logger.debug(e) { "The dialog could not open" }
	} catch (e: AWTError) {
		logger.debug(e) { "The dialog could not open: DISPLAY names a screen that does not answer" }
	} catch (e: LinkageError) {
		logger.debug(e) { "The dialog could not open: the window toolkit did not start" }
	}
}
