package edu.cornell.cs.multilist.sharing;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.UUID;

/**
 * Checks that SharingProtocol accepts and canonicalizes server addresses and share links as the
 * client did with java.net.URI before the protocol moved to common code. Run with Java assertions
 * enabled (-ea).
 */
public final class ProtocolTest {
	public static void main(String[] args) throws Exception {
		String id = UUID.randomUUID().toString();
		String[] addresses = {
			"https://example.com", "https://example.com/", "  https://Example.COM  ", "HTTPS://example.com:443",
			"https://example.com:8443", "https://example.com:8443/", "https://example.com:", "http://127.0.0.1:8765",
			"http://localhost", "http://LOCALHOST:80/", "http://10.0.2.2:8765", "http://example.com",
			"http://192.168.1.5:8765", "ftp://example.com", "example.com", "example.com:443", "//example.com",
			"https://user@example.com", "https://example.com?x=1", "https://example.com#top",
			"https://example.com/list", "https://example.com:0", "https://example.com:65535", "https://example.com:65536",
			"https://exa_mple.com", "https://-example.com", "https://example-.com", "https://example.com.",
			"https://[::1]:8443", "http://[::1]", "https://exa mple.com", "https:///path", "https://", "",
			"https://example.com/multilist/" + id, "https://example.com/multilist/" + id.toUpperCase(Locale.ROOT),
			"https://example.com/multilist/" + id + "/", "https://example.com/multilist/" + id + "?q",
			"https://example.com/multilist/", "https://example.com/other/" + id, "http://localhost:8765/multilist/" + id,
			"https://example.com:443/multilist/" + id, "https://example.com/multilist/not-an-id",
			"https://%65xample.com", "https://example.com/%20",
		};
		int compared = 0;
		for (String address : addresses) {
			compare("origin", address, legacy(() -> LegacyOrigin.origin(address)),
					current(() -> SharingProtocol.origin(address)));
			compare("originOfLink", address, legacy(() -> LegacyOrigin.originOfLink(address)),
					current(() -> SharingProtocol.originOfLink(address)));
			compared += 2;
		}
		assert mismatches == 0 : mismatches + " of " + compared + " cases differ.";
		System.out.println("Server addresses match the java.net.URI rules in " + compared + " cases.");
	}

	private interface Call {
		String call() throws Exception;
	}

	/** Return the result of call, or "error: " and its message. */
	private static String legacy(Call call) {
		try {
			return call.call();
		} catch (Exception e) {
			return "error: " + e.getMessage();
		}
	}

	private static String current(Call call) {
		return legacy(call);
	}

	private static int mismatches;

	/** Report a difference between the legacy and current results. */
	private static void compare(String method, String input, String expected, String actual) {
		if (expected.equals(actual)) return;
		mismatches++;
		System.out.println(method + "(\"" + input + "\"): expected " + expected + " but got " + actual);
	}

	/** The address rules of the client before SharingProtocol, using java.net.URI. */
	private static final class LegacyOrigin {
		static String origin(String input) throws IOException {
			URI uri = uri(input);
			String path = uri.getRawPath();
			if (path != null && !path.isEmpty() && !path.equals("/")) {
				throw new IOException("Enter a server address, without an item link.");
			}
			return origin(uri);
		}

		static String originOfLink(String input) throws IOException {
			URI uri = uri(input);
			String path = uri.getRawPath();
			if (path == null || !path.startsWith("/multilist/")) throw new IOException("Enter a MultiList share link.");
			String id = path.substring("/multilist/".length());
			try {
				if (!UUID.fromString(id).toString().equals(id)) throw new IOException("Enter a MultiList share link.");
			} catch (IllegalArgumentException e) {
				throw new IOException("Enter a MultiList share link.");
			}
			return origin(uri);
		}

		private static URI uri(String input) throws IOException {
			try {
				return new URI(input.trim());
			} catch (URISyntaxException e) {
				throw new IOException("Enter a valid MultiList address.");
			}
		}

		private static String origin(URI uri) throws IOException {
			String host = uri.getHost();
			String scheme = uri.getScheme();
			if (host == null || uri.getUserInfo() != null || uri.getRawQuery() != null
					|| uri.getRawFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0) {
				throw new IOException("Enter an HTTPS server address.");
			}
			host = host.toLowerCase(Locale.ROOT);
			boolean https = "https".equalsIgnoreCase(scheme);
			boolean local = "http".equalsIgnoreCase(scheme)
					&& (host.equals("10.0.2.2") || host.equals("127.0.0.1") || host.equals("localhost"));
			if (!https && !local) throw new IOException("Use HTTPS for a remote checklist server.");
			int port = uri.getPort();
			return (https ? "https://" : "http://") + host
					+ (port == -1 || port == (https ? 443 : 80) ? "" : ":" + port);
		}
	}

	private ProtocolTest() {}
}
