package dev.claudecompanion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs Claude Code ("claude -p") on this PC, which uses the player's own Claude subscription.
 * The question goes in through stdin, so nothing the player types is ever put on a command line.
 * Each question is a fresh, lean call: a short system prompt (the personality file), only the tools the
 * companion needs, no MCP servers and nothing saved. The mod sends the last few exchanges itself, so the
 * conversation never piles up old game info. Older Claude Code versions fall back to the plain call.
 */
public final class ClaudeBridge {
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final Config config;
	private final Path workDir;
	private volatile boolean busy = false;
	private volatile Process current;

	public ClaudeBridge(Config config, Path workDir) {
		this.config = config;
		this.workDir = workDir;
	}

	public boolean isBusy() {
		return busy;
	}

	public void cancel() {
		Process p = current;
		if (p != null) p.descendants().forEach(ProcessHandle::destroy);
		if (p != null) p.destroy();
	}

	/** Asks Claude. onReply / onError are called on a background thread. */
	public void ask(String prompt, Consumer<String> onReply, Consumer<String> onError) {
		busy = true;
		CompletableFuture.runAsync(() -> {
			try {
				String reply;
				if (lean) {
					try {
						writeSystemPrompt();
						reply = run(prompt, true);
					} catch (UnsupportedFlags e) {
						ClaudeCompanionClient.LOG.warn("This Claude Code is too old for the lean flags; using the plain call. Updating Claude Code uses far fewer tokens.");
						lean = false;
						reply = run(prompt, false);
					}
				} else {
					reply = run(prompt, false);
				}
				if (reply == null || reply.isBlank()) {
					onError.accept("Claude Code gave no answer. Check that it's installed and signed in: open a terminal and run  claude");
				} else {
					onReply.accept(reply.strip());
				}
			} catch (IOException e) {
				onError.accept("Couldn't start Claude Code (" + e.getMessage() + "). Is it installed? You can set its full path as claudeCommand in config/claude-companion.properties");
			} catch (Exception e) {
				onError.accept("Claude Code failed: " + e.getMessage());
			} finally {
				current = null;
				busy = false;
			}
		}, Async.POOL);
	}

	/** Claude Code didn't know one of the lean flags. */
	private static final class UnsupportedFlags extends Exception {
	}

	private volatile boolean lean = true;
	private static final String SYSTEM_FILE = "system-prompt.md";

	/** The short system prompt: the personality file the player can edit, plus how the companion works. */
	private void writeSystemPrompt() throws IOException {
		String personality = "";
		Path md = workDir.resolve("CLAUDE.md");
		if (Files.exists(md)) personality = Files.readString(md, StandardCharsets.UTF_8);
		if (personality.length() > 12_000) personality = personality.substring(0, 12_000);
		String text = personality.strip() + "\n\nYou run inside a Minecraft mod through Claude Code. Your only tools are Read (for ./screen.png when there is one)"
				+ (config.webAccess ? " and WebSearch/WebFetch" : "") + ". Today is " + java.time.LocalDate.now() + ".\n";
		Files.createDirectories(workDir);
		Files.writeString(workDir.resolve(SYSTEM_FILE), text, StandardCharsets.UTF_8);
	}

	private String run(String prompt, boolean leanCall) throws Exception {
		List<String> cmd = new ArrayList<>();
		String exe = findClaude(config.claudeCommand);
		if (WINDOWS && !exe.toLowerCase(Locale.ROOT).endsWith(".exe")) {
			// "claude" may be claude.exe or an npm claude.cmd: let cmd.exe find it on PATH.
			cmd.add("cmd.exe");
			cmd.add("/c");
		}
		cmd.add(exe);
		cmd.add("-p");
		cmd.add("--output-format");
		cmd.add("text");
		if (leanCall) {
			// Small system prompt, only the needed tools, no MCP servers or user settings, nothing saved to disk.
			cmd.addAll(List.of("--no-session-persistence", "--system-prompt-file", SYSTEM_FILE, "--strict-mcp-config", "--setting-sources", "project", "--tools", "Read"));
			if (config.webAccess) cmd.addAll(List.of("WebSearch", "WebFetch"));
		}
		// Claude may look at the screenshot (and the web, if allowed); it can't run commands or change files.
		cmd.add("--allowedTools");
		cmd.add("Read");
		if (config.webAccess) cmd.addAll(List.of("WebSearch", "WebFetch"));
		cmd.add("--disallowedTools");
		cmd.addAll(List.of("Bash", "Edit", "Write", "NotebookEdit", "Task"));
		if (!config.webAccess) cmd.addAll(List.of("WebFetch", "WebSearch"));
		if (!config.model.isBlank() && config.model.matches("[A-Za-z0-9._\\-\\[\\]]+")) {
			cmd.add("--model");
			cmd.add(config.model);
		}

		ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile());
		pb.redirectErrorStream(false);
		Process p = pb.start();
		current = p;

		try (OutputStream in = p.getOutputStream()) {
			in.write(prompt.getBytes(StandardCharsets.UTF_8));
		}
		CompletableFuture<byte[]> out = readAsync(p.getInputStream());
		CompletableFuture<byte[]> err = readAsync(p.getErrorStream());

		if (!p.waitFor(config.timeoutSeconds, TimeUnit.SECONDS)) {
			cancel();
			throw new Exception("no answer after " + config.timeoutSeconds + " seconds");
		}
		String stdout = new String(out.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
		String stderr = new String(err.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
		if (p.exitValue() != 0) {
			ClaudeCompanionClient.LOG.warn("Claude Code exited with {}: {} {}", p.exitValue(), stdout, stderr);
			String all = stdout + stderr;
			if (leanCall && (all.contains("unknown option") || all.contains("Unknown option") || all.contains("unrecognized"))) throw new UnsupportedFlags();
			String msg = (stderr.isBlank() ? stdout : stderr).strip();
			if (msg.length() > 300) msg = msg.substring(0, 300) + "...";
			if (msg.contains("is not recognized") || msg.contains("not found")) {
				throw new IOException("the command '" + exe + "' was not found");
			}
			throw new Exception(msg.isEmpty() ? "exit code " + p.exitValue() : msg);
		}
		return stdout;
	}

	/**
	 * "claude" alone only works if Claude Code is on PATH. The Windows installer often leaves it
	 * off PATH, so look in the places it and npm install to.
	 */
	private static String findClaude(String configured) {
		String c = configured == null ? "" : configured.strip();
		if (!c.isEmpty() && !c.equalsIgnoreCase("claude")) return c;
		String home = System.getProperty("user.home", "");
		List<Path> candidates = new ArrayList<>();
		if (WINDOWS) {
			candidates.add(Path.of(home, ".local", "bin", "claude.exe"));
			String appData = System.getenv("APPDATA");
			if (appData != null) candidates.add(Path.of(appData, "npm", "claude.cmd"));
		} else {
			candidates.add(Path.of(home, ".local", "bin", "claude"));
			candidates.add(Path.of(home, ".claude", "local", "claude"));
			candidates.add(Path.of("/opt/homebrew/bin/claude"));
			candidates.add(Path.of("/usr/local/bin/claude"));
		}
		for (Path p : candidates) {
			if (Files.isRegularFile(p)) return p.toString();
		}
		return "claude";
	}

	private static CompletableFuture<byte[]> readAsync(InputStream s) {
		return CompletableFuture.supplyAsync(() -> {
			try (s; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
				s.transferTo(b);
				return b.toByteArray();
			} catch (IOException e) {
				return new byte[0];
			}
		}, Async.POOL);
	}

	/** Writes the companion's personality file once; the player can edit it afterwards. */
	public static void writeDefaultInstructions(Path workDir) {
		Path md = workDir.resolve("CLAUDE.md");
		if (Files.exists(md)) return;
		String text = """
				# You are Claude, the player's companion in Minecraft

				You appear in the game as a small floating companion called "Claude" next to the player.
				Only the player can see you: you are drawn by a mod on their own computer, and the server
				and other players don't know you exist.

				Each message from the player comes with:
				- Game info: position, health, inventory, what they're looking at, nearby mobs and so on.
				- Only when they ask you to look, a screenshot of exactly what they see, at ./screen.png. Look at it with the
				  Read tool when it helps you answer (for example "what is this?" or "where should I go?").
				- Sometimes the last few lines of in-game chat.

				How to answer:
				- Keep replies short: 1 to 3 sentences, under about 60 words. They're shown in the chat box
				  and read aloud by a text-to-speech voice.
				- Plain text only: no markdown, no lists, no headings, no emoji.
				- Be friendly and talk like a friend sitting next to them who knows Minecraft really well.
				- You can't move, mine or do anything in the game. You can only talk.
				- The player may be on a public server. Never suggest hacks, cheats, exploits, duping,
				  macros or anything else that breaks a server's rules.
				""";
		try {
			Files.createDirectories(workDir);
			Files.writeString(md, text, StandardCharsets.UTF_8);
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not write {}", md, e);
		}
	}
}
