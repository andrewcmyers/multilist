package edu.cornell.cs.multilist.model;

import edu.cornell.cs.multilist.model.Sharing.Checkoff;
import edu.cornell.cs.multilist.model.Sharing.Publication;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Standalone sharing regression tests. Run with Java assertions enabled (-ea). */
public final class SharingTest {
	/** Verify migration and offline persistence. */
	public static void main(String[] args) throws Exception {
		migrateLegacyState();
		pinOnlyAConfirmedServer();
		forgetAfterTheLastAttachment();
		forgetAfterRemoteRetirement();
		keepPrivateParentsAndPendingCheckoffsLocal();
		toggleAReusableParent();
		reconcileOneShotLinks();
		retryCheckoffWithoutBlockedRemoval();
		retryStillSafeParentRemoval();
		removeAlreadyCompletedOneShot();
		rollBackPrivateCompletionOnConflict();
		keepOneLinkForUniqueChildren();
	}

	/** Reopen and complete a shared parent while its child stays complete. */
	private static void toggleAReusableParent() throws Exception {
		Item root = new Item();
		Item parent = new Item("Parent", root);
		Item child = new Item("Child", parent);
		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;
		Sharing sharing = new Sharing();
		sharing.open("https://example.com/multilist/" + root.id(), snapshot);
		Item localParent = snapshot.items.get(parent.id());
		Item localChild = snapshot.items.get(child.id());
		Sharing.Subscription subscription = sharing.subscription(localParent);

		assert localParent.isComplete() && localChild.isComplete();
		assert sharing.checkOff(localParent, false);
		assert !localParent.isComplete() && localChild.isComplete();
		assert sharing.checkOff(localParent, true);
		assert localParent.isComplete() && localChild.isComplete();
		Checkoff reopen = subscription.pending().get(0);
		Checkoff complete = subscription.pending().get(1);
		assert reopen.itemId.equals(parent.id()) && !reopen.completed;
		assert complete.itemId.equals(parent.id()) && complete.completed && complete.beforeVersion.equals(reopen.opId);
		assert sharing.checkOff(localChild, false);
		assert !localParent.isComplete() && !sharing.checkOff(localParent, true);
	}

	/** Keep attempted addresses out of saved state and retain the confirmed origin on restart. */
	private static void pinOnlyAConfirmedServer() throws Exception {
		Model model = new Model(new Item());
		Item root = new Item("Camping", model.root);
		Sharing sharing = model.sharing();
		Publication draft = sharing.preparePublish(root);
		String typo = "https://typo.example";
		String correct = "https://correct.example";
		sharing.checkServer(typo);
		String wrongRoot = typo + "/multilist/" + UUID.randomUUID();
		try {
			sharing.acceptPublication(wrongRoot, draft, draft.snapshot);
			throw new AssertionError("Expected the reply for another item to be rejected.");
		} catch (Item.Warning expected) {
			assert sharing.home() == null;
		}
		try {
			sharing.open(wrongRoot, draft.snapshot);
			throw new AssertionError("Expected the wrong item to be rejected on open.");
		} catch (Item.Warning expected) {
			assert sharing.home() == null;
		}
		Sharing restored = restart(model).sharing();
		assert restored.home() == null;
		restored.checkServer(correct);
		sharing.acceptPublication(correct + "/multilist/" + root.id(), draft, draft.snapshot);
		restored = restart(model).sharing();
		assert correct.equals(restored.home());
		restored.checkServer(correct);
		try {
			restored.checkServer(typo);
			throw new AssertionError("Expected the confirmed origin to stay pinned.");
		} catch (Item.Warning expected) {
			assert correct.equals(restored.home());
		}
	}

	/** Keep syncing any reachable attachment and confirm before dropping the final one. */
	private static void forgetAfterTheLastAttachment() throws Exception {
		Item root = new Item();
		Item task = new Item("Task", root);
		task.applySharedCompleted(false);
		Model model = new Model(new Item());
		Item first = new Item("First", model.root);
		Item last = new Item("Last", model.root);
		Sharing sharing = model.sharing();
		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;
		String home = "https://server.example";
		Item shared = sharing.open(home + "/multilist/" + root.id(), snapshot);
		sharing.attach(first, shared);
		sharing.attach(last, shared);
		Item localTask = shared.iterator().next();
		assert sharing.subscription(localTask).publishes(shared);
		assert !sharing.subscription(localTask).publishes(localTask);
		assert sharing.checkOff(localTask, true);
		Sharing.Subscription subscription = sharing.subscription(shared);
		Position position = new Position(model);
		position.moveDownTo(first);
		position.removeKid(shared);
		assert sharing.isSubscribed(subscription) && sharing.hasPending();
		position.moveUp();
		position.moveDownTo(last);
		try {
			position.removeKid(shared);
			throw new AssertionError("Expected a warning about children and queued edits.");
		} catch (Position.SharedRemovalWarning expected) {
			assert expected.getMessage().contains("children") && expected.getMessage().contains("Pending");
			assert last.hasKid(shared) && sharing.isSubscribed(subscription);
		}
		position.removeKids(Collections.singleton(shared), true);
		assert !last.hasKid(shared) && !sharing.isSubscribed(subscription) && subscription.pending().isEmpty();
		assert !sharing.acceptSync(model.root, subscription, snapshot, Collections.emptyList());
		Sharing restored = restart(model).sharing();
		assert restored.subscriptions().isEmpty() && !restored.hasPending() && home.equals(restored.home());
	}

	/** Stop following a remotely tombstoned publication and discard its queued edits. */
	private static void forgetAfterRemoteRetirement() throws Exception {
		Item root = new Item();
		root.applySharedCompleted(false);
		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;
		Model model = new Model(new Item());
		Sharing sharing = model.sharing();
		Item shared = sharing.open("https://server.example/multilist/" + root.id(), snapshot);
		sharing.attach(model.root, shared);
		assert sharing.checkOff(shared, true);
		Sharing.Subscription subscription = sharing.subscription(shared);
		Snapshot tombstone = new Snapshot(root.id(), Collections.emptyMap(), Collections.emptyMap());
		assert sharing.acceptSync(model.root, subscription, tombstone, Collections.emptyList());
		assert !model.root.hasKid(shared) && sharing.subscriptions().isEmpty() && subscription.pending().isEmpty();
	}

	/** Apply an acknowledgment to shared and private links and repair navigation. */
	private static void reconcileOneShotLinks() throws Exception {
		Item root = new Item();
		Item left = new Item("Left", root);
		Item right = new Item("Right", root);
		Item once = new Item("One-shot", left);
		once.setRemoveOnFulfill(true);
		right.addKid(once);
		Item child = new Item("Keep", once);
		root.addKid(child);
		child.applySharedCompleted(false);
		once.applySharedCompleted(false);
		Snapshot initial = new Sharing().preparePublish(root).snapshot;
		Snapshot confirmed = new Sharing().preparePublish(root).snapshot;
		Model client = new Model(new Item());
		Sharing sharing = client.sharing();
		String url = "https://example.com/multilist/" + root.id();
		Item shared = sharing.open(url, initial);
		sharing.attach(client.root, shared);
		Item localOnce = initial.items.get(once.id());
		Item localChild = initial.items.get(child.id());
		Item privateList = new Item("Private", client.root);
		privateList.addKid(localOnce);
		Position nav = new Position(client);
		nav.moveDownTo(shared);
		nav.moveDownTo(initial.items.get(left.id()));
		nav.moveDownTo(localOnce);

		assert sharing.checkOff(localChild, true);
		assert localOnce.isComplete() && privateList.hasKid(localOnce) && nav.current() == localOnce;
		Sharing.Subscription subscription = sharing.subscription(localChild);
		Checkoff pending = subscription.pending().get(0);
		assert !pending.removeItem && pending.removals().size() == 1;
		assert pending.removals().get(0).itemId.equals(once.id());
		Item done = confirmed.items.remove(once.id());
		done.applySharedCompleted(true);
		Set<Item> parents = new HashSet<>();
		for (Item parent : done.parents()) parents.add(parent);
		assert done.detachCompletedLinks(confirmed.items.get(root.id()), parents).size() == 2;
		confirmed.items.get(child.id()).applySharedCompleted(true);
		confirmed.versions.put(child.id(), pending.opId);
		confirmed.versions.remove(once.id());
		assert sharing.acceptSync(client.root, subscription, confirmed, Collections.singletonList(pending.opId));

		assert nav.reconcileSharedChanges() && nav.current() == initial.items.get(left.id());
		assert !initial.items.get(left.id()).hasKid(localOnce) && !initial.items.get(right.id()).hasKid(localOnce);
		assert !privateList.hasKid(localOnce) && privateList.isComplete();
		assert !localChild.hasParent(localOnce) && shared.hasKid(localChild) && localChild.isComplete();
		assert subscription.pending().isEmpty();
	}

	/** A blocked removal preserves the check-off intent as a new, plain operation. */
	private static void retryCheckoffWithoutBlockedRemoval() throws Exception {
		Item root = new Item();
		Item once = new Item("One-shot", root);
		once.setRemoveOnFulfill(true);
		Item child = new Item("Child", once);
		root.addKid(child);
		child.applySharedCompleted(false);
		once.applySharedCompleted(false);
		Snapshot initial = new Sharing().preparePublish(root).snapshot;
		Snapshot unchanged = new Sharing().preparePublish(root).snapshot;
		Model client = new Model(new Item());
		Sharing sharing = client.sharing();
		Item shared = sharing.open("https://example.com/multilist/" + root.id(), initial);
		sharing.attach(client.root, shared);
		Item localChild = initial.items.get(child.id());
		assert sharing.checkOff(localChild, true);
		Sharing.Subscription subscription = sharing.subscription(localChild);
		Checkoff blocked = subscription.pending().get(0);
		assert blocked.removals().size() == 1;
		assert sharing.acceptSync(client.root, subscription, unchanged, Collections.singletonList(blocked.opId),
				Collections.singletonMap(blocked.opId, once.id()));
		Checkoff retry = subscription.pending().get(0);
		assert !retry.opId.equals(blocked.opId) && retry.beforeVersion.equals(blocked.beforeVersion);
		assert retry.completed && !retry.removeItem && retry.removals().isEmpty() && localChild.isComplete();
	}

	/** Keep a parent's removal when the completed item's own removal is blocked. */
	private static void retryStillSafeParentRemoval() throws Exception {
		Item root = new Item();
		Item parent = new Item("Parent", root);
		Item once = new Item("One-shot", root);
		Item alternate = new Item("Alternate", root);
		Item child = new Item("Child", once);
		parent.addKid(once);
		alternate.addKid(child);
		parent.setRemoveOnFulfill(true);
		once.setRemoveOnFulfill(true);
		alternate.setRemoveOnFulfill(true);
		parent.applySharedCompleted(false);
		once.applySharedCompleted(false);
		Snapshot initial = new Sharing().preparePublish(root).snapshot;
		Snapshot raced = new Sharing().preparePublish(root).snapshot;
		Item removed = raced.items.remove(alternate.id());
		raced.items.get(root.id()).detachKid(removed);
		removed.detachKid(raced.items.get(child.id()));
		raced.versions.remove(alternate.id());
		Model client = new Model(new Item());
		Sharing sharing = client.sharing();
		Item shared = sharing.open("https://example.com/multilist/" + root.id(), initial);
		sharing.attach(client.root, shared);
		Item localOnce = initial.items.get(once.id());
		assert sharing.checkOff(localOnce, true);
		Sharing.Subscription subscription = sharing.subscription(localOnce);
		Checkoff blocked = subscription.pending().get(0);
		assert blocked.removeItem && blocked.removals().size() == 1;
		assert sharing.acceptSync(client.root, subscription, raced, Collections.singletonList(blocked.opId),
				Collections.singletonMap(blocked.opId, once.id()));
		Checkoff retry = subscription.pending().get(0);
		assert !retry.removeItem && retry.removals().size() == 1;
		assert retry.removals().get(0).itemId.equals(parent.id());
		assert !retry.removals().get(0).opId.equals(blocked.removals().get(0).opId);
	}

	/** Allow a completed reachable one-shot to request its own removal once. */
	private static void removeAlreadyCompletedOneShot() throws Exception {
		Item root = new Item();
		Item once = new Item("Completed one-shot", root);
		once.setRemoveOnFulfill(true);
		Snapshot snapshot = new Sharing().preparePublish(root).snapshot;
		Sharing sharing = new Sharing();
		sharing.open("https://example.com/multilist/" + root.id(), snapshot);
		Item local = snapshot.items.get(once.id());
		assert local.isComplete() && sharing.checkOff(local, true);
		assert !sharing.checkOff(local, true);
		assert sharing.subscription(local).pending().size() == 1;
		assert sharing.subscription(local).pending().get(0).removeItem;
	}

	/** Preserve a deterministic link when there is no other path to a one-shot's child. */
	private static void keepOneLinkForUniqueChildren() {
		Item root = new Item();
		Item first = new Item("First", root);
		Item second = new Item("Second", root);
		Item once = new Item("One-shot", first);
		once.setRemoveOnFulfill(true);
		Item child = new Item("Unique child", once);
		second.addKid(once);
		Item keep = first.linkId(once).compareTo(second.linkId(once)) < 0 ? first : second;
		Set<Item> candidates = new HashSet<>();
		candidates.add(first);
		candidates.add(second);
		assert once.detachCompletedLinks(root, candidates).size() == 1;
		assert keep.hasKid(once) && root.reachableItems().contains(child);
	}

	/** Restore a private parent's completion when the server rejects its child's check-off. */
	private static void rollBackPrivateCompletionOnConflict() throws Exception {
		Item authorRoot = new Item();
		Item leaf = new Item("Leaf", authorRoot);
		leaf.applySharedCompleted(false);
		Sharing author = new Sharing();
		Snapshot initial = author.preparePublish(leaf).snapshot;
		Snapshot unchanged = author.preparePublish(leaf).snapshot;
		Model reader = new Model(new Item());
		Item parent = new Item("Private one-shot", reader.root);
		parent.setRemoveOnFulfill(true);
		Sharing sharing = reader.sharing();
		Item shared = sharing.open("https://example.com/multilist/" + leaf.id(), initial);
		sharing.attach(parent, shared);
		assert !parent.isComplete();
		assert sharing.checkOff(shared, true) && parent.isComplete();
		Sharing.Subscription subscription = sharing.subscription(shared);
		Checkoff edit = subscription.pending().get(0);
		assert sharing.acceptSync(reader.root, subscription, unchanged, Collections.singletonList(edit.opId));
		assert !shared.isComplete() && !parent.isComplete();
		assert parent.hasKid(shared) && subscription.pending().isEmpty();
	}

	/** Assign IDs in a pre-sharing backup and keep them stable through serialization. */
	private static void migrateLegacyState() throws IOException, ClassNotFoundException {
		Model legacy;
		try (MLObjectInputStream in = new MLObjectInputStream(new FileInputStream("todo.mlist"))) {
			legacy = (Model) in.readObject();
		}
		assert legacy.root.numKids() > 0 && legacy.assignIdentifiers();
		Set<String> first = identifiers(legacy.root, new HashSet<>(), new HashSet<>());
		Model saved = restart(legacy);
		assert !saved.assignIdentifiers();
		assert identifiers(saved.root, new HashSet<>(), new HashSet<>()).equals(first);
	}

	/** Collect each reachable item and edge ID, checking format and uniqueness. */
	private static Set<String> identifiers(Item item, Set<Item> seen, Set<String> ids) {
		if (!seen.add(item)) return ids;
		assert UUID.fromString(item.id()).version() == 4 && ids.add(item.id());
		for (Item child : item) {
			String link = item.linkId(child);
			assert UUID.fromString(link).version() == 4 && ids.add(link);
			identifiers(child, seen, ids);
		}
		return ids;
	}

	/** Keep graph identity across attachments and preserve an offline edit on restart. */
	private static void keepPrivateParentsAndPendingCheckoffsLocal() throws Exception {
		Model author = new Model(new Item());
		Item privateList = new Item("Private", author.root);
		Item camping = new Item("Camping", author.root);
		Item batteries = new Item("Batteries", camping);
		privateList.addKid(batteries);
		batteries.setCompleted(false, new MilliDate(0));
		Publication publication = author.sharing().preparePublish(camping);
		Item publishedRoot = publication.snapshot.items.get(camping.id());
		Item publishedChild = publication.snapshot.items.get(batteries.id());
		assert publishedRoot.isRoot();
		assert publishedChild.hasParent(publishedRoot);
		assert publishedRoot.linkId(publishedChild).equals(camping.linkId(batteries));
		assert publication.snapshot.items.size() == 2;
		assert !publication.snapshot.items.containsKey(privateList.id());
		String url = "https://example.com/multilist/" + camping.id();
		author.sharing().acceptPublication(url, publication, publication.snapshot);
		assert privateList.hasKid(batteries);

		Model reader = new Model(new Item());
		Item trips = new Item("Trips", reader.root);
		Item shared = reader.sharing().open(url, publication.snapshot);
		reader.sharing().attach(trips, shared);
		assert !trips.isComplete();
		Item child = shared.iterator().next();
		assert child.id().equals(batteries.id()) && shared.linkId(child).equals(camping.linkId(batteries));
		reader.sharing().checkOff(child, true);
		assert child.isComplete() && shared.isComplete() && trips.isComplete();
		Checkoff pending = reader.sharing().subscription(child).pending().get(0);
		Model restored = restart(reader);
		Item restoredChild = restored.root.iterator().next().iterator().next().iterator().next();
		assert restoredChild.isComplete();
		Checkoff restoredPending = restored.sharing().subscription(restoredChild).pending().get(0);
		assert restoredPending.opId.equals(pending.opId);
		assert restoredPending.beforeVersion.equals(batteries.id());
	}

	/** Round-trip the device state as the Android activity does. */
	private static Model restart(Model model) throws IOException, ClassNotFoundException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
			out.writeObject(model);
		}
		try (MLObjectInputStream in = new MLObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			return (Model) in.readObject();
		}
	}
}
