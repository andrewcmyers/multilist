package edu.cornell.cs.multilist.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.server.PublicationStore.View;
import edu.cornell.cs.multilist.sharing.Wire;
import edu.cornell.cs.multilist.sharing.WireJson.ItemStore;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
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

/**
 * A single-process authoritative server for shared checklists. It keeps one global graph of
 * items. An item's ID is the capability to read and edit the item and everything reachable from
 * it: a request names an item in its URL and works on what that item reaches.
 */
public final class SharingServer {
	private static final String ROOT_PATH = "/multilist/";
	private static final int MAX_BODY = 512 * 1024;
	private static final Limits STANDARD_LIMITS = new Limits(MAX_BODY, 500, 3000, 500, 10_000, 20_000, 60_000);
	private static final Limits DEBUG_LIMITS = new Limits(2 * 1024 * 1024, 2000, 12_000, 2000, 40_000, 80_000, 240_000);
	private static final int MAX_BATCH = 64;
	private static final int MAX_RECEIPTS = 2048;
	private static final int MAX_OPERATIONS_PER_MINUTE = 240;
	private final PublicationStore store;
	private final byte[] credential;
	private final boolean localDebug;
	private final Limits limits;

	/** Start the server on loopback behind an optional HTTPS reverse proxy. */
	public static void main(String[] args) throws IOException, SQLException {
		boolean localDebug = args.length == 2 && args[1].equals("--local-debug");
		if (args.length != 1 && !localDebug) {
			throw new IllegalArgumentException("Usage: SharingServer CONFIG_FILE [--local-debug]");
		}
		ServerConfig config = ServerConfig.load(Path.of(args[0]));
		// Local debugging needs no publishing key: every client may publish and edit.
		String token = localDebug ? null : config.secret("publishing.key.file");
		if (token != null && token.length() < 32) {
			throw new IllegalArgumentException("The publishing key must have at least 32 random characters.");
		}
		PublicationStore store = switch (config.required("storage")) {
			case "mysql" -> MySqlPublicationStore.fromConfig(config);
			case "memory" -> new LocalPublicationStore(null);
			case "file" -> new LocalPublicationStore(config.path("state.file"));
			default -> throw new IllegalArgumentException("storage must be file, memory, or mysql.");
		};
		SharingServer state = new SharingServer(store, token, localDebug);
		System.setProperty("sun.net.httpserver.maxReqTime", "10");
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", config.port()), 16);
		server.createContext("/", state::handle);
		server.setExecutor(Executors.newFixedThreadPool(4));
		server.start();
		System.out.println("MultiList sharing server listening on " + server.getAddress());
		if (localDebug) System.out.println("Local debug: no publishing key is required. Do not expose this server.");
	}

	/**
	 * Storage limits: for one checklist, meaning everything one item reaches, the stored bytes,
	 * items, links, and name and note lengths; and for the whole server, the items and links.
	 */
	private record Limits(int bytes, int items, int links, int nameLength, int noteLength,
			int serverItems, int serverLinks) {}

	/** Serve checklists using the selected transaction store. */
	private SharingServer(PublicationStore store, String token, boolean localDebug) {
		this.store = store;
		credential = token == null ? null : ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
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
			if (!requestPath.startsWith(ROOT_PATH)) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			try {
				String[] path = requestPath.substring(ROOT_PATH.length()).split("/", -1);
				String id = Wire.id(path[0]);
				String auth = exchange.getRequestHeaders().getFirst("Authorization");
				if (path.length == 1 && method.equals("PUT")) {
					if (!authorized(auth)) {
						send(exchange, 403, new JSONObject());
					} else {
						JSONObject payload = read(exchange, limits.bytes);
						String[] published = new String[1];
						JSONObject reply = store.transact(true, view -> {
							published[0] = null;
							return publish(view, id, payload, published);
						});
						// Report only after the transaction commits, since a store may retry it.
						if (published[0] != null) {
							System.out.println(Instant.now().truncatedTo(ChronoUnit.SECONDS) + " " + published[0]);
						}
						send(exchange, 200, reply);
					}
				} else if (path.length == 1 && method.equals("GET")) {
					send(exchange, 200, transact(false, view -> fetch(view, id)));
				} else if (path.length == 2 && path[1].equals("sync") && method.equals("POST")) {
					JSONObject body = read(exchange, MAX_BODY);
					String cursor = body.has("cursor") ? Wire.id(body.getString("cursor")) : null;
					if (body.length() != (cursor == null ? 1 : 2)) throw new RequestFailure(400);
					JSONArray batch = body.getJSONArray("operations");
					boolean grant = authorized(auth);
					send(exchange, 200, transact(!batch.isEmpty(), view -> sync(view, id, batch, cursor, grant)));
				} else {
					send(exchange, 404, new JSONObject());
				}
			} catch (RequestFailure e) {
				String detail = e.getMessage();
				if (localDebug && detail != null) System.out.println(detail);
				send(exchange, e.status, new JSONObject().put("message", detail));
			} catch (JSONException e) {
				send(exchange, 400, new JSONObject());
			} catch (SQLException e) {
				System.err.println("MySQL request failed (" + e.getSQLState() + "/" + e.getErrorCode() + ")");
				send(exchange, 503, new JSONObject().put("message", "Sharing storage is temporarily unavailable."));
			}
		}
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

	/** Compare a provided bearer credential against the configured one. Without one, everything is authorized. */
	private boolean authorized(String header) {
		if (credential == null) return localDebug;
		return header != null && MessageDigest.isEqual(credential, header.getBytes(StandardCharsets.UTF_8));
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

	/** The server's state within one transaction, decoded for changing. */
	private static final class State {
		final JSONObject loaded;
		final ItemStore world;
		final JSONObject entryPoints;
		final JSONObject retired;
		final JSONObject cleared;
		final Set<String> retiredLinks = new HashSet<>();
		boolean changed;

		State(JSONObject loaded) {
			this.loaded = loaded;
			world = Wire.itemStore(loaded.getJSONObject("graph"));
			entryPoints = copy(loaded.optJSONObject("entryPoints"));
			retired = copy(loaded.optJSONObject("retired"));
			cleared = copy(loaded.optJSONObject("completionClears"));
			JSONArray links = loaded.optJSONArray("retiredLinks");
			if (links != null) for (int i = 0; i < links.length(); i++) retiredLinks.add(links.getString(i));
		}

		private static JSONObject copy(JSONObject value) {
			return value == null ? new JSONObject() : new JSONObject(value.toString());
		}

		/** Return the graph as seen through the item root. */
		Snapshot scope(String root) {
			return new Snapshot(root, world.items, world.versions);
		}

		/** Return whether the item id is retired and was visible through the entry point root. */
		boolean visibleRetirement(String root, String id) {
			JSONObject marker = retired.optJSONObject(id);
			JSONArray roots = marker == null ? null : marker.optJSONArray("roots");
			if (roots == null) return false;
			for (int i = 0; i < roots.length(); i++) if (root.equals(roots.getString(i))) return true;
			return false;
		}

		/** Return whether a request may name the item id in its URL: a live item, or a retirement it saw. */
		boolean addressable(String id) {
			return world.items.containsKey(id) || visibleRetirement(id, id);
		}

		/** Record id as an entry point if it is not one yet. */
		void enter(String id) {
			if (entryPoints.has(id)) return;
			entryPoints.put(id, new JSONObject().put("since", System.currentTimeMillis())
					.put("rateMinute", -1).put("usedOperations", 0));
			changed = true;
		}

		/** Return the live items reachable from any entry point, except through the item excluding. */
		Set<Item> reachable(Item excluding) {
			Set<Item> visible = new HashSet<>();
			Set<Item> excluded = Collections.singleton(excluding);
			for (String id : entryPoints.keySet()) {
				Item root = world.items.get(id);
				if (root != null) visible.addAll(root.reachableExcluding(excluded));
			}
			return visible;
		}

		/** Return the snapshot of what root reaches, with the retirements it saw. */
		JSONObject snapshot(String root) {
			Set<String> notices = new TreeSet<>();
			for (String id : retired.keySet()) if (visibleRetirement(root, id)) notices.add(id);
			return Wire.snapshot(new Snapshot(root, world.items, world.versions, notices));
		}

		/** Return the state to save, with the receipts receipts. */
		JSONObject saved(JSONArray receipts) {
			JSONObject next = new JSONObject().put("graph", Wire.itemStore(world)).put("entryPoints", entryPoints)
					.put("retired", retired).put("completionClears", cleared)
					.put("retiredLinks", new JSONArray(new TreeSet<>(retiredLinks))).put("receipts", receipts);
			SyncJournal.advance(loaded, next, next.getJSONObject("graph"), retired);
			return next;
		}
	}

	/** Return the snapshot of what the item id reaches, recording id as an entry point. */
	private static JSONObject fetch(View view, String id) throws SQLException, RequestFailure {
		JSONObject loaded = view.load();
		State state = new State(loaded);
		if (!state.addressable(id)) throw new RequestFailure(404);
		state.enter(id);
		if (state.changed) {
			if (!view.writes()) return null;
			view.update(loaded, state.saved(loaded.getJSONArray("receipts")));
		}
		return state.snapshot(id);
	}

	/**
	 * Store the checklist in payload, rooted at the new item id, and return its snapshot. Child
	 * links in payload may name items the server already has, whose records it ignores. If id
	 * already exists, store nothing and return its snapshot. When a checklist is stored, set
	 * report[0] to a line describing it.
	 */
	private JSONObject publish(View view, String id, JSONObject payload, String[] report)
			throws SQLException, RequestFailure {
		JSONObject loaded = view.load();
		State state = new State(loaded);
		if (state.addressable(id)) {
			state.enter(id);
			if (state.changed) view.update(loaded, state.saved(loaded.getJSONArray("receipts")));
			return state.snapshot(id);
		}
		if (state.retired.has(id)) throw new RequestFailure(409);
		if (payload.isEmpty()) throw new RequestFailure(404);
		int count = payload.getJSONArray("items").length();
		if (count > limits.items) {
			throw new RequestFailure(413, "This checklist contains " + count + " items. The server allows "
					+ limits.items + " per checklist.");
		}
		Snapshot body = Wire.snapshot(payload);
		if (!id.equals(body.root) || body.items.isEmpty()) throw new RequestFailure(400);

		// Keep the new items and link them to the stored instances of the items they reference.
		Map<String, Item> added = new LinkedHashMap<>();
		for (Item item : body.items.values()) {
			if (state.world.items.containsKey(item.id())) continue;
			if (state.retired.has(item.id())) throw new RequestFailure(409);
			added.put(item.id(), item);
		}
		validatePublication(body, added);
		Set<String> knownLinks = linkIds(state.world.items.values());
		knownLinks.addAll(state.retiredLinks);
		Map<Item, List<Map.Entry<String, String>>> links = new LinkedHashMap<>();
		for (Item item : added.values()) {
			List<Map.Entry<String, String>> children = new ArrayList<>();
			for (Item child : item.orderedKids()) {
				for (String link : item.linkIds(child)) {
					if (!knownLinks.add(link)) throw new RequestFailure(409);
					children.add(Map.entry(link, child.id()));
				}
			}
			links.put(item, children);
		}
		for (Item item : added.values()) for (Item child : new ArrayList<Item>(toList(item.orderedKids()))) item.detachKid(child);
		for (Map.Entry<Item, List<Map.Entry<String, String>>> entry : links.entrySet()) {
			for (Map.Entry<String, String> link : entry.getValue()) {
				Item child = added.containsKey(link.getValue()) ? added.get(link.getValue())
						: state.world.items.get(link.getValue());
				entry.getKey().addSharedKid(child, link.getKey());
			}
		}
		if (!added.get(id).reachableItems().containsAll(added.values())) {
			throw new RequestFailure(409, "Sync the shared checklists in this checklist before publishing it.");
		}
		for (Item item : added.values()) {
			state.world.items.put(item.id(), item);
			state.world.versions.put(item.id(), item.id());
		}
		if (state.world.items.size() > limits.serverItems || linkCount(state.world.items.values()) > limits.serverLinks) {
			throw new RequestFailure(413, "The server has no room for this checklist.");
		}
		checkChecklist(state.scope(id));
		state.enter(id);
		view.update(loaded, state.saved(loaded.getJSONArray("receipts")));
		int reachable = state.world.items.get(id).reachableItems().size();
		report[0] = "Published " + id + " " + quoted(added.get(id).name()) + " with " + reachable
				+ (reachable == 1 ? " item" : " items") + (reachable == added.size() ? "." : ", " + added.size() + " new.");
		return state.snapshot(id);
	}

	/** Throw RequestFailure if the checklist that scope's root reaches exceeds the per-checklist limits. */
	private void checkChecklist(Snapshot scope) throws RequestFailure {
		Set<Item> items = scope.items.get(scope.root).reachableItems();
		if (items.size() > limits.items) {
			throw new RequestFailure(413, "The checklist would have " + items.size() + " items. The server allows "
					+ limits.items + " per checklist.");
		}
		if (linkCount(items) > limits.links) {
			throw new RequestFailure(413, "The checklist exceeds the server's " + limits.links + "-link limit.");
		}
		if (checklistBytes(scope) > limits.bytes) {
			throw new RequestFailure(413, "The checklist exceeds the server's " + limits.bytes + "-byte limit.");
		}
	}

	/** Return the size of the records of the checklist that scope's root reaches. */
	private static int checklistBytes(Snapshot scope) {
		return Wire.snapshot(scope).toString().getBytes(StandardCharsets.UTF_8).length;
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

	private JSONObject sync(View view, String root, JSONArray batch, String cursor, boolean storageGrant)
			throws SQLException, RequestFailure {
		JSONObject loaded = view.load();
		State state = new State(loaded);
		if (!state.addressable(root)) throw new RequestFailure(404);
		state.enter(root);
		if (batch.length() > MAX_BATCH) {
			throw new RequestFailure(413, "The server allows " + MAX_BATCH + " operations per sync request.");
		}
		if (batch.length() == 0) {
			if (!state.changed) return syncReply(state, root, loaded, cursor, new JSONArray());
			if (!view.writes()) return null;
			JSONObject next = state.saved(loaded.getJSONArray("receipts"));
			view.update(loaded, next);
			return syncReply(state, root, next, cursor, new JSONArray());
		}
		Map<String, JSONObject> receipts = new LinkedHashMap<>();
		JSONArray prior = loaded.getJSONArray("receipts");
		for (int i = 0; i < prior.length(); i++) {
			JSONObject receipt = prior.getJSONObject(i);
			receipts.put(receipt.getString("opId"), receipt);
		}
		List<Action> operations = new ArrayList<>();
		for (int i = 0; i < batch.length(); i++) operations.add(Wire.action(batch.getJSONObject(i)));
		int newOperations = 0;
		for (Action operation : operations) if (!receipts.containsKey(operation.opId())) newOperations++;
		JSONObject entryPoint = state.entryPoints.getJSONObject(root);
		long minute = System.currentTimeMillis() / 60000;
		int used = minute == entryPoint.optLong("rateMinute", -1) ? entryPoint.optInt("usedOperations") : 0;
		if (used + newOperations > MAX_OPERATIONS_PER_MINUTE) throw new RequestFailure(429);

		Snapshot scope = state.scope(root);
		JSONArray outcomes = new JSONArray();
		for (Action operation : operations) {
			JSONObject receipt = receipts.get(operation.opId());
			JSONObject request = Wire.operation(operation);
			String status;
			JSONArray effects = null;
			Set<Item> visible = visibleItems(scope);
			if (receipt != null) {
				boolean sameRoot = root.equals(receipt.getString("root"));
				String target = operation instanceof Checkoff ? ((Checkoff) operation).itemId
						: ((SyncEdit) operation).target();
				boolean inScope = sameRoot || visible.contains(state.world.items.get(target))
						|| state.visibleRetirement(root, target);
				boolean matches = inScope && request.similar(receipt.optJSONObject("operation"));
				status = matches ? receipt.getString("status") : "conflict";
				if (matches) {
					effects = receipt.optJSONArray("effects");
					if (!sameRoot) effects = scopeEffects(effects, scope, visible, state);
				}
			} else {
				Outcome outcome = operation instanceof Checkoff
						? play(state, scope, (Checkoff) operation)
						: edit(state, scope, (SyncEdit) operation, storageGrant);
				status = outcome.status;
				effects = scopeEffects(outcome.effects, scope, visible, state);
				receipts.put(operation.opId(), new JSONObject().put("opId", operation.opId()).put("root", root)
						.put("operation", request).put("status", status).put("effects", effects));
			}
			outcomes.put(new JSONObject().put("opId", operation.opId()).put("status", status)
					.put("effects", effects));
		}
		while (receipts.size() > MAX_RECEIPTS) receipts.remove(receipts.keySet().iterator().next());
		JSONObject entry = loaded;
		if (newOperations != 0 || state.changed) {
			entryPoint.put("rateMinute", minute).put("usedOperations", used + newOperations);
			entry = state.saved(new JSONArray(receipts.values()));
			view.update(loaded, entry);
		}
		return syncReply(state, root, entry, cursor, outcomes);
	}

	/** Return a consistent projection of the committed state through the requested root. */
	private static JSONObject syncReply(State state, String root, JSONObject entry, String cursor, JSONArray outcomes) {
		JSONObject delta = SyncJournal.download(state.scope(root), root, entry, cursor,
				id -> state.visibleRetirement(root, id));
		JSONObject reply = new JSONObject().put("cursor", SyncJournal.cursor(root, entry)).put("outcomes", outcomes);
		return delta == null ? reply.put("snapshot", state.snapshot(root)) : reply.put("delta", delta);
	}

	/** Keep receipts from revealing effects on items that the request's root does not reach. */
	private static JSONArray scopeEffects(JSONArray effects, Snapshot scope, Set<Item> before, State state) {
		if (effects == null) return null;
		Set<String> ids = new HashSet<>();
		for (Item item : before) ids.add(item.id());
		for (Item item : visibleItems(scope)) ids.add(item.id());
		JSONArray result = new JSONArray();
		for (int i = 0; i < effects.length(); i++) {
			JSONObject effect = effects.getJSONObject(i);
			String id = effect.getString("itemId");
			if (ids.contains(id) || state.visibleRetirement(scope.root, id)) result.put(effect);
		}
		return result;
	}

	/** Result and effects of one user action. */
	private record Outcome(String status, JSONArray effects) {
		Outcome(String status) {
			this(status, null);
		}
	}

	/** Apply an edit after checking that the request's root reaches its target, and the storage grant and limits. */
	private Outcome edit(State state, Snapshot scope, SyncEdit action, boolean storageGrant) {
		Item target = action.visibleTarget(scope);
		if (target == null) {
			return new Outcome(state.visibleRetirement(scope.root, action.target()) ? "removed" : "conflict");
		}
		if (action.kind == SyncEdit.Kind.ADD && !state.world.items.containsKey(action.itemId)) {
			return new Outcome("conflict");
		}
		int growth = 0;
		boolean newLink = false;
		if (action.kind == SyncEdit.Kind.CREATE || action.kind == SyncEdit.Kind.ADD) {
			if (!storageGrant) return new Outcome("forbidden");
			newLink = !SyncEdit.hasLink(scope, action.linkId) && !state.retiredLinks.contains(action.linkId);
			if (newLink) growth = 128;
		}
		boolean newItem = action.kind == SyncEdit.Kind.CREATE && !state.world.items.containsKey(action.itemId);
		if (newItem) {
			if (state.retired.has(action.itemId)) return new Outcome("conflict");
			if (action.name.length() > limits.nameLength || action.note.length() > limits.noteLength
					|| state.world.items.size() >= limits.serverItems) return new Outcome("forbidden");
			growth += 512 + Wire.textBytes(action.name) + Wire.textBytes(action.note);
		}
		if (newLink && linkCount(state.world.items.values()) >= limits.serverLinks) return new Outcome("forbidden");
		if (action.kind == SyncEdit.Kind.CONTENT) {
			String current = action.textOf(target);
			String updated = action.mergedText(current);
			if (updated == null) return new Outcome("conflict");
			int limit = action.field.equals("name") ? limits.nameLength : limits.noteLength;
			growth = Wire.textBytes(updated) - Wire.textBytes(current);
			if (updated.length() > limit || (!storageGrant && growth > 0)) {
				return new Outcome("forbidden");
			}
		}
		if (growth > 0) {
			Set<Item> checklist = scope.items.get(scope.root).reachableItems();
			Item added = action.kind == SyncEdit.Kind.ADD ? state.world.items.get(action.itemId) : null;
			Set<Item> after = new HashSet<>(checklist);
			if (added != null) after.addAll(added.reachableItems());
			if (newItem && checklist.size() >= limits.items) return new Outcome("forbidden");
			if (added != null && after.size() > limits.items) return new Outcome("forbidden");
			if (newLink && linkCount(after) >= limits.links) return new Outcome("forbidden");
			if (checklistBytes(scope) + growth > limits.bytes) return new Outcome("forbidden");
		}

		String version = state.world.versions.get(target.id());
		String status = action.apply(scope, state.retiredLinks);
		if (!status.equals("accepted") || version.equals(state.world.versions.get(target.id())) || action.parentId == null) {
			return new Outcome(status);
		}
		JSONArray effects = new JSONArray();
		refreshAfterLinkEdit(state, state.reachable(null), effects, target, action.opId);
		return new Outcome(status, effects);
	}

	/** Update completion of affected visible parents after an explicit link edit. */
	private static void refreshAfterLinkEdit(State state, Set<Item> live, JSONArray effects, Item parent, String actionId) {
		if (!live.contains(parent) || (parent.removeWhenComplete() && parent.isComplete())) return;
		boolean done = parent.childrenComplete();
		if (done == parent.isComplete()) return;
		Set<String> ids = done ? Collections.singleton(Sharing.inferredCompletionId(actionId, parent.id()))
				: Collections.emptySet();
		setCompletionIds(state, parent, ids, actionId, effects);
		for (Item next : parent.parents()) refreshAfterLinkEdit(state, live, effects, next, actionId);
	}

	/** Return the items presently reachable through the scope's root. */
	private static Set<Item> visibleItems(Snapshot scope) {
		Item root = scope.items.get(scope.root);
		return root == null ? Collections.emptySet() : root.reachableItems();
	}

	/** Return the IDs of the links from items. */
	private static Set<String> linkIds(Iterable<Item> items) {
		Set<String> ids = new HashSet<>();
		for (Item parent : items) for (Item child : parent) ids.addAll(parent.linkIds(child));
		return ids;
	}

	/** Count the links from items, including distinct links to the same child. */
	private static int linkCount(Iterable<Item> items) {
		int count = 0;
		for (Item parent : items) for (Item child : parent) count += parent.linkIds(child).size();
		return count;
	}

	/** Play one user action against the current graph, recording the resulting effects. */
	private static Outcome play(State state, Snapshot scope, Checkoff action) {
		Item item = state.world.items.get(action.itemId);
		if (item == null) {
			if (!state.visibleRetirement(scope.root, action.itemId)) return new Outcome("conflict");
			JSONObject tombstone = state.retired.optJSONObject(action.itemId);
			if (action.completed && tombstone != null && action.opId.equals(tombstone.optString("opId"))
					&& action.itemId.equals(tombstone.optString("actionItemId", action.itemId))) {
				return new Outcome("accepted");
			}
			return new Outcome("removed");
		}
		if (!visibleItems(scope).contains(item)) return new Outcome("conflict");
		Set<String> active = activeIds(state, item);
		if (action.completed) {
			if (active.contains(action.opId) || wasCleared(state.cleared, item.id(), action.opId)) {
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
			setCompletionIds(state, item, result, action.opId, effects);
			playParentEffects(state, effects, item, action, wasComplete != item.isComplete(), action.completed);
		}
		return new Outcome("accepted", effects);
	}

	/** Apply inferred parent transitions and try any one-shot removals caused by the action. */
	private static void playParentEffects(State state, JSONArray effects, Item item, Checkoff action,
			boolean changed, boolean tryRemoval) {
		List<Item> parents = new ArrayList<>();
		for (Item parent : item.parents()) parents.add(parent);
		parents.sort((left, right) -> left.id().compareTo(right.id()));
		if (tryRemoval && item.removeWhenComplete() && item.isComplete()) {
			String status = retireOneShot(state, item, parents, action);
			effects.put(new JSONObject().put("type", "oneShotRemoval").put("itemId", item.id()).put("status", status));
			if (status.equals("accepted")) {
				state.cleared.remove(item.id());
				changed = true;
			}
		}
		if (!changed) return;
		Set<Item> live = state.reachable(null);
		for (Item parent : parents) {
			if (!live.contains(parent) || (parent.removeWhenComplete() && parent.isComplete())) continue;
			boolean complete = parent.childrenComplete();
			if (complete == parent.isComplete()) continue;
			Set<String> ids = complete
					? Collections.singleton(Sharing.inferredCompletionId(action.opId, parent.id()))
					: Collections.emptySet();
			setCompletionIds(state, parent, ids, action.opId, effects);
			playParentEffects(state, effects, parent, action, true, complete);
		}
	}

	/** Return the active completion IDs for an item in the current graph. */
	private static Set<String> activeIds(State state, Item item) {
		return item.completionIds(state.world.versions.get(item.id()));
	}

	/** Save the new IDs, their cleared predecessors, and the effect on the item. */
	private static void setCompletionIds(State state, Item item, Set<String> ids, String actionId, JSONArray effects) {
		Set<String> previous = activeIds(state, item);
		Set<String> added = new TreeSet<>(ids);
		added.removeAll(previous);
		Set<String> removed = new TreeSet<>(previous);
		removed.removeAll(ids);
		item.applyCompletionIds(ids);
		state.world.versions.put(item.id(), actionId);
		recordCleared(state.cleared, item.id(), removed);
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

	/** Retire a completed one-shot only if every child remains reachable from some entry point. */
	private static String retireOneShot(State state, Item item, List<Item> parents, Checkoff action) {
		Set<Item> reachable = state.reachable(item);
		List<Item> children = new ArrayList<>();
		for (Item child : item) {
			if (!reachable.contains(child)) return "wouldOrphan";
			children.add(child);
		}
		JSONArray visibleRoots = new JSONArray();
		for (String id : new TreeSet<>(state.entryPoints.keySet())) {
			if (visibleItems(state.scope(id)).contains(item)) visibleRoots.put(id);
		}
		for (Item parent : parents) {
			state.retiredLinks.addAll(parent.linkIds(item));
			parent.detachKid(item);
		}
		for (Item child : children) {
			state.retiredLinks.addAll(item.linkIds(child));
			item.detachKid(child);
		}
		state.world.items.remove(item.id());
		state.world.versions.remove(item.id());
		state.retired.put(item.id(), new JSONObject().put("opId", action.opId).put("actionItemId", action.itemId)
				.put("roots", visibleRoots));
		return "accepted";
	}

	/** Enforce text limits and initial completion versions for the new items of a publication. */
	private void validatePublication(Snapshot graph, Map<String, Item> added) throws RequestFailure {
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

	static final class RequestFailure extends Exception {
		final int status;
		RequestFailure(int status) { this.status = status; }
		RequestFailure(int status, String message) {
			super(message);
			this.status = status;
		}
	}
}
