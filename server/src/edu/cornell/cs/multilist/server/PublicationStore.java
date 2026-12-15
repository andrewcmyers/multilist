package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import edu.cornell.cs.multilist.server.StoreRows.Changes;
import edu.cornell.cs.multilist.server.StoreRows.CompletionRow;
import edu.cornell.cs.multilist.server.StoreRows.EntryRow;
import edu.cornell.cs.multilist.server.StoreRows.ItemRow;
import edu.cornell.cs.multilist.server.StoreRows.LinkRow;
import edu.cornell.cs.multilist.server.StoreRows.Receipt;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/**
 * Transactions on the server's state, one global graph of items with the records kept with it,
 * stored as the rows of StoreRows. A transaction reads rows by key as it needs them, so the store
 * sees every read, and requests are serializable: a transaction that writes holds locks on what
 * it reads and writes until it commits, and a read-only one reads the state that the transactions
 * committed before it began left. The store also keeps the users, as an AccountStore.
 */
interface PublicationStore extends AccountStore {

	/**
	 * Run a request and return its result after committing its changes, retrying it from the start
	 * if a conflict with a concurrent transaction aborts it. A request in a read-only transaction
	 * may return null to ask to be run again in a transaction that writes.
	 */
	JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure;

	/**
	 * Return the watermark: a stamp such that every transaction stamped with it or less has
	 * committed. It is read without locks, outside any transaction.
	 */
	long watermark() throws SQLException;

	/** Return the numbers of live items and of links, read without locks, outside any transaction. */
	long[] totals() throws SQLException;

	/** Return the store's random ID, which distinguishes its cursors from those of other stores. */
	String storeId();

	/** A request whose reads and writes belong to one transaction. */
	interface Request {
		JSONObject apply(View view) throws IOException, SQLException, RequestFailure;
	}

	/** Reads and writes within a transaction. */
	interface View {
		/** Return whether the transaction may write. */
		boolean writes();

		/** Return this attempt's stamp. Requires a transaction that writes. */
		long stamp();

		/** Return the rows, live or retired, of the items with the given IDs that exist. */
		Map<Id, ItemRow> items(Collection<Id> ids) throws SQLException;

		/** Return the completion IDs of the given items. */
		List<CompletionRow> completions(Collection<Id> items) throws SQLException;

		/** Return the links from the given parents, ordered by parent and position. */
		List<LinkRow> linksFrom(Collection<Id> parents) throws SQLException;

		/** Return the links to the given children. */
		List<LinkRow> linksTo(Collection<Id> children) throws SQLException;

		/** Return the live links with the given IDs. */
		List<LinkRow> links(Collection<Id> ids) throws SQLException;

		/** Return which of the given link IDs belong to removed links. */
		Set<Id> retiredLinks(Collection<Id> ids) throws SQLException;

		/** Return the entry points among the given items. */
		Map<Id, EntryRow> entryPoints(Collection<Id> ids) throws SQLException;

		/**
		 * Return the entry point id, or null if it is not one, locking it against other writers until
		 * the transaction ends. Requires a transaction that writes.
		 */
		EntryRow lockEntryPoint(Id id) throws SQLException;

		/** Return the retired items that the entry point root could see, with their stamps. */
		Map<Id, Long> retirementsVisibleTo(Id root) throws SQLException;

		/** Return the receipts of the given operations. */
		Map<Id, Receipt> receipts(Collection<Id> opIds) throws SQLException;

		/** Make the changes, as part of the transaction. Requires a transaction that writes. */
		void write(Changes changes) throws SQLException;
	}
}
