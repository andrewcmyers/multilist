package edu.cornell.cs.multilist.server;

import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** The server's state as PublicationStore describes it. */
final class StoreFormat {
	private StoreFormat() {}

	/** Return the state of a server that stores nothing. */
	static JSONObject empty() {
		return new JSONObject().put("graph", new JSONObject().put("items", new JSONArray()))
				.put("entryPoints", new JSONObject()).put("retired", new JSONObject())
				.put("completionClears", new JSONObject()).put("retiredLinks", new JSONArray())
				.put("receipts", new JSONArray()).put("revision", UUID.randomUUID().toString())
				.put("journal", new JSONArray());
	}

	/** Return whether stored is in this format, rather than the per-graph format of servers before the global store. */
	static boolean isCurrent(JSONObject stored) {
		return stored.has("entryPoints");
	}
}
