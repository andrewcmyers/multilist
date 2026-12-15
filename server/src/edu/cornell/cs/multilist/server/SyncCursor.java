package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.sharing.Wire;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.json.JSONObject;

/**
 * Sync cursors, which are UUIDs: 16 bits that check the store and the item the cursor was issued
 * through, 48 bits that hold the watermark, and 64 bits that digest the stamps of what the item
 * reached and the retirements it could see. A delta since a cursor holds what changed after its
 * watermark: everything stamped later is sent again, so a transaction in flight when the cursor
 * was issued is not missed.
 */
final class SyncCursor {
	private static final long WATERMARK_MASK = (1L << 48) - 1;

	/** A decoded cursor. */
	record Position(long watermark, long digest) {}

	private SyncCursor() {}

	/** Return the cursor for the watermark and the digest, issued through the item root of the store storeId. */
	static String encode(String storeId, Id root, long watermark, long digest) {
		if ((watermark & ~WATERMARK_MASK) != 0) throw new IllegalArgumentException("The watermark has too many bits.");
		long high = ((long) check(storeId, root) << 48) | watermark;
		String hex = String.format("%016x%016x", high, digest);
		return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-"
				+ hex.substring(16, 20) + "-" + hex.substring(20);
	}

	/** Return the position of cursor, or null if it was not issued through the item root of the store storeId. */
	static Position decode(String cursor, String storeId, Id root) {
		String hex = cursor.replace("-", "");
		long high = Long.parseUnsignedLong(hex.substring(0, 16), 16);
		long digest = Long.parseUnsignedLong(hex.substring(16), 16);
		if ((int) (high >>> 48) != check(storeId, root)) return null;
		return new Position(high & WATERMARK_MASK, digest);
	}

	private static int check(String storeId, Id root) {
		byte[] hash = sha256(storeId + ":" + root);
		return ((hash[0] & 0xff) << 8) | (hash[1] & 0xff);
	}

	/** Return the digest of the stamps of what root reaches in graph and of the retirements it could see. */
	static long digest(TransactionGraph graph, Id root, Map<Id, Long> retirements) {
		Map<Id, Long> stamps = new TreeMap<>();
		Item rootItem = graph.items.get(root);
		if (rootItem != null) for (Item item : rootItem.reachableItems()) stamps.put(item.id(), graph.stamp(item.id()));
		StringBuilder text = new StringBuilder(root.toString());
		for (Map.Entry<Id, Long> entry : stamps.entrySet()) text.append('\n').append(entry.getKey()).append(' ').append(entry.getValue());
		for (Map.Entry<Id, Long> entry : new TreeMap<>(retirements).entrySet()) {
			text.append("\nretired ").append(entry.getKey()).append(' ').append(entry.getValue());
		}
		return ByteBuffer.wrap(sha256(text.toString())).getLong();
	}

	/**
	 * Return the records, among what root reaches, that changed after the watermark since: items
	 * stamped later, everything below links stamped later, and later retirements that root could see.
	 */
	static JSONObject delta(TransactionGraph graph, Id root, long since, Map<Id, Long> retirements) {
		Item rootItem = graph.items.get(root);
		List<Item> records = new ArrayList<>();
		if (rootItem != null) {
			Set<Item> selected = new HashSet<>();
			Deque<Item> branches = new ArrayDeque<>();
			for (Item item : rootItem.reachableItems()) {
				if (graph.stamp(item.id()) > since) selected.add(item);
				for (Item child : item) {
					for (Id link : item.linkIds(child)) if (graph.linkStamp(link) > since) branches.add(child);
				}
			}
			Set<Item> below = new HashSet<>();
			while (!branches.isEmpty()) {
				Item item = branches.remove();
				if (below.add(item)) for (Item child : item) branches.add(child);
			}
			selected.addAll(below);
			for (Item item : graph.items.values()) if (selected.contains(item)) records.add(item);
		}
		Set<Id> retired = new TreeSet<>();
		for (Map.Entry<Id, Long> entry : retirements.entrySet()) if (entry.getValue() > since) retired.add(entry.getKey());
		return Wire.records(new Snapshot(root, graph.items, graph.versions, retired), records);
	}

	private static byte[] sha256(String text) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
