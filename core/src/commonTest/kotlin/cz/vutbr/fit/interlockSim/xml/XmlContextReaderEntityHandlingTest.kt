package cz.vutbr.fit.interlockSim.xml

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Pins the entity handling of xmlutil 1.0.2.1 (Issue #1823).
 *
 * An unknown entity in an attribute value fails the parse under xmlutil 1.x; 0.91.0 silently
 * dropped it, so the attribute snippet would have parsed and the InOut name read `"ab"`. An
 * unknown entity in element text stays ignored: the reader skips every non-structural event
 * (the `else` branch of [XmlContextReader.parse]), so the walk is undisturbed.
 */
class XmlContextReaderEntityHandlingTest {
	@BeforeTest
	fun setUpKoin() {
		startKoin { modules(commonCoreTestModule) }
	}

	@AfterTest
	fun tearDownKoin() {
		stopKoin()
	}

	@Test
	fun parseFailsOnUnknownEntityInAttributeValue() {
		assertFailure {
			XmlContextReader().parse(InlineXmlSnippets.NET_UNKNOWN_ENTITY_IN_ATTRIBUTE)
		}
	}

	@Test
	fun parseIgnoresUnknownEntityInElementText() {
		XmlContextReader().parse(InlineXmlSnippets.NET_UNKNOWN_ENTITY_IN_ELEMENT_TEXT).use { ctx ->
			assertThat(ctx.getInOuts().size).isEqualTo(1)
		}
	}
}
