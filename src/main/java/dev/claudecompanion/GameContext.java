package dev.claudecompanion;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/** Turns what the client already knows into a short text description for Claude. */
public final class GameContext {
	private static final int CHAT_LINES = 8;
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

		List<Entity> near = level.getEntities(p, p.getBoundingBox().inflate(24), e -> e.getId() >= 0 && e.isAlive());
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

		Inventory inv = p.getInventory();
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (int i = 0; i < inv.getContainerSize(); i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty()) counts.merge(s.getHoverName().getString(), s.getCount(), Integer::sum);
		}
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
		if (!s.equals(e.getType().getDescription().getString())) s += " (" + e.getType().getDescription().getString() + ")";
		s += " " + Math.round(Math.sqrt(e.distanceToSqr(p))) + "m away";
		if (e instanceof LivingEntity le) s += ", " + round(le.getHealth()) + " hp";
		return s;
	}

	private static String item(ItemStack s) {
		if (s.isEmpty()) return "nothing";
		return (s.getCount() > 1 ? s.getCount() + "x " : "") + s.getHoverName().getString();
	}

	private static String round(float f) {
		return f == Math.floor(f) ? Integer.toString((int) f) : String.format("%.1f", f);
	}
}
