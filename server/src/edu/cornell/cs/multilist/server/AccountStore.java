package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Id;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

/**
 * The server's users, their sign-ups in progress, and their sessions. Each method is a small
 * transaction of its own.
 */
interface AccountStore {

	/**
	 * A user. The email address, which they sign in with, is in lowercase. passwordHash is from
	 * Accounts.hashPassword. quota is the space, in bytes, that the items and links they add may
	 * use; 0 means they cannot add any. admin is reserved for later use.
	 */
	record User(Id id, String email, String passwordHash, long quota, boolean admin, long created) {}

	/**
	 * A sign-up waiting for its email address to be confirmed: the password chosen, the hash of the
	 * confirmation code, when the code expires, and how many wrong codes have been entered.
	 */
	record Signup(String email, String passwordHash, String codeHash, long expires, int attempts) {}

	/**
	 * A password reset waiting for the code emailed to a user's address: the hash of the code, when
	 * it expires, and how many wrong codes have been entered.
	 */
	record Reset(String email, String codeHash, long expires, int attempts) {}

	/** Return the user with this lowercase email address, or null if there is none. */
	User userByEmail(String email) throws IOException, SQLException;

	/** Return the user with this ID, or null if there is none. */
	User userById(Id id) throws IOException, SQLException;

	/** Add user and return true, or return false if another user has its email address. */
	boolean addUser(User user) throws IOException, SQLException;

	/** Set the quota of the user with this email address and return true, or return false if there is none. */
	boolean setQuota(String email, long quota) throws IOException, SQLException;

	/** Return the sign-up in progress for this email address, or null if there is none. */
	Signup signup(String email) throws IOException, SQLException;

	/** Add or replace the sign-up for its email address. */
	void putSignup(Signup signup) throws IOException, SQLException;

	/** Remove the sign-up for this email address, if there is one. */
	void removeSignup(String email) throws IOException, SQLException;

	/** Return the password reset in progress for this email address, or null if there is none. */
	Reset reset(String email) throws IOException, SQLException;

	/** Add or replace the password reset for its email address. */
	void putReset(Reset reset) throws IOException, SQLException;

	/** Remove the password reset for this email address, if there is one. */
	void removeReset(String email) throws IOException, SQLException;

	/**
	 * Set the password hash of the user userId and return true, or return false if there is no such
	 * user. If signOut, also end all their sessions, forget their pairing codes, and remove any
	 * password reset for their address, all at once.
	 */
	boolean setPassword(Id userId, String passwordHash, boolean signOut) throws IOException, SQLException;

	/** Start a session for the user userId, identified by the hash of its token, at now. */
	void addSession(String tokenHash, Id userId, long now) throws IOException, SQLException;

	/**
	 * Return the user of the session with this token hash, recording its use at now, or null if
	 * there is no such session or it was last used before notUsedSince, in which case it ends.
	 */
	User sessionUser(String tokenHash, long now, long notUsedSince) throws IOException, SQLException;

	/** Record a pairing code, by its hash, that signs in as the user userId until expires. */
	void addPairing(String codeHash, Id userId, long expires) throws IOException, SQLException;

	/**
	 * Remove the pairing code with this hash and return its user's ID, or null if there is no such
	 * code or it expired before now. Each code is taken at most once. Expired codes are removed.
	 */
	Id takePairing(String codeHash, long now) throws IOException, SQLException;

	/** End the session with this token hash, if there is one. */
	void removeSession(String tokenHash) throws IOException, SQLException;

	/**
	 * Return the IDs of the lists that the user userId has shared or added to Shared, which their
	 * apps show under Shared, in the order they were first shared or added.
	 */
	List<Id> sharedLists(Id userId) throws IOException, SQLException;

	/** Record that the user userId shared the list rooted at itemId, or added it to Shared, at now, if not already recorded. */
	void addSharedList(Id userId, Id itemId, long now) throws IOException, SQLException;

	/** Remove each list in itemIds from the user userId's Shared, keeping the lists. */
	void removeSharedLists(Id userId, Collection<Id> itemIds) throws IOException, SQLException;

	/**
	 * Return the space, in bytes, that the live items and the links that the user userId added
	 * use, read without locks, outside any transaction.
	 */
	long usage(Id userId) throws IOException, SQLException;
}
