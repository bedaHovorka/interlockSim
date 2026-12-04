/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.Verbosity
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.util.currentTimeMillisKMP
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.readTextFile
import cz.vutbr.fit.interlockSim.util.tempDirectory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * `fast-sim sim <file> <endTime> --runs-root=<dir>` persists its run like `example` mode (Issue #1485, a review
 * minor of PR #1538): a completed run and a run that a process failure ended are both written, under the run
 * name `sim-<file base name>`.
 */
class RunSimPersistsFailedRunTest {
	private companion object {
		const val END_TIME: Long = 120L
		const val FAULT_AT = 20.0
		const val FILE_NAME = "vyhybna.xml"
	}

	private var previousLogLevel: Level = KotlinLoggingConfiguration.logLevel
	private val createdPaths = mutableListOf<String>()

	@BeforeTest
	fun setUp() {
		previousLogLevel = KotlinLoggingConfiguration.logLevel
		KotlinLoggingConfiguration.logLevel = Level.WARN
		startKoin { modules(coreModule) }
	}

	@AfterTest
	fun tearDown() {
		stopKoin()
		KotlinLoggingConfiguration.logLevel = previousLogLevel
		createdPaths.reversed().forEach { deleteFile(it) }
		createdPaths.clear()
	}

	private fun newRoot(tag: String): String {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-sim-$tag-${currentTimeMillisKMP()}"
		createdPaths += listOf(root, "$root/rule_based")
		return root
	}

	/** The single run JSON written under [root], recorded for clean-up. */
	private fun writtenFile(root: String): String {
		val path = checkNotNull(listRunFiles("$root/rule_based").singleOrNull()) { "one run JSON under $root" }
		createdPaths += path
		return path
	}

	private fun field(
		path: String,
		key: String
	): String? = Regex("\"$key\": \"([^\"]+)\"").find(readTextFile(path))?.groupValues?.get(1)

	@Test
	fun `the run name of a sim run is sim- and the file base name`() {
		assertThat(simRunName("/some/dir/$FILE_NAME")).isEqualTo("sim-$FILE_NAME")
		assertThat(simRunName(FILE_NAME)).isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `a completed sim run is persisted`() {
		val root = newRoot("ok")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit = runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence)

		assertThat(exit, name = "exit code").isEqualTo(0)
		val path = writtenFile(root)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `a sim run that a process failure ended is persisted with that cause`() {
		val root = newRoot("failed")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		assertFailsWith<ProcessFailedException> {
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				val wired = checkNotNull(loop.controlStepListener) { "the synchronous dispatcher's step" }
				var activated = false
				loop.controlStepListener =
					ControlStepListener {
						if (!activated) {
							activated = true
							cz.ksimulantenbande.kdisco.Process
								.activate(FaultInjectionProcessFixture(failAt = FAULT_AT))
						}
						wired.onControlStep()
					}
			}
		}

		val path = writtenFile(root)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
	}
}

/** The `.json` files directly in [directory], by full path; empty when it does not exist. */
@OptIn(ExperimentalForeignApi::class)
private fun listRunFiles(directory: String): List<String> {
	val dir = opendir(directory) ?: return emptyList()
	try {
		val names = mutableListOf<String>()
		while (true) {
			val entry = readdir(dir) ?: break
			val name = entry.pointed.d_name.toKString()
			if (name.endsWith(".json")) names += "$directory/$name"
		}
		return names
	} finally {
		closedir(dir)
	}
}
