package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.app.KeyRequired;
import edu.cornell.cs.multilist.app.KeyStore;
import edu.cornell.cs.multilist.app.Workspace;
import edu.cornell.cs.multilist.model.Item;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Two workspaces share a checklist through a real server, sending the requests of
 * SharingProtocol, SyncRun, and Workspace as a client of the server would.
 */
final class WorkspaceSyncTest {
	private WorkspaceSyncTest() {}

	/** Keys saved in memory. */
	private static final class Keys implements KeyStore {
		final Map<String, String> keys = new HashMap<>();
		@Override public String key(String origin) { return keys.get(origin); }
		@Override public void saveKey(String origin, String key) { keys.put(origin, key); }
	}

	/** Run the scenario against the server at origin, whose publishing key is key. */
	static void run(String origin, String key) throws Exception {
		Keys authorKeys = new Keys();
		Workspace author = Workspace.Companion.load(null, authorKeys);
		author.newItem(false, "Trip");
		author.open(child(author, "Trip"));
		author.newItem(false, "Tent");
		author.newItem(true, "Stove");
		Workspace.Publish publication = author.publish(origin + "/", key);
		finish(publication);
		String link = publication.link;
		assert link.equals(author.publishedLink()) && key.equals(authorKeys.keys.get(origin));

		Workspace reader = Workspace.Companion.load(null, new Keys());
		reader.newItem(false, "Shared");
		reader.open(child(reader, "Shared"));
		finish(reader.attach("  " + link + "  "));
		assert reader.getPosition().current().name().equals("Trip") : "The attached checklist is shown.";
		assert reader.isShared(child(reader, "Tent"));
		try {
			reader.newItem(false, "Lantern");
			throw new AssertionError("A shared item needs the publishing key.");
		} catch (KeyRequired expected) {
			assert expected.getOrigin().equals(origin);
		}
		reader.saveStorageKey(key);
		reader.newItem(false, "Lantern");
		assert !reader.tap(child(reader, "Tent"));
		assert child(reader, "Tent").isComplete();
		assert reader.storageKey().equals(key);
		SyncReport sent = sync(reader);
		assert sent.warning(true) == null && "Shared checklists synced.".equals(sent.notice(true));

		sync(author);
		assert child(author, "Lantern") != null && child(author, "Tent").isComplete();
		author.remove(List.of(child(author, "Stove")), false);
		assert sync(author).changed;
		assert sync(reader).changed;
		assert find(reader, "Stove") == null;

		// A failed write keeps its edit pending and stops the run before later batches.
		reader.rename(child(reader, "Lantern"), "Camp lantern");
		SyncRun offline = reader.startSync(true, 1);
		assert offline.next() != null;
		offline.fail();
		assert offline.next() == null;
		SyncReport failed = reader.finishSync(offline);
		assert "Could not sync. Pending edits are saved on this device.".equals(failed.warning(true));
		assert failed.warning(false) == null;
		sync(reader);
		sync(author);
		assert child(author, "Camp lantern") != null;
		System.out.println("Two workspaces shared a checklist through the protocol.");
	}

	/** Return the child of the workspace's current item named name, or fail. */
	private static Item child(Workspace workspace, String name) {
		Item item = find(workspace, name);
		if (item == null) throw new AssertionError("Missing " + name);
		return item;
	}

	/** Return the child of the workspace's current item named name, or null. */
	private static Item find(Workspace workspace, String name) {
		for (Item item : workspace.getPosition().current()) if (item.name().equals(name)) return item;
		return null;
	}

	/** Send the exchange's request and apply the response. */
	private static void finish(Workspace.Exchange exchange) throws Exception {
		SharingClient.Response response = SharingClient.send(exchange.request);
		exchange.finish(response.status, response.body);
	}

	/** Sync every shared checklist of the workspace. */
	private static SyncReport sync(Workspace workspace) throws Exception {
		SyncRun run = workspace.startSync(true, 0);
		for (HttpRequest request = run.next(); request != null; request = run.next()) {
			SharingClient.Response response = SharingClient.send(request);
			run.receive(response.status, response.body);
		}
		return workspace.finishSync(run);
	}
}
