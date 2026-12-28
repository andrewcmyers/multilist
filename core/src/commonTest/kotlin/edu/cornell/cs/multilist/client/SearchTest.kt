package edu.cornell.cs.multilist.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SearchTest {
    /** Return an app with no saved state and sessions in memory. */
    private fun newApp(): MultiListApp {
        val sessions = HashMap<String, Pair<String, String>>()
        return MultiListApp(
            null, { sessions[it]?.first }, { sessions[it]?.second },
            { origin, token, email -> sessions[origin] = token to email }, { sessions.remove(it) },
        )
    }

    /** Open the child of the current item named [name]. */
    private fun MultiListApp.openNamed(name: String) {
        assertTrue(open(view().rows.first { it.name == name }.id).ok)
    }

    /** Add children named [names] to the current item. */
    private fun MultiListApp.add(vararg names: String) {
        for (name in names) assertTrue(newItem(false, name).ok)
    }

    /**
     * Search counts each item whose name contains the text once, in any case. Go shows the list of
     * the first match in outline order, even a completed one in a list that hides completed items,
     * and Select selects every match.
     */
    @Test
    fun findItemsByName() {
        val app = newApp()
        app.add("Trip", "Groceries")
        app.openNamed("Trip")
        app.add("Packing", "Before leaving")
        app.openNamed("Packing")
        app.add("Phone charger", "Socks")
        app.up()
        app.openNamed("Before leaving")
        app.add("Charge the car")
        app.up()
        app.up()
        app.openNamed("Groceries")
        app.add("Charcoal")
        app.up()

        assertEquals(0, app.searchCount("   "))
        assertEquals(3, app.searchCount("CHAR"))
        assertEquals(1, app.searchCount("charger"))
        assertEquals(0, app.searchCount("tent"))
        assertFalse(app.goToMatch("tent").ok)

        // The charger is also in Before leaving, but is counted once.
        app.openNamed("Trip")
        app.openNamed("Packing")
        assertTrue(app.toggleSelected(app.view().rows.first { it.name == "Phone charger" }.id).ok)
        app.up()
        app.openNamed("Before leaving")
        assertTrue(app.paste().ok)
        assertTrue(app.clearSelection().ok)
        assertEquals(3, app.searchCount("char"))

        // The first match in outline order is in Trip > Packing, which hides completed items, but
        // shows the found one.
        val charger = app.view().rows.first { it.name == "Phone charger" }
        assertTrue(app.tap(charger.id).ok)
        app.up()
        app.openNamed("Packing")
        assertTrue(app.toggleShowCompleted().ok)
        assertTrue(app.view().rows.none { it.name == "Phone charger" })
        app.up()
        app.up()
        assertTrue(app.goToMatch("char").ok)
        var view = app.view()
        assertTrue(view.title.startsWith("Packing"), view.title)
        val found = view.rows.single { it.found }
        assertEquals("Phone charger", found.name)
        assertTrue(found.completed)

        // The found item shows only until the view moves.
        app.openNamed("Socks")
        app.up()
        assertTrue(app.view().rows.none { it.found })

        // Going to it again shows it again.
        assertTrue(app.goToMatch("phone").ok)
        assertNotNull(app.view().rows.singleOrNull { it.found && it.name == "Phone charger" })

        // While a match is shown, Go shows the next, and after the last, the first again. The
        // phone charger, shown now, is the first match for "char" as well.
        assertEquals(1, app.shownMatch("char"))
        assertTrue(app.goToMatch("char").ok)
        assertEquals(2, app.shownMatch("char"))
        assertTrue(app.view().title.startsWith("Before leaving"), app.view().title)
        assertEquals("Charge the car", app.view().rows.single { it.found }.name)
        assertTrue(app.goToMatch("char").ok)
        assertEquals("Charcoal", app.view().rows.single { it.found }.name)
        assertEquals(3, app.shownMatch("char"))
        assertEquals(0, app.shownMatch("phone"), "The shown item does not match other text.")
        assertTrue(app.goToMatch("char").ok)
        assertEquals(1, app.shownMatch("char"))
        assertEquals("Phone charger", app.view().rows.single { it.found }.name)

        // Select selects exactly the matches, wherever they are.
        assertTrue(app.selectMatches("char").ok)
        view = app.view()
        assertEquals("3 items", view.selection)
        assertTrue(app.selectMatches("socks").ok)
        assertEquals("1 item", app.view().selection)
        assertFalse(app.selectMatches("tent").ok)
        assertEquals("1 item", app.view().selection, "A search with no matches leaves the selection.")
    }
}
