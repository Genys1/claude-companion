package dev.claudecompanion;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Downloads the speech tools once, into .minecraft/claude-companion/tools. Programs are pinned
 * to an exact release and checked against a SHA-256 before anything is unpacked.
 */
public final class Downloads {
	private static final HttpClient HTTP = HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NORMAL)
			.connectTimeout(Duration.ofSeconds(20))
			.build();
	private static final Map<String, CompletableFuture<Path>> RUNNING = new ConcurrentHashMap<>();

	/** A zip of programs, unpacked into a folder. */
	public record Program(String name, String url, String sha256, String folderInZip, String exe) {}

	public static final Program WHISPER = new Program("speech recognition (Whisper)",
			"https://github.com/ggml-org/whisper.cpp/releases/download/v1.7.6/whisper-bin-x64.zip",
			"0d2eca299c248f965bd0341bcb219db4b433c7f0c0ce2200d4df85765e8156a9", "Release/", "whisper-cli.exe");
	public static final Program PIPER = new Program("natural voice (Piper)",
			"https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_windows_amd64.zip",
			"f3c58906402b24f3a96d92145f58acba6d86c9b5db896d207f78dc80811efcea", "piper/", "piper.exe");

	private Downloads() {}

	public static Path toolsDir() {
		return net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("claude-companion").resolve("tools");
	}

	/** Folder holding the program, downloading it first if needed. */
	public static CompletableFuture<Path> program(Program p, Consumer<String> status) {
		Path dir = toolsDir().resolve(p.exe().replace(".exe", ""));
		if (Files.isRegularFile(dir.resolve(p.exe()))) return CompletableFuture.completedFuture(dir);
		return RUNNING.computeIfAbsent(p.url(), k -> CompletableFuture.supplyAsync(() -> {
			try {
				status.accept("Downloading " + p.name() + "... (one time only)");
				Path zip = toolsDir().resolve(dir.getFileName() + ".zip");
				fetch(p.url(), zip, p.sha256(), status, p.name());
				unzip(zip, p.folderInZip(), dir);
				Files.deleteIfExists(zip);
				if (!Files.isRegularFile(dir.resolve(p.exe()))) throw new IOException(p.exe() + " missing from the download");
				status.accept("Downloaded " + p.name() + ".");
				return dir;
			} catch (Exception e) {
				throw new RuntimeException("Couldn't download " + p.name() + ": " + e.getMessage(), e);
			} finally {
				RUNNING.remove(p.url());
			}
		}, Async.POOL));
	}

	/** A single file (a voice or a speech model), downloaded once. */
	public static CompletableFuture<Path> file(String url, Path target, String label, long minBytes, Consumer<String> status) {
		if (Files.isRegularFile(target)) return CompletableFuture.completedFuture(target);
		return RUNNING.computeIfAbsent(url, k -> CompletableFuture.supplyAsync(() -> {
			try {
				status.accept("Downloading " + label + "... (one time only)");
				fetch(url, target, null, status, label);
				if (Files.size(target) < minBytes) {
					Files.deleteIfExists(target);
					throw new IOException("the file was too small");
				}
				return target;
			} catch (Exception e) {
				throw new RuntimeException("Couldn't download " + label + ": " + e.getMessage(), e);
			} finally {
				RUNNING.remove(url);
			}
		}, Async.POOL));
	}

	private static void fetch(String url, Path target, String sha256, Consumer<String> status, String label) throws Exception {
		Files.createDirectories(target.getParent());
		Path part = target.resolveSibling(target.getFileName() + ".part");
		HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(20))
				.header("User-Agent", "claude-companion-mod").GET().build();
		HttpResponse<InputStream> res = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
		if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode());
		long total = res.headers().firstValueAsLong("Content-Length").orElse(-1);
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		try (InputStream in = res.body(); OutputStream out = Files.newOutputStream(part)) {
			byte[] buf = new byte[1 << 16];
			long done = 0;
			int lastPct = -1;
			int n;
			while ((n = in.read(buf)) > 0) {
				out.write(buf, 0, n);
				digest.update(buf, 0, n);
				done += n;
				if (total > 0) {
					int pct = (int) (done * 100 / total);
					if (pct / 10 != lastPct / 10) {
						lastPct = pct;
						status.accept("Downloading " + label + ": " + pct + "% of " + (total / 1_000_000) + " MB");
					}
				}
			}
		}
		if (sha256 != null) {
			String got = HexFormat.of().formatHex(digest.digest());
			if (!got.equalsIgnoreCase(sha256)) {
				Files.deleteIfExists(part);
				throw new IOException("the download didn't match the expected file");
			}
		}
		Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
	}

	private static void unzip(Path zip, String prefix, Path dir) throws IOException {
		Files.createDirectories(dir);
		Path root = dir.toAbsolutePath().normalize();
		try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) {
			ZipEntry e;
			while ((e = z.getNextEntry()) != null) {
				String name = e.getName().replace('\\', '/');
				if (!name.startsWith(prefix)) continue;
				String rel = name.substring(prefix.length());
				if (rel.isEmpty()) continue;
				Path out = root.resolve(rel).normalize();
				if (!out.startsWith(root)) continue; // ignore anything that tries to escape the folder
				if (e.isDirectory()) {
					Files.createDirectories(out);
				} else {
					Files.createDirectories(out.getParent());
					Files.copy(z, out, StandardCopyOption.REPLACE_EXISTING);
				}
			}
		}
	}
}
