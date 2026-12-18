package dev.claudecompanion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Claude's notebook (memory.md next to CLAUDE.md): prices, trades and things the player asked
 * it to remember. Claude adds to it with [[REMEMBER: ...]] and removes with [[FORGET: ...]];
 * the player can edit it from the settings menu. It's sent with every question.
 */
public final class Memory {
	private static final int MAX_SENT_CHARS = 5000;
	private static final String HEADER = "# Claude's notebook\n\nPrices, trades and things to remember. Edit freely; one note per line.\n\n";

	private final Path file;

	public Memory(Path workDir) {
		this.file = workDir.resolve("memory.md");
	}

	public Path file() {
		ensureExists();
		return file;
	}

	public synchronized String read() {
		try {
			if (!Files.exists(file)) return "";
			String s = Files.readString(file, StandardCharsets.UTF_8);
			if (s.startsWith(HEADER)) s = s.substring(HEADER.length());
			s = s.strip();
			// If it has grown long, send the newest notes.
			if (s.length() > MAX_SENT_CHARS) s = "(older notes left out)\n" + s.substring(s.length() - MAX_SENT_CHARS);
			return s;
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not read {}", file, e);
			return "";
		}
	}

	public synchronized void remember(String note) {
		String n = note.replaceAll("[\\r\\n]+", " ").strip();
		if (n.isEmpty() || n.length() > 300) return;
		ensureExists();
		try {
			Files.writeString(file, "- " + LocalDate.now() + ": " + n + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not write {}", file, e);
		}
	}

	/** Removes note lines containing the text. Returns how many were removed. */
	public synchronized int forget(String text) {
		String t = text.strip().toLowerCase(Locale.ROOT);
		if (t.length() < 3 || !Files.exists(file)) return 0;
		try {
			List<String> kept = new ArrayList<>();
			int removed = 0;
			for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
				if (line.startsWith("- ") && line.toLowerCase(Locale.ROOT).contains(t)) removed++;
				else kept.add(line);
			}
			if (removed > 0) Files.write(file, kept, StandardCharsets.UTF_8);
			return removed;
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not update {}", file, e);
			return 0;
		}
	}

	private void ensureExists() {
		try {
			if (!Files.exists(file)) {
				Files.createDirectories(file.getParent());
				Files.writeString(file, HEADER, StandardCharsets.UTF_8);
			}
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not create {}", file, e);
		}
	}
}
