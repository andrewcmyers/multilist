package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** HTTP transport for the trusted-server prototype. */
public final class SharingClient {
	private static final Charset UTF8 = Charset.forName("UTF-8");
	private static final String ROOT_PATH = "/multilist/";
	private static final int MAX_RESPONSE = 4 * 1024 * 1024;
	private static final int MAX_ERROR_RESPONSE = 2048;

	private SharingClient() {}

	/** The server says an established checklist no longer exists. */
	public static final class ChecklistUnavailable extends IOException {
		private static final long serialVersionUID = 1L;

		/** Describe the unavailable publication to the caller. */
		private ChecklistUnavailable() {
			super("This published checklist is unavailable.");
		}
	}

	/** Validate a server address and return its canonical origin. */
	public static String origin(String input) throws IOException {
		URI uri = uri(input);
		String path = uri.getRawPath();
		if (path != null && !path.isEmpty() && !path.equals("/")) {
			throw new IOException("Enter a server address, without an item link.");
		}
		return origin(uri);
	}

	/** Validate a share URL and return the server that owns it. */
	public static String originOfLink(String input) throws IOException {
		URI uri = uri(input);
		String path = uri.getRawPath();
		try {
			if (path == null || !path.startsWith(ROOT_PATH)) throw new JSONException("Missing item ID.");
			Wire.id(path.substring(ROOT_PATH.length()));
		} catch (JSONException e) {
			throw new IOException("Enter a MultiList share link.", e);
		}
		return origin(uri);
	}

	private static URI uri(String input) throws IOException {
		try {
			return new URI(input.trim());
		} catch (URISyntaxException e) {
			throw new IOException("Enter a valid MultiList address.", e);
		}
	}

	private static String origin(URI uri) throws IOException {
		String host = uri.getHost();
		String scheme = uri.getScheme();
		if (host == null || uri.getUserInfo() != null || uri.getRawQuery() != null
				|| uri.getRawFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0) {
			throw new IOException("Enter an HTTPS server address.");
		}
		host = host.toLowerCase(java.util.Locale.ROOT);
		boolean https = "https".equalsIgnoreCase(scheme);
		boolean local = "http".equalsIgnoreCase(scheme)
				&& (host.equals("10.0.2.2") || host.equals("127.0.0.1") || host.equals("localhost"));
		if (!https && !local) throw new IOException("Use HTTPS for a remote checklist server.");
		int port = uri.getPort();
		return (https ? "https://" : "http://") + host
				+ (port == -1 || port == (https ? 443 : 80) ? "" : ":" + port);
	}

	/** Build the share URL from a validated server origin and item ID. */
	public static String link(String origin, String id) {
		return origin + ROOT_PATH + id;
	}

	/** Publish using the server operator's storage credential. */
	public static Snapshot publish(String link, String credential, Snapshot graph)
			throws IOException, JSONException {
		return Wire.snapshot(request(link, "PUT", Wire.snapshot(graph), credential));
	}

	/** Give an already-shared item its own published URL without sending its graph. */
	public static Snapshot publishExisting(String link, String credential) throws IOException, JSONException {
		return Wire.snapshot(request(link, "PUT", new JSONObject(), credential));
	}

	/** Fetch one published graph using its share URL. */
	public static Snapshot fetch(String link) throws IOException, JSONException {
		return Wire.snapshot(request(link, "GET", null, null));
	}

	/** Submit ordered actions and fetch the confirmed snapshot and outcomes. */
	public static JSONObject sync(String link, List<? extends Action> operations, String storageKey)
			throws IOException, JSONException {
		return sync(link, operations, storageKey, null);
	}

	/** Submit actions and request a download since the last confirmed cursor. */
	public static JSONObject sync(String link, List<? extends Action> operations, String storageKey, String cursor)
			throws IOException, JSONException {
		JSONObject body = new JSONObject().put("operations", Wire.actions(operations)).put("cursor", cursor);
		return request(link + "/sync", "POST", body, storageKey);
	}

	private static JSONObject request(String address, String method, JSONObject payload, String credential)
			throws IOException, JSONException {
		HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
		connection.setRequestMethod(method);
		connection.setInstanceFollowRedirects(false);
		connection.setConnectTimeout(4000);
		connection.setReadTimeout(5000);
		connection.setRequestProperty("Accept", "application/json");
		if (credential != null) connection.setRequestProperty("Authorization", "Bearer " + credential);
		try {
			if (payload != null) {
				byte[] bytes = payload.toString().getBytes(UTF8);
				connection.setDoOutput(true);
				connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
				connection.setFixedLengthStreamingMode(bytes.length);
				try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
			}
			int status = connection.getResponseCode();
			if (status == 401 || status == 403) throw new IOException("The server did not authorize this action.");
			if (status == 404 || status == 410) throw new ChecklistUnavailable();
			if (status == 409) throw new IOException("The checklist overlaps an existing publication.");
			if (status == 413) throw requestTooLarge(connection);
			if (status == 429) throw new IOException("The server is busy. Try syncing again shortly.");
			if (status < 200 || status >= 300) throw new IOException("The server rejected the request (" + status + ").");
			return readJson(connection.getInputStream(), MAX_RESPONSE);
		} finally {
			connection.disconnect();
		}
	}

	/** Read a size-limit explanation from the server when one is available. */
	private static IOException requestTooLarge(HttpURLConnection connection) {
		String fallback = "The request exceeds the server's size limits.";
		InputStream response = connection.getErrorStream();
		if (response != null) {
			try {
				return new IOException(readJson(response, MAX_ERROR_RESPONSE).optString("message", fallback));
			} catch (IOException | JSONException ignored) {
				// Older servers and HTTP proxies may return a different error format.
			}
		}
		return new IOException(fallback);
	}

	/** Read and close a JSON response within the selected size limit. */
	private static JSONObject readJson(InputStream response, int limit) throws IOException, JSONException {
		try (InputStream in = response; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
			byte[] buffer = new byte[8192];
			int count;
			while ((count = in.read(buffer)) != -1) {
				if (bytes.size() + count > limit) throw new IOException("The server response is too large.");
				bytes.write(buffer, 0, count);
			}
			return new JSONObject(new String(bytes.toByteArray(), UTF8));
		}
	}
}
