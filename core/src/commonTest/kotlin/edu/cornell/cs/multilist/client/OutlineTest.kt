package edu.cornell.cs.multilist.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutlineTest {
    /** Return an app started from [saved], or with no lists, with sessions in memory. */
    private fun newApp(saved: String? = null): MultiListApp {
        val sessions = HashMap<String, Pair<String, String>>()
        return MultiListApp(
            saved, { sessions[it]?.first }, { sessions[it]?.second },
            { origin, token, email -> sessions[origin] = token to email }, { sessions.remove(it) },
        )
    }

    private fun MultiListApp.row(name: String): Row = view().rows.first { it.name == name }

    private fun MultiListApp.openNamed(name: String) {
        assertTrue(open(row(name).id).ok)
    }

    private fun MultiListApp.add(vararg names: String) {
        for (name in names) assertTrue(newItem(false, name).ok)
    }

    /** Return the rows of the current view as indented names, with "*" after a repeated item. */
    private fun MultiListApp.outline(): List<String> =
        view().rows.map { "  ".repeat(it.depth) + it.names.joinToString(" : ") + if (it.repeated) "*" else "" }

    /**
     * A list that shows subitems shows every descendant indented under its list, in display order,
     * once: a later appearance of an item with children shows it without them. Rows act on their
     * own items and lists, and each list remembers the setting on this device.
     */
    @Test
    fun showSubitems() {
        val app = newApp()
        app.add("Trip")
        app.openNamed("Trip")
        app.add("Packing", "Before leaving")
        app.openNamed("Packing")
        app.add("Electronics", "Socks")
        app.openNamed("Electronics")
        app.add("Cable", "Adapter")
        app.up()
        assertTrue(app.toggleSelected(app.row("Electronics").key).ok)
        app.up()
        app.openNamed("Before leaving")
        assertTrue(app.paste().ok)
        assertTrue(app.clearSelection().ok)
        app.add("Water the plants")
        app.up()

        assertFalse(app.view().showSubitems)
        assertEquals(listOf("Packing", "Before leaving"), app.outline())
        assertTrue(app.toggleShowSubitems().ok)
        assertTrue(app.view().showSubitems)
        assertEquals(
            listOf("Packing", "  Electronics", "    Cable", "    Adapter", "  Socks", "Before leaving", "  Electronics*", "  Water the plants"),
            app.outline(),
        )
        val cable = app.row("Cable")
        val packing = app.row("Packing")
        val electronics = app.row("Electronics")
        assertEquals(listOf(packing.id, electronics.id, cable.id).joinToString("/"), cable.key)
        assertEquals(packing.id, packing.key)
        val rows = app.view().rows
        assertEquals(rows.size, rows.map { it.key }.toSet().size, "Every row has its own key, even an item shown twice.")

        // Checking off an indented item completes it, and its lists that are then complete.
        assertTrue(app.tap(cable.key).ok)
        assertTrue(app.row("Cable").completed && !app.row("Electronics").completed)
        assertTrue(app.tap(app.row("Adapter").key).ok)
        assertTrue(app.row("Adapter").completed && app.row("Electronics").completed)
        assertEquals("Trip", app.view().title.substringBefore("→"))

        // Hiding completed items hides them, and what is under them, at every level.
        assertTrue(app.toggleShowCompleted().ok)
        assertEquals(listOf("Packing : Socks", "Before leaving : Water the plants"), app.outline(),
            "Each list has one item left to show, which shares its row.")
        assertTrue(app.toggleShowCompleted().ok)

        // Removing an indented row removes it from its own list, and the view stays.
        assertTrue(app.remove(app.row("Water the plants").key, false).ok)
        assertEquals(listOf("Packing", "  Electronics", "    Cable", "    Adapter", "  Socks", "Before leaving : Electronics*"), app.outline(),
            "Before leaving now has only one child, which shares its row.")

        // Opening an indented row shows its item; that list does not show subitems.
        assertTrue(app.open(app.row("Cable").key).ok)
        assertEquals("Cable", app.view().title.substringBefore("→"))
        app.up()
        assertEquals("Electronics", app.view().title.substringBefore("→"))
        assertFalse(app.view().showSubitems)
        app.up()
        app.up()

        // Editing an indented row's name in place shows its list first.
        assertTrue(app.startEditing(app.row("Socks").key).ok)
        assertEquals("Packing", app.view().title.substringBefore("→"))
        assertTrue(app.row("Socks").editing)
        assertTrue(app.finishEditing("Wool socks").ok)
        app.up()
        assertTrue(app.outline().contains("  Wool socks"))

        // The setting is kept on this device with the lists.
        val restored = newApp(app.save())
        restored.openNamed("Trip")
        assertTrue(restored.view().showSubitems)
        assertEquals(6, restored.view().rows.size)
        restored.openNamed("Packing")
        assertFalse(restored.view().showSubitems)
    }

    /**
     * In an outline, an item with only one child shown shares its row with it, and so on down a
     * chain of only children. The row's check box acts on its last item, which
     * decides the row's completion, and its arrow and other actions on its first.
     */
    @Test
    fun mergeOnlyChildren() {
        val app = newApp()
        app.add("Errands")
        app.openNamed("Errands")
        app.add("Post office", "Bank")
        app.openNamed("Post office")
        app.add("Stamps")
        app.openNamed("Stamps")
        app.add("Forever stamps")
        assertTrue(app.newAnnotation("owner: agent-1").ok)
        app.up()
        app.up()
        app.openNamed("Bank")
        app.add("Deposit", "Withdraw")
        app.up()

        assertEquals(listOf("Post office", "Bank"), app.outline(), "Collapsed, every child has its own row.")
        assertTrue(app.toggleShowSubitems().ok)
        assertEquals(listOf("Post office : Stamps : Forever stamps", "Bank", "  Deposit", "  Withdraw"), app.outline())
        val chain = app.view().rows[0]
        assertEquals("Post office", chain.name)
        assertEquals(chain.id, chain.key)
        assertTrue(chain.tapKey.startsWith(chain.key + "/") && chain.tapKey.count { it == '/' } == 2)

        // The check box checks off the last item, and the whole chain with it.
        assertTrue(app.tap(chain.tapKey).ok)
        assertEquals("Errands", app.view().title.substringBefore("→"))
        assertTrue(app.view().rows[0].completed)
        app.up()
        assertFalse(app.view().rows.single().completed, "The bank's items are still open.")
        app.openNamed("Errands")

        // With completed items hidden, an item with one child left to show shares its row with it.
        app.openNamed("Bank")
        assertTrue(app.tap(app.row("Deposit").key).ok)
        app.up()
        assertEquals(listOf("Post office : Stamps : Forever stamps", "Bank", "  Deposit", "  Withdraw"), app.outline())
        assertTrue(app.toggleShowCompleted().ok)
        assertEquals(listOf("Bank : Withdraw"), app.outline())
        assertTrue(app.tap(app.view().rows[0].tapKey).ok)
        assertTrue(app.view().rows.isEmpty(), "Checking off Withdraw completed the bank, which is hidden too.")
        assertTrue(app.toggleShowCompleted().ok)
        assertEquals(listOf("Post office : Stamps : Forever stamps", "Bank", "  Deposit", "  Withdraw"), app.outline())

        // The arrow opens the first item, the one in the list shown, and selecting selects it.
        assertTrue(app.open(app.view().rows[0].key).ok)
        assertEquals("Post office", app.view().title.substringBefore("→"))
        app.up()
        assertTrue(app.toggleSelected(app.view().rows[0].key).ok)
        assertTrue(app.view().rows[0].selected)
        assertEquals("1 item", app.view().selection)
    }
}
