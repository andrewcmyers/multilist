package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import edu.cornell.cs.multilist.server.AccountStore.Reset;
import edu.cornell.cs.multilist.server.AccountStore.Signup;
import edu.cornell.cs.multilist.server.AccountStore.User;
import edu.cornell.cs.multilist.server.StoreRows.Changes;
import edu.cornell.cs.multilist.server.StoreRows.CompletionRow;
import edu.cornell.cs.multilist.server.StoreRows.EntryRow;
import edu.cornell.cs.multilist.server.StoreRows.ItemRow;
import edu.cornell.cs.multilist.server.StoreRows.LinkRow;
import edu.cornell.cs.multilist.server.StoreRows.Receipt;
import edu.cornell.cs.multilist.server.StoreRows.VisibilityRow;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The prototype store: the rows in memory, optionally saved in an atomically replaced JSON file.
 * Transactions run one at a time.
 */
final class LocalPublicationStore implements PublicationStore {
	private static final String FORMAT = "multilist-store-1";
	private static final int MAX_RECEIPTS = 2048;
	private final Path file;
	private String storeId;
	private long lastStamp;
	/** The last stamp saved with the rows, which is at least that of every committed change. */
	private long savedStamp;
	private final Map<Id, ItemRow> items = new LinkedHashMap<>();
	private final Map<Id, LinkRow> links = new LinkedHashMap<>();
	private final Map<Id, Set<Id>> linksByParent = new HashMap<>(), linksByChild = new HashMap<>();
	private final Map<Id, Map<Id, Boolean>> completions = new TreeMap<>();
	private final Set<Id> retiredLinks = new TreeSet<>();
	private final Map<Id, EntryRow> entryPoints = new TreeMap<>();
	private final Map<Id, Set<Id>> visibility = new TreeMap<>();
	private final LinkedHashMap<Id, Receipt> receipts = new LinkedHashMap<>();
	/** The users by ID and the IDs by email address, the sign-ups by email address, and the sessions by token hash. */
	private final Map<Id, User> users = new LinkedHashMap<>();
	private final Map<String, Id> userIds = new HashMap<>();
	private final Map<String, Signup> signups = new TreeMap<>();
	private final Map<String, Session> sessions = new TreeMap<>();
	/** The pairing codes, by hash: the user and when the code expires. Kept only in memory, since they last minutes. */
	private final Map<String, Pairing> pairings = new HashMap<>();

	private record Pairing(Id user, long expires) {}
	/** The password resets by email address. Kept only in memory, since a code lasts an hour and can be asked for again. */
	private final Map<String, Reset> resets = new HashMap<>();
	/** The lists under each user's Shared item, by user ID, in the order they were shared or added. */
	private final Map<Id, LinkedHashSet<Id>> sharedLists = new HashMap<>();
	/** The space each user's live items and links use, by user ID. */
	private final Map<Id, Long> usage = new HashMap<>();

	/** A session: its user, and when it started and was last used. */
	private record Session(Id user, long created, long used) {}

	/** Sessions record a use only after this long, so that not every request saves the file. */
	private static final long USE_GRANULARITY = 24 * 60 * 60 * 1000L;

	/**
	 * Open the file, or start empty if file is null or absent. Throws IOException if the file is not
	 * a store in this server's format.
	 */
	LocalPublicationStore(Path file) throws IOException {
		this.file = file == null ? null : file.toAbsolutePath();
		if (this.file == null || !Files.exists(this.file)) {
			if (this.file != null) Files.createDirectories(this.file.getParent());
			storeId = Id.random().toString();
			return;
		}
		load();
	}

	@Override
	public synchronized JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		LocalView view = new LocalView(write, write ? ++lastStamp : 0);
		JSONObject response = request.apply(view);
		if (view.changes != null) {
			apply(view.changes);
			try {
				save();
			} catch (IOException | RuntimeException e) {
				if (file != null) load();
				throw e;
			}
			savedStamp = lastStamp;
		}
		return response;
	}

	/**
	 * Return the last saved stamp. Transactions run one at a time, so every stamp up to it has
	 * committed, and a restarted store does not reuse it.
	 */
	@Override public synchronized long watermark() { return savedStamp; }

	@Override
	public synchronized long[] totals() {
		long live = 0;
		for (ItemRow row : items.values()) if (!row.retired()) live++;
		return new long[] {live, links.size()};
	}

	@Override public String storeId() { return storeId; }

	@Override
	public synchronized User userByEmail(String email) {
		Id id = userIds.get(email);
		return id == null ? null : users.get(id);
	}

	@Override public synchronized User userById(Id id) { return users.get(id); }

	@Override
	public synchronized boolean addUser(User user) throws IOException {
		if (userIds.containsKey(user.email())) return false;
		users.put(user.id(), user);
		userIds.put(user.email(), user.id());
		saveAccounts();
		return true;
	}

	@Override
	public synchronized boolean setQuota(String email, long quota) throws IOException {
		User user = userByEmail(email);
		if (user == null) return false;
		users.put(user.id(), new User(user.id(), user.email(), user.passwordHash(), quota, user.admin(), user.created()));
		saveAccounts();
		return true;
	}

	@Override public synchronized Signup signup(String email) { return signups.get(email); }

	@Override
	public synchronized void putSignup(Signup signup) throws IOException {
		signups.put(signup.email(), signup);
		saveAccounts();
	}

	@Override
	public synchronized void removeSignup(String email) throws IOException {
		if (signups.remove(email) != null) saveAccounts();
	}

	@Override public synchronized Reset reset(String email) { return resets.get(email); }

	@Override public synchronized void putReset(Reset reset) { resets.put(reset.email(), reset); }

	@Override public synchronized void removeReset(String email) { resets.remove(email); }

	@Override
	public synchronized boolean setPassword(Id userId, String passwordHash, boolean signOut) throws IOException {
		User user = users.get(userId);
		if (user == null) return false;
		users.put(userId, new User(userId, user.email(), passwordHash, user.quota(), user.admin(), user.created()));
		if (signOut) {
			sessions.values().removeIf(session -> session.user().equals(userId));
			pairings.values().removeIf(pairing -> pairing.user().equals(userId));
			resets.remove(user.email());
		}
		saveAccounts();
		return true;
	}

	@Override
	public synchronized void addSession(String tokenHash, Id userId, long now) throws IOException {
		sessions.put(tokenHash, new Session(userId, now, now));
		saveAccounts();
	}

	@Override
	public synchronized User sessionUser(String tokenHash, long now, long notUsedSince) throws IOException {
		Session session = sessions.get(tokenHash);
		if (session == null) return null;
		if (session.used() < notUsedSince || !users.containsKey(session.user())) {
			sessions.remove(tokenHash);
			saveAccounts();
			return null;
		}
		if (now - session.used() >= USE_GRANULARITY) {
			sessions.put(tokenHash, new Session(session.user(), session.created(), now));
			saveAccounts();
		}
		return users.get(session.user());
	}

	@Override
	public synchronized void addPairing(String codeHash, Id userId, long expires) {
		pairings.put(codeHash, new Pairing(userId, expires));
	}

	@Override
	public synchronized Id takePairing(String codeHash, long now) {
		pairings.values().removeIf(pairing -> pairing.expires() < now);
		Pairing pairing = pairings.remove(codeHash);
		return pairing == null ? null : pairing.user();
	}

	@Override
	public synchronized void removeSession(String tokenHash) throws IOException {
		if (sessions.remove(tokenHash) != null) saveAccounts();
	}

	@Override public synchronized long usage(Id userId) { return usage.getOrDefault(userId, 0L); }

	@Override
	public synchronized List<Id> sharedLists(Id userId) {
		return new ArrayList<>(sharedLists.getOrDefault(userId, new LinkedHashSet<>()));
	}

	@Override
	public synchronized void addSharedList(Id userId, Id itemId, long now) throws IOException {
		if (users.containsKey(userId) && sharedLists.computeIfAbsent(userId, user -> new LinkedHashSet<>()).add(itemId)) {
			saveAccounts();
		}
	}

	@Override
	public synchronized void removeSharedLists(Id userId, Collection<Id> itemIds) throws IOException {
		LinkedHashSet<Id> lists = sharedLists.get(userId);
		if (lists != null && lists.removeAll(itemIds)) {
			if (lists.isEmpty()) sharedLists.remove(userId);
			saveAccounts();
		}
	}

	/** Save a change to the accounts, which takes effect at once, like a transaction of its own. */
	private void saveAccounts() throws IOException {
		save();
	}

	/** Count the space that row uses, or with sign -1, stop counting it. */
	private void countItem(ItemRow row, int sign) {
		if (row != null && row.owner() != null && !row.retired()) addUsage(row.owner(), sign * (long) row.size());
	}

	private void countLink(LinkRow row, int sign) {
		if (row != null && row.owner() != null) addUsage(row.owner(), sign * (long) StoreRows.LINK_BYTES);
	}

	private void addUsage(Id owner, long bytes) {
		long total = usage.getOrDefault(owner, 0L) + bytes;
		if (total == 0) usage.remove(owner);
		else usage.put(owner, total);
	}

	/** Reads of the committed rows, and the changes staged by one request. */
	private final class LocalView implements View {
		private final boolean write;
		private final long stamp;
		private Changes changes;

		LocalView(boolean write, long stamp) {
			this.write = write;
			this.stamp = stamp;
		}

		@Override public boolean writes() { return write; }

		@Override
		public long stamp() {
			if (!write) throw new IllegalStateException("A read-only transaction has no stamp.");
			return stamp;
		}

		@Override
		public Map<Id, ItemRow> items(Collection<Id> ids) {
			Map<Id, ItemRow> found = new HashMap<>();
			for (Id id : ids) if (items.containsKey(id)) found.put(id, items.get(id));
			return found;
		}

		@Override
		public List<CompletionRow> completions(Collection<Id> ids) {
			List<CompletionRow> found = new ArrayList<>();
			for (Id id : ids) {
				for (Map.Entry<Id, Boolean> completion : completions.getOrDefault(id, Map.of()).entrySet()) {
					found.add(new CompletionRow(id, completion.getKey(), completion.getValue()));
				}
			}
			return found;
		}

		@Override
		public List<LinkRow> linksFrom(Collection<Id> parents) {
			List<LinkRow> found = new ArrayList<>();
			for (Id parent : new TreeSet<>(parents)) {
				List<LinkRow> rows = new ArrayList<>();
				for (Id link : linksByParent.getOrDefault(parent, Set.of())) rows.add(links.get(link));
				rows.sort(Comparator.comparingInt(LinkRow::position).thenComparing(LinkRow::id));
				found.addAll(rows);
			}
			return found;
		}

		@Override
		public List<LinkRow> linksTo(Collection<Id> children) {
			List<LinkRow> found = new ArrayList<>();
			for (Id child : new TreeSet<>(children)) {
				for (Id link : linksByChild.getOrDefault(child, Set.of())) found.add(links.get(link));
			}
			return found;
		}

		@Override
		public List<LinkRow> links(Collection<Id> ids) {
			List<LinkRow> found = new ArrayList<>();
			for (Id id : ids) if (links.containsKey(id)) found.add(links.get(id));
			return found;
		}

		@Override
		public Set<Id> retiredLinks(Collection<Id> ids) {
			Set<Id> found = new HashSet<>();
			for (Id id : ids) if (retiredLinks.contains(id)) found.add(id);
			return found;
		}

		@Override
		public Map<Id, EntryRow> entryPoints(Collection<Id> ids) {
			Map<Id, EntryRow> found = new HashMap<>();
			for (Id id : ids) if (entryPoints.containsKey(id)) found.put(id, entryPoints.get(id));
			return found;
		}

		@Override
		public EntryRow lockEntryPoint(Id id) {
			return entryPoints.get(id);
		}

		@Override
		public Map<Id, Long> retirementsVisibleTo(Id root) {
			Map<Id, Long> found = new TreeMap<>();
			for (Id item : visibility.getOrDefault(root, Set.of())) found.put(item, items.get(item).stamp());
			return found;
		}

		@Override
		public Map<Id, Receipt> receipts(Collection<Id> opIds) {
			Map<Id, Receipt> found = new HashMap<>();
			for (Id id : opIds) if (receipts.containsKey(id)) found.put(id, receipts.get(id));
			return found;
		}

		@Override
		public void write(Changes changes) {
			if (!write) throw new IllegalStateException("A read-only transaction cannot write.");
			if (this.changes != null) throw new IllegalStateException("A transaction writes its changes once.");
			this.changes = changes;
		}
	}

	/** Make the committed changes in memory. */
	private void apply(Changes changes) {
		for (ItemRow row : changes.newItems) putItem(row);
		for (ItemRow row : changes.changedItems) putItem(row);
		for (EntryRow row : changes.newEntryPoints) entryPoints.put(row.id(), row);
		for (EntryRow row : changes.changedEntryPoints) entryPoints.put(row.id(), row);
		for (Id id : changes.removedLinks) {
			LinkRow row = links.remove(id);
			countLink(row, -1);
			linksByParent.get(row.parent()).remove(id);
			linksByChild.get(row.child()).remove(id);
		}
		for (LinkRow row : changes.newLinks) addLink(row);
		for (LinkRow row : changes.movedLinks) {
			countLink(links.put(row.id(), row), -1);
			countLink(row, 1);
		}
		retiredLinks.addAll(changes.retiredLinks);
		for (CompletionRow row : changes.newCompletions) setCompletion(row);
		for (CompletionRow row : changes.changedCompletions) setCompletion(row);
		for (CompletionRow row : changes.removedCompletions) {
			Map<Id, Boolean> ids = completions.get(row.item());
			ids.remove(row.completionId());
			if (ids.isEmpty()) completions.remove(row.item());
		}
		for (VisibilityRow row : changes.visibility) visibility.computeIfAbsent(row.root(), ignored -> new TreeSet<>()).add(row.item());
		for (Receipt receipt : changes.receipts) receipts.put(receipt.opId(), receipt);
		Iterator<Id> oldest = receipts.keySet().iterator();
		while (receipts.size() > MAX_RECEIPTS) {
			oldest.next();
			oldest.remove();
		}
	}

	private void putItem(ItemRow row) {
		countItem(items.put(row.id(), row), -1);
		countItem(row, 1);
	}

	private void addLink(LinkRow row) {
		countLink(row, 1);
		links.put(row.id(), row);
		linksByParent.computeIfAbsent(row.parent(), ignored -> new LinkedHashSet<>()).add(row.id());
		linksByChild.computeIfAbsent(row.child(), ignored -> new LinkedHashSet<>()).add(row.id());
	}

	private void setCompletion(CompletionRow row) {
		completions.computeIfAbsent(row.item(), ignored -> new TreeMap<>()).put(row.completionId(), row.cleared());
	}

	/** Replace the rows in memory with those of the file. */
	private void load() throws IOException {
		JSONObject stored = new JSONObject(Files.readString(file));
		if (!FORMAT.equals(stored.optString("format"))) {
			throw new IOException(file + " is not a MultiList store in this server's format. "
					+ "Move it aside to start with an empty store.");
		}
		items.clear();
		links.clear();
		linksByParent.clear();
		linksByChild.clear();
		completions.clear();
		retiredLinks.clear();
		entryPoints.clear();
		visibility.clear();
		receipts.clear();
		users.clear();
		userIds.clear();
		signups.clear();
		sessions.clear();
		sharedLists.clear();
		usage.clear();
		storeId = stored.getString("storeId");
		lastStamp = stored.getLong("lastStamp");
		savedStamp = lastStamp;
		for (Object value : stored.getJSONArray("items")) {
			JSONObject row = (JSONObject) value;
			putItem(new ItemRow(id(row, "id"), optString(row, "name"), optString(row, "note"),
					row.has("due") ? row.getLong("due") : null, row.getBoolean("oneShot"), row.optBoolean("annotation"),
					optId(row, "version"),
					optId(row, "retiredBy"), optId(row, "retirementTarget"), optId(row, "owner"),
					row.optInt("size"), row.getLong("stamp")));
		}
		for (Object value : stored.getJSONArray("links")) {
			JSONObject row = (JSONObject) value;
			addLink(new LinkRow(id(row, "id"), id(row, "parent"), id(row, "child"),
					row.getInt("position"), optId(row, "owner"), row.getLong("stamp")));
		}
		for (Object value : stored.getJSONArray("completions")) {
			JSONObject row = (JSONObject) value;
			setCompletion(new CompletionRow(id(row, "item"), id(row, "id"), row.getBoolean("cleared")));
		}
		for (Object value : stored.getJSONArray("retiredLinks")) retiredLinks.add(Id.parse((String) value));
		for (Object value : stored.getJSONArray("entryPoints")) {
			JSONObject row = (JSONObject) value;
			entryPoints.put(id(row, "id"), new EntryRow(id(row, "id"), row.getLong("since"),
					row.getLong("rateMinute"), row.getInt("usedOperations")));
		}
		for (Object value : stored.getJSONArray("visibility")) {
			JSONObject row = (JSONObject) value;
			visibility.computeIfAbsent(id(row, "root"), ignored -> new TreeSet<>()).add(id(row, "item"));
		}
		for (Object value : stored.getJSONArray("receipts")) {
			JSONObject row = (JSONObject) value;
			receipts.put(id(row, "opId"), new Receipt(id(row, "opId"), id(row, "root"),
					row.getString("status"), optString(row, "reason"), row.getJSONObject("operation").toString(),
					row.has("effects") ? row.getJSONArray("effects").toString() : null));
		}
		for (Object value : stored.getJSONArray("users")) {
			JSONObject row = (JSONObject) value;
			User user = new User(id(row, "id"), row.getString("email"), row.getString("passwordHash"),
					row.getLong("quota"), row.getBoolean("admin"), row.getLong("created"));
			users.put(user.id(), user);
			userIds.put(user.email(), user.id());
		}
		for (Object value : stored.getJSONArray("signups")) {
			JSONObject row = (JSONObject) value;
			signups.put(row.getString("email"), new Signup(row.getString("email"), row.getString("passwordHash"),
					row.getString("codeHash"), row.getLong("expires"), row.getInt("attempts")));
		}
		for (Object value : stored.getJSONArray("sessions")) {
			JSONObject row = (JSONObject) value;
			sessions.put(row.getString("tokenHash"), new Session(id(row, "user"), row.getLong("created"),
					row.getLong("used")));
		}
		for (Object value : stored.getJSONArray("sharedLists")) {
			JSONObject row = (JSONObject) value;
			LinkedHashSet<Id> lists = new LinkedHashSet<>();
			for (Object item : row.getJSONArray("items")) lists.add(Id.parse((String) item));
			if (!lists.isEmpty()) sharedLists.put(id(row, "user"), lists);
		}
	}

	private static String optString(JSONObject row, String key) {
		return row.has(key) ? row.getString(key) : null;
	}

	private static Id id(JSONObject row, String key) {
		return Id.parse(row.getString(key));
	}

	private static Id optId(JSONObject row, String key) {
		return row.has(key) ? id(row, key) : null;
	}

	/** Return the text of id, or null. */
	private static String text(Id id) {
		return id == null ? null : id.toString();
	}

	/** Write the rows to the file, if there is one, replacing it atomically. */
	private void save() throws IOException {
		if (file == null) return;
		JSONArray itemRows = new JSONArray();
		for (ItemRow row : items.values()) {
			itemRows.put(new JSONObject().put("id", text(row.id())).put("name", row.name()).put("note", row.note())
					.put("due", row.due()).put("oneShot", row.oneShot()).put("annotation", row.annotation())
					.put("version", text(row.version()))
					.put("retiredBy", text(row.retiredBy())).put("retirementTarget", text(row.retirementTarget()))
					.put("owner", text(row.owner())).put("size", row.size()).put("stamp", row.stamp()));
		}
		JSONArray linkRows = new JSONArray();
		for (LinkRow row : links.values()) {
			linkRows.put(new JSONObject().put("id", text(row.id())).put("parent", text(row.parent())).put("child", text(row.child()))
					.put("position", row.position()).put("owner", text(row.owner())).put("stamp", row.stamp()));
		}
		JSONArray completionRows = new JSONArray();
		for (Map.Entry<Id, Map<Id, Boolean>> item : completions.entrySet()) {
			for (Map.Entry<Id, Boolean> completion : item.getValue().entrySet()) {
				completionRows.put(new JSONObject().put("item", text(item.getKey())).put("id", text(completion.getKey()))
						.put("cleared", completion.getValue()));
			}
		}
		JSONArray entryRows = new JSONArray();
		for (EntryRow row : entryPoints.values()) {
			entryRows.put(new JSONObject().put("id", text(row.id())).put("since", row.since())
					.put("rateMinute", row.rateMinute()).put("usedOperations", row.usedOperations()));
		}
		JSONArray visibilityRows = new JSONArray();
		for (Map.Entry<Id, Set<Id>> root : visibility.entrySet()) {
			for (Id item : root.getValue()) visibilityRows.put(new JSONObject().put("item", text(item)).put("root", text(root.getKey())));
		}
		JSONArray receiptRows = new JSONArray();
		for (Receipt receipt : receipts.values()) {
			JSONObject row = new JSONObject().put("opId", text(receipt.opId())).put("root", text(receipt.root()))
					.put("status", receipt.status()).put("reason", receipt.reason())
					.put("operation", new JSONObject(receipt.operation()));
			if (receipt.effects() != null) row.put("effects", new JSONArray(receipt.effects()));
			receiptRows.put(row);
		}
		JSONArray userRows = new JSONArray();
		for (User user : users.values()) {
			userRows.put(new JSONObject().put("id", text(user.id())).put("email", user.email())
					.put("passwordHash", user.passwordHash()).put("quota", user.quota()).put("admin", user.admin())
					.put("created", user.created()));
		}
		JSONArray signupRows = new JSONArray();
		for (Signup signup : signups.values()) {
			signupRows.put(new JSONObject().put("email", signup.email()).put("passwordHash", signup.passwordHash())
					.put("codeHash", signup.codeHash()).put("expires", signup.expires()).put("attempts", signup.attempts()));
		}
		JSONArray sessionRows = new JSONArray();
		for (Map.Entry<String, Session> session : sessions.entrySet()) {
			sessionRows.put(new JSONObject().put("tokenHash", session.getKey()).put("user", text(session.getValue().user()))
					.put("created", session.getValue().created()).put("used", session.getValue().used()));
		}
		JSONArray sharedRows = new JSONArray();
		for (Map.Entry<Id, LinkedHashSet<Id>> user : sharedLists.entrySet()) {
			sharedRows.put(new JSONObject().put("user", text(user.getKey()))
					.put("items", new JSONArray(user.getValue().stream().map(Id::toString).toList())));
		}
		JSONObject state = new JSONObject().put("format", FORMAT).put("storeId", storeId).put("lastStamp", lastStamp)
				.put("items", itemRows).put("links", linkRows).put("completions", completionRows)
				.put("retiredLinks", new JSONArray(retiredLinks.stream().map(Id::toString).toList())).put("entryPoints", entryRows)
				.put("visibility", visibilityRows).put("receipts", receiptRows)
				.put("users", userRows).put("signups", signupRows).put("sessions", sessionRows)
				.put("sharedLists", sharedRows);
		Path temporary = Files.createTempFile(file.getParent(), "multilist-", ".tmp");
		try {
			try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
				ByteBuffer bytes = ByteBuffer.wrap(state.toString().getBytes(StandardCharsets.UTF_8));
				while (bytes.hasRemaining()) out.write(bytes);
				out.force(true);
			}
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}
}
