package edu.cornell.cs.multilist.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Removal;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.sharing.Wire;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A single-process authoritative server for published graphs and their mutations. */
public final class SharingServer {
	private static final int MAX_BODY = 512 * 1024;
	private static final PublicationLimits STANDARD_LIMITS = new PublicationLimits(MAX_BODY, 500, 3000, 500, 10_000);
	private static final PublicationLimits DEBUG_LIMITS = new PublicationLimits(2 * 1024 * 1024, 2000, 12_000, 2000, 40_000);
	private static final int MAX_LISTS = 64;
	private static final int MAX_BATCH = 64;
	private static final int MAX_RECEIPTS = 256;
	private static final int MAX_OPERATIONS_PER_MINUTE = 240;
	private final Path file;
	private final byte[] credential;
	private final byte[] deleteCredential;
	private final boolean localDebug;
	private final PublicationLimits publicationLimits;
	private JSONObject publications;
	private final Map<String, Integer> usedOperations = new HashMap<>();
	private long rateMinute;

	/** Start the server on loopback behind an optional HTTPS reverse proxy. */
	public static void main(String[] args) throws IOException {
		boolean localDebug = args.length == 3 && args[2].equals("--local-debug");
		if (args.length != 2 && !localDebug) {
			throw new IllegalArgumentException("Usage: SharingServer PORT STATE_FILE [--local-debug]");
		}
		String token = System.getenv("MULTILIST_PUBLISH_TOKEN");
		if (localDebug) {
			if (token == null || !token.matches("[0-9a-fA-F]{2}")) {
				throw new IllegalArgumentException("Local debug publishing key must be two hex digits.");
			}
		} else if (token == null || token.length() < 32) {
			throw new IllegalArgumentException("Set MULTILIST_PUBLISH_TOKEN to at least 32 random characters.");
		}
		String deleteToken = System.getenv("MULTILIST_DELETE_TOKEN");
		if (deleteToken != null && deleteToken.length() < 32) {
			throw new IllegalArgumentException("Set MULTILIST_DELETE_TOKEN to at least 32 random characters.");
		}
		SharingServer state = new SharingServer(Path.of(args[1]), token, deleteToken, localDebug);
		System.setProperty("sun.net.httpserver.maxReqTime", "10");
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 16);
		server.createContext("/multilist/", state::handle);
		server.setExecutor(Executors.newFixedThreadPool(4));
		server.start();
		System.out.println("MultiList sharing server listening on " + server.getAddress());
	}

	/** Request and storage limits for a published checklist. */
	private record PublicationLimits(int bytes, int items, int links, int nameLength, int noteLength) {}

	private SharingServer(Path file, String token, String deleteToken, boolean localDebug) throws IOException {
		this.file = file.toAbsolutePath();
		Files.createDirectories(this.file.getParent());
		credential = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
		deleteCredential = deleteToken == null ? null : ("Bearer " + deleteToken).getBytes(StandardCharsets.UTF_8);
		this.localDebug = localDebug;
		publicationLimits = localDebug ? DEBUG_LIMITS : STANDARD_LIMITS;
		publications = Files.exists(this.file) ? new JSONObject(Files.readString(this.file)) : new JSONObject();
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			try {
				String[] path = exchange.getRequestURI().getRawPath().substring("/multilist/".length()).split("/", -1);
				String id = Wire.id(path[0]);
				String method = exchange.getRequestMethod();
				String auth = exchange.getRequestHeaders().getFirst("Authorization");
				if (path.length == 1 && method.equals("PUT")) {
					if (!authorized(credential, auth)) {
						send(exchange, 403, new JSONObject());
					} else {
						send(exchange, 200, publish(id, read(exchange, publicationLimits.bytes)));
					}
				} else if (path.length == 1 && method.equals("GET")) {
					send(exchange, 200, fetch(id));
				} else if (path.length == 2 && path[1].equals("sync") && method.equals("POST")) {
					send(exchange, 200, sync(id, read(exchange, MAX_BODY).getJSONArray("operations"),
							authorized(deleteCredential, auth)));
				} else {
					send(exchange, 404, new JSONObject());
				}
			} catch (RequestFailure e) {
				String detail = e.getMessage();
				if (localDebug && detail != null) System.out.println(detail);
				send(exchange, e.status, new JSONObject().put("message", detail));
			} catch (JSONException e) {
				send(exchange, 400, new JSONObject());
			}
		}
	}

	/** Compare a provided bearer credential against the configured credential. */
	private static boolean authorized(byte[] credential, String header) {
		return credential != null && header != null
				&& MessageDigest.isEqual(credential, header.getBytes(StandardCharsets.UTF_8));
	}

	private static JSONObject read(HttpExchange exchange, int maxBytes) throws IOException, RequestFailure {
		byte[] bytes = exchange.getRequestBody().readNBytes(maxBytes + 1);
		if (bytes.length > maxBytes) {
			throw new RequestFailure(413, "The request exceeds the server's " + maxBytes + "-byte limit.");
		}
		return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
	}

	private static void send(HttpExchange exchange, int status, JSONObject value) throws IOException {
		byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}

	private synchronized JSONObject publish(String id, JSONObject payload) throws IOException, RequestFailure {
		if (publications.has(id)) return fetch(id);
		if (publications.length() >= MAX_LISTS) throw new RequestFailure(429);
		int count = payload.getJSONArray("items").length();
		if (count > publicationLimits.items) {
			throw new RequestFailure(413, "This checklist contains " + count + " items. The server allows "
					+ publicationLimits.items + " per publication.");
		}
		Snapshot graph = Wire.snapshot(payload);
		if (!id.equals(graph.root) || graph.items.isEmpty()) throw new RequestFailure(400);
		validatePublication(graph);
		for (String existing : publications.keySet()) {
			Set<String> prior = Wire.snapshot(fetch(existing)).items.keySet();
			JSONObject retired = publications.getJSONObject(existing).optJSONObject("retired");
			for (String item : graph.items.keySet()) {
				if (prior.contains(item) || (retired != null && retired.has(item))) throw new RequestFailure(409);
			}
		}
		JSONObject stored = Wire.snapshot(graph);
		JSONObject next = new JSONObject(publications.toString()).put(id,
				new JSONObject().put("snapshot", stored).put("receipts", new JSONArray()));
		save(next);
		return stored;
	}

	private synchronized JSONObject fetch(String id) throws RequestFailure {
		JSONObject entry = publications.optJSONObject(id);
		if (entry == null) throw new RequestFailure(404);
		return entry.getJSONObject("snapshot");
	}

	private synchronized JSONObject sync(String root, JSONArray batch, boolean canDeleteReusable)
			throws IOException, RequestFailure {
		Snapshot graph = Wire.snapshot(fetch(root));
		if (batch.length() > MAX_BATCH) {
			throw new RequestFailure(413, "The server allows " + MAX_BATCH + " operations per sync request.");
		}
		if (batch.length() == 0) {
			return new JSONObject().put("snapshot", Wire.snapshot(graph)).put("outcomes", new JSONArray());
		}
		Map<String, JSONObject> receipts = new LinkedHashMap<>();
		JSONObject entry = publications.getJSONObject(root);
		JSONObject storedRetirements = entry.optJSONObject("retired");
		JSONObject retired = storedRetirements == null ? new JSONObject() : new JSONObject(storedRetirements.toString());
		JSONArray prior = entry.getJSONArray("receipts");
		for (int i = 0; i < prior.length(); i++) {
			JSONObject receipt = prior.getJSONObject(i);
			receipts.put(receipt.getString("opId"), receipt);
		}
		List<Checkoff> operations = new ArrayList<>();
		for (int i = 0; i < batch.length(); i++) operations.add(Wire.checkoff(batch.getJSONObject(i)));
		int newOperations = 0;
		for (Checkoff operation : operations) if (!receipts.containsKey(operation.opId)) newOperations++;
		long minute = System.currentTimeMillis() / 60000;
		if (minute != rateMinute) {
			rateMinute = minute;
			usedOperations.clear();
		}
		int used = usedOperations.getOrDefault(root, 0);
		if (used + newOperations > MAX_OPERATIONS_PER_MINUTE) throw new RequestFailure(429);

		JSONArray outcomes = new JSONArray();
		for (Checkoff operation : operations) {
			JSONObject receipt = receipts.get(operation.opId);
			JSONObject request = Wire.operation(operation);
			String status;
			String blockedItem = null;
			if (receipt != null) {
				boolean matches = matchesReceipt(receipt, operation, request);
				status = matches ? receipt.getString("status") : "conflict";
				if (matches && receipt.has("blockedItem")) blockedItem = receipt.getString("blockedItem");
			} else {
				Attempt attempt = applyOperation(graph, retired, operation, canDeleteReusable);
				graph = attempt.graph;
				retired = attempt.retired;
				status = attempt.status;
				blockedItem = attempt.blockedItem;
				receipts.put(operation.opId, new JSONObject().put("opId", operation.opId)
						.put("operation", request).put("status", status).put("blockedItem", blockedItem));
			}
			outcomes.put(new JSONObject().put("opId", operation.opId).put("status", status)
					.put("blockedItem", blockedItem));
		}
		while (receipts.size() > MAX_RECEIPTS) receipts.remove(receipts.keySet().iterator().next());
		JSONObject snapshot = Wire.snapshot(graph);
		if (newOperations != 0) {
			JSONObject next = new JSONObject(publications.toString()).put(root, new JSONObject()
					.put("snapshot", snapshot).put("receipts", new JSONArray(receipts.values()))
					.put("retired", retired));
			save(next);
			usedOperations.put(root, used + newOperations);
		}
		return new JSONObject().put("snapshot", snapshot).put("outcomes", outcomes);
	}

	/** Match a retry against current or legacy receipt formats. */
	private static boolean matchesReceipt(JSONObject receipt, Checkoff operation, JSONObject request) {
		JSONObject recorded = receipt.optJSONObject("operation");
		if (recorded != null) return recorded.similar(request);
		return !operation.removeItem && operation.removals().isEmpty()
				&& receipt.getString("itemId").equals(operation.itemId)
				&& receipt.getString("beforeVersion").equals(operation.beforeVersion)
				&& receipt.getBoolean("completed") == operation.completed;
	}

	/** The graph and tombstones after trying one queued operation or atomic group. */
	private record Attempt(String status, Snapshot graph, JSONObject retired, String blockedItem) {
		Attempt(String status, Snapshot graph, JSONObject retired) {
			this(status, graph, retired, null);
		}
	}

	/** Identity and authorization shared by the steps of an atomic operation. */
	private record Transaction(String id, String fingerprint, boolean canDelete) {}

	/** Stage a group on a copy and discard every change if any step fails. */
	private static Attempt applyOperation(Snapshot graph, JSONObject retired, Checkoff operation, boolean canDelete) {
		Transaction transaction = new Transaction(operation.opId, fingerprint(operation), canDelete);
		if (isRemovalReplay(retired, operation, transaction)) return new Attempt("accepted", graph, retired);
		if (operation.removals().isEmpty()) {
			String status = applyFirst(graph, retired, operation, transaction);
			return new Attempt(status, graph, retired, status.equals("wouldOrphan") ? operation.itemId : null);
		}
		Snapshot draft = Wire.snapshot(Wire.snapshot(graph));
		JSONObject removals = new JSONObject(retired.toString());
		String status = applyFirst(draft, removals, operation, transaction);
		if (!status.equals("accepted")) {
			return new Attempt(status, graph, retired, status.equals("wouldOrphan") ? operation.itemId : null);
		}
		for (Removal removal : operation.removals()) {
			Item item = draft.items.get(removal.itemId);
			if (item == null || !item.isComplete() || !item.childrenComplete()) {
				return new Attempt("conflict", graph, retired);
			}
			status = removeItem(draft, removals, item, removal.opId, transaction);
			if (!status.equals("accepted")) {
				return new Attempt(status, graph, retired, status.equals("wouldOrphan") ? removal.itemId : null);
			}
		}
		return new Attempt("accepted", draft, removals);
	}

	/** Apply the first operation after checking its observed completion version. */
	private static String applyFirst(Snapshot graph, JSONObject retired, Checkoff operation, Transaction transaction) {
		Item item = graph.items.get(operation.itemId);
		if (item == null) {
			Object tombstone = retired.opt(operation.itemId);
			if (!operation.removeItem && operation.removals().isEmpty() && operation.completed
					&& operation.opId.equals(tombstone)) return "accepted";
			return tombstone == null ? "conflict" : "removed";
		}
		String version = graph.versions.get(item.id());
		if (!operation.removeItem && operation.opId.equals(version)
				&& item.isComplete() == operation.completed) {
			return operation.removals().isEmpty() ? "accepted" : "conflict";
		}
		if (!operation.beforeVersion.equals(version)) return "conflict";
		if (operation.removeItem) return removeItem(graph, retired, item, operation.opId, transaction);
		if (!operation.completed && item.removeWhenComplete()) return "forbidden";
		if (operation.completed && item.hasIncompleteKids()) return "conflict";
		complete(graph, item, operation.completed, operation.opId);
		return "accepted";
	}

	/** Compactly identify the original ordered payload after its receipt is pruned. */
	private static String fingerprint(Checkoff operation) {
		StringBuilder data = new StringBuilder(operation.itemId).append(operation.beforeVersion)
				.append(operation.removeItem ? 'R' : operation.completed ? 'T' : 'F');
		for (Removal removal : operation.removals()) data.append(removal.opId).append(removal.itemId);
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256")
					.digest(data.toString().getBytes(StandardCharsets.UTF_8));
			return Base64.getEncoder().encodeToString(hash);
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		}
	}

	/** Recover accepted removal operations after their normal retry receipts expire. */
	private static boolean isRemovalReplay(JSONObject retired, Checkoff operation, Transaction transaction) {
		if (!operation.removeItem && operation.removals().isEmpty()) return false;
		if (operation.removeItem
				&& !matchesTombstone(retired, operation.itemId, operation.opId, transaction)) return false;
		for (Removal removal : operation.removals()) {
			if (!matchesTombstone(retired, removal.itemId, removal.opId, transaction)) return false;
		}
		return true;
	}

	/** Check a tombstone for the same removal and enclosing transaction. */
	private static boolean matchesTombstone(JSONObject retired, String itemId, String opId, Transaction transaction) {
		JSONObject tombstone = retired.optJSONObject(itemId);
		return tombstone != null && opId.equals(tombstone.optString("opId"))
				&& transaction.id.equals(tombstone.optString("transaction"))
				&& transaction.fingerprint.equals(tombstone.optString("fingerprint"))
				&& (transaction.canDelete || tombstone.optBoolean("oneShot"));
	}

	/** Remove an authorized item only if every child remains reachable. */
	private static String removeItem(Snapshot graph, JSONObject retired, Item item, String opId,
			Transaction transaction) {
		if (!item.removeWhenComplete() && !transaction.canDelete) return "forbidden";
		Set<Item> reachable = graph.items.get(graph.root).reachableExcluding(Collections.singleton(item));
		for (Item child : item) {
			if (!reachable.contains(child)) return "wouldOrphan";
		}
		List<Item> parents = new ArrayList<>();
		List<Item> children = new ArrayList<>();
		for (Item parent : item.parents()) parents.add(parent);
		for (Item child : item) children.add(child);
		for (Item parent : parents) parent.detachKid(item);
		for (Item child : children) item.detachKid(child);
		graph.items.remove(item.id());
		graph.versions.remove(item.id());
		retired.put(item.id(), new JSONObject().put("opId", opId).put("version", opId)
				.put("transaction", transaction.id).put("fingerprint", transaction.fingerprint)
				.put("oneShot", item.removeWhenComplete()));
		for (Item parent : parents) refreshCompletion(graph, parent, opId);
		return "accepted";
	}

	/** Apply a check-off and derive the resulting parent completion states. */
	private static void complete(Snapshot graph, Item item, boolean completed, String version) {
		item.applySharedCompleted(completed);
		graph.versions.put(item.id(), version);
		for (Item parent : item.parents()) refreshCompletion(graph, parent, version);
	}

	/** Update a parent's completion from its children, preserving terminal completions. */
	private static void refreshCompletion(Snapshot graph, Item parent, String version) {
		boolean done = parent.childrenComplete();
		if (parent.removeWhenComplete() && parent.isComplete()) return;
		if (done != parent.isComplete()) {
			complete(graph, parent, done, version);
		}
	}

	/** Enforce storage limits and initial completion versions for a new publication. */
	private void validatePublication(Snapshot graph) throws RequestFailure {
		int links = 0;
		for (Item item : graph.items.values()) {
			links += item.numKids();
			if (item.name().length() > publicationLimits.nameLength) {
				throw new RequestFailure(413, "An item name exceeds the server's "
						+ publicationLimits.nameLength + "-character limit.");
			}
			if (item.note().length() > publicationLimits.noteLength) {
				throw new RequestFailure(413, "An item note exceeds the server's "
						+ publicationLimits.noteLength + "-character limit.");
			}
			if (links > publicationLimits.links) {
				throw new RequestFailure(413, "The checklist exceeds the server's "
						+ publicationLimits.links + "-link limit.");
			}
			if (!item.id().equals(graph.versions.get(item.id()))) throw new RequestFailure(400);
		}
	}

	private void save(JSONObject next) throws IOException {
		Path temporary = Files.createTempFile(file.getParent(), "multilist-", ".tmp");
		try {
			try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
				ByteBuffer bytes = ByteBuffer.wrap(next.toString().getBytes(StandardCharsets.UTF_8));
				while (bytes.hasRemaining()) out.write(bytes);
				out.force(true);
			}
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			publications = next;
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static final class RequestFailure extends Exception {
		final int status;
		RequestFailure(int status) { this.status = status; }
		RequestFailure(int status, String message) {
			super(message);
			this.status = status;
		}
	}
}
