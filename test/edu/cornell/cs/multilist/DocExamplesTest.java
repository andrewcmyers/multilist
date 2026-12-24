package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Model;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that the JSON examples in docs/import-format.md import as the document describes them.
 * Run from the repository root with Java assertions enabled (-ea).
 */
public class DocExamplesTest {
	public static void main(String[] args) throws IOException {
		String doc = Files.readString(Path.of("docs/import-format.md"));
		List<Object> imported = new ArrayList<>();
		Matcher block = Pattern.compile("```json\\n(.*?)```", Pattern.DOTALL).matcher(doc);
		while (block.find()) {
			imported.add(IO.importFromFile(new ByteArrayInputStream(block.group(1).getBytes(StandardCharsets.UTF_8))));
		}
		assert imported.size() == 3 : "The document has three complete examples, not " + imported.size();

		Item groceries = (Item) imported.get(0);
		assert groceries.name().equals("Groceries") && names(groceries).equals(List.of("Milk", "Bread"));
		Item milk = child(groceries, "Milk");
		assert milk.note().isEmpty() && milk.dueDate() == null && !milk.removeWhenComplete() && milk.showComplete()
				&& milk.numKids() == 0 && !milk.isComplete() && !groceries.isComplete() : "Left-out fields have their defaults.";

		Item trip = (Item) imported.get(1);
		assert names(trip).equals(List.of("Packing", "Book hotel", "Before leaving", "Buy snacks"));
		Item packing = child(trip, "Packing"), before = child(trip, "Before leaving");
		assert child(packing, "Charger") == child(before, "Charger") : "Charger is one item in two lists.";
		assert child(trip, "Book hotel").isComplete() && !trip.isComplete();
		assert child(trip, "Buy snacks").removeWhenComplete();
		assert trip.dueDate().getTimeMillis() == 1799470740000L && trip.note().contains("\n");

		Model backup = (Model) imported.get(2);
		assert names(backup.root).equals(List.of("Groceries", "Chores"));
		assert !backup.root.id().toString().equals("0c49dd20-0a4a-4b03-a2a9-769524327a69")
				&& !child(backup.root, "Groceries").id().toString().equals("c9fd648a-18c3-4083-838a-6cc883897933")
				: "Importing gives items written with UUIDs new IDs too.";

		// The mistakes the document says are refused are refused.
		block.reset();
		block.find();
		String first = block.group(1);
		refused(first.replace("{ \"name\": \"Milk\" }", "{ \"title\": \"Milk\" }"), "a missing name");
		refused(first.replace("{ \"name\": \"Bread\" }", "{ \"name\": \"Bread\" }, { \"name\": \"Bread\" }"),
				"two items with the same ID");
		String backupText = block.find() && block.find() ? block.group(1) : null;
		refused(backupText.replace("9fa4b4ea-21a2-4ab6-8d77-5fb20d8ba665", "a84458ce-6105-4958-87c8-ea22e79fa8aa"), "a repeated link ID");
		refused(first.replace("\"itemId\": \"Bread\"", "\"itemId\": \"Groceries\""), "a link to the root");
		refused(first.replace("\"itemId\": \"Bread\"", "\"itemId\": \"Eggs\""), "a link to a missing item");

		// Without completed, an item with children is complete exactly when they all are.
		String bothDone = first.replace("\"name\": \"Milk\"", "\"name\": \"Milk\", \"completed\": true")
				.replace("\"name\": \"Bread\"", "\"name\": \"Bread\", \"completed\": true");
		Item done = (Item) IO.importFromFile(new ByteArrayInputStream(bothDone.getBytes(StandardCharsets.UTF_8)));
		assert done.isComplete() && child(done, "Milk").isComplete();
		String oneDone = first.replace("\"name\": \"Milk\"", "\"name\": \"Milk\", \"completed\": true");
		Item open = (Item) IO.importFromFile(new ByteArrayInputStream(oneDone.getBytes(StandardCharsets.UTF_8)));
		assert !open.isComplete() && child(open, "Milk").isComplete() && !child(open, "Bread").isComplete();
		System.out.println("The examples in docs/import-format.md import as described.");
	}

	/** Fail unless importing text is refused; what describes the mistake. */
	private static void refused(String text, String what) {
		try {
			IO.importFromFile(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
		} catch (IOException expected) {
			return;
		}
		throw new AssertionError("A file with " + what + " was imported.");
	}

	/** Return the names of the children of item, in order. */
	private static List<String> names(Item item) {
		List<String> names = new ArrayList<>();
		for (Item kid : item.orderedKids()) names.add(kid.name());
		return names;
	}

	/** Return the child of item named name, or fail. */
	private static Item child(Item item, String name) {
		for (Item kid : item.orderedKids()) if (kid.name().equals(name)) return kid;
		throw new AssertionError("Missing " + name);
	}
}
