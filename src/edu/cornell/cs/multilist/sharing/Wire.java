package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** JSON encoding for published snapshots and pending completion operations. */
public final class Wire {
	private Wire() {}

	/** Return the size of a quoted JSON string in UTF-8. */
	public static int textBytes(String text) {
		return JSONObject.quote(text).getBytes(Charset.forName("UTF-8")).length;
	}

	/** Validate and return a canonical UUID. */
	public static String id(String id) throws JSONException {
		try {
			if (UUID.fromString(id).toString().equals(id)) return id;
		} catch (IllegalArgumentException ignored) {
		}
		throw new JSONException("Expected a canonical UUID.");
	}

	/** Encode the graph under a published root. */
	public static JSONObject snapshot(Snapshot snapshot) throws JSONException {
		Item root = snapshot.items.get(snapshot.root);
		Set<Item> reachable = root == null ? Collections.emptySet() : root.reachableItems();
		List<Item> items = new ArrayList<>();
		for (Item item : snapshot.items.values()) if (reachable.contains(item)) items.add(item);
		return records(snapshot, items);
	}

	/** Encode selected current item records and retirement notices for a rooted download. */
	public static JSONObject records(Snapshot snapshot, Iterable<Item> items) throws JSONException {
		JSONObject result = graphJson(snapshot, items);
		if (!snapshot.retiredItems.isEmpty()) result.put("retiredItems", new JSONArray(snapshot.retiredItems));
		return result;
	}

	/** Encode the server's stored graph, including detached items. */
	public static JSONObject storedGraph(Snapshot graph) throws JSONException {
		return graphJson(graph, graph.items.values());
	}

	/** Encode either the visible graph or all stored records. */
	private static JSONObject graphJson(Snapshot snapshot, Iterable<Item> records) throws JSONException {
		JSONArray items = new JSONArray();
		for (Item item : records) {
			JSONArray links = new JSONArray();
			for (Item child : item.orderedKids()) {
				for (String id : item.linkIds(child)) links.put(new JSONObject().put("itemId", child.id()).put("id", id));
			}
			items.put(new JSONObject()
					.put("id", item.id()).put("name", item.name()).put("note", item.note())
					.put("due", item.dueDate() == null ? JSONObject.NULL : item.dueDate().getTimeMillis())
					.put("oneShot", item.removeWhenComplete())
					.put("completed", item.isComplete()).put("version", snapshot.versions.get(item.id()))
					.put("completionIds", new JSONArray(item.completionIds(snapshot.versions.get(item.id()))))
					.put("children", links));
		}
		JSONObject json = new JSONObject().put("root", snapshot.root).put("items", items);
		if (!snapshot.items.containsKey(snapshot.root)) json.put("removed", true);
		return json;
	}

	/** Decode a rooted DAG and reconstruct parent pointers from its validated child links. */
	public static Snapshot snapshot(JSONObject json) throws JSONException {
		return decodeGraph(json, false);
	}

	/** Decode a sync download against the detached snapshot used for the request. */
	public static Snapshot download(JSONObject reply, Snapshot baseline) throws JSONException {
		if (reply.has("snapshot") == reply.has("delta")) throw new JSONException("Expected one sync download.");
		if (reply.has("snapshot")) return snapshot(reply.getJSONObject("snapshot"));

		JSONObject delta = reply.getJSONObject("delta");
		String root = id(delta.getString("root"));
		if (baseline == null || !root.equals(baseline.root) || !baseline.items.containsKey(root)) {
			throw new JSONException("Missing confirmed checklist for incremental sync.");
		}
		JSONArray updates = delta.getJSONArray("items");
		boolean removed = delta.optBoolean("removed");
		if (!removed && updates.length() == 0 && !delta.has("retiredItems")) return baseline;
		Set<String> retired = new LinkedHashSet<>(baseline.retiredItems);
		if (delta.has("retiredItems")) retired.addAll(ids(delta.getJSONArray("retiredItems")));
		JSONObject merged = new JSONObject().put("root", root).put("retiredItems", new JSONArray(retired));
		if (removed) return snapshot(merged.put("removed", true).put("items", updates));

		Map<String, JSONObject> records = new LinkedHashMap<>();
		JSONArray cached = snapshot(baseline).getJSONArray("items");
		for (int i = 0; i < cached.length(); i++) {
			JSONObject row = cached.getJSONObject(i);
			records.put(row.getString("id"), row);
		}
		Set<String> received = new HashSet<>();
		for (int i = 0; i < updates.length(); i++) {
			JSONObject row = updates.getJSONObject(i);
			String item = id(row.getString("id"));
			if (!received.add(item)) throw new JSONException("Duplicate item.");
			records.put(item, row);
		}

		JSONArray visibleRecords = new JSONArray();
		Set<String> visible = new HashSet<>();
		Queue<String> pending = new ArrayDeque<>();
		pending.add(root);
		while (!pending.isEmpty()) {
			String item = pending.remove();
			if (!visible.add(item)) continue;
			JSONObject row = records.get(item);
			if (row == null) throw new JSONException("Missing child item.");
			visibleRecords.put(row);
			JSONArray links = row.getJSONArray("children");
			for (int i = 0; i < links.length(); i++) pending.add(links.getJSONObject(i).getString("itemId"));
		}
		if (!visible.containsAll(received)) throw new JSONException("Unreachable item in sync download.");
		return snapshot(merged.put("items", visibleRecords));
	}

	/** Decode the server's stored DAG, which can include detached items. */
	public static Snapshot storedGraph(JSONObject json) throws JSONException {
		return decodeGraph(json, true);
	}

	/** Read item and link records, validating the complete DAG before installing links. */
	private static Snapshot decodeGraph(JSONObject json, boolean stored) throws JSONException {
		String root = id(json.getString("root"));
		Map<String, Item> items = new LinkedHashMap<>();
		Map<String, String> versions = new LinkedHashMap<>();
		Map<String, Map<String, String>> outgoing = new LinkedHashMap<>();
		Set<String> linkIds = new HashSet<>();
		JSONArray rows = json.getJSONArray("items");
		for (int i = 0; i < rows.length(); i++) {
			JSONObject row = rows.getJSONObject(i);
			String itemId = id(row.getString("id"));
			Item item = Item.sharedItem(itemId);
			item.setName(row.getString("name"));
			item.setNote(row.getString("note"));
			item.setDueDate(row.isNull("due") ? null : new MilliDate(row.getLong("due")));
			if (row.has("oneShot")) item.setRemoveOnFulfill(row.getBoolean("oneShot"));
			String version = id(row.getString("version"));
			boolean completed = row.getBoolean("completed");
			List<String> completions = row.has("completionIds") ? ids(row.getJSONArray("completionIds"))
					: completed ? Collections.singletonList(version) : Collections.emptyList();
			if (completed == completions.isEmpty()) throw new JSONException("Inconsistent completion state.");
			item.applyCompletionIds(completions);
			if (items.put(itemId, item) != null) throw new JSONException("Duplicate item.");
			versions.put(itemId, version);

			Map<String, String> links = new LinkedHashMap<>();
			JSONArray edges = row.getJSONArray("children");
			for (int j = 0; j < edges.length(); j++) {
				JSONObject edge = edges.getJSONObject(j);
				String child = id(edge.getString("itemId"));
				String link = id(edge.getString("id"));
				links.put(link, child);
				if (!linkIds.add(link)) throw new JSONException("Duplicate link ID.");
			}
			outgoing.put(itemId, links);
		}
		boolean removed = json.optBoolean("removed");
		if (removed == items.containsKey(root) || (removed && !stored && !items.isEmpty())) {
			throw new JSONException("Invalid checklist root.");
		}
		validateGraph(root, outgoing, stored);
		for (Map.Entry<String, Map<String, String>> row : outgoing.entrySet()) {
			Item parent = items.get(row.getKey());
			for (Map.Entry<String, String> edge : row.getValue().entrySet()) {
				parent.addSharedKid(items.get(edge.getValue()), edge.getKey());
			}
		}
		Set<String> retired = json.has("retiredItems") ? new HashSet<>(ids(json.getJSONArray("retiredItems")))
				: Collections.emptySet();
		if (!Collections.disjoint(retired, items.keySet())) throw new JSONException("A retired item is still live.");
		return new Snapshot(root, items, versions, retired);
	}

	/** Require a parentless root and a topological traversal that visits every item from it. */
	private static void validateGraph(String root, Map<String, Map<String, String>> outgoing, boolean stored)
			throws JSONException {
		Map<String, Integer> incoming = new HashMap<>();
		for (String item : outgoing.keySet()) incoming.put(item, 0);
		for (Map<String, String> links : outgoing.values()) {
			for (String child : links.values()) {
				Integer parents = incoming.get(child);
				if (parents == null) throw new JSONException("Missing child item.");
				incoming.put(child, parents + 1);
			}
		}
		if (incoming.containsKey(root) && incoming.get(root) != 0) throw new JSONException("Checklist root has a parent.");
		Queue<String> ready = new ArrayDeque<>();
		if (stored) {
			for (String item : incoming.keySet()) if (incoming.get(item) == 0) ready.add(item);
		} else if (incoming.containsKey(root)) {
			ready.add(root);
		}
		int visited = 0;
		while (!ready.isEmpty()) {
			String parent = ready.remove();
			visited++;
			for (String child : outgoing.get(parent).values()) {
				int remaining = incoming.get(child) - 1;
				incoming.put(child, remaining);
				if (remaining == 0) ready.add(child);
			}
		}
		if (visited != outgoing.size()) throw new JSONException("Checklist has a cycle or unreachable items.");
	}

	/** Encode an ordered batch using the original operation IDs. */
	public static JSONArray actions(List<? extends Action> operations) throws JSONException {
		JSONArray batch = new JSONArray();
		for (Action op : operations) batch.put(operation(op));
		return batch;
	}

	/** Encode a check-off or reopen with its original action ID. */
	public static JSONObject operation(Action action) throws JSONException {
		if (action instanceof SyncEdit) return edit((SyncEdit) action);
		Checkoff op = (Checkoff) action;
		JSONObject json = new JSONObject().put("opId", op.opId).put("itemId", op.itemId)
				.put("type", op.completed ? "completeItem" : "openItem");
		if (!op.completed) json.put("observedCompletionIds", new JSONArray(op.observedCompletionIds()));
		return json;
	}

	/** Decode one supported completion action. */
	public static Checkoff checkoff(JSONObject json) throws JSONException {
		String type = json.getString("type");
		String opId = id(json.getString("opId"));
		String itemId = id(json.getString("itemId"));
		if (type.equals("completeItem") && json.length() == 3) return Checkoff.complete(opId, itemId);
		if (type.equals("openItem") && json.length() == 4) {
			return Checkoff.openItem(opId, itemId, ids(json.getJSONArray("observedCompletionIds")));
		}
		throw new JSONException("Invalid completion action.");
	}

	/** Encode an editing action with precisely its declared fields. */
	private static JSONObject edit(SyncEdit edit) throws JSONException {
		JSONObject json = new JSONObject().put("opId", edit.opId);
		switch (edit.kind) {
			case CREATE:
				return json.put("type", "createItem").put("itemId", edit.itemId).put("parentId", edit.parentId)
						.put("linkId", edit.linkId).put("initialValues", new JSONObject().put("name", edit.name)
								.put("note", edit.note).put("due", nullable(edit.afterDue)).put("oneShot", edit.oneShot));
			case ADD:
				return json.put("type", "addLink").put("parentId", edit.parentId).put("childId", edit.itemId)
						.put("linkId", edit.linkId);
			case REMOVE:
				return json.put("type", "removeLink").put("parentId", edit.parentId).put("linkId", edit.linkId);
			case CONTENT:
				return json.put("type", "editContent").put("itemId", edit.itemId).put("field", edit.field)
						.put("before", edit.before).put("after", edit.after);
			case DUE:
				return json.put("type", "setDueDate").put("itemId", edit.itemId)
						.put("before", nullable(edit.beforeDue)).put("after", nullable(edit.afterDue));
			default:
				throw new AssertionError(edit.kind);
		}
	}

	/** Decode one supported action, rejecting fields outside its signature. */
	public static Action action(JSONObject json) throws JSONException {
		String type = json.getString("type");
		String op = id(json.getString("opId"));
		switch (type) {
			case "completeItem":
			case "openItem":
				return checkoff(json);
			case "createItem":
				arity(json, 6);
				JSONObject values = json.getJSONObject("initialValues");
				arity(values, 4);
				return SyncEdit.create(op, id(json.getString("itemId")), id(json.getString("parentId")),
						id(json.getString("linkId")), values.getString("name"), values.getString("note"),
						due(values, "due"), values.getBoolean("oneShot"));
			case "addLink":
				arity(json, 5);
				return SyncEdit.add(op, id(json.getString("parentId")), id(json.getString("childId")),
						id(json.getString("linkId")));
			case "removeLink":
				arity(json, 4);
				return SyncEdit.remove(op, id(json.getString("parentId")), id(json.getString("linkId")));
			case "editContent":
				arity(json, 6);
				String field = json.getString("field");
				if (!field.equals("name") && !field.equals("note")) throw new JSONException("Invalid item field.");
				return SyncEdit.content(op, id(json.getString("itemId")), field, json.getString("before"),
						json.getString("after"));
			case "setDueDate":
				arity(json, 5);
				return SyncEdit.due(op, id(json.getString("itemId")), due(json, "before"), due(json, "after"));
			default:
				throw new JSONException("Unknown sync action.");
		}
	}

	/** Encode a nullable millisecond value as a required JSON field. */
	private static Object nullable(Long value) { return value == null ? JSONObject.NULL : value; }

	/** Read a required null or signed integral millisecond value. */
	private static Long due(JSONObject json, String field) throws JSONException {
		Object value = json.get(field);
		if (value == JSONObject.NULL) return null;
		if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
		throw new JSONException("Invalid due date.");
	}

	/** Verify the object has only the expected number of fields. */
	private static void arity(JSONObject json, int fields) throws JSONException {
		if (json.length() != fields) throw new JSONException("Invalid action fields.");
	}

	/** Read an ordered list of distinct canonical UUIDs. */
	private static List<String> ids(JSONArray json) throws JSONException {
		List<String> ids = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (int i = 0; i < json.length(); i++) {
			String value = id(json.getString(i));
			if (!seen.add(value)) throw new JSONException("Duplicate completion ID.");
			ids.add(value);
		}
		return ids;
	}
}
