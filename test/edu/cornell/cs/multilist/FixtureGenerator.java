package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Sharing;
import edu.cornell.cs.multilist.model.Sharing.Publication;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.SortOrder;
import edu.cornell.cs.multilist.model.SyncEdit;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Records the stored-format fixtures that FixtureTest checks. This was run once with the Java
 * model, before the model moved to Kotlin, and refuses to overwrite existing fixtures: the point of
 * the fixtures is that they come from the old implementation.
 */
public final class FixtureGenerator {
	static final Path DIR = Path.of("test/fixtures");

	public static void main(String[] args) throws Exception {
		Files.createDirectories(DIR);
		Model model = representativeModel();
		write("state.ser", serialize(model));
		Item checklist = model.root.orderedKids().iterator().next();
		ByteArrayOutputStream export = new ByteArrayOutputStream();
		IO.exportToFile(checklist, export);
		write("checklist.mlist", export.toByteArray());

		for (String name : FixtureTest.SERIALIZED) {
			Object stored = FixtureTest.read(FixtureTest.fixture(name));
			write(name + ".dump", ObjectDump.of(stored).getBytes(StandardCharsets.UTF_8));
		}
		write("wire.txt", FixtureTest.wire((Model) FixtureTest.read(Files.readAllBytes(DIR.resolve("state.ser"))))
				.getBytes(StandardCharsets.UTF_8));
		System.out.println("Wrote fixtures to " + DIR);
	}

	/** A model that sets every serialized field, through the same calls the app makes. */
	static Model representativeModel() throws Exception {
		Item root = new Item();
		Model model = new Model(root);
		Item groceries = new Item("Groceries", root);
		Item hardware = new Item("Hardware", root);
		Item milk = new Item("Milk", groceries);
		milk.setNote("2%, one gallon\nAsk for the \"good\" kind");
		Item batteries = new Item("Batteries", groceries);
		hardware.addKid(batteries);
		batteries.setDueDate(new MilliDate(1_765_000_000_000L));
		new Item("Tape", hardware).setCompleted(false, new MilliDate(1_765_000_100_000L));
		Item cake = new Item("Buy cake", groceries);
		cake.setRemoveOnFulfill(true);
		cake.setCompleted(false, new MilliDate(1_765_000_200_000L));
		milk.setCompleted(false, new MilliDate(1_765_000_300_000L));
		milk.setCompleted(true, new MilliDate(1_765_000_400_000L));
		hardware.setShowComplete(false);
		// LocalItemDate is the older date class, still accepted in stored files.
		java.lang.reflect.Constructor<?> legacyDate = Class.forName("edu.cornell.cs.multilist.model.LocalItemDate")
				.getDeclaredConstructor(java.time.LocalDate.class);
		legacyDate.setAccessible(true);
		new Item("Renew passport", hardware).setDueDate(
				(edu.cornell.cs.multilist.model.ItemDate) legacyDate.newInstance(java.time.LocalDate.of(2027, 3, 14)));
		groceries.sortKids(SortOrder.ALPHABETIC);

		// A checklist this device published, with queued offline edits.
		Item camping = new Item("Camping", root);
		Item tent = new Item("Tent", camping);
		Item stakes = new Item("Stakes", tent);
		Item stove = new Item("Stove", camping);
		stove.setRemoveOnFulfill(true);
		stove.setCompleted(false, new MilliDate(1_765_000_500_000L));
		Sharing sharing = model.sharing();
		Publication draft = sharing.preparePublish(camping);
		String origin = "https://lists.example";
		sharing.acceptPublication(origin + "/multilist/" + camping.id(), draft, draft.snapshot);
		Subscription published = sharing.subscription(camping);
		assert sharing.checkOff(stakes, false);
		sharing.queueEdit(published, SyncEdit.content(id(), tent.id(), "name", "Tent", "Big tent"));
		sharing.queueEdit(published, SyncEdit.create(id(), id(), camping.id(), id(), "Lantern", "", 1_765_100_000_000L, false));
		set(published, "cursor", id().toString());
		set(published, "confirmed", draft.snapshot);
		List<SyncEdit> drafts = new ArrayList<>();
		drafts.add(SyncEdit.due(id(), stove.id(), null, 1_765_200_000_000L));
		set(published, "drafts", drafts);

		// A checklist published by another device, opened here and attached under a private list.
		Item elsewhere = new Item();
		Item recipes = new Item("Recipes", elsewhere);
		new Item("Pancakes", recipes).setNote("Double the eggs");
		Snapshot remote = new Sharing().preparePublish(recipes).snapshot;
		Item opened = sharing.open(root, origin + "/multilist/" + recipes.id(), remote);
		sharing.attach(groceries, opened);
		set(sharing.subscription(opened), "refreshRequired", true);
		assert root.invariant();
		return model;
	}

	private static Id id() {
		return Id.random();
	}

	private static void set(Object owner, String field, Object value) throws ReflectiveOperationException {
		Field target = owner.getClass().getDeclaredField(field);
		target.setAccessible(true);
		target.set(owner, value);
	}

	static byte[] serialize(Object value) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
			out.writeObject(value);
		}
		return bytes.toByteArray();
	}

	private static void write(String name, byte[] contents) throws IOException {
		Path file = DIR.resolve(name);
		if (Files.exists(file)) throw new IOException("Refusing to overwrite fixture " + file);
		Files.write(file, contents);
	}

	private FixtureGenerator() {}
}
