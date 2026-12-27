/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ServerSocketFactory

/**
 * Server sockets for a stub model server that answers thousands of requests in one test JVM.
 *
 * The production Ollama client opens one connection per request and closes it first (Issue #1341), so each request
 * leaves a client port in TIME_WAIT. The trial and acceptance self-check tests together reached 18 133 such ports on
 * Linux; Windows has 16 384 dynamic ports, and there every later connect failed with "Address already in use".
 *
 * An accepted socket closes with a reset here (`SO_LINGER` 0). The client has read the whole reply and closed its side
 * by then, so no data is lost, and the reset ends its TIME_WAIT at once.
 */
object ResettingServerSocketFactory : ServerSocketFactory() {
	override fun createServerSocket(): ServerSocket = ResettingServerSocket()

	override fun createServerSocket(port: Int): ServerSocket = ResettingServerSocket(port)

	override fun createServerSocket(
		port: Int,
		backlog: Int
	): ServerSocket = ResettingServerSocket(port, backlog)

	override fun createServerSocket(
		port: Int,
		backlog: Int,
		ifAddress: InetAddress?
	): ServerSocket = ResettingServerSocket(port, backlog, ifAddress)

	private class ResettingServerSocket : ServerSocket {
		constructor() : super()

		constructor(port: Int, backlog: Int = 0, address: InetAddress? = null) : super(port, backlog, address)

		override fun accept(): Socket = super.accept().apply { setSoLinger(true, 0) }
	}
}
