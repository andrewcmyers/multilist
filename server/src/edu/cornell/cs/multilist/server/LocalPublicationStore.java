package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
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
import java.util.UUID;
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
	private final Map<String, ItemRow> items = new LinkedHashMap<>();
	private final Map<String, LinkRow> links = new LinkedHashMap<>();
	private final Map<String, Set<String>> linksByParent = new HashMap<>(), linksByChild = new HashMap<>();
	private final Map<String, Map<String, Boolean>> completions = new TreeMap<>();
	private final Set<String> retiredLinks = new TreeSet<>();
	private final Map<String, EntryRow> entryPoints = new TreeMap<>();
	private final Map<String, Set<String>> visibility = new TreeMap<>();
	private final LinkedHashMap<String, Receipt> receipts = new LinkedHashMap<>();

	/**
	 * Open the file, or start empty if file is null or absent. Throws IOException if the file was
	 * written by an earlier server.
	 */
	LocalPublicationStore(Path file) throws IOException {
		this.file = file == null ? null : file.toAbsolutePath();
		if (this.file == null || !Files.exists(this.file)) {
			if (this.file != null) Files.createDirectories(this.file.getParent());
			storeId = UUID.randomUUID().toString();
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
		public Map<String, ItemRow> items(Collection<String> ids) {
			Map<String, ItemRow> found = new HashMap<>();
			for (String id : ids) if (items.containsKey(id)) found.put(id, items.get(id));
			return found;
		}

		@Override
		public List<CompletionRow> completions(Collection<String> ids) {
			List<CompletionRow> found = new ArrayList<>();
			for (String id : ids) {
				for (Map.Entry<String, Boolean> completion : completions.getOrDefault(id, Map.of()).entrySet()) {
					found.add(new CompletionRow(id, completion.getKey(), completion.getValue()));
				}
			}
			return found;
		}

		@Override
		public List<LinkRow> linksFrom(Collection<String> parents) {
			List<LinkRow> found = new ArrayList<>();
			for (String parent : new TreeSet<>(parents)) {
				List<LinkRow> rows = new ArrayList<>();
				for (String link : linksByParent.getOrDefault(parent, Set.of())) rows.add(links.get(link));
				rows.sort(Comparator.comparingInt(LinkRow::position).thenComparing(LinkRow::id));
				found.addAll(rows);
			}
			return found;
		}

		@Override
		public List<LinkRow> linksTo(Collection<String> children) {
			List<LinkRow> found = new ArrayList<>();
			for (String child : new TreeSet<>(children)) {
				for (String link : linksByChild.getOrDefault(child, Set.of())) found.add(links.get(link));
			}
			return found;
		}

		@Override
		public List<LinkRow> links(Collection<String> ids) {
			List<LinkRow> found = new ArrayList<>();
			for (String id : ids) if (links.containsKey(id)) found.add(links.get(id));
			return found;
		}

		@Override
		public Set<String> retiredLinks(Collection<String> ids) {
			Set<String> found = new HashSet<>();
			for (String id : ids) if (retiredLinks.contains(id)) found.add(id);
			return found;
		}

		@Override
		public Map<String, EntryRow> entryPoints(Collection<String> ids) {
			Map<String, EntryRow> found = new HashMap<>();
			for (String id : ids) if (entryPoints.containsKey(id)) found.put(id, entryPoints.get(id));
			return found;
		}

		@Override
		public EntryRow lockEntryPoint(String id) {
			return entryPoints.get(id);
		}

		@Override
		public Map<String, Long> retirementsVisibleTo(String root) {
			Map<String, Long> found = new TreeMap<>();
			for (String item : visibility.getOrDefault(root, Set.of())) found.put(item, items.get(item).stamp());
			return found;
		}

		@Override
		public Map<String, Receipt> receipts(Collection<String> opIds) {
			Map<String, Receipt> found = new HashMap<>();
			for (String id : opIds) if (receipts.containsKey(id)) found.put(id, receipts.get(id));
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
		for (ItemRow row : changes.newItems) items.put(row.id(), row);
		for (ItemRow row : changes.changedItems) items.put(row.id(), row);
		for (EntryRow row : changes.newEntryPoints) entryPoints.put(row.id(), row);
		for (EntryRow row : changes.changedEntryPoints) entryPoints.put(row.id(), row);
		for (String id : changes.removedLinks) {
			LinkRow row = links.remove(id);
			linksByParent.get(row.parent()).remove(id);
			linksByChild.get(row.child()).remove(id);
		}
		for (LinkRow row : changes.newLinks) addLink(row);
		for (LinkRow row : changes.movedLinks) links.put(row.id(), row);
		retiredLinks.addAll(changes.retiredLinks);
		for (CompletionRow row : changes.newCompletions) setCompletion(row);
		for (CompletionRow row : changes.changedCompletions) setCompletion(row);
		for (CompletionRow row : changes.removedCompletions) {
			Map<String, Boolean> ids = completions.get(row.item());
			ids.remove(row.completionId());
			if (ids.isEmpty()) completions.remove(row.item());
		}
		for (VisibilityRow row : changes.visibility) visibility.computeIfAbsent(row.root(), ignored -> new TreeSet<>()).add(row.item());
		for (Receipt receipt : changes.receipts) receipts.put(receipt.opId(), receipt);
		Iterator<String> oldest = receipts.keySet().iterator();
		while (receipts.size() > MAX_RECEIPTS) {
			oldest.next();
			oldest.remove();
		}
	}

	private void addLink(LinkRow row) {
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
			throw new IOException(file + " was written by an earlier server, whose format this one does not read. "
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
		storeId = stored.getString("storeId");
		lastStamp = stored.getLong("lastStamp");
		savedStamp = lastStamp;
		for (Object value : stored.getJSONArray("items")) {
			JSONObject row = (JSONObject) value;
			items.put(row.getString("id"), new ItemRow(row.getString("id"), optString(row, "name"), optString(row, "note"),
					row.has("due") ? row.getLong("due") : null, row.getBoolean("oneShot"), optString(row, "version"),
					optString(row, "retiredBy"), optString(row, "retirementTarget"), row.getLong("stamp")));
		}
		for (Object value : stored.getJSONArray("links")) {
			JSONObject row = (JSONObject) value;
			addLink(new LinkRow(row.getString("id"), row.getString("parent"), row.getString("child"),
					row.getInt("position"), row.getLong("stamp")));
		}
		for (Object value : stored.getJSONArray("completions")) {
			JSONObject row = (JSONObject) value;
			setCompletion(new CompletionRow(row.getString("item"), row.getString("id"), row.getBoolean("cleared")));
		}
		for (Object value : stored.getJSONArray("retiredLinks")) retiredLinks.add((String) value);
		for (Object value : stored.getJSONArray("entryPoints")) {
			JSONObject row = (JSONObject) value;
			entryPoints.put(row.getString("id"), new EntryRow(row.getString("id"), row.getLong("since"),
					row.getLong("rateMinute"), row.getInt("usedOperations")));
		}
		for (Object value : stored.getJSONArray("visibility")) {
			JSONObject row = (JSONObject) value;
			visibility.computeIfAbsent(row.getString("root"), ignored -> new TreeSet<>()).add(row.getString("item"));
		}
		for (Object value : stored.getJSONArray("receipts")) {
			JSONObject row = (JSONObject) value;
			receipts.put(row.getString("opId"), new Receipt(row.getString("opId"), row.getString("root"),
					row.getString("status"), row.getJSONObject("operation").toString(),
					row.has("effects") ? row.getJSONArray("effects").toString() : null));
		}
	}

	private static String optString(JSONObject row, String key) {
		return row.has(key) ? row.getString(key) : null;
	}

	/** Write the rows to the file, if there is one, replacing it atomically. */
	private void save() throws IOException {
		if (file == null) return;
		JSONArray itemRows = new JSONArray();
		for (ItemRow row : items.values()) {
			itemRows.put(new JSONObject().put("id", row.id()).put("name", row.name()).put("note", row.note())
					.put("due", row.due()).put("oneShot", row.oneShot()).put("version", row.version())
					.put("retiredBy", row.retiredBy()).put("retirementTarget", row.retirementTarget()).put("stamp", row.stamp()));
		}
		JSONArray linkRows = new JSONArray();
		for (LinkRow row : links.values()) {
			linkRows.put(new JSONObject().put("id", row.id()).put("parent", row.parent()).put("child", row.child())
					.put("position", row.position()).put("stamp", row.stamp()));
		}
		JSONArray completionRows = new JSONArray();
		for (Map.Entry<String, Map<String, Boolean>> item : completions.entrySet()) {
			for (Map.Entry<String, Boolean> completion : item.getValue().entrySet()) {
				completionRows.put(new JSONObject().put("item", item.getKey()).put("id", completion.getKey())
						.put("cleared", completion.getValue()));
			}
		}
		JSONArray entryRows = new JSONArray();
		for (EntryRow row : entryPoints.values()) {
			entryRows.put(new JSONObject().put("id", row.id()).put("since", row.since())
					.put("rateMinute", row.rateMinute()).put("usedOperations", row.usedOperations()));
		}
		JSONArray visibilityRows = new JSONArray();
		for (Map.Entry<String, Set<String>> root : visibility.entrySet()) {
			for (String item : root.getValue()) visibilityRows.put(new JSONObject().put("item", item).put("root", root.getKey()));
		}
		JSONArray receiptRows = new JSONArray();
		for (Receipt receipt : receipts.values()) {
			JSONObject row = new JSONObject().put("opId", receipt.opId()).put("root", receipt.root())
					.put("status", receipt.status()).put("operation", new JSONObject(receipt.operation()));
			if (receipt.effects() != null) row.put("effects", new JSONArray(receipt.effects()));
			receiptRows.put(row);
		}
		JSONObject state = new JSONObject().put("format", FORMAT).put("storeId", storeId).put("lastStamp", lastStamp)
				.put("items", itemRows).put("links", linkRows).put("completions", completionRows)
				.put("retiredLinks", new JSONArray(retiredLinks)).put("entryPoints", entryRows)
				.put("visibility", visibilityRows).put("receipts", receiptRows);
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
