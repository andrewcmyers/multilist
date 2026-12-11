package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** Transaction boundary for operations on published checklists. */
interface PublicationStore {

	/** Run a request and return its result after committing its changes. */
	JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure;

	/** A request whose reads and writes belong to one transaction. */
	interface Request {
		JSONObject apply(View view) throws IOException, SQLException, RequestFailure;
	}

	/** Publication metadata and working graph records within a transaction. */
	interface View {
		String sourceOf(String root) throws SQLException;
		Set<String> rootsOf(String source) throws SQLException;
		int rootCount() throws SQLException;
		Map<String, String> itemOwners(Set<String> items) throws SQLException;
		JSONObject load(String source) throws SQLException;
		void create(String source, JSONObject entry) throws SQLException;
		void registerRoot(String root, String source) throws SQLException;
		void update(String source, JSONObject previous, JSONObject entry) throws SQLException;
	}
}
