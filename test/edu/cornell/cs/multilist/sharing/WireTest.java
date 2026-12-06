package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Removal;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.util.Collections;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Standalone shared graph encoding tests. Run with Java assertions enabled (-ea). */
public final class WireTest {
	/** Verify parent reconstruction and rejection of invalid child graphs. */
	public static void main(String[] args) throws Exception {
		rebuildParentsFromOrderedLinks();
		rejectInvalidGraphs();
		roundTripRemovalCommands();
	}

	/** Preserve explicit removal commands and their IDs in an atomic group. */
	private static void roundTripRemovalCommands() throws JSONException {
		String opId = UUID.randomUUID().toString();
		String itemId = UUID.randomUUID().toString();
		Removal next = new Removal(UUID.randomUUID().toString(), UUID.randomUUID().toString());
		Checkoff command = new Checkoff(opId, itemId, itemId, true, true, Collections.singletonList(next));
		JSONObject json = Wire.operation(command);
		assert json.getString("type").equals("removeItem");
		assert json.getJSONArray("then").getJSONObject(0).getBoolean("requiresCompleted");
		Checkoff decoded = Wire.checkoff(json);
		assert decoded.removeItem && decoded.opId.equals(opId) && decoded.itemId.equals(itemId);
		assert decoded.removals().get(0).opId.equals(next.opId);
		assert decoded.removals().get(0).itemId.equals(next.itemId);
	}

	/** Preserve both parents of a shared child and ignore parent data on the wire. */
	private static void rebuildParentsFromOrderedLinks() throws Exception {
		Item local = new Item();
		Item camping = new Item("Camping", local);
		Item gear = new Item("Gear", camping);
		Item supplies = new Item("Supplies", camping);
		Item batteries = new Item("Batteries", gear);
		batteries.setRemoveOnFulfill(true);
		supplies.addKid(batteries);
		Snapshot sent = new Sharing().preparePublish(camping).snapshot;

		JSONObject json = Wire.snapshot(sent);
		JSONObject child = row(json, batteries);
		assert !child.has("parents");
		child.put("parents", new JSONArray().put(child.getString("id")).put(local.id()));
		Snapshot received = Wire.snapshot(json);
		assert received.items.size() == 4;
		Item root = received.items.get(camping.id());
		Item receivedGear = received.items.get(gear.id());
		Item receivedSupplies = received.items.get(supplies.id());
		Item receivedBatteries = received.items.get(batteries.id());
		assert root.isRoot();
		assert root.orderedKids().iterator().next() == receivedGear;
		assert receivedGear.hasKid(receivedBatteries) && receivedSupplies.hasKid(receivedBatteries);
		int parents = 0;
		for (Item parent : receivedBatteries.parents()) {
			assert parent == receivedGear || parent == receivedSupplies;
			parents++;
		}
		assert parents == 2;
		assert receivedBatteries.removeWhenComplete() && !receivedGear.removeWhenComplete();
		assert receivedGear.linkId(receivedBatteries).equals(gear.linkId(batteries));
		assert receivedSupplies.linkId(receivedBatteries).equals(supplies.linkId(batteries));
		assert received.versions.equals(sent.versions);
	}

	/** Reject a reachable cycle below the root and an edge to an unknown item. */
	private static void rejectInvalidGraphs() throws Exception {
		Item root = new Item();
		Item first = new Item("First", root);
		Item second = new Item("Second", first);
		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;

		JSONObject cycle = Wire.snapshot(snapshot);
		addEdge(row(cycle, second), first.id());
		expectInvalid(cycle);

		JSONObject missing = Wire.snapshot(snapshot);
		addEdge(row(missing, second), UUID.randomUUID().toString());
		expectInvalid(missing);
	}

	/** Locate an item record in a snapshot. */
	private static JSONObject row(JSONObject snapshot, Item item) throws JSONException {
		JSONArray rows = snapshot.getJSONArray("items");
		for (int i = 0; i < rows.length(); i++) {
			JSONObject row = rows.getJSONObject(i);
			if (row.getString("id").equals(item.id())) return row;
		}
		throw new AssertionError("Missing item record");
	}

	/** Add a child reference to a JSON fixture. */
	private static void addEdge(JSONObject parent, String child) throws JSONException {
		parent.getJSONArray("children").put(new JSONObject()
				.put("id", UUID.randomUUID().toString()).put("itemId", child));
	}

	/** Verify that the codec rejects the supplied snapshot. */
	private static void expectInvalid(JSONObject snapshot) {
		try {
			Wire.snapshot(snapshot);
		} catch (JSONException expected) {
			return;
		}
		throw new AssertionError("Expected an invalid shared graph");
	}
}
