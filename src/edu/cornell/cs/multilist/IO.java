package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.ItemDate;
import edu.cornell.cs.multilist.model.MilliDate;
import edu.cornell.cs.multilist.model.MLObjectInputStream;
import edu.cornell.cs.multilist.model.Model;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

/// Reads and writes Multilist's serialized .mlist files.
final class IO {
	private IO() {}

	/// Write a model backup for a root item or a detached checklist for any other item.
	/// Close the destination stream even if the export fails.
	static void exportToFile(Item item, OutputStream stream) throws IOException {
		try (OutputStream file = new BufferedOutputStream(stream)) {
			Item checklist = item.copyChecklist();
			try (ObjectOutputStream out = new ObjectOutputStream(file)) {
				out.writeObject(item.isRoot() ? new Model(checklist) : checklist);
			}
		} catch (IllegalArgumentException | StackOverflowError e) {
			throw new IOException("Invalid checklist.", e);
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

	/// Read an acyclic Item or Model from a .mlist stream and close the stream.
	static Object importFromFile(InputStream stream) throws IOException {
		try (InputStream file = new BufferedInputStream(stream);
				MLObjectInputStream in = new ChecklistInputStream(file)) {
			Object data = in.readObject();
			Item item = data instanceof Model ? ((Model) data).root
					: data instanceof Item ? (Item) data : null;
			if (item == null) throw new IOException("This file does not contain a checklist.");
			Item checklist = item.copyChecklistForImport();
			normalizeDates(checklist, new HashSet<Item>());
			return data instanceof Model ? new Model(checklist) : checklist;
		} catch (ClassNotFoundException | NoClassDefFoundError e) {
			throw new IOException("This checklist uses a format this version cannot read.", e);
		} catch (RuntimeException | StackOverflowError e) {
			throw new IOException("Invalid checklist file.", e);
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
			throw new InvalidClassException(name, "Unexpected class in checklist file");
		}

		@Override
		protected Class<?> resolveProxyClass(String[] interfaces) throws IOException {
			throw new InvalidClassException("Unexpected proxy in checklist file");
		}
	}
}
