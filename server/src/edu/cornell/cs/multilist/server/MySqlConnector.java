package edu.cornell.cs.multilist.server;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.ServiceLoader;

/** Opens MySQL connections using the mysql.* settings of a server configuration. */
public final class MySqlConnector {
	private final Driver driver;
	private final String url;
	private final Properties properties = new Properties();

	private MySqlConnector(Driver driver, String url, String user, String password) {
		this.driver = driver;
		this.url = url;
		properties.setProperty("user", user);
		properties.setProperty("password", password);
		properties.setProperty("connectTimeout", "5000");
		properties.setProperty("socketTimeout", "10000");
		properties.setProperty("rewriteBatchedStatements", "true");
	}

	/**
	 * Read mysql.url, mysql.user, and mysql.password.file. The driver comes from mysql.jar
	 * when it is set, and otherwise from the class path.
	 */
	public static MySqlConnector fromConfig(ServerConfig config) throws IOException, SQLException {
		String url = config.required("mysql.url");
		if (!url.startsWith("jdbc:mysql://")) throw new IllegalArgumentException("mysql.url must start with jdbc:mysql://");
		String user = config.required("mysql.user");
		String password = config.secret("mysql.password.file");
		String jar = config.optional("mysql.jar");
		return new MySqlConnector(jar == null ? DriverManager.getDriver(url) : loadDriver(Path.of(jar), url), url, user, password);
	}

	/** Find a driver for the URL in a Connector/J JAR without adding it to the class path. */
	private static Driver loadDriver(Path jar, String url) throws SQLException {
		if (!Files.isRegularFile(jar)) throw new IllegalArgumentException("mysql.jar does not name a file: " + jar);
		try {
			URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, MySqlConnector.class.getClassLoader());
			for (Driver driver : ServiceLoader.load(Driver.class, loader)) {
				if (driver.acceptsURL(url)) return driver;
			}
		} catch (IOException e) {
			throw new IllegalArgumentException("Could not read mysql.jar: " + jar, e);
		}
		throw new IllegalArgumentException("mysql.jar has no driver for " + url + ": " + jar);
	}

	/** Open a new connection. */
	public Connection connect() throws SQLException {
		Connection connection = driver.connect(url, properties);
		if (connection == null) throw new SQLException("The MySQL driver rejected " + url);
		return connection;
	}
}
