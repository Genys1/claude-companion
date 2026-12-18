package dev.claudecompanion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Voice using what Windows already has (System.Speech through PowerShell), so nothing extra
 * needs installing and no audio leaves the PC. Text always goes in through stdin, never on
 * the command line. On a Mac, replies are read with "say"; push-to-talk is Windows only.
 */
public final class Voice {
	private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
	private static final boolean WINDOWS = OS.contains("win");
	private static final boolean MAC = OS.contains("mac");

	private final Config config;
	private volatile Process speaking;
	private volatile Process listening;

	public Voice(Config config) {
		this.config = config;
	}

	public static boolean canListen() {
		return WINDOWS;
	}

	public boolean isListening() {
		return listening != null && listening.isAlive();
	}

	/** Reads text aloud, interrupting anything still being read. */
	public void speak(String text) {
		stopSpeaking();
		String clean = text.replaceAll("[*_#`>|~]", "").replaceAll("\\s+", " ").strip();
		if (clean.isEmpty()) return;
		try {
			Process p;
			if (WINDOWS) {
				String script = """
						[Console]::InputEncoding = [System.Text.Encoding]::UTF8
						Add-Type -AssemblyName System.Speech
						$s = New-Object System.Speech.Synthesis.SpeechSynthesizer
						$s.Rate = %d
						$s.Volume = %d
						%s
						$s.Speak([Console]::In.ReadToEnd())
						""".formatted(Math.max(-10, Math.min(10, config.voiceRate)), Math.max(0, Math.min(100, config.voiceVolume)), selectVoiceLine());
				p = powershell(script);
			} else if (MAC) {
				p = new ProcessBuilder("say", "-f", "-").start();
			} else {
				return;
			}
			try (OutputStream in = p.getOutputStream()) {
				in.write(clean.getBytes(StandardCharsets.UTF_8));
			}
			speaking = p;
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Text-to-speech failed", e);
		}
	}

	private String selectVoiceLine() {
		String name = config.voiceName;
		if (name.isBlank() || !name.matches("[A-Za-z0-9 ()._\\-]+")) return "";
		return "try { $s.SelectVoice('" + name + "') } catch {}";
	}

	/** Names of the Windows voices installed on this PC (empty list elsewhere or on failure). */
	public static void listVoices(Consumer<List<String>> onVoices) {
		if (!WINDOWS) {
			onVoices.accept(List.of());
			return;
		}
		CompletableFuture.runAsync(() -> {
			try {
				Process p = powershell("""
						[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
						Add-Type -AssemblyName System.Speech
						(New-Object System.Speech.Synthesis.SpeechSynthesizer).GetInstalledVoices() | Where-Object { $_.Enabled } | ForEach-Object { $_.VoiceInfo.Name }
						""");
				p.getOutputStream().close();
				String out = read(p.getInputStream());
				p.waitFor();
				onVoices.accept(out.lines().map(String::strip).filter(l -> !l.isEmpty()).toList());
			} catch (Exception e) {
				ClaudeCompanionClient.LOG.warn("Could not list voices", e);
				onVoices.accept(List.of());
			}
		});
	}

	public void stopSpeaking() {
		Process p = speaking;
		if (p != null && p.isAlive()) p.destroy();
		speaking = null;
	}

	/**
	 * Listens to the microphone for one sentence (it stops by itself after you stop talking).
	 * onText gets what was heard, or an empty string if nothing was understood.
	 */
	public void listen(Consumer<String> onText, Consumer<String> onError) {
		if (!WINDOWS) {
			onError.accept("Push-to-talk only works on Windows.");
			return;
		}
		if (isListening()) return;
		stopSpeaking();
		String lang = config.speechLanguage;
		String engine = (!lang.isBlank() && lang.matches("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*"))
				? "New-Object System.Speech.Recognition.SpeechRecognitionEngine([System.Globalization.CultureInfo]::new('" + lang + "'))"
				: "New-Object System.Speech.Recognition.SpeechRecognitionEngine";
		String script = """
				[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
				Add-Type -AssemblyName System.Speech
				try {
				  $r = %s
				  $r.SetInputToDefaultAudioDevice()
				  $r.LoadGrammar((New-Object System.Speech.Recognition.DictationGrammar))
				  $r.EndSilenceTimeout = [TimeSpan]::FromSeconds(0.8)
				  $res = $r.Recognize([TimeSpan]::FromSeconds(6))
				  if ($res) { [Console]::Out.Write($res.Text) }
				} catch {
				  [Console]::Error.Write($_.Exception.Message)
				  exit 2
				}
				""".formatted(engine);
		try {
			Process p = powershell(script);
			p.getOutputStream().close();
			listening = p;
			CompletableFuture.runAsync(() -> {
				try {
					String out = read(p.getInputStream());
					String err = read(p.getErrorStream());
					int code = p.waitFor();
					if (code != 0) {
						onError.accept("Speech recognition failed: " + (err.isBlank() ? "exit code " + code : err.strip())
								+ " (Windows needs a speech language installed: Settings > Time & language > Speech)");
					} else {
						onText.accept(out.strip());
					}
				} catch (Exception e) {
					onError.accept("Speech recognition failed: " + e.getMessage());
				} finally {
					listening = null;
				}
			});
		} catch (IOException e) {
			onError.accept("Couldn't start speech recognition: " + e.getMessage());
		}
	}

	public void shutdown() {
		stopSpeaking();
		Process p = listening;
		if (p != null) p.destroy();
	}

	private static Process powershell(String script) throws IOException {
		String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
		return new ProcessBuilder(List.of("powershell.exe", "-NoProfile", "-NonInteractive",
				"-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded)).start();
	}

	private static String read(InputStream s) throws IOException {
		try (s; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
			s.transferTo(b);
			return b.toString(StandardCharsets.UTF_8);
		}
	}
}
