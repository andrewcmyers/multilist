package edu.cornell.cs.multilist.model;

import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.util.Set;

/** A durable graph or field edit with its original IDs and values. */
public final class SyncEdit implements Sharing.Action {
	private static final long serialVersionUID = 1L;

	public enum Kind { CREATE, ADD, REMOVE, CONTENT, DUE }

	public final Kind kind;
	public final String opId, itemId, parentId, linkId, field, before, after, name, note;
	public final Long beforeDue, afterDue;
	public final boolean oneShot;

	private SyncEdit(Kind kind, String opId, String itemId, String parentId, String linkId,
			String field, String before, String after, String name, String note,
			Long beforeDue, Long afterDue, boolean oneShot) {
		this.kind = kind;
		this.opId = opId;
		this.itemId = itemId;
		this.parentId = parentId;
		this.linkId = linkId;
		this.field = field;
		this.before = before;
		this.after = after;
		this.name = name;
		this.note = note;
		this.beforeDue = beforeDue;
		this.afterDue = afterDue;
		this.oneShot = oneShot;
	}

	/** Create an item and its first attachment through one action. */
	public static SyncEdit create(String opId, String itemId, String parentId, String linkId,
			String name, String note, Long due, boolean oneShot) {
		return new SyncEdit(Kind.CREATE, opId, itemId, parentId, linkId,
				null, null, null, name, note, null, due, oneShot);
	}

	/** Attach a stored item with a fresh link ID. */
	public static SyncEdit add(String opId, String parentId, String childId, String linkId) {
		return new SyncEdit(Kind.ADD, opId, childId, parentId, linkId,
				null, null, null, null, null, null, null, false);
	}

	/** Detach the link the user observed. */
	public static SyncEdit remove(String opId, String parentId, String linkId) {
		return new SyncEdit(Kind.REMOVE, opId, null, parentId, linkId,
				null, null, null, null, null, null, null, false);
	}

	/** Change the item's name or note. */
	public static SyncEdit content(String opId, String itemId, String field, String before, String after) {
		if (!field.equals("name") && !field.equals("note")) throw new IllegalArgumentException("Unknown text field.");
		return new SyncEdit(Kind.CONTENT, opId, itemId, null, null,
				field, before, after, null, null, null, null, false);
	}

	/** Change or clear the item's due date. */
	public static SyncEdit due(String opId, String itemId, Long before, Long after) {
		return new SyncEdit(Kind.DUE, opId, itemId, null, null,
				null, null, null, null, null, before, after, false);
	}

	@Override
	public String opId() { return opId; }

	/** Return the ID that must be reachable through the publication to apply this edit. */
	public String target() { return parentId == null ? itemId : parentId; }

	/** Look up a live target within this publication. */
	public Item visibleTarget(Snapshot graph) {
		Item root = graph.items.get(graph.root);
		Item item = graph.items.get(target());
		return root != null && root.reachableItems().contains(item) ? item : null;
	}

	/** Return the due date in milliseconds, or null. */
	public static Long dueOf(Item item) {
		return item.dueDate() == null ? null : item.dueDate().getTimeMillis();
	}

	/** Compare due dates, treating two absent dates as equal. */
	public static boolean sameDue(Long left, Long right) {
		return left == null ? right == null : left.equals(right);
	}

	/** Return this edit's text field. */
	public String textOf(Item item) { return field.equals("name") ? item.name() : item.note(); }

	/** Resolve the proposed text against the current value, or return null on conflict. */
	public String mergedText(String current) {
		if (current.equals(before) || current.equals(after)) return after;
		if (after.equals(before)) return current;
		if (!field.equals("note")) return null;
		Change local = new Change(before, after);
		Change remote = new Change(before, current);
		if (local.start == remote.start) return null;
		Change first = local.start < remote.start ? local : remote;
		Change second = first == local ? remote : local;
		if (first.end > second.start) return null;
		return before.substring(0, first.start) + first.replacement + before.substring(first.end, second.start)
				+ second.replacement + before.substring(second.end);
	}

	/** A contiguous replacement relative to the common note text. */
	private static final class Change {
		final int start, end;
		final String replacement;

		private Change(String base, String result) {
			int prefix = 0;
			int baseEnd = base.length();
			int resultEnd = result.length();
			while (prefix < Math.min(baseEnd, resultEnd) && base.charAt(prefix) == result.charAt(prefix)) prefix++;
			while (baseEnd > prefix && resultEnd > prefix
					&& base.charAt(baseEnd - 1) == result.charAt(resultEnd - 1)) {
				baseEnd--;
				resultEnd--;
			}
			start = prefix;
			end = baseEnd;
			replacement = result.substring(prefix, resultEnd);
		}
	}

	/** Apply the edit to a graph after authorization, returning its receipt status. */
	public String apply(Snapshot graph, Set<String> retiredLinks) {
		return apply(graph, retiredLinks, null);
	}

	/** Apply an edit, reusing the client's draft instance when creating it. */
	String apply(Snapshot graph, Set<String> retiredLinks, Item draft) {
		Item target = visibleTarget(graph);
		if (target == null) return "conflict";
		switch (kind) {
			case CONTENT:
				String current = textOf(target);
				String updated = mergedText(current);
				if (updated == null) return "conflict";
				if (updated.equals(current)) return "accepted";
				if (field.equals("name")) target.setName(updated);
				else target.setNote(updated);
				break;
			case DUE:
				Long due = dueOf(target);
				if (sameDue(due, afterDue)) return "accepted";
				if (!sameDue(due, beforeDue)) return "conflict";
				target.setDueDate(afterDue == null ? null : new MilliDate(afterDue));
				break;
			case REMOVE:
				Item removed = childWithLink(target, linkId);
				if (removed == null) return "accepted";
				target.removeSharedLink(removed, linkId);
				retiredLinks.add(linkId);
				break;
			case CREATE:
				if (graph.items.containsKey(itemId)) {
					Item existing = childWithLink(target, linkId);
					if (existing != null && existing.id().equals(itemId)) return "accepted";
					if (draft == null || graph.items.get(itemId) != draft) return "conflict";
				}
				if (retiredLinks.contains(linkId) || hasLink(graph, linkId)) return "conflict";
				Item created = draft == null ? Item.sharedItem(itemId) : draft;
				created.setName(name);
				created.setNote(note);
				created.setDueDate(afterDue == null ? null : new MilliDate(afterDue));
				created.setRemoveOnFulfill(oneShot);
				created.applySharedCompleted(false);
				graph.items.put(itemId, created);
				graph.versions.put(itemId, itemId);
				target.addSharedKid(created, linkId);
				break;
			case ADD:
				Item child = graph.items.get(itemId);
				if (child == null) return "conflict";
				if (childWithLink(target, linkId) == child || retiredLinks.contains(linkId)) return "accepted";
				if (hasLink(graph, linkId) || child.reachableItems().contains(target)
						|| child.id().equals(graph.root)) return "conflict";
				target.addSharedKid(child, linkId);
				break;
		}
		graph.versions.put(target.id(), opId);
		return "accepted";
	}

	/** Find the child reached by an identified outgoing link, if present. */
	public static Item childWithLink(Item parent, String linkId) {
		for (Item child : parent) if (parent.linkIds(child).contains(linkId)) return child;
		return null;
	}

	/** Return whether any item already uses this attachment ID. */
	public static boolean hasLink(Snapshot graph, String linkId) {
		for (Item parent : graph.items.values()) if (childWithLink(parent, linkId) != null) return true;
		return false;
	}
}
