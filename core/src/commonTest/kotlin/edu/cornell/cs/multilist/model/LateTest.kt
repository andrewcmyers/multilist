package edu.cornell.cs.multilist.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LateTest {
    private val day = 24L * 60 * 60 * 1000
    private val now: ItemDate = MilliDate(100 * day)
    private val yesterday: ItemDate = MilliDate(99 * day)
    private val tomorrow: ItemDate = MilliDate(101 * day)

    /** Return a new incomplete item named [name] under [parent], due on [due] if it is not null. */
    private fun item(name: String, parent: Item, due: ItemDate? = null): Item {
        val item = Item(name, parent)
        item.setCompleted(false, now)
        item.setDueDate(due)
        return item
    }

    /** An incomplete item is late when it, or an incomplete descendant, is past due. */
    @Test
    fun lateItemsAndTheirAncestors() {
        val root = Item()
        val position = Position(Model(root))
        val errands = item("Errands", root)
        val groceries = item("Groceries", errands, tomorrow)
        val milk = item("Milk", groceries, yesterday)
        val bread = item("Bread", groceries)
        val later = item("Later", root, tomorrow)

        assertTrue(position.isLate(milk, now))
        assertFalse(position.isLate(bread, now), "An item with no due date and no children is not late.")
        assertTrue(position.isLate(groceries, now), "A late child makes its parent late, though the parent is due later.")
        assertTrue(position.isLate(errands, now), "Lateness shows on every incomplete ancestor.")
        assertFalse(position.isLate(later, now))

        milk.setCompleted(true, now)
        assertFalse(position.isLate(milk, now), "A completed item is not late.")
        assertFalse(position.isLate(groceries, now), "A completed descendant does not make its ancestors late.")
        assertFalse(position.isLate(errands, now))

        groceries.setDueDate(yesterday)
        assertTrue(position.isLate(groceries, now))
        assertTrue(position.isLate(errands, now))
        bread.setCompleted(true, now)
        assertFalse(position.isLate(groceries, now), "Completing every child completes the parent, which is then not late.")
    }
}
