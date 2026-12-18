package dev.claudecompanion;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Waypoints saved per server (or per singleplayer world) in claude-companion/waypoints/.
 * Each one highlights its block with an outline and a label showing name and distance.
 * You and Claude can add, edit and delete them.
 */
public final class Waypoints {
	public static final int MAX = 100;

	/** One saved spot. Coordinates are a block; dimension is e.g. "overworld" or "the_nether". */
	public static final class Waypoint {
		public String name;
		public int x;
		public int y;
		public int z;
		public String dimension;
		public String color;
		public boolean visible = true;
		/** Optional: the opposite corner, when the waypoint covers an area of blocks. */
		public Integer x2;
		public Integer y2;
		public Integer z2;
		/** Optional: more single blocks that belong to this waypoint. */
		public List<int[]> blocks;

		Waypoint(String name, int x, int y, int z, String dimension, String color) {
			this.name = name;
			this.x = x;
			this.y = y;
			this.z = z;
			this.dimension = dimension;
			this.color = color;
		}

		public BlockPos pos() {
			return new BlockPos(x, y, z);
		}

		boolean isArea() {
			return x2 != null && y2 != null && z2 != null;
		}

		/** Where the label goes and distances are measured from. */
		Vec3 center() {
			if (isArea()) return new Vec3((x + x2) / 2.0 + 0.5, Math.max(y, y2) + 0.5, (z + z2) / 2.0 + 0.5);
			if (blocks != null && !blocks.isEmpty()) {
				double sx = x, sy = y, sz = z;
				int top = y;
				for (int[] b : blocks) {
					sx += b[0];
					sz += b[2];
					top = Math.max(top, b[1]);
				}
				int n = blocks.size() + 1;
				return new Vec3(sx / n + 0.5, top + 0.5, sz / n + 0.5);
			}
			return new Vec3(x + 0.5, y + 0.5, z + 0.5);
		}

		void setShape(Shape shape) {
			x = shape.main().getX();
			y = shape.main().getY();
			z = shape.main().getZ();
			if (shape.corner() != null) {
				x2 = shape.corner().getX();
				y2 = shape.corner().getY();
				z2 = shape.corner().getZ();
			} else {
				x2 = y2 = z2 = null;
			}
			blocks = null;
			if (!shape.more().isEmpty()) {
				blocks = new ArrayList<>();
				for (BlockPos b : shape.more()) blocks.add(new int[] {b.getX(), b.getY(), b.getZ()});
			}
		}

		String where() {
			String main = x + " " + y + " " + z;
			if (isArea()) return "area from " + main + " to " + x2 + " " + y2 + " " + z2;
			if (blocks != null && !blocks.isEmpty()) {
				StringBuilder b = new StringBuilder(main);
				for (int[] p : blocks) b.append("; ").append(p[0]).append(' ').append(p[1]).append(' ').append(p[2]);
				return blocks.size() + 1 + " blocks: " + b;
			}
			return main;
		}
	}

	/** A waypoint's blocks: one block, an area (main to corner) or several single blocks. */
	public record Shape(BlockPos main, BlockPos corner, List<BlockPos> more) {
		public static Shape single(BlockPos pos) {
			return new Shape(pos, null, List.of());
		}
	}

	/** Biggest area side and most extra blocks one waypoint may have. */
	public static final int MAX_SIDE = 64;
	public static final int MAX_BLOCKS = 32;

	public static final Map<String, Integer> COLORS = Map.of(
			"red", 0xFF5555, "orange", 0xFFAA00, "yellow", 0xFFFF55, "green", 0x55FF55, "aqua", 0x55FFFF,
			"blue", 0x5577FF, "purple", 0xAA55FF, "pink", 0xFF77CC, "white", 0xFFFFFF);
	private static final String[] COLOR_CYCLE = {"aqua", "orange", "green", "pink", "yellow", "purple", "red", "blue", "white"};

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Type LIST_TYPE = new TypeToken<List<Waypoint>>() {}.getType();

	private final Path dir;
	private final Config config;
	private String loadedKey;
	private List<Waypoint> list = new ArrayList<>();

	public Waypoints(Path workDir, Config config) {
		this.dir = workDir.resolve("waypoints");
		this.config = config;
	}

	// ---------------------------------------------------------------- storage

	/** Which server or world we're in, as a file name. Null on the menu screen. */
	private static String key(Minecraft mc) {
		if (mc.level == null) return null;
		String k;
		if (mc.getSingleplayerServer() != null) {
			k = "singleplayer-" + mc.getSingleplayerServer().getWorldData().getLevelName();
		} else if (mc.getCurrentServer() != null) {
			k = "server-" + mc.getCurrentServer().ip;
		} else {
			k = "unknown";
		}
		return k.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "_");
	}

	/** The waypoints for where the player is now (loads them on first use in a server/world). */
	public synchronized List<Waypoint> current(Minecraft mc) {
		String k = key(mc);
		if (k == null) return List.of();
		if (!k.equals(loadedKey)) {
			loadedKey = k;
			list = new ArrayList<>();
			Path f = dir.resolve(k + ".json");
			if (Files.exists(f)) {
				try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
					List<Waypoint> read = GSON.fromJson(r, LIST_TYPE);
					if (read != null) read.stream().filter(w -> w != null && w.name != null).forEach(list::add);
				} catch (Exception e) {
					ClaudeCompanionClient.LOG.warn("Could not read {}", f, e);
				}
			}
		}
		return list;
	}

	private synchronized void save() {
		if (loadedKey == null) return;
		Path f = dir.resolve(loadedKey + ".json");
		try {
			Files.createDirectories(dir);
			Files.writeString(f, GSON.toJson(list, LIST_TYPE), StandardCharsets.UTF_8);
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not save {}", f, e);
		}
	}

	public synchronized Waypoint find(Minecraft mc, String name) {
		String n = name.strip();
		for (Waypoint w : current(mc)) if (w.name.equalsIgnoreCase(n)) return w;
		for (Waypoint w : current(mc)) if (w.name.toLowerCase(Locale.ROOT).contains(n.toLowerCase(Locale.ROOT))) return w;
		return null;
	}

	/** Adds a waypoint (or moves the one with the same name). Returns a message for the player. */
	public synchronized String add(Minecraft mc, String name, BlockPos pos, String color) {
		return add(mc, name, Shape.single(pos), color);
	}

	public synchronized String add(Minecraft mc, String name, Shape shape, String color) {
		String n = cleanName(name);
		if (n.isEmpty()) return "A waypoint needs a name.";
		String bad = check(shape);
		if (bad != null) return bad;
		BlockPos pos = shape.main();
		List<Waypoint> wps = current(mc);
		String dim = dimension(mc);
		Waypoint existing = null;
		for (Waypoint w : wps) if (w.name.equalsIgnoreCase(n)) existing = w;
		if (existing != null) {
			existing.setShape(shape);
			existing.dimension = dim;
			if (color != null && COLORS.containsKey(color)) existing.color = color;
			save();
			return "Moved waypoint " + existing.name + " to " + existing.where() + ".";
		}
		if (wps.size() >= MAX) return "You have " + MAX + " waypoints already. Delete some first.";
		String c = color != null && COLORS.containsKey(color) ? color : COLOR_CYCLE[wps.size() % COLOR_CYCLE.length];
		Waypoint w = new Waypoint(n, pos.getX(), pos.getY(), pos.getZ(), dim, c);
		w.setShape(shape);
		wps.add(w);
		save();
		return "Added waypoint " + n + " at " + w.where() + ".";
	}

	/** Renames, moves and/or recolours. null leaves that part as it is. */
	public synchronized String edit(Minecraft mc, String name, String newName, Shape shape, String color) {
		Waypoint w = find(mc, name);
		if (w == null) return "There's no waypoint called " + name + ".";
		if (shape != null) {
			String bad = check(shape);
			if (bad != null) return bad;
		}
		if (newName != null && !cleanName(newName).isEmpty()) w.name = cleanName(newName);
		if (shape != null) w.setShape(shape);
		if (color != null && COLORS.containsKey(color)) w.color = color;
		save();
		return "Updated waypoint " + w.name + ".";
	}

	public synchronized String delete(Minecraft mc, String name) {
		Waypoint w = find(mc, name);
		if (w == null) return "There's no waypoint called " + name + ".";
		current(mc).remove(w);
		save();
		return "Deleted waypoint " + w.name + ".";
	}

	public synchronized String setVisible(Minecraft mc, String name, boolean visible) {
		Waypoint w = find(mc, name);
		if (w == null) return "There's no waypoint called " + name + ".";
		w.visible = visible;
		save();
		return (visible ? "Showing " : "Hiding ") + w.name + ".";
	}

	private static String cleanName(String s) {
		String n = s.replaceAll("[\\r\\n|\\[\\]]", " ").replaceAll("\\s+", " ").strip();
		return n.length() > 32 ? n.substring(0, 32).strip() : n;
	}

	private static String check(Shape shape) {
		if (shape == null || !sane(shape.main())) return "Those coordinates don't look right.";
		if (shape.corner() != null) {
			BlockPos a = shape.main(), b = shape.corner();
			if (!sane(b)) return "Those coordinates don't look right.";
			if (Math.abs(a.getX() - b.getX()) >= MAX_SIDE || Math.abs(a.getY() - b.getY()) >= MAX_SIDE || Math.abs(a.getZ() - b.getZ()) >= MAX_SIDE) {
				return "That area is too big: each side can be at most " + MAX_SIDE + " blocks.";
			}
		}
		if (shape.more().size() > MAX_BLOCKS) return "That's too many blocks: one waypoint can have " + (MAX_BLOCKS + 1) + ".";
		for (BlockPos b : shape.more()) {
			if (!sane(b) || b.distManhattan(shape.main()) > 256) return "Those blocks are too far apart for one waypoint.";
		}
		return null;
	}

	/**
	 * Parses where a waypoint goes: "x y z" for one block, "x y z to x y z" for an area,
	 * or "x y z; x y z; ..." for several blocks. Null if it can't be read.
	 */
	public static Shape parseShape(String s) {
		if (s == null) return null;
		String t = s.strip();
		String[] area = t.split("(?i)\\s+to\\s+|\\s*\\.\\.\\s*");
		if (area.length == 2) {
			BlockPos a = parsePos(area[0]), b = parsePos(area[1]);
			return a == null || b == null ? null : new Shape(a, b, List.of());
		}
		String[] parts = t.split("\\s*;\\s*");
		List<BlockPos> list = new ArrayList<>();
		for (String part : parts) {
			if (part.isBlank()) continue;
			BlockPos p = parsePos(part);
			if (p == null) return null;
			if (!list.contains(p)) list.add(p);
		}
		if (list.isEmpty()) return null;
		return new Shape(list.get(0), null, List.copyOf(list.subList(1, list.size())));
	}

	private static boolean sane(BlockPos p) {
		return Math.abs(p.getX()) <= 30_000_000 && Math.abs(p.getZ()) <= 30_000_000 && p.getY() >= -2048 && p.getY() <= 2048;
	}

	private static String dimension(Minecraft mc) {
		return mc.level == null ? "overworld" : mc.level.dimension().identifier().getPath();
	}

	// ---------------------------------------------------------------- for Claude

	/** The waypoint list with distance and direction from the player, for Claude. */
	public synchronized String describe(Minecraft mc) {
		List<Waypoint> wps = current(mc);
		if (mc.player == null) return "";
		if (wps.isEmpty()) return "(none yet)";
		String dim = dimension(mc);
		Vec3 me = mc.player.position();
		StringBuilder b = new StringBuilder();
		List<Waypoint> sorted = new ArrayList<>(wps);
		sorted.sort(Comparator.comparing((Waypoint w) -> !w.dimension.equals(dim))
				.thenComparingDouble(w -> me.distanceToSqr(w.center())));
		for (Waypoint w : sorted) {
			b.append("- ").append(w.name).append(": ").append(w.where())
					.append(" (").append(w.dimension).append(", ").append(w.color).append(w.visible ? "" : ", hidden").append(')');
			if (w.dimension.equals(dim)) {
				Vec3 c = w.center();
				double dx = c.x - me.x;
				double dz = c.z - me.z;
				int dist = (int) Math.round(Math.sqrt(dx * dx + dz * dz + Math.pow(w.y + 0.5 - me.y, 2)));
				b.append(", ").append(dist).append(" blocks away, ").append(compass(dx, dz));
				int dy = w.y - mc.player.blockPosition().getY();
				if (Math.abs(dy) > 3) b.append(", ").append(Math.abs(dy)).append(dy > 0 ? " up" : " down");
			}
			b.append('\n');
		}
		return b.toString();
	}

	private static String compass(double dx, double dz) {
		double angle = Math.toDegrees(Math.atan2(dx, -dz)); // 0 = north (-z), 90 = east (+x)
		String[] names = {"north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"};
		return names[(int) Math.floorMod(Math.round(angle / 45.0), 8)];
	}

	// ---------------------------------------------------------------- drawing

	/** Draws the highlights for this frame. Called while the game collects in-world drawings. */
	public void draw(Minecraft mc) {
		if (!config.showWaypoints || mc.player == null || mc.level == null) return;
		List<Waypoint> wps;
		synchronized (this) {
			wps = new ArrayList<>(current(mc));
		}
		if (wps.isEmpty()) return;
		String dim = dimension(mc);
		Vec3 cam = mc.gameRenderer.mainCamera().position();
		double viewBlocks = Math.max(32, mc.options.getEffectiveRenderDistance() * 16 - 16);
		for (Waypoint w : wps) {
			if (!w.visible || !dim.equals(w.dimension)) continue;
			int rgb = COLORS.getOrDefault(w.color, 0x55FFFF);
			int solid = 0xFF000000 | rgb;
			Vec3 center = w.center();
			double dist = cam.distanceTo(center);
			String label = w.name + " (" + Math.round(dist) + "m)";
			if (dist <= viewBlocks) {
				// The block itself: outline plus a light fill, seen through walls.
				GizmoStyle style = GizmoStyle.strokeAndFill(solid, 2.5f, 0x30000000 | rgb);
				if (w.isArea()) {
					Gizmos.cuboid(new AABB(Math.min(w.x, w.x2), Math.min(w.y, w.y2), Math.min(w.z, w.z2),
							Math.max(w.x, w.x2) + 1, Math.max(w.y, w.y2) + 1, Math.max(w.z, w.z2) + 1), style).setAlwaysOnTop();
				} else {
					Gizmos.cuboid(w.pos(), style).setAlwaysOnTop();
					if (w.blocks != null) {
						for (int[] p : w.blocks) {
							if (p != null && p.length == 3) Gizmos.cuboid(new BlockPos(p[0], p[1], p[2]), style).setAlwaysOnTop();
						}
					}
				}
				float scale = TextGizmo.Style.DEFAULT_SCALE * (float) Math.max(1.0, dist / 12.0);
				Gizmos.billboardText(label, center.add(0, 0.9 + scale * 1.5, 0),
						TextGizmo.Style.forColorAndCentered(solid).withScale(scale)).setAlwaysOnTop();
			} else {
				// Too far to draw the block: show the label in its direction instead.
				Vec3 dir = center.subtract(cam).normalize();
				Vec3 at = cam.add(dir.scale(24));
				Gizmos.billboardText(label, at, TextGizmo.Style.forColorAndCentered(solid).withScale(0.5f)).setAlwaysOnTop();
			}
		}
	}

	/** Parses "x y z" (also with commas); null if it isn't three numbers. */
	public static BlockPos parsePos(String s) {
		if (s == null) return null;
		String[] parts = s.replace(",", " ").strip().split("\\s+");
		if (parts.length != 3) return null;
		try {
			return new BlockPos(Mth.floor(Double.parseDouble(parts[0])), Mth.floor(Double.parseDouble(parts[1])), Mth.floor(Double.parseDouble(parts[2])));
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
