package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.sharing.Wire;
import java.util.ArrayList;
import java.util.List;

/** The rows of the server's store, as both stores keep them, and the changes one transaction makes. */
final class StoreRows {
	private StoreRows() {}

	/**
	 * An item. A live item has content and a version; a retired one-shot item keeps only its ID,
	 * retiredBy (the action that retired it), and retirementTarget (that action's item). The stamp
	 * is that of the transaction that last changed the item, its completion IDs, or its child links.
	 * The owner is the ID of the user who created the item, whose space it uses, or null if no user
	 * did; size is the space a live item uses, from {@link #itemBytes}.
	 */
	record ItemRow(String id, String name, String note, Long due, boolean oneShot, String version,
			String retiredBy, String retirementTarget, String owner, int size, long stamp) {
		boolean retired() { return retiredBy != null; }

		/**
		 * Return whether this row and other have the same values, ignoring the stamps and sizes. A
		 * size follows from the content, except in rows stored before sizes were, which are 0.
		 */
		boolean sameContent(ItemRow other) {
			return other != null && withStamp(0).withSize(0).equals(other.withStamp(0).withSize(0));
		}

		ItemRow withSize(int value) {
			return new ItemRow(id, name, note, due, oneShot, version, retiredBy, retirementTarget, owner, value, stamp);
		}

		ItemRow withStamp(long value) {
			return new ItemRow(id, name, note, due, oneShot, version, retiredBy, retirementTarget, owner, size, value);
		}
	}

	/**
	 * A child link, at position among its parent's links; the stamp is the transaction that added it,
	 * and the owner the user who added it, whose space it uses, or null if no user did.
	 */
	record LinkRow(String id, String parent, String child, int position, String owner, long stamp) {}

	/** The space that a live item with this name and note uses, in bytes. */
	static int itemBytes(String name, String note) {
		return ITEM_BYTES + Wire.textBytes(name)
				+ Wire.textBytes(note);
	}

	/** The space that an item uses besides its text, and that a link uses, in bytes. */
	static final int ITEM_BYTES = 512, LINK_BYTES = 128;

	/** A completion ID of an item: active, or cleared so that its action cannot revive it. */
	record CompletionRow(String item, String completionId, boolean cleared) {}

	/** An item that requests have named in their URLs, with its rate-limit counters. */
	record EntryRow(String id, long since, long rateMinute, int usedOperations) {}

	/** That the entry point root could see the retired item. */
	record VisibilityRow(String item, String root) {}

	/** The outcome of an operation, submitted through the entry point root, with the reason if it was forbidden. */
	record Receipt(String opId, String root, String status, String reason, String operation, String effects) {}

	/** Every row that one transaction inserts, updates, or deletes. */
	static final class Changes {
		final List<ItemRow> newItems = new ArrayList<>(), changedItems = new ArrayList<>();
		final List<EntryRow> newEntryPoints = new ArrayList<>(), changedEntryPoints = new ArrayList<>();
		final List<LinkRow> newLinks = new ArrayList<>(), movedLinks = new ArrayList<>();
		final List<String> removedLinks = new ArrayList<>(), retiredLinks = new ArrayList<>();
		final List<CompletionRow> newCompletions = new ArrayList<>(), changedCompletions = new ArrayList<>();
		final List<CompletionRow> removedCompletions = new ArrayList<>();
		final List<VisibilityRow> visibility = new ArrayList<>();
		final List<Receipt> receipts = new ArrayList<>();

		boolean isEmpty() {
			return newItems.isEmpty() && changedItems.isEmpty() && newEntryPoints.isEmpty() && changedEntryPoints.isEmpty()
					&& newLinks.isEmpty() && movedLinks.isEmpty() && removedLinks.isEmpty() && retiredLinks.isEmpty()
					&& newCompletions.isEmpty() && changedCompletions.isEmpty() && removedCompletions.isEmpty()
					&& visibility.isEmpty() && receipts.isEmpty();
		}
	}
}
