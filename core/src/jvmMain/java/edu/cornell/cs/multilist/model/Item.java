package edu.cornell.cs.multilist.model;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public class Item implements Iterable<Item>, Serializable {

	private static final long serialVersionUID = -7216453968867906427L;
	private String id;
	private Map<String, String> linkIds;
	private Map<String, List<String>> additionalLinkIds;
	private String name;
	private Set<Item> parents = newItems();
	private Set<Item> kids = newItems();
	/** kid_ordering: the order in which the kids are presented.
	 * XXX In a multiuser system, this should be user-specific
	 * and factored out into a separate class.
	*/
	private ArrayList<Item> kid_ordering = new ArrayList<Item>(); 
	private ItemDate due_date; // may be null if no due date
	int quantity = 1;
	private boolean fulfilled = true; // fulfilled = complete
	private Set<String> completionIds;
	private String note = "";
	/** whether to show fulfilled kids. XXX In a multiuser system, this should be user-specific. */
	boolean showFulfilled = true;
	public boolean removeOnFulfill = false;
	
	/** Invariant:
	    iff an item is in kids, then its parents include this.
	    iff an item is in parents, its kids include this.
	 */
	public boolean invariant() {
		if (quantity < 1) return false;
		for (Item p : parents) {
			if (!p.hasKid(this)) return false;
		}
		if (kids.size() != kid_ordering.size()) return false;
		for (Item k : kids) {
			if (!k.hasParent(this)) return false;
			if (!kid_ordering.contains(k)) return false;
		}
		for (Item k : kid_ordering) {
			if (!kids.contains(k)) return false;
		}
		
		return true;
	}
	@SuppressWarnings("serial")
	public static class Warning extends Exception {
		public Warning(String msg) { super(msg); }
	}
	
	public Item(String name, Item parent) {
		assert parent != null && parent.invariant();
		this.name = name;
		assert !parent.kids.contains(this);
		parent.addKid(this);
		due_date = null; // default: no due date
		assert invariant();
	}

//	public static final Item root = new Item();
	
//	public static Item root() { return root; }
	
	/** Return a new (root) item. */
	public Item() {
		name = "ALL";
		assert invariant();
	}	

	/// Return an independent copy of this item and its descendants, preserving child order
	/// and shared descendants.
	public Item copyChecklist() {
		return copyChecklist(new IdentityHashMap<Item, Item>(), newItems(), false);
	}

	/** Return the stable item ID, assigning one when reading a legacy item. */
	public String id() {
		if (id == null) id = UUID.randomUUID().toString();
		return id;
	}

	/** Return the ID of an existing child link, assigning one for legacy data. */
	public String linkId(Item child) {
		if (linkIds == null) linkIds = new HashMap<>();
		String childId = child.id();
		String linkId = linkIds.get(childId);
		if (linkId == null) {
			linkId = UUID.randomUUID().toString();
			linkIds.put(childId, linkId);
		}
		return linkId;
	}

	/** Assign IDs throughout a local graph and report whether migration was needed. */
	boolean assignIdentifiers(Set<Item> seen) {
		if (!seen.add(this)) return false;
		boolean changed = id == null;
		id();
		for (Item child : kids) {
			changed |= child.assignIdentifiers(seen);
			changed |= linkIds == null || !linkIds.containsKey(child.id());
			linkId(child);
		}
		return changed;
	}

	/** Attach a validated child with its existing link ID. */
	public void addSharedKid(Item child, String linkId) {
		if (addKid(child, linkId) || linkIds(child).contains(linkId)) return;
		if (additionalLinkIds == null) additionalLinkIds = new HashMap<>();
		List<String> extra = additionalLinkIds.get(child.id());
		if (extra == null) {
			extra = new ArrayList<>();
			additionalLinkIds.put(child.id(), extra);
		}
		extra.add(linkId);
	}

	/** Return every attachment ID represented by the child row. */
	public List<String> linkIds(Item child) {
		List<String> extra = additionalLinkIds == null ? null : additionalLinkIds.get(child.id());
		if (extra == null) return Collections.singletonList(linkId(child));
		List<String> result = new ArrayList<>();
		result.add(linkId(child));
		result.addAll(extra);
		return result;
	}

	/** Remove one identified attachment, detaching the child when it loses its last ID. */
	public void removeSharedLink(Item child, String id) {
		List<String> extra = additionalLinkIds == null ? null : additionalLinkIds.get(child.id());
		if (linkId(child).equals(id)) {
			if (extra == null) {
				detachKid(child);
				return;
			}
			linkIds.put(child.id(), extra.remove(0));
		} else if (extra != null) {
			extra.remove(id);
		}
		if (extra != null && extra.isEmpty()) additionalLinkIds.remove(child.id());
	}

	/** Make an unlinked item with an existing shared ID. */
	public static Item sharedItem(String id) {
		Item item = new Item();
		item.id = id;
		return item;
	}

	/** Set the shared completion state, including for a published root. */
	public void applySharedCompleted(boolean completed) {
		completionIds = null;
		fulfilled = completed;
		invalidateAncestors(newItems());
	}

	/** Return the active completion IDs, using the saved version for a legacy completed item. */
	public Set<String> completionIds(String legacyVersion) {
		if (completionIds != null) return Collections.unmodifiableSet(completionIds);
		return fulfilled ? Collections.singleton(legacyVersion) : Collections.emptySet();
	}

	/** Replace the active completion IDs and update the displayed completion state. */
	public void applyCompletionIds(Collection<String> ids) {
		completionIds = new TreeSet<>(ids);
		boolean completed = !ids.isEmpty();
		if (fulfilled != completed) {
			fulfilled = completed;
			invalidateAncestors(newItems());
		}
	}

	private void invalidateAncestors(Set<Item> seen) {
		if (!seen.add(this)) return;
		unfulfilledKids_computed = false;
		for (Item parent : parents) parent.invalidateAncestors(seen);
	}

	/// Rebuild parent links from child links, dropping links back to ancestors in child order.
	public Item copyChecklistForImport() {
		return copyChecklist(new IdentityHashMap<Item, Item>(), newItems(), true);
	}

	/// Copy this checklist into an existing mapping, optionally dropping cyclic links.
	private Item copyChecklist(Map<Item, Item> copies, Set<Item> ancestors, boolean repairCycles) {
		Item copy = copies.get(this);
		if (copy != null) return copy;
		if (name == null || note == null || quantity < 1 || kids == null || kid_ordering == null
				|| kids.size() != kid_ordering.size()
				|| !kids.equals(new HashSet<Item>(kid_ordering)) || kids.contains(null)) {
			throw new IllegalArgumentException("Invalid checklist item.");
		}
		copy = new Item();
		copy.name = name;
		copy.note = note;
		copy.quantity = quantity;
		copy.due_date = due_date;
		copy.fulfilled = fulfilled;
		copy.showFulfilled = showFulfilled;
		copy.removeOnFulfill = removeOnFulfill;
		copies.put(this, copy);
		ancestors.add(this);
		for (Item kid : kid_ordering) {
			if (ancestors.contains(kid)) {
				if (!repairCycles) throw new IllegalArgumentException("Checklist contains a cycle.");
				continue;
			}
			copy.addKid(kid.copyChecklist(copies, ancestors, repairCycles));
		}
		ancestors.remove(this);
		return copy;
	}
	public Set<Item> newItems() {
		return new HashSet<Item>();
	}

	public boolean hasKid(Item k) {
		return kids.contains(k);
	}

	@Override
	public Iterator<Item> iterator() {
		return kids.iterator();
	}
	boolean hasParent(Item p) {
		return parents.contains(p);
	}
	public Iterable<Item> parents()	{
		return parents;
	}

	public String toString() {
		return name;
	}
	public String note() {
		return note;
	}
	public void setNote(String n) {
		note = n;
	}
	public boolean isRoot() {
		return parents.size() == 0;
	}
	public boolean addKid(Item k) {
		return addKid(k, null);
	}

	/** Attach a child and record the supplied link ID, or generate one for a new link. */
	private boolean addKid(Item k, String existingLinkId) {
		assert invariant();
		boolean result = kids.add(k);
		if (result) {
			kid_ordering.add(k);
			if (existingLinkId == null) {
				linkId(k);
			} else {
				if (linkIds == null) linkIds = new HashMap<>();
				linkIds.put(k.id(), existingLinkId);
			}
		}
		k.parents.add(this);
		if (result) invalidateAncestors(newItems());
		assert invariant();
		return result;
	}

	/// Transfer the top-level checklists from a separately imported model.
	void adoptKids(Item importedRoot) {
		for (Item kid : importedRoot.kid_ordering) {
			addKid(kid);
			kid.parents.remove(importedRoot);
		}
		importedRoot.kids.clear();
		importedRoot.kid_ordering.clear();
		if (importedRoot.linkIds != null) importedRoot.linkIds.clear();
		if (importedRoot.additionalLinkIds != null) importedRoot.additionalLinkIds.clear();
		importedRoot.unfulfilledKids_computed = false;
	}
	public boolean removeKid(Item k) throws Warning {
		assert invariant();
		checkRemoveKid(k);
		return detachKid(k);
	}

	/** Check the existing safeguard for removing a private child link. */
	void checkRemoveKid(Item k) throws Warning {
		if (k.numParents() < 2 && k.numKids() > 0) {
			throw new Warning("Item has children that will be lost.");
		}
	}

	/** Remove an existing child link after its reachability requirements have been checked. */
	public boolean detachKid(Item k) {
		boolean result = kids.remove(k);
		assert result;

		kid_ordering.remove(k);
		k.parents.remove(this);
		if (linkIds != null) linkIds.remove(k.id());
		if (additionalLinkIds != null) additionalLinkIds.remove(k.id());
		invalidateAncestors(newItems());
		assert invariant();
		return result;
	}

	/** Remove completed one-shot links, keeping one if needed to preserve child reachability. */
	public List<Item> detachCompletedLinks(Item root, Set<Item> candidates) {
		Item keep = null;
		if (!kids.isEmpty() && !candidates.isEmpty()) {
			Set<Item> remaining = root.reachableWithout(this, candidates);
			if (!remaining.containsAll(kids)) {
				for (Item parent : candidates) {
					if (remaining.contains(parent)
							&& (keep == null || parent.linkId(this).compareTo(keep.linkId(this)) < 0)) {
						keep = parent;
					}
				}
			}
		}
		List<Item> removed = new ArrayList<>();
		for (Item parent : candidates) {
			if (parent != keep && parent.detachKid(this)) removed.add(parent);
		}
		return removed;
	}

	/** Return items reachable without the given incoming links. */
	private Set<Item> reachableWithout(Item target, Set<Item> excludedParents) {
		Set<Item> reachable = newItems();
		ArrayDeque<Item> remaining = new ArrayDeque<>();
		remaining.add(this);
		while (!remaining.isEmpty()) {
			Item parent = remaining.remove();
			if (!reachable.add(parent)) continue;
			for (Item child : parent.kids) {
				if (child != target || !excludedParents.contains(parent)) remaining.add(child);
			}
		}
		return reachable;
	}

	/** Return the items reachable from this item, including this item. */
	public Set<Item> reachableItems() {
		return reachableWithout(null, java.util.Collections.emptySet());
	}

	/** Return items reachable when the excluded items and their links are removed. */
	public Set<Item> reachableExcluding(Set<Item> excluded) {
		Set<Item> reachable = newItems();
		ArrayDeque<Item> remaining = new ArrayDeque<>();
		remaining.add(this);
		while (!remaining.isEmpty()) {
			Item item = remaining.remove();
			if (!excluded.contains(item) && reachable.add(item)) remaining.addAll(item.kids);
		}
		return reachable;
	}

	/** Return the locally reachable items if the specified links from a parent are removed. */
	Set<Item> reachableWithoutChildren(Item parent, Set<Item> children) {
		Set<Item> reachable = newItems();
		ArrayDeque<Item> remaining = new ArrayDeque<>();
		remaining.add(this);
		while (!remaining.isEmpty()) {
			Item item = remaining.remove();
			if (!reachable.add(item)) continue;
			for (Item child : item.kids) {
				if (item != parent || !children.contains(child)) remaining.add(child);
			}
		}
		return reachable;
	}

	private int numParents() {
		return parents.size();
	}

	public String name() {
		return name;
	}
	public void setName(String n) {
		name = n;
	}

	public int numKids() {
		return kids.size();
	}
	
	public boolean removeWhenComplete() {
		return removeOnFulfill;
//		return false;
	}
	public void setRemoveOnFulfill(boolean b) {
		removeOnFulfill = b;
	}

	/** Set the completed state of this item to `f`.
	 *  @return whether any items (possibly including this)
	 *  were removed as a result.
	 */
	public boolean setCompleted(boolean f, ItemDate now) {
		if (isRoot()) return false;
		if (fulfilled == f) return false;
		boolean ret = false;
		if (!f && due_date != null && due_date.isBefore(now)) {
			due_date = now;
			boolean bumped = false;
			for (Item k : kids) {
				if (k.due_date != null &&
						due_date.isBefore(k.due_date)) {
					due_date = k.due_date;
					bumped = true;
				}
			}
			if (!bumped) due_date = now.plusDays(1);
		}
		fulfilled = f;
		completionIds = null;
		boolean remove = removeWhenComplete() && fulfilled;
		// Removing this item from a parent also removes that parent from parents.
		Iterable<Item> currentParents = remove ? new ArrayList<Item>(parents) : parents;
		outer: for (Item p : currentParents) {
			p.unfulfilledKids_computed = false;
			if (remove) {
				try {
					ret |= p.removeKid(this);
				} catch (Warning e) {
					// silently stop removals that break the rules
				}
			}
			for (Item k : p) {
				if (!k.fulfilled) {
					ret |= p.setCompleted(false, now);
					continue outer;
				}
			}
			ret |= p.setCompleted(true, now);
		}
		return ret;
	}
	
	public ItemDate dueDate() {
		return due_date;
	}

	static final Item[] dummy = new Item[0];
	public static final ItemDate NO_DATE = null;

	public void sortKids(SortOrder order) {
		kid_ordering = new ArrayList<Item>();
		for (Item k : kids) 
			kid_ordering.add(k);
		Item[] a = kids.toArray(dummy);
		Arrays.sort(a, comparator(order));
		for (int i = 0; i < a.length; i++)
			kid_ordering.set(i, a[i]);
	}
	private Comparator<? super Item> comparator(SortOrder order) {
		switch (order) {
		case ALPHABETIC:
			return new Comparator<Item>() {
				@Override
				public int compare(Item o1, Item o2) {
					String s1 = o1.name().toLowerCase();
					String s2 = o2.name().toLowerCase();
					return s1.compareTo(s2);
				}
			};
		case DUE_DATE:
			return new Comparator<Item>() {
				@Override
				public int compare(Item o1, Item o2) {
					ItemDate d1 = o1.dueDate(), d2 = o2.dueDate();
					if (d1 == null && d2 == null)
						return 0;
					if (d1 == null) return -1;
					if (d2 == null) return 1;
					return d1.compareTo(d2);
				}
			};
		}
		return null;
	}
	Item get(int i) {
		assert 0 <= i && i < kids.size();
		return kid_ordering.get(i);
	}

	/// Return the child's display index or -1 if it is absent.
	int indexOfKid(Item kid) {
		return kid_ordering.indexOf(kid);
	}

	public Iterable<Item> orderedKids() {
		return kid_ordering;
	}

	/** d may be null if there is no due date. */
	public void setDueDate(ItemDate d) {
		due_date = d;
	}

	public boolean isComplete() {
		return fulfilled;
	}

	/** Return whether every immediate child is complete. */
	public boolean childrenComplete() {
		for (Item child : kids) {
			if (!child.fulfilled) return false;
		}
		return true;
	}
	
	transient boolean unfulfilledKids;
	transient boolean unfulfilledKids_computed = false;

	public boolean hasIncompleteKids() {
		if (unfulfilledKids_computed) return unfulfilledKids;
		unfulfilledKids_computed = true;
		unfulfilledKids = false;
		for (Item k : kids) {
			if (!k.fulfilled || k.hasIncompleteKids()) {
				unfulfilledKids = true;
				break;
			}
		}
		return unfulfilledKids;
	}
	public boolean showComplete() {
		return showFulfilled;
	}
	public void setShowComplete(boolean c) {
		showFulfilled = c;
	}
}


