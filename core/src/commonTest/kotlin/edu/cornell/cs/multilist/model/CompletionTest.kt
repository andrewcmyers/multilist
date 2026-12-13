package edu.cornell.cs.multilist.model

import kotlin.test.Test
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

    @Test
    fun completingSharedOneShotListKeepsItsChildrenReachable() {
        val root = Item()
        val first = Item("First", root)
        val second = Item("Second", root)
        val shared = Item("Shared one-shot list", first)
        second.addKid(shared)
        shared.setRemoveOnFulfill(true)
        val nested = Item("Nested list", shared)
        val task = Item("Task", nested)
        val position = Position(Model(root))

        // Follow the link that completion will remove first.
        val removedFrom = shared.parents().iterator().next()
        val retainedUnder = if (removedFrom === first) second else first
        position.moveDownTo(removedFrom)
        position.moveDownTo(shared)
        position.moveDownTo(nested)
        position.setCompleted(task, false, now)

        assertTrue(position.setCompleted(task, true, now))
        assertTrue(task.isComplete() && nested.isComplete() && shared.isComplete())
        assertTrue(!removedFrom.hasKid(shared) && retainedUnder.hasKid(shared))
        assertTrue(shared.hasKid(nested) && nested.hasKid(task))
        assertTrue(removedFrom.invariant() && retainedUnder.invariant() && shared.invariant())
        assertSame(removedFrom, position.current(), "View should return to the last reachable list")
        assertTrue(position.invariant())
    }
}
