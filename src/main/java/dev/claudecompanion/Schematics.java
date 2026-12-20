package dev.claudecompanion;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Schematics: load a .litematic, .schem or .nbt file and see it as a see-through preview in the world.
 * Missing blocks are shown as the real block, see-through and blue, wrong blocks in red and blocks facing the wrong way in orange.
 * It only shows things: nothing is ever placed for you.
 */
public final class Schematics {
	private static final int MAX_BLOCKS = 1_000_000;
	private static final int MAX_VOLUME = 16_000_000;
	private static final int DRAW_RADIUS = 40;
	private static final int MAX_DRAWN = 4000;

	/** One block of a schematic, relative to its corner. */
	record Entry(int x, int y, int z, BlockState state) {
	}

	/** Where the loaded schematic sits; saved per server so it's still there next time. */
	static final class Placement {
		String file;
		int x;
		int y;
		int z;
		int rotation; // quarter turns clockwise
		Integer layer; // only show this y (world height), or null for all
	}

	private final Path ownDir;
	private final Path litematicaDir;
	private final Path placementDir;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private String placementKey;
	private Placement placement;
	private String name;
	private List<Entry> raw = List.of();
	/** Blocks after rotation, by relative position. */
	private Map<BlockPos, BlockState> blocks = Map.of();
	private int sizeX, sizeY, sizeZ;

	// Updated every 10 ticks on the game thread; read when drawing.
	private volatile List<Mark> marks = List.of();
	private volatile Status status = new Status(0, 0, 0, 0, Map.of(), null, 0);
	private int scanTicks;
	private String lastHint = "";

	private record Mark(BlockPos pos, int kind) { // 0 missing, 1 wrong block, 2 wrong rotation
	}

	private record Status(int total, int correct, int wrong, int rotated, Map<Block, Integer> needed, Integer lowestLayer, int lowestLayerLeft) {
	}

	public Schematics(Path workDir, Path gameDir) {
		this.ownDir = workDir.resolve("schematics");
		this.litematicaDir = gameDir.resolve("schematics");
		this.placementDir = ownDir.resolve("placements");
		try {
			Files.createDirectories(ownDir);
		} catch (IOException ignored) {
		}
	}

	public Path folder() {
		return ownDir;
	}

	public boolean isLoaded() {
		return placement != null && !blocks.isEmpty();
	}

	// ---------------------------------------------------------------- files

	/** Schematic files in claude-companion/schematics and Litematica's schematics folder. */
	private volatile List<Path> fileCache;
	private volatile long fileCacheAt;
	private volatile boolean listing;

	/** The file list, without touching the disk on the game thread: refreshed in the background every 15 seconds. */
	public List<Path> files() {
		List<Path> cached = fileCache;
		if (cached == null) {
			cached = listFiles();
			fileCache = cached;
			fileCacheAt = System.currentTimeMillis();
		} else if (System.currentTimeMillis() - fileCacheAt > 15_000 && !listing) {
			listing = true;
			Async.POOL.execute(() -> {
				try {
					fileCache = listFiles();
					fileCacheAt = System.currentTimeMillis();
				} finally {
					listing = false;
				}
			});
		}
		return cached;
	}

	private List<Path> listFiles() {
		List<Path> out = new ArrayList<>();
		for (Path dir : List.of(ownDir, litematicaDir)) {
			if (!Files.isDirectory(dir)) continue;
			try (Stream<Path> s = Files.walk(dir, 3)) {
				s.filter(Files::isRegularFile).filter(p -> {
					String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
					return n.endsWith(".litematic") || n.endsWith(".schem") || n.endsWith(".nbt");
				}).filter(p -> !p.startsWith(placementDir)).forEach(out::add);
			} catch (IOException e) {
				ClaudeCompanionClient.LOG.warn("Could not list {}", dir, e);
			}
		}
		out.sort(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));
		return out;
	}

	private static String baseName(Path p) {
		String n = p.getFileName().toString();
		int dot = n.lastIndexOf('.');
		return dot > 0 ? n.substring(0, dot) : n;
	}

	private Path find(String query) {
		String q = query.strip().toLowerCase(Locale.ROOT);
		List<Path> all = files();
		for (Path p : all) if (p.getFileName().toString().equalsIgnoreCase(q) || baseName(p).equalsIgnoreCase(q)) return p;
		for (Path p : all) if (p.getFileName().toString().toLowerCase(Locale.ROOT).contains(q)) return p;
		return null;
	}

	// ---------------------------------------------------------------- actions (return a message for the player)

	public synchronized String load(Minecraft mc, String query, BlockPos at) {
		if (mc.player == null) return "Join a world first.";
		Path file = find(query);
		if (file == null) {
			return files().isEmpty() ? "There are no schematics yet. Put .litematic, .schem or .nbt files in claude-companion/schematics (type /claude schematic folder)."
					: "There's no schematic called " + query + ". Type /claude schematics to see them.";
		}
		List<Entry> read;
		try {
			read = read(file);
		} catch (Exception e) {
			ClaudeCompanionClient.LOG.warn("Could not read schematic {}", file, e);
			return "I couldn't read " + file.getFileName() + ": " + e.getMessage();
		}
		if (read.isEmpty()) return file.getFileName() + " has no blocks in it.";
		Placement p = new Placement();
		p.file = file.toString();
		BlockPos pos = at != null ? at : mc.player.blockPosition();
		p.x = pos.getX();
		p.y = pos.getY();
		p.z = pos.getZ();
		apply(mc, p, baseName(file), read);
		save();
		return "Loaded " + name + " (" + read.size() + " blocks, " + sizeX + "x" + sizeY + "x" + sizeZ + ") at " + pos.toShortString() + ".";
	}

	public synchronized String move(BlockPos to) {
		if (!isLoaded()) return "No schematic is loaded.";
		placement.x = to.getX();
		placement.y = to.getY();
		placement.z = to.getZ();
		save();
		scanTicks = 0;
		return "Moved " + name + " to " + to.toShortString() + ".";
	}

	public synchronized String rotate(int quarterTurns) {
		if (!isLoaded()) return "No schematic is loaded.";
		placement.rotation = Math.floorMod(placement.rotation + quarterTurns, 4);
		rebuild();
		save();
		return "Rotated " + name + " to " + placement.rotation * 90 + " degrees.";
	}

	public synchronized String layer(Integer y) {
		if (!isLoaded()) return "No schematic is loaded.";
		placement.layer = y;
		save();
		scanTicks = 0;
		return y == null ? "Showing all layers of " + name + "." : "Showing only layer y=" + y + " of " + name + ".";
	}

	/** Moves the shown layer up or down by one. */
	public synchronized String stepLayer(int delta) {
		if (!isLoaded()) return "No schematic is loaded.";
		int bottom = placement.y, top = placement.y + sizeY - 1;
		int y = placement.layer == null ? (delta > 0 ? bottom : top) : Math.max(bottom, Math.min(top, placement.layer + delta));
		return layer(y);
	}

	public synchronized String unload() {
		if (!isLoaded()) return "No schematic is loaded.";
		String n = name;
		placement = null;
		raw = List.of();
		blocks = Map.of();
		marks = List.of();
		save();
		return "Unloaded " + n + ".";
	}

	private void apply(Minecraft mc, Placement p, String displayName, List<Entry> read) {
		placement = p;
		name = displayName;
		raw = read;
		rebuild();
		scanTicks = 0;
	}

	/** Rotates the raw blocks around their corner, then shifts them back so the corner is 0 0 0. */
	private void rebuild() {
		Rotation rot = switch (placement.rotation) {
			case 1 -> Rotation.CLOCKWISE_90;
			case 2 -> Rotation.CLOCKWISE_180;
			case 3 -> Rotation.COUNTERCLOCKWISE_90;
			default -> Rotation.NONE;
		};
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		List<BlockPos> rotated = new ArrayList<>(raw.size());
		for (Entry e : raw) {
			BlockPos r = new BlockPos(e.x(), e.y(), e.z()).rotate(rot);
			rotated.add(r);
			minX = Math.min(minX, r.getX());
			minY = Math.min(minY, r.getY());
			minZ = Math.min(minZ, r.getZ());
			maxX = Math.max(maxX, r.getX());
			maxY = Math.max(maxY, r.getY());
			maxZ = Math.max(maxZ, r.getZ());
		}
		Map<BlockPos, BlockState> map = new HashMap<>(raw.size() * 2);
		for (int i = 0; i < raw.size(); i++) {
			BlockPos r = rotated.get(i);
			map.put(new BlockPos(r.getX() - minX, r.getY() - minY, r.getZ() - minZ), raw.get(i).state().rotate(rot));
		}
		blocks = map;
		sizeX = maxX - minX + 1;
		sizeY = maxY - minY + 1;
		sizeZ = maxZ - minZ + 1;
	}

	// ---------------------------------------------------------------- saving the placement per server

	private void save() {
		if (placementKey == null) return;
		Path f = placementDir.resolve(placementKey + ".json");
		try {
			Files.createDirectories(placementDir);
			if (placement == null) Files.deleteIfExists(f);
			else Files.writeString(f, GSON.toJson(placement), StandardCharsets.UTF_8);
		} catch (IOException e) {
			ClaudeCompanionClient.LOG.warn("Could not save {}", f, e);
		}
	}

	/** When you join a server or world, brings back the schematic you had there. */
	private void restore(Minecraft mc) {
		String key = Waypoints.key(mc);
		if (key == null || key.equals(placementKey)) return;
		placementKey = key;
		placement = null;
		raw = List.of();
		blocks = Map.of();
		marks = List.of();
		Path f = placementDir.resolve(key + ".json");
		if (!Files.exists(f)) return;
		CompletableFuture.runAsync(() -> {
			try {
				Placement p = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Placement.class);
				if (p == null || p.file == null || !Files.exists(Path.of(p.file))) return;
				List<Entry> read = read(Path.of(p.file));
				mc.execute(() -> {
					synchronized (this) {
						if (key.equals(placementKey) && placement == null) apply(mc, p, baseName(Path.of(p.file)), read);
					}
				});
			} catch (Exception e) {
				ClaudeCompanionClient.LOG.warn("Could not restore schematic from {}", f, e);
			}
		}, Async.POOL);
	}

	// ---------------------------------------------------------------- every tick

	public void tick(Minecraft mc) {
		if (mc.level == null || mc.player == null) {
			placementKey = null;
			return;
		}
		restore(mc);
		if (!isLoaded() || --scanTicks > 0) return;
		scanTicks = 10;
		synchronized (this) {
			scan(mc);
		}
		hint(mc);
	}

	/** Compares the schematic with the world: what's placed, missing or wrong, and what to draw. */
	private void scan(Minecraft mc) {
		BlockPos origin = new BlockPos(placement.x, placement.y, placement.z);
		BlockPos me = mc.player.blockPosition();
		int r2 = DRAW_RADIUS * DRAW_RADIUS;
		int correct = 0, wrong = 0, rotated = 0;
		Map<Block, Integer> needed = new HashMap<>();
		Map<Integer, Integer> leftPerLayer = new HashMap<>();
		List<Mark> draw = new ArrayList<>();
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (Map.Entry<BlockPos, BlockState> e : blocks.entrySet()) {
			BlockPos rel = e.getKey();
			at.set(origin.getX() + rel.getX(), origin.getY() + rel.getY(), origin.getZ() + rel.getZ());
			if (!mc.level.isLoaded(at)) {
				needed.merge(e.getValue().getBlock(), 1, Integer::sum); // too far away to see: count it as still to place
				continue;
			}
			BlockState want = e.getValue();
			BlockState have = mc.level.getBlockState(at);
			int kind;
			if (have == want) {
				correct++;
				continue;
			} else if (have.getBlock() == want.getBlock()) {
				rotated++;
				kind = 2;
			} else if (have.isAir() || have.canBeReplaced()) {
				kind = 0;
				needed.merge(want.getBlock(), 1, Integer::sum);
			} else {
				wrong++;
				kind = 1;
				needed.merge(want.getBlock(), 1, Integer::sum);
			}
			if (kind != 2) leftPerLayer.merge(at.getY(), 1, Integer::sum);
			boolean shown = placement.layer == null || placement.layer == at.getY();
			if (shown && draw.size() < MAX_DRAWN && at.distSqr(me) <= r2) draw.add(new Mark(at.immutable(), kind));
		}
		Integer lowest = leftPerLayer.keySet().stream().min(Integer::compare).orElse(null);
		status = new Status(blocks.size(), correct, wrong, rotated, needed, lowest, lowest == null ? 0 : leftPerLayer.get(lowest));
		marks = draw;
	}

	/** Shows which block goes where you're about to place, or what's wrong with the block you look at. */
	private void hint(Minecraft mc) {
		String text = "";
		if (mc.hitResult instanceof BlockHitResult bh && mc.hitResult.getType() == HitResult.Type.BLOCK) {
			BlockPos origin = new BlockPos(placement.x, placement.y, placement.z);
			BlockState there = blocks.get(bh.getBlockPos().subtract(origin));
			BlockState have = mc.level.getBlockState(bh.getBlockPos());
			BlockPos place = bh.getBlockPos().relative(bh.getDirection());
			BlockState next = blocks.get(place.subtract(origin));
			if (there != null && have.getBlock() != there.getBlock()) {
				text = "Wrong block: should be " + describe(there);
			} else if (there != null && have != there) {
				text = "Turn it: should be " + describe(there);
			} else if (next != null && mc.level.getBlockState(place).getBlock() != next.getBlock()) {
				text = "Place: " + describe(next);
			}
		}
		if (!text.equals(lastHint)) {
			lastHint = text;
			if (!text.isEmpty()) mc.gui.hud.setOverlayMessage(net.minecraft.network.chat.Component.literal(text).withStyle(net.minecraft.ChatFormatting.AQUA), false);
		}
	}

	/** "Oak Stairs (facing north, half bottom)" */
	private static String describe(BlockState s) {
		StringBuilder b = new StringBuilder(s.getBlock().getName().getString());
		List<String> props = new ArrayList<>();
		s.getValues().forEach(v -> {
			String n = v.property().getName();
			if (n.equals("waterlogged") || n.equals("powered") || n.equals("distance") || n.equals("persistent")) return;
			props.add(n + " " + v.valueName());
		});
		if (!props.isEmpty() && props.size() <= 4) b.append(" (").append(String.join(", ", props)).append(')');
		return b.toString();
	}

	// ---------------------------------------------------------------- drawing

	public void draw(Minecraft mc) {
		if (!isLoaded() || mc.level == null) return;
		Placement p = placement;
		if (p == null) return;
		// The whole schematic's outline.
		int bottom = p.layer == null ? p.y : p.layer;
		int top = p.layer == null ? p.y + sizeY : p.layer + 1;
		Gizmos.cuboid(new AABB(p.x, bottom, p.z, p.x + sizeX, top, p.z + sizeZ), GizmoStyle.strokeAndFill(0xC0FFFFFF, 1.5f, 0x00000000));
		for (Mark m : marks) {
			if (m.kind() == 0) continue; // missing blocks are drawn as see-through real blocks in submitGhosts
			int rgb = switch (m.kind()) {
				case 1 -> 0xFF4040;
				case 2 -> 0xFFA020;
				default -> 0x40E0FF;
			};
			double in = m.kind() == 0 ? 0.12 : -0.01;
			BlockPos b = m.pos();
			Gizmos.cuboid(new AABB(b.getX() + in, b.getY() + in, b.getZ() + in, b.getX() + 1 - in, b.getY() + 1 - in, b.getZ() + 1 - in),
					GizmoStyle.strokeAndFill(0xE0000000 | rgb, 1.0f, (m.kind() == 0 ? 0x38000000 : 0x60000000) | rgb));
		}
	}

	/**
	 * Missing blocks as the real block (its own model and textures), see-through and tinted blue, like Litematica.
	 * Called while the game collects what to draw; the quads are written straight from each block's model.
	 */
	public void submitGhosts(Minecraft mc, com.mojang.blaze3d.vertex.PoseStack poseStack, net.minecraft.client.renderer.SubmitNodeCollector collector) {
		if (!isLoaded() || mc.level == null) return;
		Placement p = placement;
		Map<BlockPos, BlockState> bl = blocks;
		List<Mark> list = marks;
		if (p == null || list.isEmpty()) return;
		net.minecraft.world.phys.Vec3 cam = mc.gameRenderer.mainCamera().position();
		var models = mc.getModelManager().getBlockStateModelSet();
		var renderType = net.minecraft.client.renderer.rendertype.RenderTypes.entityTranslucent(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS);
		int light = net.minecraft.util.LightCoordsUtil.FULL_BRIGHT;
		int overlay = net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY;
		net.minecraft.core.Direction[] sides = {null, net.minecraft.core.Direction.DOWN, net.minecraft.core.Direction.UP, net.minecraft.core.Direction.NORTH,
				net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.WEST, net.minecraft.core.Direction.EAST};
		collector.submitCustomGeometry(poseStack, renderType, (pose, vc) -> {
			List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts = new ArrayList<>();
			net.minecraft.util.RandomSource random = net.minecraft.util.RandomSource.create();
			for (Mark m : list) {
				if (m.kind() != 0) continue;
				BlockPos at = m.pos();
				BlockState st = bl.get(new BlockPos(at.getX() - p.x, at.getY() - p.y, at.getZ() - p.z));
				if (st == null) continue;
				parts.clear();
				random.setSeed(42L);
				models.get(st).collectParts(random, parts);
				// Shrink each ghost a little around its centre so it never flickers against real blocks next to it.
				float ox = (float) (at.getX() - cam.x), oy = (float) (at.getY() - cam.y), oz = (float) (at.getZ() - cam.z);
				for (var part : parts) {
					for (net.minecraft.core.Direction side : sides) {
						for (var quad : part.getQuads(side)) {
							var n = quad.direction().getUnitVec3f();
							for (int i = 0; i < 4; i++) {
								var pos = quad.position(i);
								long uv = quad.packedUV(i);
								float x = 0.5f + (pos.x() - 0.5f) * 0.98f, y = 0.5f + (pos.y() - 0.5f) * 0.98f, z = 0.5f + (pos.z() - 0.5f) * 0.98f;
								vc.addVertex(pose, ox + x, oy + y, oz + z)
										.setColor(120, 170, 255, 150)
										.setUv(net.minecraft.client.model.geom.builders.UVPair.unpackU(uv), net.minecraft.client.model.geom.builders.UVPair.unpackV(uv))
										.setOverlay(overlay)
										.setLight(light)
										.setNormal(pose, n.x(), n.y(), n.z());
							}
						}
					}
				}
			}
		});
	}

	// ---------------------------------------------------------------- for Claude and /claude schematic

	public synchronized String describe(Minecraft mc) {
		StringBuilder b = new StringBuilder();
		List<Path> all = files();
		b.append("Files: ");
		if (all.isEmpty()) b.append("(none; the player puts .litematic, .schem or .nbt files in claude-companion/schematics)");
		else b.append(String.join(", ", all.stream().limit(40).map(p -> p.getFileName().toString()).toList()));
		b.append('\n');
		if (!isLoaded()) return b.append("Loaded: none\n").toString();
		b.append("Loaded: ").append(name).append(" at ").append(placement.x).append(' ').append(placement.y).append(' ').append(placement.z)
				.append(" (corner), size ").append(sizeX).append('x').append(sizeY).append('x').append(sizeZ)
				.append(", rotated ").append(placement.rotation * 90).append(" degrees, ")
				.append(placement.layer == null ? "showing all layers" : "showing only layer y=" + placement.layer).append('\n');
		b.append(materials(mc));
		return b.toString();
	}

	/** One line of the materials screen. */
	public record MaterialRow(Block block, int total, int left, int have) {
		public int missing() {
			return Math.max(0, left - have);
		}
	}

	public String name() {
		return name;
	}

	/** Blocks placed correctly, and blocks in the schematic (only loaded chunks are checked). */
	public int[] progress() {
		Status s = status;
		return new int[] {s.correct(), s.total()};
	}

	/** Item counts in the player's inventory. */
	public static Map<Item, Integer> inventoryCounts(Minecraft mc) {
		Map<Item, Integer> have = new HashMap<>();
		if (mc.player != null) {
			Inventory inv = mc.player.getInventory();
			for (int i = 0; i < inv.getContainerSize(); i++) {
				ItemStack st = inv.getItem(i);
				if (!st.isEmpty()) have.merge(st.getItem(), st.getCount(), Integer::sum);
			}
		}
		return have;
	}

	/** Every kind of block in the schematic: how many in total, how many still to place, how many you carry. */
	public synchronized List<MaterialRow> materialRows(Minecraft mc) {
		if (!isLoaded()) return List.of();
		Map<Block, Integer> total = new HashMap<>();
		for (BlockState st : blocks.values()) total.merge(st.getBlock(), 1, Integer::sum);
		Map<Block, Integer> left = status.needed();
		Map<Item, Integer> have = inventoryCounts(mc);
		List<MaterialRow> rows = new ArrayList<>();
		for (Map.Entry<Block, Integer> e : total.entrySet()) {
			Item item = e.getKey().asItem();
			rows.add(new MaterialRow(e.getKey(), e.getValue(), left.getOrDefault(e.getKey(), 0), item == Items.AIR ? 0 : have.getOrDefault(item, 0)));
		}
		rows.sort(Comparator.comparingInt(MaterialRow::missing).reversed().thenComparing(Comparator.comparingInt(MaterialRow::left).reversed())
				.thenComparing(Comparator.comparingInt(MaterialRow::total).reversed()));
		return rows;
	}

	/** Progress and the blocks still needed, compared with the player's inventory. */
	public synchronized String materials(Minecraft mc) {
		if (!isLoaded()) return "No schematic is loaded.";
		Status s = status;
		StringBuilder b = new StringBuilder();
		b.append("Progress: ").append(s.correct()).append(" of ").append(s.total()).append(" blocks placed");
		if (s.wrong() > 0) b.append(", ").append(s.wrong()).append(" wrong blocks");
		if (s.rotated() > 0) b.append(", ").append(s.rotated()).append(" facing the wrong way");
		b.append(" (blocks too far away count as not placed yet)\n");
		if (s.lowestLayer() != null) b.append("Lowest unfinished layer: y=").append(s.lowestLayer()).append(" (").append(s.lowestLayerLeft()).append(" blocks left)\n");
		if (s.needed().isEmpty()) return b.append("Nothing left to place.\n").toString();
		Map<Item, Integer> have = new HashMap<>();
		if (mc.player != null) {
			Inventory inv = mc.player.getInventory();
			for (int i = 0; i < inv.getContainerSize(); i++) {
				ItemStack st = inv.getItem(i);
				if (!st.isEmpty()) have.merge(st.getItem(), st.getCount(), Integer::sum);
			}
		}
		b.append("Still needed (need / have in inventory):\n");
		Map<Block, Integer> sorted = new LinkedHashMap<>();
		s.needed().entrySet().stream().sorted(Map.Entry.<Block, Integer>comparingByValue().reversed()).limit(40).forEach(e -> sorted.put(e.getKey(), e.getValue()));
		for (Map.Entry<Block, Integer> e : sorted.entrySet()) {
			Item item = e.getKey().asItem();
			int count = item == Items.AIR ? 0 : have.getOrDefault(item, 0);
			int need = e.getValue();
			b.append("  ").append(e.getKey().getName().getString()).append(": ").append(need);
			if (need >= 64) b.append(" (").append(need / 64).append(need % 64 > 0 ? " stacks + " + need % 64 : " stacks").append(')');
			b.append(" / ").append(count).append('\n');
		}
		if (s.needed().size() > 40) b.append("  (").append(s.needed().size() - 40).append(" more kinds)\n");
		return b.toString();
	}

	// ---------------------------------------------------------------- reading files

	static List<Entry> read(Path file) throws IOException {
		CompoundTag root;
		try (InputStream in = Files.newInputStream(file)) {
			root = NbtIo.readCompressed(in, NbtAccounter.create(256L * 1024 * 1024));
		}
		String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
		List<Entry> out;
		if (n.endsWith(".litematic")) out = readLitematic(root);
		else if (n.endsWith(".schem")) out = readSponge(root);
		else out = readStructure(root);
		// Move everything so the lowest corner is 0 0 0.
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		for (Entry e : out) {
			minX = Math.min(minX, e.x());
			minY = Math.min(minY, e.y());
			minZ = Math.min(minZ, e.z());
		}
		if (minX == 0 && minY == 0 && minZ == 0) return out;
		List<Entry> shifted = new ArrayList<>(out.size());
		for (Entry e : out) shifted.add(new Entry(e.x() - minX, e.y() - minY, e.z() - minZ, e.state()));
		return shifted;
	}

	/** Sponge schematic, versions 2 and 3 (WorldEdit .schem). */
	private static List<Entry> readSponge(CompoundTag root) throws IOException {
		CompoundTag s = root.getCompound("Schematic").orElse(root);
		int version = s.getIntOr("Version", 2);
		int w = s.getShortOr("Width", (short) 0) & 0xFFFF;
		int h = s.getShortOr("Height", (short) 0) & 0xFFFF;
		int l = s.getShortOr("Length", (short) 0) & 0xFFFF;
		checkVolume((long) w * h * l);
		CompoundTag paletteTag;
		byte[] data;
		if (version >= 3) {
			CompoundTag blocks = s.getCompound("Blocks").orElseThrow(() -> new IOException("no blocks"));
			paletteTag = blocks.getCompound("Palette").orElseThrow(() -> new IOException("no palette"));
			data = blocks.getByteArray("Data").orElseThrow(() -> new IOException("no block data"));
		} else {
			paletteTag = s.getCompound("Palette").orElseThrow(() -> new IOException("no palette (old MCEdit .schematic files aren't supported)"));
			data = s.getByteArray("BlockData").orElseThrow(() -> new IOException("no block data"));
		}
		Map<Integer, BlockState> palette = new HashMap<>();
		for (String key : paletteTag.keySet()) palette.put(paletteTag.getIntOr(key, -1), parseState(key));
		List<Entry> out = new ArrayList<>();
		int i = 0, index = 0, volume = w * h * l;
		while (i < data.length && index < volume) {
			int value = 0, shift = 0;
			byte b;
			do {
				b = data[i++];
				value |= (b & 0x7F) << shift;
				shift += 7;
			} while ((b & 0x80) != 0 && i < data.length);
			BlockState st = palette.get(value);
			if (st != null && !st.isAir()) {
				add(out, index % w, index / (w * l), (index / w) % l, st);
			}
			index++;
		}
		return out;
	}

	/** Litematica .litematic: one or more regions, block states packed tightly into longs. */
	private static List<Entry> readLitematic(CompoundTag root) throws IOException {
		CompoundTag regions = root.getCompound("Regions").orElseThrow(() -> new IOException("no regions"));
		List<Entry> out = new ArrayList<>();
		for (String regionName : regions.keySet()) {
			CompoundTag r = regions.getCompound(regionName).orElse(null);
			if (r == null) continue;
			CompoundTag pos = r.getCompound("Position").orElse(new CompoundTag());
			CompoundTag size = r.getCompound("Size").orElse(new CompoundTag());
			int px = pos.getIntOr("x", 0), py = pos.getIntOr("y", 0), pz = pos.getIntOr("z", 0);
			int sx = size.getIntOr("x", 0), sy = size.getIntOr("y", 0), sz = size.getIntOr("z", 0);
			int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
			checkVolume((long) ax * ay * az);
			// The region's lowest corner (a negative size grows the other way).
			int minX = px + (sx < 0 ? sx + 1 : 0), minY = py + (sy < 0 ? sy + 1 : 0), minZ = pz + (sz < 0 ? sz + 1 : 0);
			ListTag paletteTag = r.getList("BlockStatePalette").orElseThrow(() -> new IOException("no palette"));
			BlockState[] palette = new BlockState[paletteTag.size()];
			for (int i = 0; i < palette.length; i++) palette[i] = stateFromCompound(paletteTag.getCompoundOrEmpty(i));
			long[] arr = r.getLongArray("BlockStates").orElseThrow(() -> new IOException("no block states"));
			int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.length - 1)));
			long mask = (1L << bits) - 1;
			int volume = ax * ay * az;
			for (int i = 0; i < volume; i++) {
				long start = (long) i * bits;
				int startArr = (int) (start >> 6);
				int endArr = (int) (((long) (i + 1) * bits - 1) >> 6);
				int startBit = (int) (start & 63);
				if (endArr >= arr.length) break;
				long value = startArr == endArr ? (arr[startArr] >>> startBit) & mask
						: ((arr[startArr] >>> startBit) | (arr[endArr] << (64 - startBit))) & mask;
				if (value >= palette.length) continue;
				BlockState st = palette[(int) value];
				if (st == null || st.isAir()) continue;
				add(out, minX + i % ax, minY + i / (ax * az), minZ + (i / ax) % az, st);
			}
		}
		return out;
	}

	/** Vanilla structure block file (.nbt). */
	private static List<Entry> readStructure(CompoundTag root) throws IOException {
		ListTag paletteTag = root.getList("palette").orElse(null);
		if (paletteTag == null) {
			ListTag palettes = root.getList("palettes").orElseThrow(() -> new IOException("no palette"));
			paletteTag = palettes.size() > 0 ? palettes.getList(0).orElse(new ListTag()) : new ListTag();
		}
		BlockState[] palette = new BlockState[paletteTag.size()];
		for (int i = 0; i < palette.length; i++) palette[i] = stateFromCompound(paletteTag.getCompoundOrEmpty(i));
		ListTag blocks = root.getList("blocks").orElseThrow(() -> new IOException("no blocks"));
		List<Entry> out = new ArrayList<>();
		for (int i = 0; i < blocks.size(); i++) {
			CompoundTag b = blocks.getCompoundOrEmpty(i);
			int state = b.getIntOr("state", -1);
			ListTag pos = b.getList("pos").orElse(null);
			if (state < 0 || state >= palette.length || pos == null || pos.size() < 3) continue;
			BlockState st = palette[state];
			if (st == null || st.isAir() || st.getBlock() == net.minecraft.world.level.block.Blocks.STRUCTURE_VOID) continue;
			add(out, pos.getIntOr(0, 0), pos.getIntOr(1, 0), pos.getIntOr(2, 0), st);
		}
		return out;
	}

	private static void add(List<Entry> out, int x, int y, int z, BlockState st) throws IOException {
		if (out.size() >= MAX_BLOCKS) throw new IOException("it's too big (more than " + MAX_BLOCKS + " blocks)");
		out.add(new Entry(x, y, z, st));
	}

	private static void checkVolume(long v) throws IOException {
		if (v > MAX_VOLUME) throw new IOException("it's too big");
	}

	private static BlockState stateFromCompound(CompoundTag t) {
		Map<String, String> props = new HashMap<>();
		t.getCompound("Properties").ifPresent(p -> {
			for (String k : p.keySet()) props.put(k, p.getStringOr(k, ""));
		});
		return state(t.getStringOr("Name", "minecraft:air"), props);
	}

	/** "minecraft:oak_stairs[facing=north,half=bottom]" */
	static BlockState parseState(String s) {
		int open = s.indexOf('[');
		Map<String, String> props = new HashMap<>();
		if (open >= 0 && s.endsWith("]")) {
			for (String kv : s.substring(open + 1, s.length() - 1).split(",")) {
				int eq = kv.indexOf('=');
				if (eq > 0) props.put(kv.substring(0, eq).strip(), kv.substring(eq + 1).strip());
			}
		}
		return state(open >= 0 ? s.substring(0, open) : s, props);
	}

	private static BlockState state(String name, Map<String, String> props) {
		Identifier id = Identifier.tryParse(name);
		if (id == null) return null;
		Block block = BuiltInRegistries.BLOCK.getValue(id); // unknown blocks come back as air and are skipped
		BlockState st = block.defaultBlockState();
		for (Map.Entry<String, String> e : props.entrySet()) {
			Property<?> p = block.getStateDefinition().getProperty(e.getKey());
			if (p != null) st = with(st, p, e.getValue());
		}
		return st;
	}

	private static <T extends Comparable<T>> BlockState with(BlockState s, Property<T> p, String value) {
		return p.getValue(value).map(v -> s.setValue(p, v)).orElse(s);
	}
}
