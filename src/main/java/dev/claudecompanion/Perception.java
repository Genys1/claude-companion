package dev.claudecompanion;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Watches the game locally and turns changes into short events (mined 12 stone, took 6 damage from a zombie,
 * Steve came into view...). It keeps a rolling history that is added to the next question you ask Claude.
 * Nothing here talks to Claude by itself, and everything runs in a few cheap checks on the game thread:
 * health and the like every tick, the rest every half second to two seconds.
 */
public final class Perception {
	private static final int MAX_EVENTS = 60;
	/** Repeats of the same thing within this time are merged into one line ("Mined 12x Stone"). */
	private static final long MERGE_MS = 6_000;

	/** One thing that happened. Mutable only so repeats can be merged. */
	public static final class Event {
		public final String kind;
		final String key;
		public long time;
		public int count;
		public String text;
		/** For merged events: damage taken so far, or item counts so far. */
		float amount;
		final Map<String, Integer> items = new LinkedHashMap<>();

		Event(String kind, String key, String text) {
			this.kind = kind;
			this.key = key;
			this.text = text;
			this.time = System.currentTimeMillis();
			this.count = 1;
		}
	}

	private final Deque<Event> events = new ArrayDeque<>();
	private long ticks;

	// Last known state, to spot changes.
	private float health = -1;
	private int food = -1;
	private boolean dead;
	private String dimension;
	private Boolean raining;
	private Boolean thundering;
	private Boolean night;
	private Map<String, Integer> inventory;
	private String containerTitle;
	private Map<String, Integer> containerStart;
	private Set<String> playersInView = new HashSet<>();
	private Set<String> enemiesNear = new HashSet<>();
	private int tabCount = -1;
	private String actionBar = "";

	// ---------------------------------------------------------------- recording

	private synchronized Event add(String kind, String key, String text) {
		if (key != null) {
			// Merge with the same thing among the last few events (mining dirt and sand in turns stays two lines), newest goes last.
			long now = System.currentTimeMillis();
			int looked = 0;
			for (var it = events.descendingIterator(); it.hasNext() && looked++ < 6; ) {
				Event e = it.next();
				if (key.equals(e.key) && now - e.time < MERGE_MS) {
					it.remove();
					e.count++;
					e.time = now;
					events.addLast(e);
					return e;
				}
			}
		}
		Event e = new Event(kind, key, text);
		events.addLast(e);
		while (events.size() > MAX_EVENTS) events.removeFirst();
		return e;
	}

	public synchronized List<Event> recent(int n) {
		List<Event> all = new ArrayList<>(events);
		return all.subList(Math.max(0, all.size() - n), all.size());
	}

	public synchronized void clear() {
		events.clear();
	}

	// ---------------------------------------------------------------- hooks from Fabric events

	/** A block you broke (Fabric's client block-break event). */
	public void onBlockBroken(BlockState state) {
		String name = state.getBlock().getName().getString();
		Event e = add("mining", "mine:" + name, "");
		e.text = "Mined " + (e.count > 1 ? e.count + "x " : "") + name;
	}

	/** A message from the server that isn't player chat (announcements, command replies, death messages). */
	public void onServerMessage(Component message, boolean overlay) {
		String text = message.getString().strip();
		if (text.isEmpty()) return;
		if (overlay) {
			actionBar = text.length() > 120 ? text.substring(0, 120) : text; // the action bar changes all the time: state, not events
			return;
		}
		if (text.length() > 160) text = text.substring(0, 160) + "...";
		Event e = add("server", "server:" + text, "");
		e.text = "Server: " + text + (e.count > 1 ? " (x" + e.count + ")" : "");
	}

	// ---------------------------------------------------------------- every tick

	public void tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			if (dimension != null) add("world", null, "Left the world");
			reset();
			return;
		}
		ticks++;
		checkHealth(p);
		checkLife(p);
		checkDimension(mc);
		if (ticks % 10 == 0) {
			checkInventoryAndContainers(mc, p);
			checkWeatherAndTime(mc);
		}
		if (ticks % 20 == 0) checkSurroundings(mc, p);
		if (ticks % 40 == 0) checkTabList(mc);
	}

	private void reset() {
		health = -1;
		food = -1;
		dead = false;
		dimension = null;
		raining = thundering = night = null;
		inventory = null;
		containerTitle = null;
		containerStart = null;
		playersInView = new HashSet<>();
		enemiesNear = new HashSet<>();
		tabCount = -1;
		actionBar = "";
	}

	private void checkHealth(LocalPlayer p) {
		float h = p.getHealth();
		if (health >= 0 && !p.isDeadOrDying()) {
			if (h < health - 0.01f) {
				String from = damageSource(p);
				Event e = add("damage", "damage:" + from, "");
				e.amount += health - h;
				e.text = "Took " + round(e.amount) + " damage" + (from.isEmpty() ? "" : " from " + from)
						+ " (health " + round(h) + "/" + round(p.getMaxHealth()) + ")";
			} else if (h >= health + 4) {
				add("health", null, "Healed to " + round(h) + "/" + round(p.getMaxHealth()));
			}
		}
		health = h;
		int f = p.getFoodData().getFoodLevel();
		if (food >= 0) {
			if (f <= 6 && food > 6) add("hunger", null, "Hungry: food " + f + "/20, can't sprint");
			else if (f == 0 && food > 0) add("hunger", null, "Starving: food 0/20");
			else if (f >= food + 3) add("hunger", "ate", "Ate: food " + f + "/20");
		}
		food = f;
	}

	private static String round(float f) {
		return f == Math.floor(f) ? Integer.toString((int) f) : String.format(java.util.Locale.ROOT, "%.1f", f);
	}

	/** Who or what hurt you, if the server told us. */
	private static String damageSource(LocalPlayer p) {
		DamageSource s = p.getLastDamageSource();
		if (s == null) return "";
		Entity attacker = s.getEntity();
		if (attacker != null && attacker != p) return attacker.getName().getString();
		return s.type().msgId().replace('_', ' ').replace(".", " ");
	}

	private void checkLife(LocalPlayer p) {
		boolean d = p.isDeadOrDying();
		if (d && !dead) {
			BlockPos at = p.blockPosition();
			add("death", null, "Died at " + at.getX() + " " + at.getY() + " " + at.getZ());
		} else if (!d && dead) {
			BlockPos at = p.blockPosition();
			add("respawn", null, "Respawned at " + at.getX() + " " + at.getY() + " " + at.getZ());
		}
		dead = d;
	}

	private void checkDimension(Minecraft mc) {
		String dim = mc.level.dimension().identifier().getPath();
		if (dimension == null) add("world", null, "Joined " + (mc.isLocalServer() ? "a singleplayer world" : "a server") + " in " + dim);
		else if (!dim.equals(dimension)) add("dimension", null, "Went from " + dimension + " to " + dim);
		dimension = dim;
	}

	/** Item counts by name. */
	private static Map<String, Integer> counts(LocalPlayer p) {
		Map<String, Integer> out = new HashMap<>();
		Inventory inv = p.getInventory();
		for (int i = 0; i < inv.getContainerSize(); i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty()) out.merge(s.getHoverName().getString(), s.getCount(), Integer::sum);
		}
		return out;
	}

	private static String diff(Map<String, Integer> before, Map<String, Integer> after, boolean gains) {
		List<String> parts = new ArrayList<>();
		Set<String> keys = new HashSet<>(before.keySet());
		keys.addAll(after.keySet());
		for (String k : keys) {
			int d = after.getOrDefault(k, 0) - before.getOrDefault(k, 0);
			if (gains ? d > 0 : d < 0) parts.add(Math.abs(d) + "x " + k);
		}
		parts.sort(null);
		if (parts.size() > 8) {
			int more = parts.size() - 8;
			parts = new ArrayList<>(parts.subList(0, 8));
			parts.add(more + " more");
		}
		return String.join(", ", parts);
	}

	private void checkInventoryAndContainers(Minecraft mc, LocalPlayer p) {
		Map<String, Integer> now = counts(p);
		String title = mc.gui.screen() instanceof AbstractContainerScreen<?> s ? s.getTitle().getString() : null;
		if (title != null && title.isBlank()) title = "a menu";
		boolean playerInventory = mc.gui.screen() instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen;

		if (!java.util.Objects.equals(title, containerTitle)) {
			if (containerTitle != null && containerStart != null) {
				String took = diff(containerStart, now, true), put = diff(containerStart, now, false);
				String what = (took.isEmpty() ? "" : "took " + took) + (!took.isEmpty() && !put.isEmpty() ? "; " : "") + (put.isEmpty() ? "" : "put in " + put);
				add("container", null, "Closed " + containerTitle + (what.isEmpty() ? "" : ": " + what));
			}
			if (title != null && !playerInventory) add("container", null, "Opened " + title);
			containerTitle = playerInventory ? null : title;
			containerStart = containerTitle == null ? null : now;
			inventory = now;
			return;
		}
		if (containerTitle == null && inventory != null) {
			Map<String, Integer> got = delta(inventory, now, true), lost = delta(inventory, now, false);
			if (!got.isEmpty()) {
				Event e = add("pickup", "pickup", "");
				got.forEach((k, v) -> e.items.merge(k, v, Integer::sum));
				e.text = "Got " + list(e.items);
			}
			if (!lost.isEmpty()) {
				Event e = add("items", "used", "");
				lost.forEach((k, v) -> e.items.merge(k, v, Integer::sum));
				e.text = "Used or dropped " + list(e.items);
			}
		}
		if (containerTitle == null) inventory = now;
	}

	/** Items that went up (gains) or down, with how many. */
	private static Map<String, Integer> delta(Map<String, Integer> before, Map<String, Integer> after, boolean gains) {
		Map<String, Integer> out = new LinkedHashMap<>();
		Set<String> keys = new HashSet<>(before.keySet());
		keys.addAll(after.keySet());
		for (String k : keys) {
			int d = after.getOrDefault(k, 0) - before.getOrDefault(k, 0);
			if (gains ? d > 0 : d < 0) out.put(k, Math.abs(d));
		}
		return out;
	}

	private static String list(Map<String, Integer> items) {
		List<String> parts = new ArrayList<>();
		items.forEach((k, v) -> parts.add(v + "x " + k));
		if (parts.size() > 8) return String.join(", ", parts.subList(0, 8)) + " and " + (parts.size() - 8) + " more";
		return String.join(", ", parts);
	}

	private void checkWeatherAndTime(Minecraft mc) {
		boolean rain = mc.level.isRaining(), thunder = mc.level.isThundering();
		if (raining != null && rain != raining && !thunder) add("weather", null, rain ? "It started raining" : "The rain stopped");
		if (thundering != null && thunder != thundering) add("weather", null, thunder ? "A thunderstorm started" : "The thunderstorm ended");
		raining = rain;
		thundering = thunder;
		long t = Math.floorMod(mc.level.getOverworldClockTime(), 24000L);
		boolean n = t >= 13000 && t < 23000;
		if (night != null && n != night && mc.level.dimensionType().hasSkyLight()) add("time", null, n ? "Night fell (mobs spawn)" : "The sun came up");
		night = n;
	}

	/** Players you can actually see (line of sight, not invisible) and hostile mobs close by. */
	private void checkSurroundings(Minecraft mc, LocalPlayer p) {
		Set<String> players = new HashSet<>();
		Set<String> enemies = new HashSet<>();
		Map<String, Integer> dist = new HashMap<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(48), e -> e.getId() >= 0 && e.isAlive() && !e.isInvisible())) {
			double d = Math.sqrt(e.distanceToSqr(p));
			if (e instanceof Player other) {
				if (!p.hasLineOfSight(other)) continue;
				String name = other.getName().getString();
				players.add(name);
				dist.put(name, (int) Math.round(d));
			} else if (e instanceof Enemy && d <= 16 && p.hasLineOfSight(e)) {
				enemies.add(e.getType().getDescription().getString());
			}
		}
		for (String name : players) if (!playersInView.contains(name)) add("player", null, name + " came into view (" + dist.get(name) + "m)");
		for (String name : playersInView) if (!players.contains(name)) add("player", "gone:" + name, name + " is out of view");
		for (String type : enemies) if (!enemiesNear.contains(type)) add("danger", "enemy:" + type, type + " close by (within 16 blocks)");
		playersInView = players;
		enemiesNear = enemies;
	}

	private void checkTabList(Minecraft mc) {
		if (mc.getConnection() == null || mc.isLocalServer()) return;
		int n = mc.getConnection().getListedOnlinePlayers().size();
		if (tabCount >= 0 && Math.abs(n - tabCount) >= Math.max(5, tabCount / 10)) add("server", null, "Players online (tab list): " + tabCount + " -> " + n);
		if (tabCount < 0 || Math.abs(n - tabCount) >= Math.max(5, tabCount / 10)) tabCount = n;
	}

	// ---------------------------------------------------------------- for Claude and the debug screen

	/** "3s ago", "2m ago" */
	private static String ago(long time) {
		long s = (System.currentTimeMillis() - time) / 1000;
		if (s < 60) return s + "s ago";
		if (s < 3600) return s / 60 + "m ago";
		return s / 3600 + "h ago";
	}

	/** The latest events, oldest first, for the prompt. */
	public String describeEvents(int n) {
		List<Event> list = recent(n);
		if (list.isEmpty()) return "(nothing yet)\n";
		StringBuilder b = new StringBuilder();
		for (Event e : list) b.append("- ").append(ago(e.time)).append(": ").append(e.text).append('\n');
		return b.toString();
	}

	/** Tab list: player count, header/footer text and some names. */
	public String describeTabList(Minecraft mc) {
		if (mc.getConnection() == null || mc.isLocalServer()) return null;
		Collection<PlayerInfo> listed = mc.getConnection().getListedOnlinePlayers();
		StringBuilder b = new StringBuilder();
		b.append("Players in tab list: ").append(listed.size()).append('\n');
		String header = tabText(mc, "header"), footer = tabText(mc, "footer");
		if (!header.isEmpty()) b.append("Header: ").append(header).append('\n');
		if (!footer.isEmpty()) b.append("Footer: ").append(footer).append('\n');
		List<String> names = new ArrayList<>();
		PlayerTabOverlay tab = mc.gui.hud.getTabList();
		for (PlayerInfo info : listed) {
			if (names.size() >= 30) break;
			names.add(tab.getNameForDisplay(info).getString().strip());
		}
		if (!names.isEmpty()) b.append("Some names: ").append(String.join(", ", names)).append(listed.size() > 30 ? ", ..." : "").append('\n');
		if (!actionBar.isEmpty()) b.append("Action bar: ").append(actionBar).append('\n');
		return b.toString();
	}

	/** The tab list's header or footer. Minecraft keeps them private, so read them by type. */
	private static String tabText(Minecraft mc, String which) {
		try {
			PlayerTabOverlay tab = mc.gui.hud.getTabList();
			List<java.lang.reflect.Field> comps = new ArrayList<>();
			for (java.lang.reflect.Field f : PlayerTabOverlay.class.getDeclaredFields()) {
				if (Component.class.isAssignableFrom(f.getType()) && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) comps.add(f);
			}
			// In the source they're declared header then footer.
			java.lang.reflect.Field f = null;
			for (java.lang.reflect.Field c : comps) if (c.getName().equalsIgnoreCase(which)) f = c;
			if (f == null && comps.size() == 2) f = comps.get(which.equals("header") ? 0 : 1);
			if (f == null) return "";
			f.setAccessible(true);
			Object v = f.get(tab);
			if (v == null) return "";
			String s = ((Component) v).getString().replaceAll("\\s*\\n\\s*", " | ").strip();
			return s.length() > 300 ? s.substring(0, 300) + "..." : s;
		} catch (Exception e) {
			return "";
		}
	}

	/** Small state lines that GameContext doesn't already give, for the debug screen. */
	public List<String> stateLines() {
		List<String> out = new ArrayList<>();
		out.add("Players in view: " + (playersInView.isEmpty() ? "none" : String.join(", ", playersInView)));
		out.add("Hostile mobs within 16: " + (enemiesNear.isEmpty() ? "none" : String.join(", ", enemiesNear)));
		out.add("Open container: " + (containerTitle == null ? "none" : containerTitle));
		out.add("Action bar: " + (actionBar.isEmpty() ? "-" : actionBar));
		synchronized (this) {
			out.add("Events stored: " + events.size() + "/" + MAX_EVENTS + ", ticks watched: " + ticks);
		}
		return out;
	}
}
