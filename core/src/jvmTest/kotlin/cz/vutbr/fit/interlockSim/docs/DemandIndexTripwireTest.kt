/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.docs

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThanOrEqualTo
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Tripwire for the demand index of `docs/goal9b-demands/` (Issue #1765).
 *
 * The folder held one demand document per Goal 1B subproject. The index `docs/goal9b-demands/README.md` keeps one
 * table row per demand with exactly one status, so that no demand is lost. The test fails and never fixes.
 *
 * The index has one section per source document:
 * `## [SP1-name.md](link) (7 demands)`, then the table `| Demand | Words | Status | Issue or ruling | Note |`.
 *
 * It fails when a row has no id, a repeated id or an unknown status; when a *delivered* or *moved out* row names no
 * issue or a *not needed* row names no ruling; when the rows of a section differ from the stated count; when a demand
 * document that is still in the folder has more demands than rows; and when a file cites a path of a demand document
 * that is not on disk.
 */
class DemandIndexTripwireTest {
	@TempDir
	lateinit var tmp: File

	@Test
	fun `the demand index of the repository is complete and no file cites a deleted demand document`() {
		val root = findRepositoryRoot()
		assumeTrue(root != null && File(root, "docs").isDirectory, "docs/ is not on disk (Docker test stage)")
		root!!
		val index = File(root, "$FOLDER/README.md")
		assertThat(if (index.isFile) listOf<String>() else listOf("missing $FOLDER/README.md")).isEmpty()

		val sections = parseIndex(index)
		assertThat(sections.size).isGreaterThanOrEqualTo(MIN_DOCUMENTS)
		assertThat(indexProblems(sections) + missingRows(root, sections) + deadCitations(root)).isEmpty()
	}

	@Test
	fun `a bad status, a repeated id, a missing issue, a missing ruling and a wrong count are reported`() {
		write(
			"$FOLDER/README.md",
			"""
			## [SP1-a.md](x) (5 demands)

			| Demand | Words | Status | Issue or ruling | Note |
			|---|---|---|---|---|
			| SP1-1 | one | done | #1 | |
			| SP1-1 | two | delivered | | |
			| SP1-3 | three | moved out | | |
			| SP1-4 | four | not needed | | |
			""".trimIndent()
		)

		val problems = indexProblems(parseIndex(File(tmp, "$FOLDER/README.md")))

		assertThat(problems).hasSize(6)
		assertThat(problems.joinToString("\n")).contains(
			"unknown status",
			"repeated id",
			"SP1-1 is delivered and names no issue",
			"SP1-3 is moved out and names no issue",
			"SP1-4 is not needed and names no ruling",
			"states 5 demands and has 4 rows"
		)
	}

	@Test
	fun `a demand of a present document with no index row is reported`() {
		write(
			"$FOLDER/SP1-a.md",
			"""
			# A

			## Demands for Goal 9B

			1. **One.** text
			2. **Two.** text

			## Other

			- not a demand

			**Goal 9B demand:** three
			""".trimIndent()
		)
		write("$FOLDER/SP2-b.md", "## Demands\n\n### D1 - one\n\n- detail\n\n### D2 - two\n")

		val problems = missingRows(tmp, listOf(Section("SP1-a.md", 2, listOf(row("SP1-1"), row("SP1-2")))))

		assertThat(problems).hasSize(2)
		assertThat(problems[0]).contains("SP1-a.md", "3 demands", "2 index rows")
		assertThat(problems[1]).contains("SP2-b.md", "2 demands", "0 index rows")
	}

	@Test
	fun `a citation of a demand document that is not on disk is reported and a permalink is not`() {
		write("$FOLDER/SP2-b.md", "kept")
		write("core/src/A.kt", "// see $FOLDER/SP1-a.md and $FOLDER/SP2-b.md\n")
		write("docs/page.md", "[old](https://github.com/o/r/blob/abc/$FOLDER/SP1-a.md) [gone](goal9b-demands/SP1-a.md)\n")

		val problems = deadCitations(tmp)

		assertThat(problems).hasSize(2)
		assertThat(problems[0]).contains("core/src/A.kt:1", "SP1-a.md")
		assertThat(problems[1]).contains("docs/page.md:1", "SP1-a.md")
	}

	private fun row(id: String) = Row(id, "words", "delivered", "#1")

	private fun write(
		path: String,
		content: String
	) {
		val file = File(tmp, path)
		file.parentFile.mkdirs()
		file.writeText(content)
	}

	private fun findRepositoryRoot(): File? =
		generateSequence(File("").absoluteFile) { it.parentFile }
			.firstOrNull { File(it, "settings.gradle.kts").isFile }

	private data class Row(
		val id: String,
		val words: String,
		val status: String,
		val home: String
	)

	private data class Section(
		val document: String,
		val stated: Int,
		val rows: List<Row>
	)

	private fun parseIndex(index: File): List<Section> {
		val sections = mutableListOf<Section>()
		var header: MatchResult? = null
		val rows = mutableListOf<Row>()

		fun close() {
			header?.let { sections += Section(it.groupValues[1], it.groupValues[2].toInt(), rows.toList()) }
			rows.clear()
		}
		for (line in index.readLines()) {
			val next = SECTION.find(line)
			if (next != null) {
				close()
				header = next
			} else if (line.startsWith("## ")) {
				close()
				header = null
			} else if (header != null && line.startsWith("|")) {
				val cells =
					line
						.trim()
						.removeSurrounding("|")
						.split("|")
						.map { it.trim() }
				if (cells.size >= 4 && cells[0] != "Demand" && !cells[0].startsWith("---")) {
					rows += Row(cells[0], cells[1], cells[2], cells[3])
				}
			}
		}
		close()
		return sections
	}

	private fun indexProblems(sections: List<Section>): List<String> {
		val problems = mutableListOf<String>()
		val seen = mutableSetOf<String>()
		for (section in sections) {
			if (section.rows.size != section.stated) {
				problems += "${section.document} states ${section.stated} demands and has ${section.rows.size} rows"
			}
			for (row in section.rows) {
				if (row.id.isEmpty()) problems += "${section.document}: a row has no id"
				if (!seen.add(row.id)) problems += "${section.document}: repeated id ${row.id}"
				when (row.status) {
					"delivered", "moved out" -> {
						if (!ISSUE.containsMatchIn(row.home)) problems += "${row.id} is ${row.status} and names no issue"
					}

					"not needed" -> {
						if (row.home.isEmpty()) problems += "${row.id} is not needed and names no ruling"
					}

					else -> {
						problems += "${row.id}: unknown status '${row.status}'"
					}
				}
			}
		}
		return problems
	}

	private fun missingRows(
		root: File,
		sections: List<Section>
	): List<String> {
		val rows = sections.associate { it.document to it.rows.size }
		return File(root, FOLDER)
			.listFiles { file -> file.extension == "md" && file.name != "README.md" }
			.orEmpty()
			.sortedBy { it.name }
			.mapNotNull { document ->
				val demands = countDemands(document.readLines())
				val indexed = rows[document.name] ?: 0
				if (demands > indexed) "${document.name} has $demands demands and $indexed index rows" else null
			}
	}

	/**
	 * The demands of a document: in a section whose `##` heading names demands, each labelled `###` heading (`D1`, `D2`), or each top-level
	 * list item when there is none; anywhere else, each paragraph that starts with a bold "Demand".
	 */
	private fun countDemands(lines: List<String>): Int {
		var total = 0
		var inDemands = false
		var headings = 0
		var items = 0

		fun close() {
			total += if (headings > 0) headings else items
			headings = 0
			items = 0
		}
		for (line in lines) {
			if (line.startsWith("## ")) {
				close()
				inDemands = line.contains("demand", ignoreCase = true)
			} else if (inDemands && LABELLED_HEADING.containsMatchIn(line)) {
				headings++
			} else if (inDemands && LIST_ITEM.containsMatchIn(line)) {
				items++
			} else if (!inDemands && DEMAND_PARAGRAPH.containsMatchIn(line)) {
				total++
			}
		}
		close()
		return total
	}

	private fun deadCitations(root: File): List<String> =
		root
			.walkTopDown()
			.onEnter { it.name !in SKIPPED_DIRECTORIES }
			.filter { it.isFile && it.extension in CITING_EXTENSIONS }
			// The index links the old texts; this test writes paths of documents that do not exist.
			.filter { it.name != "DemandIndexTripwireTest.kt" && it != File(root, "$FOLDER/README.md") }
			// Removed with the goal-document PR of Issue #1764 (owner ruling R88: it is the last PR).
			.filter { it != File(root, "LONG_TERM_GOALS.md") }
			.sortedBy { it.path }
			.flatMap { file ->
				file.readLines().withIndex().flatMap { (number, line) ->
					CITATION
						.findAll(line.replace(PERMALINK, ""))
						.map { it.groupValues[1] }
						.filter { !File(root, "$FOLDER/$it").isFile }
						.map { "${file.relativeTo(root).invariantSeparatorsPath}:${number + 1}: cites deleted $it" }
						.toList()
				}
			}.toList()

	private companion object {
		const val FOLDER = "docs/goal9b-demands"

		/** The index must hold at least this many source documents, or it is not the index of the folder. */
		const val MIN_DOCUMENTS = 22

		val SKIPPED_DIRECTORIES =
			setOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")
		val CITING_EXTENSIONS = setOf("kt", "kts", "md", "xml", "yml", "yaml", "properties", "sh")
		val SECTION = Regex("""^## \[([^\]]+\.md)]\([^)]*\) \((\d+) demands?\)""")
		val ISSUE = Regex("""#\d+""")
		val LABELLED_HEADING = Regex("""^### [A-Z]\d+\b""")
		val LIST_ITEM = Regex("""^(- |\d+\. )""")
		val DEMAND_PARAGRAPH = Regex("""^\*\*(Goal 9B )?[Dd]emand""")
		val CITATION = Regex("""goal9b-demands/(SP[0-9][0-9A-Za-z.\-]*\.md)""")
		val PERMALINK = Regex("""https://\S+?/blob/\S+?goal9b-demands/SP[0-9A-Za-z.\-]*\.md""")
	}
}
