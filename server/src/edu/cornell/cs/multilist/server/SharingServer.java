package edu.cornell.cs.multilist.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.SyncEdit;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A single-process authoritative server for published graphs and their mutations. */
public final class SharingServer {
	private static final String ROOT_PATH = "/multilist/";
	private static final int MAX_BODY = 512 * 1024;
	private static final PublicationLimits STANDARD_LIMITS = new PublicationLimits(MAX_BODY, 500, 3000, 500, 10_000);
	private static final PublicationLimits DEBUG_LIMITS = new PublicationLimits(2 * 1024 * 1024, 2000, 12_000, 2000, 40_000);
	private static final int MAX_LISTS = 64;
	private static final int MAX_BATCH = 64;
	private static final int MAX_RECEIPTS = 256;
	private static final int MAX_OPERATIONS_PER_MINUTE = 240;
	private final Path file;
	private final byte[] credential;
	private final boolean localDebug;
	private final PublicationLimits publicationLimits;
	private JSONObject publications;
	private final Map<String, Integer> usedOperations = new HashMap<>();
	private long rateMinute;

	/** Start the server on loopback behind an optional HTTPS reverse proxy. */
	public static void main(String[] args) throws IOException {
		boolean localDebug = args.length == 3 && args[2].equals("--local-debug");
		if (args.length != 2 && !localDebug) {
			throw new IllegalArgumentException("Usage: SharingServer PORT (STATE_FILE | --in-memory) [--local-debug]");
		}
		String token = System.getenv("MULTILIST_PUBLISH_TOKEN");
		if (localDebug) {
			if (token == null || !token.matches("[0-9a-fA-F]{2}")) {
				throw new IllegalArgumentException("Local debug publishing key must be two hex digits.");
			}
		} else if (token == null || token.length() < 32) {
			throw new IllegalArgumentException("Set MULTILIST_PUBLISH_TOKEN to at least 32 random characters.");
		}
		Path file = args[1].equals("--in-memory") ? null : Path.of(args[1]);
		SharingServer state = new SharingServer(file, token, localDebug);
		System.setProperty("sun.net.httpserver.maxReqTime", "10");
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 16);
		server.createContext("/", state::handle);
		server.setExecutor(Executors.newFixedThreadPool(4));
		server.start();
		System.out.println("MultiList sharing server listening on " + server.getAddress());
	}

	/** Request and storage limits for a published checklist. */
	private record PublicationLimits(int bytes, int items, int links, int nameLength, int noteLength) {}

	/** Open existing state from a file, or start with an empty in-memory store. */
	private SharingServer(Path file, String token, boolean localDebug) throws IOException {
		this.file = file == null ? null : file.toAbsolutePath();
		credential = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
		this.localDebug = localDebug;
		publicationLimits = localDebug ? DEBUG_LIMITS : STANDARD_LIMITS;
		publications = new JSONObject();
		if (this.file != null) {
			Files.createDirectories(this.file.getParent());
			if (Files.exists(this.file)) publications = new JSONObject(Files.readString(this.file));
		}
		for (String id : publications.keySet()) {
			JSONObject entry = publications.getJSONObject(id);
			if (!entry.has("source")) SyncJournal.initialize(entry);
		}
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			String requestPath = exchange.getRequestURI().getRawPath();
			String method = exchange.getRequestMethod();
			if (requestPath.equals("/") || requestPath.equals("/multilist") || requestPath.equals(ROOT_PATH)) {
				sendStatus(exchange, method);
				return;
			}
			if (!requestPath.startsWith(ROOT_PATH)) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			try {
				String[] path = requestPath.substring(ROOT_PATH.length()).split("/", -1);
				String id = Wire.id(path[0]);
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
					JSONObject body = read(exchange, MAX_BODY);
					String cursor = body.has("cursor") ? Wire.id(body.getString("cursor")) : null;
					if (body.length() != (cursor == null ? 1 : 2)) throw new RequestFailure(400);
					send(exchange, 200, sync(id, body.getJSONArray("operations"), cursor, authorized(credential, auth)));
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

	/** Confirm that the HTTP server is reachable without looking up a checklist. */
	private static void sendStatus(HttpExchange exchange, String method) throws IOException {
		if (!method.equals("GET") && !method.equals("HEAD")) {
			exchange.getResponseHeaders().set("Allow", "GET, HEAD");
			exchange.sendResponseHeaders(405, -1);
			return;
		}
		byte[] message = "MultiLists sharing server is running.\n".getBytes(StandardCharsets.UTF_8);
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
		if (payload.isEmpty()) return publishExisting(id);
		int count = payload.getJSONArray("items").length();
		if (count > publicationLimits.items) {
			throw new RequestFailure(413, "This checklist contains " + count + " items. The server allows "
					+ publicationLimits.items + " per publication.");
		}
		Snapshot graph = Wire.snapshot(payload);
		if (!id.equals(graph.root) || graph.items.isEmpty()) throw new RequestFailure(400);
		validatePublication(graph);
		for (String existing : publications.keySet()) {
			JSONObject prior = publications.getJSONObject(existing);
			if (prior.has("source")) continue;
			JSONObject retired = prior.optJSONObject("retired");
			if (!Collections.disjoint(stored(prior).items.keySet(), graph.items.keySet())
					|| (retired != null && !Collections.disjoint(retired.keySet(), graph.items.keySet()))) {
				throw new RequestFailure(409);
			}
		}
		JSONObject stored = Wire.snapshot(graph);
		JSONObject entry = new JSONObject().put("snapshot", stored).put("receipts", new JSONArray());
		SyncJournal.initialize(entry);
		commit(id, entry);
		return stored;
	}

	/** Register a new root for an item already visible through a publication. */
	private JSONObject publishExisting(String id) throws IOException, RequestFailure {
		for (String source : publications.keySet()) {
			JSONObject entry = publications.getJSONObject(source);
			if (entry.has("source")) continue;
			Snapshot graph = stored(entry);
			Item item = graph.items.get(id);
			if (item == null || !reachable(graph, rootsFor(source), null).contains(item)) continue;
			commit(id, new JSONObject().put("source", source));
			return snapshot(graph, id, entry.optJSONObject("retired"));
		}
		throw new RequestFailure(404);
	}

	/** Return the one stored graph backing this published root. */
	private String sourceFor(String root) throws RequestFailure {
		JSONObject entry = publications.optJSONObject(root);
		if (entry == null) throw new RequestFailure(404);
		return entry.optString("source", root);
	}

	/** Return all published roots of one stored graph, including retired roots. */
	private Set<String> rootsFor(String source) {
		Set<String> roots = new TreeSet<>();
		roots.add(source);
		for (String id : publications.keySet()) {
			if (source.equals(publications.getJSONObject(id).optString("source"))) roots.add(id);
		}
		return roots;
	}

	private synchronized JSONObject fetch(String root) throws RequestFailure {
		String source = sourceFor(root);
		JSONObject entry = publications.getJSONObject(source);
		return snapshot(stored(entry), root, entry.optJSONObject("retired"));
	}

	/** Project the graph and retirement notices onto the requested root. */
	private static JSONObject snapshot(Snapshot graph, String root, JSONObject retired) {
		Set<String> notices = new TreeSet<>();
		if (retired != null) {
			for (String id : retired.keySet()) {
				if (visibleRetirement(graph.root, root, id, retired)) notices.add(id);
			}
		}
		return Wire.snapshot(new Snapshot(root, graph.items, graph.versions, notices));
	}

	/** Return whether a retirement was visible through the given published root. */
	private static boolean visibleRetirement(String source, String root, String id, JSONObject retired) {
		JSONObject marker = retired.optJSONObject(id);
		if (marker == null) return root.equals(source) && retired.has(id);
		JSONArray roots = marker.optJSONArray("roots");
		if (roots == null) return root.equals(source);
		for (int i = 0; i < roots.length(); i++) if (root.equals(roots.getString(i))) return true;
		return false;
	}

	/** Decode the privately stored graph for the publication. */
	private static Snapshot stored(JSONObject entry) {
		JSONObject full = entry.optJSONObject("graph");
		return full == null ? Wire.snapshot(entry.getJSONObject("snapshot")) : Wire.storedGraph(full);
	}

	/** Check the global item namespace, including detached and retired UUIDs. */
	private boolean knownOutside(String itemId, String root) {
		for (String key : publications.keySet()) {
			if (key.equals(root)) continue;
			JSONObject entry = publications.getJSONObject(key);
			if (entry.has("source")) continue;
			JSONObject retired = entry.optJSONObject("retired");
			if ((retired != null && retired.has(itemId)) || stored(entry).items.containsKey(itemId)) return true;
		}
		return false;
	}

	private synchronized JSONObject sync(String root, JSONArray batch, String cursor, boolean storageGrant)
			throws IOException, RequestFailure {
		String source = sourceFor(root);
		JSONObject entry = publications.getJSONObject(source);
		Snapshot graph = stored(entry);
		JSONObject storedRetirements = entry.optJSONObject("retired");
		if (batch.length() > MAX_BATCH) {
			throw new RequestFailure(413, "The server allows " + MAX_BATCH + " operations per sync request.");
		}
		if (batch.length() == 0) {
			return syncReply(graph, root, entry, cursor, storedRetirements, new JSONArray());
		}
		Map<String, JSONObject> receipts = new LinkedHashMap<>();
		Snapshot scope = new Snapshot(root, graph.items, graph.versions);
		Set<String> roots = rootsFor(source);
		Set<String> retiredLinks = new HashSet<>();
		JSONArray links = entry.optJSONArray("retiredLinks");
		if (links != null) for (int i = 0; i < links.length(); i++) retiredLinks.add(links.getString(i));
		JSONObject retired = storedRetirements == null ? new JSONObject() : new JSONObject(storedRetirements.toString());
		JSONObject storedClears = entry.optJSONObject("completionClears");
		JSONObject cleared = storedClears == null ? new JSONObject() : new JSONObject(storedClears.toString());
		JSONArray prior = entry.getJSONArray("receipts");
		for (int i = 0; i < prior.length(); i++) {
			JSONObject receipt = prior.getJSONObject(i);
			receipts.put(receipt.getString("opId"), receipt);
		}
		List<Action> operations = new ArrayList<>();
		for (int i = 0; i < batch.length(); i++) operations.add(Wire.action(batch.getJSONObject(i)));
		int newOperations = 0;
		for (Action operation : operations) if (!receipts.containsKey(operation.opId())) newOperations++;
		long minute = System.currentTimeMillis() / 60000;
		if (minute != rateMinute) {
			rateMinute = minute;
			usedOperations.clear();
		}
		int used = usedOperations.getOrDefault(source, 0);
		if (used + newOperations > MAX_OPERATIONS_PER_MINUTE) throw new RequestFailure(429);

		JSONArray outcomes = new JSONArray();
		for (Action operation : operations) {
			JSONObject receipt = receipts.get(operation.opId());
			JSONObject request = Wire.operation(operation);
			String status;
			JSONArray effects = null;
			Set<Item> visible = visibleItems(scope);
			if (receipt != null) {
				boolean sameRoot = root.equals(receipt.optString("root", source));
				String target = operation instanceof Checkoff ? ((Checkoff) operation).itemId
						: ((SyncEdit) operation).target();
				boolean inScope = sameRoot || visible.contains(graph.items.get(target))
						|| visibleRetirement(source, root, target, retired);
				boolean matches = inScope && request.similar(receipt.optJSONObject("operation"));
				status = matches ? receipt.getString("status") : "conflict";
				if (matches) {
					effects = receipt.optJSONArray("effects");
					if (!sameRoot) {
						effects = scopeEffects(effects, scope, visible, source, retired);
					}
				}
			} else {
				Outcome outcome = operation instanceof Checkoff
						? play(graph, scope, roots, retired, cleared, retiredLinks, (Checkoff) operation)
						: edit(graph, scope, roots, retired, cleared, retiredLinks, (SyncEdit) operation, storageGrant);
				status = outcome.status;
				effects = scopeEffects(outcome.effects, scope, visible, source, retired);
				receipts.put(operation.opId(), new JSONObject().put("opId", operation.opId()).put("root", root)
						.put("operation", request).put("status", status).put("effects", effects));
			}
			outcomes.put(new JSONObject().put("opId", operation.opId()).put("status", status)
					.put("effects", effects));
		}
		while (receipts.size() > MAX_RECEIPTS) receipts.remove(receipts.keySet().iterator().next());
		if (newOperations != 0) {
			JSONObject storedSnapshot = snapshot(graph, source, retired);
			JSONObject saved = new JSONObject().put("snapshot", storedSnapshot)
					.put("receipts", new JSONArray(receipts.values())).put("retired", retired)
					.put("completionClears", cleared).put("retiredLinks", new JSONArray(new TreeSet<>(retiredLinks)));
			JSONObject current = storedSnapshot;
			if (storedSnapshot.getJSONArray("items").length() != graph.items.size()) {
				current = Wire.storedGraph(graph);
				saved.put("graph", current);
			}
			SyncJournal.advance(entry, saved, current, retired);
			commit(source, saved);
			entry = saved;
			usedOperations.put(source, used + newOperations);
		}
		return syncReply(graph, root, entry, cursor, retired, outcomes);
	}

	/** Return a consistent projection of the committed graph through the requested root. */
	private static JSONObject syncReply(Snapshot graph, String root, JSONObject entry, String cursor,
			JSONObject retired, JSONArray outcomes) {
		JSONObject delta = SyncJournal.download(graph, root, entry, cursor,
				id -> visibleRetirement(graph.root, root, id, retired));
		JSONObject reply = new JSONObject().put("cursor", SyncJournal.cursor(root, entry)).put("outcomes", outcomes);
		return delta == null ? reply.put("snapshot", snapshot(graph, root, retired)) : reply.put("delta", delta);
	}

	/** Keep receipts from revealing effects on an ancestor or sibling outside the share URL. */
	private static JSONArray scopeEffects(JSONArray effects, Snapshot scope, Set<Item> before,
			String source, JSONObject retired) {
		if (effects == null) return null;
		Set<String> ids = new HashSet<>();
		for (Item item : before) ids.add(item.id());
		for (Item item : visibleItems(scope)) ids.add(item.id());
		JSONArray result = new JSONArray();
		for (int i = 0; i < effects.length(); i++) {
			JSONObject effect = effects.getJSONObject(i);
			String id = effect.getString("itemId");
			if (ids.contains(id) || visibleRetirement(source, scope.root, id, retired)) result.put(effect);
		}
		return result;
	}

	/** Result and effects of one user action. */
	private record Outcome(String status, JSONArray effects) {
		Outcome(String status) {
			this(status, null);
		}
	}

	/** Apply an edit after checking publication scope and the storage grant. */
	private Outcome edit(Snapshot graph, Snapshot scope, Set<String> roots, JSONObject retired,
			JSONObject cleared, Set<String> retiredLinks, SyncEdit action, boolean storageGrant) {
		Item target = action.visibleTarget(scope);
		if (target == null) {
			return new Outcome(visibleRetirement(graph.root, scope.root, action.target(), retired)
					? "removed" : "conflict");
		}
		if (action.kind == SyncEdit.Kind.ADD && (graph.root.equals(action.itemId)
				|| (!scope.root.equals(graph.root) && !visibleItems(scope).contains(graph.items.get(action.itemId))))) {
			return new Outcome("conflict");
		}
		int growth = 0;
		if (action.kind == SyncEdit.Kind.CREATE || action.kind == SyncEdit.Kind.ADD) {
			if (!storageGrant) return new Outcome("forbidden");
			if (!SyncEdit.hasLink(graph, action.linkId) && !retiredLinks.contains(action.linkId)) {
				if (linkCount(graph) >= publicationLimits.links) return new Outcome("forbidden");
				growth = 128;
			}
		}
		if (action.kind == SyncEdit.Kind.CREATE && !graph.items.containsKey(action.itemId)) {
			if (retired.has(action.itemId) || knownOutside(action.itemId, graph.root)) return new Outcome("conflict");
			if (graph.items.size() >= publicationLimits.items || action.name.length() > publicationLimits.nameLength
					|| action.note.length() > publicationLimits.noteLength) return new Outcome("forbidden");
			growth += 512 + Wire.textBytes(action.name) + Wire.textBytes(action.note);
		}
		if (action.kind == SyncEdit.Kind.CONTENT) {
			String current = action.textOf(target);
			String updated = action.mergedText(current);
			if (updated == null) return new Outcome("conflict");
			int limit = action.field.equals("name") ? publicationLimits.nameLength : publicationLimits.noteLength;
			growth = Wire.textBytes(updated) - Wire.textBytes(current);
			if (updated.length() > limit || (!storageGrant && growth > 0)) {
				return new Outcome("forbidden");
			}
		}
		if (growth > 0 && Wire.storedGraph(graph).toString().getBytes(StandardCharsets.UTF_8).length + growth
				> publicationLimits.bytes) return new Outcome("forbidden");

		String version = graph.versions.get(target.id());
		String status = action.apply(scope, retiredLinks);
		if (!status.equals("accepted") || version.equals(graph.versions.get(target.id())) || action.parentId == null) {
			return new Outcome(status);
		}
		JSONArray effects = new JSONArray();
		refreshAfterLinkEdit(graph, reachable(graph, roots, null), cleared, effects, target, action.opId);
		return new Outcome(status, effects);
	}

	/** Update completion of affected visible parents after an explicit link edit. */
	private static void refreshAfterLinkEdit(Snapshot graph, Set<Item> live, JSONObject cleared, JSONArray effects,
			Item parent, String actionId) {
		if (!live.contains(parent) || (parent.removeWhenComplete() && parent.isComplete())) return;
		boolean done = parent.childrenComplete();
		if (done == parent.isComplete()) return;
		Set<String> ids = done ? Collections.singleton(Sharing.inferredCompletionId(actionId, parent.id()))
				: Collections.emptySet();
		setCompletionIds(graph, parent, ids, actionId, cleared, effects);
		for (Item next : parent.parents()) refreshAfterLinkEdit(graph, live, cleared, effects, next, actionId);
	}

	/** Return the items presently reachable through this publication. */
	private static Set<Item> visibleItems(Snapshot graph) {
		Item root = graph.items.get(graph.root);
		return root == null ? Collections.emptySet() : root.reachableItems();
	}

	/** Return the union of items reachable through the registered roots. */
	private static Set<Item> reachable(Snapshot graph, Set<String> roots, Item excluding) {
		Set<Item> visible = new HashSet<>();
		Set<Item> excluded = Collections.singleton(excluding);
		for (String id : roots) {
			Item root = graph.items.get(id);
			if (root != null) visible.addAll(root.reachableExcluding(excluded));
		}
		return visible;
	}

	/** Count attachment IDs, including distinct links to the same item. */
	private static int linkCount(Snapshot graph) {
		int count = 0;
		for (Item parent : graph.items.values()) for (Item child : parent) count += parent.linkIds(child).size();
		return count;
	}

	/** Play one user action against the current graph, recording the resulting effects. */
	private static Outcome play(Snapshot graph, Snapshot scope, Set<String> roots, JSONObject retired,
			JSONObject cleared, Set<String> retiredLinks, Checkoff action) {
		Item item = graph.items.get(action.itemId);
		if (item == null) {
			if (!visibleRetirement(graph.root, scope.root, action.itemId, retired)) return new Outcome("conflict");
			JSONObject tombstone = retired.optJSONObject(action.itemId);
			if (action.completed && tombstone != null && action.opId.equals(tombstone.optString("opId"))
					&& action.itemId.equals(tombstone.optString("actionItemId", action.itemId))) {
				return new Outcome("accepted");
			}
			return new Outcome("removed");
		}
		if (!visibleItems(scope).contains(item)) return new Outcome("conflict");
		Set<String> active = activeIds(graph, item);
		if (action.completed) {
			if (active.contains(action.opId) || wasCleared(cleared, item.id(), action.opId)) {
				return new Outcome("accepted");
			}
			if (item.hasIncompleteKids()) return new Outcome("conflict");
		} else if (item.removeWhenComplete()) {
			return new Outcome("forbidden");
		}

		JSONArray effects = new JSONArray();
		Set<String> result = action.applyTo(active);
		if (!result.equals(active)) {
			boolean wasComplete = item.isComplete();
			setCompletionIds(graph, item, result, action.opId, cleared, effects);
			playParentEffects(graph, roots, retired, cleared, retiredLinks, effects, item, action,
					wasComplete != item.isComplete(), action.completed);
		}
		return new Outcome("accepted", effects);
	}

	/** Apply inferred parent transitions and try any one-shot removals caused by the action. */
	private static void playParentEffects(Snapshot graph, Set<String> roots, JSONObject retired, JSONObject cleared,
			Set<String> retiredLinks, JSONArray effects,
			Item item, Checkoff action, boolean changed, boolean tryRemoval) {
		List<Item> parents = new ArrayList<>();
		for (Item parent : item.parents()) parents.add(parent);
		parents.sort((left, right) -> left.id().compareTo(right.id()));
		if (tryRemoval && item.removeWhenComplete() && item.isComplete()) {
			String status = retireOneShot(graph, roots, retired, retiredLinks, item, parents, action);
			effects.put(new JSONObject().put("type", "oneShotRemoval").put("itemId", item.id()).put("status", status));
			if (status.equals("accepted")) {
				cleared.remove(item.id());
				changed = true;
			}
		}
		if (!changed) return;
		Set<Item> live = reachable(graph, roots, null);
		for (Item parent : parents) {
			if (!live.contains(parent) || (parent.removeWhenComplete() && parent.isComplete())) continue;
			boolean complete = parent.childrenComplete();
			if (complete == parent.isComplete()) continue;
			Set<String> ids = complete
					? Collections.singleton(Sharing.inferredCompletionId(action.opId, parent.id()))
					: Collections.emptySet();
			setCompletionIds(graph, parent, ids, action.opId, cleared, effects);
			playParentEffects(graph, roots, retired, cleared, retiredLinks, effects, parent, action, true, complete);
		}
	}

	/** Return the active completion IDs for an item in the current graph. */
	private static Set<String> activeIds(Snapshot graph, Item item) {
		return item.completionIds(graph.versions.get(item.id()));
	}

	/** Save the new IDs, their cleared predecessors, and the effect on the item. */
	private static void setCompletionIds(Snapshot graph, Item item, Set<String> ids, String actionId,
			JSONObject cleared, JSONArray effects) {
		Set<String> previous = activeIds(graph, item);
		Set<String> added = new TreeSet<>(ids);
		added.removeAll(previous);
		Set<String> removed = new TreeSet<>(previous);
		removed.removeAll(ids);
		item.applyCompletionIds(ids);
		graph.versions.put(item.id(), actionId);
		recordCleared(cleared, item.id(), removed);
		effects.put(new JSONObject().put("type", "completionChanged").put("itemId", item.id())
				.put("addedCompletionIds", new JSONArray(added)).put("clearedCompletionIds", new JSONArray(removed)));
	}

	/** Retain IDs that were active so their old completion actions cannot revive them. */
	private static void recordCleared(JSONObject cleared, String itemId, Set<String> ids) {
		if (ids.isEmpty()) return;
		JSONObject known = cleared.optJSONObject(itemId);
		if (known == null) {
			known = new JSONObject();
			cleared.put(itemId, known);
		}
		for (String id : ids) known.put(id, true);
	}

	/** Check for a completion ID that was cleared earlier. */
	private static boolean wasCleared(JSONObject cleared, String itemId, String completionId) {
		JSONObject known = cleared.optJSONObject(itemId);
		return known != null && known.has(completionId);
	}

	/** Retire a completed one-shot only if every child remains reachable. */
	private static String retireOneShot(Snapshot graph, Set<String> roots, JSONObject retired, Set<String> retiredLinks,
			Item item, List<Item> parents, Checkoff action) {
		Set<Item> reachable = reachable(graph, roots, item);
		List<Item> children = new ArrayList<>();
		for (Item child : item) {
			if (!reachable.contains(child)) return "wouldOrphan";
			children.add(child);
		}
		JSONArray visibleRoots = new JSONArray();
		for (String id : roots) {
			if (visibleItems(new Snapshot(id, graph.items, graph.versions)).contains(item)) visibleRoots.put(id);
		}
		for (Item parent : parents) {
			retiredLinks.addAll(parent.linkIds(item));
			parent.detachKid(item);
		}
		for (Item child : children) {
			retiredLinks.addAll(item.linkIds(child));
			item.detachKid(child);
		}
		graph.items.remove(item.id());
		graph.versions.remove(item.id());
		retired.put(item.id(), new JSONObject().put("opId", action.opId).put("actionItemId", action.itemId)
				.put("roots", visibleRoots));
		return "accepted";
	}

	/** Enforce storage limits and initial completion versions for a new publication. */
	private void validatePublication(Snapshot graph) throws RequestFailure {
		int links = 0;
		for (Item item : graph.items.values()) {
			for (Item child : item) links += item.linkIds(child).size();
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

	/** Install a publication under the server lock, after an atomic save when using a file. */
	private void commit(String id, JSONObject entry) throws IOException {
		if (file == null) {
			publications.put(id, entry);
			return;
		}
		JSONObject next = new JSONObject(publications.toString()).put(id, entry);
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
