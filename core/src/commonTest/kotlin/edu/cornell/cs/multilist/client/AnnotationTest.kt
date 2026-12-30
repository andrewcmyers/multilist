package edu.cornell.cs.multilist.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnnotationTest {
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
        assertTrue(open(row(name).key).ok)
    }

    /**
     * An annotation is listed apart from the rows, has no completion, and does not count toward
     * its parent's: an item with only annotations is checked off directly, and adding or removing
     * one leaves its parent's completion as it was. Annotations are kept when the lists are saved.
     */
    @Test
    fun annotationsDoNotAffectCompletion() {
        val app = newApp()
        assertTrue(app.newItem(false, "Trip").ok)
        app.openNamed("Trip")
        assertTrue(app.newItem(false, "Pack").ok)
        assertTrue(app.newItem(false, "Book hotel").ok)
        app.openNamed("Pack")
        assertFalse(app.newAnnotation("  ").ok, "An annotation needs a name.")
        assertTrue(app.newAnnotation("owner: agent-3").ok)
        var view = app.view()
        assertEquals(listOf("owner: agent-3"), view.annotations.map { it.name })
        assertTrue(view.rows.isEmpty(), "An annotation is not a row.")
        app.up()

        // Pack has only an annotation, so tapping it checks it off rather than opening it.
        assertFalse(app.row("Pack").hasIncompleteKids)
        assertTrue(app.tap(app.row("Pack").key).ok)
        assertEquals("Trip", app.view().title.substringBefore("→"))
        assertTrue(app.row("Pack").completed)
        assertTrue(app.tap(app.row("Book hotel").key).ok)
        app.up()
        assertTrue(app.row("Trip").completed, "Trip is complete though Pack's annotation has no completion.")

        // Adding an annotation to a completed list leaves it complete, and to an open item, open.
        app.openNamed("Trip")
        assertTrue(app.newAnnotation("status: done").ok)
        assertTrue(app.view().rows.all { it.completed })
        app.up()
        assertTrue(app.row("Trip").completed)
        app.openNamed("Trip")
        assertTrue(app.tap(app.row("Book hotel").key).ok)
        assertFalse(app.row("Book hotel").completed)
        app.openNamed("Book hotel")
        assertTrue(app.newAnnotation("note to self").ok)
        app.up()
        assertFalse(app.row("Book hotel").completed)

        // An annotation cannot be checked off, and removing one changes nothing else.
        val annotation = app.view().annotations.single { it.name == "status: done" }
        assertTrue(app.tap(annotation.key).ok)
        assertEquals("Trip", app.view().title.substringBefore("→"), "Tapping an annotation neither opens nor completes it.")
        assertTrue(app.remove(annotation.key, false).ok)
        assertTrue(app.view().annotations.isEmpty())
        assertFalse(app.row("Book hotel").completed)

        // Annotations are not searched, shown in the outline, or selected by Select all.
        app.up()
        assertEquals(0, app.searchCount("owner"))
        app.openNamed("Trip")
        assertTrue(app.toggleShowSubitems().ok)
        assertEquals(listOf("Pack", "Book hotel"), app.view().rows.map { it.name })
        assertTrue(app.selectAll().ok)
        assertEquals("2 items", app.view().selection)
        assertTrue(app.clearSelection().ok)

        // An annotation opens to show its own note, and is kept with the lists.
        app.openNamed("Pack")
        assertTrue(app.open(app.view().annotations.single().key).ok)
        assertTrue(app.setNote("since 15:00").ok)
        app.up()
        assertEquals("since 15:00", app.view().annotations.single().note)
        val restored = newApp(app.save())
        restored.openNamed("Trip")
        restored.openNamed("Pack")
        assertEquals(listOf("owner: agent-3"), restored.view().annotations.map { it.name })
        assertTrue(restored.view().rows.isEmpty())
    }
}
