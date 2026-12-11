package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** InnoDB-backed publication transactions. Each request reconstructs its own working view. */
final class MySqlPublicationStore implements PublicationStore {
	private static final int MAX_ATTEMPTS = 4;
	private final String url;
	private final Properties credentials = new Properties();

	private MySqlPublicationStore(String url, String user, String password) {
		this.url = url;
		credentials.setProperty("user", user);
		credentials.setProperty("password", password);
		credentials.setProperty("connectTimeout", "5000");
		credentials.setProperty("socketTimeout", "10000");
		credentials.setProperty("rewriteBatchedStatements", "true");
	}

	/** Read database settings and check the schema before accepting requests. */
	static MySqlPublicationStore fromEnvironment() throws SQLException {
		String url = System.getenv("MULTILIST_MYSQL_URL");
		String user = System.getenv("MULTILIST_MYSQL_USER");
		String password = System.getenv("MULTILIST_MYSQL_PASSWORD");
		if (url == null || !url.startsWith("jdbc:mysql://") || user == null || user.isBlank() || password == null) {
			throw new IllegalArgumentException("Set MULTILIST_MYSQL_URL, MULTILIST_MYSQL_USER, and MULTILIST_MYSQL_PASSWORD.");
		}
		MySqlPublicationStore store = new MySqlPublicationStore(url, user, password);
		try (Connection connection = store.connect();
				PreparedStatement statement = connection.prepareStatement("SELECT source_id FROM graphs LIMIT 0")) {
			statement.executeQuery().close();
		} catch (SQLException e) {
			throw new SQLException("Could not open MySQL storage. Check Connector/J, credentials, and server/mysql-schema.sql.",
					e.getSQLState(), e.getErrorCode());
		}
		return store;
	}

	private Connection connect() throws SQLException {
		return DriverManager.getConnection(url, credentials);
	}

	@Override
	public JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		for (int attempt = 1; ; attempt++) {
			try {
				return runTransaction(write, request);
			} catch (SQLException e) {
				// A communication error during commit is ambiguous. Leave that retry to the client.
				boolean retryable = "40001".equals(e.getSQLState()) || e.getErrorCode() == 1205;
				if (!retryable || attempt >= MAX_ATTEMPTS) throw e;
			}
		}
	}

	private JSONObject runTransaction(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		try (Connection connection = connect()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
			connection.setReadOnly(!write);
			connection.setAutoCommit(false);
			try {
				JSONObject reply = request.apply(new SqlView(connection, write));
				connection.commit();
				return reply;
			} catch (SQLException | IOException | RequestFailure | RuntimeException e) {
				try {
					connection.rollback();
				} catch (SQLException rollbackFailure) {
					e.addSuppressed(rollbackFailure);
				}
				throw e;
			}
		}
	}

	/** Relational projection of the existing server model within one JDBC transaction. */
	private static final class SqlView implements View {
		private final Connection connection;
		private final boolean write;

		private SqlView(Connection connection, boolean write) {
			this.connection = connection;
			this.write = write;
		}

		@Override public String sourceOf(String root) throws SQLException {
			List<String> rows = query("SELECT source_id FROM published_roots WHERE root_id = ?",
					r -> r.getString(1), root);
			return rows.isEmpty() ? null : rows.get(0);
		}

		@Override public Set<String> rootsOf(String source) throws SQLException {
			return new TreeSet<>(query("SELECT root_id FROM published_roots WHERE source_id = ?",
					r -> r.getString(1), source));
		}

		@Override public int rootCount() throws SQLException {
			return query("SELECT COUNT(*) FROM published_roots", r -> r.getInt(1)).get(0);
		}

		@Override public Map<String, String> itemOwners(Set<String> items) throws SQLException {
			if (items.isEmpty()) return Collections.emptyMap();
			String placeholders = String.join(",", Collections.nCopies(items.size(), "?"));
			Map<String, String> owners = new HashMap<>();
			query("SELECT item_id, source_id FROM items WHERE item_id IN (" + placeholders + ")",
					r -> owners.put(r.getString(1), r.getString(2)), new TreeSet<>(items).toArray());
			return owners;
		}

		@Override public JSONObject load(String source) throws SQLException {
			String sql = "SELECT head_revision, receipt_seq, commit_seq, rate_minute, used_operations FROM graphs WHERE source_id = ?";
			if (write) sql += " FOR UPDATE";
			List<JSONObject> heads = query(sql, r -> new JSONObject()
					.put("revision", r.getString(1)).put("receiptSequence", r.getLong(2))
					.put("commitSequence", r.getLong(3)).put("rateMinute", r.getLong(4))
					.put("usedOperations", r.getInt(5)), source);
			if (heads.isEmpty()) throw new SQLException("Published graph is missing.");
			JSONObject entry = heads.get(0);
			Map<String, JSONObject> items = new LinkedHashMap<>();
			JSONObject retired = new JSONObject();
			query("SELECT item_id, name, note, due_ms, one_shot, item_version, retired_by, retirement_target "
					+ "FROM items WHERE source_id = ? ORDER BY item_id", r -> {
				String id = r.getString(1);
				if (r.getString(7) != null) {
					retired.put(id, new JSONObject().put("opId", r.getString(7)).put("actionItemId", r.getString(8))
							.put("roots", new JSONArray()));
				} else {
					Long due = r.getObject(4, Long.class);
					items.put(id, new JSONObject().put("id", id).put("name", r.getString(2)).put("note", r.getString(3))
							.put("due", due == null ? JSONObject.NULL : due).put("oneShot", r.getBoolean(5))
							.put("version", r.getString(6)).put("completionIds", new JSONArray()).put("children", new JSONArray()));
				}
				return null;
			}, source);
			query("SELECT link_id, parent_id, child_id FROM child_links WHERE source_id = ? "
					+ "ORDER BY parent_id, position_no, link_id", r -> {
				items.get(r.getString(2)).getJSONArray("children")
						.put(new JSONObject().put("id", r.getString(1)).put("itemId", r.getString(3)));
				return null;
			}, source);
			JSONObject cleared = new JSONObject();
			query("SELECT c.item_id, c.completion_id, c.cleared FROM items i JOIN completion_ids c USING (item_id) "
					+ "WHERE i.source_id = ?" + (write ? "" : " AND c.cleared = FALSE")
					+ " ORDER BY c.item_id, c.completion_id", r -> {
				String item = r.getString(1), id = r.getString(2);
				if (r.getBoolean(3)) {
					if (!cleared.has(item)) cleared.put(item, new JSONObject());
					cleared.getJSONObject(item).put(id, true);
				} else {
					items.get(item).getJSONArray("completionIds").put(id);
				}
				return null;
			}, source);
			for (JSONObject item : items.values()) item.put("completed", !item.getJSONArray("completionIds").isEmpty());
			query("SELECT v.item_id, v.root_id FROM items i JOIN retirement_visibility v USING (item_id) "
					+ "WHERE i.source_id = ? ORDER BY v.root_id", r -> {
				retired.getJSONObject(r.getString(1)).getJSONArray("roots").put(r.getString(2));
				return null;
			}, source);
			JSONObject graph = new JSONObject().put("root", source).put("items", new JSONArray(items.values()));
			if (!items.containsKey(source)) graph.put("removed", true);
			entry.put("graph", graph).put("retired", retired).put("completionClears", cleared);
			entry.put("journal", new JSONArray(query("SELECT from_revision, changes_json FROM sync_changes "
					+ "WHERE source_id = ? ORDER BY commit_order",
					r -> new JSONObject(r.getString(2)).put("from", r.getString(1)), source)));
			if (write) {
				entry.put("receipts", new JSONArray(query("SELECT op_id, submitted_root, outcome, action_json, effects_json "
						+ "FROM action_receipts WHERE source_id = ? ORDER BY receipt_order", r -> {
					JSONObject receipt = new JSONObject().put("opId", r.getString(1)).put("root", r.getString(2))
							.put("status", r.getString(3)).put("operation", new JSONObject(r.getString(4)));
					String effects = r.getString(5);
					if (effects != null) receipt.put("effects", new JSONArray(effects));
					return receipt;
				}, source)));
				entry.put("retiredLinks", new JSONArray(query("SELECT link_id FROM retired_links WHERE source_id = ?",
						r -> r.getString(1), source)));
			}
			return entry;
		}

		@Override public void create(String source, JSONObject entry) throws SQLException {
			execute("INSERT INTO graphs (source_id, head_revision) VALUES (?, ?)", source, entry.getString("revision"));
			writeGraph(source, Rows.from(null), Rows.from(entry));
			registerRoot(source, source);
		}

		@Override public void registerRoot(String root, String source) throws SQLException {
			execute("INSERT INTO published_roots (root_id, source_id) VALUES (?, ?)", root, source);
		}

		@Override public void update(String source, JSONObject previous, JSONObject entry) throws SQLException {
			writeGraph(source, Rows.from(previous), Rows.from(entry));
			long receipts = writeReceipts(source, previous, entry);
			long commits = previous.getLong("commitSequence");
			String revision = entry.getString("revision");
			if (!revision.equals(previous.getString("revision"))) {
				JSONArray journal = entry.getJSONArray("journal");
				JSONObject last = journal.getJSONObject(journal.length() - 1);
				JSONObject changes = new JSONObject().put("changed", last.getJSONArray("changed"))
						.put("retired", last.getJSONArray("retired"));
				execute("INSERT INTO sync_changes (source_id, commit_order, from_revision, changes_json) VALUES (?, ?, ?, ?)",
						source, ++commits, last.getString("from"), changes.toString());
				execute("DELETE FROM sync_changes WHERE source_id = ? AND commit_order <= ?", source, commits - journal.length());
			}
			execute("UPDATE graphs SET head_revision = ?, receipt_seq = ?, commit_seq = ?, rate_minute = ?, "
					+ "used_operations = ? WHERE source_id = ?", revision, receipts, commits, entry.getLong("rateMinute"),
					entry.getInt("usedOperations"), source);
		}

		private void writeGraph(String source, Rows before, Rows after) throws SQLException {
			List<Object[]> newItems = new ArrayList<>(), changedItems = new ArrayList<>();
			for (ItemRow item : after.items.values()) {
				ItemRow old = before.items.get(item.id());
				if (old == null) newItems.add(item.parameters(source));
				else if (!item.equals(old)) changedItems.add(item.parameters(source));
			}
			batch("INSERT INTO items (name, note, due_ms, one_shot, item_version, retired_by, retirement_target, source_id, item_id) "
					+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", newItems);
			batch("UPDATE items SET name = ?, note = ?, due_ms = ?, one_shot = ?, item_version = ?, retired_by = ?, "
					+ "retirement_target = ? WHERE source_id = ? AND item_id = ?", changedItems);

			List<Object[]> addedLinks = new ArrayList<>(), changedLinks = new ArrayList<>(), removedLinks = new ArrayList<>();
			for (LinkRow link : after.links.values()) {
				LinkRow old = before.links.get(link.id());
				if (old == null) addedLinks.add(link.parameters(source));
				else if (!link.equals(old)) changedLinks.add(link.parameters(source));
			}
			for (String link : before.links.keySet()) if (!after.links.containsKey(link)) removedLinks.add(new Object[]{source, link});
			batch("DELETE FROM child_links WHERE source_id = ? AND link_id = ?", removedLinks);
			batch("INSERT INTO child_links (parent_id, child_id, position_no, source_id, link_id) VALUES (?, ?, ?, ?, ?)", addedLinks);
			batch("UPDATE child_links SET parent_id = ?, child_id = ?, position_no = ? WHERE source_id = ? AND link_id = ?", changedLinks);
			List<Object[]> retiredLinks = new ArrayList<>();
			for (String link : after.retiredLinks) {
				if (!before.retiredLinks.contains(link)) retiredLinks.add(new Object[]{source, link});
			}
			batch("INSERT INTO retired_links (source_id, link_id) VALUES (?, ?)", retiredLinks);

			List<Object[]> newCompletions = new ArrayList<>(), changedCompletions = new ArrayList<>(), removedCompletions = new ArrayList<>();
			for (Map.Entry<CompletionKey, Boolean> completion : after.completions.entrySet()) {
				CompletionKey key = completion.getKey();
				Boolean old = before.completions.get(key), cleared = completion.getValue();
				Object[] parameters = {cleared, key.item(), key.id()};
				if (old == null) newCompletions.add(parameters);
				else if (!Objects.equals(old, cleared)) changedCompletions.add(parameters);
			}
			for (CompletionKey completion : before.completions.keySet()) {
				if (!after.completions.containsKey(completion)) removedCompletions.add(new Object[]{completion.item(), completion.id()});
			}
			batch("DELETE FROM completion_ids WHERE item_id = ? AND completion_id = ?", removedCompletions);
			batch("INSERT INTO completion_ids (cleared, item_id, completion_id) VALUES (?, ?, ?)", newCompletions);
			batch("UPDATE completion_ids SET cleared = ? WHERE item_id = ? AND completion_id = ?", changedCompletions);

			List<Object[]> visibility = new ArrayList<>();
			for (RetirementRoot root : after.retirementRoots) {
				if (!before.retirementRoots.contains(root)) visibility.add(new Object[]{root.item(), root.root()});
			}
			batch("INSERT INTO retirement_visibility (item_id, root_id) VALUES (?, ?)", visibility);
		}

		private long writeReceipts(String source, JSONObject previous, JSONObject entry) throws SQLException {
			Set<String> old = receiptIds(previous.getJSONArray("receipts"));
			Set<String> retained = receiptIds(entry.getJSONArray("receipts"));
			List<Object[]> removed = new ArrayList<>(), added = new ArrayList<>();
			for (String id : old) if (!retained.contains(id)) removed.add(new Object[]{source, id});
			JSONArray receipts = entry.getJSONArray("receipts");
			long sequence = previous.getLong("receiptSequence");
			for (int i = 0; i < receipts.length(); i++) {
				JSONObject receipt = receipts.getJSONObject(i);
				String id = receipt.getString("opId");
				if (old.contains(id)) continue;
				JSONArray effects = receipt.optJSONArray("effects");
				added.add(new Object[]{source, id, receipt.getString("root"), ++sequence, receipt.getString("status"),
						receipt.getJSONObject("operation").toString(), effects == null ? null : effects.toString()});
			}
			batch("DELETE FROM action_receipts WHERE source_id = ? AND op_id = ?", removed);
			batch("INSERT INTO action_receipts (source_id, op_id, submitted_root, receipt_order, outcome, action_json, effects_json) "
					+ "VALUES (?, ?, ?, ?, ?, ?, ?)", added);
			return sequence;
		}

		private static Set<String> receiptIds(JSONArray receipts) {
			Set<String> ids = new HashSet<>();
			for (int i = 0; i < receipts.length(); i++) ids.add(receipts.getJSONObject(i).getString("opId"));
			return ids;
		}

		private <T> List<T> query(String sql, RowReader<T> reader, Object... values) throws SQLException {
			List<T> rows = new ArrayList<>();
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				bind(statement, values);
				try (ResultSet result = statement.executeQuery()) {
					while (result.next()) rows.add(reader.read(result));
				}
			}
			return rows;
		}

		private void execute(String sql, Object... values) throws SQLException {
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				bind(statement, values);
				statement.executeUpdate();
			}
		}

		private void batch(String sql, List<Object[]> rows) throws SQLException {
			if (rows.isEmpty()) return;
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				for (Object[] values : rows) {
					bind(statement, values);
					statement.addBatch();
				}
				statement.executeBatch();
			}
		}

		private static void bind(PreparedStatement statement, Object[] values) throws SQLException {
			for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
		}
	}

	/** Maps a query result while its statement is open. */
	private interface RowReader<T> {
		T read(ResultSet row) throws SQLException;
	}

	private record ItemRow(String id, String name, String note, Long due, boolean oneShot, String version,
			String retiredBy, String retirementTarget) {
		Object[] parameters(String source) {
			return new Object[]{name, note, due, oneShot, version, retiredBy, retirementTarget, source, id};
		}
	}

	private record LinkRow(String id, String parent, String child, int position) {
		Object[] parameters(String source) { return new Object[]{parent, child, position, source, id}; }
	}

	private record CompletionKey(String item, String id) {}
	private record RetirementRoot(String item, String root) {}

	/** Comparable relational rows for computing writes from two working graph versions. */
	private static final class Rows {
		final Map<String, ItemRow> items = new LinkedHashMap<>();
		final Map<String, LinkRow> links = new LinkedHashMap<>();
		final Map<CompletionKey, Boolean> completions = new LinkedHashMap<>();
		final Set<RetirementRoot> retirementRoots = new HashSet<>();
		final Set<String> retiredLinks = new TreeSet<>();

		static Rows from(JSONObject entry) {
			Rows rows = new Rows();
			if (entry == null) return rows;
			JSONObject clears = entry.optJSONObject("completionClears");
			if (clears != null) for (String item : clears.keySet()) {
				for (String id : clears.getJSONObject(item).keySet()) rows.completions.put(new CompletionKey(item, id), true);
			}
			JSONObject graph = entry.optJSONObject("graph");
			if (graph == null) graph = entry.getJSONObject("snapshot");
			JSONArray items = graph.getJSONArray("items");
			for (int i = 0; i < items.length(); i++) rows.addItem(items.getJSONObject(i));
			JSONObject retired = entry.optJSONObject("retired");
			if (retired != null) for (String item : retired.keySet()) {
				JSONObject marker = retired.getJSONObject(item);
				rows.items.put(item, new ItemRow(item, null, null, null, true, null,
						marker.getString("opId"), marker.optString("actionItemId", item)));
				JSONArray roots = marker.optJSONArray("roots");
				if (roots != null) for (int i = 0; i < roots.length(); i++) rows.retirementRoots.add(new RetirementRoot(item, roots.getString(i)));
			}
			JSONArray retiredLinks = entry.optJSONArray("retiredLinks");
			if (retiredLinks != null) for (int i = 0; i < retiredLinks.length(); i++) rows.retiredLinks.add(retiredLinks.getString(i));
			return rows;
		}

		private void addItem(JSONObject row) {
			String id = row.getString("id");
			items.put(id, new ItemRow(id, row.getString("name"), row.getString("note"),
					row.isNull("due") ? null : row.getLong("due"), row.getBoolean("oneShot"), row.getString("version"), null, null));
			JSONArray active = row.getJSONArray("completionIds");
			for (int i = 0; i < active.length(); i++) completions.put(new CompletionKey(id, active.getString(i)), false);
			JSONArray children = row.getJSONArray("children");
			for (int position = 0; position < children.length(); position++) {
				JSONObject child = children.getJSONObject(position);
				String link = child.getString("id");
				links.put(link, new LinkRow(link, id, child.getString("itemId"), position));
			}
		}
	}
}
