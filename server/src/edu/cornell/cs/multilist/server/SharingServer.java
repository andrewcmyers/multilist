package edu.cornell.cs.multilist.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.server.AccountStore.User;
import edu.cornell.cs.multilist.server.PublicationStore.View;
import edu.cornell.cs.multilist.server.StoreRows.EntryRow;
import edu.cornell.cs.multilist.server.StoreRows.ItemRow;
import edu.cornell.cs.multilist.server.StoreRows.Receipt;
import edu.cornell.cs.multilist.sharing.Wire;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A single-process authoritative server for shared checklists. It keeps one global graph of
 * items. An item's ID is the capability to read and edit the item and everything reachable from
 * it: a request names an item in its URL and works on what that item reaches.
 *
 * <p>Anyone with an item's ID can read it, check items off, and make edits that use no more
 * space. Sharing a list and adding to one need a signed-in user, whose quota limits the space
 * that the items and links they add use. Requests carry the user's session token from
 * {@link Accounts} as a bearer token.
 */
public final class SharingServer {
	private static final String ROOT_PATH = "/multilist/";
	/** The web app, under ROOT_PATH so that one proxy rule serves everything. An item ID is never "app". */
	private static final String APP_PATH = ROOT_PATH + "app/";
	/** Where the web app's menu downloads the Android app, when android.apk.file is set. */
	private static final String APK_PATH = APP_PATH + "MultiList.apk";
	/**
	 * A web app file through its version's path, v/VERSION/NAME, by which the page loads its
	 * script and style sheet so that a browser fetches them afresh when they change.
	 */
	private static final Pattern VERSIONED_APP_FILE = Pattern.compile("v/([0-9a-f]+)/(.+)");
	/** The files of the web app, by path under APP_PATH, read from the resources once. */
	private static final Map<String, byte[]> APP_FILES = new ConcurrentHashMap<>();
	/** The web app loads only its own files and talks only to this server. */
	private static final String APP_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
			+ "connect-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
	/** The largest sync request, which carries at most MAX_BATCH operations. */
	private static final int MAX_SYNC_BODY = 512 * 1024;
	/** Accounts are at ROOT_PATH + "account", which is never an item ID. */
	private static final String ACCOUNT_PATH = ROOT_PATH + "account";
	private static final int MAX_ACCOUNT_BODY = 4096;
	/** The path of a signed-in user's list of shared lists, which their apps show under Shared. */
	private static final String SHARED_PATH = ACCOUNT_PATH + "/shared";
	/** The most list IDs one request to SHARED_PATH may remove, add, or claim, each, and its largest body. */
	private static final int MAX_SHARED_CHANGES = 1000, MAX_SHARED_BODY = 160 * 1024;
	/**
	 * A list of 10,000 items takes about 4 MB as JSON. A published list must fit in
	 * SharingProtocol.MAX_RESPONSE, which the clients read, so keep bytes well below it.
	 */
	private static final Limits STANDARD_LIMITS = new Limits(8 * 1024 * 1024, 10_000, 60_000, 500, 10_000,
			1_000_000, 6_000_000);
	private static final Limits DEBUG_LIMITS = new Limits(16 * 1024 * 1024, 20_000, 120_000, 2000, 40_000,
			2_000_000, 12_000_000);
	private static final int MAX_BATCH = 64;
	private static final int MAX_OPERATIONS_PER_MINUTE = 240;
	/** The default quota of a new user, in bytes. */
	private static final long INITIAL_QUOTA = 100 * 1024;
	private final PublicationStore store;
	private final Accounts accounts;
	private final boolean localDebug;
	private final Limits limits;
	/** The Android app's APK file, read on each download so it can be replaced, or null if none is offered. */
	private final Path androidApp;
	private long[] totals;
	private long totalsCounted;

	/**
	 * Start the server on loopback behind an optional HTTPS reverse proxy; or with --set-quota,
	 * set the quota of the user with an email address, in bytes, and exit; or with
	 * --reset-password, ask at the terminal for a new password for the user with an email address,
	 * set it, sign that user out everywhere, and exit. With storage=file, stop the server before
	 * setting a quota or password, since a running server keeps the file's state in memory.
	 */
	public static void main(String[] args) throws IOException, SQLException {
		boolean localDebug = args.length == 2 && args[1].equals("--local-debug");
		boolean setQuota = args.length == 4 && args[1].equals("--set-quota");
		boolean testEmail = args.length == 3 && args[1].equals("--test-email");
		boolean resetPassword = args.length == 3 && args[1].equals("--reset-password");
		if (args.length != 1 && !localDebug && !setQuota && !testEmail && !resetPassword) {
			throw new IllegalArgumentException("Usage: SharingServer CONFIG_FILE [--local-debug | --set-quota EMAIL BYTES "
					+ "| --reset-password EMAIL | --test-email ADDRESS]");
		}
		ServerConfig config = ServerConfig.load(Path.of(args[0]));
		Mailer mailer = Mailer.fromConfig(config);
		if (testEmail) {
			if (mailer == null) throw new IllegalArgumentException("Set mail.smtp.host and mail.from in " + args[0] + " first.");
			mailer.send(args[2], "MultiList test message", "This message tests the MultiList sharing server's email settings.\n"
					+ "Confirmation codes will reach this address the same way.\n");
			System.out.println("The SMTP server accepted a test message to " + args[2] + ".");
			return;
		}
		PublicationStore store = switch (config.required("storage")) {
			case "mysql" -> MySqlPublicationStore.fromConfig(config);
			case "memory" -> new LocalPublicationStore(null);
			case "file" -> new LocalPublicationStore(config.path("state.file"));
			default -> throw new IllegalArgumentException("storage must be file, memory, or mysql.");
		};
		if (setQuota) {
			String email = args[2].trim().toLowerCase(java.util.Locale.ROOT);
			long quota = Long.parseLong(args[3]);
			if (quota < 0) throw new IllegalArgumentException("A quota is a number of bytes, 0 or more.");
			if (!store.setQuota(email, quota)) throw new IllegalArgumentException("No user has the email address " + email + ".");
			System.out.println("The quota of " + email + " is now " + quota + " bytes.");
			return;
		}
		if (resetPassword) {
			String email = args[2].trim().toLowerCase(java.util.Locale.ROOT);
			AccountStore.User user = store.userByEmail(email);
			if (user == null) throw new IllegalArgumentException("No user has the email address " + email + ".");
			String password = askNewPassword(email);
			store.setPassword(user.id(), Accounts.hashPassword(password), true);
			System.out.println("Set a new password for " + email + " and signed them out on all their devices.");
			return;
		}
		String quota = config.optional("accounts.initial.quota");
		long initialQuota = quota == null ? INITIAL_QUOTA : Long.parseLong(quota);
		Path androidApp = config.optionalPath("android.apk.file");
		SharingServer state = new SharingServer(store, localDebug, androidApp, initialQuota, mailer);
		System.setProperty("sun.net.httpserver.maxReqTime", "10");
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", config.port()), 16);
		server.createContext("/", state::handle);
		server.setExecutor(Executors.newFixedThreadPool(4));
		server.start();
		System.out.println("MultiList sharing server listening on " + server.getAddress());
		if (localDebug) System.out.println("Local debug: anyone may share lists without signing in. Do not expose this server.");
		if (mailer == null) {
			System.out.println("No mail.smtp.host is set, so sign-up shows confirmation codes on the page instead of emailing them.");
		}
		if (androidApp != null && !Files.isRegularFile(androidApp)) {
			System.out.println("The Android app is not offered until this file exists: " + androidApp);
		}
	}

	/**
	 * Ask at the terminal, without showing what is typed, for a new password for the user email,
	 * twice, and return it; or, without a terminal, read it from the first line of standard input.
	 * Throws IllegalArgumentException if there is none, the two differ, or the password is too
	 * short or too long.
	 */
	private static String askNewPassword(String email) throws IOException {
		java.io.Console console = System.console();
		String password;
		if (console == null) {
			password = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
			if (password == null) throw new IllegalArgumentException("No password was given on standard input.");
		} else {
			char[] first = console.readPassword("New password for %s: ", email);
			char[] second = console.readPassword("The same password again: ");
			if (first == null || second == null) throw new IllegalArgumentException("No password was entered.");
			password = new String(first);
			if (!password.equals(new String(second))) throw new IllegalArgumentException("The passwords differ.");
		}
		try {
			return Accounts.newPassword(password);
		} catch (RequestFailure e) {
			throw new IllegalArgumentException(e.getMessage());
		}
	}

	/**
	 * Storage limits: for one checklist, meaning everything one item reaches, the stored bytes,
	 * items, links, and name and note lengths; and for the whole server, the items and links.
	 */
	private record Limits(int bytes, int items, int links, int nameLength, int noteLength,
			int serverItems, int serverLinks) {}

	/** Serve checklists using the selected transaction store, giving new users initialQuota bytes. */
	private SharingServer(PublicationStore store, boolean localDebug, Path androidApp, long initialQuota, Mailer mailer) {
		this.androidApp = androidApp;
		this.store = store;
		accounts = new Accounts(store, initialQuota, mailer);
		this.localDebug = localDebug;
		limits = localDebug ? DEBUG_LIMITS : STANDARD_LIMITS;
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			String requestPath = exchange.getRequestURI().getRawPath();
			String method = exchange.getRequestMethod();
			if (requestPath.equals("/") || requestPath.equals("/multilist") || requestPath.equals(ROOT_PATH)) {
				sendStatus(exchange, method);
				return;
			}
			if (requestPath.equals(ROOT_PATH + "app")) {
				redirect(exchange, APP_PATH);
				return;
			}
			if (requestPath.equals(APK_PATH)) {
				sendAndroidApp(exchange, method);
				return;
			}
			if (requestPath.startsWith(APP_PATH)) {
				sendAppFile(exchange, method, requestPath.substring(APP_PATH.length()));
				return;
			}
			if (!requestPath.startsWith(ROOT_PATH)) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			try {
				String auth = exchange.getRequestHeaders().getFirst("Authorization");
				if (requestPath.equals(SHARED_PATH)) {
					if (!method.equals("POST")) throw new RequestFailure(404);
					send(exchange, 200, sharedLists(accounts.user(auth), read(exchange, MAX_SHARED_BODY)));
					return;
				}
				if (requestPath.equals(ACCOUNT_PATH) || requestPath.startsWith(ACCOUNT_PATH + "/")) {
					JSONObject body = method.equals("POST") ? read(exchange, MAX_ACCOUNT_BODY) : null;
					send(exchange, 200, accounts.handle(method, requestPath.substring(ACCOUNT_PATH.length()), body, auth));
					return;
				}
				String[] path = requestPath.substring(ROOT_PATH.length()).split("/", -1);
				Id id = Wire.id(path[0]);
				if (path.length == 1 && method.equals("PUT")) {
					User user = accounts.user(auth);
					if (user == null && !localDebug) throw RequestFailure.signIn("Sign in to share lists.");
					if (user != null && user.quota() <= 0) {
						throw new RequestFailure(403, "Your account cannot share lists. Ask the server's operator for space.");
					}
					JSONObject payload = read(exchange, limits.bytes);
					String[] published = new String[1];
					long[] counts = totals();
					JSONObject reply = store.transact(true, view -> {
						published[0] = null;
						return publish(view, id, payload, published, counts, user);
					});
					// Report only after the transaction commits, since a store may retry it.
					if (published[0] != null) {
						System.out.println(Instant.now().truncatedTo(ChronoUnit.SECONDS) + " " + published[0]);
					}
					// Each list a user shares appears under Shared in their apps.
					if (user != null && !reply.getJSONArray("items").isEmpty()) {
						store.addSharedList(user.id(), id, System.currentTimeMillis());
					}
					send(exchange, 200, reply);
				} else if (path.length == 1 && method.equals("GET") && openedInBrowser(exchange)) {
					// A share link opened in a browser opens the web app, which offers to add the checklist.
					redirect(exchange, APP_PATH + "#open=" + id);
				} else if (path.length == 1 && method.equals("GET")) {
					send(exchange, 200, transact(false, view -> fetch(view, id)));
				} else if (path.length == 2 && path[1].equals("sync") && method.equals("POST")) {
					JSONObject body = read(exchange, MAX_SYNC_BODY);
					String cursor = body.has("cursor") ? Wire.id(body.getString("cursor")).toString() : null;
					if (body.length() != (cursor == null ? 1 : 2)) throw new RequestFailure(400);
					JSONArray batch = body.getJSONArray("operations");
					User user = accounts.user(auth);
					long[] counts = batch.isEmpty() ? null : totals();
					// Read before the transaction begins, so that it sees every transaction stamped up to the watermark.
					long watermark = store.watermark();
					send(exchange, 200, transact(!batch.isEmpty(),
							view -> sync(view, id, batch, cursor, user, watermark, counts)));
				} else {
					send(exchange, 404, new JSONObject());
				}
			} catch (RequestFailure e) {
				String detail = e.getMessage();
				if (localDebug && detail != null) System.out.println(detail);
				JSONObject reply = new JSONObject().put("message", detail);
				if (e.signIn) reply.put("signIn", true);
				send(exchange, e.status, reply);
			} catch (JSONException e) {
				send(exchange, 400, new JSONObject());
			} catch (SQLException e) {
				System.err.println("MySQL request failed (" + e.getSQLState() + "/" + e.getErrorCode() + ")");
				send(exchange, 503, new JSONObject().put("message", "Sharing storage is temporarily unavailable."));
			}
		}
	}

	/**
	 * Answer a request from user for the lists under their Shared item, which are the lists they
	 * have shared and those they added to it: first forget those in the body's "remove" array;
	 * record those in its "add" array, which may be lists others shared, since knowing a list's ID
	 * is the right to use it; and record those in its "claim" array that user created, which are
	 * lists shared before Shared existed. Then return the IDs of the lists that the server still
	 * has, as "lists".
	 */
	private JSONObject sharedLists(User user, JSONObject body) throws IOException, SQLException, RequestFailure {
		if (user == null) throw RequestFailure.signIn("Sign in first.");
		List<Id> remove = ids(body.optJSONArray("remove", new JSONArray()));
		List<Id> add = ids(body.optJSONArray("add", new JSONArray()));
		List<Id> claim = ids(body.optJSONArray("claim", new JSONArray()));
		if (!remove.isEmpty()) store.removeSharedLists(user.id(), remove);
		if (!add.isEmpty() || !claim.isEmpty()) {
			JSONObject accepted = store.transact(false, view -> {
				JSONObject found = new JSONObject();
				for (ItemRow row : view.items(add).values()) if (!row.retired()) found.put(row.id().toString(), true);
				for (ItemRow row : view.items(claim).values()) {
					if (user.id().equals(row.owner()) && !row.retired()) found.put(row.id().toString(), true);
				}
				return found;
			});
			long now = System.currentTimeMillis();
			for (Id id : add) if (accepted.has(id.toString())) store.addSharedList(user.id(), id, now);
			for (Id id : claim) if (accepted.has(id.toString())) store.addSharedList(user.id(), id, now);
		}
		List<Id> lists = store.sharedLists(user.id());
		JSONObject live = store.transact(false, view -> {
			JSONObject found = new JSONObject();
			for (ItemRow row : view.items(lists).values()) if (!row.retired()) found.put(row.id().toString(), true);
			return found;
		});
		JSONArray reply = new JSONArray();
		for (Id id : lists) if (live.has(id.toString())) reply.put(id.toString());
		return new JSONObject().put("lists", reply);
	}

	/** Return the IDs in values, of which there may be at most MAX_SHARED_CHANGES. */
	private static List<Id> ids(JSONArray values) throws RequestFailure {
		if (values.length() > MAX_SHARED_CHANGES) throw new RequestFailure(413);
		List<Id> ids = new ArrayList<>();
		for (int i = 0; i < values.length(); i++) ids.add(Wire.id(values.getString(i)));
		return ids;
	}

	/** Run request, in a transaction that writes if write is true or the request asks for one. */
	private JSONObject transact(boolean write, PublicationStore.Request request)
			throws IOException, SQLException, RequestFailure {
		JSONObject reply = store.transact(write, request);
		return reply != null ? reply : store.transact(true, request);
	}

	/** Confirm that the HTTP server is reachable without looking up a checklist. */
	private static void sendStatus(HttpExchange exchange, String method) throws IOException {
		if (!method.equals("GET") && !method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Allow", "GET, HEAD");
			exchange.sendResponseHeaders(405, -1);
			return;
		}
		byte[] message = "MultiList sharing server is running.\n".getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		if (method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Content-Length", Integer.toString(message.length));
			exchange.sendResponseHeaders(200, -1);
		} else {
			exchange.sendResponseHeaders(200, message.length);
			exchange.getResponseBody().write(message);
		}
	}

	/** Return whether the request is a browser opening the URL as a page, rather than a client's request. */
	private static boolean openedInBrowser(HttpExchange exchange) {
		return "navigate".equals(exchange.getRequestHeaders().getFirst("Sec-Fetch-Mode"))
				&& "document".equals(exchange.getRequestHeaders().getFirst("Sec-Fetch-Dest"));
	}

	private static void redirect(HttpExchange exchange, String location) throws IOException {
		exchange.getResponseHeaders().set("Location", location);
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		exchange.sendResponseHeaders(303, -1);
	}

	/** Send the web app's file at path, the index page if path is empty. */
	/** Send the Android app's APK file, or 404 if none is configured or the file is missing. */
	private void sendAndroidApp(HttpExchange exchange, String method) throws IOException {
		if (!method.equals("GET") && !method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Allow", "GET, HEAD");
			exchange.sendResponseHeaders(405, -1);
			return;
		}
		// Open the file once, so that a copy moved into its place during a download does not mix versions.
		try (FileChannel apk = androidApp == null ? null : openFile(androidApp)) {
			if (apk == null) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			long size = apk.size();
			exchange.getResponseHeaders().set("Content-Type", "application/vnd.android.package-archive");
			exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"MultiList.apk\"");
			exchange.getResponseHeaders().set("Cache-Control", "no-cache");
			exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
			if (method.equals("HEAD")) {
				exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
				exchange.sendResponseHeaders(200, -1);
			} else {
				exchange.sendResponseHeaders(200, size);
				try (OutputStream body = exchange.getResponseBody()) {
					Channels.newInputStream(apk).transferTo(body);
				}
			}
		}
	}

	/** Open a regular file for reading, or return null if there is none. */
	private static FileChannel openFile(Path file) throws IOException {
		if (!Files.isRegularFile(file)) return null;
		try {
			return FileChannel.open(file, StandardOpenOption.READ);
		} catch (NoSuchFileException e) {
			return null;
		}
	}

	private static void sendAppFile(HttpExchange exchange, String method, String path) throws IOException {
		if (!method.equals("GET") && !method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Allow", "GET, HEAD");
			exchange.sendResponseHeaders(405, -1);
			return;
		}
		String name = path.isEmpty() ? "index.html" : path;
		// A file of the current version never changes, so a browser may keep it. Another
		// version's path, from a page loaded before the server changed, gets the current file.
		boolean lasting = false;
		Matcher versioned = VERSIONED_APP_FILE.matcher(name);
		if (versioned.matches()) {
			byte[] version = appFile("version.txt");
			lasting = version != null && versioned.group(1).equals(new String(version, StandardCharsets.UTF_8).trim());
			name = versioned.group(2);
		}
		String type = contentType(name);
		byte[] content = type == null || !name.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*")
				? null : appFile(name);
		if (content == null) {
			exchange.sendResponseHeaders(404, -1);
			return;
		}
		exchange.getResponseHeaders().set("Content-Type", type);
		// Revalidate the page on each visit, so that a new server version's page is used at once.
		exchange.getResponseHeaders().set("Cache-Control", lasting && !name.endsWith(".html") ? "max-age=31536000, immutable" : "no-cache");
		exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
		exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
		if (name.endsWith(".html")) exchange.getResponseHeaders().set("Content-Security-Policy", APP_POLICY);
		if (method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Content-Length", Integer.toString(content.length));
			exchange.sendResponseHeaders(200, -1);
		} else {
			exchange.sendResponseHeaders(200, content.length);
			exchange.getResponseBody().write(content);
		}
	}

	/** Return the content type to serve a web app file as, or null if the server does not serve such files. */
	private static String contentType(String name) {
		if (name.endsWith(".html")) return "text/html; charset=utf-8";
		if (name.endsWith(".js") || name.endsWith(".mjs")) return "text/javascript; charset=utf-8";
		if (name.endsWith(".css")) return "text/css; charset=utf-8";
		if (name.endsWith(".svg")) return "image/svg+xml";
		return null;
	}

	/** Return the content of the web app's file name, or null if there is none. */
	private static byte[] appFile(String name) throws IOException {
		byte[] cached = APP_FILES.get(name);
		if (cached != null) return cached;
		try (var stream = SharingServer.class.getResourceAsStream("/web/" + name)) {
			if (stream == null) return null;
			byte[] content = stream.readAllBytes();
			APP_FILES.put(name, content);
			return content;
		}
	}

	/** Return whether user, or no user if null, may add items and links and enlarge text. */
	private boolean mayAdd(User user) {
		return user == null ? localDebug : user.quota() > 0;
	}

	private static JSONObject read(HttpExchange exchange, int maxBytes) throws IOException, RequestFailure {
		byte[] bytes = exchange.getRequestBody().readNBytes(maxBytes + 1);
		if (bytes.length > maxBytes) {
			throw new RequestFailure(413, "The request exceeds the server's " + maxBytes + "-byte limit.");
		}
		return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
	}

	/** Respond with status and value as JSON, or for a HEAD request with only its headers. */
	private static void send(HttpExchange exchange, int status, JSONObject value) throws IOException {
		byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		if (exchange.getRequestMethod().equals("HEAD")) {
			exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
			exchange.sendResponseHeaders(status, -1);
		} else {
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
		}
	}

	/** Return the numbers of live items and links, counted at most once a minute: the server-wide limits are approximate. */
	private synchronized long[] totals() throws SQLException {
		long now = System.currentTimeMillis();
		if (totals == null || now - totalsCounted > 60_000) {
			totals = store.totals();
			totalsCounted = now;
		}
		return totals;
	}

	/** Return the snapshot of what root reaches in graph, with the retirements it saw. */
	private static JSONObject snapshot(TransactionGraph graph, Id root) throws SQLException {
		Set<Id> notices = new TreeSet<>(graph.visibleRetirements(root).keySet());
		return Wire.snapshot(new Snapshot(root, graph.items, graph.versions, notices));
	}

	/** Return the snapshot of what the item id reaches, recording id as an entry point. */
	private static JSONObject fetch(View view, Id id) throws SQLException, RequestFailure {
		TransactionGraph graph = new TransactionGraph(view, null);
		graph.enter(id);
		Item root = graph.item(id);
		if (root == null && !graph.visibleRetirement(id, id)) throw new RequestFailure(404);
		if (root != null) graph.loadReachable(root);
		if (!graph.save()) return null;
		return snapshot(graph, id);
	}

	/**
	 * Store the checklist in payload, rooted at id, and return its snapshot. The server keeps its
	 * own copies of the items in payload that it already has, ignoring their records, as when the
	 * device that publishes was disconnected from this server and later reconnected. New items are
	 * stored with their links. A link in payload from an item the server has to a new item is added,
	 * if the checklist reaches that item and the link makes no cycle, so items added while
	 * disconnected are kept. New items that the checklist does not reach, because their parents
	 * were completed and removed here, are not stored; neither are links to such items. If nothing
	 * in payload is new, store nothing and return the snapshot of id. When a checklist is stored,
	 * set report[0] to a line describing it. The new items and links use the space of user, if not null.
	 */
	private JSONObject publish(View view, Id id, JSONObject payload, String[] report, long[] totals, User user)
			throws IOException, SQLException, RequestFailure {
		TransactionGraph graph = new TransactionGraph(view, user == null ? null : user.id());
		graph.enter(id);
		Item existing = graph.item(id);
		if (existing == null && graph.visibleRetirement(id, id)) {
			graph.save();
			return snapshot(graph, id);
		}
		if (existing == null && graph.retired(id)) {
			throw new RequestFailure(409, "This list was completed and removed on the server, so this copy cannot be shared.");
		}
		if (payload.isEmpty()) {
			if (existing == null) throw new RequestFailure(404);
			return storedSnapshot(graph, existing);
		}
		int count = payload.getJSONArray("items").length();
		if (count > limits.items) {
			throw new RequestFailure(413, "This list contains " + count + " items. The server allows "
					+ limits.items + " per list.");
		}
		Snapshot body = Wire.snapshot(payload);
		if (!id.equals(body.root) || body.items.isEmpty()) throw new RequestFailure(400);

		// Sort the items into those the server has, those it removed, and new ones.
		graph.load(body.items.keySet());
		Map<Id, Item> added = new LinkedHashMap<>();
		List<Item> stored = new ArrayList<>();
		for (Item item : body.items.values()) {
			Item kept = graph.items.get(item.id());
			if (kept != null) stored.add(kept);
			else if (!graph.retired(item.id())) added.put(item.id(), item);
		}
		if (added.isEmpty()) return storedSnapshot(graph, existing);
		validatePublication(body, added);
		for (Item item : stored) graph.loadReachable(item);

		// The links of the new items, and the links from stored items to new ones.
		Map<Item, List<Map.Entry<Id, Id>>> links = new LinkedHashMap<>();
		List<Id[]> adoptions = new ArrayList<>();
		List<Id> linkIds = new ArrayList<>();
		for (Item item : body.items.values()) {
			boolean isNew = added.get(item.id()) == item;
			List<Map.Entry<Id, Id>> children = new ArrayList<>();
			for (Item child : item.orderedKids()) {
				for (Id link : item.linkIds(child)) {
					if (isNew) {
						children.add(Map.entry(link, child.id()));
					} else if (added.containsKey(child.id())) {
						adoptions.add(new Id[] { item.id(), link, child.id() });
					} else {
						continue;
					}
					linkIds.add(link);
				}
			}
			if (isNew) links.put(item, children);
		}
		Set<Id> used = graph.usedLinks(linkIds);
		for (List<Map.Entry<Id, Id>> children : links.values()) {
			for (Map.Entry<Id, Id> link : children) if (used.contains(link.getKey())) throw new RequestFailure(409);
		}
		for (Item item : added.values()) for (Item child : new ArrayList<Item>(toList(item.orderedKids()))) item.detachKid(child);
		for (Map.Entry<Item, List<Map.Entry<Id, Id>>> entry : links.entrySet()) {
			for (Map.Entry<Id, Id> link : entry.getValue()) {
				Item child = added.containsKey(link.getValue()) ? added.get(link.getValue())
						: graph.items.get(link.getValue());
				if (child != null) entry.getKey().addSharedKid(child, link.getKey());
			}
		}

		// Add the links from stored items that the checklist reaches, until no more apply.
		Item root = existing != null ? existing : added.get(id);
		List<Id[]> adopted = new ArrayList<>();
		for (boolean progress = true; progress; ) {
			progress = false;
			Set<Item> reachable = root.reachableItems();
			for (Iterator<Id[]> remaining = adoptions.iterator(); remaining.hasNext(); ) {
				Id[] adoption = remaining.next();
				Item parent = graph.items.get(adoption[0]);
				if (!reachable.contains(parent)) continue;
				remaining.remove();
				Item child = added.get(adoption[2]);
				if (used.contains(adoption[1]) || child.reachableItems().contains(parent)) continue;
				parent.addSharedKid(child, adoption[1]);
				adopted.add(adoption);
				progress = true;
			}
		}
		Set<Item> reachable = root.reachableItems();
		for (Iterator<Item> items = added.values().iterator(); items.hasNext(); ) {
			Item item = items.next();
			if (reachable.contains(item)) continue;
			for (Item child : new ArrayList<Item>(toList(item.orderedKids()))) item.detachKid(child);
			items.remove();
		}
		if (added.isEmpty()) return storedSnapshot(graph, existing);
		int newLinks = adopted.size() + linkCount(added.values());
		if (totals[0] + added.size() > limits.serverItems || totals[1] + newLinks > limits.serverLinks) {
			throw new RequestFailure(413, "The server has no room for this list.");
		}
		if (user != null) {
			long bytes = (long) newLinks * StoreRows.LINK_BYTES;
			for (Item item : added.values()) bytes += StoreRows.itemBytes(item.name(), item.note());
			Accounts.Space space = new Accounts.Space(store, user);
			if (!space.use(user.id(), bytes)) {
				throw new RequestFailure(413, "Sharing this list takes " + kilobytes(bytes) + " of space, and your account has "
						+ kilobytes(space.left(user.id())) + " left.");
			}
		}
		for (Item item : added.values()) graph.create(item, item.id());
		graph.loadReachable(root);
		checkChecklist(graph.scope(id));
		for (Id[] adoption : adopted) {
			if (!added.get(adoption[2]).isAnnotation()) {
				refreshAfterLinkEdit(graph, new JSONArray(), graph.items.get(adoption[0]), adoption[1]);
			}
		}
		graph.save();
		int total = reachable.size();
		report[0] = "Shared " + id + " " + quoted(root.name()) + " with " + total
				+ (total == 1 ? " item" : " items") + (total == added.size() ? "." : ", " + added.size() + " new.");
		return snapshot(graph, id);
	}

	/** Return the snapshot of existing, which the server already has, storing nothing. */
	private JSONObject storedSnapshot(TransactionGraph graph, Item existing) throws SQLException {
		graph.loadReachable(existing);
		graph.save();
		return snapshot(graph, existing.id());
	}

	/** Throw RequestFailure if the checklist that scope's root reaches exceeds the per-checklist limits. */
	private void checkChecklist(Snapshot scope) throws RequestFailure {
		Set<Item> items = scope.items.get(scope.root).reachableItems();
		if (items.size() > limits.items) {
			throw new RequestFailure(413, "The list would have " + items.size() + " items. The server allows "
					+ limits.items + " per list.");
		}
		if (linkCount(items) > limits.links) {
			throw new RequestFailure(413, "The list exceeds the server's " + limits.links + "-link limit.");
		}
		if (checklistBytes(scope) > limits.bytes) {
			throw new RequestFailure(413, "The list exceeds the server's " + limits.bytes + "-byte limit.");
		}
	}

	/** Return the size of the records of the checklist that scope's root reaches. */
	private static int checklistBytes(Snapshot scope) {
		return Wire.snapshot(scope).toString().getBytes(StandardCharsets.UTF_8).length;
	}

	/** Describe a number of bytes in kilobytes, for the user. */
	private static String kilobytes(long bytes) {
		return ((bytes + 1023) / 1024) + " KB";
	}

	private static <T> List<T> toList(Iterable<T> values) {
		List<T> list = new ArrayList<>();
		for (T value : values) list.add(value);
		return list;
	}

	/** Quote a checklist name for one log line, escaping control characters and shortening long names. */
	private static String quoted(String name) {
		if (name == null) return "(unnamed)";
		StringBuilder line = new StringBuilder("\"");
		name.codePoints().limit(80).forEach(c -> {
			if (c == '"' || c == '\\') line.append('\\').appendCodePoint(c);
			else if (Character.isISOControl(c)) line.append(String.format("\\u%04x", c));
			else line.appendCodePoint(c);
		});
		if (name.codePointCount(0, name.length()) > 80) line.append('…');
		return line.append('"').toString();
	}

	/**
	 * Apply batch through the item root and return the outcomes with what root reaches, as a delta
	 * since cursor when there is one. Every transaction stamped watermark or less committed before
	 * this one began. The operations are user's, or no user's if null.
	 */
	private JSONObject sync(View view, Id root, JSONArray batch, String cursor, User user,
			long watermark, long[] totals) throws IOException, SQLException, RequestFailure {
		TransactionGraph graph = new TransactionGraph(view, user == null ? null : user.id());
		EntryRow entryPoint = graph.enter(root);
		Item rootItem = graph.item(root);
		if (rootItem == null && !graph.visibleRetirement(root, root)) throw new RequestFailure(404);
		if (batch.length() > MAX_BATCH) {
			throw new RequestFailure(413, "The server allows " + MAX_BATCH + " operations per sync request.");
		}
		if (rootItem != null) graph.loadReachable(rootItem);
		if (batch.length() == 0) {
			if (!graph.save()) return null;
			return syncReply(graph, root, cursor, new JSONArray(), watermark);
		}
		List<Action> operations = new ArrayList<>();
		List<Id> opIds = new ArrayList<>();
		for (int i = 0; i < batch.length(); i++) {
			Action operation = Wire.action(batch.getJSONObject(i));
			operations.add(operation);
			opIds.add(operation.opId());
		}
		Map<Id, Receipt> receipts = new HashMap<>(graph.receipts(opIds));
		int newOperations = 0;
		for (Action operation : operations) if (!receipts.containsKey(operation.opId())) newOperations++;
		long minute = System.currentTimeMillis() / 60000;
		int used = minute == entryPoint.rateMinute() ? entryPoint.usedOperations() : 0;
		if (used + newOperations > MAX_OPERATIONS_PER_MINUTE) throw new RequestFailure(429);

		Snapshot scope = graph.scope(root);
		Accounts.Space space = new Accounts.Space(store, user);
		JSONArray outcomes = new JSONArray();
		for (Action operation : operations) {
			Receipt receipt = receipts.get(operation.opId());
			JSONObject request = Wire.operation(operation);
			String status, reason = null;
			JSONArray effects = null;
			Set<Item> visible = visibleItems(scope);
			if (receipt != null) {
				boolean sameRoot = root.equals(receipt.root());
				Id target = operation instanceof Checkoff ? ((Checkoff) operation).itemId
						: ((SyncEdit) operation).target();
				boolean inScope = sameRoot || visible.contains(graph.items.get(target))
						|| graph.visibleRetirement(root, target);
				boolean matches = inScope && request.similar(new JSONObject(receipt.operation()));
				status = matches ? receipt.status() : "conflict";
				if (matches) reason = receipt.reason();
				if (matches && receipt.effects() != null) {
					effects = new JSONArray(receipt.effects());
					if (!sameRoot) effects = scopeEffects(effects, scope, visible, graph);
				}
			} else {
				Outcome outcome = operation instanceof Checkoff
						? play(graph, scope, (Checkoff) operation)
						: edit(graph, scope, (SyncEdit) operation, user, space, totals);
				status = outcome.status;
				reason = outcome.reason;
				effects = scopeEffects(outcome.effects, scope, visible, graph);
				Receipt stored = new Receipt(operation.opId(), root, status, reason, request.toString(),
						effects == null ? null : effects.toString());
				receipts.put(operation.opId(), stored);
				graph.addReceipt(stored);
			}
			outcomes.put(new JSONObject().put("opId", operation.opId().toString()).put("status", status)
					.put("reason", reason).put("effects", effects));
		}
		if (newOperations != 0) graph.setRate(root, minute, used + newOperations);
		if (!graph.save()) throw new IllegalStateException("A sync with operations runs in a transaction that writes.");
		return syncReply(graph, root, cursor, outcomes, watermark);
	}

	/**
	 * Return the outcomes with what root reaches: a delta since cursor if it was issued through
	 * root, and otherwise a snapshot. When nothing root reaches has changed since cursor, the reply
	 * keeps cursor, which tells the client so.
	 */
	private JSONObject syncReply(TransactionGraph graph, Id root, String cursor, JSONArray outcomes, long watermark)
			throws SQLException {
		Map<Id, Long> retirements = graph.visibleRetirements(root);
		long digest = SyncCursor.digest(graph, root, retirements);
		JSONObject reply = new JSONObject().put("outcomes", outcomes);
		SyncCursor.Position since = cursor == null ? null : SyncCursor.decode(cursor, store.storeId(), root);
		if (since == null) {
			return reply.put("cursor", SyncCursor.encode(store.storeId(), root, watermark, digest))
					.put("snapshot", snapshot(graph, root));
		}
		if (since.digest() == digest) {
			return reply.put("cursor", cursor).put("delta", Wire.records(graph.scope(root), List.of()));
		}
		return reply.put("cursor", SyncCursor.encode(store.storeId(), root, watermark, digest))
				.put("delta", SyncCursor.delta(graph, root, since.watermark(), retirements));
	}

	/** Keep receipts from revealing effects on items that the request's root does not reach. */
	private static JSONArray scopeEffects(JSONArray effects, Snapshot scope, Set<Item> before, TransactionGraph graph)
			throws SQLException {
		if (effects == null) return null;
		Set<Id> ids = new HashSet<>();
		for (Item item : before) ids.add(item.id());
		for (Item item : visibleItems(scope)) ids.add(item.id());
		JSONArray result = new JSONArray();
		for (int i = 0; i < effects.length(); i++) {
			JSONObject effect = effects.getJSONObject(i);
			Id id = Wire.id(effect.getString("itemId"));
			if (ids.contains(id) || graph.visibleRetirement(scope.root, id)) result.put(effect);
		}
		return result;
	}

	/**
	 * Result and effects of one user action, and for a forbidden one, the reason: signIn (it needs
	 * a signed-in user with space), quota (the user's space is used up), listLimit, textLimit,
	 * serverFull, or oneShot (a one-shot item cannot be reopened).
	 */
	private record Outcome(String status, JSONArray effects, String reason) {
		Outcome(String status) {
			this(status, null, null);
		}

		Outcome(String status, JSONArray effects) {
			this(status, effects, null);
		}

		static Outcome forbidden(String reason) {
			return new Outcome("forbidden", null, reason);
		}
	}

	/**
	 * Apply an edit by user, or by no user if null, after checking that the request's root reaches
	 * its target, that user may add what it adds, and the limits. New items and links use user's
	 * space; text that grows uses the space of the item's owner.
	 */
	private Outcome edit(TransactionGraph graph, Snapshot scope, SyncEdit action, User user, Accounts.Space space,
			long[] totals) throws IOException, SQLException {
		boolean storageGrant = mayAdd(user);
		// Without the right to add: no user, or one whose quota is 0.
		Outcome refused = Outcome.forbidden(user == null ? "signIn" : "quota");
		Item target = action.visibleTarget(scope);
		if (target == null) {
			return new Outcome(graph.visibleRetirement(scope.root, action.target()) ? "removed" : "conflict");
		}
		Item added = null;
		if (action.kind == SyncEdit.Kind.CREATE || action.kind == SyncEdit.Kind.ADD) {
			// Read the item and any use of the link ID, so that SyncEdit sees them.
			graph.load(List.of(action.itemId));
			graph.usedLinks(List.of(action.linkId));
		}
		if (action.kind == SyncEdit.Kind.ADD) {
			added = graph.items.get(action.itemId);
			if (added == null) return new Outcome("conflict");
			graph.loadReachable(added);
		}
		int growth = 0;
		boolean newLink = false;
		if (action.kind == SyncEdit.Kind.CREATE || action.kind == SyncEdit.Kind.ADD) {
			if (!storageGrant) return refused;
			newLink = !SyncEdit.hasLink(scope, action.linkId) && !graph.retiredLinks.contains(action.linkId);
			if (newLink) growth = 128;
		}
		boolean newItem = action.kind == SyncEdit.Kind.CREATE && !graph.items.containsKey(action.itemId);
		if (newItem) {
			if (graph.retired(action.itemId)) return new Outcome("conflict");
			if (action.name.length() > limits.nameLength || action.note.length() > limits.noteLength) {
				return Outcome.forbidden("textLimit");
			}
			if (totals[0] >= limits.serverItems) return Outcome.forbidden("serverFull");
			growth += 512 + Wire.textBytes(action.name) + Wire.textBytes(action.note);
		}
		if (newLink && totals[1] >= limits.serverLinks) return Outcome.forbidden("serverFull");
		if (action.kind == SyncEdit.Kind.CONTENT) {
			String current = action.textOf(target);
			String updated = action.mergedText(current);
			if (updated == null) return new Outcome("conflict");
			int limit = action.field.equals("name") ? limits.nameLength : limits.noteLength;
			growth = Wire.textBytes(updated) - Wire.textBytes(current);
			if (updated.length() > limit) return Outcome.forbidden("textLimit");
			if (!storageGrant && growth > 0) return refused;
		}
		if (growth > 0) {
			Set<Item> checklist = scope.items.get(scope.root).reachableItems();
			Set<Item> after = new HashSet<>(checklist);
			if (added != null) after.addAll(added.reachableItems());
			if ((newItem && checklist.size() >= limits.items) || (added != null && after.size() > limits.items)
					|| (newLink && linkCount(after) >= limits.links) || checklistBytes(scope) + growth > limits.bytes) {
				return Outcome.forbidden("listLimit");
			}
		}
		if (action.kind == SyncEdit.Kind.CONTENT) {
			if (!space.use(graph.ownerOf(target.id()), growth)) return Outcome.forbidden("quota");
		} else if (newItem || newLink) {
			long bytes = (newItem ? StoreRows.itemBytes(action.name, action.note) : 0) + (newLink ? StoreRows.LINK_BYTES : 0);
			if (!space.use(user == null ? null : user.id(), bytes)) return Outcome.forbidden("quota");
		}

		Id version = graph.versions.get(target.id());
		Set<Id> before = new HashSet<>(graph.items.keySet());
		boolean affectsCompletion = action.affectsCompletion(scope);
		String status = action.apply(scope, graph.retiredLinks);
		for (Id id : graph.items.keySet()) if (!before.contains(id)) graph.create(graph.items.get(id), graph.versions.get(id));
		if (!status.equals("accepted") || version.equals(graph.versions.get(target.id())) || action.parentId == null
				|| !affectsCompletion) {
			return new Outcome(status);
		}
		JSONArray effects = new JSONArray();
		refreshAfterLinkEdit(graph, effects, target, action.opId);
		return new Outcome(status, effects);
	}

	/** Update completion of affected parents that some entry point reaches after an explicit link edit. */
	private static void refreshAfterLinkEdit(TransactionGraph graph, JSONArray effects, Item parent, Id actionId)
			throws SQLException {
		if (!graph.live(parent) || (parent.removeWhenComplete() && parent.isComplete())) return;
		boolean done = parent.childrenComplete();
		if (done == parent.isComplete()) return;
		Set<Id> ids = done ? Collections.singleton(Sharing.inferredCompletionId(actionId, parent.id()))
				: Collections.emptySet();
		setCompletionIds(graph, parent, ids, actionId, effects);
		for (Item next : parent.parents()) refreshAfterLinkEdit(graph, effects, next, actionId);
	}

	/** Return the items presently reachable through the scope's root. */
	private static Set<Item> visibleItems(Snapshot scope) {
		Item root = scope.items.get(scope.root);
		return root == null ? Collections.emptySet() : root.reachableItems();
	}

	/** Count the links from items, including distinct links to the same child. */
	private static int linkCount(Iterable<Item> items) {
		int count = 0;
		for (Item parent : items) for (Item child : parent) count += parent.linkIds(child).size();
		return count;
	}

	/** Play one user action against the current graph, recording the resulting effects. */
	private static Outcome play(TransactionGraph graph, Snapshot scope, Checkoff action) throws SQLException {
		Item item = graph.item(action.itemId);
		if (item == null) {
			if (!graph.visibleRetirement(scope.root, action.itemId)) return new Outcome("conflict");
			ItemRow tombstone = graph.retirement(action.itemId);
			Id target = tombstone == null || tombstone.retirementTarget() == null ? action.itemId
					: tombstone.retirementTarget();
			if (action.completed && tombstone != null && action.opId.equals(tombstone.retiredBy())
					&& action.itemId.equals(target)) {
				return new Outcome("accepted");
			}
			return new Outcome("removed");
		}
		if (!visibleItems(scope).contains(item) || item.isAnnotation()) return new Outcome("conflict");
		Set<Id> active = activeIds(graph, item);
		if (action.completed) {
			if (active.contains(action.opId) || graph.cleared(item.id()).contains(action.opId)) {
				return new Outcome("accepted");
			}
			if (item.hasIncompleteKids()) return new Outcome("conflict");
		} else if (item.removeWhenComplete()) {
			return Outcome.forbidden("oneShot");
		}

		JSONArray effects = new JSONArray();
		Set<Id> result = action.applyTo(active);
		if (!result.equals(active)) {
			boolean wasComplete = item.isComplete();
			setCompletionIds(graph, item, result, action.opId, effects);
			playParentEffects(graph, effects, item, action, wasComplete != item.isComplete(), action.completed);
		}
		return new Outcome("accepted", effects);
	}

	/** Apply inferred parent transitions and try any one-shot removals caused by the action. */
	private static void playParentEffects(TransactionGraph graph, JSONArray effects, Item item, Checkoff action,
			boolean changed, boolean tryRemoval) throws SQLException {
		graph.loadAncestors(item);
		List<Item> parents = new ArrayList<>();
		for (Item parent : item.parents()) parents.add(parent);
		parents.sort((left, right) -> left.id().compareTo(right.id()));
		if (tryRemoval && item.removeWhenComplete() && item.isComplete()) {
			String status = retireOneShot(graph, item, parents, action);
			effects.put(new JSONObject().put("type", "oneShotRemoval").put("itemId", item.id().toString()).put("status", status));
			if (status.equals("accepted")) changed = true;
		}
		if (!changed) return;
		for (Item parent : parents) {
			if (!graph.live(parent) || (parent.removeWhenComplete() && parent.isComplete())) continue;
			boolean complete = parent.childrenComplete();
			if (complete == parent.isComplete()) continue;
			Set<Id> ids = complete
					? Collections.singleton(Sharing.inferredCompletionId(action.opId, parent.id()))
					: Collections.emptySet();
			setCompletionIds(graph, parent, ids, action.opId, effects);
			playParentEffects(graph, effects, parent, action, true, complete);
		}
	}

	/** Return the active completion IDs for an item in the current graph. */
	private static Set<Id> activeIds(TransactionGraph graph, Item item) {
		return item.completionIds(graph.versions.get(item.id()));
	}

	/** Save the new IDs, keep their cleared predecessors so old actions cannot revive them, and record the effect. */
	private static void setCompletionIds(TransactionGraph graph, Item item, Set<Id> ids, Id actionId,
			JSONArray effects) {
		Set<Id> previous = activeIds(graph, item);
		Set<Id> added = new TreeSet<>(ids);
		added.removeAll(previous);
		Set<Id> removed = new TreeSet<>(previous);
		removed.removeAll(ids);
		item.applyCompletionIds(ids);
		graph.versions.put(item.id(), actionId);
		graph.cleared(item.id()).addAll(removed);
		effects.put(new JSONObject().put("type", "completionChanged").put("itemId", item.id().toString())
				.put("addedCompletionIds", texts(added)).put("clearedCompletionIds", texts(removed)));
	}

	/** Return the canonical text of ids, as a JSON array. org.json would encode an Id itself as an empty object. */
	private static JSONArray texts(Collection<Id> ids) {
		JSONArray result = new JSONArray();
		for (Id id : ids) result.put(id.toString());
		return result;
	}

	/** Retire a completed one-shot only if some entry point still reaches every child without it. */
	private static String retireOneShot(TransactionGraph graph, Item item, List<Item> parents, Checkoff action)
			throws SQLException {
		List<Item> children = new ArrayList<>();
		for (Item child : item) {
			if (!graph.reachableAvoiding(child, item)) return "wouldOrphan";
			children.add(child);
		}
		List<Id> visibleRoots = new ArrayList<>(graph.entryPointsAbove(item));
		for (Item parent : parents) {
			graph.retiredLinks.addAll(parent.linkIds(item));
			parent.detachKid(item);
		}
		for (Item child : children) {
			graph.retiredLinks.addAll(item.linkIds(child));
			item.detachKid(child);
		}
		graph.retire(item, action.opId, action.itemId, visibleRoots);
		return "accepted";
	}

	/** Enforce text limits and initial completion versions for the new items of a publication. */
	private void validatePublication(Snapshot graph, Map<Id, Item> added) throws RequestFailure {
		for (Item item : added.values()) {
			if (item.name().length() > limits.nameLength) {
				throw new RequestFailure(413, "An item name exceeds the server's " + limits.nameLength + "-character limit.");
			}
			if (item.note().length() > limits.noteLength) {
				throw new RequestFailure(413, "An item note exceeds the server's " + limits.noteLength + "-character limit.");
			}
			if (!item.id().equals(graph.versions.get(item.id()))) throw new RequestFailure(400);
		}
	}

	/**
	 * A request the server refuses, with an HTTP status and a message for the user. signIn means
	 * that the user must sign in, or sign in again; the response then has status 403 and says so
	 * in its JSON. (Not 401, after which some HTTP clients drop the body of a POST.)
	 */
	static final class RequestFailure extends Exception {
		final int status;
		final boolean signIn;
		RequestFailure(int status) {
			this.status = status;
			signIn = false;
		}
		RequestFailure(int status, String message) {
			super(message);
			this.status = status;
			signIn = false;
		}
		private RequestFailure(String message) {
			super(message);
			status = 403;
			signIn = true;
		}

		/** A refusal because the request needs a session, and has none that the server accepts. */
		static RequestFailure signIn(String message) {
			return new RequestFailure(message);
		}
	}
}
