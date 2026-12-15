package edu.cornell.cs.multilist;

import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.Item;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;

/**
 * A deterministic text dump of every serialized field reachable from an object, used to check
 * that stored state reads back identically after the model's implementation changes.
 * Items are printed once each and referenced by label: their UUID (or "item" before IDs were
 * assigned) plus a number that distinguishes instances sharing an ID. Unordered collections are
 * printed sorted, and ordered ones in their own order. Transient and static fields are omitted,
 * since serialization ignores them.
 */
final class ObjectDump {
	private final IdentityHashMap<Item, String> labels = new IdentityHashMap<>();
	private final Map<String, Integer> labelCounts = new HashMap<>();
	private final Set<Item> printed = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	private final Queue<Item> pending = new ArrayDeque<>();
	private final Set<Object> active = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	private final StringBuilder out = new StringBuilder();

	private ObjectDump() {}

	/** Return the dump of everything reachable from root. */
	static String of(Object root) {
		ObjectDump dump = new ObjectDump();
		dump.label(root, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
		dump.out.append("root = ");
		dump.value(root, 0);
		dump.out.append('\n');
		while (!dump.pending.isEmpty()) {
			Item item = dump.pending.remove();
			dump.out.append('\n').append('@').append(dump.labels.get(item)).append(" = ");
			dump.fields(item, 0);
			dump.out.append('\n');
		}
		return dump.out.toString();
	}

	/** First pass: label items in an order fixed by the data, skipping unordered collections. */
	private void label(Object value, Set<Object> seen) {
		if (value == null || isScalar(value) || !seen.add(value)) return;
		if (value instanceof Item) assignLabel((Item) value);
		if (value instanceof Collection) {
			if (isOrdered(value)) for (Object element : (Collection<?>) value) label(element, seen);
		} else if (value instanceof Map) {
			for (Map.Entry<?, ?> entry : entries((Map<?, ?>) value)) {
				label(entry.getKey(), seen);
				label(entry.getValue(), seen);
			}
		} else if (value.getClass().isArray()) {
			for (int i = 0; i < Array.getLength(value); i++) label(Array.get(value, i), seen);
		} else if (!isJdk(value)) {
			for (Field field : serializedFields(value.getClass())) label(read(field, value), seen);
		}
	}

	private String assignLabel(Item item) {
		String label = labels.get(item);
		if (label != null) return label;
		String id = text(item, "id");
		String base = id == null ? "item" : id;
		int count = labelCounts.merge(base, 1, Integer::sum);
		label = base + "#" + count;
		labels.put(item, label);
		return label;
	}

	private void value(Object value, int depth) {
		if (value == null) {
			out.append("null");
		} else if (value instanceof String) {
			quote((String) value);
		} else if (value instanceof Enum) {
			out.append(((Enum<?>) value).getDeclaringClass().getSimpleName()).append('.').append(((Enum<?>) value).name());
		} else if (isScalar(value)) {
			out.append(value.getClass().getSimpleName()).append('(').append(value).append(')');
		} else if (value instanceof Item) {
			Item item = (Item) value;
			out.append('@').append(assignLabel(item));
			if (printed.add(item)) pending.add(item);
		} else if (!active.add(value)) {
			out.append("<cycle>");
		} else {
			try {
				if (value instanceof Collection) collection((Collection<?>) value, depth);
				else if (value instanceof Map) map((Map<?, ?>) value, depth);
				else if (value.getClass().isArray()) array(value, depth);
				else if (isJdk(value)) out.append(name(value.getClass())).append('(').append(value).append(')');
				else fields(value, depth);
			} finally {
				active.remove(value);
			}
		}
	}

	private void fields(Object value, int depth) {
		out.append(name(value.getClass())).append(" {");
		for (Field field : serializedFields(value.getClass())) {
			newline(depth + 1);
			out.append(field.getName()).append(" = ");
			value(read(field, value), depth + 1);
		}
		newline(depth);
		out.append('}');
	}

	private void collection(Collection<?> values, int depth) {
		List<Object> elements = new ArrayList<>(values);
		if (!isOrdered(values)) {
			labelUnlabeled(elements);
			elements.sort(Comparator.comparing(this::sortKey));
		}
		out.append(name(values.getClass())).append(" [");
		for (Object element : elements) {
			newline(depth + 1);
			value(element, depth + 1);
		}
		if (!elements.isEmpty()) newline(depth);
		out.append(']');
	}

	private void map(Map<?, ?> values, int depth) {
		out.append(name(values.getClass())).append(" {");
		for (Map.Entry<?, ?> entry : entries(values)) {
			newline(depth + 1);
			value(entry.getKey(), depth + 1);
			out.append(" -> ");
			value(entry.getValue(), depth + 1);
		}
		if (!values.isEmpty()) newline(depth);
		out.append('}');
	}

	private void array(Object values, int depth) {
		out.append(name(values.getClass().getComponentType())).append("[] [");
		int length = Array.getLength(values);
		for (int i = 0; i < length; i++) {
			newline(depth + 1);
			value(Array.get(values, i), depth + 1);
		}
		if (length > 0) newline(depth);
		out.append(']');
	}

	/** Label items reached only through unordered sets, in an order fixed by their contents. */
	private void labelUnlabeled(List<Object> elements) {
		List<Item> unlabeled = new ArrayList<>();
		for (Object element : elements) {
			if (element instanceof Item && !labels.containsKey(element)) unlabeled.add((Item) element);
		}
		unlabeled.sort(Comparator.comparing((Item item) -> String.valueOf(text(item, "id")))
				.thenComparing(item -> String.valueOf(text(item, "name")))
				.thenComparing(item -> String.valueOf(text(item, "note"))));
		for (Item item : unlabeled) assignLabel(item);
	}

	private List<Map.Entry<?, ?>> entries(Map<?, ?> values) {
		List<Map.Entry<?, ?>> entries = new ArrayList<>(values.entrySet());
		if (!isOrdered(values)) {
			List<Object> keys = new ArrayList<>();
			for (Map.Entry<?, ?> entry : entries) keys.add(entry.getKey());
			labelUnlabeled(keys);
			entries.sort(Comparator.comparing(entry -> sortKey(entry.getKey())));
		}
		return entries;
	}

	private String sortKey(Object value) {
		if (value instanceof Item) return "@" + assignLabel((Item) value);
		return String.valueOf(value);
	}

	private static boolean isOrdered(Object collection) {
		return collection instanceof List || collection instanceof LinkedHashSet || collection instanceof LinkedHashMap
				|| collection instanceof SortedSet || collection instanceof SortedMap
				|| collection instanceof ArrayDeque;
	}

	private static boolean isScalar(Object value) {
		return value instanceof String || value instanceof Number || value instanceof Boolean
				|| value instanceof Character || value instanceof Enum || value instanceof Id;
	}

	/** JDK value types such as dates, printed by their own string form. */
	private static boolean isJdk(Object value) {
		String name = value.getClass().getName();
		return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.");
	}

	/** Non-static, non-transient fields of a class and its superclasses, superclass first. */
	private static List<Field> serializedFields(Class<?> type) {
		List<Field> fields = new ArrayList<>();
		if (type.getSuperclass() != null && type.getSuperclass() != Object.class) {
			fields.addAll(serializedFields(type.getSuperclass()));
		}
		List<Field> own = new ArrayList<>();
		for (Field field : type.getDeclaredFields()) {
			int modifiers = field.getModifiers();
			if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers) || field.isSynthetic()) continue;
			own.add(field);
		}
		own.sort(Comparator.comparing(Field::getName));
		fields.addAll(own);
		return fields;
	}

	/** Read an item's field as text directly: accessors such as id() may assign missing values. */
	private static String text(Item item, String name) {
		try {
			Object value = read(Item.class.getDeclaredField(name), item);
			return value == null ? null : value.toString();
		} catch (NoSuchFieldException e) {
			throw new AssertionError("Item has no field " + name, e);
		}
	}

	private static Object read(Field field, Object owner) {
		try {
			field.setAccessible(true);
			return field.get(owner);
		} catch (IllegalAccessException e) {
			throw new AssertionError("Cannot read " + field, e);
		}
	}

	private static String name(Class<?> type) {
		String name = type.getName();
		return name.substring(name.lastIndexOf('.') + 1);
	}

	private void newline(int depth) {
		out.append('\n');
		for (int i = 0; i < depth; i++) out.append("  ");
	}

	private void quote(String text) {
		out.append('"');
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == '"' || c == '\\') out.append('\\').append(c);
			else if (c < 0x20 || c == 0x7f) out.append(String.format("\\u%04x", (int) c));
			else out.append(c);
		}
		out.append('"');
	}
}
