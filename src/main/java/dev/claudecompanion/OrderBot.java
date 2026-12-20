package dev.claudecompanion;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.AnvilScreen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Places buy orders in the server's /orders menu after the player confirmed them (price and total shown first).
 * Steps: stop the player, open /orders, click the chest, click an empty slot, then pick the item and fill in the
 * amount and the price (sign, anvil or buttons) and press the confirm button, but only if the amount and the price
 * on the screen match what the player confirmed. Anything it doesn't recognise stops it and leaves the menu open
 * for the player. Every screen it sees is written to claude-companion/order-log.txt.
 */
final class OrderBot {
	record Order(String itemId, String name, int amount, double price) {
		double total() {
			return amount * price;
		}
	}

	private static final Pattern CONFIRM = Pattern.compile("(?i)confirm|create|place order|submit|\\bdone\\b|accept|finish|\\byes\\b|^\\s*order\\s*$");
	private static final Pattern AMOUNT = Pattern.compile("(?i)amount|how many|quantity|\\bcount\\b|\\bqty\\b");
	private static final Pattern PRICE = Pattern.compile("(?i)price|cost|per item|\\beach\\b|\\$");
	private static final Pattern SEARCH = Pattern.compile("(?i)search|select item|choose item|pick item|find item|set item|\\bitem\\b");
	/** Buttons the bot never presses. */
	private static final Pattern NEVER = Pattern.compile("(?i)cancel|back|close|exit|remove|delete|collect|refund|\\bsell|\\bfill|claim|previous|\\bprev\\b|\\bno\\b");
	private static final Pattern NEW_ORDER = Pattern.compile("(?i)new order|create (a )?(new )?order|click to create");
	private static final Pattern NUMBER = Pattern.compile("(\\d[\\d,]*(?:\\.\\d+)?)\\s*([kKmMbB])?");

	private final Supplier<String> ordersCommand;
	private final Consumer<Component> chat;
	private final Path log;

	private final ArrayDeque<Order> queue = new ArrayDeque<>();
	private final List<String> placed = new ArrayList<>();
	private Order order;
	/** 0 stopping you, 1 waiting for the screen to change, 2 letting it settle, 3 pause between orders. */
	private int phase;
	private int ticks;
	private String lastSig;
	private int steps;
	private boolean chest, empty, item, amount, price, confirmed, searchPending, anvilPending;
	private int confirmClicks;
	private int gapTicks;
	private int searches;
	/** What the last clicked button asked for: "item", "amount" or "price". */
	private String asked;
	private String lastAction = "";

	OrderBot(Supplier<String> ordersCommand, Consumer<Component> chat, Path log) {
		this.ordersCommand = ordersCommand;
		this.chat = chat;
		this.log = log;
	}

	boolean busy() {
		return order != null;
	}

	void start(Minecraft mc, List<Order> orders) {
		queue.clear();
		queue.addAll(orders);
		placed.clear();
		try {
			Files.createDirectories(log.getParent());
			Files.writeString(log, "Claude Companion order log\n", StandardCharsets.UTF_8);
		} catch (Exception ignored) {
		}
		next(mc);
	}

	void cancel(Minecraft mc, String why) {
		if (order == null) return;
		note("STOPPED: " + why);
		order = null;
		queue.clear();
		if (why != null) chat.accept(ClaudeCompanionClient.sayLine(why));
	}

	private void next(Minecraft mc) {
		order = queue.pollFirst();
		if (order == null) {
			if (!placed.isEmpty()) chat.accept(ClaudeCompanionClient.sayLine("Done: " + String.join(", ", placed) + ". Check them in /orders."));
			return;
		}
		phase = 0;
		ticks = 0;
		steps = 0;
		chest = empty = item = amount = price = confirmed = searchPending = anvilPending = false;
		confirmClicks = 0;
		searches = 0;
		asked = null;
		note("=== Order " + order);
	}

	void tick(Minecraft mc) {
		if (order == null) return;
		if (mc.player == null || mc.getConnection() == null || mc.gameMode == null) {
			order = null;
			queue.clear();
			return;
		}
		Screen screen = mc.gui.screen();
		switch (phase) {
			case 0 -> {
				if (screen == null) mc.gui.setScreen(new HoldScreen("Stopping you to place an order...", () -> cancel(mc, "Order cancelled.")));
				if (!ClaudeCompanionClient.stopPlayer(mc, ++ticks)) return;
				String cmd = ordersCommand.get().replace("{item}", "").strip();
				if (cmd.startsWith("/")) cmd = cmd.substring(1);
				if (cmd.isEmpty()) cmd = "orders";
				chat.accept(ClaudeCompanionClient.sayLine("Ordering " + order.amount() + " " + order.name() + " at " + money(order.price()) + " each..."));
				note("Sent /" + cmd);
				lastAction = "opening /" + cmd;
				mc.getConnection().sendCommand(cmd);
				waitForChange(mc);
			}
			case 1 -> {
				String sig = signature(mc);
				if (!sig.equals(lastSig)) {
					lastSig = sig;
					phase = 2;
					ticks = 0;
				} else if (++ticks > (confirmed ? 30 : 100)) {
					if (confirmed) finishOrder(mc);
					else stop(mc, "nothing happened after " + lastAction);
				}
			}
			case 2 -> {
				String sig = signature(mc);
				if (!sig.equals(lastSig)) {
					lastSig = sig;
					ticks = 0;
					return;
				}
				// Between server screens (a dialog closes, then the next one opens) there's a short gap: wait it out.
				boolean between = screen == null || screen instanceof HoldScreen
						|| screen instanceof net.minecraft.client.gui.screens.dialog.WaitingForResponseScreen;
				if (between && !confirmed) {
					if (++gapTicks > 100) stop(mc, "the menu closed after " + lastAction + " and nothing new opened");
					return;
				}
				gapTicks = 0;
				if (++ticks >= 8) act(mc);
			}
			case 3 -> {
				if (++ticks >= 20) next(mc);
			}
			default -> { }
		}
	}

	private void waitForChange(Minecraft mc) {
		gapTicks = 0;
		lastSig = signature(mc);
		phase = 1;
		ticks = 0;
	}

	private void act(Minecraft mc) {
		Screen screen = mc.gui.screen();
		note(describe(mc, screen));
		if (++steps > 20) {
			stop(mc, "it took too many steps");
			return;
		}
		if (confirmed) {
			// Some servers ask twice (e.g. a review screen after the form): confirm once more if the numbers still match.
			if (confirmClicks < 2 && screen instanceof AbstractContainerScreen<?> menu) {
				List<Slot> own = new ArrayList<>();
				for (Slot sl : menu.getMenu().slots) if (sl.container != mc.player.getInventory()) own.add(sl);
				Slot again = button(own, CONFIRM);
				if (again != null && check(mc, menu, own) == null) {
					confirmClicks++;
					click(mc, menu, again.index, "confirm (" + name(again.getItem()) + ")");
					return;
				}
			} else if (confirmClicks < 2 && screen instanceof net.minecraft.client.gui.screens.dialog.DialogScreen<?> dialog) {
				var again = dialogButton(dialog, CONFIRM);
				if (again != null && checkText(dialogText(dialog)) == null) {
					confirmClicks++;
					press(mc, again, "confirm (" + again.getMessage().getString() + ")");
					return;
				}
			}
			finishOrder(mc);
			return;
		}
		if (screen == null || screen instanceof HoldScreen) {
			stop(mc, "the menu closed after " + lastAction);
			return;
		}
		if (screen instanceof net.minecraft.client.gui.screens.dialog.DialogScreen<?> dialog) {
			dialogStep(mc, dialog);
		} else if (screen instanceof AbstractSignEditScreen sign) {
			typeOnSign(mc, sign);
		} else if (screen instanceof AnvilScreen anvil) {
			typeInAnvil(mc, anvil);
		} else if (screen instanceof AbstractContainerScreen<?> menu) {
			menuStep(mc, menu);
		} else {
			stop(mc, "a screen I don't know opened (" + screen.getClass().getSimpleName() + ")");
		}
	}

	// ------------------------------------------------------------------ menus

	private void menuStep(Minecraft mc, AbstractContainerScreen<?> menu) {
		List<Slot> own = new ArrayList<>();
		for (Slot s : menu.getMenu().slots) if (s.container != mc.player.getInventory()) own.add(s);

		if (anvilPending && menu instanceof AnvilScreen) {
			anvilPending = false;
			click(mc, menu, AnvilMenu.RESULT_SLOT, "the anvil result");
			return;
		}
		if (!chest) {
			for (Slot s : own) {
				if (s.hasItem() && s.getItem().is(Items.CHEST) && !NEVER.matcher(name(s.getItem())).find()) {
					chest = true;
					click(mc, menu, s.index, "the chest (" + name(s.getItem()) + ")");
					return;
				}
			}
			stop(mc, "I couldn't find the chest in /orders");
			return;
		}
		if (!empty) {
			// DonutSMP: the "empty" spots are gray panes named "New Order" ("Click to create new order").
			for (Slot s : own) {
				if (s.hasItem() && NEW_ORDER.matcher(name(s.getItem()) + " " + lore(mc, s.getItem())).find()) {
					empty = true;
					click(mc, menu, s.index, "New Order");
					return;
				}
			}
			for (Slot s : own) {
				if (!s.hasItem()) {
					empty = true;
					click(mc, menu, s.index, "an empty slot");
					return;
				}
			}
			stop(mc, "there's no empty slot (you may have the most orders allowed)");
			return;
		}
		Item target = targetItem();
		if (!item) {
			// The item to order: in the menu (an item picker or search results), else in your inventory.
			for (Slot s : own) {
				if (isTarget(s.getItem(), target)) {
					item = true;
					click(mc, menu, s.index, "the " + order.name() + " in the menu");
					return;
				}
			}
			if (!searchPending) {
				Slot search = button(own, SEARCH);
				if (search != null) {
					searchPending = true;
					asked = "item";
					click(mc, menu, search.index, "the search button (" + name(search.getItem()) + ")");
					return;
				}
			}
			for (Slot s : menu.getMenu().slots) {
				if (s.container == mc.player.getInventory() && isTarget(s.getItem(), target)) {
					item = true;
					click(mc, menu, s.index, "the " + order.name() + " in your inventory");
					return;
				}
			}
			// Some menus show the chosen item already; if the screen has amount/price/confirm buttons, go on.
			if (button(own, AMOUNT) == null && button(own, PRICE) == null && button(own, CONFIRM) == null) {
				stop(mc, "I couldn't find how to pick " + order.name());
				return;
			}
			item = true;
		}
		if (!amount) {
			Slot b = button(own, AMOUNT);
			if (b != null) {
				asked = "amount";
				click(mc, menu, b.index, "the amount button (" + name(b.getItem()) + ")");
				return;
			}
		}
		if (!price) {
			Slot b = button(own, PRICE);
			if (b != null && !CONFIRM.matcher(name(b.getItem())).find()) {
				asked = "price";
				click(mc, menu, b.index, "the price button (" + name(b.getItem()) + ")");
				return;
			}
		}
		Slot confirm = button(own, CONFIRM);
		if (confirm == null) {
			stop(mc, "I couldn't find a confirm button");
			return;
		}
		String problem = check(mc, menu, own);
		if (problem != null) {
			stop(mc, problem + ", so I didn't confirm. Check the numbers and confirm it yourself, or press Esc");
			return;
		}
		confirmed = true;
		confirmClicks = 1;
		click(mc, menu, confirm.index, "confirm (" + name(confirm.getItem()) + ")");
	}

	/** Before confirming: the screen must show the amount, and the price each or the total. Null when it does. */
	private String check(Minecraft mc, AbstractContainerScreen<?> menu, List<Slot> own) {
		StringBuilder text = new StringBuilder(menu.getTitle().getString()).append('\n');
		for (Slot s : own) {
			if (!s.hasItem()) continue;
			try {
				for (Component c : Screen.getTooltipFromItem(mc, s.getItem())) text.append(c.getString()).append('\n');
			} catch (Exception e) {
				text.append(name(s.getItem())).append('\n');
			}
		}
		return checkText(text.toString());
	}

	/** The amount, and the price each or the total, must appear in this text. Null when they do. */
	private String checkText(String text) {
		// Each number with how far off its display may be: "2.2K" can mean 2,150 to 2,250.
		List<double[]> numbers = new ArrayList<>();
		Matcher m = NUMBER.matcher(text);
		while (m.find()) {
			try {
				String digits = m.group(1).replace(",", "");
				double v = Double.parseDouble(digits);
				String suffix = m.group(2) == null ? "" : m.group(2).toLowerCase(Locale.ROOT);
				double mult = switch (suffix) { case "k" -> 1e3; case "m" -> 1e6; case "b" -> 1e9; default -> 1; };
				int decimals = digits.contains(".") ? digits.length() - digits.indexOf('.') - 1 : 0;
				double tolerance = mult == 1 ? 0.005 : 0.5 * Math.pow(10, -decimals) * mult;
				numbers.add(new double[] {v * mult, tolerance});
			} catch (NumberFormatException ignored) {
			}
		}
		boolean hasAmount = numbers.stream().anyMatch(n -> Math.abs(n[0] - order.amount()) <= Math.max(0.5, n[1]));
		boolean hasPrice = numbers.stream().anyMatch(n -> near(n, order.price()) || near(n, order.total()));
		if (!hasAmount) return "the screen doesn't show the amount " + order.amount();
		if (!hasPrice) return "the screen doesn't show the price " + money(order.price()) + " each (" + money(order.total()) + " total)";
		return null;
	}

	private static boolean near(double[] shown, double want) {
		return want > 0 && Math.abs(shown[0] - want) <= Math.max(shown[1], Math.max(0.01, want * 0.01));
	}

	private Slot button(List<Slot> own, Pattern p) {
		for (Slot s : own) {
			if (!s.hasItem()) continue;
			String n = name(s.getItem());
			if (p.matcher(n).find() && !NEVER.matcher(n).find()) return s;
		}
		return null;
	}

	private void click(Minecraft mc, AbstractContainerScreen<?> menu, int slot, String what) {
		lastAction = "clicking " + what;
		note("Click slot " + slot + ": " + what);
		mc.gameMode.handleContainerInput(menu.getMenu().containerId, slot, 0, ContainerInput.PICKUP, mc.player);
		waitForChange(mc);
	}

	// ------------------------------------------------------------------ dialogs (the newer server forms)

	/**
	 * DonutSMP's "Choose Item" is a dialog: a Search box, a Search button and a button per item. Type the item's
	 * name, press Search, then press the button with exactly that name. Amount and price boxes are filled the same
	 * way; the confirm button is only pressed once both are typed and showing.
	 */
	private void dialogStep(Minecraft mc, net.minecraft.client.gui.screens.dialog.DialogScreen<?> dialog) {
		List<EditBox> boxes = new ArrayList<>();
		List<net.minecraft.client.gui.components.AbstractButton> buttons = new ArrayList<>();
		collect(dialog.children(), boxes, buttons);

		if (!item) {
			// Results: the button named exactly like the item (then one that starts with it).
			// Result buttons show the item's icon in their text, so compare only the words ("Powered Rail", not "Rail").
			net.minecraft.client.gui.components.AbstractButton pick = null;
			String want = words(order.name());
			String id = words(order.itemId().replace("minecraft:", ""));
			for (var b : buttons) {
				String n = words(textOnly(b.getMessage()));
				if (n.equals(want) || n.equals(id + " " + want) || n.equals("minecraft " + id + " " + want) || (!id.isEmpty() && n.equals(id))) {
					pick = b;
					break;
				}
			}
			if (pick != null) {
				item = true;
				press(mc, pick, "the " + pick.getMessage().getString() + " button");
				return;
			}
			if (searches >= 2) {
				stop(mc, "I searched for " + order.name() + " but couldn't tell which result button is it");
				return;
			}
			if (boxes.isEmpty()) {
				stop(mc, "I couldn't find " + order.name() + " or a search box here");
				return;
			}
			EditBox box = boxes.get(0);
			for (EditBox b : boxes) if (SEARCH.matcher(b.getMessage().getString()).find()) box = b;
			box.setValue(order.name());
			note("Typed " + order.name() + " in \"" + box.getMessage().getString() + "\"");
			var search = dialogButton(dialog, Pattern.compile("(?i)^\\W*search\\W*$"));
			if (search == null) search = dialogButton(dialog, Pattern.compile("(?i)search"));
			if (search == null) {
				stop(mc, "I typed the name but there's no Search button");
				return;
			}
			searchPending = true;
			searches++;
			press(mc, search, "Search");
			return;
		}

		// Amount / price boxes.
		boolean typed = false;
		for (EditBox b : boxes) {
			String label = b.getMessage().getString();
			String value = null;
			if (PRICE.matcher(label).find()) {
				value = plain(order.price());
				price = true;
			} else if (AMOUNT.matcher(label).find()) {
				value = Integer.toString(order.amount());
				amount = true;
			} else if (boxes.size() == 1) {
				value = valueFor(label);
			} else if (boxes.size() == 2) {
				// Two unlabelled boxes: amount first, then price.
				boolean first = b == boxes.get(0);
				value = first ? Integer.toString(order.amount()) : plain(order.price());
				if (first) amount = true;
				else price = true;
			}
			if (value != null && !b.getValue().equals(value)) {
				b.setValue(value);
				typed = true;
				note("Typed " + value + " in \"" + label + "\"");
			}
		}
		var confirm = dialogButton(dialog, CONFIRM);
		if (confirm != null && amount && price) {
			String problem = checkText(dialogText(dialog));
			if (problem != null) {
				stop(mc, problem + ", so I didn't confirm. Check the numbers and confirm it yourself, or press Esc");
				return;
			}
			confirmed = true;
			confirmClicks = 1;
			press(mc, confirm, "confirm (" + confirm.getMessage().getString() + ")");
			return;
		}
		// Not everything is typed yet: go to the next form, or open the amount/price form.
		var next = typed ? dialogButton(dialog, NEXT) : null;
		if (next == null && !amount) next = dialogButton(dialog, AMOUNT);
		if (next == null && !price) next = dialogButton(dialog, PRICE);
		if (next == null) next = dialogButton(dialog, NEXT);
		if (next == null && confirm != null && !boxes.isEmpty()) next = confirm; // a form with one box and "Confirm"
		if (next == null) {
			stop(mc, "I don't know which button to press on \"" + dialog.getTitle().getString() + "\"");
			return;
		}
		if (next == confirm && (!amount || !price)) note("Pressing " + confirm.getMessage().getString() + " to go on (amount " + amount + ", price " + price + ")");
		if (next == confirm && amount && price) {
			confirmed = true;
			confirmClicks = 1;
		}
		press(mc, next, next.getMessage().getString());
	}

	private static final Pattern NEXT = Pattern.compile("(?i)review|next|continue|\\bok\\b|submit|\\bset\\b|save|apply");

	private static void collect(List<? extends net.minecraft.client.gui.components.events.GuiEventListener> list, List<EditBox> boxes,
			List<net.minecraft.client.gui.components.AbstractButton> buttons) {
		for (var e : list) {
			if (e instanceof EditBox b) boxes.add(b);
			else if (e instanceof net.minecraft.client.gui.components.AbstractButton b && b.isActive()) buttons.add(b);
			if (e instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c && !(e instanceof Screen)) collect(c.children(), boxes, buttons);
		}
	}

	private net.minecraft.client.gui.components.AbstractButton dialogButton(Screen dialog, Pattern p) {
		List<EditBox> boxes = new ArrayList<>();
		List<net.minecraft.client.gui.components.AbstractButton> buttons = new ArrayList<>();
		collect(dialog.children(), boxes, buttons);
		for (var b : buttons) {
			String n = textOnly(b.getMessage());
			if (p.matcher(n).find() && !NEVER.matcher(n).find() && !n.equalsIgnoreCase(order.name())) return b;
		}
		return null;
	}

	/** Everything the dialog shows: title, text, typed values and button names. */
	private static String dialogText(Screen dialog) {
		StringBuilder b = new StringBuilder(dialog.getTitle().getString()).append('\n');
		textOf(dialog.children(), b);
		return b.toString();
	}

	private static void textOf(List<? extends net.minecraft.client.gui.components.events.GuiEventListener> list, StringBuilder out) {
		for (var e : list) {
			if (e instanceof EditBox box) out.append(box.getMessage().getString()).append(": ").append(box.getValue()).append('\n');
			else if (e instanceof net.minecraft.client.gui.components.AbstractWidget w) out.append(textOnly(w.getMessage())).append('\n');
			if (e instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c && !(e instanceof Screen)) textOf(c.children(), out);
		}
	}

	private void press(Minecraft mc, net.minecraft.client.gui.components.AbstractButton button, String what) {
		lastAction = "pressing " + what;
		note("Press: " + what);
		button.onPress(new net.minecraft.client.input.KeyEvent(257, 0, 0, false)); // like pressing Enter on it
		waitForChange(mc);
	}

	// ------------------------------------------------------------------ typing

	/** Which value a text box wants, from its prompt; else what the last button asked for; else the next one missing. */
	private String valueFor(String prompt) {
		String what;
		if (PRICE.matcher(prompt).find()) what = "price";
		else if (AMOUNT.matcher(prompt).find()) what = "amount";
		else if (SEARCH.matcher(prompt).find() && !item) what = "item";
		else if (asked != null) what = asked;
		else if (!item) what = "item";
		else if (!amount) what = "amount";
		else what = "price";
		asked = null;
		switch (what) {
			case "item" -> {
				return order.name();
			}
			case "amount" -> {
				amount = true;
				return Integer.toString(order.amount());
			}
			default -> {
				price = true;
				return plain(order.price());
			}
		}
	}

	private void typeOnSign(Minecraft mc, AbstractSignEditScreen sign) {
		try {
			Field f = AbstractSignEditScreen.class.getDeclaredField("messages");
			f.setAccessible(true);
			String[] lines = (String[]) f.get(sign);
			int line = 0;
			for (int i = 0; i < lines.length; i++) {
				if (lines[i] == null || lines[i].isBlank()) {
					line = i;
					break;
				}
			}
			String prompt = String.join(" ", lines);
			String value = valueFor(prompt);
			Method set = AbstractSignEditScreen.class.getDeclaredMethod("setMessage", int.class, String.class);
			set.setAccessible(true);
			set.invoke(sign, line, value);
			lastAction = "typing " + value + " on the sign";
			note("Sign line " + line + " <- " + value + "  (sign said: " + prompt + ")");
			sign.onClose(); // like pressing Done: sends the text
			waitForChange(mc);
		} catch (Exception e) {
			stop(mc, "I couldn't type on the sign (" + e + ")");
		}
	}

	private void typeInAnvil(Minecraft mc, AnvilScreen anvil) {
		try {
			EditBox box = null;
			for (Field f : AnvilScreen.class.getDeclaredFields()) {
				if (f.getType() == EditBox.class) {
					f.setAccessible(true);
					box = (EditBox) f.get(anvil);
				}
			}
			if (box == null) throw new IllegalStateException("no text box");
			ItemStack shown = anvil.getMenu().getSlot(AnvilMenu.INPUT_SLOT).getItem();
			String prompt = anvil.getTitle().getString() + " " + (shown.isEmpty() ? "" : name(shown));
			String value = valueFor(prompt);
			box.setValue(value);
			lastAction = "typing " + value + " in the anvil";
			note("Anvil <- " + value + "  (anvil said: " + prompt + ")");
			anvilPending = true;
			phase = 2; // let the server update the result, then click it
			ticks = 0;
			lastSig = signature(mc);
		} catch (Exception e) {
			stop(mc, "I couldn't type in the anvil (" + e + ")");
		}
	}

	// ------------------------------------------------------------------ end of an order

	private void finishOrder(Minecraft mc) {
		note("Placed " + order);
		placed.add(order.amount() + " " + order.name() + " at " + money(order.price()) + " each");
		if (mc.player != null && mc.gui.screen() instanceof AbstractContainerScreen<?>) mc.player.closeContainer();
		phase = 3;
		ticks = 0;
	}

	/** Stops and leaves the menu open so you can finish (or Esc) it yourself. */
	private void stop(Minecraft mc, String why) {
		String text = "I stopped the order for " + order.name() + ": " + why + ". The steps I saw are in claude-companion\\order-log.txt"
				+ (placed.isEmpty() ? "" : " (already placed: " + String.join(", ", placed) + ")") + ".";
		note("STOPPED: " + why);
		order = null;
		queue.clear();
		if (mc.gui.screen() instanceof HoldScreen) mc.gui.setScreen(null);
		chat.accept(ClaudeCompanionClient.sayLine(text));
	}

	// ------------------------------------------------------------------ helpers

	private Item targetItem() {
		String id = order.itemId().toLowerCase(Locale.ROOT).strip().replace(' ', '_');
		Identifier key = id.contains(":") ? Identifier.tryParse(id) : Identifier.tryParse("minecraft:" + id);
		if (key == null) return null;
		return BuiltInRegistries.ITEM.getOptional(key).filter(i -> i != Items.AIR).orElse(null);
	}

	private boolean isTarget(ItemStack stack, Item target) {
		if (stack.isEmpty()) return false;
		if (target != null) return stack.is(target);
		return name(stack).equalsIgnoreCase(order.name());
	}

	private static String lore(Minecraft mc, ItemStack s) {
		StringBuilder b = new StringBuilder();
		try {
			List<Component> lines = Screen.getTooltipFromItem(mc, s);
			for (int i = 1; i < lines.size() && i < 6; i++) b.append(lines.get(i).getString()).append(' ');
		} catch (Exception ignored) {
		}
		return b.toString();
	}

		/** A component's text without icons (item/sprite "objects" have their own fallback text, like [minecraft:block/rail]). */
	static String textOnly(Component c) {
		StringBuilder b = new StringBuilder();
		appendText(c, b);
		return b.toString();
	}

	private static void appendText(Component c, StringBuilder b) {
		if (!(c.getContents() instanceof net.minecraft.network.chat.contents.ObjectContents)) {
			c.getContents().visitUnbounded((net.minecraft.network.chat.FormattedText.ContentConsumer<Object>) text -> {
				b.append(text);
				return java.util.Optional.empty();
			});
		}
		for (Component sib : c.getSiblings()) appendText(sib, b);
	}

	/** Only the words, lower case: icons, brackets and symbols removed. */
	private static String words(String text) {
		return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
	}

	private static String name(ItemStack s) {
		return s.getHoverName().getString();
	}

	/** Changes whenever the screen or what's in the menu changes. */
	private static String signature(Minecraft mc) {
		Screen s = mc.gui.screen();
		if (s == null) return "none";
		StringBuilder b = new StringBuilder(s.getClass().getName()).append('|').append(s.getTitle().getString());
		if (s instanceof AbstractContainerScreen<?> menu) {
			b.append('|').append(menu.getMenu().containerId);
			for (Slot slot : menu.getMenu().slots) {
				if (slot.container == mc.player.getInventory() || !slot.hasItem()) continue;
				b.append('|').append(slot.index).append(':').append(slot.getItem().getCount()).append(name(slot.getItem()));
			}
		} else {
			b.append('|').append(System.identityHashCode(s));
			StringBuilder t = new StringBuilder();
			textOf(s.children(), t);
			b.append('|').append(t.toString().replaceAll("(?m)^.*: .*$", "")); // not what's typed in boxes
		}
		return b.toString();
	}

	private static String describe(Minecraft mc, Screen s) {
		if (s == null) return "Screen: none";
		StringBuilder b = new StringBuilder("Screen: ").append(s.getClass().getSimpleName()).append(" \"").append(s.getTitle().getString()).append("\"\n");
		if (s instanceof AbstractContainerScreen<?> menu) {
			for (Slot slot : menu.getMenu().slots) {
				if (slot.container == mc.player.getInventory() || !slot.hasItem()) continue;
				ItemStack it = slot.getItem();
				b.append("  slot ").append(slot.index).append(": ").append(it.getCount()).append("x ")
						.append(BuiltInRegistries.ITEM.getKey(it.getItem()).getPath()).append(" \"").append(name(it)).append('"');
				try {
					List<Component> lines = Screen.getTooltipFromItem(mc, it);
					for (int i = 1; i < lines.size() && i < 8; i++) {
						String t = lines.get(i).getString().strip();
						if (!t.isEmpty()) b.append(" | ").append(t);
					}
				} catch (Exception ignored) {
				}
				b.append('\n');
			}
		} else {
			StringBuilder t = new StringBuilder();
			textOf(s.children(), t);
			for (String l : t.toString().split("\n")) if (!l.isBlank()) b.append("  ").append(l).append('\n');
		}
		return b.toString();
	}

	private void note(String text) {
		try {
			Files.writeString(log, LocalTime.now().withNano(0) + " " + text + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (Exception ignored) {
		}
	}

	/** A number the way you'd type it: 1500, 12.5. */
	static String plain(double v) {
		if (v == Math.rint(v)) return Long.toString((long) v);
		return String.format(Locale.ROOT, "%.2f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
	}

	static String money(double v) {
		if (v >= 1e9) return "$" + plain(Math.round(v / 1e7) / 100.0) + "B";
		if (v >= 1e6) return "$" + plain(Math.round(v / 1e4) / 100.0) + "M";
		if (v >= 1e4) return "$" + plain(Math.round(v / 10) / 100.0) + "K";
		return "$" + plain(v);
	}
}
