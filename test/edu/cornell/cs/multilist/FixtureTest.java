package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.MLObjectInputStream;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.Storage;
import edu.cornell.cs.multilist.sharing.Wire;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Check that state stored by the original Java model reads back identically. The fixtures in
 * test/fixtures were recorded by FixtureGenerator before the model moved to Kotlin. The app still
 * reads Java-serialized state only from versions that had no IDs, such as the legacy todo.mlist
 * backup; the serialized fixtures from the era of String IDs (state.ser and checklist.mlist) are no
 * longer read. The JSON the client sends and receives, wire.txt, is checked against state.json,
 * the JSON conversion of state.ser. Run with Java assertions enabled (-ea) from the repository root.
 */
public final class FixtureTest {
	/** Serialized fixtures, each with a matching NAME.dump. */
	static final List<String> SERIALIZED = List.of("todo.mlist");

	public static void main(String[] args) throws Exception {
		for (String name : SERIALIZED) {
			byte[] stored = fixture(name);
			String expected = Files.readString(FixtureGenerator.DIR.resolve(name + ".dump"));
			Object value = read(stored);
			compare(name, expected, ObjectDump.of(value));
			// What this implementation writes must also read back as the same state.
			compare(name + " after rewriting", expected, ObjectDump.of(read(FixtureGenerator.serialize(value))));
		}
		Model state = Storage.model(new JSONObject(Files.readString(FixtureGenerator.DIR.resolve("state.json"))));
		compare("wire.txt", Files.readString(FixtureGenerator.DIR.resolve("wire.txt")), wire(state));
		System.out.println("Stored state from the Java model reads back identically.");
	}

	/** Read a fixture. The legacy backup lives at the repository root, where the other tests use it. */
	static byte[] fixture(String name) throws IOException {
		return Files.readAllBytes(name.equals("todo.mlist") ? Path.of(name) : FixtureGenerator.DIR.resolve(name));
	}

	/** Read stored objects the way the app restores its saved state. */
	static Object read(byte[] stored) throws IOException, ClassNotFoundException {
		try (MLObjectInputStream in = new MLObjectInputStream(new ByteArrayInputStream(stored))) {
			return in.readObject();
		}
	}

	/** The JSON exchanged with the server for each subscription, with object keys sorted. */
	static String wire(Model model) throws Exception {
		StringBuilder out = new StringBuilder();
		for (Subscription subscription : model.sharing().subscriptions()) {
			out.append("subscription ").append(subscription.url).append('\n');
			if (subscription.confirmed() == null) {
				out.append("no confirmed snapshot\n");
			} else {
				JSONObject snapshot = Wire.snapshot(subscription.confirmed());
				out.append("snapshot ").append(canonical(snapshot)).append('\n');
				// Parsing a snapshot and writing it again must not change it.
				out.append("snapshot reparsed ").append(canonical(Wire.snapshot(Wire.snapshot(snapshot)))).append('\n');
				out.append("stored graph ").append(canonical(Wire.storedGraph(subscription.confirmed()))).append('\n');
			}
			JSONArray actions = Wire.actions(subscription.pending());
			out.append("actions ").append(canonical(actions)).append('\n');
			JSONArray reparsed = new JSONArray();
			for (int i = 0; i < actions.length(); i++) {
				reparsed.put(Wire.operation(Wire.action(actions.getJSONObject(i))));
			}
			out.append("actions reparsed ").append(canonical(reparsed)).append('\n');
		}
		return out.toString();
	}

	/** JSON text with object keys sorted, so it does not depend on the JSON library's key order. */
	static String canonical(Object json) {
		if (json instanceof JSONObject) {
			JSONObject object = (JSONObject) json;
			List<String> keys = new ArrayList<>(object.keySet());
			keys.sort(null);
			StringBuilder out = new StringBuilder("{");
			for (Iterator<String> it = keys.iterator(); it.hasNext();) {
				String key = it.next();
				out.append(JSONObject.quote(key)).append(':').append(canonical(object.get(key)));
				if (it.hasNext()) out.append(',');
			}
			return out.append('}').toString();
		}
		if (json instanceof JSONArray) {
			JSONArray array = (JSONArray) json;
			StringBuilder out = new StringBuilder("[");
			for (int i = 0; i < array.length(); i++) {
				if (i > 0) out.append(',');
				out.append(canonical(array.get(i)));
			}
			return out.append(']').toString();
		}
		if (json instanceof String) return JSONObject.quote((String) json);
		return String.valueOf(json);
	}

	private static void compare(String name, String expected, String actual) throws IOException {
		if (expected.equals(actual)) return;
		Path mismatch = Files.createTempFile("fixture-" + name.replace(' ', '-') + "-", ".actual");
		Files.writeString(mismatch, actual, StandardCharsets.UTF_8);
		throw new AssertionError(name + " differs from its fixture. Compare with: diff "
				+ FixtureGenerator.DIR.resolve(name.split(" ")[0].endsWith(".txt") ? name.split(" ")[0]
						: name.split(" ")[0] + ".dump") + " " + mismatch);
	}

	private FixtureTest() {}
}
