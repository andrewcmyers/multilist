package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * InnoDB-backed transactions on the global store of mysql-schema.sql. Each request reads the
 * whole state, and a transaction that writes locks it.
 */
final class MySqlPublicationStore implements PublicationStore {
	private static final int MAX_ATTEMPTS = 4;
	private final MySqlConnector connector;

	private MySqlPublicationStore(MySqlConnector connector) {
		this.connector = connector;
	}

	/** Connect with the configuration's MySQL settings, check the schema, and create the state row on first use. */
	static MySqlPublicationStore fromConfig(ServerConfig config) throws IOException, SQLException {
		MySqlPublicationStore store = new MySqlPublicationStore(MySqlConnector.fromConfig(config));
		try (Connection connection = store.connect();
				PreparedStatement statement = connection.prepareStatement("SELECT id FROM store_state LIMIT 0")) {
			statement.executeQuery().close();
		} catch (SQLException e) {
			throw new SQLException("Could not open MySQL storage. Check the mysql settings, credentials, and that "
					+ "server/mysql-schema.sql has been applied.", e.getSQLState(), e.getErrorCode(), e);
		}
		store.initialize();
		return store;
	}

	private Connection connect() throws SQLException {
		return connector.connect();
	}

	/** Create the state row if there is none. */
	private void initialize() throws SQLException {
		try (Connection connection = connect()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
			connection.setAutoCommit(false);
			try {
				SqlView view = new SqlView(connection, true);
				if (!view.query("SELECT id FROM store_state WHERE id = 1 FOR UPDATE", r -> r.getInt(1)).isEmpty()) {
					connection.rollback();
					return;
				}
				view.execute("INSERT INTO store_state (id, head_revision, receipt_seq) "
						+ "VALUES (1, ?, (SELECT COUNT(*) FROM store_receipts))", UUID.randomUUID().toString());
				connection.commit();
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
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

	/** Relational projection of the server's state within one JDBC transaction. */
	private static final class SqlView implements View {
		private final Connection connection;
		private final boolean write;

		private SqlView(Connection connection, boolean write) {
			this.connection = connection;
			this.write = write;
		}

		@Override public boolean writes() { return write; }

		@Override public JSONObject load() throws SQLException {
			String sql = "SELECT head_revision, receipt_seq, commit_seq FROM store_state WHERE id = 1";
			if (write) sql += " FOR UPDATE";
			List<JSONObject> heads = query(sql, r -> new JSONObject().put("revision", r.getString(1))
					.put("receiptSequence", r.getLong(2)).put("commitSequence", r.getLong(3)));
			if (heads.isEmpty()) throw new SQLException("The store's state row is missing.");
			JSONObject entry = heads.get(0);
			Map<String, JSONObject> items = new LinkedHashMap<>();
			JSONObject retired = new JSONObject();
			query("SELECT item_id, name, note, due_ms, one_shot, item_version, retired_by, retirement_target "
					+ "FROM store_items ORDER BY item_id", r -> {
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
			});
			query("SELECT link_id, parent_id, child_id FROM store_links ORDER BY parent_id, position_no, link_id", r -> {
				items.get(r.getString(2)).getJSONArray("children")
						.put(new JSONObject().put("id", r.getString(1)).put("itemId", r.getString(3)));
				return null;
			});
			JSONObject cleared = new JSONObject();
			query("SELECT item_id, completion_id, cleared FROM store_completion_ids"
					+ (write ? "" : " WHERE cleared = FALSE") + " ORDER BY item_id, completion_id", r -> {
				String item = r.getString(1), id = r.getString(2);
				if (r.getBoolean(3)) {
					if (!cleared.has(item)) cleared.put(item, new JSONObject());
					cleared.getJSONObject(item).put(id, true);
				} else {
					items.get(item).getJSONArray("completionIds").put(id);
				}
				return null;
			});
			for (JSONObject item : items.values()) item.put("completed", !item.getJSONArray("completionIds").isEmpty());
			query("SELECT item_id, root_id FROM store_retirement_visibility ORDER BY root_id", r -> {
				retired.getJSONObject(r.getString(1)).getJSONArray("roots").put(r.getString(2));
				return null;
			});
			JSONObject entryPoints = new JSONObject();
			query("SELECT item_id, since_ms, rate_minute, used_operations FROM store_entry_points", r -> {
				entryPoints.put(r.getString(1), new JSONObject().put("since", r.getLong(2))
						.put("rateMinute", r.getLong(3)).put("usedOperations", r.getInt(4)));
				return null;
			});
			entry.put("graph", new JSONObject().put("items", new JSONArray(items.values())))
					.put("retired", retired).put("entryPoints", entryPoints);
			entry.put("journal", new JSONArray(query("SELECT from_revision, changes_json FROM store_journal "
					+ "ORDER BY commit_order", r -> new JSONObject(r.getString(2)).put("from", r.getString(1)))));
			if (write) {
				entry.put("completionClears", cleared);
				entry.put("receipts", new JSONArray(query("SELECT op_id, submitted_root, outcome, action_json, effects_json "
						+ "FROM store_receipts ORDER BY receipt_order", r -> {
					JSONObject receipt = new JSONObject().put("opId", r.getString(1)).put("root", r.getString(2))
							.put("status", r.getString(3)).put("operation", new JSONObject(r.getString(4)));
					String effects = r.getString(5);
					if (effects != null) receipt.put("effects", new JSONArray(effects));
					return receipt;
				})));
				entry.put("retiredLinks", new JSONArray(query("SELECT link_id FROM store_retired_links", r -> r.getString(1))));
			}
			return entry;
		}

		@Override public void update(JSONObject previous, JSONObject entry) throws SQLException {
			if (!write) throw new IllegalStateException("A read-only transaction cannot write.");
			Rows before = Rows.from(previous), after = Rows.from(entry);
			writeItems(before, after);
			writeEntryPoints(before, after);
			writeGraph(before, after);
			long receipts = writeReceipts(previous, entry);
			long commits = previous.getLong("commitSequence");
			String revision = entry.getString("revision");
			if (!revision.equals(previous.getString("revision"))) {
				JSONArray journal = entry.getJSONArray("journal");
				JSONObject last = journal.getJSONObject(journal.length() - 1);
				JSONObject changes = new JSONObject().put("changed", last.getJSONArray("changed"))
						.put("retired", last.getJSONArray("retired"));
				execute("INSERT INTO store_journal (commit_order, from_revision, changes_json) VALUES (?, ?, ?)",
						++commits, last.getString("from"), changes.toString());
				execute("DELETE FROM store_journal WHERE commit_order <= ?", commits - journal.length());
			}
			execute("UPDATE store_state SET head_revision = ?, receipt_seq = ?, commit_seq = ? WHERE id = 1",
					revision, receipts, commits);
		}

		private void writeItems(Rows before, Rows after) throws SQLException {
			List<Object[]> newItems = new ArrayList<>(), changedItems = new ArrayList<>();
			for (ItemRow item : after.items.values()) {
				ItemRow old = before.items.get(item.id());
				if (old == null) newItems.add(item.parameters());
				else if (!item.equals(old)) changedItems.add(item.parameters());
			}
			batch("INSERT INTO store_items (name, note, due_ms, one_shot, item_version, retired_by, retirement_target, "
					+ "item_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", newItems);
			batch("UPDATE store_items SET name = ?, note = ?, due_ms = ?, one_shot = ?, item_version = ?, retired_by = ?, "
					+ "retirement_target = ? WHERE item_id = ?", changedItems);
		}

		private void writeEntryPoints(Rows before, Rows after) throws SQLException {
			List<Object[]> added = new ArrayList<>(), changed = new ArrayList<>();
			for (EntryRow entry : after.entryPoints.values()) {
				EntryRow old = before.entryPoints.get(entry.id());
				if (old == null) added.add(entry.parameters());
				else if (!entry.equals(old)) changed.add(new Object[]{entry.rateMinute(), entry.usedOperations(), entry.id()});
			}
			batch("INSERT INTO store_entry_points (since_ms, rate_minute, used_operations, item_id) VALUES (?, ?, ?, ?)", added);
			batch("UPDATE store_entry_points SET rate_minute = ?, used_operations = ? WHERE item_id = ?", changed);
		}

		private void writeGraph(Rows before, Rows after) throws SQLException {
			List<Object[]> addedLinks = new ArrayList<>(), changedLinks = new ArrayList<>(), removedLinks = new ArrayList<>();
			for (LinkRow link : after.links.values()) {
				LinkRow old = before.links.get(link.id());
				if (old == null) addedLinks.add(link.parameters());
				else if (!link.equals(old)) changedLinks.add(link.parameters());
			}
			for (String link : before.links.keySet()) if (!after.links.containsKey(link)) removedLinks.add(new Object[]{link});
			batch("DELETE FROM store_links WHERE link_id = ?", removedLinks);
			batch("INSERT INTO store_links (parent_id, child_id, position_no, link_id) VALUES (?, ?, ?, ?)", addedLinks);
			batch("UPDATE store_links SET parent_id = ?, child_id = ?, position_no = ? WHERE link_id = ?", changedLinks);
			List<Object[]> retiredLinks = new ArrayList<>();
			for (String link : after.retiredLinks) {
				if (!before.retiredLinks.contains(link)) retiredLinks.add(new Object[]{link});
			}
			batch("INSERT INTO store_retired_links (link_id) VALUES (?)", retiredLinks);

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
			batch("DELETE FROM store_completion_ids WHERE item_id = ? AND completion_id = ?", removedCompletions);
			batch("INSERT INTO store_completion_ids (cleared, item_id, completion_id) VALUES (?, ?, ?)", newCompletions);
			batch("UPDATE store_completion_ids SET cleared = ? WHERE item_id = ? AND completion_id = ?", changedCompletions);

			List<Object[]> visibility = new ArrayList<>();
			for (RetirementRoot root : after.retirementRoots) {
				if (!before.retirementRoots.contains(root)) visibility.add(new Object[]{root.item(), root.root()});
			}
			batch("INSERT INTO store_retirement_visibility (item_id, root_id) VALUES (?, ?)", visibility);
		}

		private long writeReceipts(JSONObject previous, JSONObject entry) throws SQLException {
			Set<String> old = receiptIds(previous.getJSONArray("receipts"));
			Set<String> retained = receiptIds(entry.getJSONArray("receipts"));
			List<Object[]> removed = new ArrayList<>(), added = new ArrayList<>();
			for (String id : old) if (!retained.contains(id)) removed.add(new Object[]{id});
			JSONArray receipts = entry.getJSONArray("receipts");
			long sequence = previous.getLong("receiptSequence");
			for (int i = 0; i < receipts.length(); i++) {
				JSONObject receipt = receipts.getJSONObject(i);
				String id = receipt.getString("opId");
				if (old.contains(id)) continue;
				JSONArray effects = receipt.optJSONArray("effects");
				added.add(new Object[]{id, receipt.getString("root"), ++sequence, receipt.getString("status"),
						receipt.getJSONObject("operation").toString(), effects == null ? null : effects.toString()});
			}
			batch("DELETE FROM store_receipts WHERE op_id = ?", removed);
			batch("INSERT INTO store_receipts (op_id, submitted_root, receipt_order, outcome, action_json, effects_json) "
					+ "VALUES (?, ?, ?, ?, ?, ?)", added);
			return sequence;
		}

		private static Set<String> receiptIds(JSONArray receipts) {
			Set<String> ids = new HashSet<>();
			for (int i = 0; i < receipts.length(); i++) ids.add(receipts.getJSONObject(i).getString("opId"));
			return ids;
		}

		<T> List<T> query(String sql, RowReader<T> reader, Object... values) throws SQLException {
			List<T> rows = new ArrayList<>();
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				bind(statement, values);
				try (ResultSet result = statement.executeQuery()) {
					while (result.next()) rows.add(reader.read(result));
				}
			}
			return rows;
		}

		void execute(String sql, Object... values) throws SQLException {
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
		Object[] parameters() {
			return new Object[]{name, note, due, oneShot, version, retiredBy, retirementTarget, id};
		}
	}

	private record LinkRow(String id, String parent, String child, int position) {
		Object[] parameters() { return new Object[]{parent, child, position, id}; }
	}

	private record EntryRow(String id, long since, long rateMinute, int usedOperations) {
		Object[] parameters() { return new Object[]{since, rateMinute, usedOperations, id}; }
	}

	private record CompletionKey(String item, String id) {}
	private record RetirementRoot(String item, String root) {}

	/** Comparable relational rows for computing the writes between two states. */
	private static final class Rows {
		final Map<String, ItemRow> items = new LinkedHashMap<>();
		final Map<String, LinkRow> links = new LinkedHashMap<>();
		final Map<String, EntryRow> entryPoints = new HashMap<>();
		final Map<CompletionKey, Boolean> completions = new LinkedHashMap<>();
		final Set<RetirementRoot> retirementRoots = new HashSet<>();
		final Set<String> retiredLinks = new TreeSet<>();

		static Rows from(JSONObject entry) {
			Rows rows = new Rows();
			JSONObject clears = entry.optJSONObject("completionClears");
			if (clears != null) for (String item : clears.keySet()) {
				for (String id : clears.getJSONObject(item).keySet()) rows.completions.put(new CompletionKey(item, id), true);
			}
			JSONArray items = entry.getJSONObject("graph").getJSONArray("items");
			for (int i = 0; i < items.length(); i++) rows.addItem(items.getJSONObject(i));
			JSONObject retired = entry.optJSONObject("retired");
			if (retired != null) for (String item : retired.keySet()) {
				JSONObject marker = retired.getJSONObject(item);
				rows.items.put(item, new ItemRow(item, null, null, null, true, null,
						marker.getString("opId"), marker.optString("actionItemId", item)));
				JSONArray roots = marker.optJSONArray("roots");
				if (roots != null) for (int i = 0; i < roots.length(); i++) rows.retirementRoots.add(new RetirementRoot(item, roots.getString(i)));
			}
			JSONObject entryPoints = entry.getJSONObject("entryPoints");
			for (String id : entryPoints.keySet()) {
				JSONObject point = entryPoints.getJSONObject(id);
				rows.entryPoints.put(id, new EntryRow(id, point.getLong("since"), point.getLong("rateMinute"),
						point.getInt("usedOperations")));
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
