package edu.cornell.cs.multilist.server;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Properties;
import java.util.Set;

/**
 * Server settings from a Java properties file. Secrets are never stored in the file itself:
 * a setting ending in {@code .file} names an owner-only file that holds the secret.
 * Relative paths are resolved against the directory containing the configuration file.
 */
public final class ServerConfig {
	private static final Set<String> PATH_KEYS =
			Set.of("state.file", "publishing.key.file", "mysql.password.file", "mysql.jar", "android.apk.file",
					"mail.smtp.password.file");
	private static final Set<PosixFilePermission> SHARED_ACCESS = EnumSet.of(
			PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
			PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
	private final Properties settings;

	private ServerConfig(Properties settings) {
		this.settings = settings;
	}

	/** A configuration with no settings. */
	public static ServerConfig empty() {
		return new ServerConfig(new Properties());
	}

	/** Read a UTF-8 properties file and make its paths absolute. */
	public static ServerConfig load(Path file) throws IOException {
		Properties settings = new Properties();
		try (Reader reader = Files.newBufferedReader(file)) {
			settings.load(reader);
		}
		Path base = file.toAbsolutePath().getParent();
		for (String key : PATH_KEYS) {
			String value = settings.getProperty(key);
			if (value != null && !value.isBlank()) settings.setProperty(key, base.resolve(value.strip()).toString());
		}
		return new ServerConfig(settings);
	}

	/** A copy with one setting replaced. A relative path is resolved against the working directory. */
	public ServerConfig with(String key, String value) {
		Properties copy = new Properties();
		copy.putAll(settings);
		if (PATH_KEYS.contains(key)) value = Path.of(value).toAbsolutePath().toString();
		copy.setProperty(key, value);
		return new ServerConfig(copy);
	}

	/** Write these settings to an owner-only file. */
	public void write(Path file) throws IOException {
		try (Writer writer = Files.newBufferedWriter(createOwnerOnly(file))) {
			settings.store(writer, "MultiList sharing server");
		}
	}

	/** Write a secret to a new owner-only file, as {@link #secret} expects. */
	public static void writeSecret(Path file, String secret) throws IOException {
		Files.writeString(createOwnerOnly(file), secret + "\n");
	}

	private static Path createOwnerOnly(Path file) throws IOException {
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			return Files.createFile(file, PosixFilePermissions.asFileAttribute(
					EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
		}
		return Files.createFile(file);
	}

	/** A required setting. */
	String required(String key) {
		String value = settings.getProperty(key);
		if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + key + " in the server configuration.");
		return value.strip();
	}

	/** An optional setting, or null. */
	String optional(String key) {
		String value = settings.getProperty(key);
		return value == null || value.isBlank() ? null : value.strip();
	}

	/** An optional path setting, or null. */
	Path optionalPath(String key) {
		String value = optional(key);
		return value == null ? null : Path.of(value);
	}

	/** A required path setting. */
	Path path(String key) {
		return Path.of(required(key));
	}

	/** The loopback port to listen on. 0 picks a free port. */
	int port() {
		String value = required("port");
		try {
			int port = Integer.parseInt(value);
			if (port >= 0 && port <= 65535) return port;
		} catch (NumberFormatException e) {
			// Reported below.
		}
		throw new IllegalArgumentException("port must be a number from 0 to 65535: " + value);
	}

	/**
	 * Read the secret in the file named by a {@code .file} setting. On POSIX systems the file
	 * must not be accessible to the group or to others.
	 */
	String secret(String key) throws IOException {
		Path file = path(key);
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			Set<PosixFilePermission> access = Files.getPosixFilePermissions(file);
			access.retainAll(SHARED_ACCESS);
			if (!access.isEmpty()) {
				throw new IllegalArgumentException("Restrict " + file + " to its owner, for example with chmod 600.");
			}
		}
		String secret = Files.readString(file);
		if (secret.endsWith("\n")) secret = secret.substring(0, secret.length() - 1);
		if (secret.endsWith("\r")) secret = secret.substring(0, secret.length() - 1);
		if (secret.isEmpty()) throw new IllegalArgumentException("The secret file is empty: " + file);
		return secret;
	}
}
