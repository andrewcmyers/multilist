package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.app.Workspace;
import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.SyncEdit;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Checklists that share items through the server's global store: one published inside another,
 * edits and completion seen through either link, and one-shot retirement across links.
 */
final class GlobalStoreTest {
	private GlobalStoreTest() {}

	/** Run the scenarios against the server at origin, signed in with the session token key. */
	static void run(String origin, String key) throws Exception {
		publishAroundASharedChecklist(origin, key);
		completeThroughAnotherLink(origin, key);
		reopenThroughAnotherLink(origin, key);
		annotateSharedItems(origin, key);
		retireAOneShotWithAChildElsewhere(origin, key);
		linkNewItemsUnderStoredOnes(origin, key);
		shareTheLargestList(origin, key);
		System.out.println("Checklists shared items through the global store.");
	}

	/** A private checklist containing a shared one publishes, and edits show through both links. */
	private static void publishAroundASharedChecklist(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Gear");
		Item gear = child(author, "Gear");
		author.open(gear);
		author.newItem(false, "Tent");
		author.newItem(false, "Stakes");
		Workspace.Publish gearPublication = author.publish(origin);
		finish(gearPublication);
		author.up();
		author.newItem(false, "Trip");
		Item trip = child(author, "Trip");
		author.toggleSelected(gear);
		author.open(trip);
		author.paste();
		author.clearSelection();
		author.newItem(false, "Tickets");
		Workspace.Publish tripPublication = author.publish(origin);
		finish(tripPublication);
		assert author.isShared(trip) && child(author, "Gear") == gear;

		Snapshot fromTrip = SharingClient.fetch(tripPublication.link);
		assert names(fromTrip).equals(java.util.Set.of("Trip", "Tickets", "Gear", "Tent", "Stakes")) : names(fromTrip);
		Snapshot fromGear = SharingClient.fetch(gearPublication.link);
		assert names(fromGear).equals(java.util.Set.of("Gear", "Tent", "Stakes")) : "The Gear link does not reach Trip.";

		// A reader of Trip checks off an item of Gear; the author sees it through both subscriptions.
		sync(author);
		String gearCursor = author.getModel().sharing().publishedRoot(gear).cursor();
		assert gearCursor != null;
		Workspace reader = Workspace.Companion.load(null, new TestSessions(key, origin));
		finish(reader.attach(tripPublication.link));
		reader.open(child(reader, "Gear"));
		reader.tap(child(reader, "Tent"));
		sync(reader);
		sync(author);
		assert find(gear, "Tent").isComplete();
		// The Gear link's sync after the change through the Trip link is a delta with Tent's new record.
		JSONObject delta = SharingClient.sync(gearPublication.link, List.of(), null, gearCursor).optJSONObject("delta");
		assert delta != null && records(delta).contains(find(gear, "Tent").id()) : "The delta through Gear includes Tent.";
	}

	/** Completion reaches a parent seen only through another link, and the reply does not reveal that parent. */
	private static void completeThroughAnotherLink(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Gear");
		Item gear = child(author, "Gear");
		author.open(gear);
		author.newItem(false, "Tent");
		Workspace.Publish gearPublication = author.publish(origin);
		finish(gearPublication);
		author.up();
		author.newItem(false, "Trip");
		Item trip = child(author, "Trip");
		author.toggleSelected(gear);
		author.open(trip);
		author.paste();
		author.clearSelection();
		Workspace.Publish tripPublication = author.publish(origin);
		finish(tripPublication);
		assert !SharingClient.fetch(tripPublication.link).items.get(trip.id()).isComplete();

		Checkoff tent = Checkoff.complete(Id.random(), find(gear, "Tent").id());
		JSONObject reply = SharingClient.sync(gearPublication.link, List.of(tent), null);
		JSONArray effects = reply.getJSONArray("outcomes").getJSONObject(0).getJSONArray("effects");
		for (int i = 0; i < effects.length(); i++) {
			assert !Id.parse(effects.getJSONObject(i).getString("itemId")).equals(trip.id()) : "The Gear link revealed Trip.";
		}
		assert SharingClient.fetch(tripPublication.link).items.get(trip.id()).isComplete();
	}

	/** Adding an incomplete item reopens the completed lists above it, including those seen only through another link. */
	private static void reopenThroughAnotherLink(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Gear");
		Item gear = child(author, "Gear");
		author.open(gear);
		author.newItem(false, "Packs");
		Item packs = child(author, "Packs");
		author.open(packs);
		author.newItem(false, "Tent");
		author.tap(child(author, "Tent"));
		author.up();
		Workspace.Publish gearPublication = author.publish(origin);
		finish(gearPublication);
		author.up();
		author.newItem(false, "Trip");
		Item trip = child(author, "Trip");
		author.toggleSelected(gear);
		author.open(trip);
		author.paste();
		author.clearSelection();
		author.up();
		author.tap(trip);
		author.open(trip);
		Workspace.Publish tripPublication = author.publish(origin);
		finish(tripPublication);
		assert SharingClient.fetch(tripPublication.link).items.get(trip.id()).isComplete();

		author.open(gear);
		author.open(packs);
		author.newItem(false, "Stove");
		assert !packs.isComplete() && !gear.isComplete() && !trip.isComplete() : "The preview reopens every list above Stove.";
		sync(author);
		assert !packs.isComplete() && !gear.isComplete() && !trip.isComplete() : "The server reopens every list above Stove.";
		Snapshot fromGear = SharingClient.fetch(gearPublication.link);
		assert !fromGear.items.get(packs.id()).isComplete() && !fromGear.items.get(gear.id()).isComplete();
		assert !SharingClient.fetch(tripPublication.link).items.get(trip.id()).isComplete() : "Trip stays complete.";
	}

	/**
	 * Annotations on the server leave their parents' completion as it was, cannot be checked off,
	 * and serve as locks: of two renames from the same name, only the first is accepted.
	 */
	private static void annotateSharedItems(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Tasks");
		Item tasks = child(author, "Tasks");
		author.open(tasks);
		author.newItem(false, "Write report");
		author.newItem(false, "Send invoice");
		Item report = child(author, "Write report"), invoice = child(author, "Send invoice");
		author.tap(invoice);
		Workspace.Publish publication = author.publish(origin);
		finish(publication);
		String link = publication.link;

		Id owner = Id.random(), status = Id.random();
		assert outcome(SharingClient.sync(link, List.of(SyncEdit.create(Id.random(), owner, report.id(), Id.random(),
				"owner: none", "", null, false, true)), key)).equals("accepted");
		assert outcome(SharingClient.sync(link, List.of(SyncEdit.create(Id.random(), status, invoice.id(), Id.random(),
				"status: sent", "", null, false, true)), key)).equals("accepted");
		Snapshot stored = SharingClient.fetch(link);
		assert stored.items.get(owner).isAnnotation() && stored.items.get(status).isAnnotation();
		assert !stored.items.get(report.id()).isComplete() : "An annotation does not complete an open item.";
		assert stored.items.get(invoice.id()).isComplete() : "An annotation does not reopen a completed item.";
		assert outcome(SharingClient.sync(link, List.of(Checkoff.complete(Id.random(), owner)), key)).equals("conflict");

		// Two agents claim the report at once: the first rename wins, and the second conflicts.
		assert outcome(SharingClient.sync(link, List.of(SyncEdit.content(Id.random(), owner, "name", "owner: none",
				"owner: agent-1")), key)).equals("accepted");
		assert outcome(SharingClient.sync(link, List.of(SyncEdit.content(Id.random(), owner, "name", "owner: none",
				"owner: agent-2")), key)).equals("conflict");
		assert SharingClient.fetch(link).items.get(owner).name().equals("owner: agent-1");

		// The report is checked off directly, its annotation notwithstanding.
		assert outcome(SharingClient.sync(link, List.of(Checkoff.complete(Id.random(), report.id())), key)).equals("accepted");
		stored = SharingClient.fetch(link);
		assert stored.items.get(report.id()).isComplete() && stored.items.get(tasks.id()).isComplete();

		// Removing an annotation leaves its parent as it was, and the author's device sees the annotations.
		Id ownerLink = stored.items.get(report.id()).linkId(stored.items.get(owner));
		assert outcome(SharingClient.sync(link, List.of(SyncEdit.remove(Id.random(), report.id(), ownerLink)), key))
				.equals("accepted");
		stored = SharingClient.fetch(link);
		assert !stored.items.containsKey(owner) || !stored.items.get(report.id()).hasKid(stored.items.get(owner));
		assert stored.items.get(report.id()).isComplete();
		sync(author);
		Item synced = find(invoice, "status: sent");
		assert synced.isAnnotation() && invoice.isComplete() && !invoice.hasIncompleteKids();
		System.out.println("Annotations left completion alone and served as locks.");
	}

	/** Return the status of the first outcome in the reply to a sync. */
	private static String outcome(JSONObject reply) {
		return reply.getJSONArray("outcomes").getJSONObject(0).getString("status");
	}

	/** A completed one-shot retires when its child stays reachable through another link, and is announced to the links that saw it. */
	private static void retireAOneShotWithAChildElsewhere(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Errands");
		Item errands = child(author, "Errands");
		author.open(errands);
		author.newItem(false, "Post office");
		Item postOffice = child(author, "Post office");
		author.open(postOffice);
		author.newItem(false, "Stamps");
		Item stamps = child(author, "Stamps");
		author.tap(stamps);
		author.up();
		// Completing Stamps in a private one-shot would remove it here, so it becomes one-shot once complete.
		postOffice.setRemoveOnFulfill(true);
		Workspace.Publish publication = author.publish(origin);
		finish(publication);
		Checkoff early = Checkoff.complete(Id.random(), postOffice.id());
		JSONObject first = SharingClient.sync(publication.link, List.of(early), key);
		assert oneShotStatus(first).equals("wouldOrphan") : "Without another link, Stamps would be lost.";

		String stampsLink = SharingProtocol.link(origin, stamps.id());
		SharingClient.fetch(stampsLink);
		Checkoff retry = Checkoff.complete(Id.random(), postOffice.id());
		JSONObject second = SharingClient.sync(publication.link, List.of(retry), key);
		assert oneShotStatus(second).equals("accepted");
		Snapshot after = SharingClient.fetch(publication.link);
		assert !after.items.containsKey(postOffice.id()) && after.retiredItems.contains(postOffice.id());
		assert SharingClient.fetch(stampsLink).items.containsKey(stamps.id());
	}

	/**
	 * New items under items the server already has are linked there, as when a device that was
	 * disconnected shares its copy again, but the server keeps its own copies of those items.
	 */
	private static void linkNewItemsUnderStoredOnes(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Shared");
		Item shared = child(author, "Shared");
		author.open(shared);
		Workspace.Publish publication = author.publish(origin);
		finish(publication);
		Id root = Id.random(), added = Id.random();
		JSONObject body = new JSONObject().put("root", root.toString()).put("items", new JSONArray()
				.put(record(root, "Container", new JSONArray().put(link(shared.id()))))
				.put(record(shared.id(), "Renamed here", new JSONArray().put(link(added))))
				.put(record(added, "Added", new JSONArray())));
		SharingClient.Response response = SharingClient.send(new HttpRequest("PUT", SharingProtocol.link(origin, root), key,
				body.toString()));
		assert response.status == 200 : response.status + " " + response.body;
		Snapshot stored = SharingClient.fetch(publication.link);
		assert stored.items.get(shared.id()).name().equals("Shared") : "The server keeps its copy of a stored item.";
		assert stored.items.containsKey(added) : "The new item is linked under the stored item.";
	}

	/** A list grows to 10,000 items, the regular server's limit, through publishing and syncing, and no further. */
	private static void shareTheLargestList(String origin, String key) throws Exception {
		Workspace author = Workspace.Companion.load(null, new TestSessions(key, origin));
		author.newItem(false, "Library");
		author.open(child(author, "Library"));
		for (int i = 1; i < 9_999; i++) author.newItem(false, String.format("Book number %05d", i));
		long start = System.nanoTime();
		Workspace.Publish publication = author.publish(origin);
		int sent = publication.request.body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
		assert sent < SharingProtocol.MAX_RESPONSE / 4 : sent;
		finish(publication);
		Workspace reader = Workspace.Companion.load(null, new TestSessions(key, origin));
		finish(reader.attach(publication.link));
		assert reader.getPosition().current().numKids() == 9_998;
		reader.newItem(false, "One more");
		sync(reader);
		sync(author);
		assert child(author, "One more") != null;
		reader.newItem(false, "Too many");
		SyncRun refused = reader.startSync(true, 0);
		for (HttpRequest request = refused.next(); request != null; request = refused.next()) {
			SharingClient.Response response = SharingClient.send(request);
			refused.receive(response.status, response.body);
		}
		assert reader.finishSync(refused).warning(true).startsWith("Some shared edits were rejected");
		for (Item item : reader.getPosition().current()) assert !item.name().equals("Too many");
		System.out.printf("A list of 10,000 items (%,d bytes) was shared, opened, and synced in %.1f s.%n",
				sent, (System.nanoTime() - start) / 1e9);
	}

	private static JSONObject record(Id id, String name, JSONArray children) {
		return new JSONObject().put("id", id.toString()).put("name", name).put("note", "").put("due", JSONObject.NULL)
				.put("oneShot", false).put("completed", false).put("completionIds", new JSONArray())
				.put("version", id.toString()).put("children", children);
	}

	private static JSONObject link(Id child) {
		return new JSONObject().put("itemId", child.toString()).put("id", Id.random().toString());
	}

	private static String oneShotStatus(JSONObject reply) {
		JSONArray effects = reply.getJSONArray("outcomes").getJSONObject(0).getJSONArray("effects");
		for (int i = 0; i < effects.length(); i++) {
			JSONObject effect = effects.getJSONObject(i);
			if (effect.getString("type").equals("oneShotRemoval")) return effect.getString("status");
		}
		throw new AssertionError("No one-shot removal effect: " + reply);
	}

	private static java.util.Set<Id> records(JSONObject delta) {
		java.util.Set<Id> ids = new java.util.HashSet<>();
		JSONArray items = delta.getJSONArray("items");
		for (int i = 0; i < items.length(); i++) ids.add(Id.parse(items.getJSONObject(i).getString("id")));
		return ids;
	}

	private static java.util.Set<String> names(Snapshot snapshot) {
		java.util.Set<String> names = new java.util.HashSet<>();
		for (Item item : snapshot.items.values()) names.add(item.name());
		return names;
	}

	private static Item child(Workspace workspace, String name) {
		return find(workspace.getPosition().current(), name);
	}

	private static Item find(Item parent, String name) {
		for (Item item : parent) if (item.name().equals(name)) return item;
		throw new AssertionError("Missing " + name);
	}

	private static void finish(Workspace.Exchange exchange) throws Exception {
		SharingClient.Response response = SharingClient.send(exchange.request);
		exchange.finish(response.status, response.body);
	}

	private static void sync(Workspace workspace) throws Exception {
		SyncRun run = workspace.startSync(true, 0);
		for (HttpRequest request = run.next(); request != null; request = run.next()) {
			SharingClient.Response response = SharingClient.send(request);
			run.receive(response.status, response.body);
		}
		SyncReport report = workspace.finishSync(run);
		assert report.warning(true) == null : report.warning(true);
	}
}
