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

	/**
	 * The Shared item: a user who signs in sees, under Shared at the top level, the lists they have
	 * shared from any device, and shared lists and items that they added to it, but not other
	 * lists others shared with them. Removing a list from Shared removes it there on every device and
	 * keeps the list. Signing out removes Shared.
	 */
	static void shared(String origin, String key) throws Exception {
		String email = "shared-" + java.util.UUID.randomUUID() + "@example.com", password = "correct horse battery";

		// Signing up shows an empty Shared first.
		Workspace phone = Workspace.Companion.load(null, new TestSessions());
		phone.newItem(false, "Errands");
		Workspace.SignUp signUp = phone.signUp(origin, email, password);
		finish(signUp);
		finish(phone.confirm(origin, email, signUp.getCode()));
		Item phoneShared = first(phone);
		assert phone.isFolder(phoneShared) && phoneShared.name().equals("Shared") && phoneShared.numKids() == 0;

		// Sharing a list adds it under Shared, and it stays where it was.
		phone.newItem(false, "Groceries");
		phone.open(child(phone, "Groceries"));
		phone.newItem(false, "Milk");
		finish(phone.publish(origin));
		phone.up();
		assert phoneShared.hasKid(child(phone, "Groceries"));

		// A list someone else shared, opened here, is not under Shared.
		Workspace friend = Workspace.Companion.load(null, new TestSessions(key, origin));
		friend.newItem(false, "Party");
		friend.open(child(friend, "Party"));
		Workspace.Publish party = friend.publish(origin);
		finish(party);
		finish(phone.attach(party.link));
		phone.up();
		assert child(phone, "Party") != null;
		sync(phone);
		assert phoneShared.numKids() == 1 : "Only the lists the user shared are under Shared.";

		// Shared refuses items that are not shared lists.
		phone.open(phoneShared);
		refuses(() -> phone.newItem(false, "Socks"));
		refuses(() -> phone.publish(origin));
		refuses(() -> phone.attach(party.link));
		phone.up();
		refuses(() -> phone.remove(List.of(phoneShared), true));

		// Joining the server on a new device shows Shared, which the first sync fills.
		Workspace laptop = Workspace.Companion.load(null, new TestSessions());
		finish(laptop.signIn(origin, email, password));
		Item laptopShared = first(laptop);
		assert laptop.isFolder(laptopShared) && laptopShared.numKids() == 0;
		assert laptop.automaticSyncDelay(0) != null : "A sync is due at once, though no lists are shared here yet.";
		sync(laptop);
		laptop.open(laptopShared);
		Item groceries = child(laptop, "Groceries");
		assert laptop.isShared(groceries) && laptopShared.numKids() == 1;
		laptop.open(groceries);
		assert child(laptop, "Milk") != null;
		laptop.up();

		// Removing a list from Shared removes it there everywhere, and the list remains.
		laptop.remove(List.of(groceries), true);
		assert laptopShared.numKids() == 0;
		sync(laptop);
		sync(phone);
		assert phoneShared.numKids() == 0 && child(phone, "Groceries") != null;

		// A device that signs in claims the lists it follows that the user created, but not others.
		Workspace tablet = Workspace.Companion.load(null, new TestSessions());
		finish(tablet.attach(origin + "/multilist/" + groceries.id()));
		tablet.up();
		finish(tablet.attach(party.link));
		tablet.up();
		finish(tablet.signIn(origin, email, password));
		sync(tablet);
		Item tabletShared = first(tablet);
		tablet.open(tabletShared);
		assert child(tablet, "Groceries") != null && tabletShared.numKids() == 1;
		tablet.up();
		sync(phone);
		assert phoneShared.numKids() == 1;

		// A list someone else shared, added to Shared, appears there on every device. Shared
		// refuses a private list, and then adds nothing.
		phone.toggleSelected(child(phone, "Party"));
		phone.toggleSelected(child(phone, "Errands"));
		phone.open(phoneShared);
		refuses(phone::paste);
		assert phoneShared.numKids() == 1;
		phone.up();
		phone.toggleSelected(child(phone, "Errands"));
		phone.open(phoneShared);
		phone.paste();
		assert child(phone, "Party") != null && phoneShared.numKids() == 2;
		phone.clearSelection();
		phone.up();
		sync(phone);
		sync(tablet);
		tablet.open(tabletShared);
		assert tabletShared.numKids() == 2 && child(tablet, "Party") != null;
		tablet.up();
		sync(phone);
		assert phoneShared.numKids() == 2 : "The server kept the list added to Shared.";

		// So does an item in a shared list, which other devices then follow through its own link.
		phone.open(child(phone, "Party"));
		phone.newItem(false, "Cake");
		sync(phone);
		phone.toggleSelected(child(phone, "Cake"));
		phone.up();
		phone.open(phoneShared);
		phone.paste();
		assert child(phone, "Cake") != null && phoneShared.numKids() == 3;
		phone.clearSelection();
		phone.up();
		sync(phone);
		sync(tablet);
		tablet.open(tabletShared);
		Item cake = child(tablet, "Cake");
		assert tabletShared.numKids() == 3 && cake != null && tablet.isShared(cake);
		assert tablet.getModel().sharing().publishedRoot(cake) != null : "The tablet follows the item through its own link.";
		tablet.up();
		sync(phone);
		assert phoneShared.numKids() == 3 : "The server kept the item added to Shared.";

		// Signing out removes Shared, unless lists are only there: then it stays as a private list.
		phone.signOut(origin);
		assert !phone.isFolder(phoneShared) && !phone.getModel().root.hasKid(phoneShared);
		Workspace watch = Workspace.Companion.load(null, new TestSessions());
		finish(watch.signIn(origin, email, password));
		sync(watch);
		Item watchShared = first(watch);
		watch.signOut(origin);
		assert !watch.isFolder(watchShared) && watch.getModel().root.hasKid(watchShared) && watchShared.numKids() == 3;
		System.out.println("Shared showed each user's shared lists on every device they signed in to.");
	}

	/**
	 * A completed private one-shot is removed, with the private items only in it, unless a shared
	 * list in it would then be gone from the device; a shared list also elsewhere stays there. When
	 * completing a shared list completes it, it goes once the server confirms that.
	 */
	static void privateOneShots(String origin, String key) throws Exception {
		// Another account shares Gear, so that it is not under the device's Shared.
		Workspace author = Workspace.Companion.load(null, new TestSessions());
		String email = "one-shots-" + java.util.UUID.randomUUID() + "@example.com";
		Workspace.SignUp signUp = author.signUp(origin, email, "correct horse battery");
		finish(signUp);
		finish(author.confirm(origin, email, signUp.getCode()));
		author.newItem(false, "Gear");
		author.open(child(author, "Gear"));
		author.newItem(false, "Rope");
		Workspace.Publish gear = author.publish(origin);
		finish(gear);

		Workspace device = Workspace.Companion.load(null, new TestSessions(key, origin));
		device.newItem(true, "Weekend");
		device.open(child(device, "Weekend"));
		device.newItem(false, "Buy food");
		finish(device.attach(gear.link));
		device.tap(child(device, "Rope"));
		sync(device);
		device.up();
		assert child(device, "Gear").isComplete();
		device.tap(child(device, "Buy food"));
		device.up();
		Item weekend = child(device, "Weekend");
		assert weekend.isComplete() : "Everything in Weekend is complete.";
		device.open(weekend);
		assert device.isShared(child(device, "Gear")) : "Weekend stays, since removing it would drop Gear from the device.";
		device.up();

		// With Gear also at the top level, a completed one-shot holding it is removed, and Gear stays.
		finish(device.attach(gear.link));
		device.up();
		device.newItem(true, "Holiday");
		device.open(child(device, "Holiday"));
		device.newItem(false, "Book hotel");
		finish(device.attach(gear.link));
		device.up();
		device.tap(child(device, "Book hotel"));
		assert device.getPosition().current().isRoot() : "The view leaves the removed one-shot.";
		assert find(device, "Holiday") == null && device.isShared(child(device, "Gear"));

		// When an item in a shared list completes a private one-shot, it goes once the server confirms.
		author.up();
		author.newItem(false, "Tools");
		author.open(child(author, "Tools"));
		author.newItem(false, "Hammer");
		Workspace.Publish tools = author.publish(origin);
		finish(tools);
		finish(device.attach(tools.link));
		device.up();
		device.newItem(true, "Project");
		device.open(child(device, "Project"));
		device.newItem(false, "Plan");
		finish(device.attach(tools.link));
		device.up();
		device.tap(child(device, "Plan"));
		device.open(child(device, "Tools"));
		device.tap(child(device, "Hammer"));
		device.up();
		device.up();
		assert child(device, "Project").isComplete() : "Project shows as complete at once.";
		sync(device);
		assert find(device, "Project") == null : "Project goes once the server confirms that Tools is complete.";
		assert device.isShared(child(device, "Tools")) && child(device, "Tools").isComplete();
		System.out.println("A completed private one-shot was removed unless a shared list was only in it.");
	}

	/** Return the first child of the workspace's top level, or fail. */
	private static Item first(Workspace workspace) {
		return workspace.getModel().root.orderedKids().iterator().next();
	}

	/** Fail unless action throws Item.Warning. */
	private static void refuses(ThrowingAction action) throws Exception {
		try {
			action.run();
		} catch (Item.Warning expected) {
			return;
		}
		throw new AssertionError("Expected a warning.");
	}

	private interface ThrowingAction {
		void run() throws Exception;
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
