package edu.cornell.cs.multilist.model;

import java.io.Serializable;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Device-local subscriptions and pending check-offs for published checklists. */
public final class Sharing implements Serializable {
	private static final long serialVersionUID = 1L;
	private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
	private String confirmedHome;

	/** The complete visible graph of one publication. */
	public static final class Snapshot {
		public final String root;
		public final Map<String, Item> items;
		public final Map<String, String> versions;

		/** Pair a detached item graph with the completion version of each item. */
		public Snapshot(String root, Map<String, Item> items, Map<String, String> versions) {
			this.root = root;
			this.items = items;
			this.versions = versions;
		}
	}

	/** A durable check-off, optionally sent as a removal or with dependent removals. */
	public static final class Checkoff implements Serializable {
		private static final long serialVersionUID = 1L;
		public final String opId, itemId, beforeVersion;
		public final boolean completed;
		public final boolean removeItem;
		private final List<Removal> removals;

		/** Make a plain completion update. */
		public Checkoff(String opId, String itemId, String beforeVersion, boolean completed) {
			this(opId, itemId, beforeVersion, completed, false, Collections.emptyList());
		}

		/** Make an operation or an atomic completion and removal group. */
		public Checkoff(String opId, String itemId, String beforeVersion, boolean completed,
				boolean removeItem, List<Removal> removals) {
			this.opId = opId;
			this.itemId = itemId;
			this.beforeVersion = beforeVersion;
			this.completed = completed;
			this.removeItem = removeItem;
			this.removals = new ArrayList<>(removals);
		}

		/** Return the dependent removals, in application order. */
		public List<Removal> removals() {
			return removals == null ? Collections.emptyList() : Collections.unmodifiableList(removals);
		}
	}

	/** An explicit removal that depends on the target being complete in its atomic group. */
	public static final class Removal implements Serializable {
		private static final long serialVersionUID = 1L;
		public final String opId, itemId;

		/** Identify the removal independently for the tombstone and retries. */
		public Removal(String opId, String itemId) {
			this.opId = opId;
			this.itemId = itemId;
		}
	}

	/** A publication snapshot and the local item instances to retain on success. */
	public static final class Publication {
		public final Snapshot snapshot;
		private final Map<String, Item> items;

		private Publication(Snapshot snapshot, Map<String, Item> items) {
			this.snapshot = snapshot;
			this.items = items;
		}
	}

	/** One subscribed root and its local views of the published items. */
	public static final class Subscription implements Serializable {
		private static final long serialVersionUID = 1L;
		public final String url;
		private final Map<String, Item> items;
		private final Map<String, String> versions = new LinkedHashMap<>();
		private final List<Checkoff> pending = new ArrayList<>();

		private Subscription(String url, Map<String, Item> items) {
			this.url = url;
			this.items = items;
		}

		/** Return the queued operations in their original order. */
		public List<Checkoff> pending() {
			return new ArrayList<>(pending);
		}

		/** Return whether the item is the exact root named by this share link. */
		public boolean publishes(Item item) {
			return rootId().equals(item.id());
		}

		/** Return the item's UUID embedded in the canonical publication URL. */
		private String rootId() {
			return url.substring(url.lastIndexOf('/') + 1);
		}
	}

	/** Return the subscriptions that can be refreshed. */
	public Collection<Subscription> subscriptions() {
		return new ArrayList<>(subscriptions.values());
	}

	/** Return the server established by a confirmed publication or subscription. */
	public String home() {
		if (confirmedHome != null) return confirmedHome;
		if (subscriptions.isEmpty()) return null;
		return originOf(subscriptions.values().iterator().next().url);
	}

	/** Check whether an origin agrees with the device's confirmed subscriptions. */
	public void checkServer(String origin) throws Item.Warning {
		String home = home();
		if (home != null && !home.equals(origin)) {
			throw new Item.Warning("This prototype connects to one checklist server.");
		}
	}

	/** Return the origin of a validated canonical checklist URL. */
	private static String originOf(String url) {
		URI address = URI.create(url);
		return address.getScheme() + "://" + address.getRawAuthority();
	}

	/** Verify that a reply belongs to its canonical checklist URL. */
	private static void checkRoot(String url, Snapshot snapshot) throws Item.Warning {
		if (!snapshot.root.equals(url.substring(url.lastIndexOf('/') + 1))) {
			throw new Item.Warning("The server returned a different checklist.");
		}
	}

	/** Find the publication backing an item, including through private attachments. */
	public Subscription subscription(Item item) {
		for (Subscription subscription : subscriptions.values()) {
			if (subscription.items.get(item.id()) == item) return subscription;
		}
		return null;
	}

	/** Return whether this subscription is still registered after an in-flight request. */
	public boolean isSubscribed(Subscription subscription) {
		return subscriptions.get(subscription.url) == subscription;
	}

	/** Stop syncing this publication and discard its pending queue. */
	public boolean forget(Subscription subscription) {
		if (!isSubscribed(subscription)) return false;
		confirmedHome = home();
		subscriptions.remove(subscription.url);
		subscription.pending.clear();
		return true;
	}

	/** Stop syncing publications that have no locally reachable item. */
	public boolean pruneDetached(Item localRoot) {
		if (subscriptions.isEmpty()) return false;
		return pruneDetached(localRoot.reachableItems());
	}

	/** Stop syncing publications that have no item in the given reachable graph. */
	boolean pruneDetached(Set<Item> reachable) {
		boolean changed = false;
		for (Subscription subscription : subscriptions()) {
			if (Collections.disjoint(subscription.items.values(), reachable)) changed |= forget(subscription);
		}
		return changed;
	}

	/** Return whether detaching the given links would discard pending edits. */
	boolean losesPendingEdits(Set<Item> reachable) {
		for (Subscription subscription : subscriptions.values()) {
			if (!subscription.pending.isEmpty() && Collections.disjoint(subscription.items.values(), reachable)) {
				return true;
			}
		}
		return false;
	}

	/** Return whether any registered publication has operations waiting to be sent. */
	public boolean hasPending() {
		for (Subscription subscription : subscriptions.values()) {
			if (!subscription.pending.isEmpty()) return true;
		}
		return false;
	}

	/** Capture only outgoing links from the selected root for publication. */
	public Publication preparePublish(Item root) throws Item.Warning {
		Map<String, Item> items = new LinkedHashMap<>();
		collect(root, items);
		Map<String, Item> detached = new LinkedHashMap<>();
		Map<String, String> versions = new LinkedHashMap<>();
		for (Item item : items.values()) {
			Item copy = Item.sharedItem(item.id());
			copyFields(item, copy);
			copy.setRemoveOnFulfill(item.removeWhenComplete());
			detached.put(copy.id(), copy);
			versions.put(copy.id(), copy.id());
		}
		for (Item item : items.values()) {
			Item copy = detached.get(item.id());
			for (Item child : item.orderedKids()) {
				copy.addSharedKid(detached.get(child.id()), item.linkId(child));
			}
		}
		return new Publication(new Snapshot(root.id(), detached, versions), items);
	}

	/** Collect the publishable items reachable through child links. */
	private void collect(Item item, Map<String, Item> items) throws Item.Warning {
		if (items.containsKey(item.id())) return;
		if (subscription(item) != null) {
			throw new Item.Warning("This checklist contains items that are already shared.");
		}
		items.put(item.id(), item);
		for (Item child : item.orderedKids()) collect(child, items);
	}

	/** Register an existing publication while preserving local item instances. */
	public void acceptPublication(String url, Publication local, Snapshot snapshot) throws Item.Warning {
		checkServer(originOf(url));
		checkRoot(url, snapshot);
		if (!local.snapshot.root.equals(snapshot.root)
				|| !local.snapshot.items.keySet().equals(snapshot.items.keySet())) {
			throw new Item.Warning("The published checklist differs from the local draft. Open its shared URL to attach it.");
		}
		for (Item item : snapshot.items.values()) {
			Item draft = local.snapshot.items.get(item.id());
			if (item.removeWhenComplete() != draft.removeWhenComplete() || !sameChildLinks(item, draft)) {
				throw new Item.Warning("The published checklist has different child links. Open its shared URL to attach it.");
			}
		}
		Subscription subscription = new Subscription(url, local.items);
		subscriptions.put(url, subscription);
		confirmedHome = originOf(url);
		copyConfirmedFields(subscription, snapshot);
		for (Item item : subscription.items.values()) refreshParents(item, true);
	}

	/** Compare child IDs, link IDs, and display order. */
	private static boolean sameChildLinks(Item left, Item right) {
		if (left.numKids() != right.numKids()) return false;
		Iterator<Item> rightChildren = right.orderedKids().iterator();
		for (Item child : left.orderedKids()) {
			Item other = rightChildren.next();
			if (!child.id().equals(other.id()) || !left.linkId(child).equals(right.linkId(other))) return false;
		}
		return true;
	}

	/** Open one publication and return the live item to attach to a private parent. */
	public Item open(String url, Snapshot snapshot) throws Item.Warning {
		checkServer(originOf(url));
		checkRoot(url, snapshot);
		if (snapshot.items.isEmpty()) throw new Item.Warning("This published item was removed.");
		Subscription existing = subscriptions.get(url);
		if (existing != null) return existing.items.get(snapshot.root);

		for (String id : snapshot.items.keySet()) {
			for (Subscription subscription : subscriptions.values()) {
				if (subscription.items.containsKey(id)) {
					throw new Item.Warning("This publication overlaps a checklist already open on this device.");
				}
			}
		}
		Subscription subscription = new Subscription(url, new LinkedHashMap<>(snapshot.items));
		subscription.versions.putAll(snapshot.versions);
		subscriptions.put(url, subscription);
		confirmedHome = originOf(url);
		return subscription.items.get(snapshot.root);
	}

	/** Attach a published root locally and update the completion of its private parents. */
	public void attach(Item parent, Item root) {
		parent.addKid(root);
		refreshParents(root, true);
	}

	/** Queue a check-off and update its local completion state, keeping links until confirmation. */
	public boolean checkOff(Item item, boolean completed) {
		Subscription subscription = subscription(item);
		boolean alreadyComplete = item.isComplete();
		if (completed == alreadyComplete && (!completed || !item.removeWhenComplete())) return false;
		if (completed ? item.hasIncompleteKids() : item.removeWhenComplete()) {
			return false;
		}
		String version = subscription.versions.get(item.id());
		for (Checkoff change : subscription.pending) {
			if (change.itemId.equals(item.id())) version = change.opId;
		}
		Item root = subscription.items.get(subscription.rootId());
		Set<Item> excluded = pendingRemovals(subscription);
		boolean remove = completed && item.removeWhenComplete() && canRemove(root, item, excluded);
		if (alreadyComplete == completed && !remove) return false;
		if (remove) excluded.add(item);
		List<Item> completedParents = new ArrayList<>();
		item.applySharedCompleted(completed);
		refreshParents(item, false, completedParents);
		List<Removal> removals = new ArrayList<>();
		Collections.sort(completedParents, (left, right) -> left.id().compareTo(right.id()));
		for (Item parent : completedParents) {
			if (canRemove(root, parent, excluded)) {
				removals.add(new Removal(UUID.randomUUID().toString(), parent.id()));
				excluded.add(parent);
			}
		}
		// A direct removal can also complete parents, so put any dependent removals in its group.
		subscription.pending.add(new Checkoff(UUID.randomUUID().toString(), item.id(), version,
				completed, remove, removals));
		return true;
	}

	/** Find the items already scheduled for removal in earlier local operations. */
	private static Set<Item> pendingRemovals(Subscription subscription) {
		Set<Item> excluded = new HashSet<>();
		for (Checkoff pending : subscription.pending) {
			addPendingRemovals(subscription, pending, excluded);
		}
		return excluded;
	}

	/** Account for removals already queued ahead of the operation being planned. */
	private static void addPendingRemovals(Subscription subscription, Checkoff pending, Set<Item> excluded) {
		if (pending.removeItem) excluded.add(subscription.items.get(pending.itemId));
		for (Removal removal : pending.removals()) excluded.add(subscription.items.get(removal.itemId));
	}

	/** Check the visible graph before requesting removal. The server rechecks under lock. */
	private static boolean canRemove(Item root, Item item, Set<Item> excluded) {
		if (excluded.contains(item)) return false;
		Set<Item> withoutItem = new HashSet<>(excluded);
		withoutItem.add(item);
		Set<Item> reachable = root.reachableExcluding(withoutItem);
		for (Item child : item) {
			if (!excluded.contains(child) && !reachable.contains(child)) return false;
		}
		return true;
	}

	/** Apply changed server state and replay pending edits. Return whether local state changed. */
	public boolean acceptSync(Item localRoot, Subscription subscription, Snapshot snapshot, List<String> resolved)
			throws Item.Warning {
		return acceptSync(localRoot, subscription, snapshot, resolved, Collections.emptyMap());
	}

	/** Rebase the queue and retry the completion and safe removals from a blocked group. */
	public boolean acceptSync(Item localRoot, Subscription subscription, Snapshot snapshot, List<String> resolved,
			Map<String, String> blockedRemovals) throws Item.Warning {
		if (!isSubscribed(subscription)) return false;
		validateSync(subscription, snapshot);
		if (resolved.isEmpty() && snapshot.versions.equals(subscription.versions)) return false;
		copyConfirmedFields(subscription, snapshot);
		List<Item> retired = new ArrayList<>();
		List<Item> completedOneShots = new ArrayList<>();
		for (Item item : subscription.items.values()) {
			Item confirmed = snapshot.items.get(item.id());
			if (confirmed == null) {
				item.applySharedCompleted(true);
				retired.add(item);
			}
			if (confirmed == null || (item.removeWhenComplete() && item.isComplete())) completedOneShots.add(item);
			for (Item child : orderedChildren(item)) {
				Item entry = snapshot.items.get(child.id());
				if (entry == null || (confirmed != null && !confirmed.hasKid(entry))) item.detachKid(child);
			}
		}
		for (Item item : completedOneShots) {
			Set<Item> privateParents = new HashSet<>();
			for (Item parent : item.parents()) {
				if (subscription(parent) == null) privateParents.add(parent);
			}
			for (Item parent : item.detachCompletedLinks(localRoot, privateParents)) refreshPrivateItem(parent);
		}
		for (Item item : retired) {
			subscription.items.remove(item.id());
			if (item.isRoot()) {
				for (Item child : orderedChildren(item)) item.detachKid(child);
			}
		}
		if (subscription.items.isEmpty()) {
			forget(subscription);
			return true;
		}
		for (Item item : subscription.items.values()) refreshParents(item, true);
		Set<Item> excluded = new HashSet<>();
		for (ListIterator<Checkoff> it = subscription.pending.listIterator(); it.hasNext(); ) {
			Checkoff pending = it.next();
			Item item = subscription.items.get(pending.itemId);
			if (resolved.contains(pending.opId)) {
				Checkoff retry = blockedRemovals.containsKey(pending.opId)
						? retryAfterBlockedRemoval(subscription, pending, blockedRemovals.get(pending.opId), excluded)
						: null;
				if (retry == null) {
					it.remove();
					continue;
				}
				pending = retry;
				it.set(retry);
			}
			addPendingRemovals(subscription, pending, excluded);
			if (item != null) applyAndRefreshParents(item, pending.completed);
		}
		return true;
	}

	/** Retry an unchanged or already satisfied completion with the still-safe removal targets. */
	private static Checkoff retryAfterBlockedRemoval(Subscription subscription, Checkoff prior, String blockedItem,
			Set<Item> excluded) {
		Item item = subscription.items.get(prior.itemId);
		String version = subscription.versions.get(prior.itemId);
		if (item == null || (!item.isComplete() && !prior.beforeVersion.equals(version))) return null;
		Item root = subscription.items.get(subscription.rootId());
		Set<Item> planned = new HashSet<>(excluded);
		boolean remove = prior.removeItem && !item.id().equals(blockedItem) && canRemove(root, item, planned);
		if (remove) planned.add(item);
		List<Removal> removals = new ArrayList<>();
		for (Removal removal : prior.removals()) {
			Item target = subscription.items.get(removal.itemId);
			if (target != null && !target.id().equals(blockedItem) && canRemove(root, target, planned)) {
				removals.add(new Removal(UUID.randomUUID().toString(), target.id()));
				planned.add(target);
			}
		}
		if (blockedItem == null && remove == prior.removeItem && removals.size() == prior.removals().size()) {
			// An older server supplied no blocked target, and the graph explains no safe reduction.
			remove = false;
			removals.clear();
		}
		if (item.isComplete() && !remove && removals.isEmpty()) return null;
		return new Checkoff(UUID.randomUUID().toString(), item.id(), version, true, remove, removals);
	}

	/** Verify that the server kept the same publication and only changed existing items or removed links. */
	private static void validateSync(Subscription subscription, Snapshot snapshot) throws Item.Warning {
		if (!subscription.rootId().equals(snapshot.root)
				|| !subscription.items.keySet().containsAll(snapshot.items.keySet())) {
			throw new Item.Warning("The server returned a different checklist. Pending edits are saved.");
		}
		for (Item item : subscription.items.values()) {
			Item confirmed = snapshot.items.get(item.id());
			if (confirmed == null) continue;
			if (item.removeWhenComplete() != confirmed.removeWhenComplete()) {
				throw new Item.Warning("An item type changed on the server. Pending edits are saved.");
			}
			for (Item child : item) {
				Item entry = snapshot.items.get(child.id());
				if (entry == null || confirmed.hasKid(entry)) continue;
				if (!child.removeWhenComplete() || !entry.isComplete()) {
					throw new Item.Warning("The server removed an unexpected child link. Pending edits are saved.");
				}
			}
			for (Item child : confirmed) {
				Item local = subscription.items.get(child.id());
				if (!item.hasKid(local) || !confirmed.linkId(child).equals(item.linkId(local))) {
					throw new Item.Warning("The server returned an unexpected child link. Pending edits are saved.");
				}
			}
		}
	}

	/** Copy the authoritative item fields and completion versions. */
	private static void copyConfirmedFields(Subscription subscription, Snapshot snapshot) {
		for (Item item : snapshot.items.values()) copyFields(item, subscription.items.get(item.id()));
		subscription.versions.clear();
		subscription.versions.putAll(snapshot.versions);
	}

	/** Collect the current children before mutating their links. */
	private static List<Item> orderedChildren(Item item) {
		List<Item> children = new ArrayList<>();
		for (Item child : item.orderedKids()) children.add(child);
		return children;
	}

	/** Update the completion of a private parent after its child was removed. */
	private void refreshPrivateItem(Item parent) {
		if (parent.isRoot()) return;
		boolean done = parent.childrenComplete();
		if (parent.isComplete() == done) return;
		parent.applySharedCompleted(done);
		refreshParents(parent, true);
	}

	/** Copy the fields exchanged in a published snapshot. */
	private static void copyFields(Item from, Item to) {
		to.setName(from.name());
		to.setNote(from.note());
		ItemDate due = from.dueDate();
		to.setDueDate(due == null ? null : new MilliDate(due.getTimeMillis()));
		to.applySharedCompleted(from.isComplete());
	}

	private void applyAndRefreshParents(Item item, boolean completed) {
		item.applySharedCompleted(completed);
		refreshParents(item, false);
	}

	private void refreshParents(Item item, boolean privateOnly) {
		refreshParents(item, privateOnly, null);
	}

	/** Update parent completion and optionally collect one-shots newly completed by the action. */
	private void refreshParents(Item item, boolean privateOnly, List<Item> completedParents) {
		for (Item parent : item.parents()) {
			boolean published = subscription(parent) != null;
			if (parent.isRoot() && !published) continue;
			if (published && (privateOnly || (parent.removeWhenComplete() && parent.isComplete()))) continue;
			boolean done = parent.childrenComplete();
			if (parent.isComplete() != done) {
				parent.applySharedCompleted(done);
				if (done && published && parent.removeWhenComplete() && completedParents != null) {
					completedParents.add(parent);
				}
				refreshParents(parent, privateOnly, completedParents);
			}
		}
	}
}
