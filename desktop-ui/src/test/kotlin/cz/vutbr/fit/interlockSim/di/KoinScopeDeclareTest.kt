package cz.vutbr.fit.interlockSim.di

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * Pins what Koin's `Scope.declare` does with a type that has no `scoped` definition (Issue #1823). In Koin 3.5
 * such an instance leaked into every later scope of the same qualifier (Issues #1317, #1348).
 */
@DisplayName("A declared instance stays in the scope that declared it")
class KoinScopeDeclareTest {
	private class Published(
		val owner: String
	)

	private val qualifier = named("run")
	private val koin = koinApplication { modules(module { scope(qualifier) { } }) }.koin

	@Test
	fun `a later scope does not see the instance of an earlier scope`() {
		val first = koin.createScope("first", qualifier)
		first.declare(Published("first"))
		val second = koin.createScope("second", qualifier)

		assertThat(second.getOrNull<Published>()).isNull()
		first.close()
		assertThat(second.getOrNull<Published>()).isNull()
	}

	@Test
	fun `two scopes that both declare keep their own instances`() {
		val first = koin.createScope("first", qualifier)
		val second = koin.createScope("second", qualifier)
		first.declare(Published("first"))
		second.declare(Published("second"))

		assertThat(first.get<Published>().owner).isEqualTo("first")
		assertThat(second.get<Published>().owner).isEqualTo("second")
	}

	@Test
	fun `a second declare in one scope replaces the first`() {
		val scope = koin.createScope("only", qualifier)
		scope.declare(Published("old"))
		scope.declare(Published("new"))

		assertThat(scope.get<Published>().owner).isEqualTo("new")
	}
}
