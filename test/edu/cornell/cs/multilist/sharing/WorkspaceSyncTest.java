package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.app.SignInRequired;
import edu.cornell.cs.multilist.app.Workspace;
import edu.cornell.cs.multilist.model.Item;
import java.util.List;
import java.util.Map;

/**
 * Two workspaces share a checklist through a real server, sending the requests of
 * SharingProtocol, SyncRun, and Workspace as a client of the server would.
 */
final class WorkspaceSyncTest {
	private WorkspaceSyncTest() {}

	/** Run the scenario against the server at origin, signed in with the session token key. */
	static void run(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Trip");
		author.open(child(author, "Trip"));
		author.newItem(false, "Tent");
		author.newItem(true, "Stove");
		Workspace.Publish publication = author.publish(origin + "/");
		finish(publication);
		String link = publication.link;
		assert link.equals(author.publishedLink());

		TestSessions readerSessions = new TestSessions();
		Workspace reader = Workspace.Companion.load(null, readerSessions);
		reader.newItem(false, "Shared");
		reader.open(child(reader, "Shared"));
		finish(reader.attach("  " + link + "  "));
		assert reader.getPosition().current().name().equals("Trip") : "The attached checklist is shown.";
		assert reader.isShared(child(reader, "Tent"));
		try {
			reader.newItem(false, "Lantern");
			throw new AssertionError("A shared item needs a signed-in user.");
		} catch (SignInRequired expected) {
			assert expected.getOrigin().equals(origin);
		}
		readerSessions.saveSession(origin, key, "tester@example.com");
		reader.newItem(false, "Lantern");
		assert !reader.tap(child(reader, "Tent"));
		assert child(reader, "Tent").isComplete();
		assert reader.sessionToken().equals(key);
		SyncReport sent = sync(reader);
		assert sent.warning(true) == null && "Shared lists synced.".equals(sent.notice(true));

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

		// A shared list opened inside another one is linked on the server, so readers see it.
		author.up();
		author.newItem(false, "Gear");
		author.open(child(author, "Gear"));
		author.newItem(false, "Rope");
		Workspace.Publish gear = author.publish(origin + "/");
		finish(gear);
		author.up();
		author.open(child(author, "Trip"));
		finish(author.attach(gear.link));
		assert author.getPosition().current().name().equals("Gear");
		author.up();
		assert author.isShared(child(author, "Gear"));
		sync(author);
		sync(reader);
		reader.open(child(reader, "Gear"));
		assert child(reader, "Rope") != null : "The nested shared list reached the reader.";
		reader.up();

		// Pasting a shared list into another links it too, but not inside itself or a private item.
		author.up();
		author.newItem(false, "Food");
		author.open(child(author, "Food"));
		author.newItem(false, "Rice");
		finish(author.publish(origin + "/"));
		author.up();
		author.toggleSelected(child(author, "Food"));
		author.open(child(author, "Trip"));
		author.paste();
		author.clearSelection();
		assert author.isShared(child(author, "Food"));
		author.up();
		author.newItem(false, "Notes");
		author.toggleSelected(child(author, "Notes"));
		author.toggleSelected(child(author, "Trip"));
		author.open(child(author, "Trip"));
		try {
			author.paste();
			throw new AssertionError("A private item or a cycle cannot be linked in a shared list.");
		} catch (Item.Warning expected) {
			assert expected.getMessage().startsWith("Only shared items");
		}
		author.clearSelection();
		sync(author);
		sync(reader);
		reader.open(child(reader, "Food"));
		assert child(reader, "Rice") != null : "The pasted shared list reached the reader.";
		System.out.println("Two workspaces shared a checklist through the protocol.");
	}

	/**
	 * A device disconnects from the server at origin, changes its copy of a shared list, and shares
	 * it again: the server's copies of the items it has win, and the items added while disconnected
	 * join them. Then the device disconnects again and shares with another server address.
	 */
	static void disconnect(String origin, String key) throws Exception {
		String elsewhere = origin.replace("127.0.0.1", "localhost");
		Workspace device = Workspace.Companion.load(null, new TestSessions(key, origin, elsewhere));
		device.newItem(false, "Pack");
		device.open(child(device, "Pack"));
		device.newItem(false, "Boots");
		device.newItem(true, "Snacks");
		device.newItem(false, "Map");
		Workspace.Publish pack = device.publish(origin + "/");
		finish(pack);
		Workspace other = Workspace.Companion.load(null, new TestSessions(key, origin));
		finish(other.attach(pack.link));

		assert !elsewhere.equals(origin);
		device.up();
		device.newItem(false, "Hike");
		device.open(child(device, "Hike"));
		try {
			device.publish(elsewhere + "/");
			throw new AssertionError("A connected device shares with one server.");
		} catch (Item.Warning expected) {
			assert expected.getMessage().contains("one sharing server");
		}
		device.up();
		device.open(child(device, "Pack"));
		device.rename(child(device, "Map"), "Trail map");
		try {
			device.disconnect();
			throw new AssertionError("Edits waiting to be sent keep the device connected.");
		} catch (Item.Warning expected) {
			assert expected.getMessage().startsWith("Some changes have not reached the server");
		}
		sync(device);
		assert origin.equals(device.disconnect()) && device.server() == null;
		assert !device.isShared(device.getPosition().current()) && device.publishedLink() == null;

		// Disconnected, the device edits its copy privately while the other device edits the shared one.
		device.newItem(false, "Tent");
		device.rename(child(device, "Boots"), "Old boots");
		device.open(child(device, "Trail map"));
		device.newItem(false, "Compass");
		device.up();
		other.rename(child(other, "Boots"), "Hiking boots");
		assert !other.tap(child(other, "Snacks"));
		other.newItem(false, "Water");
		sync(other);

		// Sharing again reunites the list with the server's copy and keeps the new items.
		finish(device.publish(origin + "/"));
		assert pack.link.equals(device.publishedLink()) && origin.equals(device.server());
		assert child(device, "Hiking boots") != null : "The server's copy of an item wins.";
		assert find(device, "Old boots") == null && find(device, "Snacks") == null;
		assert child(device, "Water") != null && child(device, "Tent") != null;
		device.open(child(device, "Trail map"));
		assert child(device, "Compass") != null : "An item added under a shared item while disconnected is kept.";
		device.up();
		assert device.isShared(child(device, "Tent"));
		sync(other);
		assert child(other, "Tent") != null;
		other.open(child(other, "Trail map"));
		assert child(other, "Compass") != null;

		// Disconnected again, the device can share with another server.
		device.disconnect();
		device.up();
		device.open(child(device, "Hike"));
		finish(device.publish(elsewhere + "/"));
		assert elsewhere.equals(device.server());
		System.out.println("A device disconnected from its server and shared its lists again.");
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
