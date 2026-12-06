package edu.cornell.cs.multilist.model;

/** Standalone regression tests. Run with Java assertions enabled (-ea). */
public class CompletionTest {
	private static final ItemDate NOW = new MilliDate(0);

	public static void main(String[] args) throws Item.Warning {
		completingSharedOneShotRemovesItFromBothParents();
		completingSharedOneShotListKeepsItsChildrenReachable();
	}

	private static void completingSharedOneShotRemovesItFromBothParents() throws Item.Warning {
		Item root = new Item();
		Item first = new Item("First", root);
		Item second = new Item("Second", root);
		Position position = new Position(new Model(root));

		position.moveDownTo(first);
		Item shared = position.createKid();
		shared.setRemoveOnFulfill(true);
		position.extendCopy(shared);
		position.moveUp();
		position.moveDownTo(second);
		position.doCopy();
		position.stopCopying();
		position.setCompleted(shared, false, NOW);
		assert !first.isComplete() && !second.isComplete();

		boolean removed = position.setCompleted(shared, true, NOW);
		assert removed;
		assert shared.isComplete();
		assert !first.hasKid(shared) && !second.hasKid(shared);
		assert !shared.parents().iterator().hasNext();
		assert first.isComplete() && second.isComplete();
		assert first.invariant() && second.invariant() && shared.invariant();
	}

	private static void completingSharedOneShotListKeepsItsChildrenReachable() {
		Item root = new Item();
		Item first = new Item("First", root);
		Item second = new Item("Second", root);
		Item shared = new Item("Shared one-shot list", first);
		second.addKid(shared);
		shared.setRemoveOnFulfill(true);
		Item nested = new Item("Nested list", shared);
		Item task = new Item("Task", nested);
		Position position = new Position(new Model(root));

		// Follow the link that completion will remove first.
		Item removedFrom = shared.parents().iterator().next();
		Item retainedUnder = removedFrom == first ? second : first;
		position.moveDownTo(removedFrom);
		position.moveDownTo(shared);
		position.moveDownTo(nested);
		position.setCompleted(task, false, NOW);

		boolean removed = position.setCompleted(task, true, NOW);
		assert removed;
		assert task.isComplete() && nested.isComplete() && shared.isComplete();
		assert !removedFrom.hasKid(shared) && retainedUnder.hasKid(shared);
		assert shared.hasKid(nested) && nested.hasKid(task);
		assert removedFrom.invariant() && retainedUnder.invariant() && shared.invariant();
		assert position.current() == removedFrom : "View should return to the last reachable list";
		assert position.invariant();
	}
}
