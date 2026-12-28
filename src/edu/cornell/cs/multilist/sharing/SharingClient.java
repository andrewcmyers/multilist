package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** HTTP transport for the checklist server, following SharingProtocol. */
public final class SharingClient {
	private SharingClient() {}

	/** The server says an established checklist no longer exists. */
	public static final class ChecklistUnavailable extends IOException {
		private static final long serialVersionUID = 1L;

		private ChecklistUnavailable(Throwable cause) {
			super(cause.getMessage(), cause);
		}
	}

	/** The server did not accept the session: the user must sign in again. */
	public static final class SignInRequired extends IOException {
		private static final long serialVersionUID = 1L;

		private SignInRequired(Throwable cause) {
			super(cause.getMessage(), cause);
		}
	}

	/** The status and body of an HTTP response. */
	public static final class Response {
		/** The HTTP status. */
		public final int status;
		/** The body, which is empty if there was none. */
		public final String body;

		Response(int status, String body) {
			this.status = status;
			this.body = body;
		}
	}

	/** Validate a server address and return its canonical origin. */
	public static String origin(String input) throws IOException {
		try {
			return SharingProtocol.origin(input);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Validate a share URL and return the server that owns it. */
	public static String originOfLink(String input) throws IOException {
		try {
			return SharingProtocol.originOfLink(input);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Build the share URL from a validated server origin and item ID. */
	public static String link(String origin, Id id) {
		return SharingProtocol.link(origin, id);
	}

	/** Publish a checklist in the session token. */
	public static Snapshot publish(String link, String token, Snapshot graph) throws IOException {
		return snapshot(SharingProtocol.publish(link, token, graph));
	}

	/** Give an already-shared item its own published URL without sending its graph, in the session token. */
	public static Snapshot publishExisting(String link, String token) throws IOException {
		return snapshot(SharingProtocol.publishExisting(link, token));
	}

	/** Sign in to the server at origin and return the new session. */
	public static Session signIn(String origin, String email, String password) throws IOException {
		Response response = send(SharingProtocol.signIn(origin, email.trim(), password));
		try {
			return SharingProtocol.session(response.status, response.body);
		} catch (SharingException e) {
			// Wrong credentials are not an ended session.
			throw new IOException(e.getMessage(), e);
		}
	}

	/** Sign in to the server at origin with a pairing code from a device that is signed in, and return the new session. */
	public static Session redeem(String origin, String code) throws IOException {
		Response response = send(SharingProtocol.redeem(origin, code.trim()));
		try {
			return SharingProtocol.session(response.status, response.body);
		} catch (SharingException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/** Return a pairing code that signs another device in to the account of the session token. */
	public static Pairing pair(String origin, String token) throws IOException {
		Response response = send(SharingProtocol.pair(origin, token));
		try {
			return SharingProtocol.pairing(response.status, response.body);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Return the account of the session token on the server at origin. */
	public static Account account(String origin, String token) throws IOException {
		Response response = send(SharingProtocol.account(origin, token));
		try {
			return SharingProtocol.account(response.status, response.body);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Ask the server at origin to email a password reset code to email. Throws IOException with the server's reason if it cannot. */
	public static void forgotPassword(String origin, String email) throws IOException {
		Response response = send(SharingProtocol.forgotPassword(origin, email.trim()));
		try {
			SharingProtocol.acknowledged(response.status, response.body);
		} catch (SharingException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/**
	 * Set the password of the account of email on the server at origin to password with the reset
	 * code that the server emailed, which ends the account's sessions, and return a new session.
	 */
	public static Session resetPassword(String origin, String email, String code, String password) throws IOException {
		Response response = send(SharingProtocol.resetPassword(origin, email.trim(), code.trim(), password));
		try {
			return SharingProtocol.session(response.status, response.body);
		} catch (SharingException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/** Change the password of the account of the session token on the server at origin from current to password. */
	public static void changePassword(String origin, String token, String current, String password) throws IOException {
		Response response = send(SharingProtocol.changePassword(origin, token, current, password));
		try {
			SharingProtocol.acknowledged(response.status, response.body);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Ask the server at origin to end the session token. */
	public static void signOut(String origin, String token) throws IOException {
		send(SharingProtocol.signOut(origin, token));
	}

	/** Fetch one published graph using its share URL. */
	public static Snapshot fetch(String link) throws IOException {
		return snapshot(SharingProtocol.fetch(link));
	}

	/** Submit ordered actions and fetch the confirmed snapshot and outcomes. */
	public static JSONObject sync(String link, List<? extends Action> operations, String token)
			throws IOException, JSONException {
		return sync(link, operations, token, null);
	}

	/** Submit actions in the session token, if not null, and request a download since the last confirmed cursor. */
	public static JSONObject sync(String link, List<? extends Action> operations, String token, String cursor)
			throws IOException, JSONException {
		@SuppressWarnings("unchecked")
		List<Action> actions = (List<Action>) operations;
		Response response = send(SharingProtocol.sync(link, actions, token, cursor));
		try {
			return new JSONObject(SharingProtocol.response(response.status, response.body).toString());
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/** Send an HTTP request and return the response, read within the size limits of SharingProtocol. */
	public static Response send(HttpRequest request) throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new URL(request.url).openConnection();
		connection.setRequestMethod(request.method);
		connection.setInstanceFollowRedirects(false);
		connection.setConnectTimeout(4000);
		connection.setReadTimeout(5000);
		connection.setRequestProperty("Accept", "application/json");
		if (request.authorization != null) {
			connection.setRequestProperty("Authorization", "Bearer " + request.authorization);
		}
		try {
			if (request.body != null) {
				byte[] bytes = request.body.getBytes(StandardCharsets.UTF_8);
				connection.setDoOutput(true);
				connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
				connection.setFixedLengthStreamingMode(bytes.length);
				try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
			}
			int status = connection.getResponseCode();
			if (status >= 200 && status < 300) {
				return new Response(status, read(connection.getInputStream(), SharingProtocol.MAX_RESPONSE));
			}
			InputStream error = connection.getErrorStream();
			String body = "";
			if (error != null) {
				try {
					body = read(error, SharingProtocol.MAX_ERROR_RESPONSE);
				} catch (IOException ignored) {
					// The status alone describes the failure.
				}
			}
			return new Response(status, body);
		} finally {
			connection.disconnect();
		}
	}

	/** Send a publish or fetch request and return the checklist in its response. */
	private static Snapshot snapshot(HttpRequest request) throws IOException {
		Response response = send(request);
		try {
			return SharingProtocol.snapshot(response.status, response.body);
		} catch (SharingException e) {
			throw failure(e);
		}
	}

	/**
	 * Return a sharing failure as an IOException: a ChecklistUnavailable if the checklist no longer
	 * exists, or a SignInRequired if the server did not accept the session.
	 */
	private static IOException failure(SharingException e) {
		if (e instanceof edu.cornell.cs.multilist.sharing.ChecklistUnavailable) return new ChecklistUnavailable(e);
		if (e instanceof NotSignedIn) return new SignInRequired(e);
		return new IOException(e.getMessage(), e);
	}

	/** Read and close a response body of at most limit bytes. */
	private static String read(InputStream response, int limit) throws IOException {
		try (InputStream in = response; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
			byte[] buffer = new byte[8192];
			int count;
			while ((count = in.read(buffer)) != -1) {
				if (bytes.size() + count > limit) throw new IOException("The server response is too large.");
				bytes.write(buffer, 0, count);
			}
			return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
		}
	}
}
