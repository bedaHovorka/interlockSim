package cz.vutbr.fit.interlockSim.xml

import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.NodeNameCheck
import cz.vutbr.fit.interlockSim.context.RailwayNetGrid
import cz.vutbr.fit.interlockSim.objects.cells.CellUtilities
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell.Segment
import cz.vutbr.fit.interlockSim.objects.core.Cell.SpatialType
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.util.readTextFile
import io.github.oshai.kotlinlogging.KotlinLogging
import nl.adaptivity.xmlutil.EventType
import nl.adaptivity.xmlutil.XmlReader
import nl.adaptivity.xmlutil.xmlStreaming

private val logger = KotlinLogging.logger {}

/**
 * KMP XML parser that replicates [XMLContextFactory] SAX handler logic using
 * xmlutil's [XmlReader] streaming API.
 *
 * Parses railway network XML (conforming to data.xsd) into a [DefaultEditingContext],
 * identically to the existing JVM SAX parser.
 *
 * A `RailSemaphore` without a `name` attribute gets the [GeneratedSemaphoreName] of its grid
 * position, so a dispatcher can address it (Issue #1273); a `RailSwitch` without one gets
 * [GeneratedElementName.switchAt] its position (Issue #1473). One WARN line per load reports how
 * many elements were named this way.
 *
 * @since 2026-03 (KMP Task 2c)
 */
class XmlContextReader {
	companion object {
		private const val ROOT_ELEMENT_NAME = "net"
		private const val ATR_ORIENT_NAME = "orientation"
		private const val ATR_LENGTH = "length"
		private const val ATR_MAX_SPEED = "maxSpeed"

		private const val X = "X"
		private const val Y = "Y"
		private const val FROM = "from"
		private const val TO = "to"
		private const val NAME = "name"

		private const val MIN_INOUT_ELEMENTS = 1
		private const val MAX_NAME_LENGTH = 50
		private val NAME_PATTERN = Regex("[a-zA-Z0-9_-]+")

		/** The smallest grid side. A grid side below this has no cells to place. */
		private const val MIN_GRID_DIMENSION = 1

		/**
		 * The largest grid, as width times height (Issue #2001). A layout above this is rejected.
		 * The grid build cost grows with the square of a row length (in Array2DMap, tracked by Issue
		 * #2020), so a measured run set this where the worst case (one row this long) still builds in
		 * about two seconds. The largest real layout is 10,000 cells. Raise this once #2020 is fixed.
		 */
		private const val MAX_GRID_CELLS = 100_000L

		private const val ENTITY_DECLARATION = "<!ENTITY"
		private const val DOCTYPE_DECLARATION = "<!DOCTYPE"
		private const val EXTERNAL_ID_SYSTEM = "SYSTEM"
		private const val EXTERNAL_ID_PUBLIC = "PUBLIC"
	}

	/**
	 * Parse an XML file into a [DefaultEditingContext].
	 *
	 * Reads the file using [readTextFile] (platform-agnostic file I/O),
	 * then delegates to [parse].
	 *
	 * @param path Path to the XML file (absolute or relative)
	 * @param skipStructuralValidation if true, skip InOut count validation
	 * @return parsed DefaultEditingContext
	 * @throws IllegalStateException if the file cannot be opened or read
	 * @throws IllegalArgumentException on name validation errors
	 * @throws IllegalStateException on parse or structural validation errors
	 */
	fun parseFile(
		path: String,
		skipStructuralValidation: Boolean = false
	): DefaultEditingContext = parse(readTextFile(path), skipStructuralValidation)

	/**
	 * Parse XML string into a [DefaultEditingContext].
	 *
	 * @param xmlContent the XML string
	 * @param skipStructuralValidation if true, skip InOut count validation
	 * @return parsed DefaultEditingContext
	 * @throws IllegalArgumentException on name validation errors
	 * @throws IllegalStateException on parse or structural validation errors
	 */
	fun parse(
		xmlContent: String,
		skipStructuralValidation: Boolean = false
	): DefaultEditingContext {
		rejectUnsafeDoctype(xmlContent)
		val reader = xmlStreaming.newReader(xmlContent)
		var editingContext: DefaultEditingContext? = null
		var netElementDepth = 0
		val generatedNames = mutableMapOf<Point, String>()

		try {
			while (reader.hasNext()) {
				when (reader.next()) {
					EventType.START_ELEMENT -> {
						val localName = reader.localName
						val attrs = readAttributes(reader)

						val pair = processStartElement(localName, netElementDepth, attrs, editingContext, generatedNames)
						editingContext = pair.first
						netElementDepth = pair.second
					}

					EventType.END_ELEMENT -> {
						if (reader.localName == ROOT_ELEMENT_NAME) {
							netElementDepth--
						}
					}

					else -> {
						// Ignore other events
					}
				}
			}
		} catch (e: Exception) {
			editingContext?.close()
			throw e
		} finally {
			reader.close()
		}

		val ctx = checkNotNull(editingContext) { "Context not initialized — no <net> element found" }

		checkGeneratedNames(ctx, generatedNames)

		if (!skipStructuralValidation) {
			val inOutsCount = ctx.getInOuts().size
			if (inOutsCount < MIN_INOUT_ELEMENTS) {
				ctx.close()
				error(
					"Railway network must have at least $MIN_INOUT_ELEMENTS InOut elements " +
						"(entry and exit points). Found: $inOutsCount"
				)
			}
		}

		return ctx
	}

	private fun processStartElement(
		localName: String,
		netElementDepth: Int,
		attrs: Map<String, String>,
		editingContext: DefaultEditingContext?,
		generatedNames: MutableMap<Point, String>
	): Pair<DefaultEditingContext?, Int> {
		var netElementDepth1 = netElementDepth
		var editingContext1 = editingContext
		when (localName) {
			ROOT_ELEMENT_NAME -> {
				netElementDepth1++
				check(netElementDepth1 <= 1) {
					"Nested net elements are not allowed"
				}
				val cols = requireInt(attrs, X)
				val rows = requireInt(attrs, Y)
				requireGridWithinLimit(cols, rows)
				val ctx = DefaultEditingContext(cols, rows)
				attrs["currentMaxSpeed"]?.let { ctx.currentMaxSpeed = requireDouble(attrs, "currentMaxSpeed") }
				attrs["currentTrackLength"]?.let { ctx.currentTrackLength = requireDouble(attrs, "currentTrackLength") }
				attrs["currentNameString"]?.let { ctx.currentNameString = it }
				editingContext1 = ctx
			}

			"InOut" -> {
				val ctx = requireContext(editingContext1)
				putNodeCell(ctx, attrs, parseInOut(attrs))
			}

			"RailSemaphore" -> {
				val ctx = requireContext(editingContext1)
				val position = parsePoint(attrs, prefix = null)
				ctx.putCell(position, parseRailSemaphore(attrs, position, generatedNames))
			}

			"RailSwitch" -> {
				val ctx = requireContext(editingContext1)
				val position = parsePoint(attrs, prefix = null)
				ctx.putCell(position, parseRailSwitch(attrs, position, generatedNames))
			}

			"SimpleTrackBlock" -> {
				val ctx = requireContext(editingContext1)
				parseAndInsertTrackBlock(ctx, attrs)
			}

			else -> {
				error("Unrecognized XML element <$localName> — possible typo in the XML file")
			}
		}
		return Pair(editingContext1, netElementDepth1)
	}

	// --- Element helpers ---

	private fun putNodeCell(
		ctx: DefaultEditingContext,
		attrs: Map<String, String>,
		node: NodeCell
	) {
		val key = parsePoint(attrs, prefix = null)
		ctx.putCell(key, node)
	}

	// --- Element parsers ---

	private fun parseInOut(attrs: Map<String, String>): InOut {
		val spatialType = requireEnum<SpatialType>(attrs, "SpatialType")
		val orientation = attrs[ATR_ORIENT_NAME]?.toBoolean() ?: false
		val name = requireAttr(attrs, NAME)
		return InOut(name, orientation, spatialType)
	}

	/**
	 * A semaphore without a `name` attribute is named [GeneratedSemaphoreName.at] its [position]
	 * and recorded in [generatedNames] for the clash check and the load's WARN line (Issue #1273).
	 */
	private fun parseRailSemaphore(
		attrs: Map<String, String>,
		position: Point,
		generatedNames: MutableMap<Point, String>
	): RailSemaphore {
		val spatialType = requireEnum<SpatialType>(attrs, "SpatialType")
		val orientation = attrs[ATR_ORIENT_NAME]?.toBoolean() ?: false
		val name =
			parseOptionalName(attrs)
				?: GeneratedSemaphoreName.at(position).also { generatedNames[position] = it }
		return RailSemaphore(name, orientation, spatialType)
	}

	/**
	 * Fails the load (closing [ctx]) when a generated name collides with an explicit one, else
	 * WARNs how many semaphores and switches were auto-named.
	 */
	private fun checkGeneratedNames(
		ctx: DefaultEditingContext,
		generatedNames: Map<Point, String>
	) {
		try {
			// The one NodeCell-wide check a context built in code also runs (Issue #1534).
			NodeNameCheck.requireGeneratedNamesUnique(ctx.getRailWayNetGrid(), generatedNames, NodeNameCheck.XML_FIX)
		} catch (e: IllegalArgumentException) {
			ctx.close()
			throw e
		}
		if (generatedNames.isNotEmpty()) {
			val grid: RailwayNetGrid<*> = ctx.getRailWayNetGrid()
			val switches = generatedNames.keys.count { grid[it] is RailSwitch }
			val semaphores = generatedNames.size - switches
			logger.warn {
				"Auto-named $semaphores unnamed RailSemaphore element(s) (${GeneratedSemaphoreName.PATTERN}) and " +
					"$switches unnamed RailSwitch element(s) (${GeneratedElementName.SWITCH_PATTERN}) by grid position; " +
					"add a name attribute in the XML to choose the name"
			}
		}
	}

	/**
	 * A switch without a `name` attribute is named [GeneratedElementName.switchAt] its [position]
	 * and recorded in [generatedNames] for the clash check and the load's WARN line (Issue #1473).
	 */
	private fun parseRailSwitch(
		attrs: Map<String, String>,
		position: Point,
		generatedNames: MutableMap<Point, String>
	): RailSwitch {
		val spatialType = requireEnum<SpatialType>(attrs, "SpatialType")
		val type = requireEnum<RailSwitch.Type>(attrs, "Type")
		val name =
			parseOptionalName(attrs)
				?: GeneratedElementName.switchAt(position).also { generatedNames[position] = it }
		return RailSwitch(name, spatialType, type)
	}

	private fun parseAndInsertTrackBlock(
		ctx: DefaultEditingContext,
		attrs: Map<String, String>
	) {
		val from = parsePoint(attrs, FROM)
		val to = parsePoint(attrs, TO)
		check(from != to) { "from and to points must be different" }

		val grid = ctx.getRailWayNetGrid()
		val fromCell =
			grid[from]
				?: error("Cell at 'from' position $from not found")
		val toCell =
			grid[to]
				?: error("Cell at 'to' position $to not found")
		val fromNode = CellUtilities.assertNodeCell(fromCell)
		val toNode = CellUtilities.assertNodeCell(toCell)

		val segmentFrom = requireEnum<Segment>(attrs, FROM + "Segment")
		val segmentTo = requireEnum<Segment>(attrs, TO + "Segment")

		val maxSpeed1 = requireDouble(attrs, ATR_MAX_SPEED + FROM)
		val maxSpeed2 = requireDouble(attrs, ATR_MAX_SPEED + TO)
		val length = requireDouble(attrs, ATR_LENGTH)
		val trackBlock = SimpleTrackBlock(fromNode, toNode, length, maxSpeed1, maxSpeed2)

		val result = ctx.hardJoin(segmentFrom, segmentTo, from, to, trackBlock)
		check(result) { "Track block was not inserted between $from and $to" }
	}

	// --- Input safety ---

	/**
	 * Reject a layout whose grid is empty or far too large (Issue #2001).
	 *
	 * A side below [MIN_GRID_DIMENSION] has no cells, and a grid above [MAX_GRID_CELLS] cells
	 * takes too long to read and too much memory to build. The product is computed as [Long] so a
	 * large width times a large height cannot overflow and pass the check.
	 */
	private fun requireGridWithinLimit(
		cols: Int,
		rows: Int
	) {
		if (cols < MIN_GRID_DIMENSION || rows < MIN_GRID_DIMENSION) {
			error("Grid width and height must each be at least $MIN_GRID_DIMENSION (got ${cols}x$rows)")
		}
		val cells = cols.toLong() * rows.toLong()
		if (cells > MAX_GRID_CELLS) {
			error("Grid too large: ${cols}x$rows = $cells cells, the limit is $MAX_GRID_CELLS")
		}
	}

	/**
	 * Reject a layout that declares an XML entity or names an external DTD (Issue #2001).
	 *
	 * A normal layout needs neither. An entity declaration can expand without bound (a so-called
	 * entity bomb) or read an outside resource, and an external DTD can read an outside resource. A
	 * plain `<!DOCTYPE net>` with no external part and no entities stays allowed, because the writer
	 * and the old Java version emit it.
	 *
	 * The check is a coarse text scan, on purpose. It rejects the token even inside a comment or a
	 * CDATA section. A machine-written layout never puts these tokens there, and the JVM schema
	 * validator blocks the same outside read in parallel, so a coarse scan is safe and simple. The
	 * scan looks at every `<!DOCTYPE`, not only the first, so a comment that holds one cannot hide a
	 * later external one.
	 *
	 * A caller that validates against the schema first must call this before the validation, else the
	 * user sees the validator's message and not this one.
	 */
	internal fun rejectUnsafeDoctype(xmlContent: String) {
		if (xmlContent.contains(ENTITY_DECLARATION)) {
			error("Entity declarations are not allowed in a layout file")
		}
		var searchFrom = 0
		while (true) {
			val doctypeStart = xmlContent.indexOf(DOCTYPE_DECLARATION, searchFrom)
			if (doctypeStart < 0) {
				break
			}
			val closing = xmlContent.indexOf('>', doctypeStart)
			val declarationEnd = if (closing >= 0) closing else xmlContent.length
			val declaration = xmlContent.substring(doctypeStart, declarationEnd)
			if (declaration.contains(EXTERNAL_ID_SYSTEM) || declaration.contains(EXTERNAL_ID_PUBLIC)) {
				error("An external DTD is not allowed in a layout file")
			}
			// Continue after this span: a token inside it was checked with it. This keeps the scan linear.
			searchFrom = declarationEnd
		}
	}

	// --- Attribute helpers ---

	/**
	 * Read all attributes from the current element into a map.
	 */
	private fun readAttributes(reader: XmlReader): Map<String, String> {
		val map = mutableMapOf<String, String>()
		for (i in 0 until reader.attributeCount) {
			val name = reader.getAttributeLocalName(i)
			val value = reader.getAttributeValue(i)
			map[name] = value
		}
		return map
	}

	private fun requireContext(ctx: DefaultEditingContext?): DefaultEditingContext =
		checkNotNull(ctx) { "Context not initialized — element found before <net>" }

	private fun requireAttr(
		attrs: Map<String, String>,
		name: String
	): String = attrs[name] ?: error("Missing required attribute: $name")

	private fun requireInt(
		attrs: Map<String, String>,
		name: String
	): Int {
		val value = requireAttr(attrs, name)
		return value.toIntOrNull()
			?: error("Invalid integer value for attribute '$name': $value")
	}

	private fun requireDouble(
		attrs: Map<String, String>,
		name: String
	): Double {
		val value = requireAttr(attrs, name)
		return value.toDoubleOrNull()
			?: error("Invalid double value for attribute '$name': $value")
	}

	private inline fun <reified E : Enum<E>> requireEnum(
		attrs: Map<String, String>,
		attrName: String
	): E {
		val value = requireAttr(attrs, attrName)
		return try {
			enumValueOf<E>(value)
		} catch (e: IllegalArgumentException) {
			error("Invalid ${E::class.simpleName} value for attribute '$attrName': $value")
		}
	}

	private fun parsePoint(
		attrs: Map<String, String>,
		prefix: String?
	): Point {
		val xAttr = if (prefix == null) X else prefix + X
		val yAttr = if (prefix == null) Y else prefix + Y
		val x = requireInt(attrs, xAttr)
		val y = requireInt(attrs, yAttr)
		return Point(x, y)
	}

	/**
	 * Parse optional name attribute with validation (same rules as [XMLContextFactory]).
	 */
	private fun parseOptionalName(attrs: Map<String, String>): String? {
		val name = attrs[NAME]
		if (name.isNullOrEmpty()) return null
		require(name.length <= MAX_NAME_LENGTH) {
			"Element name too long (max $MAX_NAME_LENGTH characters): $name"
		}
		require(name.matches(NAME_PATTERN)) {
			"Element name contains invalid characters (allowed: alphanumeric, -, _): $name"
		}
		return name
	}
}
