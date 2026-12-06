package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Removal;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
		JSONArray items = new JSONArray();
		for (Item item : snapshot.items.values()) {
			JSONArray links = new JSONArray();
			for (Item child : item.orderedKids()) {
				links.put(new JSONObject().put("itemId", child.id()).put("id", item.linkId(child)));
			}
			items.put(new JSONObject()
					.put("id", item.id()).put("name", item.name()).put("note", item.note())
					.put("due", item.dueDate() == null ? JSONObject.NULL : item.dueDate().getTimeMillis())
					.put("oneShot", item.removeWhenComplete())
					.put("completed", item.isComplete()).put("version", snapshot.versions.get(item.id()))
					.put("children", links));
		}
		JSONObject json = new JSONObject().put("root", snapshot.root).put("items", items);
		if (snapshot.items.isEmpty()) json.put("removed", true);
		return json;
	}

	/** Decode a rooted DAG and reconstruct parent pointers from its validated child links. */
	public static Snapshot snapshot(JSONObject json) throws JSONException {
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
			item.applySharedCompleted(row.getBoolean("completed"));
			if (items.put(itemId, item) != null) throw new JSONException("Duplicate item.");
			versions.put(itemId, id(row.getString("version")));

			Map<String, String> links = new LinkedHashMap<>();
			JSONArray edges = row.getJSONArray("children");
			for (int j = 0; j < edges.length(); j++) {
				JSONObject edge = edges.getJSONObject(j);
				String child = id(edge.getString("itemId"));
				String link = id(edge.getString("id"));
				if (links.put(child, link) != null) throw new JSONException("Duplicate child.");
				if (!linkIds.add(link)) throw new JSONException("Duplicate link ID.");
			}
			outgoing.put(itemId, links);
		}
		if (outgoing.isEmpty() && json.optBoolean("removed")) return new Snapshot(root, items, versions);
		validateGraph(root, outgoing);
		for (Map.Entry<String, Map<String, String>> row : outgoing.entrySet()) {
			Item parent = items.get(row.getKey());
			for (Map.Entry<String, String> edge : row.getValue().entrySet()) {
				parent.addSharedKid(items.get(edge.getKey()), edge.getValue());
			}
		}
		return new Snapshot(root, items, versions);
	}

	/** Require a parentless root and a topological traversal that visits every item from it. */
	private static void validateGraph(String root, Map<String, Map<String, String>> outgoing)
			throws JSONException {
		if (!outgoing.containsKey(root)) throw new JSONException("Missing checklist root.");
		Map<String, Integer> incoming = new HashMap<>();
		for (String item : outgoing.keySet()) incoming.put(item, 0);
		for (Map<String, String> links : outgoing.values()) {
			for (String child : links.keySet()) {
				Integer parents = incoming.get(child);
				if (parents == null) throw new JSONException("Missing child item.");
				incoming.put(child, parents + 1);
			}
		}
		if (incoming.get(root) != 0) throw new JSONException("Checklist root has a parent.");
		Queue<String> ready = new ArrayDeque<>();
		ready.add(root);
		int visited = 0;
		while (!ready.isEmpty()) {
			String parent = ready.remove();
			visited++;
			for (String child : outgoing.get(parent).keySet()) {
				int remaining = incoming.get(child) - 1;
				incoming.put(child, remaining);
				if (remaining == 0) ready.add(child);
			}
		}
		if (visited != outgoing.size()) throw new JSONException("Checklist has a cycle or unreachable items.");
	}

	/** Encode an ordered batch using the original operation IDs. */
	public static JSONArray checkoffs(List<Checkoff> operations) throws JSONException {
		JSONArray batch = new JSONArray();
		for (Checkoff op : operations) batch.put(operation(op));
		return batch;
	}

	/** Encode an operation and any dependent removals that must commit with it. */
	public static JSONObject operation(Checkoff op) throws JSONException {
		JSONObject json = new JSONObject().put("opId", op.opId).put("itemId", op.itemId)
				.put("beforeVersion", op.beforeVersion).put("type", op.removeItem ? "removeItem" : "setCompleted");
		if (!op.removeItem) json.put("completed", op.completed);
		if (!op.removals().isEmpty()) {
			JSONArray after = new JSONArray();
			for (Removal removal : op.removals()) {
				after.put(new JSONObject().put("type", "removeItem").put("opId", removal.opId)
						.put("itemId", removal.itemId).put("requiresCompleted", true));
			}
			json.put("then", after);
		}
		return json;
	}

	/** Decode an operation, accepting pending check-offs written by older clients. */
	public static Checkoff checkoff(JSONObject json) throws JSONException {
		String type = json.has("type") ? json.getString("type") : "setCompleted";
		boolean remove = type.equals("removeItem");
		if (!remove && !type.equals("setCompleted")) throw new JSONException("Unknown operation.");
		String opId = id(json.getString("opId"));
		String itemId = id(json.getString("itemId"));
		List<Removal> removals = new ArrayList<>();
		if (json.has("then")) {
			Set<String> operationIds = new HashSet<>();
			Set<String> targets = new HashSet<>();
			operationIds.add(opId);
			targets.add(itemId);
			JSONArray after = json.getJSONArray("then");
			if (after.length() > 500) throw new JSONException("Too many dependent removals.");
			for (int i = 0; i < after.length(); i++) {
				JSONObject entry = after.getJSONObject(i);
				if (!entry.getString("type").equals("removeItem") || !entry.getBoolean("requiresCompleted")) {
					throw new JSONException("Invalid dependent removal.");
				}
				String dependency = id(entry.getString("opId"));
				String target = id(entry.getString("itemId"));
				if (!operationIds.add(dependency) || !targets.add(target)) {
					throw new JSONException("Duplicate dependent removal.");
				}
				removals.add(new Removal(dependency, target));
			}
		}
		return new Checkoff(opId, itemId, id(json.getString("beforeVersion")),
				remove || json.getBoolean("completed"), remove, removals);
	}
}
