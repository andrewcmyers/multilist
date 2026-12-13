package edu.cornell.cs.multilist.model

import java.io.Serializable

/** The persistent state of one user's view of the system: their checklists and shared subscriptions. */
class Model(@JvmField val root: Item) : Serializable {
    private var sharing: Sharing? = null

    /** Return this device's shared subscriptions and durable upload queue, creating them if needed. */
    fun sharing(): Sharing = sharing ?: Sharing().also { sharing = it }

    /** Return the sharing state, or null if this model has never had any. */
    internal fun sharingIfPresent(): Sharing? = sharing

    /** Install restored sharing state. */
    internal fun restoreSharing(restored: Sharing) {
        sharing = restored
    }

    /** Assign missing UUIDs in a model saved before sharing was available. Return whether any were assigned. */
    fun assignIdentifiers(): Boolean = root.assignIdentifiers(root.newItems())

    /** Make the empty model into the example model. */
    fun exampleModel() {
        val grocery = Item("grocery", root)
        val hardware = Item("hardware", root)
        Item("carrots", grocery)
        Item("hammer", hardware)
        val detergent = Item("detergent", grocery)
        hardware.addKid(detergent)
        Item("nails", hardware)
    }

    private companion object {
        private const val serialVersionUID = 8560376537976534311L
    }
}
