/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.CandidateTarget
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.SeparatorKind
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.createType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

/**
 * The planning snapshot carries values only (Issue #1468, #1467 spec §2): every type reachable from
 * the primary-constructor properties of [DispatchLoopSnapshot] is a primitive, a named enum, an
 * immutable `List`/`Set`/`Map` of those, or a `data class` reading in `ports` or a `sim` observation
 * type built of the same. No live object — in particular no [DynamicRailSwitch] — enters it.
 *
 * The walk uses kotlin-reflect over primary-constructor properties, recursing through generic
 * arguments and nullable types. It does not walk declared fields: those include the `$delegate`
 * `Lazy` fields of the [SimulationSnapshot] lookup maps, which derive only from captured lists.
 *
 * Each SP4 facet extends [EXPECTED_READING_TYPES] (#1468 adds [SwitchReading], #1470 adds
 * [ContentionReading]); a facet that adds a reading type without listing it here fails, so the list
 * stays the reviewed inventory.
 *
 * Issue #1469 adds [RouteReading] and [SignalClearanceReading]: route ownership and the
 * signal-to-train view carry names and section ids only, never a `Dynamic*` object or a `Train`.
 *
 * Issue #1470 (Goal 9B SP4.4) adds [ContentionReading]. Its "no `DynamicTrackBlock`" criterion is the
 * violation check: a `DynamicTrackBlock` anywhere in the walk is neither a value leaf nor a reading
 * data class, so it is reported; [aReadingThatHoldsALiveBlockIsRejected] proves it.
 *
 * Limit: a generic sealed subtype is not handled (`createType()` of a generic subtype has no arguments);
 * none is reachable today.
 */
class PlanningSnapshotValueTypeArchitectureTest {
	private data class Walk(
		val reached: MutableSet<KClass<*>> = linkedSetOf(),
		val violations: MutableList<String> = mutableListOf()
	)

	private fun walk(root: KClass<*>): Walk = Walk().also { visitClass(root, root.simpleName.orEmpty(), it) }

	private fun visitClass(
		cls: KClass<*>,
		path: String,
		walk: Walk
	) {
		if (!walk.reached.add(cls)) return
		// A `data object` (Issue #1471, RouteLookup.NoRoute) has no constructor, but any property it declares is walked.
		if (cls.objectInstance != null) {
			cls.memberProperties.forEach { visitType(it.returnType, "$path.${it.name}", walk) }
			return
		}
		val constructor = cls.primaryConstructor
		if (constructor == null) {
			walk.violations += "$path: ${cls.qualifiedName} has no primary constructor"
			return
		}
		val properties = cls.memberProperties.associateBy { it.name }
		for (parameter in constructor.parameters) {
			val property = properties[parameter.name]
			if (property == null) {
				walk.violations += "$path.${parameter.name}: constructor parameter is not a property"
				continue
			}
			visitType(property.returnType, "$path.${parameter.name}", walk)
		}
	}

	private fun visitType(
		type: KType,
		path: String,
		walk: Walk
	) {
		val cls = type.classifier as? KClass<*>
		when {
			cls == null -> {
				walk.violations += "$path: type $type has no class classifier"
			}

			cls in VALUE_CLASSES || cls in ALLOWED_ENUMS -> {
				Unit
			}

			cls in COLLECTION_CLASSES -> {
				type.arguments.forEach { argument ->
					val argumentType = argument.type
					if (argumentType == null) {
						walk.violations += "$path: star projection in $type"
					} else {
						visitType(argumentType, "$path<>", walk)
					}
				}
			}

			cls.isData && cls.java.packageName in READING_PACKAGES -> {
				visitClass(cls, path, walk)
			}

			// A sealed reading (Issue #1471, RouteLookup) is walked through every subtype.
			cls.isSealed && cls.java.packageName in READING_PACKAGES -> {
				cls.sealedSubclasses.forEach { visitType(it.createType(), "$path:${it.simpleName}", walk) }
			}

			else -> {
				walk.violations += "$path: ${cls.qualifiedName} is not a value type"
			}
		}
	}

	@Test
	fun theDispatchLoopSnapshotReachesOnlyValueTypes() {
		val walk = walk(DispatchLoopSnapshot::class)

		assertThat(walk.violations, name = "non-value types in the planning snapshot").isEmpty()
	}

	@Test
	fun theWalkReachesExactlyTheReviewedReadingTypes() {
		val walk = walk(DispatchLoopSnapshot::class)

		assertThat(walk.reached, name = "data classes reachable from DispatchLoopSnapshot")
			.containsExactlyInAnyOrder(*EXPECTED_READING_TYPES.toTypedArray())
	}

	@Test
	fun theSwitchFacetIsPartOfTheSnapshot() {
		assertThat(walk(DispatchLoopSnapshot::class).reached, name = "reachable data classes")
			.contains(SwitchReading::class)
	}

	@Test
	fun theContentionFacetIsPartOfTheSnapshot() {
		assertThat(walk(DispatchLoopSnapshot::class).reached, name = "reachable data classes")
			.contains(ContentionReading::class)
	}

	@Test
	fun theRouteAndSignalClearanceFacetsArePartOfTheSnapshot() {
		val reached = walk(DispatchLoopSnapshot::class).reached

		assertThat(reached, name = "reachable data classes").contains(RouteReading::class)
		assertThat(reached, name = "reachable data classes").contains(SignalClearanceReading::class)
	}

	/** The route table of Issue #1471 holds values only: no `Dynamic*` reference (#1467 §7). */
	@Test
	fun theRouteTableReachesOnlyValueTypes() {
		val walk = walk(RouteTable::class)

		assertThat(walk.violations, name = "non-value types in the route table").isEmpty()
	}

	@Test
	fun theRouteTableWalkReachesExactlyTheReviewedTypes() {
		val walk = walk(RouteTable::class)

		assertThat(walk.reached, name = "classes reachable from RouteTable")
			.containsExactlyInAnyOrder(*EXPECTED_ROUTE_TABLE_TYPES.toTypedArray())
	}

	/** The conflicting-routes view of Issue #1592 holds values only: names, ids, enums and flags. */
	@Test
	fun theConflictingRoutesViewReachesOnlyValueTypes() {
		val walk = walk(ConflictingRoutesView::class)

		assertThat(walk.violations, name = "non-value types in the conflicting-routes view").isEmpty()
	}

	@Test
	fun theConflictingRoutesViewWalkReachesExactlyTheReviewedTypes() {
		val walk = walk(ConflictingRoutesView::class)

		assertThat(walk.reached, name = "classes reachable from ConflictingRoutesView")
			.containsExactlyInAnyOrder(*EXPECTED_CONFLICT_VIEW_TYPES.toTypedArray())
	}

	/** The static train plan of Issue #1644 holds values only (#1467 §2). */
	@Test
	fun theTrainPlanReachesOnlyValueTypes() {
		val walk = walk(TrainPlan::class)

		assertThat(walk.violations, name = "non-value types in the train plan").isEmpty()
		assertThat(walk.reached, name = "classes reachable from TrainPlan")
			.containsExactlyInAnyOrder(TrainPlan::class, PlannedTrainReading::class)
	}

	/** Issue #1644: the train plan is never part of the per-tick snapshot. */
	@Test
	fun theDispatchLoopSnapshotDoesNotReachTheTrainPlan() {
		val reached = walk(DispatchLoopSnapshot::class).reached

		assertThat(reached, name = "reachable data classes").doesNotContain(TrainPlan::class)
		assertThat(reached, name = "reachable data classes").doesNotContain(PlannedTrainReading::class)
	}

	/** The capacity per through route of Issue #1640 holds values only (#1467 §2). */
	@Test
	fun theThroughRouteCapacityReachesOnlyValueTypes() {
		val walk = walk(ThroughRouteCapacity::class)

		assertThat(walk.violations, name = "non-value types in the capacity").isEmpty()
		assertThat(walk.reached, name = "classes reachable from ThroughRouteCapacity").containsExactlyInAnyOrder(
			ThroughRouteCapacity::class,
			StationTrackLength::class,
			RoutePair::class,
			PairCapacity::class
		)
	}

	/** Issue #1640: the capacity per through route is never part of the per-tick snapshot. */
	@Test
	fun theDispatchLoopSnapshotDoesNotReachTheThroughRouteCapacity() {
		val reached = walk(DispatchLoopSnapshot::class).reached

		assertThat(reached, name = "reachable data classes").doesNotContain(ThroughRouteCapacity::class)
		assertThat(reached, name = "reachable data classes").doesNotContain(PairCapacity::class)
	}

	/** Proves the sealed branch walks every subtype: a sealed reading with a live-block subtype. */
	@Test
	fun aSealedReadingWithALiveSubtypeIsRejected() {
		val walk = walk(SealedReadingHolder::class)

		assertThat(walk.violations, name = "violations for a sealed reading with a live subtype").isNotEmpty()
		assertThat(walk.violations.joinToString(), name = "violation text")
			.contains(DynamicTrackBlock::class.qualifiedName.orEmpty())
	}

	/** Proves the walker looks inside a `data object`: one that declares a live-block property. */
	@Test
	fun aDataObjectWithALiveBlockPropertyIsRejected() {
		val walk = walk(ObjectReadingHolder::class)

		assertThat(walk.violations, name = "violations for a data object with a live block").isNotEmpty()
		assertThat(walk.violations.joinToString(), name = "violation text")
			.contains(DynamicTrackBlock::class.qualifiedName.orEmpty())
	}

	/** Proves the walker fails on a live object: a reading that holds a [DynamicRailSwitch]. */
	@Test
	fun aReadingThatHoldsALiveSwitchIsRejected() {
		val walk = walk(LiveSwitchHoldingReading::class)

		assertThat(walk.violations, name = "violations for a live-switch reading").isNotEmpty()
		assertThat(walk.violations.joinToString(), name = "violation text")
			.contains(DynamicRailSwitch::class.qualifiedName.orEmpty())
	}

	/** Proves the walker fails on a live track section: a reading that holds a [DynamicTrackBlock]. */
	@Test
	fun aReadingThatHoldsALiveBlockIsRejected() {
		val walk = walk(LiveBlockHoldingReading::class)

		assertThat(walk.violations, name = "violations for a live-block reading").isNotEmpty()
		assertThat(walk.violations.joinToString(), name = "violation text")
			.contains(DynamicTrackBlock::class.qualifiedName.orEmpty())
	}

	/** Not a real reading: a fixture for [aReadingThatHoldsALiveSwitchIsRejected]. */
	private data class LiveSwitchHoldingReading(
		val name: String,
		val switches: List<DynamicRailSwitch?>
	)

	/** Not a real reading: a fixture for [aReadingThatHoldsALiveBlockIsRejected]. */
	private data class LiveBlockHoldingReading(
		val sectionId: String,
		val block: DynamicTrackBlock?
	)

	/** Not a real reading: a fixture for [aSealedReadingWithALiveSubtypeIsRejected]. */
	private sealed interface SealedReading {
		data class Plain(
			val name: String
		) : SealedReading

		data class LiveBlock(
			val block: DynamicTrackBlock?
		) : SealedReading
	}

	/** Not a real reading: the root that reaches [SealedReading]. */
	private data class SealedReadingHolder(
		val reading: SealedReading
	)

	/** Not a real reading: a fixture for [aDataObjectWithALiveBlockPropertyIsRejected]. */
	private sealed interface ObjectReading {
		data object LiveBlockObject : ObjectReading {
			val block: DynamicTrackBlock? = null
		}
	}

	/** Not a real reading: the root that reaches [ObjectReading]. */
	private data class ObjectReadingHolder(
		val reading: ObjectReading
	)

	private companion object {
		val VALUE_CLASSES: Set<KClass<*>> =
			setOf(String::class, Int::class, Long::class, Double::class, Boolean::class)

		/**
		 * The named enums of spec §2, plus [SeparatorKind]: the existing `sim` observation enum
		 * of [CandidateTarget] (Issue #1152), already a plain value; and [TrainMotionState], the
		 * state of a train-sample reading (Issue #1472); [ConflictType] and [ModelStatus], the enums of the
		 * conflicting-routes view (Issue #1592).
		 */
		val ALLOWED_ENUMS: Set<KClass<*>> =
			setOf(
				Signal::class,
				TrackFacility.State::class,
				RailSwitch.Conf::class,
				SeparatorKind::class,
				TrainMotionState::class,
				ConflictType::class,
				ModelStatus::class,
				PlannedTrainCategory::class // #1644, the category of a train plan row
			)

		val COLLECTION_CLASSES: Set<KClass<*>> = setOf(List::class, Set::class, Map::class)

		val READING_PACKAGES: Set<String> =
			setOf("cz.vutbr.fit.interlockSim.ports", "cz.vutbr.fit.interlockSim.sim")

		val EXPECTED_READING_TYPES: List<KClass<*>> =
			listOf(
				DispatchLoopSnapshot::class,
				QueuedTrainObservation::class,
				BlockInputObservation::class,
				CandidateTarget::class,
				SimulationSnapshot::class,
				SemaphoreReading::class,
				BlockOccupancyReading::class,
				TrainPositionReading::class,
				TimetableReading::class,
				TrainPerceptionReading::class,
				SwitchReading::class, // #1468
				ContentionReading::class, // #1470
				RouteReading::class, // #1469
				SignalClearanceReading::class // #1469
			)

		/** The value types of the route table (Issue #1471); never part of the per-tick snapshot. */
		val EXPECTED_ROUTE_TABLE_TYPES: List<KClass<*>> =
			listOf(
				RouteTable::class,
				RoutePair::class,
				RouteLookup.Found::class,
				RouteLookup.NoRoute::class,
				RouteLookup.BudgetExceeded::class,
				RouteTableEntry::class,
				SectionCost::class,
				SwitchSetting::class
			)

		/** The value types of the conflicting-routes view (Issue #1592); never part of the per-tick snapshot. */
		val EXPECTED_CONFLICT_VIEW_TYPES: List<KClass<*>> =
			listOf(ConflictingRoutesView::class, ConflictingRoutePair::class, SectionCrossing::class, RouteEnds::class)
	}
}
