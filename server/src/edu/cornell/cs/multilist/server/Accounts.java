package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.server.AccountStore.Signup;
import edu.cornell.cs.multilist.server.AccountStore.User;
import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.json.JSONObject;

/**
 * Users and their sessions: signing up, confirming an email address, signing in and out, and
 * finding the user that a request's bearer token belongs to.
 *
 * <p>Signing up takes an email address and a password and returns a confirmation code, which
 * the user enters to create the account. Until the server can send email, the code is returned
 * to the page that asked for it, so the address is not really confirmed. Signing in returns a
 * session token, a random string that the client keeps and sends as a bearer token; the server
 * keeps only its hash. A session ends when the user signs out, or after a year without use.
 *
 * <p>A signed-in device can get a pairing code, which signs another device in to the same account
 * once, within PAIRING_LIFETIME, so that the password need not be typed there.
 */
final class Accounts {
	/** PBKDF2 iterations, as OWASP recommends for HMAC-SHA-256 in 2023. */
	private static final int ITERATIONS = 600_000;
	private static final String HASH_PREFIX = "pbkdf2-sha256";
	private static final long CODE_LIFETIME = 60 * 60 * 1000L;
	private static final int MAX_CODE_ATTEMPTS = 5;
	private static final long SESSION_IDLE_LIMIT = 365L * 24 * 60 * 60 * 1000;
	/** Failed sign-ins allowed for one email address in THROTTLE_WINDOW before more are refused. */
	private static final int MAX_FAILURES = 10;
	private static final long THROTTLE_WINDOW = 15 * 60 * 1000L;
	private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
	private static final int MIN_PASSWORD = 8, MAX_PASSWORD = 200;
	private static final long PAIRING_LIFETIME = 10 * 60 * 1000L;
	/** Pairing codes have 8 characters from these 31, which are hard to mistake for one another: about 40 bits. */
	private static final String PAIRING_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
	/** Wrong pairing codes allowed in THROTTLE_WINDOW, from anyone, before more are refused. */
	private static final int MAX_WRONG_CODES = 100;
	private static final SecureRandom SALTS = new SecureRandom();

	private final AccountStore store;
	private final long initialQuota;
	private final SecureRandom random = new SecureRandom();
	/** A password hash to check when there is no user, so that a missing user takes as long as a wrong password. */
	private final String decoy;
	/** Failed sign-ins by email address: the count and when the first in the window was. */
	private final Map<String, long[]> failures = new HashMap<>();
	/** Wrong pairing codes: the count, and when the first in the window was. */
	private final long[] wrongCodes = new long[2];

	/** Keep users in store, giving each new one initialQuota bytes of space. */
	Accounts(AccountStore store, long initialQuota) {
		this.store = store;
		this.initialQuota = initialQuota;
		decoy = hashPassword(UUID.randomUUID().toString());
	}

	/**
	 * Return the user whose session token the Authorization header carries, or null if there is
	 * none. Throws RequestFailure, asking the user to sign in, if the token is not that of a current session.
	 */
	User user(String authorization) throws IOException, SQLException, RequestFailure {
		if (authorization == null) return null;
		if (!authorization.startsWith("Bearer ")) throw RequestFailure.signIn("Sign in again.");
		long now = System.currentTimeMillis();
		User user = store.sessionUser(sha256(authorization.substring(7)), now, now - SESSION_IDLE_LIMIT);
		if (user == null) throw RequestFailure.signIn("Your sign-in has expired. Sign in again.");
		return user;
	}

	/**
	 * Answer a request for the path under ROOT_PATH + "account", such as "" or "/signin", with the
	 * JSON body (null for GET) and the Authorization header.
	 */
	JSONObject handle(String method, String path, JSONObject body, String authorization)
			throws IOException, SQLException, RequestFailure {
		if (path.isEmpty() && method.equals("GET")) {
			User user = user(authorization);
			if (user == null) throw RequestFailure.signIn("Sign in first.");
			return new JSONObject().put("account", describe(user));
		}
		if (!method.equals("POST") || body == null) throw new RequestFailure(404);
		return switch (path) {
			case "/signup" -> signUp(email(body), password(body));
			case "/verify" -> verify(email(body), body.getString("code").trim());
			case "/signin" -> signIn(email(body), body.getString("password"));
			case "/signout" -> signOut(authorization);
			case "/pair" -> pair(authorization);
			case "/redeem" -> redeem(body.getString("code"));
			default -> throw new RequestFailure(404);
		};
	}

	/** Start a sign-up, replacing any earlier one for the address, and return its confirmation code. */
	private JSONObject signUp(String email, String password) throws IOException, SQLException, RequestFailure {
		if (store.userByEmail(email) != null) {
			throw new RequestFailure(409, "An account already uses this email address. Sign in instead.");
		}
		String code = String.format("%06d", random.nextInt(1_000_000));
		store.putSignup(new Signup(email, hashPassword(password), codeHash(email, code),
				System.currentTimeMillis() + CODE_LIFETIME, 0));
		// Until the server sends email, the page that signed up shows the code.
		return new JSONObject().put("email", email).put("code", code);
	}

	/** Create the account of a sign-up whose code is right, and start a session for it. */
	private JSONObject verify(String email, String code) throws IOException, SQLException, RequestFailure {
		Signup signup = store.signup(email);
		if (signup == null || signup.expires() < System.currentTimeMillis() || signup.attempts() >= MAX_CODE_ATTEMPTS) {
			throw new RequestFailure(410, "This sign-up has expired. Sign up again.");
		}
		if (!MessageDigest.isEqual(codeHash(email, code).getBytes(StandardCharsets.UTF_8),
				signup.codeHash().getBytes(StandardCharsets.UTF_8))) {
			store.putSignup(new Signup(email, signup.passwordHash(), signup.codeHash(), signup.expires(),
					signup.attempts() + 1));
			throw new RequestFailure(403, "That code is not right. Check it and try again.");
		}
		User user = new User(Id.random(), email, signup.passwordHash(), initialQuota, false,
				System.currentTimeMillis());
		if (!store.addUser(user)) throw new RequestFailure(409, "An account already uses this email address. Sign in instead.");
		store.removeSignup(email);
		return session(user);
	}

	/** Start a session for the user with this email address and password. */
	private JSONObject signIn(String email, String password) throws IOException, SQLException, RequestFailure {
		long now = System.currentTimeMillis();
		synchronized (failures) {
			long[] failed = failures.get(email);
			if (failed != null && now - failed[1] < THROTTLE_WINDOW && failed[0] >= MAX_FAILURES) {
				throw new RequestFailure(429, "Too many failed sign-ins. Try again in a few minutes.");
			}
		}
		User user = store.userByEmail(email);
		boolean matches = checkPassword(password, user == null ? decoy : user.passwordHash());
		if (user == null || !matches) {
			synchronized (failures) {
				// Forget failures outside the window, so that the record stays small.
				if (failures.size() >= 10_000) failures.values().removeIf(entry -> now - entry[1] >= THROTTLE_WINDOW);
				long[] failed = failures.get(email);
				if (failed == null || now - failed[1] >= THROTTLE_WINDOW) failures.put(email, new long[] {1, now});
				else failed[0]++;
			}
			throw new RequestFailure(403, "The email address or password is not right.");
		}
		synchronized (failures) {
			failures.remove(email);
		}
		return session(user);
	}

	/** Return a new pairing code for the account whose session the Authorization header carries. */
	private JSONObject pair(String authorization) throws IOException, SQLException, RequestFailure {
		User user = user(authorization);
		if (user == null) throw RequestFailure.signIn("Sign in first.");
		StringBuilder code = new StringBuilder();
		for (int i = 0; i < 8; i++) code.append(PAIRING_ALPHABET.charAt(random.nextInt(PAIRING_ALPHABET.length())));
		long expires = System.currentTimeMillis() + PAIRING_LIFETIME;
		store.addPairing(pairingHash(code.toString()), user.id(), expires);
		return new JSONObject().put("code", code.substring(0, 4) + "-" + code.substring(4))
				.put("minutes", PAIRING_LIFETIME / 60_000);
	}

	/** Start a session for the account of a pairing code, which then no longer works. */
	private JSONObject redeem(String entered) throws IOException, SQLException, RequestFailure {
		long now = System.currentTimeMillis();
		synchronized (wrongCodes) {
			if (now - wrongCodes[1] < THROTTLE_WINDOW && wrongCodes[0] >= MAX_WRONG_CODES) {
				throw new RequestFailure(429, "Too many wrong codes. Try again in a few minutes.");
			}
		}
		// Accept the code in either case, with or without its hyphen or spaces.
		String code = entered.toUpperCase(Locale.ROOT).replaceAll("[^0-9A-Z]", "");
		Id userId = code.length() == 8 ? store.takePairing(pairingHash(code), now) : null;
		User user = userId == null ? null : store.userById(userId);
		if (user == null) {
			synchronized (wrongCodes) {
				if (now - wrongCodes[1] >= THROTTLE_WINDOW) {
					wrongCodes[0] = 0;
					wrongCodes[1] = now;
				}
				wrongCodes[0]++;
			}
			throw new RequestFailure(403, "That code is not right, or it has expired or been used. "
					+ "Get a new one from a device that is signed in.");
		}
		return session(user);
	}

	private static String pairingHash(String code) {
		return sha256("pair:" + code);
	}

	/** End the session whose token the Authorization header carries, if there is one. */
	private JSONObject signOut(String authorization) throws IOException, SQLException {
		if (authorization != null && authorization.startsWith("Bearer ")) {
			store.removeSession(sha256(authorization.substring(7)));
		}
		return new JSONObject();
	}

	/** Start a session for user and return its token with a description of the account. */
	private JSONObject session(User user) throws IOException, SQLException {
		byte[] bytes = new byte[32];
		random.nextBytes(bytes);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
		store.addSession(sha256(token), user.id(), System.currentTimeMillis());
		return new JSONObject().put("token", token).put("account", describe(user));
	}

	/** Describe user's account to its owner: their email address, quota, and the space they use. */
	private JSONObject describe(User user) throws IOException, SQLException {
		return new JSONObject().put("email", user.email()).put("quota", user.quota()).put("used", store.usage(user.id()));
	}

	/** Return the request's email address, in lowercase, or fail if it is not an email address. */
	private static String email(JSONObject body) throws RequestFailure {
		String email = body.getString("email").trim().toLowerCase(Locale.ROOT);
		if (email.length() > 254 || !EMAIL.matcher(email).matches()) {
			throw new RequestFailure(400, "Enter an email address.");
		}
		return email;
	}

	/** Return the request's new password, or fail if it is too short or too long. */
	private static String password(JSONObject body) throws RequestFailure {
		String password = body.getString("password");
		if (password.length() < MIN_PASSWORD) {
			throw new RequestFailure(400, "Choose a password of at least " + MIN_PASSWORD + " characters.");
		}
		if (password.length() > MAX_PASSWORD) {
			throw new RequestFailure(400, "Choose a password of at most " + MAX_PASSWORD + " characters.");
		}
		return password;
	}

	/** Return a salted hash of password, recording how it was made. */
	static String hashPassword(String password) {
		byte[] salt = new byte[16];
		SALTS.nextBytes(salt);
		Base64.Encoder base64 = Base64.getEncoder().withoutPadding();
		return HASH_PREFIX + "$" + ITERATIONS + "$" + base64.encodeToString(salt) + "$"
				+ base64.encodeToString(pbkdf2(password, salt, ITERATIONS));
	}

	/** Return whether password is the one that hashPassword made hash from. */
	static boolean checkPassword(String password, String hash) {
		String[] parts = hash.split("\\$");
		if (parts.length != 4 || !parts[0].equals(HASH_PREFIX)) return false;
		Base64.Decoder base64 = Base64.getDecoder();
		byte[] expected = base64.decode(parts[3]);
		return MessageDigest.isEqual(expected, pbkdf2(password, base64.decode(parts[2]), Integer.parseInt(parts[1])));
	}

	private static byte[] pbkdf2(String password, byte[] salt, int iterations) {
		try {
			PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
			return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String codeHash(String email, String code) {
		return sha256(email + ":" + code);
	}

	/** Return the SHA-256 hash of text, in hexadecimal. */
	static String sha256(String text) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder();
			for (byte b : digest) hex.append(String.format("%02x", b));
			return hex.toString();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * The space of the users whose items and links one request adds or enlarges, with what the
	 * request has used so far. Space is counted when the request starts, outside its transaction,
	 * so concurrent requests can together exceed a quota slightly.
	 */
	static final class Space {
		private final AccountStore store;
		/** By user ID: the quota and the space used. */
		private final Map<Id, long[]> users = new HashMap<>();

		Space(AccountStore store, User user) throws IOException, SQLException {
			this.store = store;
			if (user != null) users.put(user.id(), new long[] {user.quota(), store.usage(user.id())});
		}

		/**
		 * Use bytes of the space of the user owner and return true, or return false if that would
		 * exceed their quota. An owner of null is no user, whose space is not counted.
		 */
		boolean use(Id owner, long bytes) throws IOException, SQLException {
			if (owner == null || bytes <= 0) return true;
			long[] space = users.get(owner);
			if (space == null) {
				User user = store.userById(owner);
				space = new long[] {user == null ? 0 : user.quota(), store.usage(owner)};
				users.put(owner, space);
			}
			if (space[1] + bytes > space[0]) return false;
			space[1] += bytes;
			return true;
		}

		/** Return the space, in bytes, that remains to owner. */
		long left(Id owner) {
			long[] space = users.get(owner);
			return space == null ? 0 : Math.max(0, space[0] - space[1]);
		}
	}
}
