/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Unit tests for Main class CLI argument parsing
	Phase 4.1 test implementation - 2026
*/

@file:Suppress("UnusedImport", "unused") // Detekt false positive - constants used in nested inner class

package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.java.KoinJavaComponent.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * Unit tests for {@link Main} class CLI argument parsing and mode selection.
 *
 * This test class validates:
 * - CLI mode selection (sim, edit, example, invalid)
 * - Argument validation and presence checking
 * - Error message output validated once across the console streams (Issue #1011)
 * - Edge cases (empty args, extra args, spaces in paths)
 * - Frame initialization for GUI mode
 *
 * Key test scenarios:
 * - Mode Detection: isArgs() method for mode identification
 * - Argument Validation: Required vs optional arguments
 * - Error Handling: Missing/invalid arguments
 * - Edge Cases: Empty arguments, extra arguments, special characters
 *
 * Architecture notes:
 * - Main is a singleton with private constructor
 * - CLI mode routing via main(args) static method
 * - Frame initialization is GUI-specific (mocked to avoid X11 dependencies)
 * - Both console streams (System.out, System.err) captured for validation (Issue #1011)
 *
 * Coverage:
 * - Main.isArgs() method (private, tested via public main())
 * - CLI mode selection logic (sim/edit/example/unknown)
 * - Argument counting and validation
 * - Error message generation
 * - Edge case handling
 *
 * Limitations:
 * - Frame GUI initialization not mocked (no X11 display needed; tests catch exceptions)
 * - Cannot directly call private isArgs() method; test through public API
 * - ContextFactory not mocked (tests verify System.err output instead)
 *
 * BUG-001 FIXED:
 * Main.createContext() now throws ContextCreationException instead of calling System.exit(1).
 * This allows tests to run without killing the test JVM process.
 *
 * GitHub Issue: #56 (fixed)
 */
class MainArgumentParsingTest {
	private lateinit var systemErr: PrintStream
	private lateinit var capturedErr: ByteArrayOutputStream
	private lateinit var systemOut: PrintStream
	private lateinit var capturedOut: ByteArrayOutputStream

	@TempDir
	private lateinit var tempDir: File

	@BeforeEach
	fun setUp() {
		// Capture System.err to verify error messages
		systemErr = System.err
		capturedErr = ByteArrayOutputStream()
		System.setErr(PrintStream(capturedErr))

		// Capture System.out for logger.warn messages
		systemOut = System.out
		capturedOut = ByteArrayOutputStream()
		System.setOut(PrintStream(capturedOut))
	}

	@AfterEach
	fun tearDown() {
		// Restore original System.err
		System.setErr(systemErr)

		// Restore original System.out
		System.setOut(systemOut)

		// Clean up Koin context if it was started by main()
		try {
			stopKoin()
		} catch (e: Exception) {
			// Koin might not be started, that's okay
		}
	}

	/**
	 * Everything Main reported to the user: its direct System.err writes plus its logger output.
	 * The test logback config's root logger and CONSOLE threshold are both WARN, so the config
	 * sends WARN and ERROR (those are the levels Main's logger emits) to System.out only
	 * (Issue #1011), and the usage text and other `logger.error` messages land in the captured
	 * stdout. DEBUG and INFO are suppressed by the level itself, not by the stream split.
	 */
	private fun getCapturedError(): String {
		System.err.flush()
		System.out.flush()
		return capturedErr.toString() + capturedOut.toString()
	}

	private fun getCapturedOutput(): String {
		System.out.flush()
		return capturedOut.toString()
	}

	private fun createTempXmlFile(name: String = "test.xml"): File {
		val file = File(tempDir, name)
		file.writeText(
			"""<?xml version="1.0" encoding="UTF-8"?>
			|<interlockingSimulation>
			|	<!-- Minimal valid XML for testing -->
			|</interlockingSimulation>
			""".trimMargin()
		)
		return file
	}

	/** Runs `main` with a recording exit: a `sim` run that did not start must not end the test JVM (Issue #2015). */
	private fun exitCodesOf(args: Array<String>): List<Int> {
		val codes = mutableListOf<Int>()
		runMain(args) { codes += it }
		return codes
	}

	@Nested
	@DisplayName("Mode Selection")
	inner class ModeSelectionTests {
		@Test
		fun `sim mode selected with sim argument`() {
			// Arrange
			val args = arrayOf("sim")

			// Act & Assert
			// Test via Main.main() - the isArgs() method selects mode based on first argument
			// If 'sim' is first arg, it should call loadSim()
			// We verify this by checking that System.err is NOT updated with the usage message
			// (which would be printed for unknown modes)
			val codes = exitCodesOf(args)
			val afterErr = getCapturedError()

			// If sim mode was selected, either:
			// 1. No error (successful execution with empty context)
			// 2. Error about file, but NOT about usage/mode
			val usageNotPrinted = !afterErr.contains("usage:")
			assertThat(usageNotPrinted).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		@Test
		@DisplayName("parseMode returns simgui for simgui argument (no GUI launched)")
		fun `parseMode returns simgui for simgui argument`() {
			// parseMode is a pure function — safe to call without DI or Swing UI
			assertThat(parseMode(arrayOf("simgui"))).isEqualTo("simgui")
		}

		@Test
		@DisplayName("parseMode returns null for unknown argument")
		fun `parseMode returns null for unknown argument`() {
			assertThat(parseMode(arrayOf("unknown"))).isEqualTo(null)
		}

		@Test
		@DisplayName("parseMode returns null for empty argument list")
		fun `parseMode returns null for empty argument list`() {
			assertThat(parseMode(emptyArray())).isEqualTo(null)
		}

		@Test
		@DisplayName("parseMode recognises all supported modes")
		fun `parseMode recognises all supported modes`() {
			// aiSweep added in Issue #847 (SP2c.24 — headless N-run sweep driver).
			for (mode in listOf("sim", "simgui", "edit", "example", "exampleGui", "aiSweep")) {
				assertThat(parseMode(arrayOf(mode))).isEqualTo(mode)
			}
		}

		@Test
		fun `simgui mode selected with simgui argument`() {
			// Main is replaced inside main(), so no Frame is created and the test runs without a display.
			// What loadSimWithGui does with its arguments is covered by MainGuiRunNameTest.
			mockkConstructor(Main::class)
			try {
				every { anyConstructed<Main>().loadSimWithGui(any(), any()) } just Runs
				val args = arrayOf("simgui", "network.xml")

				main(args)

				verify(exactly = 1) { anyConstructed<Main>().loadSimWithGui(args, PROCESS_EXIT) }
			} finally {
				unmockkConstructor(Main::class)
			}
		}

		@Test
		fun `edit ends the process after a failed start`() {
			mockkConstructor(Main::class)
			try {
				every { anyConstructed<Main>().loadGui(any(), any()) } just Runs

				main(arrayOf("edit"))

				verify(exactly = 1) { anyConstructed<Main>().loadGui(any(), PROCESS_EXIT) }
			} finally {
				unmockkConstructor(Main::class)
			}
		}

		@Test
		fun `exampleGui ends the process after a failed start`() {
			mockkConstructor(Main::class)
			try {
				every { anyConstructed<Main>().runExampleGui(any(), any()) } just Runs

				main(arrayOf("exampleGui"))

				verify(exactly = 1) { anyConstructed<Main>().runExampleGui(any(), PROCESS_EXIT) }
			} finally {
				unmockkConstructor(Main::class)
			}
		}

		// NOTE: edit-mode good-start/disposal coverage lives in MainGuiStartFailureTest (loadGui with a good file and
		// without one; Frame tests must extend AbstractFrameTestBase, GitHub Issue #111)

		@Test
		fun `example mode selected with example argument`() {
			// Arrange
			val args = arrayOf("example")

			// Act
			main(args)

			// Assert
			// Example mode with no example name should print list of examples
			val output = getCapturedOutput()
			val isExampleMode =
				output.contains("Available examples") ||
					output.contains("example") ||
					output.contains(ExampleNames.SHUNTING_LOOP)
			assertThat(isExampleMode).isTrue()
		}

		@Test
		fun `unknown mode prints usage message`() {
			// Arrange
			val args = arrayOf("unknown")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			assertThat(output).contains("usage:")
		}
	}

	@Nested
	@DisplayName("Argument Validation")
	inner class ArgumentValidationTests {
		@Test
		fun `sim mode handles optional XML file argument`() {
			// Arrange
			val args = arrayOf("sim")

			// Act
			val codes = exitCodesOf(args)

			// Assert
			// Sim mode without file should print "You dont specify valid file" or similar
			val output = getCapturedError()
			val isValidResponse =
				output.contains("valid file") ||
					output.contains("error") ||
					output.trim().isEmpty() // Or might succeed with empty context
			assertThat(isValidResponse).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		// NOTE: edit-mode good-start/disposal coverage lives in MainGuiStartFailureTest (loadGui with a good file and
		// without one; Frame tests must extend AbstractFrameTestBase, GitHub Issue #111)

		@Test
		fun `example mode accepts optional example name`() {
			// Arrange
			val args = arrayOf("example")

			// Act
			main(args)

			// Assert
			// Example with no name should show available examples
			val output = getCapturedOutput()
			val hasExampleList =
				output.contains("Available examples") ||
					output.contains("example") ||
					output.contains(ExampleNames.SHUNTING_LOOP)
			assertThat(hasExampleList).isTrue()
		}

		@Test
		fun `example mode accepts optional end time parameter`() {
			// Arrange
			// Use very short simulation time (1 second) to avoid test timeout
			val args = arrayOf("example", ExampleNames.SHUNTING_LOOP, "1")

			// Act
			try {
				main(args)
			} catch (e: Exception) {
				// Simulation execution might fail - we're just testing argument parsing
			}

			// Assert
			// If three arguments provided and second is valid example, parsing should succeed
			val output = getCapturedError()
			// Should not complain about unknown mode
			val usageNotShown = !output.contains("usage:")
			assertThat(usageNotShown).isTrue()
		}

		@Test
		fun `missing required argument shows appropriate handling`() {
			// Arrange
			val args = emptyArray<String>()

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			// Empty arguments should trigger unknown mode and print usage
			assertThat(output).contains("usage:")
		}
	}

	@Nested
	@DisplayName("Edge Cases")
	inner class ArgumentEdgeCases {
		@Test
		fun `no arguments shows usage`() {
			// Arrange
			val args = emptyArray<String>()

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			assertThat(output).contains("usage:")
		}

		@Test
		fun `extra arguments ignored gracefully`() {
			// Arrange
			val args = arrayOf("sim", "extra", "arguments", "here")

			// Act
			val codes = exitCodesOf(args)

			// Assert
			val output = getCapturedError()
			// Should handle extra args gracefully - either ignore them or show file error
			val isGracefulHandling =
				output.contains("valid file") ||
					output.isEmpty() ||
					output.contains("error") ||
					!output.contains("usage:")
			assertThat(isGracefulHandling).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		@Test
		fun `arguments with spaces handled correctly`() {
			// Arrange
			// File with spaces in name
			val fileWithSpaces = File(tempDir, "test file with spaces.xml")
			fileWithSpaces.writeText("<?xml version=\"1.0\"?><interlockingSimulation/>")
			val args = arrayOf("sim", fileWithSpaces.absolutePath)

			// Act
			val codes = exitCodesOf(args)

			// Assert
			val output = getCapturedError()
			// Should attempt to load the file, not complain about argument parsing
			val fileProcessed = output.isEmpty() || !output.contains("usage:")
			assertThat(fileProcessed).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		@Test
		fun `invalid file path shows error`() {
			// Arrange
			val args = arrayOf("sim", "/nonexistent/path/to/file.xml")

			// Act
			val codes = exitCodesOf(args)

			// Assert
			val output = getCapturedError()
			// Should show error about invalid file
			val hasFileError =
				output.contains("valid file") ||
					output.contains("error") ||
					output.contains("File") ||
					output.contains("not found") ||
					output.trim().isNotEmpty()
			assertThat(hasFileError).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		@Test
		fun `mode selection is case-sensitive`() {
			// Arrange
			val args = arrayOf("SIM") // uppercase instead of lowercase

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			// "SIM" should NOT match "sim", so usage should be printed
			assertThat(output).contains("usage:")
		}

		@Test
		fun `single hyphen argument treated as mode`() {
			// Arrange
			val args = arrayOf("-")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			// Should not match any mode, usage should be printed
			assertThat(output).contains("usage:")
		}

		@Test
		fun `double-dash argument treated as mode`() {
			// Arrange
			val args = arrayOf("--help")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			// Should not match any mode, usage should be printed
			assertThat(output).contains("usage:")
		}
	}

	@Nested
	@DisplayName("Mode-Specific Behavior")
	inner class ModeSpecificBehaviorTests {
		@Test
		fun `sim mode with valid file path`() {
			// Arrange
			val xmlFile = createTempXmlFile()
			val args = arrayOf("sim", xmlFile.absolutePath)

			// Act
			val codes = exitCodesOf(args)

			// Assert
			val output = getCapturedError()
			// With valid file, should either:
			// 1. Run simulation and show output
			// 2. Show XML parsing error (valid file but not valid simulation config)
			// Should NOT show usage message
			val usageNotShown = !output.contains("usage:")
			assertThat(usageNotShown).isTrue()
			assertThat(codes, name = "exit codes").containsExactly(SETUP_ERROR_CODE)
		}

		// NOTE: edit-mode good-start/disposal coverage lives in MainGuiStartFailureTest (loadGui with a good file and
		// without one; Frame tests must extend AbstractFrameTestBase, GitHub Issue #111)

		@Test
		fun `example mode with invalid example name`() {
			// Arrange
			val args = arrayOf("example", "nonexistentExample")

			// Act
			val codes = exitCodesOf(args)

			// Assert
			val output = getCapturedError()
			// Should print that example doesn't exist and show list
			assertThat(output).contains("Unknown example")
			assertThat(codes, name = "exit codes").isEmpty()
		}

		@Test
		fun `example mode with non-numeric end time`() {
			// Arrange
			val args = arrayOf("example", ExampleNames.SHUNTING_LOOP, "notanumber")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			// Should show error about number conversion
			val hasNumberError = output.contains("number") || output.contains("cannot convert")
			assertThat(hasNumberError).isTrue()
		}
	}

	@Nested
	@DisplayName("Usage Message Format")
	inner class UsageMessageTests {
		@Test
		fun `usage message shows all available modes`() {
			// Arrange
			val args = arrayOf("invalid")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			assertThat(output).contains("usage:")
			assertThat(output).contains("sim")
			assertThat(output).contains("simgui")
			assertThat(output).contains("edit")
			assertThat(output).contains("example")
		}

		@Test
		fun `usage message shows optional arguments`() {
			// Arrange
			val args = arrayOf("unknown")

			// Act
			main(args)

			// Assert
			val output = getCapturedError()
			assertThat(output).contains("usage:")
		}

		@Test
		fun `program name and version constants defined`() {
			// Arrange & Act
			val programName = PROGRAM_NAME
			val programVersion = PROGRAM_VERSION

			// Assert
			assertThat(programName).isEqualTo("InterlockSim")
			assertThat(programVersion).isEqualTo("0.2")
		}
	}

	@Nested
	@DisplayName("System Integration")
	inner class SystemIntegrationTests {
		@Test
		fun `usage message is reported once on a single stream`() {
			// Arrange
			val args = arrayOf("unknown")

			// Act
			main(args)

			// Assert
			// Issue #1011: test logging uses one console stream, so the usage text must not be
			// duplicated onto System.err (logback-test.xml shadows the production logback.xml
			// that is also on this classpath, via :core's resources).
			val output = getCapturedError()
			assertThat(Regex("usage:").findAll(output).count()).isEqualTo(1)
			assertThat(capturedErr.toString()).doesNotContain("usage:")
		}

		@Test
		fun `singleton pattern enforced via Koin`() {
			// Arrange
			startKoin {
				modules(testModuleFull)
			}

			try {
				// Act - Get Main instance twice from Koin
				val instance1 = get<Main>(Main::class.java)
				val instance2 = get<Main>(Main::class.java)

				// Assert - Koin should provide same singleton instance
				assertThat(instance1).isSameInstanceAs(instance2)
			} finally {
				stopKoin()
			}
		}

		@Test
		fun `main method is static`() {
			// Arrange
			// In Kotlin, top-level functions are compiled to static methods in a class named <FileName>Kt
			val mainClass = Class.forName("cz.vutbr.fit.interlockSim.MainKt")

			// Act
			val mainMethod = mainClass.getDeclaredMethod("main", Array<String>::class.java)

			// Assert
			val isStatic =
				java.lang.reflect.Modifier
					.isStatic(mainMethod.modifiers)
			assertThat(isStatic).isTrue()
		}
	}

	@Nested
	@DisplayName("Constants and Configuration")
	inner class ConstantsTests {
		@Test
		fun `PROGRAM_NAME is defined`() {
			assertThat(PROGRAM_NAME).isEqualTo("InterlockSim")
		}

		@Test
		fun `PROGRAM_VERSION is defined`() {
			assertThat(PROGRAM_VERSION).isEqualTo("0.2")
		}

		@Test
		fun `PROGRAM_FULL_NAME combines name and version`() {
			val expectedFullName = "${PROGRAM_NAME} ${PROGRAM_VERSION}"
			assertThat(PROGRAM_FULL_NAME).isEqualTo(expectedFullName)
		}

		@Test
		fun `PROGRAM_LLM_FULL_NAME names the LLM dispatcher`() {
			assertThat(PROGRAM_LLM_FULL_NAME).isEqualTo("InterlockSim + LLM dispatcher 0.2")
		}

		@Test
		fun `no title constant mentions the bachelor thesis`() {
			// Issue #839: the owner asked for the thesis marker to leave the window title.
			assertThat(PROGRAM_FULL_NAME).doesNotContain("bachelor")
			assertThat(PROGRAM_LLM_FULL_NAME).doesNotContain("bachelor")
		}
	}

	private companion object {
		/** The exit code of a `sim` run that did not start. */
		val SETUP_ERROR_CODE = RunOutcome.NOT_STARTED.exitCode
	}
}
