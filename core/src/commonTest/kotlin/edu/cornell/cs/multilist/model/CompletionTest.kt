package edu.cornell.cs.multilist.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CompletionTest {
    private val now: ItemDate = MilliDate(0)

    @Test
    fun completingSharedOneShotRemovesItFromBothParents() {
        val root = Item()
        val first = Item("First", root)
        val second = Item("Second", root)
        val position = Position(Model(root))

        position.moveDownTo(first)
        val shared = position.createKid()
        shared.setRemoveOnFulfill(true)
        position.extendCopy(shared)
        position.moveUp()
        position.moveDownTo(second)
        position.doCopy()
        position.stopCopying()
        position.setCompleted(shared, false, now)
        assertTrue(!first.isComplete() && !second.isComplete())

        assertTrue(position.setCompleted(shared, true, now))
        assertTrue(shared.isComplete())
        assertTrue(!first.hasKid(shared) && !second.hasKid(shared))
        assertTrue(!shared.parents().iterator().hasNext())
        assertTrue(first.isComplete() && second.isComplete())
        assertTrue(first.invariant() && second.invariant() && shared.invariant())
    }

    /**
     * Completing the last open item in a one-shot list in two lists removes the list from both,
     * with the items that were only in it, and the view returns to a list that remains.
     */
    @Test
    fun completingAOneShotListRemovesItWithItsOwnItems() {
        val root = Item()
        val first = Item("First", root)
        val second = Item("Second", root)
        val shared = Item("One-shot list in two lists", first)
        second.addKid(shared)
        shared.setRemoveOnFulfill(true)
        val nested = Item("Nested list", shared)
        val task = Item("Task", nested)
        val position = Position(Model(root))

        position.moveDownTo(first)
        position.moveDownTo(shared)
        position.moveDownTo(nested)
        position.setCompleted(task, false, now)

        assertTrue(position.setCompleted(task, true, now))
        assertTrue(task.isComplete() && nested.isComplete())
        assertTrue(!first.hasKid(shared) && !second.hasKid(shared))
        assertFalse(root.reachableItems().contains(nested), "The items only in the one-shot list go with it.")
        assertTrue(first.invariant() && second.invariant() && shared.invariant())
        assertSame(first, position.current(), "View should return to the last reachable list")
        assertTrue(position.invariant())
    }

    /** A one-shot whose permanent items are all complete is removed; those also in another list stay there. */
    @Test
    fun completingAOneShotKeepsItsItemsThatAreElsewhere() {
        val root = Item()
        val packing = Item("Packing list", root)
        val trip = Item("Trip prep", root)
        trip.setRemoveOnFulfill(true)
        val toothbrush = Item("Toothbrush", packing)
        trip.addKid(toothbrush)
        val tickets = Item("Print tickets", trip)
        val position = Position(Model(root))
        position.setCompleted(toothbrush, false, now)
        position.setCompleted(tickets, false, now)
        position.moveDownTo(trip)

        assertFalse(position.setCompleted(tickets, true, now), "An item remains open, so nothing is removed.")
        assertTrue(position.setCompleted(toothbrush, true, now))
        assertFalse(root.hasKid(trip), "The completed one-shot is removed.")
        assertTrue(packing.hasKid(toothbrush) && toothbrush.isComplete(), "Its item in another list stays there.")
        assertFalse(root.reachableItems().contains(tickets), "Its item only there goes with it.")
        assertSame(root, position.current())
        assertTrue(root.invariant() && packing.invariant() && position.invariant())
    }
}
