/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

/**
 * The versioned tool surface the LLM is given (command-model ADR part 2 §2.3, owner ruling R34; Issue #1588).
 *
 * - [V1] is today's four actuators (`approve_train`, `request_route`, `cancel_route` by train, `no_op`), byte for
 *   byte. [PromptVariant.BASELINE], [PromptVariant.REVISED] and [PromptVariant.REVISED_STRUCTURAL] map to it, and
 *   it stays the default surface.
 * - [V2] is the ADR's eight-tool set, **under construction** (ruling of the agent-architect, 2026-12-08): until
 *   the leaf "the other V2 tools" merges it holds the five built so far, `approve_train`, `set_route`,
 *   `cancel_route` by route id, `renew_route` and `no_op`. Only [PromptVariant.V2] maps to it, and only
 *   `-Dinterlocksim.dispatcher.promptVariant` selects that variant: no shipped profile does.
 *
 * One source: the surface is derived from the prompt variant ([PromptVariant.toolSurface]); the model profile
 * stores the variant only (#1587). The run JSON records the surface and its tool names (`toolSurface`,
 * `toolNames`), and a report never pools runs whose `toolNames` differ.
 *
 * @property toolNames the exact tool names of the surface, in the order the registry assembles them
 * @since Issue #1588
 */
enum class ToolSurface(
	val toolNames: List<String>
) {
	/** Today's four actuators. */
	V1(listOf("approve_train", "request_route", "cancel_route", "no_op")),

	/** The V2 tools built so far (under construction; the ADR's full set is eight). */
	V2(listOf("approve_train", "set_route", "cancel_route", "renew_route", "no_op"));

	/**
	 * Asserts that [tools] are exactly this surface's tools, by name, and nothing else.
	 *
	 * @throws IllegalArgumentException if a name is missing or extra
	 */
	fun assertExactly(tools: List<DomainTool>) {
		val actual = tools.map { it.name }.toSet()
		require(actual == toolNames.toSet()) {
			"Tool surface $name mismatch — expected exactly ${toolNames.toSet()} but got $actual"
		}
	}

	companion object {
		/** The surface every run gets unless a V2 prompt variant is selected. */
		val DEFAULT: ToolSurface = V1

		/** Asserts that [tools] are exactly the tools of [surface] (ADR part 2 §2.3: `assertExactly(tools, version)`). */
		fun assertExactly(
			tools: List<DomainTool>,
			surface: ToolSurface
		) = surface.assertExactly(tools)
	}
}
