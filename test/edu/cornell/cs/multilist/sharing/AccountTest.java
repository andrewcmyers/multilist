package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Id;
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
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Users: signing up and in and out through the server's account requests, and the quotas that
 * limit the space that each user's items and links use.
 */
final class AccountTest {
	private AccountTest() {}

	private static final String PASSWORD = "correct horse battery";
	private static final String NEW_PASSWORD = "a new and better password";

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

		// Without email, the server cannot reset passwords.
		failsWith("This server cannot send email, so it cannot reset passwords. "
				+ "Ask the person who runs it to set a new password for you.", () -> SharingProtocol.forgotPassword(origin, lower));

		// Changing the password takes the current one, and keeps the sessions.
		failsWith("Your current password is not right.",
				() -> SharingProtocol.changePassword(origin, session.token, "wrong password", NEW_PASSWORD));
		failsWith("Choose a password of at least 8 characters.",
				() -> SharingProtocol.changePassword(origin, session.token, PASSWORD, "short"));
		failsWith("Your sign-in has expired. Sign in again.",
				() -> SharingProtocol.changePassword(origin, second.token, PASSWORD, NEW_PASSWORD));
		acknowledged(send(SharingProtocol.changePassword(origin, session.token, PASSWORD, NEW_PASSWORD), 200));
		failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, lower, PASSWORD));
		session(send(SharingProtocol.signIn(origin, lower, NEW_PASSWORD), 200));
		account(send(SharingProtocol.account(origin, session.token), 200));
		System.out.println("Users signed up, signed in, signed out, and changed their passwords.");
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

		// The operator sets A's password with the server stopped, which signs A out.
		Response refused = resetByOperator(config, "nobody-" + id() + "@example.com", NEW_PASSWORD);
		assert refused.status() != 0 && refused.body().contains("No user has the email address") : refused.body();
		refused = resetByOperator(config, aEmail, "short");
		assert refused.status() != 0 && refused.body().contains("Choose a password of at least 8 characters.") : refused.body();
		Response done = resetByOperator(config, aEmail.toUpperCase(java.util.Locale.ROOT), NEW_PASSWORD);
		assert done.status() == 0 && done.body().contains("Set a new password for " + aEmail) : done.body();
		server = new Server(config);
		try {
			String origin = server.origin;
			String token = a;
			failsWith("Your sign-in has expired. Sign in again.", () -> SharingProtocol.account(origin, token));
			failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, aEmail, PASSWORD));
			session(send(SharingProtocol.signIn(origin, aEmail, NEW_PASSWORD), 200));
			account(send(SharingProtocol.account(origin, b), 200));
		} finally {
			server.stop();
		}
		System.out.println("Quotas limited each user's space, and the operator raised one and set a password.");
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

	private static void acknowledged(Response response) throws SharingException {
		SharingProtocol.acknowledged(response.status(), response.body());
	}

	/**
	 * Run --reset-password for email with the configuration file config, giving it password on
	 * standard input, and return its exit status and output.
	 */
	private static Response resetByOperator(Path config, String email, String password) throws Exception {
		Process command = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"),
				"edu.cornell.cs.multilist.server.SharingServer", config.toString(), "--reset-password", email)
				.redirectErrorStream(true).start();
		try (java.io.OutputStream in = command.getOutputStream()) {
			in.write((password + "\n").getBytes(StandardCharsets.UTF_8));
		}
		String output = new String(command.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		return new Response(command.waitFor(), output);
	}

	/**
	 * Check that the operator of the running server at origin, whose configuration file is config
	 * and whose storage is shared with other processes, can set a user's password, which signs them out.
	 */
	static void operatorReset(String origin, Path config) throws Exception {
		String email = "operator-" + id() + "@example.com";
		String token = newSession(origin, email);
		Response done = resetByOperator(config, email, NEW_PASSWORD);
		assert done.status() == 0 && done.body().contains("Set a new password for " + email) : done.body();
		failsWith("Your sign-in has expired. Sign in again.", () -> SharingProtocol.account(origin, token));
		failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, email, PASSWORD));
		session(send(SharingProtocol.signIn(origin, email, NEW_PASSWORD), 200));
		System.out.println("The operator set a user's password, which signed them out.");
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

	private static Id id() {
		return Id.random();
	}

	/** A server of the test's own, started with a configuration file. */
	/**
	 * With an SMTP server configured, sign-up emails the code instead of returning it, at most once
	 * a minute to an address, and fails without keeping the sign-up if the email is refused. The
	 * SMTP server is a fake that records what it receives.
	 */
	static void email(Path dir) throws Exception {
		try (FakeSmtp smtp = new FakeSmtp()) {
			Path config = dir.resolve("mail.properties");
			ServerConfig.empty().with("port", "0").with("storage", "memory").with("mail.smtp.host", "127.0.0.1")
					.with("mail.smtp.port", String.valueOf(smtp.port())).with("mail.smtp.security", "none")
					.with("mail.from", "MultiList <multilist@example.com>").with("mail.helo", "test.example.com").write(config);
			Server server = new Server(config);
			try {
				String email = "mail-" + id() + "@example.com";
				Response started = send(SharingProtocol.signUp(server.origin, email, PASSWORD), 200);
				assert code(started) == null : "The code is emailed, not shown on the page.";
				String message = smtp.take();
				assert message.contains("MAIL FROM:<multilist@example.com>") && message.contains("RCPT TO:<" + email + ">") : message;
				assert message.contains("\r\nFrom: MultiList <multilist@example.com>\r\n") && message.contains("\r\nTo: " + email + "\r\n")
						&& message.contains("\r\nSubject: Your MultiList confirmation code\r\n") : message;
				java.util.regex.Matcher code = java.util.regex.Pattern.compile("confirmation code is (\\d{6})\\.").matcher(message);
				assert code.find() : message;

				// Asking again within a minute sends nothing.
				String again = errorMessage(send(SharingProtocol.signUp(server.origin, email, PASSWORD), 429));
				assert again.startsWith("A code was sent to this address less than a minute ago.") : again;
				assert smtp.received() == 0;

				// The emailed code creates the account.
				assert session(send(SharingProtocol.confirm(server.origin, email, code.group(1)), 200)).account.email.equals(email);

				// A forgotten password is reset with an emailed code, which signs out every session.
				String origin = server.origin;
				Session before = session(send(SharingProtocol.signIn(origin, email, PASSWORD), 200));
				Response issued = send(SharingProtocol.pair(origin, before.token), 200);
				Pairing pairing = SharingProtocol.pairing(issued.status(), issued.body());
				Response asked = send(SharingProtocol.forgotPassword(origin, email), 200);
				acknowledged(asked);
				String resetMail = smtp.take();
				assert resetMail.contains("RCPT TO:<" + email + ">")
						&& resetMail.contains("\r\nSubject: Your MultiList password reset code\r\n") : resetMail;
				java.util.regex.Matcher reset = java.util.regex.Pattern.compile("password reset code is (\\d{6})\\.").matcher(resetMail);
				assert reset.find() : resetMail;
				String resetCode = reset.group(1);

				// Asking again within a minute, or for an address no account uses, sends nothing and replies alike.
				Response nobody = send(SharingProtocol.forgotPassword(origin, "nobody-" + id() + "@example.com"), 200);
				send(SharingProtocol.forgotPassword(origin, email), 200);
				assert new JSONObject(nobody.body()).keySet().equals(new JSONObject(asked.body()).keySet()) : nobody.body();
				assert smtp.received() == 0;

				String wrongCode = resetCode.equals("000000") ? "111111" : "000000";
				failsWith("That code is not right. Check it and try again.",
						() -> SharingProtocol.resetPassword(origin, email, wrongCode, NEW_PASSWORD));
				failsWith("Choose a password of at least 8 characters.",
						() -> SharingProtocol.resetPassword(origin, email, resetCode, "short"));
				Session afterReset = session(send(SharingProtocol.resetPassword(origin, email, resetCode, NEW_PASSWORD), 200));
				assert afterReset.account.email.equals(email);
				failsWith("Your sign-in has expired. Sign in again.", () -> SharingProtocol.account(origin, before.token));
				failsWith("That code is not right, or it has expired or been used. Get a new one from a device that is signed in.",
						() -> SharingProtocol.redeem(origin, pairing.code));
				failsWith("This code has expired. Ask for a new one.",
						() -> SharingProtocol.resetPassword(origin, email, resetCode, "yet another password"));
				failsWith("The email address or password is not right.", () -> SharingProtocol.signIn(origin, email, PASSWORD));
				session(send(SharingProtocol.signIn(origin, email, NEW_PASSWORD), 200));
				account(send(SharingProtocol.account(origin, afterReset.token), 200));

				// A refused email fails the sign-up, which is not kept.
				smtp.refuseRecipients = true;
				String refused = "refused-" + id() + "@example.com";
				String failure = errorMessage(send(SharingProtocol.signUp(server.origin, refused, PASSWORD), 503));
				assert failure.equals("The server could not send the confirmation email. Try again later.") : failure;
				smtp.take();
				send(SharingProtocol.confirm(server.origin, refused, "123456"), 410);
				smtp.refuseRecipients = false;

				// An address the server cannot send to is refused before anything is sent.
				send(SharingProtocol.signUp(server.origin, "caf\u00e9-" + id() + "@example.com", PASSWORD), 400);
				assert smtp.received() == 0;
			} finally {
				server.stop();
			}

			// --test-email sends a test message.
			Process test = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"),
					"edu.cornell.cs.multilist.server.SharingServer", config.toString(), "--test-email", "operator@example.com")
					.redirectErrorStream(true).start();
			String output = new String(test.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			assert test.waitFor() == 0 && output.contains("accepted a test message to operator@example.com") : output;
			String message = smtp.take();
			assert message.contains("RCPT TO:<operator@example.com>") && message.contains("MultiList test message") : message;

			// Over STARTTLS, with a self-signed certificate: accepted only with mail.smtp.verify=false.
			smtp.offerTls(dir);
			ServerConfig tls = ServerConfig.load(config).with("mail.smtp.security", "starttls");
			for (boolean verify : new boolean[] {false, true}) {
				Path tlsConfig = dir.resolve("mail-tls-" + verify + ".properties");
				tls.with("mail.smtp.verify", String.valueOf(verify)).write(tlsConfig);
				Process check = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"),
						"edu.cornell.cs.multilist.server.SharingServer", tlsConfig.toString(), "--test-email", "tls@example.com")
						.redirectErrorStream(true).start();
				String result = new String(check.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
				int status = check.waitFor();
				if (verify) {
					assert status != 0 && result.contains("PKIX") : "An unknown certificate is refused: " + result;
				} else {
					assert status == 0 : result;
					String sent = smtp.take();
					assert sent.contains("STARTTLS") && sent.contains("[TLS]") && sent.contains("RCPT TO:<tls@example.com>") : sent;
				}
			}
		}
		System.out.println("Sign-up and password resets emailed codes through SMTP, at most once a minute to an address.");
	}

	/**
	 * A fake SMTP server on a loopback port, which accepts every message, or refuses every
	 * recipient while refuseRecipients is set, and records each conversation's commands and data.
	 */
	private static final class FakeSmtp implements AutoCloseable {
		private final java.net.ServerSocket socket = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
		private final java.util.concurrent.BlockingQueue<String> messages = new java.util.concurrent.LinkedBlockingQueue<>();
		volatile boolean refuseRecipients;
		/** Offers STARTTLS with a self-signed certificate once set. */
		private volatile javax.net.ssl.SSLSocketFactory tls;

		FakeSmtp() throws IOException {
			Thread accept = new Thread(() -> {
				while (!socket.isClosed()) {
					try (java.net.Socket client = socket.accept()) {
						converse(client);
					} catch (IOException e) {
						// Closed, or the client went away.
					}
				}
			});
			accept.setDaemon(true);
			accept.start();
		}

		int port() {
			return socket.getLocalPort();
		}

		/** Offer STARTTLS from now on, with a new self-signed certificate kept in dir. */
		void offerTls(Path dir) throws Exception {
			Path store = dir.resolve("smtp.p12");
			Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
					"-genkeypair", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", "changeit",
					"-alias", "smtp", "-keyalg", "EC", "-dname", "CN=127.0.0.1", "-validity", "1")
					.redirectErrorStream(true).start();
			String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			if (keytool.waitFor() != 0) throw new AssertionError("keytool failed: " + output);
			java.security.KeyStore keys = java.security.KeyStore.getInstance("PKCS12");
			try (java.io.InputStream in = Files.newInputStream(store)) {
				keys.load(in, "changeit".toCharArray());
			}
			javax.net.ssl.KeyManagerFactory managers = javax.net.ssl.KeyManagerFactory.getInstance("PKIX");
			managers.init(keys, "changeit".toCharArray());
			javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
			context.init(managers.getKeyManagers(), null, null);
			tls = context.getSocketFactory();
		}

		private void converse(java.net.Socket client) throws IOException {
			StringBuilder transcript = new StringBuilder();
			try {
				converse(client, transcript);
			} finally {
				messages.add(transcript.toString());
			}
		}

		private void converse(java.net.Socket client, StringBuilder transcript) throws IOException {
			BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
			java.io.Writer out = new java.io.OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII);
			// After STARTTLS, the client speaks first.
			if (!(client instanceof javax.net.ssl.SSLSocket)) {
				out.write("220 fake.example.com ESMTP\r\n");
				out.flush();
			}
			for (String line; (line = in.readLine()) != null; ) {
				transcript.append(line).append("\r\n");
				String command = line.toUpperCase(java.util.Locale.ROOT);
				if (command.startsWith("EHLO")) {
					boolean offer = tls != null && !(client instanceof javax.net.ssl.SSLSocket);
					out.write("250-fake.example.com\r\n" + (offer ? "250-STARTTLS\r\n" : "") + "250 8BITMIME\r\n");
				} else if (command.startsWith("STARTTLS") && tls != null) {
					out.write("220 Ready to start TLS\r\n");
					out.flush();
					javax.net.ssl.SSLSocket secure = (javax.net.ssl.SSLSocket) tls.createSocket(client, null, client.getPort(), false);
					secure.setUseClientMode(false);
					secure.startHandshake();
					transcript.append("[TLS]\r\n");
					converse(secure, transcript);
					return;
				} else if (command.startsWith("RCPT") && refuseRecipients) {
					out.write("550 No such user\r\n");
				} else if (command.startsWith("DATA")) {
					out.write("354 Go ahead\r\n");
					out.flush();
					for (String data; (data = in.readLine()) != null && !data.equals("."); ) {
						transcript.append(data.startsWith("..") ? data.substring(1) : data).append("\r\n");
					}
					out.write("250 Queued\r\n");
				} else if (command.startsWith("QUIT")) {
					out.write("221 Bye\r\n");
					out.flush();
					break;
				} else if (command.startsWith("RSET") || command.startsWith("NOOP")) {
					out.write("250 OK\r\n");
				} else {
					out.write("250 OK\r\n");
				}
				out.flush();
			}
		}

		/** Return the next conversation, waiting up to ten seconds for it. */
		String take() throws InterruptedException {
			String message = messages.poll(10, TimeUnit.SECONDS);
			if (message == null) throw new AssertionError("No message reached the SMTP server.");
			return message;
		}

		/** Return how many conversations are waiting to be taken. */
		int received() {
			return messages.size();
		}

		@Override
		public void close() throws IOException {
			socket.close();
		}
	}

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
