package edu.cornell.cs.multilist.model;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Device-local subscriptions and pending actions for published checklists. */
public final class Sharing implements Serializable {
	private static final long serialVersionUID = 1L;
	private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
	private List<String> outboxOrder = new ArrayList<>();
	private String confirmedHome;

	/** The complete visible graph of one publication. */
	public static final class Snapshot implements Serializable {
		private static final long serialVersionUID = 1L;
		public final String root;
		public final Map<String, Item> items;
		public final Map<String, String> versions;
		public final Set<String> retiredItems;

		/** Pair a detached item graph with the completion version of each item. */
		public Snapshot(String root, Map<String, Item> items, Map<String, String> versions) {
			this(root, items, versions, Collections.emptySet());
		}

		/** Pair a graph with versions and known one-shot retirements. */
		public Snapshot(String root, Map<String, Item> items, Map<String, String> versions, Set<String> retiredItems) {
			this.root = root;
			this.items = items;
			this.versions = versions;
			this.retiredItems = retiredItems;
		}
	}

	/** One action in an ordered sync batch. */
	public interface Action extends Serializable {
		/** Return the stable identity used for receipts and retries. */
		String opId();
	}

	/** A pending action paired with the URL through which the user made it. */
	private static final class QueuedAction {
		final Subscription subscription;
		final Action action;

		private QueuedAction(Subscription subscription, Action action) {
			this.subscription = subscription;
			this.action = action;
		}
	}

	/** One sync request and the URL it was queued for. */
	public static final class SyncBatch {
		public final Subscription subscription;
		public final String cursor;
		public final Snapshot baseline;
		private final List<Action> actions = new ArrayList<>();

		private SyncBatch(Subscription subscription) {
			this.subscription = subscription;
			cursor = subscription.cursor;
			baseline = subscription.confirmed;
		}

		/** Return the actions in the order the user made them. */
		public List<Action> actions() { return Collections.unmodifiableList(actions); }
	}

	/** A durable check-off or reopen with a stable operation ID. */
	public static final class Checkoff implements Action {
		private static final long serialVersionUID = 1L;
		public final String opId, itemId;
		public final boolean completed;
		private final List<String> observedCompletionIds;

		/** Make a completion action using its operation UUID as the completion ID. */
		public static Checkoff complete(String opId, String itemId) {
			return new Checkoff(opId, itemId, true, Collections.emptyList());
		}

		/** Make a reopen action that clears the completion IDs the user saw. */
		public static Checkoff openItem(String opId, String itemId, Collection<String> observed) {
			return new Checkoff(opId, itemId, false, new ArrayList<>(observed));
		}

		/** Store the original action and the IDs it observed. */
		private Checkoff(String opId, String itemId, boolean completed, List<String> observedCompletionIds) {
			this.opId = opId;
			this.itemId = itemId;
			this.completed = completed;
			this.observedCompletionIds = observedCompletionIds;
		}

		@Override
		public String opId() { return opId; }

		/** Return the IDs a reopen observed when it was queued. */
		public List<String> observedCompletionIds() {
			return Collections.unmodifiableList(observedCompletionIds);
		}

		/** Apply the action to a copy of the active completion IDs. */
		public Set<String> applyTo(Set<String> active) {
			Set<String> result = new TreeSet<>(active);
			if (completed) result.add(opId);
			else result.removeAll(observedCompletionIds);
			return result;
		}
	}

	/** Return the same inferred parent completion ID in the client preview and server replay. */
	public static String inferredCompletionId(String actionId, String parentId) {
		String key = "multilists:parent-completion:" + actionId + ":" + parentId;
		return UUID.nameUUIDFromBytes(key.getBytes(Charset.forName("UTF-8"))).toString();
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
		private final List<Action> pending = new ArrayList<>();
		private List<SyncEdit> drafts = new ArrayList<>();
		private boolean refreshRequired;
		private String cursor;
		private Snapshot confirmed;

		private Subscription(String url, Map<String, Item> items) {
			this.url = url;
			this.items = items;
		}

		/** Restore supported edits and refresh any preview of an obsolete operation. */
		private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
			in.defaultReadObject();
			if (drafts == null) drafts = new ArrayList<>();
			for (Iterator<Action> it = pending.iterator(); it.hasNext();) {
				Action action = it.next();
				if (action instanceof Checkoff && ((Checkoff) action).observedCompletionIds == null) {
					it.remove();
					refreshRequired = true;
				}
			}
		}

		/** Return the queued operations in their original order. */
		public List<Action> pending() {
			return new ArrayList<>(pending);
		}

		/** Return the cursor of the confirmed snapshot, if one has been installed. */
		public String cursor() { return cursor; }

		/** Return the detached confirmed graph, which callers must leave unchanged. */
		public Snapshot confirmed() { return confirmed; }

		/** Return edits retained for review after a rejection. */
		public List<SyncEdit> drafts() { return new ArrayList<>(drafts); }

		/** Clear the reviewed conflict drafts. */
		public void clearDrafts() { drafts.clear(); }

		/** Return items visible through the current local preview of this publication. */
		private Set<Item> visible() {
			Item root = items.get(rootId());
			return root == null ? Collections.emptySet() : root.reachableItems();
		}

		/** Return whether this instance is known to this publication, including after an unlink. */
		public boolean knows(Item item) { return items.get(item.id()) == item; }

		/** Return whether edits to this item can be sent through this URL. */
		public boolean reaches(Item item) { return knows(item) && visible().contains(item); }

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

	/** Return pending actions in device order, including actions made through overlapping shares. */
	private List<QueuedAction> orderedActions() {
		Map<String, QueuedAction> byId = new LinkedHashMap<>();
		for (Subscription view : subscriptions.values()) {
			for (Action action : view.pending) byId.put(action.opId(), new QueuedAction(view, action));
		}
		if (outboxOrder == null) outboxOrder = new ArrayList<>(byId.keySet());
		List<QueuedAction> result = new ArrayList<>();
		for (String id : outboxOrder) {
			QueuedAction queued = byId.remove(id);
			if (queued != null) result.add(queued);
		}
		result.addAll(byId.values());
		return result;
	}

	/** Plan sends in outbox order, followed by refreshes for other eligible subscriptions. */
	public List<SyncBatch> syncPlan(Collection<Subscription> eligible, int limit) {
		List<SyncBatch> result = new ArrayList<>();
		Set<Subscription> refresh = new LinkedHashSet<>(eligible);
		SyncBatch batch = null;
		int remaining = limit;
		for (QueuedAction queued : orderedActions()) {
			if (remaining == 0) break;
			if (!eligible.contains(queued.subscription)) continue;
			if (batch == null || batch.subscription != queued.subscription) {
				batch = new SyncBatch(queued.subscription);
				result.add(batch);
			}
			batch.actions.add(queued.action);
			refresh.remove(queued.subscription);
			remaining--;
		}
		for (Subscription view : refresh) {
			if (view.pending.isEmpty()) result.add(new SyncBatch(view));
		}
		return result;
	}

	/** Queue an action with its durable position in the device's outbox. */
	private void enqueue(Subscription subscription, Action action) {
		if (outboxOrder == null) orderedActions();
		subscription.pending.add(action);
		outboxOrder.add(action.opId());
	}

	/** Return subscriptions with shared items at or under the current view. */
	public Collection<Subscription> subscriptionsInView(Item current) {
		List<Subscription> result = new ArrayList<>();
		if (subscriptions.isEmpty()) return result;
		Set<Item> reachable = current.reachableItems();
		for (Subscription subscription : subscriptions.values()) {
			if (!Collections.disjoint(reachable, subscription.visible())) result.add(subscription);
		}
		return result;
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
			if (subscription.reaches(item)) return subscription;
		}
		return null;
	}

	/** Find the subscription whose URL names this exact shared item. */
	public Subscription publishedRoot(Item item) {
		for (Subscription subscription : subscriptions.values()) {
			if (subscription.publishes(item) && subscription.knows(item)) return subscription;
		}
		return null;
	}

	/** Find the local instance of a server item already known through another root. */
	private Item knownItem(String id) {
		for (Subscription subscription : subscriptions.values()) {
			Item item = subscription.items.get(id);
			if (item != null) return item;
		}
		return null;
	}

	/** Share newly visible instances with every root that now reaches them. */
	private void rememberVisibleItems() {
		for (Subscription subscription : subscriptions.values()) {
			for (Item item : subscription.visible()) subscription.items.put(item.id(), item);
		}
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
		if (outboxOrder != null) {
			for (Action action : subscription.pending) outboxOrder.remove(action.opId());
		}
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
			if (Collections.disjoint(subscription.visible(), reachable)) changed |= forget(subscription);
		}
		return changed;
	}

	/** Return whether detaching the given links would discard pending edits. */
	boolean losesPendingEdits(Set<Item> reachable) {
		for (Subscription subscription : subscriptions.values()) {
			if (!subscription.pending.isEmpty() && Collections.disjoint(subscription.visible(), reachable)) {
				return true;
			}
		}
		return false;
	}

	/** Return whether any registered publication has operations waiting to be sent. */
	public boolean hasPending() {
		for (Subscription subscription : subscriptions.values()) {
			if (subscription.refreshRequired || !subscription.pending.isEmpty()) return true;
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
				for (String id : item.linkIds(child)) copy.addSharedKid(detached.get(child.id()), id);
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
			if (!child.id().equals(other.id()) || !left.linkIds(child).equals(right.linkIds(other))) return false;
		}
		return true;
	}

	/** Open one publication and return the local instance of its root. */
	public Item open(String url, Snapshot snapshot) throws Item.Warning {
		return open(null, url, snapshot);
	}

	/** Open a publication, sharing existing item instances and preserving private attachments. */
	public Item open(Item localRoot, String url, Snapshot snapshot) throws Item.Warning {
		checkServer(originOf(url));
		checkRoot(url, snapshot);
		if (snapshot.items.isEmpty()) throw new Item.Warning("This published item was removed.");
		Subscription existing = subscriptions.get(url);
		if (existing != null) return existing.items.get(snapshot.root);

		Map<String, Item> items = new LinkedHashMap<>(snapshot.items);
		boolean overlaps = false;
		for (Item incoming : snapshot.items.values()) {
			Item existingItem = knownItem(incoming.id());
			if (existingItem != null) {
				if (existingItem.removeWhenComplete() != incoming.removeWhenComplete()) {
					throw new Item.Warning("An item type changed on the server.");
				}
				overlaps = true;
				items.put(incoming.id(), existingItem);
			}
		}
		if (overlaps) {
			for (Item incoming : snapshot.items.values()) {
				if (items.get(incoming.id()) == incoming) {
					Item local = Item.sharedItem(incoming.id());
					local.setRemoveOnFulfill(incoming.removeWhenComplete());
					items.put(incoming.id(), local);
				}
			}
		}
		Subscription subscription = new Subscription(url, items);
		subscriptions.put(url, subscription);
		if (overlaps) {
			acceptSync(localRoot, subscription, snapshot, Collections.emptyMap());
		} else {
			subscription.versions.putAll(snapshot.versions);
		}
		confirmedHome = originOf(url);
		return subscription.items.get(snapshot.root);
	}

	/** Attach a published root locally and update the completion of its private parents. */
	public void attach(Item parent, Item root) {
		parent.addKid(root);
		refreshParents(root, true);
	}

	/** Queue a user action and preview completion, keeping shared links until confirmation. */
	public boolean checkOff(Item item, boolean completed) {
		return checkOff(subscription(item), item, completed);
	}

	/** Queue a completion action through the supplied visible share. */
	public boolean checkOff(Subscription subscription, Item item, boolean completed) {
		if (subscription == null || !isSubscribed(subscription) || !subscription.reaches(item)) return false;
		boolean alreadyComplete = item.isComplete();
		if (completed == alreadyComplete && (!completed || !item.removeWhenComplete())) return false;
		if (completed ? item.hasIncompleteKids() : item.removeWhenComplete()) {
			return false;
		}
		if (alreadyComplete && completed) {
			for (Action pending : subscription.pending) {
				if (pending instanceof Checkoff) {
					Checkoff checkoff = (Checkoff) pending;
					if (checkoff.completed && checkoff.itemId.equals(item.id())) return false;
				}
			}
		}
		String id = UUID.randomUUID().toString();
		Checkoff action = completed ? Checkoff.complete(id, item.id())
				: Checkoff.openItem(id, item.id(), item.completionIds(subscription.versions.get(item.id())));
		enqueue(subscription, action);
		preview(subscription, item, action);
		return true;
	}

	/** Preview a user edit immediately and queue it for sync if its local preconditions hold. */
	public Item queueEdit(Subscription subscription, SyncEdit edit) throws Item.Warning {
		if (!isSubscribed(subscription)) throw new Item.Warning("The shared checklist is unavailable.");
		boolean previewed = previewEdit(subscription, edit, new HashSet<>(), null);
		if (!previewed && edit.kind != SyncEdit.Kind.CONTENT && edit.kind != SyncEdit.Kind.DUE) {
			throw new Item.Warning("This edit cannot be applied to the current checklist.");
		}
		enqueue(subscription, edit);
		rememberVisibleItems();
		return subscription.items.get(edit.itemId);
	}

	/** Apply changed server state and mark all listed actions accepted. */
	public boolean acceptSync(Item localRoot, Subscription subscription, Snapshot snapshot, List<String> resolved)
			throws Item.Warning {
		Map<String, String> outcomes = new LinkedHashMap<>();
		for (String id : resolved) outcomes.put(id, "accepted");
		return acceptSync(localRoot, subscription, snapshot, outcomes);
	}

	/** Install the confirmed graph, save rejected drafts, and replay edits still waiting for a receipt. */
	public boolean acceptSync(Item localRoot, Subscription subscription, Snapshot snapshot,
			Map<String, String> outcomes) throws Item.Warning {
		return acceptSync(localRoot, subscription, snapshot, outcomes, null);
	}

	/** Install a sync reply and advance its cursor with the confirmed graph and outbox. */
	public boolean acceptSync(Item localRoot, Subscription subscription, Snapshot snapshot,
			Map<String, String> outcomes, String cursor) throws Item.Warning {
		if (!isSubscribed(subscription)) return false;
		checkRoot(subscription.url, snapshot);
		if (!subscription.refreshRequired && outcomes.isEmpty()) {
			if (cursor != null) {
				if (cursor.equals(subscription.cursor)) return false;
				if (snapshot == subscription.confirmed) {
					subscription.cursor = cursor;
					return true;
				}
			} else if (subscription.cursor == null && snapshot.versions.equals(subscription.versions)) {
				return false;
			}
		}

		Map<String, Item> localDrafts = new LinkedHashMap<>();
		for (Action pending : subscription.pending) {
			if (pending instanceof SyncEdit) {
				SyncEdit edit = (SyncEdit) pending;
				if (edit.kind == SyncEdit.Kind.CREATE && !snapshot.items.containsKey(edit.itemId)) {
					Item draft = subscription.items.get(edit.itemId);
					if (draft != null) localDrafts.put(edit.itemId, draft);
				}
			}
		}
		Map<String, List<Item>> children = new LinkedHashMap<>();
		Map<String, List<List<String>>> links = new LinkedHashMap<>();
		for (Item item : snapshot.items.values()) {
			Item local = knownItem(item.id());
			if (local != null && item.removeWhenComplete() != local.removeWhenComplete()) {
				throw new Item.Warning("An item type changed on the server. Pending edits are saved.");
			}
			List<Item> ordered = orderedChildren(item);
			children.put(item.id(), ordered);
			List<List<String>> ids = new ArrayList<>();
			for (Item child : ordered) ids.add(item.linkIds(child));
			links.put(item.id(), ids);
		}

		subscription.refreshRequired = false;
		boolean removedRoot = snapshot.items.isEmpty();
		Set<Item> retired = new HashSet<>();
		for (Item item : subscription.items.values()) {
			boolean retiredHere = snapshot.retiredItems.contains(item.id())
					|| (removedRoot && subscription.publishes(item));
			if (retiredHere) retired.add(item);
			if (retiredHere || children.containsKey(item.id()) || localDrafts.containsKey(item.id())) {
				for (Item child : orderedChildren(item)) item.detachKid(child);
			}
		}
		for (Item item : snapshot.items.values()) {
			if (!subscription.items.containsKey(item.id())) {
				Item local = knownItem(item.id());
				if (local == null) {
					local = Item.sharedItem(item.id());
					local.setRemoveOnFulfill(item.removeWhenComplete());
				} else {
					for (Item child : orderedChildren(local)) local.detachKid(child);
				}
				subscription.items.put(item.id(), local);
			}
		}
		copyConfirmedFields(subscription, snapshot);
		for (Map.Entry<String, List<Item>> entry : children.entrySet()) {
			Item parent = subscription.items.get(entry.getKey());
			List<List<String>> ids = links.get(entry.getKey());
			for (int i = 0; i < entry.getValue().size(); i++) {
				Item child = subscription.items.get(entry.getValue().get(i).id());
				for (String id : ids.get(i)) parent.addSharedKid(child, id);
			}
		}
		for (Item item : retired) item.applySharedCompleted(true);
		List<Item> completedOneShots = new ArrayList<>(retired);
		for (Item entry : snapshot.items.values()) {
			Item item = subscription.items.get(entry.id());
			if (item.removeWhenComplete() && item.isComplete()) completedOneShots.add(item);
		}
		for (Item item : completedOneShots) {
			Set<Item> privateParents = new HashSet<>();
			for (Item parent : item.parents()) {
				if (subscription.items.get(parent.id()) != parent && subscription(parent) == null) {
					privateParents.add(parent);
				}
			}
			if (localRoot != null) {
				for (Item parent : item.detachCompletedLinks(localRoot, privateParents)) refreshPrivateItem(parent);
			}
		}
		for (Item item : retired) {
			List<Item> sharedParents = new ArrayList<>();
			for (Item parent : item.parents()) if (knownItem(parent.id()) == parent) sharedParents.add(parent);
			for (Item parent : sharedParents) parent.detachKid(item);
			for (Subscription view : subscriptions.values()) view.items.remove(item.id());
		}
		for (String id : localDrafts.keySet()) subscription.items.remove(id);
		for (Item item : subscription.visible()) refreshParents(item, true);

		for (Iterator<Action> it = subscription.pending.iterator(); it.hasNext();) {
			Action pending = it.next();
			if (outcomes.containsKey(pending.opId())) {
				if (pending instanceof SyncEdit && !outcomes.get(pending.opId()).equals("accepted")) {
					subscription.drafts.add((SyncEdit) pending);
				}
				it.remove();
				if (outboxOrder != null) outboxOrder.remove(pending.opId());
			}
		}
		replayPending(subscription, snapshot.items.keySet(), localDrafts);
		rememberVisibleItems();
		subscription.confirmed = cursor == null ? null : snapshot;
		subscription.cursor = cursor;
		if (removedRoot) forget(subscription);
		return true;
	}

	/** Restore pending previews in device order across the URLs that share refreshed items. */
	private void replayPending(Subscription refreshed, Set<String> updated, Map<String, Item> localDrafts) {
		Set<String> affected = new HashSet<>(updated);
		Map<Subscription, Set<String>> removedLinks = new LinkedHashMap<>();
		for (QueuedAction queued : orderedActions()) {
			Subscription view = queued.subscription;
			if (queued.action instanceof Checkoff) {
				Checkoff checkoff = (Checkoff) queued.action;
				Item item = view.items.get(checkoff.itemId);
				if ((view == refreshed || affected.contains(checkoff.itemId)) && view.visible().contains(item)) {
					preview(view, item, checkoff);
				}
				continue;
			}
			SyncEdit edit = (SyncEdit) queued.action;
			if (view != refreshed && !affected.contains(edit.target())) continue;
			Item draft = localDrafts.get(edit.itemId);
			if (draft == null && edit.kind == SyncEdit.Kind.CREATE && view != refreshed) draft = view.items.get(edit.itemId);
			Set<String> removed = removedLinks.get(view);
			if (removed == null) {
				removed = new HashSet<>();
				removedLinks.put(view, removed);
			}
			if (previewEdit(view, edit, removed, draft) && draft != null) affected.add(draft.id());
		}
	}

	/** Rebase a pending edit on the current view without changing confirmed versions. */
	private boolean previewEdit(Subscription subscription, SyncEdit edit, Set<String> retiredLinks, Item draft) {
		Map<String, String> versions = new LinkedHashMap<>(subscription.versions);
		versions.remove(edit.target());
		Snapshot view = new Snapshot(subscription.rootId(), subscription.items, versions);
		if (!edit.apply(view, retiredLinks).equals("accepted")) return false;
		if (edit.parentId != null && edit.opId.equals(versions.get(edit.parentId))) {
			previewParent(subscription.items.get(edit.parentId), edit.opId);
		}
		return true;
	}

	/** Update a parent after previewing a shared attachment edit. */
	private void previewParent(Item parent, String actionId) {
		boolean done = parent.childrenComplete();
		if (done == parent.isComplete() || (parent.removeWhenComplete() && parent.isComplete())) return;
		parent.applyCompletionIds(done ? Collections.singleton(inferredCompletionId(actionId, parent.id()))
				: Collections.emptySet());
		refreshParents(parent, false, actionId);
	}

	/** Copy the authoritative item fields and completion versions. */
	private static void copyConfirmedFields(Subscription subscription, Snapshot snapshot) {
		for (Item item : snapshot.items.values()) {
			Item local = subscription.items.get(item.id());
			Set<String> ids = item.completionIds(snapshot.versions.get(item.id()));
			copyFields(item, local);
			local.applyCompletionIds(ids);
		}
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

	/** Preview a pending action against the IDs in the current local view. */
	private void preview(Subscription subscription, Item item, Checkoff action) {
		boolean wasComplete = item.isComplete();
		item.applyCompletionIds(action.applyTo(item.completionIds(subscription.versions.get(item.id()))));
		if (wasComplete != item.isComplete()) refreshParents(item, false, action.opId);
	}

	private void refreshParents(Item item, boolean privateOnly) {
		refreshParents(item, privateOnly, null);
	}

	/** Preview inferred completions with the same IDs the server will use. */
	private void refreshParents(Item item, boolean privateOnly, String actionId) {
		for (Item parent : item.parents()) {
			boolean published = subscription(parent) != null;
			if (parent.isRoot() && !published) continue;
			if (published && (privateOnly || (parent.removeWhenComplete() && parent.isComplete()))) continue;
			boolean done = parent.childrenComplete();
			if (parent.isComplete() != done) {
				if (published && actionId != null) {
					String id = inferredCompletionId(actionId, parent.id());
					parent.applyCompletionIds(done ? Collections.singleton(id) : Collections.emptySet());
				} else {
					parent.applySharedCompleted(done);
				}
				refreshParents(parent, privateOnly, actionId);
			}
		}
	}
}
