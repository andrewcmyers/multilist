package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.server.ServerConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Users: signing up and in and out through the server's account requests, and the quotas that
 * limit the space that each user's items and links use.
 */
final class AccountTest {
	private AccountTest() {}

	private static final String PASSWORD = "correct horse battery";

	/** Sign up on the server at origin with a new account for email, and return its session token. */
	static String newSession(String origin, String email) throws Exception {
		String code = code(send(SharingProtocol.signUp(origin, email, PASSWORD)));
		return session(send(SharingProtocol.confirm(origin, email, code))).token;
	}

	/** Check signing up, in, and out on the server at origin, which is not in debug mode. */
	static void run(String origin) throws Exception {
		String email = "Flow-" + id() + "@Example.com";
		String lower = email.toLowerCase(java.util.Locale.ROOT);
		failsWith("Choose a password of at least 8 characters.", () -> SharingProtocol.signUp(origin, email, "short"));
		failsWith("Enter an email address.", () -> SharingProtocol.signUp(origin, "not an address", PASSWORD));
		String first = code(send(SharingProtocol.signUp(origin, email, PASSWORD)));
		// Signing up again replaces the code.
		String code = code(send(SharingProtocol.signUp(origin, email, PASSWORD)));
		if (!first.equals(code)) {
			failsWith("That code is not right. Check it and try again.", () -> SharingProtocol.confirm(origin, email, first));
		}
		Session session = session(send(SharingProtocol.confirm(origin, email, code)));
		assert session.account.email.equals(lower) && session.account.used == 0 && session.account.quota > 0;
		failsWith("An account already uses this email address. Sign in instead.",
				() -> SharingProtocol.signUp(origin, lower, PASSWORD));
		failsWith("This sign-up has expired. Sign up again.", () -> SharingProtocol.confirm(origin, email, code));

		// Too many wrong codes end a sign-up.
		String other = "codes-" + id() + "@example.com";
		String right = code(send(SharingProtocol.signUp(origin, other, PASSWORD)));
		String wrong = right.equals("000000") ? "111111" : "000000";
		for (int i = 0; i < 5; i++) failsWith("That code is not right. Check it and try again.",
				() -> SharingProtocol.confirm(origin, other, wrong));
		failsWith("This sign-up has expired. Sign up again.", () -> SharingProtocol.confirm(origin, other, right));

		// Signing in, with the address in any case, starts another session.
		failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, lower, "wrong password"));
		failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, "nobody@example.com", PASSWORD));
		Session second = session(send(SharingProtocol.signIn(origin, email.toUpperCase(java.util.Locale.ROOT), PASSWORD)));
		assert !second.token.equals(session.token) && second.account.email.equals(lower);

		// A pairing code signs another device in once, in any case and without its hyphen.
		send(SharingProtocol.pair(origin, "not a session"), 403);
		Response issued = send(SharingProtocol.pair(origin, session.token));
		Pairing pairing = SharingProtocol.pairing(issued.status(), issued.body());
		assert pairing.code.matches("[2-9A-Z]{4}-[2-9A-Z]{4}") && pairing.minutes == 10 : pairing.code;
		String typed = pairing.code.replace("-", " ").toLowerCase(java.util.Locale.ROOT);
		Session paired = session(send(SharingProtocol.redeem(origin, typed)));
		assert paired.account.email.equals(lower) && !paired.token.equals(session.token);
		failsWith("That code is not right, or it has expired or been used. Get a new one from a device that is signed in.",
				() -> SharingProtocol.redeem(origin, pairing.code));
		failsWith("That code is not right, or it has expired or been used. Get a new one from a device that is signed in.",
				() -> SharingProtocol.redeem(origin, "ABCD-EFGH"));

		// A published list uses its items' and links' space.
		Item root = new Item(), list = new Item("Flow", root);
		new Item("Step", list);
		String link = SharingProtocol.link(origin, list.id());
		send(SharingProtocol.publish(link, null, new Sharing().preparePublish(list).snapshot), 403);
		snapshot(send(SharingProtocol.publish(link, second.token, new Sharing().preparePublish(list).snapshot)));
		long expected = 2 * 512 + 128 + Wire.textBytes("Flow") + Wire.textBytes("Step") + 2 * Wire.textBytes("");
		Account account = account(send(SharingProtocol.account(origin, session.token)));
		assert account.used == expected : account.used + " != " + expected;

		// Signing out ends only that session, and the server refuses it afterward.
		send(SharingProtocol.signOut(origin, second.token));
		failsWith("Your sign-in has expired. Sign in again.", () -> SharingProtocol.account(origin, second.token));
		send(SharingProtocol.sync(link, List.of(), second.token), 403);
		send(SharingProtocol.sync(link, List.of(), session.token), 200);
		send(SharingProtocol.sync(link, List.of(), null), 200);
		System.out.println("Users signed up, signed in, and signed out.");
	}

	/**
	 * Check quotas on a server of its own, which keeps its state in dir: new users' items and
	 * links count against them, text that grows against the item's creator, and a quota set from
	 * the command line takes effect.
	 */
	static void quotas(Path dir) throws Exception {
		Path config = dir.resolve("quota.properties");
		ServerConfig.empty().with("port", "0").with("storage", "file").with("state.file", dir.resolve("quota-state.json").toString())
				.with("accounts.initial.quota", "2000").write(config);
		Server server = new Server(config);
		String a, b, aEmail = "a-" + id() + "@example.com";
		Item root = new Item(), list = new Item("Q", root), one = new Item("One", list);
		String link;
		try {
			a = newSession(server.origin, aEmail);
			b = newSession(server.origin, "b-" + id() + "@example.com");
			link = SharingProtocol.link(server.origin, list.id());
			snapshot(send(SharingProtocol.publish(link, a, new Sharing().preparePublish(list).snapshot)));
			long used = used(server.origin, a);
			assert used == 2 * 512 + 128 + Wire.textBytes("Q") + Wire.textBytes("One") + 2 * Wire.textBytes("") : used;

			// Another list does not fit in the quota.
			Item extra = new Item("Extra", root);
			new Item("More", extra);
			String extraLink = SharingProtocol.link(server.origin, extra.id());
			String message = errorMessage(send(SharingProtocol.publish(extraLink, a,
					new Sharing().preparePublish(extra).snapshot), 413));
			assert message.startsWith("Sharing this list takes ") && message.endsWith(" left.") : message;

			// One more item fits, and the next does not.
			assert status(server.origin, link, a, create(list, "Two")).equals("accepted");
			used += 512 + 128 + Wire.textBytes("Two") + Wire.textBytes("");
			assert used(server.origin, a) == used;
			assert status(server.origin, link, a, create(list, "Three")).equals("forbidden quota");

			// Without signing in, people can check items off but not add them.
			assert status(server.origin, link, null, create(list, "Anonymous")).equals("forbidden signIn");
			assert status(server.origin, link, null, Checkoff.complete(id(), one.id())).equals("accepted");

			// B adds with B's space, but a note that would enlarge A's item past A's quota is refused.
			assert status(server.origin, link, b, create(list, "B's")).equals("accepted");
			assert used(server.origin, b) == 512 + 128 + Wire.textBytes("B's") + Wire.textBytes("");
			assert status(server.origin, link, b, SyncEdit.content(id(), one.id(), "note", "", "x".repeat(400)))
					.equals("forbidden quota");
			assert status(server.origin, link, b, SyncEdit.content(id(), one.id(), "name", "One", "x".repeat(600)))
					.equals("forbidden textLimit");
			assert used(server.origin, a) == used;
		} finally {
			server.stop();
		}

		// The operator raises A's quota with the server stopped, and the sessions survive a restart.
		Process command = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"),
				"edu.cornell.cs.multilist.server.SharingServer", config.toString(), "--set-quota", aEmail.toUpperCase(java.util.Locale.ROOT),
				"100000").redirectErrorStream(true).start();
		String output = new String(command.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assert command.waitFor() == 0 && output.contains("The quota of " + aEmail + " is now 100000 bytes.") : output;
		server = new Server(config);
		try {
			link = SharingProtocol.link(server.origin, list.id());
			assert status(server.origin, link, a, create(list, "Three")).equals("accepted");
			assert account(send(SharingProtocol.account(server.origin, a))).quota == 100000;
		} finally {
			server.stop();
		}
		System.out.println("Quotas limited each user's space, and the operator raised one.");
	}

	private static SyncEdit create(Item parent, String name) {
		return SyncEdit.create(id(), id(), parent.id(), id(), name, "", null, false);
	}

	/**
	 * Send action to the checklist at link in the session token, or none if null, and return its
	 * status, followed by a space and the reason if the server gave one.
	 */
	private static String status(String origin, String link, String token, Action action) throws Exception {
		Response response = send(SharingProtocol.sync(link, List.of(action), token), 200);
		JSONObject outcome = new JSONObject(response.body()).getJSONArray("outcomes").getJSONObject(0);
		return outcome.getString("status") + (outcome.has("reason") ? " " + outcome.getString("reason") : "");
	}

	private static long used(String origin, String token) throws Exception {
		return account(send(SharingProtocol.account(origin, token))).used;
	}

	/** A response's status and body, which SharingProtocol's readers take. */
	private record Response(int status, String body) {}

	private static Response send(HttpRequest request) throws IOException {
		SharingClient.Response response = SharingClient.send(request);
		return new Response(response.status, response.body);
	}

	/** Send request and check that the response has the status expected. */
	private static Response send(HttpRequest request, int expected) throws IOException {
		Response response = send(request);
		assert response.status() == expected : request.url + ": " + response.status() + " " + response.body();
		return response;
	}

	private static String code(Response response) throws SharingException {
		return SharingProtocol.confirmationCode(response.status(), response.body());
	}

	private static Session session(Response response) throws SharingException {
		return SharingProtocol.session(response.status(), response.body());
	}

	private static Account account(Response response) throws SharingException {
		return SharingProtocol.account(response.status(), response.body());
	}

	private static Sharing.Snapshot snapshot(Response response) throws SharingException {
		return SharingProtocol.snapshot(response.status(), response.body());
	}

	private static String errorMessage(Response response) {
		return new JSONObject(response.body()).getString("message");
	}

	/** A request whose response is read as an account response. */
	private interface Request {
		HttpRequest make() throws Exception;
	}

	/** Check that the server refuses the request with the message expected. */
	private static void failsWith(String expected, Request request) throws Exception {
		Response response = send(request.make());
		try {
			SharingProtocol.session(response.status(), response.body());
			throw new AssertionError("The request succeeded: " + response.body());
		} catch (SharingException e) {
			assert e.getMessage().equals(expected) : e.getMessage();
		}
	}

	private static String java() {
		return Path.of(System.getProperty("java.home"), "bin", "java").toString();
	}

	private static String id() {
		return UUID.randomUUID().toString();
	}

	/** A server of the test's own, started with a configuration file. */
	private static final class Server {
		final Process process;
		final String origin;

		Server(Path config) throws IOException {
			process = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"),
					"edu.cornell.cs.multilist.server.SharingServer", config.toString())
					.redirectError(ProcessBuilder.Redirect.INHERIT).start();
			BufferedReader log = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
			String line = log.readLine();
			if (line == null) throw new AssertionError("The quota server failed to start.");
			origin = "http://127.0.0.1:" + line.substring(line.lastIndexOf(':') + 1);
			Thread drain = new Thread(() -> {
				try {
					while (log.readLine() != null) {
						// Discard.
					}
				} catch (IOException e) {
					// The server exited.
				}
			});
			drain.setDaemon(true);
			drain.start();
		}

		void stop() throws InterruptedException {
			process.destroy();
			if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
		}
	}
}
