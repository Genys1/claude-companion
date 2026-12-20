package dev.claudecompanion;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Settings in .minecraft/config/claude-companion.properties. */
public final class Config {
	/** Command or full path used to start Claude Code. */
	public String claudeCommand = "claude";
	/** Optional model name passed to Claude Code (empty = Claude Code's default). */
	public String model = "";
	/** Read Claude's replies aloud with the Windows voice. */
	public boolean voiceReplies = true;
	/** Optional Windows voice name, e.g. "Microsoft Zira Desktop" (empty = default voice). */
	public String voiceName = Voice.DEFAULT_VOICE;
	/** Voice volume from 0 to 100. */
	public int voiceVolume = 100;
	/** Speech rate from -10 (slow) to 10 (fast). */
	public int voiceRate = 1;
	/** Allow screenshots; one is only taken when your question asks Claude to look ("take a screenshot", "what's this?"). */
	public boolean sendScreenshot = true;
	/** Send the last few chat lines with every question. */
	public boolean sendRecentChat = true;
	/** Show the floating companion next to you. */
	public boolean showCompanion = true;
	/** Language for push-to-talk speech recognition, e.g. en-US (empty = Windows default). */
	public String speechLanguage = "";
	/** "whisper" (accurate, hold the key while talking) or "windows" (older built-in recognizer). */
	public String speechEngine = "whisper";
	/** Whisper model: base.en (fast) or small.en (more accurate, slower, bigger download). */
	public String whisperModel = "base.en";
	/** After you die, Claude gives one short tip. */
	public boolean deathTips = true;
	/** Claude may open the auction house or orders for an item you ask about. */
	public boolean menuCommands = true;
	/** Command for the auction house; {item} is replaced with the item. No leading slash. */
	public String ahCommand = "ah {item}";
	/** Command for buy orders; {item} is replaced with the item. No leading slash. */
	public String ordersCommand = "orders {item}";
	/** How many auction house pages a price check reads per item (1 to 10). More pages cost more tokens. */
	public int ahPages = 3;
	/** Claude may suggest server commands; each one runs only after you confirm it. */
	public boolean suggestCommands = true;
	/** Show waypoint highlights in the world. */
	public boolean showWaypoints = true;
	/** Claude may search the web and read web pages (slower answers). */
	public boolean webAccess = false;
	/** Seconds to wait for Claude before giving up. */
	public int timeoutSeconds = 120;

	private Path file;

	public static Config load(Path file) {
		Config c = new Config();
		c.file = file;
		if (Files.exists(file)) {
			Properties p = new Properties();
			try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				p.load(r);
			} catch (IOException e) {
				ClaudeCompanionClient.LOG.warn("Could not read {}", file, e);
			}
			c.claudeCommand = p.getProperty("claudeCommand", c.claudeCommand).trim();
			c.model = p.getProperty("model", c.model).trim();
			c.voiceReplies = bool(p, "voiceReplies", c.voiceReplies);
			c.voiceName = p.getProperty("voiceName", c.voiceName).trim();
			c.voiceRate = integer(p, "voiceRate", c.voiceRate);
			c.voiceVolume = Math.max(0, Math.min(100, integer(p, "voiceVolume", c.voiceVolume)));
			c.sendScreenshot = bool(p, "sendScreenshot", c.sendScreenshot);
			c.sendRecentChat = bool(p, "sendRecentChat", c.sendRecentChat);
			c.showCompanion = bool(p, "showCompanion", c.showCompanion);
			c.speechLanguage = p.getProperty("speechLanguage", c.speechLanguage).trim();
			c.timeoutSeconds = integer(p, "timeoutSeconds", c.timeoutSeconds);
			c.speechEngine = p.getProperty("speechEngine", c.speechEngine).trim();
			c.deathTips = bool(p, "deathTips", c.deathTips);
			c.webAccess = bool(p, "webAccess", c.webAccess);
			c.showWaypoints = bool(p, "showWaypoints", c.showWaypoints);
			c.suggestCommands = bool(p, "suggestCommands", c.suggestCommands);
			try {
				c.ahPages = Integer.parseInt(p.getProperty("ahPages", Integer.toString(c.ahPages)).strip());
			} catch (NumberFormatException ignored) {
			}
			c.menuCommands = bool(p, "menuCommands", c.menuCommands);
			c.ahCommand = p.getProperty("ahCommand", c.ahCommand).trim();
			c.ordersCommand = p.getProperty("ordersCommand", c.ordersCommand).trim();
			c.whisperModel = p.getProperty("whisperModel", c.whisperModel).trim();
			if (integer(p, "settingsVersion", 1) < 3) c.ahPages = 3; // 0.13.x saved 4
			// Windows' built-in voice and recognizer were removed (they needed PowerShell): use Piper and Whisper.
			if (c.voiceName == null || c.voiceName.isBlank() || c.voiceName.startsWith(Voice.WINDOWS_PREFIX)) c.voiceName = Voice.DEFAULT_VOICE;
			if (!c.speechEngine.equals("whisper")) c.speechEngine = "whisper";
			if (integer(p, "settingsVersion", 1) < 2) {
				// Before 0.3.0 there were only Windows voices: move to the natural voice.
				if (c.voiceName.isBlank()) c.voiceName = Voice.DEFAULT_VOICE;
				else if (!c.voiceName.startsWith(Voice.PIPER_PREFIX) && !c.voiceName.startsWith(Voice.WINDOWS_PREFIX)) c.voiceName = Voice.WINDOWS_PREFIX + c.voiceName;
			}
		}
		c.save();
		return c;
	}

	public void save() {
		Properties p = new Properties();
		p.setProperty("claudeCommand", claudeCommand);
		p.setProperty("model", model);
		p.setProperty("voiceReplies", Boolean.toString(voiceReplies));
		p.setProperty("voiceName", voiceName);
		p.setProperty("voiceRate", Integer.toString(voiceRate));
		p.setProperty("voiceVolume", Integer.toString(voiceVolume));
		p.setProperty("sendScreenshot", Boolean.toString(sendScreenshot));
		p.setProperty("sendRecentChat", Boolean.toString(sendRecentChat));
		p.setProperty("showCompanion", Boolean.toString(showCompanion));
		p.setProperty("speechLanguage", speechLanguage);
		p.setProperty("timeoutSeconds", Integer.toString(timeoutSeconds));
		p.setProperty("speechEngine", speechEngine);
		p.setProperty("deathTips", Boolean.toString(deathTips));
		p.setProperty("webAccess", Boolean.toString(webAccess));
		p.setProperty("showWaypoints", Boolean.toString(showWaypoints));
		p.setProperty("suggestCommands", Boolean.toString(suggestCommands));
		p.setProperty("ahPages", Integer.toString(ahPages));
		p.setProperty("menuCommands", Boolean.toString(menuCommands));
		p.setProperty("ahCommand", ahCommand);
		p.setProperty("ordersCommand", ordersCommand);
		p.setProperty("whisperModel", whisperModel);
		p.setProperty("settingsVersion", "3");
		try {
			Files.createDirectories(file.getParent());
			try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
				p.store(w, "Claude Companion settings. Restart Minecraft after editing.");
			}
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not save {}", file, e);
		}
	}

	private static boolean bool(Properties p, String k, boolean def) {
		String v = p.getProperty(k);
		return v == null ? def : Boolean.parseBoolean(v.trim());
	}

	private static int integer(Properties p, String k, int def) {
		try {
			return Integer.parseInt(p.getProperty(k, Integer.toString(def)).trim());
		} catch (NumberFormatException e) {
			return def;
		}
	}
}
