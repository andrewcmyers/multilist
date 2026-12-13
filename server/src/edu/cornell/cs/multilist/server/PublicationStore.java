package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.sql.SQLException;
import org.json.JSONObject;

/**
 * Transaction boundary for the server's state: one global graph of items and the records kept
 * with it. The state is a JSON object with these fields:
 * <ul>
 * <li>{@code graph}: every live item, as {@code Wire.itemStore} encodes them.
 * <li>{@code entryPoints}: by item ID, the items that requests have named, each with
 *     {@code since}, {@code rateMinute}, and {@code usedOperations}.
 * <li>{@code retired}: by item ID, the retired one-shot items, each with {@code opId},
 *     {@code actionItemId}, and {@code roots}, the entry points that could see it.
 * <li>{@code completionClears}: by item ID, the completion IDs that were cleared.
 * <li>{@code retiredLinks}: the IDs of removed links.
 * <li>{@code receipts}: the outcomes of recent operations, oldest first.
 * <li>{@code revision} and {@code journal}: see SyncJournal.
 * </ul>
 * A read-only transaction may omit completionClears, retiredLinks, and receipts.
 */
interface PublicationStore {

	/**
	 * Run a request and return its result after committing its changes. A request in a read-only
	 * transaction may return null to ask to be run again in a transaction that writes.
	 */
	JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure;

	/** A request whose reads and writes belong to one transaction. */
	interface Request {
		JSONObject apply(View view) throws IOException, SQLException, RequestFailure;
	}

	/** The state within a transaction. */
	interface View {
		/** Return whether the transaction may write. */
		boolean writes();

		/** Return the state, locked against other writers if the transaction writes. */
		JSONObject load() throws SQLException;

		/** Replace previous, the state that load returned, with next. Requires a transaction that writes. */
		void update(JSONObject previous, JSONObject next) throws SQLException;
	}
}
