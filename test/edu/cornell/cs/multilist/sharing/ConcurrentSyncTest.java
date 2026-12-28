package edu.cornell.cs.multilist.sharing;

import com.sun.net.httpserver.HttpServer;
import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Storage;
import edu.cornell.cs.multilist.model.Position;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.Sharing.SyncBatch;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.server.MySqlConnector;
import edu.cornell.cs.multilist.server.ServerConfig;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Exercise two independent client models against the real HTTP server. Run with -ea. */
public final class ConcurrentSyncTest implements AutoCloseable {
	private static final int DEFAULT_CONVERGENCE_HISTORIES = 24;
	// Each pair can register up to four roots. Keep below the 64-root limit per server.
	private static final int CONVERGENCE_BATCH_SIZE = 12;
	/** The MySQL test database settings, or null for file and in-memory storage. */
	private static ServerConfig mysqlConfig;
	private static MySqlConnector mysqlConnector;
	private final Path state;
	private final boolean mysql;
	/** The configuration file of the server that startServer started last. */
	private Path serverConfig;
	/** The session token of the test's user, who signs up when the server first starts. */
	private String key;
	private final List<CompletionRetry> retries = new ArrayList<>();
	private Id separatelyPublished, separatelyPublishedTask;
	private String origin;

	private ConcurrentSyncTest(Path state, boolean mysql) {
		this.state = state;
		this.mysql = mysql;
	}

	/** Run the fixed scenarios and the requested number of convergence histories per topology. */
	public static void main(String[] args) throws Exception {
		Path state = Path.of(args[0]);
		int histories;
		try {
			histories = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_CONVERGENCE_HISTORIES;
			if (histories < 1) throw new NumberFormatException();
		} catch (NumberFormatException invalid) {
			System.err.println("The history count must be a positive integer up to " + Integer.MAX_VALUE + ".");
			System.exit(2);
			return;
		}
		checkCadence();
		boolean mysql = args.length > 3 && args[2].equals("--mysql");
		if (mysql) {
			mysqlConfig = ServerConfig.load(Path.of(args[3]));
			mysqlConnector = MySqlConnector.fromConfig(mysqlConfig);
			checkMySqlSchema();
		}
		try (ConcurrentSyncTest suite = new ConcurrentSyncTest(state, mysql)) {
			suite.run();
		}
		runConvergence(histories, mysql);
	}

	/** Give large convergence runs fresh isolated servers before publication quotas are reached. */
	private static void runConvergence(int histories, boolean mysql) throws Exception {
		String storage = mysql ? "MySQL" : "in-memory storage";
		System.out.println("Running " + histories + " seeded convergence histories per topology with " + storage + ".");
		for (int start = 0; start < histories;) {
			int end = start + Math.min(CONVERGENCE_BATCH_SIZE, histories - start);
			try (ConcurrentSyncTest batch = new ConcurrentSyncTest(null, mysql)) {
				Process server = batch.startServer();
				try {
					PublishedStateConvergenceTest.run(batch, start, end);
				} finally {
					stopServer(server);
				}
			}
			if (end < histories) {
				System.out.println("Completed " + end + " of " + histories + " histories per topology.");
			}
			start = end;
		}
		PublishedStateConvergenceTest.report(histories);
	}

	/** Automatic sync backs off between five seconds and five minutes. */
	private static void checkCadence() {
		SyncCadence cadence = new SyncCadence();
		cadence.interacted(10_000);
		assert cadence.delay(10_000) == 0;
		cadence.attempted(10_000);
		cadence.interacted(11_000);
		assert cadence.delay(11_000) == 4_000;
		cadence.attempted(15_000);
		cadence.attempted(20_000);
		assert cadence.delay(20_000) == 9_000;
		cadence.interacted(26_000);
		assert cadence.delay(26_000) == 0;
		cadence.attempted(325_999);
		assert cadence.delay(325_999) == 299_999;
		cadence.attempted(625_998);
		assert cadence.delay(625_998) == 300_000;
		cadence.attempted(925_998);
		assert cadence.delay(925_998) == 300_000;
		cadence.interacted(927_998);
		assert cadence.delay(927_998) == 3_000;
	}

	private void run() throws Exception {
		Process server = startServer();
		Client interrupted;
		try {
			checkStatusPage();
			checkWebApp();
			for (boolean aFirst : new boolean[] {true, false}) {
				completionRace(aFirst);
				replaceLink(aFirst);
				cycleRace(aFirst);
				dateConflict(aFirst);
				createWhileUnlinking(aFirst);
				System.out.println("Five concurrent sync scenarios passed with " + (aFirst ? "A" : "B") + " first.");
			}
			checkGrantAndParallelLinks();
			mergeNotes();
			verifyOneShotReachability();
			publishSharedChild();
			keepChildShareAfterOneShotCleanup();
			PublishedStateConvergenceTest.branchMovesAndLostReply(this);
			WorkspaceSyncTest.run(origin, key);
			WorkspaceSyncTest.disconnect(origin, key);
			WorkspaceSyncTest.shared(origin, key);
			WorkspaceSyncTest.privateOneShots(origin, key);
			GlobalStoreTest.run(origin, key);
			AccountTest.run(origin);
			if (mysql) AccountTest.operatorReset(origin, serverConfig);
			if (mysql) concurrentAliasWrites();
			concurrentWritersAndReader();
			interrupted = checkOldCursor();
		} finally {
			stopServer(server);
		}
		retryAfterRestart(interrupted);
		AccountTest.quotas(Files.createTempDirectory("multilist-quotas"));
		AccountTest.email(Files.createTempDirectory("multilist-mail"));
	}

	/** Check browser and HEAD requests that name no checklist. */
	private void checkStatusPage() throws Exception {
		HttpClient client = HttpClient.newHttpClient();
		for (String path : List.of("/", "/multilist", "/multilist/")) {
			HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(origin + path))
					.timeout(Duration.ofSeconds(5));
			HttpResponse<String> get = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
			assert get.statusCode() == 200;
			assert get.body().equals("MultiList sharing server is running.\n");
			assert get.headers().firstValue("Content-Type").orElse("").startsWith("text/plain");
			HttpResponse<String> head = client.send(request.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
					HttpResponse.BodyHandlers.ofString());
			assert head.statusCode() == 200 && head.body().isEmpty();
		}
		HttpRequest unknown = HttpRequest.newBuilder(URI.create(origin + "/unrelated"))
				.timeout(Duration.ofSeconds(5)).build();
		assert client.send(unknown, HttpResponse.BodyHandlers.discarding()).statusCode() == 404;
		HttpRequest post = HttpRequest.newBuilder(URI.create(origin + "/multilist/"))
				.timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
		assert client.send(post, HttpResponse.BodyHandlers.discarding()).statusCode() == 405;
		System.out.println("The server status page is reachable without a checklist URL.");
	}

	/** The server serves the web app, and a share link opened in a browser leads to it. */
	private void checkWebApp() throws Exception {
		HttpClient client = HttpClient.newHttpClient();
		HttpResponse<String> page = client.send(HttpRequest.newBuilder(URI.create(origin + "/multilist/app/"))
				.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
		Matcher script = Pattern.compile("<script type=\"module\" src=\"v/([0-9a-f]+)/app.js\">")
				.matcher(page.body());
		assert page.statusCode() == 200 && script.find() : "The page loads its script through its version's path";
		String version = script.group(1);
		assert page.headers().firstValue("Content-Type").orElse("").startsWith("text/html");
		assert page.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'");
		assert page.headers().firstValue("Cache-Control").orElse("").equals("no-cache");
		// The current version's files last; others, and the plain paths, are checked on each use.
		Map<String, String> caching = Map.of(
				"/multilist/app/v/" + version + "/app.js", "max-age=31536000, immutable",
				"/multilist/app/v/" + version + "/core/multilist-core.mjs", "max-age=31536000, immutable",
				"/multilist/app/v/0123abcd/app.js", "no-cache",
				"/multilist/app/app.js", "no-cache",
				"/multilist/app/core/multilist-core.mjs", "no-cache");
		for (Map.Entry<String, String> file : caching.entrySet()) {
			HttpResponse<Void> response = client.send(HttpRequest.newBuilder(URI.create(origin + file.getKey()))
					.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding());
			assert response.statusCode() == 200 && response.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript")
					&& response.headers().firstValue("Cache-Control").orElse("").equals(file.getValue()) : file.getKey();
		}
		for (String path : List.of("/multilist/app/missing.js", "/multilist/app/../server.properties", "/multilist/app/.hidden.js",
				"/multilist/app/core/x.json", "/app/", "/multilist/app/version.txt", "/multilist/app/v/" + version + "/version.txt",
				"/multilist/app/v/" + version + "/../../server.properties", "/multilist/app/v/" + version + "/")) {
			HttpResponse<Void> missing = client.send(HttpRequest.newBuilder(URI.create(origin + path))
					.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding());
			assert missing.statusCode() == 404 : path;
		}
		HttpResponse<String> apk = client.send(HttpRequest.newBuilder(URI.create(origin + "/multilist/app/MultiList.apk"))
				.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
		assert apk.statusCode() == 200 && apk.body().equals(ANDROID_APP);
		assert apk.headers().firstValue("Content-Type").orElse("").equals("application/vnd.android.package-archive");
		assert apk.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment");
		String link = SharingClient.link(origin, id());
		HttpResponse<Void> opened = client.send(HttpRequest.newBuilder(URI.create(link)).timeout(Duration.ofSeconds(5))
				.header("Sec-Fetch-Mode", "navigate").header("Sec-Fetch-Dest", "document").build(),
				HttpResponse.BodyHandlers.discarding());
		assert opened.statusCode() == 303;
		assert opened.headers().firstValue("Location").orElse("").equals("/multilist/app/#open=" + link.substring(link.lastIndexOf('/') + 1));
		HttpResponse<Void> fetched = client.send(HttpRequest.newBuilder(URI.create(link)).timeout(Duration.ofSeconds(5)).build(),
				HttpResponse.BodyHandlers.discarding());
		assert fetched.statusCode() == 404 : "A client's request gets the checklist, not the page";
		System.out.println("The server serves the web app and the Android app, and share links opened in a browser lead to the web app.");
	}

	/** Both share URLs address the same item, and the child URL grants access only to what the child reaches. */
	private void publishSharedChild() throws Exception {
		Item root = new Item(), branch = openChild("Kit", root), task = openChild("Map", branch);
		Item sibling = new Item("Private to the larger share", root);
		root.applySharedCompleted(false);
		Fixture parent = new Fixture(root);
		String childUrl = SharingClient.link(origin, branch.id());
		// An item's ID is the capability for it: its link works without being published.
		Snapshot fetched = SharingClient.fetch(childUrl);
		try {
			SharingClient.fetch(SharingClient.link(origin, id()));
			throw new AssertionError("An unknown item was accessible.");
		} catch (SharingClient.ChecklistUnavailable expected) {
			// The server has no such item.
		}
		Snapshot direct = SharingClient.publishExisting(childUrl, key);
		assert Wire.snapshot(fetched).similar(Wire.snapshot(direct));
		assert direct.root.equals(branch.id());
		assert direct.items.keySet().equals(Set.of(branch.id(), task.id()));
		assert !direct.items.get(branch.id()).parents().iterator().hasNext();
		assert Wire.snapshot(SharingClient.publishExisting(childUrl, key)).similar(Wire.snapshot(direct));

		Client a = parent.a;
		Client b = new Client(childUrl);
		Item original = a.get(branch);
		assert a.sharing.open(a.model.root, childUrl, direct) == original;
		Subscription alias = a.sharing.publishedRoot(original);
		Item separate = new Item("Separate attachment", a.model.root);
		a.sharing.attach(separate, original);
		Position position = new Position(a.model);
		position.moveDownTo(a.root);
		position.moveDownTo(original);
		assert position.sharingView(a.get(task)) == a.subscription;
		position.moveUp();
		position.moveUp();
		position.moveDownTo(separate);
		position.moveDownTo(original);
		assert position.sharingView(a.get(task)) == alias;

		SyncEdit rename = SyncEdit.content(id(), task.id(), "name", "Map", "Trail map");
		a.edit(rename);
		a.sync().status(rename, "accepted");
		b.sync();
		assert b.get(task).name().equals("Trail map");

		SyncEdit due = SyncEdit.due(id(), task.id(), null, 1_800_000_000_000L);
		b.edit(due);
		b.sync().status(due, "accepted");
		a.sync();
		assert SyncEdit.dueOf(a.get(task)) == due.afterDue.longValue();
		assert a.get(branch) == original && separate.hasKid(original);

		SyncEdit pending = SyncEdit.content(id(), task.id(), "note", "", "Bring a paper copy");
		a.sharing.queueEdit(alias, pending);
		SyncEdit changeChild = SyncEdit.content(id(), branch.id(), "name", "Kit", "Hiking kit");
		b.edit(changeChild);
		b.sync().status(changeChild, "accepted");
		a.sync();
		assert a.get(task).note().equals(pending.after) && alias.pending().size() == 1;
		Reply saved = send(alias, alias.pending());
		saved.status(pending, "accepted");
		saved.apply(a.model, alias);
		assert parent.server().items.get(task.id()).note().equals(pending.after);

		SyncEdit hidden = SyncEdit.due(id(), sibling.id(), null, due.afterDue);
		b.send(List.of(hidden)).status(hidden, "conflict");
		assert SyncEdit.dueOf(parent.server().items.get(sibling.id())) == null;
		// Naming an item's ID is the capability to attach it, even where the link does not reach it.
		SyncEdit attachSibling = SyncEdit.add(id(), branch.id(), sibling.id(), id());
		b.send(List.of(attachSibling)).status(attachSibling, "accepted");
		assert SharingClient.fetch(childUrl).items.containsKey(sibling.id());
		SyncEdit detachSibling = SyncEdit.remove(id(), branch.id(), attachSibling.linkId);
		b.send(List.of(detachSibling)).status(detachSibling, "accepted");
		assert !SharingClient.fetch(childUrl).items.containsKey(sibling.id());

		assert b.sharing.checkOff(b.get(task), true);
		Action checkoff = b.subscription.pending().get(0);
		JSONObject throughChild = SharingClient.sync(childUrl, b.subscription.pending(), null);
		JSONArray effects = throughChild.getJSONArray("outcomes").getJSONObject(0).getJSONArray("effects");
		for (int i = 0; i < effects.length(); i++) {
			assert direct.items.containsKey(Id.parse(effects.getJSONObject(i).getString("itemId")));
		}
		a.send(List.of(checkoff)).status(checkoff, "accepted");
		assert parent.server().items.get(root.id()).isComplete();
		assert completions(parent.server(), task).equals(Set.of(checkoff.opId()));

		b.sync().status(checkoff, "accepted");
		assert b.sharing.checkOff(b.get(task), false);
		b.sync();
		a.sync();
		assert a.sharing.checkOff(a.subscription, a.get(task), true);
		Action localCompletion = a.subscription.pending().get(0);
		assert a.sharing.checkOff(alias, a.get(task), false);
		Checkoff localReopen = (Checkoff) alias.pending().get(0);
		assert localReopen.observedCompletionIds().equals(List.of(localCompletion.opId()));
		List<SyncBatch> batches = a.sharing.syncPlan(a.sharing.subscriptionsInView(original), 64);
		assert batches.size() == 2 && batches.get(0).subscription == a.subscription
				&& batches.get(1).subscription == alias;
		for (SyncBatch batch : batches) {
			Reply response = new Reply(SharingClient.sync(batch.subscription.url, batch.actions(), null, batch.cursor), batch.baseline);
			response.status(batch.actions().get(0), "accepted");
			response.apply(a.model, batch.subscription);
			assert !a.get(task).isComplete();
		}
		assert completions(parent.server(), task).isEmpty();

		SyncEdit create = SyncEdit.create(id(), id(), branch.id(), id(), "Compass", "", null, false);
		b.edit(create);
		b.sync().status(create, "accepted");
		a.sync();
		assert SyncEdit.childWithLink(original, create.linkId).id().equals(create.itemId);

		SyncEdit unlink = SyncEdit.remove(id(), root.id(), root.linkId(branch));
		a.edit(unlink);
		a.sync().status(unlink, "accepted");
		assert !parent.server().items.containsKey(branch.id());
		assert SharingClient.fetch(childUrl).items.get(branch.id()).name().equals("Hiking kit");
		assert a.sharing.publishedRoot(original) == alias && separate.hasKid(original);
		assert position.sharingView(original) == alias;
		PublishedStateConvergenceTest.assertQuiescent(a, b, SharingClient.fetch(childUrl), "independent child share");
		separatelyPublished = branch.id();
		separatelyPublishedTask = task.id();
		System.out.println("A child share kept its UUID, synchronized both ways, and survived unlinking.");
	}

	/** An independently published child remains reachable if its one-shot parent retires. */
	private void keepChildShareAfterOneShotCleanup() throws Exception {
		Item root = new Item(), task = openChild("Keep", root);
		root.setRemoveOnFulfill(true);
		root.applySharedCompleted(false);
		Fixture f = new Fixture(root);
		String childUrl = SharingClient.link(origin, task.id());
		SharingClient.publishExisting(childUrl, key);
		Client child = new Client(childUrl);
		child.sync();
		f.a.sync();
		assert child.sharing.checkOff(child.root, true);
		Action complete = child.subscription.pending().get(0);
		Reply committed = dropReply(child.subscription, child.subscription.pending());
		committed.status(complete, "accepted");
		Snapshot beforeRetry = child.server();
		child = child.reload();
		Reply checkoff = child.sync();
		checkoff.status(complete, "accepted");
		assert checkoff.incremental && checkoff.records.equals(Set.of(task.id()));
		assert sameState(checkoff.cursor, committed.cursor) && Wire.snapshot(child.server()).similar(Wire.snapshot(beforeRetry));
		Reply retired = f.a.sync();
		assert retired.incremental && retired.snapshot.items.isEmpty() && retired.snapshot.retiredItems.contains(root.id());
		assert !f.a.sharing.isSubscribed(f.a.subscription);
		assert f.server().items.isEmpty();
		Snapshot remaining = SharingClient.fetch(childUrl);
		assert remaining.items.keySet().equals(Set.of(task.id())) && remaining.items.get(task.id()).isComplete();
		assert remaining.retiredItems.isEmpty();
	}

	/** The contents of the stand-in APK file that the test servers offer. */
	private static final String ANDROID_APP = "Not really an APK.";

	private Process startServer() throws Exception {
		Path dir = Files.createTempDirectory("multilist-server");
		Path apk = dir.resolve("MultiList.apk");
		Files.writeString(apk, ANDROID_APP);
		ServerConfig config = (mysql ? mysqlConfig : ServerConfig.empty())
				.with("port", "0").with("accounts.initial.quota", "1000000000")
				.with("android.apk.file", apk.toString());
		if (mysql) config = config.with("storage", "mysql");
		else if (state == null) config = config.with("storage", "memory");
		else config = config.with("storage", "file").with("state.file", state.toString());
		Path configFile = dir.resolve("server.properties");
		config.write(configFile);
		serverConfig = configFile;
		ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
				"-cp", System.getProperty("java.class.path"),
				"edu.cornell.cs.multilist.server.SharingServer", configFile.toString());
		builder.redirectError(ProcessBuilder.Redirect.INHERIT);
		Process process = builder.start();
		BufferedReader startup = new BufferedReader(new InputStreamReader(process.getInputStream()));
		String line = startup.readLine();
		if (line == null) throw new AssertionError("Sharing server failed to start.");
		// Keep reading the server's log so a full pipe never blocks it.
		Thread drain = new Thread(() -> {
			try {
				while (startup.readLine() != null) {
					// Discard.
				}
			} catch (IOException e) {
				// The server exited.
			}
		});
		drain.setDaemon(true);
		drain.start();
		origin = "http://127.0.0.1:" + line.substring(line.lastIndexOf(':') + 1);
		if (key == null) key = AccountTest.newSession(origin, "tester-" + id() + "@example.com");
		return process;
	}

	private static void stopServer(Process process) throws Exception {
		process.destroy();
		if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
	}

	/** Send through a subscription using its confirmed baseline. */
	Reply send(Subscription subscription, List<? extends Action> actions) throws Exception {
		return new Reply(SharingClient.sync(subscription.url, actions, key, subscription.cursor()), subscription.confirmed());
	}

	/** Submit one action through the encompassing published root. */
	Reply sendSource(String url, Action action) throws Exception {
		return new Reply(SharingClient.sync(url, List.of(action), key));
	}

	/** Commit a request through HTTP, then expose a truncated reply to the sending client. */
	Reply dropReply(Subscription subscription, List<? extends Action> actions) throws Exception {
		HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
		CompletableFuture<Reply> committed = new CompletableFuture<>();
		HttpClient forwarder = HttpClient.newHttpClient();
		proxy.createContext("/", exchange -> {
			try (exchange) {
				HttpRequest request = HttpRequest.newBuilder(URI.create(origin + exchange.getRequestURI()))
						.timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + key)
						.POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes())).build();
				HttpResponse<String> upstream = forwarder.send(request, HttpResponse.BodyHandlers.ofString());
				assert upstream.statusCode() == 200;
				committed.complete(new Reply(new JSONObject(upstream.body()), subscription.confirmed()));
				exchange.sendResponseHeaders(200, 64);
				exchange.getResponseBody().write('{');
			} catch (Exception | AssertionError failure) {
				committed.completeExceptionally(failure);
			}
		});
		proxy.start();
		try {
			String link = "http://127.0.0.1:" + proxy.getAddress().getPort() + URI.create(subscription.url).getRawPath();
			try {
				SharingClient.sync(link, actions, key, subscription.cursor());
				throw new AssertionError("The truncated response appeared successful.");
			} catch (IOException | JSONException expected) {
				return committed.get(5, TimeUnit.SECONDS);
			}
		} finally {
			proxy.stop(0);
		}
	}

	/**
	 * Retry safely with a cursor from before many commits, which still gets a delta, and leave a
	 * committed reply unconfirmed for a restart test.
	 */
	private Client checkOldCursor() throws Exception {
		Item root = new Item();
		Fixture f = new Fixture(root);
		f.a.sync();
		String before = f.a.subscription.cursor();
		SyncEdit lost = SyncEdit.content(id(), root.id(), "note", "", "Saved before many later commits");
		f.a.edit(lost);
		f.a.send(f.a.subscription.pending()).status(lost, "accepted");
		String name = root.name();
		for (int i = 0; i < 130; i++) {
			String next = "Edit " + i;
			SyncEdit edit = SyncEdit.content(id(), root.id(), "name", name, next);
			f.b.edit(edit);
			f.b.sync().status(edit, "accepted");
			name = next;
		}
		Reply latest = f.a.sync();
		latest.status(lost, "accepted");
		assert latest.incremental && latest.records.equals(Set.of(root.id())) && !before.equals(latest.cursor);
		assert f.a.root.name().equals(name) && f.a.root.note().equals(lost.after);
		assert f.a.sync().records.isEmpty();
		SyncEdit interrupted = SyncEdit.content(id(), root.id(), "note", lost.after, "Saved before server restart");
		f.a.edit(interrupted);
		dropReply(f.a.subscription, f.a.subscription.pending()).status(interrupted, "accepted");
		f.b.sync();
		SyncEdit changedBack = SyncEdit.content(id(), root.id(), "note", interrupted.after, interrupted.before);
		f.b.edit(changedBack);
		f.b.sync().status(changedBack, "accepted");
		return f.a.reload();
	}

	/** One published fixture and two independent clients with their own pending queues. */
	final class Fixture {
		final Id root;
		final String link;
		final Client a, b;

		Fixture(Item root) throws Exception {
			this(root, root, root);
		}

		Fixture(Item root, Item rootA, Item rootB) throws Exception {
			this.root = root.id();
			link = SharingClient.link(origin, this.root);
			SharingClient.publish(link, key, new Sharing().preparePublish(root).snapshot);
			a = openAt(rootA);
			b = openAt(rootB);
		}

		/** Register a subgraph root when needed, then open a separate client for it. */
		private Client openAt(Item requested) throws Exception {
			if (root.equals(requested.id())) return new Client(link);
			String direct = SharingClient.link(origin, requested.id());
			SharingClient.publishExisting(direct, key);
			return new Client(direct);
		}

		Snapshot server() throws Exception { return SharingClient.fetch(link); }

		/** Verify both models agree on the entire published graph after refreshing. */
		void assertConverged(String context) throws Exception {
			PublishedStateConvergenceTest.assertQuiescent(a, b, server(), context);
		}
	}

	/** The same offline model, wire encoder, and rebase path used by the Android client. */
	final class Client {
		final Model model;
		final Sharing sharing;
		final Item root;
		final Subscription subscription;

		Client(String link) throws Exception {
			model = new Model(new Item());
			sharing = model.sharing();
			root = sharing.open(link, SharingClient.fetch(link));
			sharing.attach(model.root, root);
			subscription = sharing.subscription(root);
			Item privateList = new Item("Private", model.root);
			assert sharing.subscriptionsInView(privateList).isEmpty();
			assert sharing.subscriptionsInView(model.root).contains(subscription);
		}

		private Client(Model saved, String link, Id rootId) {
			model = saved;
			sharing = model.sharing();
			subscription = sharing.subscriptions().stream().filter(view -> view.url.equals(link)).findFirst().orElseThrow();
			root = model.root.reachableItems().stream().filter(item -> item.id().equals(rootId)).findFirst().orElseThrow();
		}

		/** Reload the saved Android state, including its optimistic view and pending actions. */
		Client reload() throws Exception {
			return new Client(Storage.model(Storage.modelText(model)), subscription.url, root.id());
		}

		Item get(Item fixtureItem) {
			for (Item current : root.reachableItems()) if (current.id().equals(fixtureItem.id())) return current;
			throw new AssertionError("Missing item: " + fixtureItem.name());
		}

		void edit(SyncEdit edit) throws Exception { sharing.queueEdit(subscription, edit); }

		Reply send(List<? extends Action> actions) throws Exception {
			return ConcurrentSyncTest.this.send(subscription, actions);
		}

		/** Fetch the server graph through this client's URL. */
		Snapshot server() throws Exception { return SharingClient.fetch(subscription.url); }

		Reply sync() throws Exception {
			Reply reply = send(subscription.pending());
			apply(reply);
			assert subscription.pending().isEmpty();
			return reply;
		}

		/** Apply a received batch without dropping actions that lack a receipt. */
		boolean apply(Reply reply) throws Exception {
			return reply.apply(model, subscription);
		}
	}

	/** Returned graph and receipts from one HTTP sync. */
	static final class Reply {
		final Snapshot snapshot;
		final String cursor;
		final boolean incremental;
		final Set<Id> records = new HashSet<>();
		final Map<Id, String> statuses = new LinkedHashMap<>();

		Reply(JSONObject json) { this(json, null); }

		Reply(JSONObject json, Snapshot baseline) {
			snapshot = Wire.download(json, baseline);
			cursor = json.getString("cursor");
			incremental = json.has("delta");
			JSONArray rows = json.getJSONObject(incremental ? "delta" : "snapshot").getJSONArray("items");
			for (int i = 0; i < rows.length(); i++) records.add(Id.parse(rows.getJSONObject(i).getString("id")));
			JSONArray outcomes = json.getJSONArray("outcomes");
			for (int i = 0; i < outcomes.length(); i++) {
				JSONObject outcome = outcomes.getJSONObject(i);
				statuses.put(Id.parse(outcome.getString("opId")), outcome.getString("status"));
			}
		}

		void status(Action action, String expected) {
			assert expected.equals(statuses.get(action.opId())) : statuses;
		}

		boolean apply(Model model, Subscription subscription) throws Item.Warning {
			return model.sharing().acceptSync(model.root, subscription, snapshot, statuses, cursor);
		}
	}

	/** The unseen completion survives either arrival order and log compaction. */
	private void completionRace(boolean aFirst) throws Exception {
		Item root = new Item();
		Item task = openChild("Task", root);
		Fixture f = new Fixture(root);
		assert f.a.sharing.checkOff(f.a.get(task), true);
		Checkoff first = (Checkoff) f.a.subscription.pending().get(0);
		f.a.sync().status(first, "accepted");
		assert !f.b.get(task).isComplete();
		assert f.a.sharing.checkOff(f.a.get(task), false);
		Checkoff reopen = (Checkoff) f.a.subscription.pending().get(0);
		assert reopen.observedCompletionIds().equals(Collections.singletonList(first.opId));
		assert f.b.sharing.checkOff(f.b.get(task), true);
		Action second = f.b.subscription.pending().get(0);
		assert !f.a.get(task).isComplete() && f.b.get(task).isComplete();
		assert completions(f.server(), task).equals(Set.of(first.opId));
		if (aFirst) {
			f.a.sync().status(reopen, "accepted");
			assert completions(f.server(), task).isEmpty();
			f.b.sync().status(second, "accepted");
		} else {
			f.b.sync().status(second, "accepted");
			assert completions(f.server(), task).equals(Set.of(first.opId, second.opId()));
			f.a.sync().status(reopen, "accepted");
			assert f.b.get(task).completionIds(task.id()).size() == 2;
		}
		f.a.sync(); f.b.sync();
		Set<Id> surviving = Set.of(second.opId());
		assert completions(f.server(), task).equals(surviving);
		assert f.a.get(task).completionIds(task.id()).equals(surviving);
		assert f.b.get(task).completionIds(task.id()).equals(surviving);
		retries.add(new CompletionRetry(f.root, task.id(), first, surviving));
		f.assertConverged("completion race");
	}

	/** Unlinking L1 leaves a concurrent L2 and the other parent intact. */
	private void replaceLink(boolean aFirst) throws Exception {
		Item root = new Item();
		Item p = openChild("P", root), q = openChild("Q", root), task = openChild("T", p);
		q.addKid(task);
		Id l1 = p.linkId(task), lq = q.linkId(task), l2 = id();
		Fixture f = new Fixture(root);
		SyncEdit ar = SyncEdit.remove(id(), p.id(), l1);
		SyncEdit br = SyncEdit.remove(id(), p.id(), l1);
		SyncEdit ba = SyncEdit.add(id(), p.id(), task.id(), l2);
		f.a.edit(ar);
		f.b.edit(br);
		f.b.edit(ba);
		assert !f.a.get(p).hasKid(f.a.get(task));
		assert f.b.get(p).linkIds(f.b.get(task)).equals(List.of(l2));
		assert links(f.server(), p, task).equals(List.of(l1));
		if (aFirst) {
			f.a.sync().status(ar, "accepted");
			assert links(f.server(), p, task).isEmpty();
		}
		Reply b = f.b.sync();
		b.status(br, "accepted");
		b.status(ba, "accepted");
		if (!aFirst) {
			assert !f.a.get(p).hasKid(f.a.get(task));
			f.a.sync().status(ar, "accepted");
		}
		f.a.sync(); f.b.sync();
		f.b.send(List.of(ba)).status(ba, "accepted");
		f.a.send(List.of(ar)).status(ar, "accepted");
		assert links(f.server(), p, task).equals(List.of(l2));
		assert links(f.server(), q, task).equals(List.of(lq));
		assert f.a.get(p).linkIds(f.a.get(task)).equals(List.of(l2));
		assert f.b.get(p).linkIds(f.b.get(task)).equals(List.of(l2));
		f.assertConverged("attachment replacement");
	}

	/** Both previews are valid alone. The later link must yield to the earlier one. */
	private void cycleRace(boolean aFirst) throws Exception {
		Item root = new Item();
		Item p = openChild("P", root), q = openChild("Q", root);
		Fixture f = new Fixture(root);
		SyncEdit pq = SyncEdit.add(id(), p.id(), q.id(), id());
		SyncEdit qp = SyncEdit.add(id(), q.id(), p.id(), id());
		f.a.edit(pq);
		f.b.edit(qp);
		assert f.a.get(p).hasKid(f.a.get(q)) && f.b.get(q).hasKid(f.b.get(p));
		assert links(f.server(), p, q).isEmpty() && links(f.server(), q, p).isEmpty();
		Client winner = aFirst ? f.a : f.b, loser = aFirst ? f.b : f.a;
		winner.sync().status(aFirst ? pq : qp, "accepted");
		loser.sync().status(aFirst ? qp : pq, "conflict");
		assert loser.subscription.drafts().size() == 1;
		Snapshot result = f.server();
		assert links(result, p, q).equals(aFirst ? List.of(pq.linkId) : List.of());
		assert links(result, q, p).equals(aFirst ? List.of() : List.of(qp.linkId));
		assert links(result, root, p).size() == 1 && links(result, root, q).size() == 1;
		assert f.a.get(p).hasKid(f.a.get(q)) == aFirst;
		assert f.b.get(q).hasKid(f.b.get(p)) != aFirst;
		f.assertConverged("cycle race");
	}

	/** A losing due date leaves an independent later rename eligible to commit. */
	private void dateConflict(boolean aFirst) throws Exception {
		Item root = new Item();
		Item task = openChild("Water", root);
		Fixture f = new Fixture(root);
		long d1 = 1_800_000_000_000L, d2 = d1 + 86_400_000L;
		SyncEdit dateA = SyncEdit.due(id(), task.id(), null, d1);
		SyncEdit dateB = SyncEdit.due(id(), task.id(), null, d2);
		SyncEdit rename = SyncEdit.content(id(), task.id(), "name", "Water", "Drinking water");
		f.a.edit(dateA);
		f.b.edit(dateB);
		f.b.edit(rename);
		assert SyncEdit.dueOf(f.server().items.get(task.id())) == null;
		assert SyncEdit.dueOf(f.a.get(task)) == d1 && SyncEdit.dueOf(f.b.get(task)) == d2;
		assert f.a.get(task).name().equals("Water") && f.b.get(task).name().equals("Drinking water");
		if (aFirst) f.a.sync().status(dateA, "accepted");
		Reply b = f.b.sync();
		b.status(dateB, aFirst ? "conflict" : "accepted");
		b.status(rename, "accepted");
		if (!aFirst) f.a.sync().status(dateA, "conflict");
		f.a.sync(); f.b.sync();
		long expected = aFirst ? d1 : d2;
		assert SyncEdit.dueOf(f.server().items.get(task.id())) == expected;
		assert SyncEdit.dueOf(f.a.get(task)) == expected && SyncEdit.dueOf(f.b.get(task)) == expected;
		assert f.a.get(task).name().equals("Drinking water") && f.b.get(task).name().equals("Drinking water");
		Client loser = aFirst ? f.b : f.a;
		assert loser.subscription.drafts().get(0).afterDue == (aFirst ? d2 : d1);
		SyncEdit same = SyncEdit.due(id(), task.id(), null, expected);
		f.a.send(List.of(same)).status(same, "accepted");
		f.assertConverged("due-date conflict");
	}

	/** Creating under a concurrently unlinked parent is atomic in both orders. */
	private void createWhileUnlinking(boolean aFirst) throws Exception {
		Item root = new Item();
		Item parent = openChild("P", root);
		Fixture f = new Fixture(root);
		SyncEdit create = SyncEdit.create(id(), id(), parent.id(), id(), "Batteries", "", null, false);
		SyncEdit remove = SyncEdit.remove(id(), root.id(), root.linkId(parent));
		f.a.edit(create);
		f.b.edit(remove);
		Client restored = f.a.reload();
		assert Wire.operation(restored.subscription.pending().get(0)).similar(Wire.operation(create));
		assert restored.root.reachableItems().stream().anyMatch(item -> item.id().equals(create.itemId));
		assert SyncEdit.childWithLink(f.a.get(parent), create.linkId).name().equals("Batteries");
		assert !f.b.root.iterator().hasNext();
		assert !f.server().items.containsKey(create.itemId);
		if (aFirst) {
			// Lose the reply after the server has committed A's action.
			f.a.send(f.a.subscription.pending()).status(create, "accepted");
			Snapshot snapshot = f.server();
			assert snapshot.items.containsKey(create.itemId);
			assert SyncEdit.childWithLink(snapshot.items.get(parent.id()), create.linkId).id().equals(create.itemId);
		}
		f.b.sync().status(remove, "accepted");
		assert f.a.root.iterator().hasNext();
		f.a.sync().status(create, aFirst ? "accepted" : "conflict");
		assert !f.a.root.iterator().hasNext() && !f.b.root.iterator().hasNext();
		assert f.server().items.keySet().equals(Set.of(root.id()));
		assertDetachedCreation(root.id(), create, aFirst);
		assert f.a.subscription.drafts().size() == (aFirst ? 0 : 1);
		f.assertConverged("create under an unlinked parent");
	}

	/** Check detached records directly in the selected test store. */
	private void assertDetachedCreation(Id source, SyncEdit create, boolean expected) throws Exception {
		if (mysql) {
			try (Connection db = mysqlConnection(); PreparedStatement check = db.prepareStatement(
					"SELECT EXISTS(SELECT 1 FROM store_items WHERE item_id = ?), "
					+ "EXISTS(SELECT 1 FROM store_links WHERE link_id = ?)")) {
				check.setBytes(1, create.itemId.toBytes());
				check.setBytes(2, create.linkId.toBytes());
				try (ResultSet rows = check.executeQuery()) {
					assert rows.next() && rows.getBoolean(1) == expected && rows.getBoolean(2) == expected;
				}
			}
		} else {
			JSONObject saved = new JSONObject(Files.readString(state));
			assert hasRow(saved.getJSONArray("items"), create.itemId) == expected;
			assert hasRow(saved.getJSONArray("links"), create.linkId) == expected;
		}
	}

	/**
	 * Return whether two cursors describe the same state of what their item reaches. A cursor's last
	 * 64 bits digest that state; the rest holds the watermark when it was issued, which can differ.
	 */
	private static boolean sameState(String left, String right) {
		return left.substring(19).equals(right.substring(19));
	}

	/** Return whether the stored rows include one with the ID id. */
	private static boolean hasRow(JSONArray rows, Id id) {
		for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("id").equals(id.toString())) return true;
		return false;
	}

	/** Submit writes through overlapping URLs on separate HTTP worker threads. */
	private void concurrentAliasWrites() throws Exception {
		Item root = new Item(), child = openChild("Shared", root);
		Fixture f = new Fixture(root, root, child);
		f.a.sync();
		f.b.sync();
		SyncEdit rename = SyncEdit.content(id(), child.id(), "name", "Shared", "Renamed");
		SyncEdit note = SyncEdit.content(id(), child.id(), "note", "", "A concurrent note");
		f.a.edit(rename);
		f.b.edit(note);
		ExecutorService senders = Executors.newFixedThreadPool(2);
		try {
			List<Callable<Reply>> requests = List.of(f.a::sync, f.b::sync);
			List<Future<Reply>> replies = senders.invokeAll(requests, 10, TimeUnit.SECONDS);
			replies.get(0).get().status(rename, "accepted");
			replies.get(1).get().status(note, "accepted");
		} finally {
			senders.shutdownNow();
		}
		f.a.sync();
		f.b.sync();
		for (Client client : List.of(f.a, f.b)) {
			assert client.get(child).name().equals(rename.after) && client.get(child).note().equals(note.after);
		}
		System.out.println("Concurrent MySQL writes through overlapping URLs both survived.");
	}

	/**
	 * Writers on one shared checklist and on separate ones commit concurrently, while a reader
	 * follows the shared one by deltas. Every write survives, and the reader's last delta brings
	 * it every change, including those in flight when it received earlier cursors.
	 */
	private void concurrentWritersAndReader() throws Exception {
		Item root = new Item(), board = openChild("Board", root);
		Fixture shared = new Fixture(root);
		List<Fixture> separate = List.of(new Fixture(new Item()), new Fixture(new Item()));
		Client reader = new Client(shared.link);
		int writers = 4, rounds = 12;
		List<Client> clients = new ArrayList<>();
		for (int i = 0; i < writers; i++) clients.add(new Client(shared.link));
		for (Fixture f : separate) clients.add(f.a);
		Map<Id, String> expected = new ConcurrentHashMap<>();
		AtomicBoolean writing = new AtomicBoolean(true);
		ExecutorService threads = Executors.newFixedThreadPool(clients.size() + 1);
		int syncs;
		try {
			List<Future<Object>> work = new ArrayList<>();
			for (int w = 0; w < clients.size(); w++) {
				Client client = clients.get(w);
				boolean onShared = w < writers;
				Id parent = onShared ? board.id() : client.root.id();
				String label = "Writer " + w + " item ";
				work.add(threads.submit(() -> {
					for (int round = 0; round < rounds; round++) {
						SyncEdit create = SyncEdit.create(id(), id(), parent, id(), label + round, "", null, false);
						client.edit(create);
						client.sync().status(create, "accepted");
						SyncEdit rename = SyncEdit.content(id(), create.itemId, "name", create.name, create.name + " renamed");
						client.edit(rename);
						client.sync().status(rename, "accepted");
						if (onShared) expected.put(create.itemId, rename.after);
					}
					return null;
				}));
			}
			Future<Integer> following = threads.submit(() -> {
				int count = 0;
				while (writing.get()) {
					reader.sync();
					count++;
				}
				return count;
			});
			try {
				for (Future<Object> future : work) future.get(120, TimeUnit.SECONDS);
			} finally {
				writing.set(false);
			}
			syncs = following.get(60, TimeUnit.SECONDS);
		} finally {
			threads.shutdownNow();
		}
		assert childNames(shared.server().items.get(board.id())).equals(expected) : "A concurrent write was lost";
		reader.sync();
		assert childNames(reader.get(board)).equals(expected) : "The reader's deltas missed a change";
		for (Fixture f : separate) assert f.server().items.size() == rounds + 1 : "A write to a separate checklist was lost";
		System.out.println(clients.size() + " concurrent writers made " + clients.size() * rounds * 2
				+ " edits, and a reader followed by " + syncs + " deltas without missing any.");
	}

	private static Map<Id, String> childNames(Item parent) {
		Map<Id, String> names = new TreeMap<>();
		for (Item child : parent) names.put(child.id(), child.name());
		return names;
	}

	/** No storage grant is needed to remove a link; distinct attachments remain independent. */
	private void checkGrantAndParallelLinks() throws Exception {
		Item root = new Item(), p = openChild("P", root), task = openChild("T", p);
		Fixture f = new Fixture(root);
		SyncEdit denied = SyncEdit.add(id(), p.id(), task.id(), id());
		new Reply(SharingClient.sync(f.link, List.of(denied), null)).status(denied, "forbidden");
		SyncEdit parallel = SyncEdit.add(id(), p.id(), task.id(), id());
		f.a.send(List.of(parallel)).status(parallel, "accepted");
		f.b.sync();
		assert f.b.get(p).linkIds(f.b.get(task)).size() == 2 && f.b.get(p).numKids() == 1;
		SyncEdit remove = SyncEdit.remove(id(), p.id(), p.linkId(task));
		new Reply(SharingClient.sync(f.link, List.of(remove), null)).status(remove, "accepted");
		assert links(f.server(), p, task).equals(List.of(parallel.linkId));
	}

	/** Independent note changes merge in either order. */
	private void mergeNotes() throws Exception {
		for (boolean aFirst : new boolean[] {true, false}) {
			Item root = new Item(), task = openChild("T", root);
			task.setNote("tent\nwater");
			Fixture f = new Fixture(root);
			SyncEdit a = SyncEdit.content(id(), task.id(), "note", task.note(), "large tent\nwater");
			SyncEdit b = SyncEdit.content(id(), task.id(), "note", task.note(), "tent\ncold water");
			f.a.edit(a); f.b.edit(b);
			(aFirst ? f.a : f.b).sync().status(aFirst ? a : b, "accepted");
			(aFirst ? f.b : f.a).sync().status(aFirst ? b : a, "accepted");
			assert f.server().items.get(task.id()).note().equals("large tent\ncold water");
		}
	}

	/** One-shot cleanup rechecks the path the other client may have removed. */
	private void verifyOneShotReachability() throws Exception {
		for (boolean aFirst : new boolean[] {true, false}) {
			Item root = new Item(), kit = openChild("Kit", root), other = openChild("Other", root);
			Item task = openChild("Task", kit);
			kit.setRemoveOnFulfill(true);
			other.addKid(task);
			Fixture f = new Fixture(root);
			assert f.a.sharing.checkOff(f.a.get(task), true);
			Action done = f.a.subscription.pending().get(0);
			SyncEdit unlink = SyncEdit.remove(id(), other.id(), other.linkId(task));
			f.b.edit(unlink);
			if (aFirst) {
				f.a.sync().status(done, "accepted");
				assert f.server().items.containsKey(task.id()) && f.server().retiredItems.contains(kit.id());
				f.b.sync().status(unlink, "accepted");
			} else {
				f.b.sync().status(unlink, "accepted");
				f.a.sync().status(done, "accepted");
				assert f.server().items.get(kit.id()).isComplete();
				assert !f.server().retiredItems.contains(kit.id());
				assert links(f.server(), kit, task).size() == 1;
			}
			JSONObject before = Wire.snapshot(f.server());
			f.a.send(List.of(done)).status(done, "accepted");
			assert Wire.snapshot(f.server()).similar(before);
		}
	}

	private record CompletionRetry(Id root, Id item, Checkoff action, Set<Id> surviving) {}

	/** Receipts and incremental cursors survive a process restart, as do compacted completion effects. */
	private void retryAfterRestart(Client interrupted) throws Exception {
		pruneCompletionReceipts();
		Process server = startServer();
		try {
			Subscription subscription = interrupted.subscription;
			SyncEdit pending = (SyncEdit) subscription.pending().get(0);
			String resumedUrl = SharingClient.link(origin, interrupted.root.id());
			Reply current = new Reply(SharingClient.sync(resumedUrl, List.of(), key, subscription.cursor()), subscription.confirmed());
			assert current.incremental && current.records.equals(Set.of(interrupted.root.id()));
			Reply replyAfterRestart = new Reply(SharingClient.sync(resumedUrl, List.of(pending), key, subscription.cursor()),
					subscription.confirmed());
			replyAfterRestart.status(pending, "accepted");
			assert replyAfterRestart.incremental && replyAfterRestart.records.equals(Set.of(interrupted.root.id()));
			assert sameState(replyAfterRestart.cursor, current.cursor) : "Retry changed the committed state";
			interrupted.apply(replyAfterRestart);
			assert subscription.pending().isEmpty() && interrupted.root.note().equals(pending.before)
					: "Retry replayed the committed edit over a later update";
			for (CompletionRetry retry : retries) {
				String url = SharingClient.link(origin, retry.root);
				Reply reply = new Reply(SharingClient.sync(url, List.of(retry.action), null));
				reply.status(retry.action, "accepted");
				assert reply.snapshot.items.get(retry.item).completionIds(retry.item).equals(retry.surviving);
			}
			Snapshot child = SharingClient.fetch(SharingClient.link(origin, separatelyPublished));
			assert child.root.equals(separatelyPublished);
			assert child.items.get(separatelyPublishedTask).note().equals("Bring a paper copy");
		} finally {
			stopServer(server);
		}
		System.out.println((mysql ? "MySQL" : "On-disk")
				+ " restart recovered the sync cursor, lost-reply receipts, and compacted completions.");
	}

	/** Remove selected test receipts to exercise durable completion tombstones. */
	private void pruneCompletionReceipts() throws Exception {
		if (mysql) {
			try (Connection db = mysqlConnection(); PreparedStatement delete = db.prepareStatement(
					"DELETE FROM store_receipts WHERE op_id = ?")) {
				for (CompletionRetry retry : retries) {
					delete.setBytes(1, retry.action.opId().toBytes());
					assert delete.executeUpdate() == 1;
				}
			}
		} else {
			JSONObject saved = new JSONObject(Files.readString(state));
			Set<Id> pruned = new HashSet<>();
			for (CompletionRetry retry : retries) pruned.add(retry.action.opId());
			JSONArray kept = new JSONArray();
			JSONArray receipts = saved.getJSONArray("receipts");
			for (int i = 0; i < receipts.length(); i++) {
				if (!pruned.remove(Id.parse(receipts.getJSONObject(i).getString("opId")))) kept.put(receipts.getJSONObject(i));
			}
			assert pruned.isEmpty();
			Files.writeString(state, saved.put("receipts", kept).toString());
		}
	}

	/** Require a dedicated empty database and check the installed link indexes. */
	private static void checkMySqlSchema() throws SQLException {
		try (Connection db = mysqlConnection(); PreparedStatement count = db.prepareStatement("SELECT COUNT(*) FROM store_items");
				ResultSet rows = count.executeQuery()) {
			rows.next();
			if (rows.getInt(1) != 0) throw new AssertionError("Use an empty MySQL test database.");
			Map<String, List<String>> indexes = new LinkedHashMap<>();
			try (ResultSet info = db.getMetaData().getIndexInfo(db.getCatalog(), null, "store_links", false, false)) {
				while (info.next()) {
					if (info.getString("COLUMN_NAME") != null) indexes.computeIfAbsent(info.getString("INDEX_NAME"),
							name -> new ArrayList<>()).add(info.getString("COLUMN_NAME"));
				}
			}
			assert indexes.get("links_by_parent").equals(List.of("parent_id", "position_no")) : indexes;
			assert indexes.get("links_by_child").equals(List.of("child_id")) : indexes;
			System.out.println("MySQL has both child-link traversal indexes.");
		}
	}

	private static Connection mysqlConnection() throws SQLException {
		return mysqlConnector.connect();
	}

	/** Empty the MySQL test database after the server stops, in foreign-key order. */
	@Override public void close() throws SQLException {
		if (!mysql) return;
		List<String> tables = List.of("account_shared_lists", "account_pairings", "account_sessions", "account_signups", "account_resets", "account_users", "store_receipts", "store_retirement_visibility", "store_completion_ids",
				"store_links", "store_entry_points", "store_stamps", "store_retired_links", "store_items", "store_state");
		try (Connection db = mysqlConnection()) {
			db.setAutoCommit(false);
			try {
				for (String table : tables) {
					try (PreparedStatement delete = db.prepareStatement("DELETE FROM " + table)) {
						delete.executeUpdate();
					}
				}
				db.commit();
			} catch (SQLException failure) {
				try {
					db.rollback();
				} catch (SQLException rollbackFailure) {
					failure.addSuppressed(rollbackFailure);
				}
				throw failure;
			}
		}
	}

	private static Set<Id> completions(Snapshot snapshot, Item item) {
		return snapshot.items.get(item.id()).completionIds(snapshot.versions.get(item.id()));
	}

	private static List<Id> links(Snapshot snapshot, Item parent, Item child) {
		Item p = snapshot.items.get(parent.id()), c = snapshot.items.get(child.id());
		return p.hasKid(c) ? p.linkIds(c) : Collections.emptyList();
	}

	private static Item openChild(String label, Item parent) {
		Item result = new Item(label, parent);
		result.applySharedCompleted(false);
		return result;
	}

	private static Id id() { return Id.random(); }
}
