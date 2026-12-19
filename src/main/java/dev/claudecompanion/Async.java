package dev.claudecompanion;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Background threads for everything slow (Claude Code, speech, downloads, files), so the game never waits.
 * Its own pool rather than Java's shared one, whose few threads can all end up blocked waiting on each other.
 */
public final class Async {
	private static final AtomicInteger COUNT = new AtomicInteger();

	public static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "claude-companion-" + COUNT.incrementAndGet());
		t.setDaemon(true);
		return t;
	});

	private Async() {
	}
}
