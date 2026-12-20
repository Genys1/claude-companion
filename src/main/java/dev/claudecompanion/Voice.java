package dev.claudecompanion;

import java.io.ByteArrayInputStream;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.FloatControl;
import javax.sound.sampled.TargetDataLine;

/**
 * Claude's voice and ears, all on this PC.
 * <ul>
 * <li>Speaking: Piper natural voices (downloaded once), or the built-in Windows voices.</li>
 * <li>Listening: hold the talk key to record, then Whisper turns it into text (downloaded once),
 * or the older built-in Windows speech recognition.</li>
 * </ul>
 * Text always goes to other programs through stdin, never on the command line.
 */
public final class Voice {
	private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
	private static final boolean WINDOWS = OS.contains("win");
	private static final boolean MAC = OS.contains("mac");

	public static final String PIPER_PREFIX = "piper:";
	public static final String WINDOWS_PREFIX = "sapi:";
	public static final String DEFAULT_VOICE = PIPER_PREFIX + "en_US-lessac-medium";

	/** Natural voices: id, display name, folder on the Piper voices site. */
	public record NaturalVoice(String id, String label, String path) {}

	public static final List<NaturalVoice> NATURAL_VOICES = List.of(
			new NaturalVoice("en_US-lessac-medium", "Lessac (US)", "en/en_US/lessac/medium/"),
			new NaturalVoice("en_US-amy-medium", "Amy (US)", "en/en_US/amy/medium/"),
			new NaturalVoice("en_US-ryan-high", "Ryan (US)", "en/en_US/ryan/high/"),
			new NaturalVoice("en_US-joe-medium", "Joe (US)", "en/en_US/joe/medium/"),
			new NaturalVoice("en_GB-alan-medium", "Alan (UK)", "en/en_GB/alan/medium/"),
			new NaturalVoice("en_GB-jenny_dioco-medium", "Jenny (UK)", "en/en_GB/jenny_dioco/medium/"));
	private static final String PIPER_VOICES_URL = "https://huggingface.co/rhasspy/piper-voices/resolve/v1.0.0/";
	private static final String WHISPER_MODELS_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-";

	/** Words Whisper should expect, so game terms come out spelled right. */
	private static final String WHISPER_HINT = "Claude, Minecraft. Creeper, Enderman, Nether, redstone, diamond, netherite, villager, elytra, spawner.";

	private static final AudioFormat MIC_FORMAT = new AudioFormat(16000f, 16, 1, true, false);

	private final Config config;
	private final Consumer<String> status;
	private final AtomicInteger speechGeneration = new AtomicInteger();
	private volatile Process speaking;
	private volatile Clip playing;
	private volatile Process listening;

	private volatile TargetDataLine mic;
	private volatile ByteArrayOutputStream recorded;

	/** status shows short progress messages (downloads) to the player. */
	public Voice(Config config, Consumer<String> status) {
		this.config = config;
		this.status = status;
	}

	public static boolean canListen() {
		return WINDOWS;
	}

	public boolean usesWhisper() {
		return WINDOWS && !"windows".equalsIgnoreCase(config.speechEngine);
	}

	public boolean isListening() {
		return micReady != null || mic != null || (listening != null && listening.isAlive());
	}

	// ---------------------------------------------------------------- speaking

	/** Reads text aloud, interrupting anything still being read. */
	public void speak(String text) {
		stopSpeaking();
		int gen = speechGeneration.get();
		// Starting PowerShell or Piper can take a moment: never do it on the game thread.
		Async.POOL.execute(() -> {
			if (gen == speechGeneration.get()) speakNow(text);
		});
	}

	private void speakNow(String text) {
		String clean = text.replaceAll("[*_#`>|~]", "").replaceAll("\\s+", " ").strip();
		if (clean.isEmpty()) return;
		String v = config.voiceName == null ? "" : config.voiceName;
		if (WINDOWS && v.startsWith(PIPER_PREFIX)) {
			NaturalVoice nv = naturalVoice(v.substring(PIPER_PREFIX.length()));
			if (nv != null) {
				speakNatural(clean, nv);
				return;
			}
		}
		speakSystem(clean, v.startsWith(WINDOWS_PREFIX) ? v.substring(WINDOWS_PREFIX.length()) : v.startsWith(PIPER_PREFIX) ? "" : v);
	}

	private static NaturalVoice naturalVoice(String id) {
		for (NaturalVoice nv : NATURAL_VOICES) if (nv.id().equals(id)) return nv;
		return null;
	}

	private void speakNatural(String text, NaturalVoice nv) {
		int gen = speechGeneration.get();
		Path voices = Downloads.toolsDir().resolve("voices");
		Path model = voices.resolve(nv.id() + ".onnx");
		Path modelConfig = voices.resolve(nv.id() + ".onnx.json");
		Downloads.program(Downloads.PIPER, status)
				.thenCombine(Downloads.file(PIPER_VOICES_URL + nv.path() + nv.id() + ".onnx.json", modelConfig, "voice settings", 500, status)
						.thenCompose(c -> Downloads.file(PIPER_VOICES_URL + nv.path() + nv.id() + ".onnx", model, "the " + nv.label() + " voice", 5_000_000, status)),
						(piperDir, m) -> piperDir)
				.thenAcceptAsync(piperDir -> {
					if (gen != speechGeneration.get()) return;
					try {
						Path wav = Downloads.toolsDir().getParent().resolve("reply.wav");
						double lengthScale = Math.max(0.5, Math.min(1.6, 1.0 - config.voiceRate * 0.045));
						Process p = new ProcessBuilder(List.of(piperDir.resolve("piper.exe").toString(),
								"--model", model.toString(),
								"--espeak_data", piperDir.resolve("espeak-ng-data").toString(),
								"--length_scale", String.format(Locale.ROOT, "%.2f", lengthScale),
								"--output_file", wav.toString(),
								"--quiet"))
								.directory(piperDir.toFile())
								.redirectErrorStream(true)
								.start();
						speaking = p;
						try (OutputStream in = p.getOutputStream()) {
							in.write(text.getBytes(StandardCharsets.UTF_8));
							in.write('\n');
						}
						CompletableFuture<String> log = readAsync(p.getInputStream());
						if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroy();
						if (gen != speechGeneration.get()) return;
						if (p.exitValue() != 0 || !Files.isRegularFile(wav)) {
							throw new IOException("piper exited with " + p.exitValue() + ": " + log.getNow(""));
						}
						play(wav, gen);
					} catch (Exception e) {
						ClaudeCompanionClient.LOG.warn("Natural voice failed", e);
						if (gen == speechGeneration.get()) speakSystem(text, "");
					}
				}, Async.POOL)
				.exceptionally(e -> {
					ClaudeCompanionClient.LOG.warn("Natural voice unavailable", e);
					status.accept(rootMessage(e) + ".");
					if (gen == speechGeneration.get()) speakSystem(text, "");
					return null;
				});
	}

	private void play(Path wav, int gen) throws Exception {
		AudioInputStream audio;
		try (AudioInputStream file = AudioSystem.getAudioInputStream(wav.toFile())) {
			// Read it all so the file isn't kept open while playing.
			byte[] data = file.readAllBytes();
			audio = new AudioInputStream(new ByteArrayInputStream(data), file.getFormat(), data.length / file.getFormat().getFrameSize());
		}
		Clip clip = AudioSystem.getClip();
		clip.open(audio);
		if (clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
			FloatControl gain = (FloatControl) clip.getControl(FloatControl.Type.MASTER_GAIN);
			int vol = Math.max(0, Math.min(100, config.voiceVolume));
			float db = vol == 0 ? gain.getMinimum() : (float) (20 * Math.log10(vol / 100.0));
			gain.setValue(Math.max(gain.getMinimum(), Math.min(gain.getMaximum(), db)));
		}
		if (gen != speechGeneration.get()) {
			clip.close();
			return;
		}
		clip.addLineListener(e -> {
			if (e.getType() == javax.sound.sampled.LineEvent.Type.STOP) clip.close();
		});
		playing = clip;
		clip.start();
	}

	/** The fallback voice: macOS "say". On Windows there is none any more (it needed PowerShell): the reply stays in chat. */
	private void speakSystem(String text, String windowsVoice) {
		if (!MAC) return;
		try {
			Process p = new ProcessBuilder("say", "-f", "-").start();
			try (OutputStream in = p.getOutputStream()) {
				in.write(text.getBytes(StandardCharsets.UTF_8));
			}
			speaking = p;
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Text-to-speech failed", e);
		}
	}

	/** Windows' built-in voices are no longer used (they needed PowerShell): always an empty list. */
	public static void listWindowsVoices(Consumer<List<String>> onVoices) {
		onVoices.accept(List.of());
	}

	/** Every voice choice for the settings menu: natural voices first, then Windows voices. */
	public static List<String> voiceChoices(List<String> windowsVoices) {
		List<String> all = new ArrayList<>();
		if (WINDOWS) NATURAL_VOICES.forEach(v -> all.add(PIPER_PREFIX + v.id()));
		all.add(WINDOWS_PREFIX);
		if (windowsVoices != null) windowsVoices.forEach(v -> all.add(WINDOWS_PREFIX + v));
		return all;
	}

	public static String voiceLabel(String choice) {
		if (choice == null || choice.isEmpty() || choice.equals(WINDOWS_PREFIX)) return "Windows default";
		if (choice.startsWith(PIPER_PREFIX)) {
			NaturalVoice nv = naturalVoice(choice.substring(PIPER_PREFIX.length()));
			return nv == null ? choice : nv.label() + ", natural";
		}
		String n = choice.startsWith(WINDOWS_PREFIX) ? choice.substring(WINDOWS_PREFIX.length()) : choice;
		return n.replaceFirst("^Microsoft ", "").replaceFirst(" Desktop$", "") + ", Windows";
	}

	public void stopSpeaking() {
		speechGeneration.incrementAndGet();
		Process p = speaking;
		if (p != null && p.isAlive()) p.destroy();
		speaking = null;
		Clip c = playing;
		if (c != null) {
			c.stop();
			c.close();
		}
		playing = null;
	}

	// ---------------------------------------------------------------- listening

	/** The microphone being opened or recording; null when not recording. Completes with null if it couldn't open. */
	private volatile CompletableFuture<TargetDataLine> micReady;

	/** Hold-to-talk with Whisper: starts recording from the default microphone (opened in the background). */
	public boolean startRecording(Consumer<String> onError) {
		if (micReady != null) return true;
		stopSpeaking();
		// Start fetching Whisper now, so it's ready (or downloading) by the time you let go.
		Downloads.program(Downloads.WHISPER, status);
		whisperModel();
		ByteArrayOutputStream buf = new ByteArrayOutputStream();
		recorded = buf;
		CompletableFuture<TargetDataLine> ready = new CompletableFuture<>();
		micReady = ready;
		Async.POOL.execute(() -> {
			TargetDataLine line;
			try {
				line = AudioSystem.getTargetDataLine(MIC_FORMAT);
				line.open(MIC_FORMAT);
				line.start();
			} catch (Exception e) {
				ready.complete(null);
				onError.accept("Couldn't open your microphone: " + e.getMessage() + ". Check Windows Settings > Privacy > Microphone, and that Java/Minecraft is allowed to use it.");
				return;
			}
			mic = line;
			ready.complete(line);
			byte[] chunk = new byte[3200];
			long max = (long) MIC_FORMAT.getFrameRate() * 2 * 30; // 30 seconds
			while (line.isOpen() && buf.size() < max) {
				int n = line.read(chunk, 0, chunk.length);
				if (n <= 0) break;
				synchronized (buf) {
					buf.write(chunk, 0, n);
				}
			}
		});
		return true;
	}

	/** Stops recording and turns it into text. onText gets "" if nothing was understood. */
	public void stopRecording(Consumer<String> onText, Consumer<String> onError) {
		CompletableFuture<TargetDataLine> ready = micReady;
		ByteArrayOutputStream buf = recorded;
		micReady = null;
		recorded = null;
		mic = null;
		if (ready == null || buf == null) return;
		Async.POOL.execute(() -> transcribe(ready, buf, onText, onError));
	}

	/** Runs in the background: stops the microphone, then Whisper turns the recording into text. */
	private void transcribe(CompletableFuture<TargetDataLine> ready, ByteArrayOutputStream buf, Consumer<String> onText, Consumer<String> onError) {
		TargetDataLine line;
		try {
			line = ready.get(3, TimeUnit.SECONDS);
		} catch (Exception e) {
			line = null;
		}
		if (line == null) return; // the microphone never opened (the error was already shown)
		line.stop();
		line.close();
		byte[] audio;
		synchronized (buf) {
			audio = buf.toByteArray();
		}
		if (audio.length < MIC_FORMAT.getFrameRate() * 2 * 0.4) { // under 0.4 s
			onText.accept("");
			return;
		}
		CompletableFuture<Path> modelReady = whisperModel();
		Downloads.program(Downloads.WHISPER, status).thenCombineAsync(modelReady, (dir, model) -> {
			try {
				Path wav = Downloads.toolsDir().getParent().resolve("speech.wav");
				try (AudioInputStream in = new AudioInputStream(new ByteArrayInputStream(audio), MIC_FORMAT, audio.length / 2)) {
					AudioSystem.write(in, AudioFileFormat.Type.WAVE, wav.toFile());
				}
				List<String> cmd = new ArrayList<>(List.of(dir.resolve("whisper-cli.exe").toString(),
						"-m", model.toString(), "-f", wav.toString(), "-nt", "-np",
						"-t", Integer.toString(Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 1))),
						"--prompt", WHISPER_HINT));
				String lang = whisperLanguage();
				cmd.add("-l");
				cmd.add(lang);
				Process p = new ProcessBuilder(cmd).directory(dir.toFile()).start();
				listening = p;
				p.getOutputStream().close();
				CompletableFuture<String> err = readAsync(p.getErrorStream());
				String out = read(p.getInputStream());
				if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroy();
				if (p.exitValue() != 0) throw new IOException("whisper exited with " + p.exitValue() + ": " + err.getNow("").strip());
				return cleanTranscript(out);
			} catch (Exception e) {
				throw new RuntimeException(e);
			} finally {
				listening = null;
			}
		}, Async.POOL).thenAccept(onText).exceptionally(e -> {
			ClaudeCompanionClient.LOG.warn("Whisper failed", e);
			onError.accept("Speech recognition failed: " + rootMessage(e)
					+ " If it says a DLL is missing, install the Microsoft Visual C++ Redistributable (x64).");
			return null;
		});
	}

	private CompletableFuture<Path> whisperModel() {
		String m = config.whisperModel == null || !config.whisperModel.matches("[a-z0-9.\\-]+") ? "base.en" : config.whisperModel;
		Path file = Downloads.toolsDir().resolve("models").resolve("ggml-" + m + ".bin");
		return Downloads.file(WHISPER_MODELS_URL + m + ".bin", file, "the speech model (" + m + ")", 30_000_000, status);
	}

	private String whisperLanguage() {
		String m = config.whisperModel == null ? "" : config.whisperModel;
		if (m.endsWith(".en") || m.isEmpty()) return "en";
		String l = config.speechLanguage == null ? "" : config.speechLanguage.toLowerCase(Locale.ROOT);
		if (l.matches("[a-z]{2}(-.*)?")) return l.substring(0, 2);
		return "auto";
	}

	private static String cleanTranscript(String out) {
		String s = out.replaceAll("\\[[^\\]]*\\]", " ").replaceAll("\\([^)]*\\)", " ").replaceAll("\\s+", " ").strip();
		return s.equals(".") ? "" : s;
	}

	/** The older Windows recognizer is gone (it needed PowerShell, which virus scanners dislike): Whisper is used instead. */
	public void listenWithWindows(Consumer<String> onText, Consumer<String> onError) {
		onError.accept("Use the Whisper speech engine (the default) in Claude settings: the old Windows one was removed.");
	}

	public void shutdown() {
		stopSpeaking();
		Process p = listening;
		if (p != null) p.destroy();
		TargetDataLine line = mic;
		mic = null;
		if (line != null) line.close();
	}

	// ---------------------------------------------------------------- helpers

	private static String rootMessage(Throwable e) {
		Throwable t = e;
		// Unwrap CompletionException and "new RuntimeException(cause)" wrappers.
		while (t.getCause() != null && (t instanceof java.util.concurrent.CompletionException
				|| (t.getMessage() != null && t.getMessage().equals(t.getCause().toString())))) {
			t = t.getCause();
		}
		return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
	}



	private static CompletableFuture<String> readAsync(InputStream s) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				return read(s);
			} catch (IOException e) {
				return "";
			}
		}, Async.POOL);
	}

	private static String read(InputStream s) throws IOException {
		try (s; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
			s.transferTo(b);
			return b.toString(StandardCharsets.UTF_8);
		}
	}
}
