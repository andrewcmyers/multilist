package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.ItemDate;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.MLObjectInputStream;
import edu.cornell.cs.multilist.model.Model;
import edu.cornell.cs.multilist.model.Storage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectStreamClass;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONException;

/// Reads and writes the saved device state and .mlist files, which are JSON documents in the
/// format of Storage. Files exported by earlier versions, which used Java serialization, can
/// still be imported, and the device state they saved can still be read once to migrate it.
final class IO {
	private IO() {}

	/// Return the device state as JSON text. Throws IOException, and returns nothing to save, unless
	/// the text reads back.
	static String encodeState(Model model) throws IOException {
		try {
			String text = Storage.modelText(model);
			decodeState(text);
			return text;
		} catch (RuntimeException e) {
			throw new IOException("Could not save the lists: " + e.getMessage(), e);
		}
	}

	/// Read device state saved by encodeState.
	static Model decodeState(String text) throws IOException {
		try {
			return Storage.model(text);
		} catch (JSONException e) {
			throw new IOException("Invalid saved state: " + e.getMessage(), e);
		} catch (RuntimeException | StackOverflowError e) {
			throw new IOException("Invalid saved state: " + e.getMessage(), e);
		}
	}

	/// Why Java-serialized data from a version that kept item IDs as text cannot be read.
	private static final String UNREADABLE_VERSION =
			"These lists were saved by a version of MultiList from before December 13, 2026, which this version cannot read.";

	/// Read device state saved with Java serialization by earlier versions.
	static Model decodeLegacyState(byte[] bytes) throws IOException {
		try (MLObjectInputStream in = new MLObjectInputStream(new ByteArrayInputStream(bytes))) {
			Model model = (Model) in.readObject();
			normalizeDates(model.root, new HashSet<Item>());
			return model;
		} catch (InvalidClassException e) {
			throw new IOException(UNREADABLE_VERSION, e);
		} catch (ClassNotFoundException | RuntimeException | StackOverflowError e) {
			throw new IOException("Invalid saved state: " + e.getMessage(), e);
		}
	}

	/// Write a model backup for a root item or a detached checklist for any other item.
	/// Close the destination stream even if the export fails.
	static void exportToFile(Item item, OutputStream stream) throws IOException {
		try (OutputStream file = new BufferedOutputStream(stream)) {
			Item checklist = item.copyChecklist();
			String json = item.isRoot() ? Storage.backupText(new Model(checklist)) : Storage.checklistText(checklist);
			file.write(json.getBytes(StandardCharsets.UTF_8));
		} catch (IllegalArgumentException | IllegalStateException | StackOverflowError e) {
			throw new IOException("Invalid list.", e);
		}
	}

	/// Copy a staged export into a destination stream and close the stream.
	static void copyFile(File source, OutputStream destination) throws IOException {
		try (OutputStream out = destination; InputStream in = new FileInputStream(source)) {
			byte[] buffer = new byte[8192];
			int read;
			while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
		}
	}

	/// Read an acyclic Item or Model from a .mlist stream and close the stream. The result has no
	/// sharing state and its items have new IDs.
	static Object importFromFile(InputStream stream) throws IOException {
		byte[] contents = readAll(stream);
		if (!isJson(contents)) return importLegacy(new ByteArrayInputStream(contents));
		try {
			Object document = Storage.document(new String(contents, StandardCharsets.UTF_8));
			if (document instanceof Model) return new Model(((Model) document).root.copyChecklistForImport());
			return ((Item) document).copyChecklistForImport();
		} catch (JSONException e) {
			throw new IOException("Invalid list file. " + e.getMessage(), e);
		} catch (RuntimeException | StackOverflowError e) {
			throw new IOException("Invalid list file.", e);
		}
	}

	/// Read all of a stream and close it.
	private static byte[] readAll(InputStream stream) throws IOException {
		try (InputStream in = stream) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int read;
			while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
			return out.toByteArray();
		}
	}

	/// Return whether the contents start, after any white space, with a JSON object.
	private static boolean isJson(byte[] contents) {
		for (byte b : contents) {
			if (b == '{') return true;
			if (b != ' ' && b != '\t' && b != '\n' && b != '\r') return false;
		}
		return false;
	}

	/// Read a .mlist file written with Java serialization by an earlier version.
	private static Object importLegacy(InputStream stream) throws IOException {
		try (InputStream file = new BufferedInputStream(stream);
				MLObjectInputStream in = new ChecklistInputStream(file)) {
			Object data = in.readObject();
			Item item = data instanceof Model ? ((Model) data).root
					: data instanceof Item ? (Item) data : null;
			if (item == null) throw new IOException("This file does not contain a list.");
			Item checklist = item.copyChecklistForImport();
			normalizeDates(checklist, new HashSet<Item>());
			return data instanceof Model ? new Model(checklist) : checklist;
		} catch (ClassNotFoundException | NoClassDefFoundError e) {
			throw new IOException("This list uses a format this version cannot read.", e);
		} catch (RuntimeException | StackOverflowError e) {
			throw new IOException("Invalid list file.", e);
		}
	}

	/// Convert all reachable dates to the Android date representation.
	private static void normalizeDates(Item item, Set<Item> seen) {
		if (!seen.add(item)) return;
		ItemDate date = item.dueDate();
		if (date != null && !(date instanceof MilliDate)) {
			item.setDueDate(new MilliDate(date.getTimeMillis()));
		}
		for (Item kid : item) normalizeDates(kid, seen);
	}

	/// A stream that accepts the serialized types used by Multilist files.
	private static class ChecklistInputStream extends MLObjectInputStream {
		ChecklistInputStream(InputStream in) throws IOException {
			super(in);
		}

		@Override
		protected Class<?> resolveClass(ObjectStreamClass descriptor)
				throws ClassNotFoundException, IOException {
			String name = descriptor.getName();
			if (name.equals(Item.class.getName()) || name.equals(Model.class.getName())
					|| name.equals(MilliDate.class.getName()) || name.equals(ArrayList.class.getName())
					|| name.equals(HashSet.class.getName()) || name.equals(HashMap.class.getName())
					|| name.equals("java.time.Ser")
					|| name.equals("edu.cornell.cs.multilist.model.LocalItemDate")) {
				return super.resolveClass(descriptor);
			}
			throw new InvalidClassException(name, "Unexpected class in list file");
		}

		@Override
		protected Class<?> resolveProxyClass(String[] interfaces) throws IOException {
			throw new InvalidClassException("Unexpected proxy in list file");
		}
	}
}
