package dev.claudecompanion;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/** Turns what the client already knows into a short text description for Claude. */
public final class GameContext {
	private static final int CHAT_LINES = 20;
	/** What was in the ender chest the last time it was opened (null if never this session). */
	private static volatile String enderChest;
	private final Deque<String> recentChat = new ArrayDeque<>();

	public synchronized void addChatLine(String line) {
		String s = line.strip();
		if (s.isEmpty()) return;
		if (s.length() > 200) s = s.substring(0, 200) + "...";
		recentChat.addLast(s);
		while (recentChat.size() > CHAT_LINES) recentChat.removeFirst();
	}

	public synchronized List<String> recentChat() {
		return new ArrayList<>(recentChat);
	}

	/** Must be called on the client thread. */
	public static String describe(Minecraft mc) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		if (p == null || level == null) return "Not in a world right now (on the menu screen).";
		StringBuilder b = new StringBuilder();
		BlockPos pos = p.blockPosition();

		b.append("Where: ").append(mc.isLocalServer() ? "singleplayer world" : "multiplayer server");
		if (mc.getCurrentServer() != null && !mc.isLocalServer()) b.append(" (").append(mc.getCurrentServer().ip).append(')');
		b.append('\n');
		b.append("Dimension: ").append(level.dimension().identifier().getPath()).append('\n');
		b.append("Position: x=").append(pos.getX()).append(" y=").append(pos.getY()).append(" z=").append(pos.getZ())
				.append(", facing ").append(p.getDirection().getName()).append('\n');
		level.getBiome(pos).unwrapKey().ifPresent(k -> b.append("Biome: ").append(k.identifier().getPath()).append('\n'));

		long time = level.getOverworldClockTime() % 24000L;
		String part = time < 1000 ? "sunrise" : time < 12000 ? "day" : time < 13000 ? "sunset" : time < 23000 ? "night" : "sunrise";
		b.append("Time: ").append(part);
		if (level.isThundering()) b.append(", thunderstorm");
		else if (level.isRaining()) b.append(", raining");
		b.append('\n');

		b.append("Health: ").append(round(p.getHealth())).append('/').append(round(p.getMaxHealth()))
				.append(", food: ").append(p.getFoodData().getFoodLevel()).append("/20")
				.append(", armor: ").append(p.getArmorValue())
				.append(", XP level: ").append(p.experienceLevel).append('\n');
		b.append("Game mode: ").append(mc.gameMode != null ? mc.gameMode.getPlayerMode().getName() : "?").append('\n');
		b.append("Holding: ").append(item(p.getMainHandItem())).append(" (off hand: ").append(item(p.getOffhandItem())).append(")\n");

		HitResult hit = mc.hitResult;
		if (hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK) {
			BlockPos hp = bh.getBlockPos();
			b.append("Looking at block: ").append(level.getBlockState(hp).getBlock().getName().getString())
					.append(" at ").append(hp.getX()).append(' ').append(hp.getY()).append(' ').append(hp.getZ()).append('\n');
		} else if (hit instanceof EntityHitResult eh) {
			b.append("Looking at: ").append(entity(eh.getEntity(), p)).append('\n');
		} else {
			b.append("Looking at: nothing nearby (sky or far away)\n");
		}

		// Players only when you can actually see them (line of sight, not invisible): no info through walls.
		List<Entity> near = level.getEntities(p, p.getBoundingBox().inflate(24), e -> e.getId() >= 0 && e.isAlive() && !e.isInvisible()
				&& (!(e instanceof Player) || p.hasLineOfSight(e)));
		near.sort(Comparator.comparingDouble(e -> e.distanceToSqr(p)));
		if (!near.isEmpty()) {
			b.append("Nearby (closest first): ");
			int n = 0;
			for (Entity e : near) {
				if (n++ == 12) {
					b.append(", and ").append(near.size() - 12).append(" more");
					break;
				}
				if (n > 1) b.append(", ");
				b.append(entity(e, p));
			}
			b.append('\n');
		}

		b.append("Your gear:\n");
		for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND}) {
			b.append("  ").append(slot.getName()).append(": ").append(detailed(mc, p.getItemBySlot(slot))).append('\n');
		}

		if (!p.getActiveEffects().isEmpty()) {
			b.append("Effects: ");
			int n = 0;
			for (var e : p.getActiveEffects()) {
				if (n++ > 0) b.append(", ");
				b.append(e.getEffect().value().getDisplayName().getString());
				if (e.getAmplifier() > 0) b.append(' ').append(e.getAmplifier() + 1);
				b.append(e.isInfiniteDuration() ? " (infinite)" : " (" + (e.getDuration() / 20) + "s left)");
			}
			b.append('\n');
		}

		Inventory inv = p.getInventory();
		b.append("Hotbar: ");
		for (int i = 0; i < 9; i++) {
			if (i > 0) b.append(" | ");
			b.append(i + 1).append('=').append(item(inv.getItem(i)));
		}
		b.append('\n');
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (int i = 0; i < inv.getContainerSize(); i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty()) counts.merge(s.getHoverName().getString(), s.getCount(), Integer::sum);
		}
		List<String> special = new ArrayList<>();
		for (int i = 0; i < inv.getContainerSize() && special.size() < 25; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && (s.isEnchanted() || s.isDamageableItem())) special.add(detailed(mc, s));
		}
		if (!special.isEmpty()) b.append("Tools, weapons and enchanted items in inventory: ").append(String.join(" | ", special)).append('\n');
		b.append("Inventory: ");
		if (counts.isEmpty()) {
			b.append("empty");
		} else {
			int n = 0;
			for (Map.Entry<String, Integer> e : counts.entrySet()) {
				if (n++ > 0) b.append(", ");
				b.append(e.getValue()).append("x ").append(e.getKey());
			}
		}
		b.append('\n');
		return b.toString();
	}

	private static String entity(Entity e, LocalPlayer p) {
		String s = e.getName().getString();
		if (e instanceof Player other) {
			// Only what you can see on screen: armor and held items. No health, no hidden info.
			s += " (player) " + Math.round(Math.sqrt(e.distanceToSqr(p))) + "m away, wearing ";
			List<String> worn = new ArrayList<>();
			for (EquipmentSlot slot : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
				ItemStack a = other.getItemBySlot(slot);
				if (!a.isEmpty()) worn.add(a.getHoverName().getString() + (a.isEnchanted() ? " (enchanted)" : ""));
			}
			s += worn.isEmpty() ? "no armor" : String.join(", ", worn);
			s += ", holding " + item(other.getMainHandItem());
			return s;
		}
		if (!s.equals(e.getType().getDescription().getString())) s += " (" + e.getType().getDescription().getString() + ")";
		s += " " + Math.round(Math.sqrt(e.distanceToSqr(p))) + "m away";
		if (e instanceof LivingEntity le) s += ", " + round(le.getHealth()) + " hp";
		return s;
	}

	/** An item with its enchantments/lore and durability, for your own gear. */
	private static String detailed(Minecraft mc, ItemStack s) {
		if (s.isEmpty()) return "nothing";
		StringBuilder b = new StringBuilder(item(s));
		List<String> extra = tooltipExtras(mc, s, 6);
		if (!extra.isEmpty()) b.append(" [").append(String.join("; ", extra)).append(']');
		if (s.isDamageableItem() && s.getMaxDamage() > 0) {
			int left = s.getMaxDamage() - s.getDamageValue();
			b.append(", durability ").append(left).append('/').append(s.getMaxDamage());
		}
		return b.toString();
	}

	/** Tooltip lines after the name (enchantments, lore, prices in server menus). */
	private static List<String> tooltipExtras(Minecraft mc, ItemStack s, int max) {
		List<String> out = new ArrayList<>();
		try {
			List<Component> lines = Screen.getTooltipFromItem(mc, s);
			for (int i = 1; i < lines.size() && out.size() < max; i++) {
				String t = lines.get(i).getString().strip();
				if (!t.isEmpty()) out.add(t.length() > 80 ? t.substring(0, 80) + "..." : t);
			}
		} catch (Exception ignored) {
			// Some server items have odd data; the name alone is fine.
		}
		return out;
	}

	/** The scoreboard sidebar (DonutSMP shows money, shards, kills there), or null. */
	public static String describeSidebar(Minecraft mc) {
		if (mc.level == null) return null;
		var board = mc.level.getScoreboard();
		var objective = board.getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
		if (objective == null) return null;
		StringBuilder b = new StringBuilder(objective.getDisplayName().getString()).append('\n');
		List<net.minecraft.world.scores.PlayerScoreEntry> entries = new ArrayList<>(board.listPlayerScores(objective));
		entries.removeIf(net.minecraft.world.scores.PlayerScoreEntry::isHidden);
		entries.sort(Comparator.comparingInt(net.minecraft.world.scores.PlayerScoreEntry::value).reversed());
		int n = 0;
		for (var e : entries) {
			if (n++ >= 15) break;
			var team = board.getPlayersTeam(e.owner());
			String line = net.minecraft.world.scores.PlayerTeam.formatNameForTeam(team, e.ownerName()).getString().strip();
			if (!line.isEmpty()) b.append("  ").append(line).append('\n');
		}
		return b.toString();
	}

	/** Mods the player has installed (not libraries or Fabric API parts). */
	public static String describeMods() {
		List<String> names = new ArrayList<>();
		for (var mod : net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods()) {
			String id = mod.getMetadata().getId();
			if (mod.getContainingMod().isPresent() || id.equals("java") || id.equals("minecraft") || id.equals("fabricloader")
					|| id.startsWith("fabric-") || id.equals("mixinextras")) continue;
			names.add(mod.getMetadata().getName());
		}
		names.sort(String.CASE_INSENSITIVE_ORDER);
		return names.isEmpty() ? "none" : String.join(", ", names);
	}

	/** Names of the commands this server lets the player use. */
	@SuppressWarnings("unchecked")
	private static String commandsCache;
	private static Object commandsCacheBox;
	private static long commandsCacheAt;

	public static String describeCommands(Minecraft mc) {
		if (mc.getConnection() == null) return null;
		Object box = mc.getConnection().commandSuggestions();
		if (box == commandsCacheBox && System.currentTimeMillis() - commandsCacheAt < 60_000) return commandsCache;
		commandsCache = readCommands(mc);
		commandsCacheBox = box;
		commandsCacheAt = System.currentTimeMillis();
		return commandsCache;
	}

	@SuppressWarnings("unchecked")
	private static String readCommands(Minecraft mc) {
		try {
			Object box = mc.getConnection().commandSuggestions();
			java.lang.reflect.Field f = net.minecraft.commands.CommandBox.class.getDeclaredField("dispatcher");
			f.setAccessible(true);
			var dispatcher = (com.mojang.brigadier.CommandDispatcher<Object>) f.get(box);
			List<String> names = new ArrayList<>();
			for (var node : dispatcher.getRoot().getChildren()) {
				String name = node.getName();
				if (!name.contains(":")) names.add(name); // skip "plugin:command" duplicates
			}
			names.sort(null);
			if (names.size() > 200) names = names.subList(0, 200);
			return String.join(" ", names);
		} catch (Exception e) {
			return null;
		}
	}

	public static String enderChest() {
		return enderChest;
	}

	/** The open menu (auction house, shop, chest...) as text, or null if none is open. */
	public static String describeMenu(Minecraft mc) {
		if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen) || mc.player == null) return null;
		StringBuilder b = new StringBuilder();
		b.append("Menu title: ").append(screen.getTitle().getString()).append('\n');
		int listed = 0;
		for (Slot slot : screen.getMenu().slots) {
			if (slot.container == mc.player.getInventory() || !slot.hasItem()) continue;
			if (b.length() > 7000) {
				b.append("(more items not listed)\n");
				break;
			}
			ItemStack s = slot.getItem();
			String name = s.getHoverName().getString();
			if (name.isBlank() || s.getItem().getDescriptionId().contains("glass_pane") && tooltipExtras(mc, s, 1).isEmpty()) continue; // filler panes
			b.append("  slot ").append(slot.index).append(": ").append(item(s));
			List<String> extra = tooltipExtras(mc, s, 8);
			if (!extra.isEmpty()) b.append(" [").append(String.join("; ", extra)).append(']');
			b.append('\n');
			listed++;
		}
		if (listed == 0) b.append("  (empty)\n");
		if (screen.getTitle().getString().toLowerCase(java.util.Locale.ROOT).contains("ender chest")) enderChest = b.toString();
		return b.toString();
	}

	private static String item(ItemStack s) {
		if (s.isEmpty()) return "nothing";
		return (s.getCount() > 1 ? s.getCount() + "x " : "") + s.getHoverName().getString();
	}

	private static String round(float f) {
		return f == Math.floor(f) ? Integer.toString((int) f) : String.format("%.1f", f);
	}
}
