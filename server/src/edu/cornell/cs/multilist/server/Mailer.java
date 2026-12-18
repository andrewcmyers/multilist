package edu.cornell.cs.multilist.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Sends plain-text email through an SMTP server, one message per connection, as the server
 * needs for confirmation codes. It speaks just enough SMTP for that: EHLO, STARTTLS or TLS from
 * the start, AUTH PLAIN when a user is configured, and one sender and recipient per message.
 * Addresses must be printable ASCII, and the subject and body ASCII text.
 *
 * <p>The settings, from the server's configuration:
 * <ul>
 * <li>{@code mail.smtp.host}: the SMTP server. Without it, the server sends no email.
 * <li>{@code mail.smtp.security}: {@code starttls} (the default), {@code ssl} for TLS from the
 *     start, or {@code none}.
 * <li>{@code mail.smtp.port}: by default 25, or 465 with {@code ssl}.
 * <li>{@code mail.smtp.verify}: {@code false} to accept any certificate, as some campus relays
 *     need; by default the certificate must be valid for the host.
 * <li>{@code mail.smtp.user} and {@code mail.smtp.password.file}: an account to sign in to the
 *     SMTP server with, if it needs one, over TLS only.
 * <li>{@code mail.from}: the sender, such as {@code MultiList <multilist@example.edu>}.
 * <li>{@code mail.helo}: the name to greet the SMTP server with, by default this host's name.
 * </ul>
 */
final class Mailer {
	private static final int TIMEOUT = 10_000;
	/** A printable ASCII address with one @ and no angle brackets or spaces. */
	private static final Pattern ADDRESS = Pattern.compile("[!-~&&[^<>@\\s]]+@[!-~&&[^<>@\\s]]+");
	/** A sender, either an address or a display name and an address in angle brackets. */
	private static final Pattern SENDER = Pattern.compile("(?:([ -~&&[^<>\"]]*?)\\s*<)?([!-~&&[^<>]]+?)>?");

	private final String host;
	private final int port;
	private final String security;
	private final boolean verify;
	private final String user;
	private final String password;
	private final String from;
	private final String fromAddress;
	private final String helo;

	private Mailer(String host, int port, String security, boolean verify, String user, String password, String from,
			String fromAddress, String helo) {
		this.host = host;
		this.port = port;
		this.security = security;
		this.verify = verify;
		this.user = user;
		this.password = password;
		this.from = from;
		this.fromAddress = fromAddress;
		this.helo = helo;
	}

	/** Return a mailer with the configuration's settings, or null if it names no SMTP server. */
	static Mailer fromConfig(ServerConfig config) throws IOException {
		String host = config.optional("mail.smtp.host");
		if (host == null) return null;
		String security = config.optional("mail.smtp.security");
		if (security == null) security = "starttls";
		if (!List.of("starttls", "ssl", "none").contains(security)) {
			throw new IllegalArgumentException("mail.smtp.security must be starttls, ssl, or none.");
		}
		String portText = config.optional("mail.smtp.port");
		int port = portText != null ? Integer.parseInt(portText) : security.equals("ssl") ? 465 : 25;
		String verifyText = config.optional("mail.smtp.verify");
		if (verifyText != null && !verifyText.equals("true") && !verifyText.equals("false")) {
			throw new IllegalArgumentException("mail.smtp.verify must be true or false.");
		}
		String user = config.optional("mail.smtp.user");
		String password = user == null ? null : config.secret("mail.smtp.password.file");
		if (user != null && security.equals("none")) {
			throw new IllegalArgumentException("Signing in to the SMTP server needs mail.smtp.security starttls or ssl.");
		}
		String from = config.required("mail.from").trim();
		Matcher sender = SENDER.matcher(from);
		if (!sender.matches() || !ADDRESS.matcher(sender.group(2)).matches()) {
			throw new IllegalArgumentException("mail.from must be an address, or a name and an address in angle brackets.");
		}
		String helo = config.optional("mail.helo");
		if (helo == null) helo = InetAddress.getLocalHost().getCanonicalHostName();
		return new Mailer(host, port, security, !"false".equals(verifyText), user, password, from, sender.group(2), helo);
	}

	/** Return whether address can be sent to: printable ASCII, with no spaces or angle brackets. */
	static boolean canSendTo(String address) {
		return ADDRESS.matcher(address).matches();
	}

	/** Send a message with subject and the ASCII text body to the address to. Throws IOException if it was not accepted. */
	void send(String to, String subject, String body) throws IOException {
		if (!canSendTo(to)) throw new IllegalArgumentException("Cannot send email to this address.");
		try (Connection smtp = new Connection()) {
			smtp.expect(220);
			List<String> extensions = smtp.command("EHLO " + helo, 250);
			if (security.equals("starttls")) {
				if (extensions.stream().noneMatch(line -> line.toUpperCase(Locale.ROOT).startsWith("STARTTLS"))) {
					throw new IOException("The SMTP server " + host + " does not offer STARTTLS.");
				}
				smtp.command("STARTTLS", 220);
				smtp.startTls();
				extensions = smtp.command("EHLO " + helo, 250);
			}
			if (user != null) {
				String credentials = Base64.getEncoder()
						.encodeToString(("\0" + user + "\0" + password).getBytes(StandardCharsets.UTF_8));
				smtp.command("AUTH PLAIN " + credentials, 235);
			}
			smtp.command("MAIL FROM:<" + fromAddress + ">", 250);
			smtp.command("RCPT TO:<" + to + ">", 250, 251);
			smtp.command("DATA", 354);
			smtp.data(message(to, subject, body));
			smtp.command("QUIT", 221);
		}
	}

	/** Return the message's header and body, with CRLF line ends. */
	private String message(String to, String subject, String body) {
		String domain = fromAddress.substring(fromAddress.indexOf('@') + 1);
		StringBuilder text = new StringBuilder()
				.append("From: ").append(from).append("\r\n")
				.append("To: ").append(to).append("\r\n")
				.append("Subject: ").append(subject).append("\r\n")
				.append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now())).append("\r\n")
				.append("Message-ID: <").append(UUID.randomUUID()).append('@').append(domain).append(">\r\n")
				.append("MIME-Version: 1.0\r\n")
				.append("Content-Type: text/plain; charset=US-ASCII\r\n")
				.append("Content-Transfer-Encoding: 7bit\r\n")
				.append("\r\n");
		for (String line : body.split("\r?\n", -1)) text.append(line).append("\r\n");
		return text.toString();
	}

	/** One connection to the SMTP server. */
	private final class Connection implements AutoCloseable {
		private Socket socket;
		private BufferedReader in;
		private OutputStream out;

		Connection() throws IOException {
			Socket plain = new Socket();
			try {
				plain.connect(new InetSocketAddress(host, port), TIMEOUT);
				plain.setSoTimeout(TIMEOUT);
				socket = plain;
				if (security.equals("ssl")) startTls();
				else attach();
			} catch (IOException | RuntimeException e) {
				plain.close();
				throw e;
			}
		}

		private void attach() throws IOException {
			in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
			out = socket.getOutputStream();
		}

		/** Continue the connection over TLS, checking the server's certificate unless configured not to. */
		void startTls() throws IOException {
			SSLSocketFactory factory;
			try {
				if (verify) {
					factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
				} else {
					SSLContext context = SSLContext.getInstance("TLS");
					context.init(null, new TrustManager[] {new TrustAll()}, null);
					factory = context.getSocketFactory();
				}
			} catch (GeneralSecurityException e) {
				throw new IOException(e);
			}
			SSLSocket tls = (SSLSocket) factory.createSocket(socket, host, port, true);
			if (verify) {
				SSLParameters parameters = tls.getSSLParameters();
				parameters.setEndpointIdentificationAlgorithm("HTTPS");
				tls.setSSLParameters(parameters);
			}
			tls.startHandshake();
			socket = tls;
			attach();
		}

		/** Send line and return the reply's lines, failing unless its code is one of expected. */
		List<String> command(String line, int... expected) throws IOException {
			out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
			out.flush();
			// Never repeat credentials in an error.
			return expect(line.startsWith("AUTH ") ? "AUTH" : line, expected);
		}

		List<String> expect(int... expected) throws IOException {
			return expect("the greeting", expected);
		}

		/** Read a reply, which may have several lines, and return their texts, failing unless its code is one of expected. */
		private List<String> expect(String after, int... expected) throws IOException {
			List<String> lines = new ArrayList<>();
			int code;
			for (;;) {
				String line = in.readLine();
				if (line == null) throw new IOException("The SMTP server " + host + " closed the connection after " + after + ".");
				if (line.length() < 3) throw new IOException("The SMTP server " + host + " sent an invalid reply.");
				code = Integer.parseInt(line.substring(0, 3));
				lines.add(line.length() > 4 ? line.substring(4) : "");
				if (line.length() == 3 || line.charAt(3) == ' ') break;
			}
			for (int ok : expected) if (code == ok) return lines;
			throw new IOException("The SMTP server " + host + " answered " + after + " with " + code + " "
					+ String.join(" ", lines));
		}

		/** Send the message text, with lines that start with a dot doubled, and end it. */
		void data(String message) throws IOException {
			StringBuilder text = new StringBuilder();
			for (String line : message.split("\r\n", -1)) {
				if (line.startsWith(".")) text.append('.');
				text.append(line).append("\r\n");
			}
			// The message ends with CRLF, so the split's last part is empty: replace it with the end mark.
			text.setLength(text.length() - 2);
			text.append(".\r\n");
			out.write(text.toString().getBytes(StandardCharsets.US_ASCII));
			out.flush();
			expect("the message", 250);
		}

		@Override
		public void close() throws IOException {
			socket.close();
		}
	}

	/** Accepts any certificate, for mail.smtp.verify=false. */
	private static final class TrustAll implements X509TrustManager {
		@Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
		@Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
		@Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
	}
}
