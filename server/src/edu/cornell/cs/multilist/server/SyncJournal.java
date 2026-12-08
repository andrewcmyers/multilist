package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.sharing.Wire;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

/** Bounded history of committed record changes for one stored graph. */
final class SyncJournal {
	private static final int LIMIT = 128;

	private SyncJournal() {}

	/** Give a newly published or pre-journal graph its initial revision. */
	static void initialize(JSONObject entry) {
		if (!entry.has("revision")) entry.put("revision", UUID.randomUUID().toString());
	}

	/** Derive an opaque cursor usable only through the given published root. */
	static String cursor(String root, JSONObject entry) {
		return cursor(root, entry.getString("revision"));
	}

	private static String cursor(String root, String revision) {
		return UUID.nameUUIDFromBytes((root + ":" + revision).getBytes(StandardCharsets.UTF_8)).toString();
	}

	/** Store the changes between two committed graphs with the new state. */
	static void advance(JSONObject prior, JSONObject next, JSONObject current, JSONObject retired) {
		JSONObject previous = prior.optJSONObject("graph");
		if (previous == null) previous = prior.getJSONObject("snapshot");
		Map<String, JSONObject> previousRows = new HashMap<>();
		JSONArray before = previous.getJSONArray("items");
		for (int i = 0; i < before.length(); i++) {
			JSONObject row = before.getJSONObject(i);
			previousRows.put(row.getString("id"), row);
		}
		JSONArray changed = new JSONArray();
		JSONArray after = current.getJSONArray("items");
		for (int i = 0; i < after.length(); i++) {
			JSONObject row = after.getJSONObject(i);
			String item = row.getString("id");
			JSONObject old = previousRows.get(item);
			if (row.similar(old)) continue;
			Set<String> added = linkIds(row);
			if (old != null) added.removeAll(linkIds(old));
			changed.put(new JSONObject().put("id", item).put("added", new JSONArray(added)));
		}

		Set<String> retirements = new TreeSet<>(retired.keySet());
		JSONObject priorRetired = prior.optJSONObject("retired");
		if (priorRetired != null) retirements.removeAll(priorRetired.keySet());
		String revision = prior.getString("revision");
		JSONArray previousHistory = prior.optJSONArray("journal");
		if (changed.isEmpty() && retirements.isEmpty()) {
			next.put("revision", revision).put("journal", previousHistory);
			return;
		}
		JSONArray journal = new JSONArray();
		if (previousHistory != null) {
			for (int i = Math.max(0, previousHistory.length() - LIMIT + 1); i < previousHistory.length(); i++) {
				journal.put(previousHistory.getJSONObject(i));
			}
		}
		journal.put(new JSONObject().put("from", revision).put("changed", changed)
				.put("retired", new JSONArray(retirements)));
		next.put("revision", UUID.randomUUID().toString()).put("journal", journal);
	}

	private static Set<String> linkIds(JSONObject row) {
		Set<String> links = new TreeSet<>();
		JSONArray children = row.getJSONArray("children");
		for (int i = 0; i < children.length(); i++) links.add(children.getJSONObject(i).getString("id"));
		return links;
	}

	/** Return current records affected since the cursor, or null if a full snapshot is needed. */
	static JSONObject download(Snapshot graph, String root, JSONObject entry, String base,
			Predicate<String> visibleRetirement) {
		if (base == null) return null;
		Map<String, Set<String>> changed = new HashMap<>();
		Set<String> retired = new TreeSet<>();
		if (!base.equals(cursor(root, entry))) {
			JSONArray journal = entry.optJSONArray("journal");
			if (journal == null) return null;
			boolean found = false;
			for (int i = 0; i < journal.length(); i++) {
				JSONObject commit = journal.getJSONObject(i);
				found |= base.equals(cursor(root, commit.getString("from")));
				if (!found) continue;
				JSONArray rows = commit.getJSONArray("changed");
				for (int j = 0; j < rows.length(); j++) {
					JSONObject row = rows.getJSONObject(j);
					Set<String> links = changed.computeIfAbsent(row.getString("id"), ignored -> new HashSet<>());
					JSONArray added = row.getJSONArray("added");
					for (int k = 0; k < added.length(); k++) links.add(added.getString(k));
				}
				JSONArray removals = commit.getJSONArray("retired");
				for (int j = 0; j < removals.length(); j++) retired.add(removals.getString(j));
			}
			if (!found) return null;
		}

		Item rootItem = graph.items.get(root);
		List<Item> records = new ArrayList<>();
		if (rootItem != null && !changed.isEmpty()) {
			Set<Item> selected = new HashSet<>();
			Queue<Item> branches = new ArrayDeque<>();
			for (Item item : rootItem.reachableItems()) {
				Set<String> added = changed.get(item.id());
				if (added == null) continue;
				selected.add(item);
				for (Item child : item) {
					if (!Collections.disjoint(added, item.linkIds(child))) branches.add(child);
				}
			}
			Set<Item> visited = new HashSet<>();
			while (!branches.isEmpty()) {
				Item item = branches.remove();
				if (visited.add(item)) for (Item child : item) branches.add(child);
			}
			selected.addAll(visited);
			for (Item item : graph.items.values()) if (selected.contains(item)) records.add(item);
		}
		retired.removeIf(visibleRetirement.negate());
		return Wire.records(new Snapshot(root, graph.items, graph.versions, retired), records);
	}
}
