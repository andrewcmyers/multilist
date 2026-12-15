package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Position;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.util.Iterator;

/** Standalone file-format regression tests. Run with Java assertions enabled (-ea). */
public class IOTest {
	public static void main(String[] args) throws IOException {
		roundTripsSharedItemsWithoutExportingOtherLists();
		repairsCyclesAndRebuildsParentLinks();
		readsExistingBackup();
		importsLegacyChecklists();
		migratesSavedState();
		rejectsInvalidFiles();
	}

	private static void roundTripsSharedItemsWithoutExportingOtherLists() throws IOException {
		Item root = new Item();
		Item trip = new Item("Trip", root);
		new Item("Other list", root);
		Item first = new Item("First", trip);
		Item second = new Item("Second", trip);
		Item shared = new Item("Shoes", first);
		second.addKid(shared);
		shared.setNote("Walking shoes");
		shared.setDueDate(new MilliDate(100));
		shared.setRemoveOnFulfill(true);
		shared.setCompleted(false, new MilliDate(0));

		Item imported = (Item) IO.importFromFile(new ByteArrayInputStream(export(trip)));
		assert imported.isRoot() && imported.numKids() == 2;
		Iterator<Item> children = imported.orderedKids().iterator();
		Item importedFirst = children.next();
		Item importedSecond = children.next();
		assert "First".equals(importedFirst.name()) && "Second".equals(importedSecond.name());
		Item importedShared = importedFirst.iterator().next();
		assert importedSecond.hasKid(importedShared);
		assert importedShared.invariant() && importedShared.removeWhenComplete();
		assert !importedShared.isComplete();
		assert "Walking shoes".equals(importedShared.note());
		assert importedShared.dueDate().getTimeMillis() == 100;
		assert !new String(export(trip), "ISO-8859-1").contains("Other list");
		assert new String(export(trip), "UTF-8").startsWith("{");

		Model backup = (Model) IO.importFromFile(new ByteArrayInputStream(export(root)));
		assert backup.root.isRoot() && backup.root.numKids() == 2;

		Item recipientRoot = new Item();
		Item destination = new Item("Recipient list", recipientRoot);
		Item existing = new Item("Keep this", destination);
		Position recipient = new Position(new Model(recipientRoot));
		recipient.moveDownTo(destination);
		Item incomingTrip = backup.root.orderedKids().iterator().next();
		recipient.importChecklists(backup);
		assert destination.numKids() == 3 && destination.hasKid(existing);
		assert destination.hasKid(incomingTrip) && backup.root.numKids() == 0;
		Iterator<Item> parents = incomingTrip.parents().iterator();
		assert parents.next() == destination && !parents.hasNext();
		assert destination.invariant() && incomingTrip.invariant();
	}

	private static void repairsCyclesAndRebuildsParentLinks() throws IOException {
		Item root = new Item();
		Item first = new Item("First", root);
		Item second = new Item("Second", root);
		Item shared = new Item("Shared", first);
		second.addKid(shared);
		first.addKid(first);
		shared.addKid(first);
		Item unrelated = new Item();
		unrelated.addKid(shared);

		// Simulate a file with a missing backlink and an unrelated parent.
		Iterator<Item> backlinks = shared.parents().iterator();
		while (backlinks.hasNext()) {
			if (backlinks.next() == first) backlinks.remove();
		}

		Model imported = (Model) IO.importFromFile(new ByteArrayInputStream(serialize(new Model(root))));
		Iterator<Item> children = imported.root.orderedKids().iterator();
		Item importedFirst = children.next();
		Item importedSecond = children.next();
		Item importedShared = importedFirst.orderedKids().iterator().next();
		assert "First".equals(importedFirst.name()) && "Second".equals(importedSecond.name());
		assert importedFirst.numKids() == 1 && importedShared.numKids() == 0;
		assert importedSecond.hasKid(importedShared);
		int parentCount = 0;
		for (Item parent : importedShared.parents()) {
			assert parent == importedFirst || parent == importedSecond;
			parentCount++;
		}
		assert parentCount == 2;
		assert imported.root.isRoot() && imported.root.invariant();
		assert importedFirst.invariant() && importedSecond.invariant() && importedShared.invariant();
	}

	private static void readsExistingBackup() throws IOException {
		Model backup = (Model) IO.importFromFile(new FileInputStream("todo.mlist"));
		assert backup.root.isRoot() && backup.root.numKids() > 0;
	}

	/** A checklist exported with Java serialization by an earlier version still imports. */
	private static void importsLegacyChecklists() throws IOException {
		Item root = new Item();
		Item trip = new Item("Trip", root);
		new Item("Tent", trip);
		Item imported = (Item) IO.importFromFile(new ByteArrayInputStream(serialize(trip.copyChecklist())));
		assert imported.name().equals("Trip") && imported.orderedKids().iterator().next().name().equals("Tent");
	}

	/**
	 * State saved with Java serialization before items had IDs migrates to JSON state that reads
	 * back the same. State serialized when IDs were strings is no longer read, and is rejected.
	 */
	private static void migratesSavedState() throws IOException {
		Model legacy = IO.decodeLegacyState(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("todo.mlist")));
		String saved = IO.encodeState(legacy);
		Model restored = IO.decodeState(saved);
		assert IO.encodeState(restored).equals(saved);
		assert restored.root.numKids() > 0 && restored.sharing().subscriptions().isEmpty();
		try {
			IO.decodeLegacyState(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("test/fixtures/state.ser")));
			throw new AssertionError("Expected state saved with string IDs to be rejected");
		} catch (IOException expected) {
			// That state's Sharing is no longer serializable.
		}
		// The JSON conversion of that state, with its sharing state, reads back the same.
		Model shared = IO.decodeState(java.nio.file.Files.readString(java.nio.file.Path.of("test/fixtures/state.json")));
		String sharedSaved = IO.encodeState(shared);
		assert IO.encodeState(IO.decodeState(sharedSaved)).equals(sharedSaved);
		assert shared.sharing().subscriptions().size() == 2 && shared.sharing().hasPending();
		try {
			IO.decodeState("{}");
		} catch (IOException expected) {
			return;
		}
		throw new AssertionError("Expected invalid saved state to be rejected");
	}

	private static void rejectsInvalidFiles() throws IOException {
		expectInvalid(new byte[] {1, 2, 3});
		expectInvalid(serialize(new java.util.Date(0)));
		expectInvalid("{\"format\": \"multilist\"}".getBytes("UTF-8"));
		Item root = new Item();
		new Item("List", root);
		String newer = new String(export(root), "UTF-8").replaceFirst("\"version\": *1", "\"version\": 2");
		assert newer.contains("\"version\": 2") || newer.contains("\"version\":2");
		expectInvalid(newer.getBytes("UTF-8"));
	}

	private static void expectInvalid(byte[] contents) throws IOException {
		try {
			IO.importFromFile(new ByteArrayInputStream(contents));
		} catch (IOException expected) {
			return;
		}
		throw new AssertionError("Expected import to reject invalid content");
	}

	private static byte[] export(Item item) throws IOException {
		ByteArrayOutputStream file = new ByteArrayOutputStream();
		IO.exportToFile(item, file);
		return file.toByteArray();
	}

	private static byte[] serialize(Object object) throws IOException {
		ByteArrayOutputStream file = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(file)) {
			out.writeObject(object);
		}
		return file.toByteArray();
	}
}
