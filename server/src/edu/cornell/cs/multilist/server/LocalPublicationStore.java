package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** The prototype store, optionally backed by an atomic JSON file. */
final class LocalPublicationStore implements PublicationStore {
	private final Path file;
	private JSONObject publications = new JSONObject();

	/** Open the file, or start empty if file is null or absent. */
	LocalPublicationStore(Path file) throws IOException {
		this.file = file == null ? null : file.toAbsolutePath();
		if (this.file != null) {
			Files.createDirectories(this.file.getParent());
			if (Files.exists(this.file)) publications = new JSONObject(Files.readString(this.file));
		}
		for (String id : publications.keySet()) {
			JSONObject entry = publications.getJSONObject(id);
			if (!entry.has("source")) SyncJournal.initialize(entry);
		}
	}

	@Override
	public synchronized JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		LocalView view = new LocalView();
		JSONObject response = request.apply(view);
		if (!view.pending.isEmpty()) commit(view.pending);
		return response;
	}

	/** Reads from the committed state with any updates staged for this request. */
	private final class LocalView implements View {
		private final Map<String, JSONObject> pending = new HashMap<>();

		private Set<String> roots() {
			Set<String> roots = new TreeSet<>(publications.keySet());
			roots.addAll(pending.keySet());
			return roots;
		}

		@Override public String sourceOf(String root) {
			JSONObject entry = load(root);
			return entry == null ? null : entry.optString("source", root);
		}

		@Override public Set<String> rootsOf(String source) {
			Set<String> roots = roots();
			roots.removeIf(root -> !source.equals(sourceOf(root)));
			return roots;
		}

		@Override public int rootCount() { return roots().size(); }

		@Override public Map<String, String> itemOwners(Set<String> ids) {
			Map<String, String> owners = new HashMap<>();
			for (String source : roots()) {
				JSONObject entry = load(source);
				if (entry.has("source")) continue;
				JSONObject retired = entry.optJSONObject("retired");
				if (retired != null) for (String id : ids) if (retired.has(id)) owners.put(id, source);
				JSONObject graph = entry.optJSONObject("graph");
				if (graph == null) graph = entry.getJSONObject("snapshot");
				JSONArray items = graph.getJSONArray("items");
				for (int i = 0; i < items.length(); i++) {
					String id = items.getJSONObject(i).getString("id");
					if (ids.contains(id)) owners.put(id, source);
				}
				if (owners.size() == ids.size()) break;
			}
			return owners;
		}

		@Override public JSONObject load(String source) {
			return pending.getOrDefault(source, publications.optJSONObject(source));
		}

		@Override public void create(String source, JSONObject entry) { pending.put(source, entry); }
		@Override public void registerRoot(String root, String source) {
			pending.put(root, new JSONObject().put("source", source));
		}
		@Override public void update(String source, JSONObject previous, JSONObject entry) { pending.put(source, entry); }
	}

	/** Install staged changes after any required atomic file replacement. */
	private void commit(Map<String, JSONObject> pending) throws IOException {
		if (file == null) {
			pending.forEach(publications::put);
			return;
		}
		JSONObject next = new JSONObject(publications.toString());
		pending.forEach(next::put);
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
}
