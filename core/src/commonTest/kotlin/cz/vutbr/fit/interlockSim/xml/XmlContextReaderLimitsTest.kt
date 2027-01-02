package cz.vutbr.fit.interlockSim.xml

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Pins the stricter limits the reader puts on a layout file (Issue #2001):
 * a bounded grid, no entity declarations, and no external DTD. A plain `<!DOCTYPE net>`
 * with no entities still loads.
 */
class XmlContextReaderLimitsTest {
	@BeforeTest
	fun setUpKoin() {
		startKoin { modules(commonCoreTestModule) }
	}

	@AfterTest
	fun tearDownKoin() {
		stopKoin()
	}

	private fun net(
		x: String,
		y: String
	): String =
		"""<?xml version="1.0"?>
			<net X="$x" Y="$y">
				<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
			</net>"""

	@Test
	fun parseRejectsAGridAboveTheCellLimit() {
		// 2000 x 2000 = 4,000,000 cells, above the 100,000 limit.
		assertFailure { XmlContextReader().parse(net("2000", "2000")) }
			.messageContains("Grid too large")
	}

	@Test
	fun parseRejectsALargeGridThatWouldOverflowIntMultiplication() {
		// 65536 x 65536 = 4,294,967,296. As 32-bit Int multiplication this wraps to exactly 0, which a
		// naive check would accept. The Long product keeps the real value, so the layout is rejected.
		assertFailure { XmlContextReader().parse(net("65536", "65536")) }
			.messageContains("Grid too large")
	}

	@Test
	fun parseRejectsAGridSideBelowOne() {
		// Each side alone, and two negative sides, whose product is positive.
		for ((x, y) in listOf("0" to "10", "10" to "0", "-1" to "-1")) {
			assertFailure { XmlContextReader().parse(net(x, y)) }
				.messageContains("at least")
		}
	}

	@Test
	fun parseAcceptsANormalGrid() {
		XmlContextReader().parse(net("10", "10")).use { ctx ->
			assertThat(ctx.getInOuts().size).isEqualTo(1)
		}
	}

	@Test
	fun parseAcceptsAGridExactlyAtTheCellLimit() {
		// 1000 x 100 = 100,000 cells, exactly the limit, so it is accepted (the check is "above",
		// not "at or above"). The declared grid is large but only one cell is placed, so it is cheap.
		XmlContextReader().parse(net("1000", "100")).use { ctx ->
			assertThat(ctx.getInOuts().size).isEqualTo(1)
		}
	}

	@Test
	fun parseRejectsAGridJustAboveTheCellLimit() {
		// 1000 x 101 = 101,000 cells, one step above the limit.
		assertFailure { XmlContextReader().parse(net("1000", "101")) }
			.messageContains("Grid too large")
	}

	@Test
	fun parseRejectsAnEntityBomb() {
		val bomb =
			"""<?xml version="1.0"?>
				<!DOCTYPE net [
					<!ENTITY a "aaaaaaaaaa">
					<!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
				]>
				<net X="10" Y="10">
					<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="&b;"/>
				</net>"""
		assertFailure { XmlContextReader().parse(bomb) }
			.messageContains("Entity declarations are not allowed")
	}

	@Test
	fun parseRejectsAnExternalEntityDeclaration() {
		val external =
			"""<?xml version="1.0"?>
				<!DOCTYPE net [
					<!ENTITY x SYSTEM "http://127.0.0.1:1/secret">
				]>
				<net X="10" Y="10">
					<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="&x;"/>
				</net>"""
		assertFailure { XmlContextReader().parse(external) }
			.messageContains("Entity declarations are not allowed")
	}

	@Test
	fun parseRejectsAnExternalDtd() {
		val externalDtd =
			"""<?xml version="1.0"?>
				<!DOCTYPE net SYSTEM "http://127.0.0.1:1/net.dtd">
				<net X="10" Y="10">
					<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</net>"""
		assertFailure { XmlContextReader().parse(externalDtd) }
			.messageContains("external DTD is not allowed")
	}

	@Test
	fun parseRejectsAPublicExternalDtd() {
		val publicDtd =
			"""<?xml version="1.0"?>
				<!DOCTYPE net PUBLIC "-//test//net" "http://127.0.0.1:1/net.dtd">
				<net X="10" Y="10">
					<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</net>"""
		assertFailure { XmlContextReader().parse(publicDtd) }
			.messageContains("external DTD is not allowed")
	}

	@Test
	fun parseRejectsAnExternalDtdInAnUnclosedDoctype() {
		val unclosed = """<?xml version="1.0"?><!DOCTYPE net SYSTEM "http://127.0.0.1:1/net.dtd""""
		assertFailure { XmlContextReader().parse(unclosed) }
			.messageContains("external DTD is not allowed")
	}

	@Test
	fun parseRejectsAnExternalDtdAfterADoctypeInAComment() {
		val hidden =
			"""<?xml version="1.0"?>
				<!-- <!DOCTYPE <!DOCTYPE net> -->
				<!DOCTYPE net SYSTEM "http://127.0.0.1:1/net.dtd">
				<net X="10" Y="10"/>"""
		assertFailure { XmlContextReader().parse(hidden) }
			.messageContains("external DTD is not allowed")
	}

	@Test
	fun parseAcceptsAPlainDoctypeWithoutEntities() {
		val plainDoctype =
			"""<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="10" Y="10">
					<InOut X="1" Y="1" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</net>"""
		XmlContextReader().parse(plainDoctype).use { ctx ->
			assertThat(ctx.getInOuts().size).isEqualTo(1)
		}
	}
}
