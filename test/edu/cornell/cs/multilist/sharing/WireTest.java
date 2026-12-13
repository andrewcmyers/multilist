package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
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
		rejectUnsupportedActions();
		roundTripCompletionActions();
		matchJavaNameIds();
		matchJavaTextSizes();
	}

	/** The common name-based IDs equal Java's UUID.nameUUIDFromBytes, which earlier servers used. */
	private static void matchJavaNameIds() {
		java.util.Random random = new java.util.Random(1);
		for (int length = 0; length < 300; length++) {
			StringBuilder name = new StringBuilder();
			for (int i = 0; i < length; i++) name.append((char) (random.nextInt(0x3000) + 1));
			String text = name.toString();
			String expected = UUID.nameUUIDFromBytes(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
			assert edu.cornell.cs.multilist.model.NameIdKt.nameId(text).equals(expected) : text;
		}
		String actionId = UUID.randomUUID().toString();
		String parentId = UUID.randomUUID().toString();
		String key = "multilists:parent-completion:" + actionId + ":" + parentId;
		assert Sharing.inferredCompletionId(actionId, parentId).equals(
				UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
	}

	/** Text sizes match org.json's quoting, which earlier clients and servers measured with. */
	private static void matchJavaTextSizes() {
		String[] samples = {"", "plain", "quote \" and \\", "</script>", "a/b", "tab\tnew\nline\r\f\b",
				"\u0001\u001f", "caf\u00e9", "\u0085\u009f\u00a0", "\u2028\u20ac\u2100", "\u4e2d\u6587",
				"\ud83d\ude00 emoji", "lone \ud83d high", "lone \ude00 low", "<\ud83d\ude00/"};
		for (String sample : samples) {
			int expected = JSONObject.quote(sample).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
			assert Wire.textBytes(sample) == expected : sample;
		}
		java.util.Random random = new java.util.Random(2);
		for (int n = 0; n < 2000; n++) {
			char[] text = new char[random.nextInt(20)];
			for (int i = 0; i < text.length; i++) text[i] = (char) random.nextInt(0x10000);
			String sample = new String(text);
			int expected = JSONObject.quote(sample).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
			assert Wire.textBytes(sample) == expected : java.util.Arrays.toString(text);
		}
	}

	/** Retain observed IDs on reopen and all active IDs in snapshots. */
	private static void roundTripCompletionActions() throws Exception {
		Item root = new Item();
		Item child = new Item("Child", root);
		String completion = UUID.randomUUID().toString();
		Checkoff complete = Checkoff.complete(completion, child.id());
		JSONObject command = Wire.operation(complete);
		assert command.getString("type").equals("completeItem") && command.length() == 3;
		assert Wire.checkoff(command).opId.equals(completion);
		Checkoff reopen = Checkoff.openItem(UUID.randomUUID().toString(), child.id(),
				Collections.singleton(completion));
		JSONObject open = Wire.operation(reopen);
		assert open.getString("type").equals("openItem") && open.length() == 4;
		assert Wire.checkoff(open).observedCompletionIds().equals(Collections.singletonList(completion));

		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;
		Set<String> active = new HashSet<>(reopen.observedCompletionIds());
		active.add(child.id());
		snapshot.items.get(child.id()).applyCompletionIds(active);
		JSONObject encoded = Wire.snapshot(snapshot);
		Snapshot decoded = Wire.snapshot(encoded);
		assert decoded.items.get(child.id()).completionIds(child.id()).equals(active);
		row(encoded, child).put("completed", false);
		expectInvalid(encoded);
	}

	/** Reject obsolete operation types and extra fields on completion actions. */
	private static void rejectUnsupportedActions() throws JSONException {
		String opId = UUID.randomUUID().toString();
		String itemId = UUID.randomUUID().toString();
		JSONObject base = new JSONObject().put("opId", opId).put("itemId", itemId);
		expectInvalidAction(base);
		expectInvalidAction(base.put("type", "removeItem").put("beforeVersion", itemId));
		expectInvalidAction(base.put("type", "setCompleted").put("completed", true));
		JSONObject complete = Wire.operation(Checkoff.complete(opId, itemId));
		expectInvalidAction(complete.put("then", new JSONArray()));
		JSONObject open = new JSONObject().put("opId", opId).put("itemId", itemId).put("type", "openItem");
		expectInvalidAction(open);
		expectInvalidAction(open.put("type", "reopenItem").put("observedCompletionIds", new JSONArray()));
	}

	/** Verify that an unsupported completion action fails decoding. */
	private static void expectInvalidAction(JSONObject action) {
		try {
			Wire.checkoff(action);
		} catch (JSONException expected) {
			return;
		}
		throw new AssertionError("Expected an invalid completion action");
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
