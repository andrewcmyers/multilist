package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.server.PublicationStore.View;
import edu.cornell.cs.multilist.server.StoreRows.Changes;
import edu.cornell.cs.multilist.server.StoreRows.CompletionRow;
import edu.cornell.cs.multilist.server.StoreRows.EntryRow;
import edu.cornell.cs.multilist.server.StoreRows.ItemRow;
import edu.cornell.cs.multilist.server.StoreRows.LinkRow;
import edu.cornell.cs.multilist.server.StoreRows.Receipt;
import edu.cornell.cs.multilist.server.StoreRows.VisibilityRow;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The part of the store that one transaction has read, as linked items, and the changes the
 * transaction makes to them. Rows are read by key when they are first needed and kept only for the
 * transaction, so the store sees every read.
 *
 * <p>Not every link of a loaded item is loaded. An item's children are all attached once its
 * children are loaded, and its parents once its parents are loaded; the methods that walk the
 * graph load what they walk. The children of an item that exists in the store must be loaded
 * before they are changed.
 */
final class TransactionGraph {
	private final View view;
	/** The live items read or created, by ID. */
	final LinkedHashMap<String, Item> items = new LinkedHashMap<>();
	/** The version of each live item. */
	final LinkedHashMap<String, String> versions = new LinkedHashMap<>();
	/** The item rows as read, by ID; null for an ID that the store does not have. */
	private final Map<String, ItemRow> read = new HashMap<>();
	/** The items this transaction created. */
	private final Set<String> created = new HashSet<>();
	/** The stamp of each item's row, the transaction's own once it has saved a change to the row. */
	private final Map<String, Long> stamps = new HashMap<>();
	/** The completion IDs of each live item as read: ID to whether it is cleared. */
	private final Map<String, Map<String, Boolean>> readCompletions = new HashMap<>();
	/** The cleared completion IDs of each live item. */
	private final Map<String, Set<String>> cleared = new HashMap<>();
	/** The child links as read of each item whose children are loaded. */
	private final Map<String, List<LinkRow>> readLinks = new HashMap<>();
	private final Map<String, Long> linkStamps = new HashMap<>();
	private final Set<String> parentsLoaded = new HashSet<>();
	/** The link IDs whose existence has been checked, and those found retired. */
	private final Set<String> checkedLinks = new HashSet<>(), readRetiredLinks = new HashSet<>();
	/** Removed link IDs known to this transaction, including those it removes. */
	final Set<String> retiredLinks = new HashSet<>();
	/** The entry points as read and as changed, by ID, with null for an item checked and found not to be one. */
	private final Map<String, EntryRow> readEntries = new HashMap<>(), entries = new HashMap<>();
	/** The retirements visible to each entry point, as read, with their stamps. */
	private final Map<String, Map<String, Long>> visible = new HashMap<>();
	/** The retirements this transaction makes, with the entry points that could see each. */
	private final Map<String, ItemRow> retiring = new LinkedHashMap<>();
	private final Map<String, List<String>> retiringRoots = new HashMap<>();
	private final List<Receipt> receipts = new ArrayList<>();
	/** The user whose space the items and links this transaction adds use, or null if none. */
	private final String owner;
	private boolean saved;

	/** Read and change the store through view, adding items and links that use the space of owner, if not null. */
	TransactionGraph(View view, String owner) {
		this.view = view;
		this.owner = owner;
	}

	/** Return the live item id, reading it if necessary, or null if it is retired or absent. */
	Item item(String id) throws SQLException {
		load(List.of(id));
		return items.get(id);
	}

	/** Return whether the item id was retired, by an earlier transaction or this one. */
	boolean retired(String id) throws SQLException {
		load(List.of(id));
		if (retiring.containsKey(id)) return true;
		ItemRow row = read.get(id);
		return row != null && row.retired();
	}

	/** Return the action that retired id and its item, or null if id is not retired. */
	ItemRow retirement(String id) throws SQLException {
		if (!retired(id)) return null;
		return retiring.containsKey(id) ? retiring.get(id) : read.get(id);
	}

	/** Read the item rows of ids that have not been read. */
	void load(Collection<String> ids) throws SQLException {
		List<String> needed = new ArrayList<>();
		for (String id : ids) if (!read.containsKey(id) && !created.contains(id) && !needed.contains(id)) needed.add(id);
		if (needed.isEmpty()) return;
		Map<String, ItemRow> rows = view.items(needed);
		List<String> live = new ArrayList<>();
		for (String id : needed) {
			ItemRow row = rows.get(id);
			read.put(id, row);
			if (row != null && !row.retired()) live.add(id);
		}
		Map<String, Map<String, Boolean>> completions = new HashMap<>();
		for (String id : live) completions.put(id, new TreeMap<>());
		if (!live.isEmpty()) {
			for (CompletionRow row : view.completions(live)) completions.get(row.item()).put(row.completionId(), row.cleared());
		}
		for (String id : live) {
			ItemRow row = rows.get(id);
			Item item = Item.sharedItem(id);
			item.setName(row.name());
			item.setNote(row.note());
			item.setDueDate(row.due() == null ? null : new MilliDate(row.due()));
			item.setRemoveOnFulfill(row.oneShot());
			Set<String> active = new TreeSet<>(), clearedIds = new TreeSet<>();
			for (Map.Entry<String, Boolean> completion : completions.get(id).entrySet()) {
				(completion.getValue() ? clearedIds : active).add(completion.getKey());
			}
			item.applyCompletionIds(active);
			items.put(id, item);
			versions.put(id, row.version());
			stamps.put(id, row.stamp());
			readCompletions.put(id, completions.get(id));
			cleared.put(id, clearedIds);
		}
	}

	/** Add item, which this transaction created with the given version, with no links in the store. */
	void create(Item item, String version) {
		String id = item.id();
		items.put(id, item);
		versions.put(id, version);
		created.add(id);
		parentsLoaded.add(id);
		cleared.put(id, new TreeSet<>());
	}

	/** Return the cleared completion IDs of the live item id, which may be changed. */
	Set<String> cleared(String id) {
		return cleared.computeIfAbsent(id, ignored -> new TreeSet<>());
	}

	private boolean childrenLoaded(Item item) {
		return created.contains(item.id()) || readLinks.containsKey(item.id());
	}

	/** Attach all the child links of the given items. */
	private void loadChildren(Collection<Item> parents) throws SQLException {
		List<String> needed = new ArrayList<>();
		for (Item parent : parents) if (!childrenLoaded(parent) && !needed.contains(parent.id())) needed.add(parent.id());
		if (needed.isEmpty()) return;
		List<LinkRow> rows = view.linksFrom(needed);
		List<String> children = new ArrayList<>();
		for (LinkRow row : rows) children.add(row.child());
		load(children);
		for (String id : needed) readLinks.put(id, new ArrayList<>());
		for (LinkRow row : rows) {
			Item child = items.get(row.child());
			if (child == null) throw new IllegalStateException("A link names an item that is not live.");
			items.get(row.parent()).addSharedKid(child, row.id());
			readLinks.get(row.parent()).add(row);
			linkStamps.put(row.id(), row.stamp());
		}
	}

	/** Load everything that the live item root reaches, with all of their children. */
	void loadReachable(Item root) throws SQLException {
		Set<Item> visited = new HashSet<>();
		visited.add(root);
		List<Item> level = List.of(root);
		while (!level.isEmpty()) {
			loadChildren(level);
			List<Item> next = new ArrayList<>();
			for (Item parent : level) for (Item child : parent) if (visited.add(child)) next.add(child);
			level = next;
		}
	}

	/** Load every ancestor of item, with all of their children, and return item with its ancestors. */
	Set<Item> loadAncestors(Item item) throws SQLException {
		Set<Item> visited = new HashSet<>();
		visited.add(item);
		List<Item> level = List.of(item);
		while (!level.isEmpty()) {
			List<String> needed = new ArrayList<>();
			for (Item child : level) if (!parentsLoaded.contains(child.id())) needed.add(child.id());
			if (!needed.isEmpty()) {
				List<String> parentIds = new ArrayList<>();
				for (LinkRow row : view.linksTo(needed)) parentIds.add(row.parent());
				load(parentIds);
				List<Item> parents = new ArrayList<>();
				for (String id : parentIds) parents.add(Objects.requireNonNull(items.get(id), "A link names a retired parent."));
				loadChildren(parents);
				parentsLoaded.addAll(needed);
			}
			List<Item> next = new ArrayList<>();
			for (Item child : level) for (Item parent : child.parents()) if (visited.add(parent)) next.add(parent);
			level = next;
		}
		return visited;
	}

	/** Return which of the given items are entry points. */
	private Set<String> entryPointsAmong(Collection<String> ids) throws SQLException {
		List<String> needed = new ArrayList<>();
		for (String id : ids) if (!entries.containsKey(id) && !created.contains(id)) needed.add(id);
		if (!needed.isEmpty()) {
			Map<String, EntryRow> rows = view.entryPoints(needed);
			for (String id : needed) {
				readEntries.put(id, rows.get(id));
				entries.put(id, rows.get(id));
			}
		}
		Set<String> found = new TreeSet<>();
		for (String id : ids) if (entries.get(id) != null) found.add(id);
		return found;
	}

	/** Return whether some entry point reaches item. */
	boolean live(Item item) throws SQLException {
		return !entryPointsAbove(item).isEmpty();
	}

	/** Return the entry points that reach item, in order. */
	Set<String> entryPointsAbove(Item item) throws SQLException {
		List<String> ids = new ArrayList<>();
		for (Item ancestor : loadAncestors(item)) ids.add(ancestor.id());
		return entryPointsAmong(ids);
	}

	/** Return whether some entry point reaches item without passing through excluded. */
	boolean reachableAvoiding(Item item, Item excluded) throws SQLException {
		loadAncestors(item);
		Set<Item> visited = new HashSet<>();
		Deque<Item> remaining = new ArrayDeque<>();
		remaining.add(item);
		List<String> ids = new ArrayList<>();
		while (!remaining.isEmpty()) {
			Item next = remaining.remove();
			if (next == excluded || !visited.add(next)) continue;
			ids.add(next.id());
			for (Item parent : next.parents()) remaining.add(parent);
		}
		return !entryPointsAmong(ids).isEmpty();
	}

	/**
	 * Return the entry point id, recording it if it is not one yet. A transaction that writes locks
	 * it, which orders the writes through one link: call this before reading anything else, so that
	 * they wait here rather than deadlock over what they read.
	 */
	EntryRow enter(String id) throws SQLException {
		if (view.writes() && !entries.containsKey(id) && !created.contains(id)) {
			EntryRow row = view.lockEntryPoint(id);
			readEntries.put(id, row);
			entries.put(id, row);
		}
		entryPointsAmong(List.of(id));
		EntryRow entry = entries.get(id);
		if (entry == null) {
			entry = new EntryRow(id, System.currentTimeMillis(), -1, 0);
			entries.put(id, entry);
		}
		return entry;
	}

	/** Record the operations that the entry point id has used in the minute. */
	void setRate(String id, long minute, int used) {
		EntryRow entry = entries.get(id);
		entries.put(id, new EntryRow(id, entry.since(), minute, used));
	}

	/** Return the retirements that the entry point root could see, with their stamps. */
	Map<String, Long> visibleRetirements(String root) throws SQLException {
		Map<String, Long> found = visible.get(root);
		if (found == null) {
			found = new TreeMap<>(view.retirementsVisibleTo(root));
			visible.put(root, found);
		}
		Map<String, Long> result = new TreeMap<>(found);
		for (Map.Entry<String, List<String>> retirement : retiringRoots.entrySet()) {
			if (retirement.getValue().contains(root)) result.put(retirement.getKey(), retiring.get(retirement.getKey()).stamp());
		}
		return result;
	}

	/** Return whether the item id is retired and was visible through the entry point root. */
	boolean visibleRetirement(String root, String id) throws SQLException {
		return visibleRetirements(root).containsKey(id);
	}

	/** Return the given receipts. */
	Map<String, Receipt> receipts(Collection<String> opIds) throws SQLException {
		return view.receipts(opIds);
	}

	void addReceipt(Receipt receipt) {
		receipts.add(receipt);
	}

	/**
	 * Return which of the given link IDs the store had used, live or removed, when the transaction began. The parents of the
	 * live links are loaded with their children, so SyncEdit sees those links.
	 */
	Set<String> usedLinks(Collection<String> ids) throws SQLException {
		List<String> needed = new ArrayList<>();
		for (String id : ids) if (checkedLinks.add(id)) needed.add(id);
		if (!needed.isEmpty()) {
			List<LinkRow> live = view.links(needed);
			List<String> parents = new ArrayList<>();
			for (LinkRow row : live) parents.add(row.parent());
			load(parents);
			List<Item> parentItems = new ArrayList<>();
			for (String id : parents) parentItems.add(items.get(id));
			loadChildren(parentItems);
			Set<String> removed = view.retiredLinks(needed);
			readRetiredLinks.addAll(removed);
			retiredLinks.addAll(removed);
		}
		Set<String> used = new HashSet<>();
		for (String id : ids) if (retiredLinks.contains(id) || linkStamps.containsKey(id)) used.add(id);
		return used;
	}

	/** Retire item, which opId on actionItem completed, announcing it to roots. Its links must already be removed. */
	void retire(Item item, String opId, String actionItem, List<String> roots) {
		String id = item.id();
		items.remove(id);
		versions.remove(id);
		ItemRow row = read.get(id);
		retiring.put(id, new ItemRow(id, null, null, null, true, null, opId, actionItem,
				row == null ? owner : row.owner(), 0, 0));
		retiringRoots.put(id, roots);
	}

	/** Return the user whose space the live item id uses, or null if none. */
	String ownerOf(String id) {
		if (created.contains(id)) return owner;
		ItemRow row = read.get(id);
		return row == null ? null : row.owner();
	}

	/** Return the graph as seen through the item root. */
	Snapshot scope(String root) {
		return new Snapshot(root, items, versions);
	}

	/** Return the stamp of the live item id's row. */
	long stamp(String id) {
		return stamps.get(id);
	}

	/** Return the stamp of the link id, which the parent reaches and whose children are loaded. */
	long linkStamp(String id) {
		return linkStamps.get(id);
	}

	/**
	 * Write the changes, if there are any, and return true; or return false without writing if
	 * there are changes but the transaction cannot write.
	 */
	boolean save() throws SQLException {
		if (saved) throw new IllegalStateException("A transaction saves its changes once.");
		long stamp = view.writes() ? view.stamp() : 0;
		Changes changes = new Changes();
		Map<String, Long> stamped = new HashMap<>();
		Map<String, Long> newLinkStamps = new HashMap<>();
		for (Item item : items.values()) {
			String id = item.id();
			ItemRow before = read.get(id);
			ItemRow row = new ItemRow(id, item.name(), item.note(), SyncEdit.dueOf(item), item.removeWhenComplete(),
					versions.get(id), null, null, before == null ? owner : before.owner(),
					StoreRows.itemBytes(item.name(), item.note()), stamp);
			boolean linksChanged = diffLinks(id, item, stamp, changes, newLinkStamps);
			boolean completionsChanged = diffCompletions(id, completionsOf(item), changes);
			if (created.contains(id)) {
				changes.newItems.add(row);
				stamped.put(id, stamp);
			} else if (!row.sameContent(read.get(id)) || linksChanged || completionsChanged) {
				changes.changedItems.add(row);
				stamped.put(id, stamp);
			}
		}
		for (ItemRow retirement : retiring.values()) {
			String id = retirement.id();
			diffLinks(id, null, stamp, changes, newLinkStamps);
			diffCompletions(id, Map.of(), changes);
			(created.contains(id) ? changes.newItems : changes.changedItems).add(retirement.withStamp(stamp));
			for (String root : retiringRoots.get(id)) changes.visibility.add(new VisibilityRow(id, root));
		}
		for (String link : new TreeSet<>(retiredLinks)) if (!readRetiredLinks.contains(link)) changes.retiredLinks.add(link);
		for (Map.Entry<String, EntryRow> entry : entries.entrySet()) {
			EntryRow old = readEntries.get(entry.getKey()), current = entry.getValue();
			if (current == null || current.equals(old)) continue;
			(old == null ? changes.newEntryPoints : changes.changedEntryPoints).add(current);
		}
		changes.receipts.addAll(receipts);
		if (changes.isEmpty()) return true;
		if (!view.writes()) return false;
		view.write(changes);
		saved = true;
		stamps.putAll(stamped);
		linkStamps.putAll(newLinkStamps);
		for (ItemRow retirement : retiring.values()) retiring.put(retirement.id(), retirement.withStamp(stamp));
		readEntries.putAll(entries);
		readRetiredLinks.addAll(retiredLinks);
		receipts.clear();
		return true;
	}

	/** Return the completion IDs of item, as ID to whether it is cleared. */
	private Map<String, Boolean> completionsOf(Item item) {
		Map<String, Boolean> current = new TreeMap<>();
		for (String id : cleared(item.id())) current.put(id, true);
		for (String id : item.completionIds(versions.get(item.id()))) current.put(id, false);
		return current;
	}

	/** Add the changes from the completion IDs read for the item id to current, and return whether there are any. */
	private boolean diffCompletions(String id, Map<String, Boolean> current, Changes changes) {
		Map<String, Boolean> old = readCompletions.getOrDefault(id, Map.of());
		boolean changed = false;
		for (Map.Entry<String, Boolean> completion : current.entrySet()) {
			Boolean before = old.get(completion.getKey());
			if (Objects.equals(before, completion.getValue())) continue;
			CompletionRow row = new CompletionRow(id, completion.getKey(), completion.getValue());
			(before == null ? changes.newCompletions : changes.changedCompletions).add(row);
			changed = true;
		}
		for (Map.Entry<String, Boolean> completion : old.entrySet()) {
			if (current.containsKey(completion.getKey())) continue;
			changes.removedCompletions.add(new CompletionRow(id, completion.getKey(), completion.getValue()));
			changed = true;
		}
		return changed;
	}

	/**
	 * Add the changes from the child links read for the item id to those of item, or to none if item
	 * is null, and return whether there are any. Items whose children are not loaded are unchanged.
	 */
	private boolean diffLinks(String id, Item item, long stamp, Changes changes, Map<String, Long> newLinkStamps) {
		if (!created.contains(id) && !readLinks.containsKey(id)) return false;
		Map<String, LinkRow> old = new HashMap<>();
		for (LinkRow row : readLinks.getOrDefault(id, List.of())) old.put(row.id(), row);
		Set<String> kept = new HashSet<>();
		boolean changed = false;
		int position = 0;
		if (item != null) {
			for (Item child : item.orderedKids()) {
				for (String link : item.linkIds(child)) {
					LinkRow before = old.get(link);
					kept.add(link);
					if (before == null) {
						changes.newLinks.add(new LinkRow(link, id, child.id(), position, owner, stamp));
						newLinkStamps.put(link, stamp);
						changed = true;
					} else if (before.position() != position || !before.child().equals(child.id())) {
						changes.movedLinks.add(new LinkRow(link, id, child.id(), position, before.owner(), before.stamp()));
						changed = true;
					}
					position++;
				}
			}
		}
		for (String link : old.keySet()) {
			if (kept.contains(link)) continue;
			changes.removedLinks.add(link);
			changed = true;
		}
		return changed;
	}
}
