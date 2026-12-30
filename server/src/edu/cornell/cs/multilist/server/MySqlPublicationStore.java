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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONObject;

/**
 * InnoDB-backed transactions on the global store of mysql-schema.sql. Each request reads the rows
 * it needs by key. A request that writes runs in a SERIALIZABLE transaction, so the database sees
 * every read and orders conflicting requests, and one that loses a deadlock is run again. A
 * read-only request reads a consistent snapshot without locks. This assumes that one
 * server process uses the database: at startup it clears the stamps left in flight.
 */
final class MySqlPublicationStore implements PublicationStore {
	private static final int MAX_ATTEMPTS = 8;
	private static final int MAX_RECEIPTS = 2048;
	/** The most keys in one IN list. */
	private static final int CHUNK = 500;
	private static final String ITEM_COLUMNS =
			"item_id, name, note, due_ms, one_shot, annotation, item_version, retired_by, retirement_target, owner_id, size_bytes, stamp";
	private static final String LINK_COLUMNS = "link_id, parent_id, child_id, position_no, owner_id, stamp";
	private static final String USER_COLUMNS = "user_id, email, password_hash, quota_bytes, admin, created_ms";
	/** Sessions record a use only after this long, so that not every request writes. */
	private static final long USE_GRANULARITY = 24 * 60 * 60 * 1000L;
	private final MySqlConnector connector;
	private String storeId;

	private MySqlPublicationStore(MySqlConnector connector) {
		this.connector = connector;
	}

	/** Connect with the configuration's MySQL settings, check the schema, and create the state row on first use. */
	static MySqlPublicationStore fromConfig(ServerConfig config) throws IOException, SQLException {
		MySqlPublicationStore store = new MySqlPublicationStore(MySqlConnector.fromConfig(config));
		try (Connection connection = store.connector.connect()) {
			for (String check : List.of("SELECT store_id, last_stamp FROM store_state LIMIT 0",
					"SELECT stamp FROM store_stamps LIMIT 0", "SELECT owner_id, stamp FROM store_links LIMIT 0",
					"SELECT owner_id, size_bytes, annotation FROM store_items LIMIT 0", "SELECT " + USER_COLUMNS + " FROM account_users LIMIT 0",
					"SELECT email FROM account_signups LIMIT 0", "SELECT reason FROM store_receipts LIMIT 0", "SELECT token_hash FROM account_sessions LIMIT 0",
					"SELECT code_hash FROM account_pairings LIMIT 0", "SELECT item_id FROM account_shared_lists LIMIT 0",
					"SELECT email FROM account_resets LIMIT 0")) {
				try (PreparedStatement statement = connection.prepareStatement(check)) {
					statement.executeQuery().close();
				}
			}
		} catch (SQLException e) {
			throw new SQLException("Could not open MySQL storage. Check the mysql settings, credentials, and that "
					+ "server/mysql-schema.sql has been applied, with server/mysql-annotations-migration.sql for a database made "
					+ "before annotations.", e.getSQLState(), e.getErrorCode(), e);
		}
		store.initialize();
		return store;
	}

	/** Create the state row if there is none, read the store's ID, and clear stamps left in flight by an earlier process. */
	private void initialize() throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "INSERT IGNORE INTO store_state (id, store_id, last_stamp) VALUES (1, ?, 0)", Id.random());
			storeId = query(connection, "SELECT store_id FROM store_state WHERE id = 1", r -> id(r, 1)).get(0).toString();
			execute(connection, "DELETE FROM store_stamps");
		}
	}

	/** Open a connection whose statements commit on their own and read without locks. */
	private Connection autocommit() throws SQLException {
		Connection connection = connector.connect();
		connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
		connection.setAutoCommit(true);
		return connection;
	}

	@Override public String storeId() { return storeId; }

	@Override
	public long watermark() throws SQLException {
		try (Connection connection = autocommit()) {
			// One statement reads the counter and the stamps in flight consistently.
			return query(connection, "SELECT COALESCE((SELECT MIN(stamp) FROM store_stamps) - 1, last_stamp) "
					+ "FROM store_state WHERE id = 1", r -> r.getLong(1)).get(0);
		}
	}

	@Override
	public long[] totals() throws SQLException {
		try (Connection connection = autocommit()) {
			return query(connection, "SELECT (SELECT COUNT(*) FROM store_items WHERE retired_by IS NULL), "
					+ "(SELECT COUNT(*) FROM store_links)", r -> new long[] {r.getLong(1), r.getLong(2)}).get(0);
		}
	}

	@Override
	public User userByEmail(String email) throws SQLException {
		return user("SELECT " + USER_COLUMNS + " FROM account_users WHERE email = ?", email);
	}

	@Override
	public User userById(Id id) throws SQLException {
		return user("SELECT " + USER_COLUMNS + " FROM account_users WHERE user_id = ?", id);
	}

	private User user(String sql, Object key) throws SQLException {
		try (Connection connection = autocommit()) {
			List<User> users = query(connection, sql, MySqlPublicationStore::user, key);
			return users.isEmpty() ? null : users.get(0);
		}
	}

	private static User user(ResultSet r) throws SQLException {
		return new User(id(r, 1), r.getString(2), r.getString(3), r.getLong(4), r.getBoolean(5), r.getLong(6));
	}

	@Override
	public boolean addUser(User user) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "INSERT INTO account_users (" + USER_COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?)", user.id(),
					user.email(), user.passwordHash(), user.quota(), user.admin(), user.created());
			return true;
		} catch (java.sql.SQLIntegrityConstraintViolationException e) {
			return false;
		}
	}

	@Override
	public boolean setQuota(String email, long quota) throws SQLException {
		try (Connection connection = autocommit();
				PreparedStatement statement = connection.prepareStatement(
						"UPDATE account_users SET quota_bytes = ? WHERE email = ?")) {
			bind(statement, new Object[] {quota, email});
			return statement.executeUpdate() > 0;
		}
	}

	@Override
	public Signup signup(String email) throws SQLException {
		try (Connection connection = autocommit()) {
			List<Signup> rows = query(connection, "SELECT email, password_hash, code_hash, expires_ms, attempts "
					+ "FROM account_signups WHERE email = ?",
					r -> new Signup(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getInt(5)), email);
			return rows.isEmpty() ? null : rows.get(0);
		}
	}

	@Override
	public void putSignup(Signup signup) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "REPLACE INTO account_signups (email, password_hash, code_hash, expires_ms, attempts) "
					+ "VALUES (?, ?, ?, ?, ?)", signup.email(), signup.passwordHash(), signup.codeHash(), signup.expires(),
					signup.attempts());
		}
	}

	@Override
	public void removeSignup(String email) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "DELETE FROM account_signups WHERE email = ?", email);
		}
	}

	@Override
	public Reset reset(String email) throws SQLException {
		try (Connection connection = autocommit()) {
			List<Reset> rows = query(connection, "SELECT email, code_hash, expires_ms, attempts FROM account_resets WHERE email = ?",
					r -> new Reset(r.getString(1), r.getString(2), r.getLong(3), r.getInt(4)), email);
			return rows.isEmpty() ? null : rows.get(0);
		}
	}

	@Override
	public void putReset(Reset reset) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "REPLACE INTO account_resets (email, code_hash, expires_ms, attempts) VALUES (?, ?, ?, ?)",
					reset.email(), reset.codeHash(), reset.expires(), reset.attempts());
		}
	}

	@Override
	public void removeReset(String email) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "DELETE FROM account_resets WHERE email = ?", email);
		}
	}

	@Override
	public boolean setPassword(Id userId, String passwordHash, boolean signOut) throws SQLException {
		try (Connection connection = connector.connect()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			connection.setAutoCommit(false);
			try {
				List<String> emails = query(connection, "SELECT email FROM account_users WHERE user_id = ? FOR UPDATE",
						r -> r.getString(1), userId);
				if (emails.isEmpty()) {
					connection.rollback();
					return false;
				}
				execute(connection, "UPDATE account_users SET password_hash = ? WHERE user_id = ?", passwordHash, userId);
				if (signOut) {
					execute(connection, "DELETE FROM account_sessions WHERE user_id = ?", userId);
					execute(connection, "DELETE FROM account_pairings WHERE user_id = ?", userId);
					execute(connection, "DELETE FROM account_resets WHERE email = ?", emails.get(0));
				}
				connection.commit();
				return true;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	@Override
	public void addSession(String tokenHash, Id userId, long now) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "INSERT INTO account_sessions (token_hash, user_id, created_ms, used_ms) VALUES (?, ?, ?, ?)",
					tokenHash, userId, now, now);
		}
	}

	@Override
	public User sessionUser(String tokenHash, long now, long notUsedSince) throws SQLException {
		try (Connection connection = autocommit()) {
			List<Long> used = query(connection, "SELECT used_ms FROM account_sessions WHERE token_hash = ?",
					r -> r.getLong(1), tokenHash);
			if (used.isEmpty()) return null;
			if (used.get(0) < notUsedSince) {
				execute(connection, "DELETE FROM account_sessions WHERE token_hash = ?", tokenHash);
				return null;
			}
			if (now - used.get(0) >= USE_GRANULARITY) {
				execute(connection, "UPDATE account_sessions SET used_ms = ? WHERE token_hash = ?", now, tokenHash);
			}
			List<User> users = query(connection, "SELECT u." + USER_COLUMNS.replace(", ", ", u.")
					+ " FROM account_users u JOIN account_sessions s ON s.user_id = u.user_id WHERE s.token_hash = ?",
					MySqlPublicationStore::user, tokenHash);
			return users.isEmpty() ? null : users.get(0);
		}
	}

	@Override
	public void addPairing(String codeHash, Id userId, long expires) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "INSERT INTO account_pairings (code_hash, user_id, expires_ms) VALUES (?, ?, ?)",
					codeHash, userId, expires);
		}
	}

	@Override
	public Id takePairing(String codeHash, long now) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "DELETE FROM account_pairings WHERE expires_ms < ?", now);
			List<Id> users = query(connection, "SELECT user_id FROM account_pairings WHERE code_hash = ?",
					r -> id(r, 1), codeHash);
			if (users.isEmpty()) return null;
			// Of concurrent requests with the same code, only the one whose delete removes it signs in.
			try (PreparedStatement delete = connection.prepareStatement("DELETE FROM account_pairings WHERE code_hash = ?")) {
				bind(delete, new Object[] {codeHash});
				return delete.executeUpdate() == 1 ? users.get(0) : null;
			}
		}
	}

	@Override
	public void removeSession(String tokenHash) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "DELETE FROM account_sessions WHERE token_hash = ?", tokenHash);
		}
	}

	@Override
	public List<Id> sharedLists(Id userId) throws SQLException {
		try (Connection connection = autocommit()) {
			return query(connection, "SELECT item_id FROM account_shared_lists WHERE user_id = ? ORDER BY added_ms, item_id",
					r -> id(r, 1), userId);
		}
	}

	@Override
	public void addSharedList(Id userId, Id itemId, long now) throws SQLException {
		try (Connection connection = autocommit()) {
			execute(connection, "INSERT IGNORE INTO account_shared_lists (user_id, item_id, added_ms) VALUES (?, ?, ?)",
					userId, itemId, now);
		}
	}

	@Override
	public void removeSharedLists(Id userId, Collection<Id> itemIds) throws SQLException {
		try (Connection connection = autocommit()) {
			for (Id itemId : itemIds) {
				execute(connection, "DELETE FROM account_shared_lists WHERE user_id = ? AND item_id = ?", userId, itemId);
			}
		}
	}

	@Override
	public long usage(Id userId) throws SQLException {
		try (Connection connection = autocommit()) {
			return query(connection, "SELECT (SELECT COALESCE(SUM(size_bytes), 0) FROM store_items "
					+ "WHERE owner_id = ? AND retired_by IS NULL) + ? * (SELECT COUNT(*) FROM store_links WHERE owner_id = ?)",
					r -> r.getLong(1), userId, StoreRows.LINK_BYTES, userId).get(0);
		}
	}

	@Override
	public JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		for (int attempt = 1; ; attempt++) {
			long stamp = write ? allocate() : 0;
			try {
				SqlView view = runTransaction(write, stamp, request);
				if (view.wroteReceipts) pruneReceipts();
				return view.reply;
			} catch (SQLException e) {
				release(stamp);
				// A communication error during commit is ambiguous. Leave that retry to the client.
				boolean retryable = "40001".equals(e.getSQLState()) || e.getErrorCode() == 1205;
				if (!retryable || attempt >= MAX_ATTEMPTS) throw e;
				try {
					Thread.sleep(ThreadLocalRandom.current().nextInt(1, 5 << attempt));
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw e;
				}
			} catch (IOException | RequestFailure | RuntimeException e) {
				release(stamp);
				throw e;
			}
		}
	}

	private SqlView runTransaction(boolean write, long stamp, Request request)
			throws IOException, SQLException, RequestFailure {
		try (Connection connection = connector.connect()) {
			// Writers hold their locks until they commit, so the order of commits is a serial order, and
			// the snapshot that a read-only transaction reads without locks is a state in that order.
			connection.setTransactionIsolation(write ? Connection.TRANSACTION_SERIALIZABLE
					: Connection.TRANSACTION_REPEATABLE_READ);
			connection.setReadOnly(!write);
			connection.setAutoCommit(false);
			try {
				SqlView view = new SqlView(connection, write, stamp);
				view.reply = request.apply(view);
				if (write) execute(connection, "DELETE FROM store_stamps WHERE stamp = ?", stamp);
				connection.commit();
				return view;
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

	/** Take the next stamp and record it as in flight, in a transaction of its own. */
	private long allocate() throws SQLException {
		try (Connection connection = connector.connect()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			connection.setAutoCommit(false);
			try {
				execute(connection, "UPDATE store_state SET last_stamp = LAST_INSERT_ID(last_stamp + 1) WHERE id = 1");
				long stamp = query(connection, "SELECT LAST_INSERT_ID()", r -> r.getLong(1)).get(0);
				execute(connection, "INSERT INTO store_stamps (stamp) VALUES (?)", stamp);
				connection.commit();
				return stamp;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	/** Remove the stamp of a failed attempt from those in flight, if it has one. Its transaction wrote nothing. */
	private void release(long stamp) {
		if (stamp == 0) return;
		try (Connection connection = autocommit()) {
			execute(connection, "DELETE FROM store_stamps WHERE stamp = ?", stamp);
		} catch (SQLException e) {
			// The watermark stays below the stamp, which only makes deltas larger, until the server restarts.
			System.err.println("Could not release stamp " + stamp + " (" + e.getSQLState() + "/" + e.getErrorCode() + ")");
		}
	}

	/** Keep only the newest receipts. This needs no serializability, so it runs outside the request's transaction. */
	private void pruneReceipts() {
		try (Connection connection = autocommit()) {
			Long newest = query(connection, "SELECT MAX(receipt_order) FROM store_receipts", r -> r.getObject(1, Long.class)).get(0);
			if (newest != null && newest > MAX_RECEIPTS) {
				execute(connection, "DELETE FROM store_receipts WHERE receipt_order <= ?", newest - MAX_RECEIPTS);
			}
		} catch (SQLException e) {
			System.err.println("Could not prune receipts (" + e.getSQLState() + "/" + e.getErrorCode() + ")");
		}
	}

	/** Reads and writes within one JDBC transaction. */
	private static final class SqlView implements View {
		private final Connection connection;
		private final boolean write;
		private final long stamp;
		private JSONObject reply;
		private boolean wroteReceipts;

		private SqlView(Connection connection, boolean write, long stamp) {
			this.connection = connection;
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
		public Map<Id, ItemRow> items(Collection<Id> ids) throws SQLException {
			Map<Id, ItemRow> found = new HashMap<>();
			for (ItemRow row : select("SELECT " + ITEM_COLUMNS + " FROM store_items WHERE item_id IN ", "", ids, r ->
					new ItemRow(id(r, 1), r.getString(2), r.getString(3), r.getObject(4, Long.class), r.getBoolean(5),
							r.getBoolean(6), id(r, 7), id(r, 8), id(r, 9), id(r, 10), r.getInt(11), r.getLong(12)))) {
				found.put(row.id(), row);
			}
			return found;
		}

		@Override
		public List<CompletionRow> completions(Collection<Id> ids) throws SQLException {
			return select("SELECT item_id, completion_id, cleared FROM store_completion_ids WHERE item_id IN ", "", ids,
					r -> new CompletionRow(id(r, 1), id(r, 2), r.getBoolean(3)));
		}

		@Override
		public List<LinkRow> linksFrom(Collection<Id> parents) throws SQLException {
			List<LinkRow> rows = select("SELECT " + LINK_COLUMNS + " FROM store_links WHERE parent_id IN ", "", parents,
					MySqlPublicationStore::link);
			rows.sort((left, right) -> {
				int parent = left.parent().compareTo(right.parent());
				if (parent != 0) return parent;
				int position = Integer.compare(left.position(), right.position());
				return position != 0 ? position : left.id().compareTo(right.id());
			});
			return rows;
		}

		@Override
		public List<LinkRow> linksTo(Collection<Id> children) throws SQLException {
			return select("SELECT " + LINK_COLUMNS + " FROM store_links WHERE child_id IN ", "", children,
					MySqlPublicationStore::link);
		}

		@Override
		public List<LinkRow> links(Collection<Id> ids) throws SQLException {
			return select("SELECT " + LINK_COLUMNS + " FROM store_links WHERE link_id IN ", "", ids, MySqlPublicationStore::link);
		}

		@Override
		public Set<Id> retiredLinks(Collection<Id> ids) throws SQLException {
			return new HashSet<>(select("SELECT link_id FROM store_retired_links WHERE link_id IN ", "", ids,
					r -> id(r, 1)));
		}

		@Override
		public Map<Id, EntryRow> entryPoints(Collection<Id> ids) throws SQLException {
			Map<Id, EntryRow> found = new HashMap<>();
			for (EntryRow row : select("SELECT item_id, since_ms, rate_minute, used_operations FROM store_entry_points "
					+ "WHERE item_id IN ", "", ids, r -> new EntryRow(id(r, 1), r.getLong(2), r.getLong(3), r.getInt(4)))) {
				found.put(row.id(), row);
			}
			return found;
		}

		@Override
		public EntryRow lockEntryPoint(Id id) throws SQLException {
			if (!write) throw new IllegalStateException("A read-only transaction takes no locks.");
			List<EntryRow> rows = query(connection, "SELECT item_id, since_ms, rate_minute, used_operations "
					+ "FROM store_entry_points WHERE item_id = ? FOR UPDATE",
					r -> new EntryRow(id(r, 1), r.getLong(2), r.getLong(3), r.getInt(4)), id);
			return rows.isEmpty() ? null : rows.get(0);
		}

		@Override
		public Map<Id, Long> retirementsVisibleTo(Id root) throws SQLException {
			Map<Id, Long> found = new TreeMap<>();
			query(connection, "SELECT v.item_id, i.stamp FROM store_retirement_visibility v "
					+ "JOIN store_items i ON i.item_id = v.item_id WHERE v.root_id = ?", r -> found.put(id(r, 1), r.getLong(2)), root);
			return found;
		}

		@Override
		public Map<Id, Receipt> receipts(Collection<Id> opIds) throws SQLException {
			Map<Id, Receipt> found = new HashMap<>();
			for (Receipt receipt : select("SELECT op_id, submitted_root, outcome, reason, action_json, effects_json "
					+ "FROM store_receipts WHERE op_id IN ", "", opIds,
					r -> new Receipt(id(r, 1), id(r, 2), r.getString(3), r.getString(4), r.getString(5),
							r.getString(6)))) {
				found.put(receipt.opId(), receipt);
			}
			return found;
		}

		/** Run prefix with an IN list of keys, in chunks, followed by suffix. */
		private <T> List<T> select(String prefix, String suffix, Collection<Id> keys, RowReader<T> reader)
				throws SQLException {
			List<T> rows = new ArrayList<>();
			List<Id> distinct = new ArrayList<>(new LinkedHashSet<>(keys));
			for (int start = 0; start < distinct.size(); start += CHUNK) {
				List<Id> chunk = distinct.subList(start, Math.min(distinct.size(), start + CHUNK));
				String sql = prefix + "(" + String.join(", ", Collections.nCopies(chunk.size(), "?")) + ")" + suffix;
				rows.addAll(query(connection, sql, reader, chunk.toArray()));
			}
			return rows;
		}

		@Override
		public void write(Changes changes) throws SQLException {
			if (!write) throw new IllegalStateException("A read-only transaction cannot write.");
			List<Object[]> newItems = new ArrayList<>(), changedItems = new ArrayList<>();
			for (ItemRow row : changes.newItems) newItems.add(itemParameters(row));
			for (ItemRow row : changes.changedItems) changedItems.add(itemParameters(row));
			batch("INSERT INTO store_items (name, note, due_ms, one_shot, annotation, item_version, retired_by, retirement_target, "
					+ "owner_id, size_bytes, stamp, item_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", newItems);
			batch("UPDATE store_items SET name = ?, note = ?, due_ms = ?, one_shot = ?, annotation = ?, item_version = ?, retired_by = ?, "
					+ "retirement_target = ?, owner_id = ?, size_bytes = ?, stamp = ? WHERE item_id = ?", changedItems);

			List<Object[]> newEntries = new ArrayList<>(), changedEntries = new ArrayList<>();
			for (EntryRow row : changes.newEntryPoints) {
				newEntries.add(new Object[] {row.since(), row.rateMinute(), row.usedOperations(), row.id()});
			}
			for (EntryRow row : changes.changedEntryPoints) {
				changedEntries.add(new Object[] {row.rateMinute(), row.usedOperations(), row.id()});
			}
			batch("INSERT INTO store_entry_points (since_ms, rate_minute, used_operations, item_id) VALUES (?, ?, ?, ?)", newEntries);
			batch("UPDATE store_entry_points SET rate_minute = ?, used_operations = ? WHERE item_id = ?", changedEntries);

			List<Object[]> removedLinks = new ArrayList<>(), newLinks = new ArrayList<>(), movedLinks = new ArrayList<>();
			for (Id id : changes.removedLinks) removedLinks.add(new Object[] {id});
			for (LinkRow row : changes.newLinks) {
				newLinks.add(new Object[] {row.parent(), row.child(), row.position(), row.owner(), row.stamp(), row.id()});
			}
			for (LinkRow row : changes.movedLinks) movedLinks.add(new Object[] {row.parent(), row.child(), row.position(), row.id()});
			batch("DELETE FROM store_links WHERE link_id = ?", removedLinks);
			batch("INSERT INTO store_links (parent_id, child_id, position_no, owner_id, stamp, link_id) "
					+ "VALUES (?, ?, ?, ?, ?, ?)", newLinks);
			batch("UPDATE store_links SET parent_id = ?, child_id = ?, position_no = ? WHERE link_id = ?", movedLinks);
			List<Object[]> retiredLinks = new ArrayList<>();
			for (Id id : changes.retiredLinks) retiredLinks.add(new Object[] {id});
			batch("INSERT INTO store_retired_links (link_id) VALUES (?)", retiredLinks);

			List<Object[]> removed = new ArrayList<>(), added = new ArrayList<>(), changed = new ArrayList<>();
			for (CompletionRow row : changes.removedCompletions) removed.add(new Object[] {row.item(), row.completionId()});
			for (CompletionRow row : changes.newCompletions) added.add(new Object[] {row.cleared(), row.item(), row.completionId()});
			for (CompletionRow row : changes.changedCompletions) changed.add(new Object[] {row.cleared(), row.item(), row.completionId()});
			batch("DELETE FROM store_completion_ids WHERE item_id = ? AND completion_id = ?", removed);
			batch("INSERT INTO store_completion_ids (cleared, item_id, completion_id) VALUES (?, ?, ?)", added);
			batch("UPDATE store_completion_ids SET cleared = ? WHERE item_id = ? AND completion_id = ?", changed);

			List<Object[]> visibility = new ArrayList<>();
			for (VisibilityRow row : changes.visibility) visibility.add(new Object[] {row.item(), row.root()});
			batch("INSERT INTO store_retirement_visibility (item_id, root_id) VALUES (?, ?)", visibility);

			List<Object[]> receipts = new ArrayList<>();
			for (Receipt receipt : changes.receipts) {
				receipts.add(new Object[] {receipt.opId(), receipt.root(), receipt.status(), receipt.reason(),
						receipt.operation(), receipt.effects()});
			}
			batch("INSERT INTO store_receipts (op_id, submitted_root, outcome, reason, action_json, effects_json) "
					+ "VALUES (?, ?, ?, ?, ?, ?)", receipts);
			wroteReceipts |= !receipts.isEmpty();
		}

		private static Object[] itemParameters(ItemRow row) {
			return new Object[] {row.name(), row.note(), row.due(), row.oneShot(), row.annotation(), row.version(), row.retiredBy(),
					row.retirementTarget(), row.owner(), row.size(), row.stamp(), row.id()};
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
	}

	private static LinkRow link(ResultSet r) throws SQLException {
		return new LinkRow(id(r, 1), id(r, 2), id(r, 3), r.getInt(4), id(r, 5), r.getLong(6));
	}

	/** Maps a query result while its statement is open. */
	private interface RowReader<T> {
		T read(ResultSet row) throws SQLException;
	}

	private static <T> List<T> query(Connection connection, String sql, RowReader<T> reader, Object... values)
			throws SQLException {
		List<T> rows = new ArrayList<>();
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			bind(statement, values);
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) rows.add(reader.read(result));
			}
		}
		return rows;
	}

	private static void execute(Connection connection, String sql, Object... values) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			bind(statement, values);
			statement.executeUpdate();
		}
	}

	/** Bind values to the parameters of statement, each ID as its 16 bytes. */
	private static void bind(PreparedStatement statement, Object[] values) throws SQLException {
		for (int i = 0; i < values.length; i++) {
			Object value = values[i];
			statement.setObject(i + 1, value instanceof Id id ? id.toBytes() : value);
		}
	}

	/** Return the ID in the BINARY(16) column of row, or null. */
	private static Id id(ResultSet row, int column) throws SQLException {
		byte[] bytes = row.getBytes(column);
		return bytes == null ? null : Id.of(bytes);
	}
}
