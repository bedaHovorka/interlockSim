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

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class ResettingServerSocketFactoryTest {
	@Test
	fun `an accepted socket closes with a reset`() {
		ResettingServerSocketFactory.createServerSocket().use { server ->
			server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
			Socket(server.inetAddress, server.localPort).use {
				server.accept().use { accepted -> assertThat(accepted.soLinger).isEqualTo(0) }
			}
		}
	}
}
