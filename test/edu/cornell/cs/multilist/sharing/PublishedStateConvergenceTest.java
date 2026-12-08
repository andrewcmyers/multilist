package edu.cornell.cs.multilist.sharing;

import edu.cornell.cs.multilist.model.Item;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.SyncEdit;
import edu.cornell.cs.multilist.sharing.ConcurrentSyncTest.Client;
import edu.cornell.cs.multilist.sharing.ConcurrentSyncTest.Fixture;
import edu.cornell.cs.multilist.sharing.ConcurrentSyncTest.Reply;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/** Verify that idle replicas agree on the published DAG, even after partial sync and retry. */
final class PublishedStateConvergenceTest {
	private static final int ROUNDS = 3;

	/** Run the requested range of seeded histories against each topology. */
	static void run(ConcurrentSyncTest suite, int start, int end) throws Exception {
		for (int history = start; history < end; history++) {
			runHistory(suite, history, false);
			runHistory(suite, history, true);
		}
	}

	/** Print the checkpoint and history counts for the completed sample. */
	static void report(int histories) {
		System.out.println("Published state converged at " + (2L * histories * ROUNDS)
				+ " checkpoints across " + (2L * histories) + " seeded offline histories ("
				+ histories + " per topology).");
	}

	/** Transfer a newly visible DAG and retry a cross-root unlink after a lost HTTP reply. */
	static void branchMovesAndLostReply(ConcurrentSyncTest suite) throws Exception {
		Random ids = new Random(582);
		Item source = item(ids, "Source"), rootA = item(ids, "A"), rootB = item(ids, "B");
		Item quiet = item(ids, "Already cached"), branch = item(ids, "Branch"), other = item(ids, "Other parent");
		Item join = item(ids, "Shared leaf");
		source.addSharedKid(rootA, id(ids));
		source.addSharedKid(rootB, id(ids));
		rootA.addSharedKid(quiet, id(ids));
		rootB.addSharedKid(branch, id(ids));
		branch.addSharedKid(other, id(ids));
		branch.addSharedKid(join, id(ids));
		other.addSharedKid(join, id(ids));
		Fixture fixture = suite.new Fixture(source, rootA, rootB);
		Client a = fixture.a, b = fixture.b;
		assert !a.sync().incremental;
		assert !b.sync().incremental;
		assert a.subscription.confirmed().items.keySet().equals(Set.of(rootA.id(), quiet.id()));
		assert SharingClient.sync(b.subscription.url, List.of(), null, a.subscription.cursor()).has("snapshot");

		String link = id(ids);
		SyncEdit linkBranch = SyncEdit.add(id(ids), rootA.id(), branch.id(), link);
		suite.sendSource(fixture.link, linkBranch).status(linkBranch, "accepted");
		Reply added = a.sync();
		assert added.incremental && added.records.equals(Set.of(rootA.id(), branch.id(), other.id(), join.id()));
		assert b.sync().records.isEmpty();
		assertPublishedState(publishedState(b.get(branch)), publishedState(a.get(branch)), "newly reachable branch");

		Item bOnA = a.sharing.open(a.model.root, b.subscription.url, b.server());
		a.sharing.attach(a.model.root, bOnA);
		Subscription alias = a.sharing.publishedRoot(bOnA);
		suite.send(alias, List.of()).apply(a.model, alias);
		assert bOnA.hasKid(a.get(branch));
		String beforeUnlink = a.subscription.cursor();
		SyncEdit unlink = SyncEdit.remove(id(ids), rootA.id(), link);
		a.edit(unlink);
		Reply committed = suite.dropReply(a.subscription, a.subscription.pending());
		committed.status(unlink, "accepted");
		assert committed.incremental && committed.records.equals(Set.of(rootA.id()));
		assert !a.server().items.containsKey(branch.id()) && b.server().items.containsKey(branch.id());
		assert a.subscription.cursor().equals(beforeUnlink);
		assert a.subscription.pending().size() == 1;
		a = a.reload();
		assert a.subscription.cursor().equals(beforeUnlink);
		assert Wire.actions(a.subscription.pending()).similar(Wire.actions(List.of(unlink)));

		SyncEdit update = SyncEdit.content(id(ids), join.id(), "note", "", "Keep through B");
		String newItem = id(ids);
		SyncEdit create = SyncEdit.create(id(ids), newItem, branch.id(), id(ids), "New task", "", null, false);
		b.edit(update);
		b.edit(create);
		Reply edits = b.sync();
		edits.status(update, "accepted");
		edits.status(create, "accepted");
		Reply retried = a.sync();
		retried.status(unlink, "accepted");
		assert retried.incremental && retried.records.equals(Set.of(rootA.id()));
		assert !retried.snapshot.retiredItems.contains(branch.id());
		assertPublishedState(publishedState(a.server().items.get(rootA.id())), publishedState(a.root), "after unlink");

		bOnA = localItem(a, rootB.id());
		alias = a.sharing.publishedRoot(bOnA);
		Item retained = localItem(a, branch.id());
		assert bOnA.hasKid(retained) && !a.subscription.reaches(retained) && alias.reaches(retained);
		Reply refreshed = suite.send(alias, List.of());
		assert refreshed.incremental && refreshed.records.equals(Set.of(branch.id(), join.id(), newItem));
		refreshed.apply(a.model, alias);
		assert localItem(a, branch.id()) == retained;
		assertPublishedState(publishedState(b.root), publishedState(bOnA), "retained under B");
		assert a.sync().records.isEmpty() && b.sync().records.isEmpty();
		System.out.println("Incremental sync transferred a newly reachable DAG and safely retried a lost unlink reply.");
	}

	/** Generate separate offline queues, interleave their batches, and settle both clients. */
	private static void runHistory(ConcurrentSyncTest suite, int history, boolean separateRoots) throws Exception {
		int seed = history / 2;
		boolean aFirst = history % 2 == 0;
		Random edits = new Random(seed);
		Random ordering = new Random(1000 + seed);
		Random ids = new Random(2L * history + (separateRoots ? 1 : 0));
		Item shared = item(ids, "Trip");
		Item packing = item(ids, "Packing");
		Item supplies = item(ids, "Supplies");
		Item map = item(ids, "Map");
		Item lamp = item(ids, "Lamp");
		lamp.setRemoveOnFulfill(true);
		Set<String> fixedLinks = new HashSet<>();
		fixedLink(shared, packing, ids, fixedLinks);
		fixedLink(shared, supplies, ids, fixedLinks);
		fixedLink(packing, map, ids, fixedLinks);
		fixedLink(supplies, map, ids, fixedLinks);
		fixedLink(shared, map, ids, fixedLinks);
		String parallel = id(ids);
		packing.addSharedKid(map, parallel);
		packing.addSharedKid(lamp, id(ids));
		Fixture fixture = separateRoots ? overlappingFixture(suite, shared, ids, fixedLinks) : suite.new Fixture(shared);
		Client[] clients = {fixture.a, fixture.b};
		Client a = clients[0], b = clients[1];
		a.sync();
		b.sync();
		assert a.subscription.url.equals(b.subscription.url) != separateRoots;
		if (separateRoots) {
			assert !a.root.reachableItems().stream().anyMatch(item -> item.id().equals(b.root.id()));
			assert !b.root.reachableItems().stream().anyMatch(item -> item.id().equals(a.root.id()));
		}
		a.root.setShowComplete(false);
		Item privateList = new Item("A's private attachment", a.model.root);
		a.sharing.attach(privateList, a.get(map));

		// Ensure each history includes a cycle race, a scalar conflict, and a one-shot.
		a.edit(SyncEdit.add(id(ids), packing.id(), supplies.id(), id(ids)));
		b.edit(SyncEdit.add(id(ids), supplies.id(), packing.id(), id(ids)));
		a.edit(SyncEdit.remove(id(ids), packing.id(), parallel));
		b.edit(SyncEdit.add(id(ids), packing.id(), map.id(), id(ids)));
		a.edit(SyncEdit.due(id(ids), map.id(), null, 1_800_000_000_000L));
		b.edit(SyncEdit.due(id(ids), map.id(), null, 1_800_086_400_000L));
		assert a.sharing.checkOff(a.get(lamp), true);
		b.edit(SyncEdit.content(id(ids), lamp.id(), "note", "", "Pack a spare battery"));
		assert b.sharing.checkOff(b.get(map), true);
		assert b.sharing.checkOff(b.get(map), false);

		for (int round = 0; round < ROUNDS; round++) {
			String context = (separateRoots ? "overlapping roots" : "same root") + ", seed " + seed
					+ ", " + (aFirst ? "A" : "B") + " first, round " + (round + 1);
			try {
				for (int step = 0; step < 7; step++) {
					editOffline(clients[0], edits, ids, fixedLinks, "A-" + round + "-" + step);
					editOffline(clients[1], edits, ids, fixedLinks, "B-" + round + "-" + step);
				}
				// An acknowledged transaction with a lost reply leaves the original actions queued.
				int first = aFirst ? 0 : 1;
				Client sender = clients[first];
				List<Action> retried = prefix(sender, ordering);
				Reply committed = sender.send(retried);
				sender = sender.reload();
				clients[first] = sender;
				List<Action> queued = sender.subscription.pending();
				assert Wire.actions(queued.subList(0, retried.size())).similar(Wire.actions(retried)) : context;

				Client peer = clients[1 - first];
				deliver(peer, prefix(peer, ordering));
				Snapshot beforeRetry = fixture.server();
				Reply replay = sender.send(queued.subList(0, retried.size()));
				assert committed.statuses.equals(replay.statuses) : "Retry changed receipts";
				assert Wire.snapshot(beforeRetry).similar(Wire.snapshot(fixture.server())) : "Retry changed server state";
				sender.apply(replay);

				while (!clients[0].subscription.pending().isEmpty() || !clients[1].subscription.pending().isEmpty()) {
					Client next = clients[ordering.nextInt(2)];
					if (next.subscription.pending().isEmpty()) next = next == clients[0] ? clients[1] : clients[0];
					if (ordering.nextBoolean()) next.apply(next.send(List.of()));
					deliver(next, prefix(next, ordering));
				}
				assertDAGQuiescent(clients[0], clients[1], shared.id(), map.id(), context);
				if (round == ROUNDS - 1) {
					assertDAGQuiescent(clients[0].reload(), clients[1].reload(), shared.id(), map.id(),
							context + ", after reload");
				}
			} catch (Exception | AssertionError failure) {
				throw new AssertionError("Convergence history failed at " + context, failure);
			}
		}
	}

	/** Publish two distinct branches with a common diamond-shaped subgraph. */
	private static Fixture overlappingFixture(ConcurrentSyncTest suite, Item shared, Random ids, Set<String> fixedLinks)
			throws Exception {
		Item source = item(ids, "Published checklists");
		Item rootA = item(ids, "Weekend plan");
		Item rootB = item(ids, "Packing template");
		source.addSharedKid(rootA, id(ids));
		source.addSharedKid(rootB, id(ids));
		fixedLink(rootA, shared, ids, fixedLinks);
		fixedLink(rootB, shared, ids, fixedLinks);
		rootA.addSharedKid(item(ids, "Weekend route"), id(ids));
		rootB.addSharedKid(item(ids, "Equipment list"), id(ids));
		return suite.new Fixture(source, rootA, rootB);
	}

	/** Keep each access path and the shared diamond present throughout generated edits. */
	private static void fixedLink(Item parent, Item child, Random ids, Set<String> fixedLinks) {
		String link = id(ids);
		parent.addSharedKid(child, link);
		fixedLinks.add(link);
	}

	/** Deliver a batch and verify that exactly those actions leave the outbox. */
	private static void deliver(Client client, List<Action> batch) throws Exception {
		int count = client.subscription.pending().size();
		Reply reply = client.send(batch);
		List<String> expected = batch.stream().map(Action::opId).toList();
		assert new ArrayList<>(reply.statuses.keySet()).equals(expected) : "Incorrect receipts for submitted batch";
		client.apply(reply);
		assert client.subscription.pending().size() == count - batch.size() : "Outbox did not drain";
	}

	/** Return a small batch from the head of this device's outbox. */
	private static List<Action> prefix(Client client, Random ordering) {
		List<Action> pending = client.subscription.pending();
		int count = Math.min(pending.size(), 1 + ordering.nextInt(4));
		return pending.subList(0, count);
	}

	/** Apply one locally valid action to this replica without reaching the server. */
	private static void editOffline(Client client, Random random, Random ids, Set<String> fixedLinks, String label)
			throws Exception {
		List<Item> choices = new ArrayList<>(reachableInDisplayOrder(client.root));
		Item item = choices.get(random.nextInt(choices.size()));
		switch (random.nextInt(7)) {
			case 0: {
				List<Item> legal = new ArrayList<>();
				for (Item child : choices) {
					if (child != client.root && !child.reachableItems().contains(item)) legal.add(child);
				}
				if (legal.isEmpty()) break;
				Item child = legal.get(random.nextInt(legal.size()));
				client.edit(SyncEdit.add(id(ids), item.id(), child.id(), id(ids)));
				return;
			}
			case 1: {
				List<String> links = new ArrayList<>();
				for (Item child : item.orderedKids()) {
					for (String link : item.linkIds(child)) if (!fixedLinks.contains(link)) links.add(link);
				}
				if (links.isEmpty()) break;
				client.edit(SyncEdit.remove(id(ids), item.id(), links.get(random.nextInt(links.size()))));
				return;
			}
			case 2:
				client.edit(SyncEdit.content(id(ids), item.id(), "name", item.name(), "Task " + label));
				return;
			case 3:
				client.edit(SyncEdit.content(id(ids), item.id(), "note", item.note(), item.note() + "\n" + label));
				return;
			case 4: {
				Long before = SyncEdit.dueOf(item);
				Long after = before == null ? 1_800_000_000_000L + 86_400_000L * random.nextInt(7) : null;
				client.edit(SyncEdit.due(id(ids), item.id(), before, after));
				return;
			}
			case 5:
				if (client.sharing.checkOff(item, !item.isComplete())) return;
				break;
			default:
				break;
		}
		client.edit(SyncEdit.create(id(ids), id(ids), item.id(), id(ids), "New " + label, "", null,
				random.nextInt(4) == 0));
	}

	/** Require both clients to settle to the server and remain there on another empty sync. */
	static void assertQuiescent(Client a, Client b, Snapshot server, String context) throws Exception {
		Map<String, ItemState> expected = publishedState(server.items.get(server.root));
		assertSettled(a, server.root, expected, context + ", client A");
		assertSettled(b, server.root, expected, context + ", client B");
	}

	/** Compare each full URL view and the nonempty common DAG against the server. */
	private static void assertDAGQuiescent(Client a, Client b, String shared, String join, String context)
			throws Exception {
		Snapshot serverA = a.server(), serverB = b.server();
		assert serverA.items.containsKey(shared) && serverB.items.containsKey(shared)
				: context + " lost the shared subtree";
		Map<String, ItemState> common = publishedState(serverA.items.get(shared));
		assert common.containsKey(join) && common.get(join).parents().size() >= 3
				: context + " lost the multi-parent join";
		assertPublishedState(common, publishedState(serverB.items.get(shared)), context + ", server's other URL");
		assertSettled(a, serverA.root, publishedState(serverA.items.get(serverA.root)), context + ", client A");
		assertSettled(b, serverB.root, publishedState(serverB.items.get(serverB.root)), context + ", client B");
		assertPublishedState(common, publishedState(localItem(a, shared)), context + ", shared subtree on A");
		assertPublishedState(common, publishedState(localItem(b, shared)), context + ", shared subtree on B");
	}

	/** Refresh a drained client twice and require the second reply to be a no-op. */
	private static void assertSettled(Client client, String root, Map<String, ItemState> expected, String context)
			throws Exception {
		assert !client.sharing.hasPending() : context + " still has pending actions";
		for (int refresh = 0; refresh < 2; refresh++) {
			Reply reply = client.send(List.of());
			assert reply.statuses.isEmpty() : context;
			boolean changed = client.apply(reply);
			if (refresh == 1) {
				assert reply.incremental && reply.records.isEmpty() : context + " sent unchanged records";
				assert !changed : context + " changed after already settling";
			}
			assertPublishedState(expected, publishedState(localItem(client, root)), context);
		}
	}

	/** Find the shared item's visible instance on this device. */
	private static Item localItem(Client client, String id) {
		return client.model.root.reachableItems().stream().filter(item -> item.id().equals(id))
				.findFirst().orElse(null);
	}

	/** Compare shared state by UUID while omitting client-specific incoming links and view settings. */
	private static Map<String, ItemState> publishedState(Item root) {
		if (root == null) return Map.of();
		Set<Item> visible = reachableInDisplayOrder(root);
		Map<String, ItemState> state = new TreeMap<>();
		Set<String> linkIds = new HashSet<>();
		for (Item item : visible) {
			assert item.invariant() : "Broken parent/child references for " + item.id();
			List<Attachment> children = new ArrayList<>();
			for (Item child : item.orderedKids()) {
				List<String> links = item.linkIds(child);
				for (String link : links) assert linkIds.add(link) : "Duplicate link ID " + link;
				children.add(new Attachment(child.id(), List.copyOf(links)));
			}
			Set<String> parents = new TreeSet<>();
			for (Item parent : item.parents()) {
				if (visible.contains(parent)) parents.add(parent.id());
			}
			ItemState value = new ItemState(item.name(), item.note(), SyncEdit.dueOf(item), item.removeWhenComplete(),
					item.isComplete(), new TreeSet<>(item.completionIds(item.id())), item.hasIncompleteKids(),
					children, parents);
			if (state.put(item.id(), value) != null) throw new AssertionError("Duplicate item UUID " + item.id());
		}
		return state;
	}

	/** Report the first differing item to make a seeded failure reproducible. */
	private static void assertPublishedState(Map<String, ItemState> expected, Map<String, ItemState> actual,
			String context) {
		assert expected.keySet().equals(actual.keySet()) : context + " has different reachable items"
				+ "\nserver: " + expected.keySet() + "\nclient: " + actual.keySet();
		for (Map.Entry<String, ItemState> entry : expected.entrySet()) {
			ItemState local = actual.get(entry.getKey());
			assert entry.getValue().equals(local) : context + ", item " + entry.getKey()
					+ "\nserver: " + entry.getValue() + "\nclient: " + local;
		}
	}

	/** Walk outgoing links deterministically so a seed selects the same edit candidates. */
	private static Set<Item> reachableInDisplayOrder(Item root) {
		Set<Item> result = new LinkedHashSet<>();
		ArrayDeque<Item> queue = new ArrayDeque<>();
		queue.add(root);
		while (!queue.isEmpty()) {
			Item item = queue.remove();
			if (result.add(item)) for (Item child : item.orderedKids()) queue.add(child);
		}
		return result;
	}

	private static Item item(Random ids, String name) {
		Item item = Item.sharedItem(id(ids));
		item.setName(name);
		item.applySharedCompleted(false);
		return item;
	}

	private static String id(Random ids) {
		return new UUID((ids.nextLong() & 0xffffffffffff0fffL) | 0x4000L,
				(ids.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L).toString();
	}

	private record Attachment(String child, List<String> ids) {}

	private record ItemState(String name, String note, Long due, boolean oneShot, boolean complete,
			Set<String> completionIds, boolean incompleteDescendants, List<Attachment> children, Set<String> parents) {}
}
