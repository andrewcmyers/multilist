package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.app.SessionStore;
import java.util.HashMap;
import java.util.Map;

/** Sessions kept in memory, as a device keeps them. */
final class TestSessions implements SessionStore {
	private final Map<String, String> tokens = new HashMap<>(), emails = new HashMap<>();

	/** No sessions. */
	TestSessions() {}

	/** A session with the token token on each server in origins. */
	TestSessions(String token, String... origins) {
		for (String origin : origins) saveSession(origin, token, "tester@example.com");
	}

	@Override public String token(String origin) { return tokens.get(origin); }
	@Override public String email(String origin) { return emails.get(origin); }

	@Override
	public void saveSession(String origin, String token, String email) {
		tokens.put(origin, token);
		emails.put(origin, email);
	}

	@Override
	public void removeSession(String origin) {
		tokens.remove(origin);
		emails.remove(origin);
	}
}
