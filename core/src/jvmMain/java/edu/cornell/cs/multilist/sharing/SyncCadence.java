package edu.cornell.cs.multilist.sharing;

/** Schedules foreground sync attempts against a monotonic millisecond clock. */
public final class SyncCadence {
	private static final long MIN_INTERVAL = 5_000;
	private static final long MAX_INTERVAL = 5 * 60_000;
	private long lastInteraction;
	private long lastAttempt = -MIN_INTERVAL;
	private long nextAttempt;

	/** Return to the minimum interval after a user interaction or resume. */
	public void interacted(long now) {
		lastInteraction = now;
		nextAttempt = Math.min(nextAttempt, lastAttempt + MIN_INTERVAL);
	}

	/** Back off by the current idle time, up to five minutes. */
	public void attempted(long now) {
		lastAttempt = now;
		long idleInterval = Math.max(MIN_INTERVAL, now - lastInteraction);
		nextAttempt = now + Math.min(MAX_INTERVAL, idleInterval);
	}

	/** Return the delay until the next automatic attempt. */
	public long delay(long now) {
		return Math.max(0, nextAttempt - now);
	}
}
