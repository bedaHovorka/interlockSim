package cz.vutbr.fit.interlockSim.xml

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Proves the layout reader does not read an outside resource (Issue #2001).
 *
 * A layout file points an external entity, and then an external DTD, at a loopback listener.
 * Reading the file through either entry point of [XMLContextFactory], and through
 * [XmlSchemaValidator] on its own, must make no connection to the listener.
 */
@DisplayName("XML layout reader does not fetch an external resource")
class XmlLayoutExternalAccessTest {
	@BeforeEach
	fun setUpKoin() {
		startKoin { modules(commonCoreTestModule) }
	}

	@AfterEach
	fun tearDownKoin() {
		stopKoin()
	}

	private fun externalEntityLayout(port: Int): String =
		"""<?xml version="1.0"?>
			<!DOCTYPE net [
				<!ENTITY xxe SYSTEM "http://127.0.0.1:$port/pull">
			]>
			<net X="10" Y="10">
				&xxe;
				<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			</net>"""

	private fun externalDtdLayout(port: Int): String =
		"""<?xml version="1.0"?>
			<!DOCTYPE net SYSTEM "http://127.0.0.1:$port/net.dtd">
			<net X="10" Y="10">
				<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			</net>"""

	private fun externalParameterEntityLayout(port: Int): String =
		"""<?xml version="1.0"?>
			<!DOCTYPE net [
				<!ENTITY % pe SYSTEM "http://127.0.0.1:$port/pe.dtd">
				%pe;
			]>
			<net X="10" Y="10">
				<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			</net>"""

	/**
	 * Start a loopback listener, build a layout that points at it, read the layout through all
	 * three paths, and assert no connection reached the listener.
	 */
	private fun assertLayoutMakesNoConnection(
		buildLayout: (Int) -> String,
		strictMessage: String
	) {
		val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
		server.soTimeout = ACCEPT_POLL_MS
		val connected = AtomicBoolean(false)
		val stop = AtomicBoolean(false)
		// The listener runs a loop through all the reads below. A fetch, if it happens, connects
		// synchronously inside a read, so the listener is always waiting when the connection arrives.
		// It flags the connection and closes the socket at once, so a real fetch does not hang while
		// it waits for a response. The short accept timeout only lets the loop see the stop flag.
		val acceptor =
			thread(name = "xxe-listener") {
				while (!stop.get()) {
					try {
						server.accept().close()
						connected.set(true)
					} catch (_: SocketTimeoutException) {
						// No connection yet. Loop and wait again until the reads are done.
					} catch (_: Exception) {
						break
					}
				}
			}

		try {
			val layout = buildLayout(server.localPort)
			val file = File.createTempFile("interlocksim-layout-", ".xml").apply { deleteOnExit() }
			file.writeText(layout)
			val factory = XMLContextFactory()

			// Strict entry point: it fails to create a context and shows the reader's own message.
			assertFailure { factory.createContext(file) }.messageContains(strictMessage)

			// Lenient entry point (editor): it must not become parseable by reading the outside resource.
			assertThat(factory.createContextLenient(file).isParseable).isFalse()

			// The validator on its own must not read the outside resource either.
			XmlSchemaValidator().validate(layout)
		} finally {
			// The reads are done. Any fetch has already reached the listener by now. Stop it and check.
			stop.set(true)
			server.close()
			acceptor.join(JOIN_GRACE_MS)
		}

		assertThat(connected.get()).isFalse()
	}

	@Test
	fun anExternalEntityInALayoutMakesNoConnection() {
		assertLayoutMakesNoConnection(::externalEntityLayout, ENTITY_MESSAGE)
	}

	@Test
	fun anExternalDtdInALayoutMakesNoConnection() {
		assertLayoutMakesNoConnection(::externalDtdLayout, DTD_MESSAGE)
	}

	@Test
	fun anExternalParameterEntityInALayoutMakesNoConnection() {
		assertLayoutMakesNoConnection(::externalParameterEntityLayout, ENTITY_MESSAGE)
	}

	private companion object {
		const val ACCEPT_POLL_MS = 500
		const val JOIN_GRACE_MS = 2000L
		const val ENTITY_MESSAGE = "Entity declarations are not allowed"
		const val DTD_MESSAGE = "An external DTD is not allowed"
	}
}
