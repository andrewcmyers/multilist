package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.Storage;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.sharing.Wire;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Tests of the JSON format for saved state and exported checklists. The fixture state.json is the
 * conversion of state.ser, the app state saved by the Java model; record it with --record, which
 * refuses to overwrite it. Run with Java assertions enabled (-ea), in the UTC time zone, since a
 * legacy calendar date converts to milliseconds in the local zone.
 */
public final class StorageTest {
	static final Path STATE_JSON = FixtureGenerator.DIR.resolve("state.json");

	public static void main(String[] args) throws Exception {
		assert "UTC".equals(java.util.TimeZone.getDefault().getID()) : "Run in the UTC time zone.";
		Model legacy = (Model) FixtureTest.read(FixtureTest.fixture("state.ser"));
		String converted = pretty(Storage.model(legacy));
		if (args.length == 1 && args[0].equals("--record")) {
			if (Files.exists(STATE_JSON)) throw new IllegalStateException(STATE_JSON + " already exists.");
			Files.writeString(STATE_JSON, converted, StandardCharsets.UTF_8);
			return;
		}
		convertsSavedState(converted);
		convertsLegacyFiles();
		keepsLegacyIdentifiers();
		roundTripsGraphFeatures();
		roundTripsSharingState();
		rejectsInvalidDocuments();
		System.out.println("Storage tests passed.");
	}

	/** The saved state converts to the recorded JSON, which reads back to the same state. */
	private static void convertsSavedState(String converted) throws Exception {
		String expected = Files.readString(STATE_JSON);
		check("state.ser converted", expected, converted);
		Model restored = Storage.model(new JSONObject(expected));
		check("state.json rewritten", expected, pretty(Storage.model(restored)));
		// The sharing state restores to the same snapshots and actions the server exchanges.
		check("wire.txt", Files.readString(FixtureGenerator.DIR.resolve("wire.txt")), FixtureTest.wire(restored));
		String dump = ObjectDump.of(restored);
		check("state.json reread", dump, ObjectDump.of(roundTrip(restored)));
	}

	/** Every stored legacy file converts to JSON that reads back the same. */
	private static void convertsLegacyFiles() throws Exception {
		for (String name : FixtureTest.SERIALIZED) {
			Object value = FixtureTest.read(FixtureTest.fixture(name));
			Model model = value instanceof Model ? (Model) value : new Model((Item) value);
			Model restored = roundTrip(model);
			check(name, ObjectDump.of(restored), ObjectDump.of(roundTrip(restored)));
			assert Storage.model(model).toString().equals(Storage.model(restored).toString()) : name;
		}
	}

	/** IDs assigned to a pre-sharing backup stay the same when it is saved and reloaded. */
	private static void keepsLegacyIdentifiers() throws Exception {
		Model legacy = (Model) FixtureTest.read(FixtureTest.fixture("todo.mlist"));
		assert legacy.root.numKids() > 0 && legacy.assignIdentifiers();
		java.util.Set<String> first = identifiers(legacy.root, new java.util.HashSet<>(), new java.util.HashSet<>());
		Model saved = roundTrip(legacy);
		assert !saved.assignIdentifiers();
		assert identifiers(saved.root, new java.util.HashSet<>(), new java.util.HashSet<>()).equals(first);
	}

	/** Collect each reachable item and link ID, checking format and uniqueness. */
	private static java.util.Set<String> identifiers(Item item, java.util.Set<Item> seen, java.util.Set<String> ids) {
		if (!seen.add(item)) return ids;
		assert UUID.fromString(item.id()).version() == 4 && ids.add(item.id());
		for (Item child : item) {
			String link = item.linkId(child);
			assert UUID.fromString(link).version() == 4 && ids.add(link);
			identifiers(child, seen, ids);
		}
		return ids;
	}

	/** Shared children, repeated links, completion, dates, and display settings survive a reload. */
	private static void roundTripsGraphFeatures() throws Exception {
		Item root = new Item();
		Item trip = new Item("Trip", root);
		Item packing = new Item("Packing", root);
		Item shoes = new Item("Shoes", trip);
		packing.addKid(shoes);
		Item socks = new Item("Socks", shoes);
		String extraLink = UUID.randomUUID().toString();
		shoes.addSharedKid(socks, extraLink);
		shoes.setNote("Walking shoes\nand \"boots\"");
		shoes.setDueDate(new MilliDate(1765100000000L));
		shoes.setRemoveOnFulfill(true);
		trip.setShowComplete(false);
		socks.setCompleted(true, new MilliDate(0));
		Item done = new Item("Shared done", packing);
		done.applyCompletionIds(java.util.List.of(UUID.randomUUID().toString()));

		Model model = new Model(root);
		model.assignIdentifiers();
		String before = ObjectDump.of(model);
		Model restored = roundTrip(model);
		check("graph features", before, ObjectDump.of(restored));
		Item restoredTrip = restored.root.orderedKids().iterator().next();
		Item restoredShoes = restoredTrip.iterator().next();
		Item restoredSocks = restoredShoes.iterator().next();
		assert !restoredTrip.showComplete() && restoredShoes.removeWhenComplete();
		assert restoredShoes.linkIds(restoredSocks).contains(extraLink);
		assert restoredSocks.isComplete() && restoredShoes.isComplete();

		// An exported checklist reads back as a checklist with the same content.
		Item checklist = Storage.checklist(new JSONObject(Storage.checklist(trip).toString()));
		assert checklist.isRoot() && checklist.name().equals("Trip") && checklist.numKids() == 1;
		assert !Storage.isModel(Storage.checklist(trip));
	}

	/** Subscriptions keep their items, confirmed snapshot, pending actions, drafts, and outbox order. */
	private static void roundTripsSharingState() throws Exception {
		Item publisherRoot = new Item();
		Item published = new Item("Errands", publisherRoot);
		new Item("Milk", published);
		JSONObject server = Wire.snapshot(new Model(publisherRoot).sharing().preparePublish(published).snapshot);
		Model model = new Model(new Item());
		Sharing sharing = model.sharing();
		String url = "https://example.com/multilist/" + published.id();
		Item root = sharing.open(url, Wire.snapshot(server));
		sharing.attach(model.root, root);
		Subscription subscription = sharing.subscription(root);
		Item milk = root.iterator().next();
		assert sharing.checkOff(milk, false);
		sharing.queueEdit(subscription, SyncEdit.content(UUID.randomUUID().toString(), root.id(), "name", "Errands", "Chores"));
		sharing.queueEdit(subscription, SyncEdit.create(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
				root.id(), UUID.randomUUID().toString(), "Eggs", "", null, false));

		model.assignIdentifiers();
		String before = ObjectDump.of(model);
		Model restored = roundTrip(model);
		check("sharing state", before, ObjectDump.of(restored));
		Subscription restoredSubscription = restored.sharing().subscriptions().iterator().next();
		assert restoredSubscription.pending().size() == 3;
		Item restoredRoot = restored.root.iterator().next();
		assert restored.sharing().subscription(restoredRoot) == restoredSubscription;
		for (Item item : restoredRoot) assert restoredSubscription.knows(item);
	}

	/** Malformed or unsupported documents are rejected. */
	private static void rejectsInvalidDocuments() throws Exception {
		Item root = new Item();
		Item a = new Item("A", root);
		Item b = new Item("B", a);
		Model model = new Model(root);
		JSONObject valid = Storage.model(model);
		Storage.model(new JSONObject(valid.toString()));

		rejects("a newer version", valid, json -> json.put("version", Storage.VERSION + 1));
		rejects("another format", valid, json -> json.put("format", "other"));
		rejects("an unknown kind", valid, json -> json.put("kind", "other"));
		rejects("a missing root", valid, json -> json.put("root", UUID.randomUUID().toString()));
		rejects("a malformed ID", valid, json -> item(json, a).put("id", "A"));
		rejects("a duplicate item", valid, json -> json.getJSONArray("items").put(item(json, a)));
		rejects("a missing child", valid, json -> item(json, b).getJSONArray("children")
				.put(link(UUID.randomUUID().toString())));
		rejects("a cycle", valid, json -> item(json, b).getJSONArray("children").put(link(a.id())));
		rejects("a parent of the root", valid, json -> item(json, a).getJSONArray("children").put(link(root.id())));
		rejects("a duplicate link ID", valid, json -> {
			JSONArray children = item(json, root).getJSONArray("children");
			children.put(new JSONObject().put("itemId", b.id()).put("id", children.getJSONObject(0).getString("id")));
		});
		rejects("inconsistent completion", valid, json -> item(json, b).put("completed", true).put("completionIds", new JSONArray()));
		rejects("a missing field", valid, json -> item(json, b).remove("showCompleted"));
		rejects("a model read as a checklist", valid, json -> {});
	}

	private interface Change {
		void apply(JSONObject json) throws JSONException;
	}

	/** Check that the model document [valid], changed by [change], is rejected. */
	private static void rejects(String what, JSONObject valid, Change change) throws Exception {
		JSONObject json = new JSONObject(valid.toString());
		change.apply(json);
		try {
			if (what.equals("a model read as a checklist")) Storage.checklist(json);
			else Storage.model(json);
		} catch (JSONException expected) {
			return;
		}
		throw new AssertionError("Accepted " + what + ".");
	}

	private static JSONObject item(JSONObject json, Item item) {
		JSONArray items = json.getJSONArray("items");
		for (int i = 0; i < items.length(); i++) {
			if (items.getJSONObject(i).getString("id").equals(item.id())) return items.getJSONObject(i);
		}
		throw new AssertionError("Missing " + item.name());
	}

	private static JSONObject link(String child) {
		return new JSONObject().put("itemId", child).put("id", UUID.randomUUID().toString());
	}

	/** Save and reload [model] as the app does. */
	static Model roundTrip(Model model) throws Exception {
		return Storage.model(Storage.modelText(model));
	}

	/** Readable JSON text with sorted keys, so that it does not depend on the library's key order. */
	static String pretty(JSONObject json) {
		StringBuilder out = new StringBuilder();
		pretty(json, "", out);
		return out.append('\n').toString();
	}

	/** Append [json] at the indentation [indent]. Arrays of scalars and empty values stay on one line. */
	private static void pretty(Object json, String indent, StringBuilder out) {
		String inner = indent + " ";
		if (json instanceof JSONObject && ((JSONObject) json).length() > 0) {
			JSONObject object = (JSONObject) json;
			java.util.List<String> keys = new java.util.ArrayList<>(object.keySet());
			keys.sort(null);
			out.append("{\n");
			for (int i = 0; i < keys.size(); i++) {
				out.append(inner).append(JSONObject.quote(keys.get(i))).append(": ");
				pretty(object.get(keys.get(i)), inner, out);
				out.append(i + 1 < keys.size() ? ",\n" : "\n");
			}
			out.append(indent).append('}');
		} else if (json instanceof JSONArray && nested((JSONArray) json)) {
			JSONArray array = (JSONArray) json;
			out.append("[\n");
			for (int i = 0; i < array.length(); i++) {
				out.append(inner);
				pretty(array.get(i), inner, out);
				out.append(i + 1 < array.length() ? ",\n" : "\n");
			}
			out.append(indent).append(']');
		} else {
			out.append(FixtureTest.canonical(json));
		}
	}

	private static boolean nested(JSONArray array) {
		for (int i = 0; i < array.length(); i++) {
			if (array.get(i) instanceof JSONObject || array.get(i) instanceof JSONArray) return true;
		}
		return false;
	}

	private static void check(String name, String expected, String actual) throws Exception {
		if (expected.equals(actual)) return;
		Path mismatch = Files.createTempFile("storage-" + name.replace(' ', '-') + "-", ".actual");
		Files.writeString(mismatch, actual, StandardCharsets.UTF_8);
		Path wanted = Files.createTempFile("storage-" + name.replace(' ', '-') + "-", ".expected");
		Files.writeString(wanted, expected, StandardCharsets.UTF_8);
		throw new AssertionError(name + " differs. Compare with: diff " + wanted + " " + mismatch);
	}

	private StorageTest() {}
}
