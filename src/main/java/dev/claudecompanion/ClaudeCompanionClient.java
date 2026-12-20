package dev.claudecompanion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;

import com.mojang.blaze3d.platform.InputConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;

public final class ClaudeCompanionClient implements ClientModInitializer {
	public static final String MOD_ID = "claude-companion";
	public static final Logger LOG = LoggerFactory.getLogger(MOD_ID);

	private Config config;
	private OrderBot orderBot;
	/** Orders Claude priced, waiting for the player's Y / [Order]. */
	private List<OrderBot.Order> pendingOrders;
	private long pendingOrdersUntil;
	/** Items the player wants to order (item id, amount, price they named or ""), while their buy orders are read. */
	private List<String[]> orderRequest;
	/** True while Claude answers an order check: only ORDER_PLACE tags count then. */
	private boolean orderFollowUp;
	private Path workDir;
	private ClaudeBridge bridge;
	private Voice voice;
	private final Companion companion = new Companion();
	private final GameContext context = new GameContext();

	private KeyMapping talkKey;
	private KeyMapping companionKey;
	private KeyMapping confirmKey;
	/** A command Claude suggested, waiting for the player's yes. */
	private String pendingCommand;
	private long pendingCommandUntil;

	private boolean openSettingsNextTick;
	private Memory memory;
	private Waypoints waypoints;
	private Schematics schematics;
	private final Perception perception = new Perception();
	/** The last few exchanges, sent with each question instead of keeping a growing conversation. */
	private final java.util.ArrayDeque<String> history = new java.util.ArrayDeque<>();
	private static final int HISTORY = 6;

	/** Big prompt sections are only sent when the question is about them. */
	private static final Pattern ABOUT_COMMANDS = Pattern.compile("(?i)\\b(run|do|go|take me|tp|tpa|teleport|home|warp|spawn|sell|buy|pay|open|command|claim|kit|rtp|afk|shop|ah|auction|orders?|bal|balance|vote|trade)\\b|/");
	private static final Pattern ABOUT_PLAYERS = Pattern.compile("(?i)\\b(players?|online|who|tab|people|staff|friends?|server|anyone|somebody|someone)\\b");
	private static final Pattern ABOUT_MODS = Pattern.compile("(?i)\\bmods?\\b|fabric|client");
	private static final Pattern ABOUT_BUILDING = Pattern.compile("(?i)schem|litematic|build|blueprint|material|layer");
	private static final Pattern ABOUT_STORAGE = Pattern.compile("(?i)ender|e-?chest|stash|storage|items|do i have|how many|inventory|sell");

	private static String clip(String s, int max) {
		String t = s.replaceAll("\\s+", " ").strip();
		return t.length() > max ? t.substring(0, max) + "..." : t;
	}

	/** A screen to open on the next tick (opening one from a chat command needs the chat screen closed first). */
	private Screen openNext;

	/** The talk key is held while a menu (auction house, chest...) is open. */
	private boolean menuTalkDown;
	private boolean wasDead;
	private int deathTipTicks;
	private String deathSnapshot;
	private long lastDeathTip;

	/** Tags Claude can put in a reply; the mod acts on them and hides them. */
	private static final Pattern TAG = Pattern.compile("\\[\\[\\s*(REMEMBER|FORGET|AH|ORDERS|WAYPOINT_ADD|WAYPOINT_EDIT|WAYPOINT_DELETE|COMMAND|PRICE|ORDER_PLACE|ORDER|SCHEMATIC_LOAD|SCHEMATIC_MOVE|SCHEMATIC_ROTATE|SCHEMATIC_LAYER|SCHEMATIC_UNLOAD)\\s*(?::\\s*(.*?))?\\s*\\]\\]", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final String RULES = """
			[How to reply]
			Plain text, 1 to 3 short sentences: it's shown in chat and read aloud. You may add these tags; the mod acts on them and hides them:
			[[REMEMBER: note]] adds a line to your notebook. Save useful prices you see (item, price, where: auction house, orders, chat), trades the player makes, and anything they ask you to remember. Keep notes short, don't write the date (it's added for you) and don't repeat notes already in the notebook.
			[[FORGET: words]] deletes notebook lines containing those words, when something is outdated or the player asks.
			[[AH: item]] opens the auction house searched for an item. [[ORDERS: item]] opens buy orders for an item. Use one of these only when the player asks to open, check or search the auction house, orders or prices of an item. At most one per reply, with a short plain item name like "diamond sword".
			[[ORDER: item id, amount]] places a buy order in /orders, for at most 2 items: [[ORDER: diamond, 64; iron_ingot, 128]] (Minecraft item ids). Add a third value if the player named a price per item: [[ORDER: diamond, 64, 150]]. The mod first reads the current buy orders and asks you again to pick the price; the player confirms before anything is ordered. Use it only when the player asks you to order or buy-order something. In that reply just say you're checking current order prices first: nothing is ordered yet.
			[[PRICE: item]] or [[PRICE: item, item, item]] checks prices of up to 3 items: the mod stops the player, opens the auction house and the buy orders for each item in turn, reads them and asks you again with everything, so you can give real prices. Use it when the player asks what something is worth, sells for or costs, unless they're already looking at the auction house for it. Don't also use [[AH:]] in that reply; just say you're checking.
			[[WAYPOINT_ADD: name | x y z | color]] saves a waypoint that highlights that block. One waypoint can also cover several blocks: "x y z to x y z" highlights a whole area (corner to corner, each side at most 64 blocks), and "x y z; x y z; x y z" highlights a few separate blocks (up to 33), e.g. a farm, a base outline or a group of spawners. For "here" or "this spot" use the block under the player (their y minus 1); for "this block", "that spawner" and so on use the block they're looking at. Color is optional: red, orange, yellow, green, aqua, blue, purple, pink, white.
			[[WAYPOINT_EDIT: name | new name | x y z | color]] changes a waypoint; write - for parts that stay the same.
			[[WAYPOINT_DELETE: name]] deletes a waypoint. Only add, edit or delete waypoints when the player asks.
			[[COMMAND: command]] suggests one server command (without the slash), like "home base" or "sell all". It only runs if the player confirms it, so use it when they ask you to do something a command can do. Use a command from the server's command list. Never suggest commands that give away money or items unless the player clearly asked for exactly that.
			[[SCHEMATIC_LOAD: file | x y z]] loads a schematic file from the list as a see-through preview with its lowest corner at x y z (leave out the position for the player's feet). [[SCHEMATIC_MOVE: x y z]] moves it, [[SCHEMATIC_ROTATE: 90]] turns it clockwise, [[SCHEMATIC_LAYER: y]] shows only one layer (or "all", "up", "down"), [[SCHEMATIC_UNLOAD]] removes it. Only when the player asks. You can't place blocks: help them build by saying what's left, which materials they need (in stacks) and which layer to do next.
			Auction house listings mix single items and stacks, so whenever you talk about prices, work out the price for ONE item in each listing (price divided by amount) and always give both the price for 1 and for 64 (a full stack).
			Answer what the player asked; don't bring up other things unless they matter right now. Help the player make money and win PvP fights with advice when asked. Never suggest cheats, macros, dupes, alts for exploits or anything against server rules.

			""";

	/**
	 * Price check: a queue of jobs (item + auction house or buy orders). For each job the mod stops you,
	 * opens the menu, reads a few pages, closes it, waits a moment and goes on; then Claude gets everything at once.
	 */
	private record PriceJob(String item, boolean orders) {
	}
	private final java.util.ArrayDeque<PriceJob> priceJobs = new java.util.ArrayDeque<>();
	private final List<String> priceResults = new ArrayList<>();
	private final List<String> priceItems = new ArrayList<>();
	private PriceJob priceJob;
	/** 0 = stopping you, 1 = menu opening / reading, 2 = short pause before the next job. */
	private int pricePhase;
	private int pricePhaseTicks;
	/** Kept for the "is a price check running?" checks elsewhere: the current item, or null. */
	private String priceItem;
	private int priceWaitTicks;
	private int priceLoadTicks;
	private final List<String> pricePages = new ArrayList<>();
	/** The page as it was when we clicked the arrow (null before the first click). */
	private String priceSeen;
	private int priceClickTicks;
	private int priceChangeTicks;
	/** An AH / orders menu Claude was asked to open, waiting until you've stopped moving. */
	private String pendingOpenCommand;
	private String pendingOpenItem;
	private int pendingOpenTicks;
	private static final int MAX_PRICE_ITEMS = 3;
	/** Auction house pages read when checking one item (fewer for several items). */
	private static final int AH_PAGES = 4;

	/** Talk mode: everything typed in chat goes to Claude instead of the server. */
	private boolean talkMode;
	private int talkHintTicks;

	/** True while Claude answers a price check: no tags that open menus or run commands, so it can't loop. */
	private boolean followUp;

	/** A question waiting a few ticks so the chat screen has closed before the screenshot. */
	private String pendingQuestion;
	private int pendingTicks;

	@Override
	public void onInitializeClient() {
		config = Config.load(FabricLoader.getInstance().getConfigDir().resolve("claude-companion.properties"));
		workDir = FabricLoader.getInstance().getGameDir().resolve("claude-companion");
		ClaudeBridge.writeDefaultInstructions(workDir);
		memory = new Memory(workDir);
		waypoints = new Waypoints(workDir, config);
		schematics = new Schematics(workDir, FabricLoader.getInstance().getGameDir());
		orderBot = new OrderBot(() -> config.ordersCommand, c -> chat(Minecraft.getInstance(), c), workDir.resolve("order-log.txt"));
		// Waypoint highlights are drawn with the game's own in-world drawing ("gizmos"), every frame.
		LevelRenderEvents.BEFORE_GIZMOS.register(ctx -> {
			try (var collecting = ctx.levelRenderer().collectPerFrameRenderThreadGizmos()) {
				waypoints.draw(Minecraft.getInstance());
				schematics.draw(Minecraft.getInstance());
			}
		});
		LevelRenderEvents.COLLECT_SUBMITS.register(ctx -> schematics.submitGhosts(Minecraft.getInstance(), ctx.poseStack(), ctx.submitNodeCollector()));
		bridge = new ClaudeBridge(config, workDir);
		voice = new Voice(config, msg -> {
			Minecraft mc = Minecraft.getInstance();
			mc.execute(() -> mc.gui.hud.setOverlayMessage(say(msg), false));
		});

		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
		talkKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claude-companion.talk", InputConstants.KEY_B, category));
		companionKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claude-companion.companion", InputConstants.KEY_J, category));
		confirmKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claude-companion.confirm", InputConstants.KEY_Y, category));

		// "@claude ..." in chat goes to Claude and is never sent to the server.
		ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
			String question = stripPrefix(message);
			if (question == null && talkMode) question = message.strip();
			if (question == null) return true;
			ask(question);
			return false;
		});

		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) -> context.addChatLine(message.getString()));
		net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents.AFTER.register((level, player, pos, state) -> perception.onBlockBroken(state));
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			perception.onServerMessage(message, overlay);
			if (!overlay) context.addChatLine(message.getString());
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> dispatcher.register(command()));

		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
		ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> {
			if (screen instanceof PauseScreen pause && pause.showsPauseMenu()) addSettingsButton(screen);
			if (screen instanceof AbstractContainerScreen<?>) {
				// Keys don't reach key bindings while a menu is open, so listen on the menu itself.
				ScreenKeyboardEvents.afterKeyPress(screen).register((s, key) -> {
					if (!talkKey.matches(key)) return;
					if (voice.usesWhisper()) menuTalkDown = true;
					else if (!voice.isListening()) startListening(mc);
				});
				ScreenKeyboardEvents.afterKeyRelease(screen).register((s, key) -> {
					if (talkKey.matches(key)) menuTalkDown = false;
				});
				ScreenEvents.remove(screen).register(s -> menuTalkDown = false);
			}
		});
		ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> {
			voice.shutdown();
			bridge.cancel();
		});
	}

	private Screen settingsScreen(Screen parent) {
		return new ClaudeSettingsScreen(parent, config, voice, memory, () -> {
			bridge.cancel();
			pendingQuestion = null;
			priceItem = null;
			priceJobs.clear();
			pendingOpenCommand = null;
			followUp = false;
			cancelOrders(Minecraft.getInstance());
			companion.setThinking(false);
		}).withMaterials(back -> new MaterialsScreen(back, schematics));
	}

	/**
	 * Puts a small Claude button at the end of the pause menu's "Options..." row, next to any
	 * icon buttons other mods have put there. Falls back to the top-left corner if that row isn't found.
	 */
	private void addSettingsButton(Screen screen) {
		var widgets = Screens.getWidgets(screen);
		AbstractWidget options = null;
		for (AbstractWidget wd : widgets) {
			if (wd.getMessage().getContents() instanceof TranslatableContents t && t.getKey().equals("menu.options")) {
				options = wd;
				break;
			}
		}
		int x = 4;
		int y = 4;
		if (options != null) {
			y = options.getY();
			int rightEdge = options.getRight();
			for (AbstractWidget wd : widgets) {
				if (wd.getY() == y && wd.getRight() > rightEdge) rightEdge = wd.getRight();
			}
			x = rightEdge + 4;
		}
		SpriteIconButton button = SpriteIconButton.builder(Component.literal("Claude settings"),
						b -> Minecraft.getInstance().gui.setScreen(settingsScreen(screen)), true)
				.sprite(Identifier.fromNamespaceAndPath(MOD_ID, "icon/claude"), 15, 15)
				.width(20)
				.build();
		button.setPosition(x, y);
		button.setTooltip(Tooltip.create(Component.literal("Claude settings")));
		widgets.add(button);
	}

	/** Returns the question if the chat message is meant for Claude, otherwise null. */
	private static String stripPrefix(String message) {
		String m = message.strip();
		String lower = m.toLowerCase(Locale.ROOT);
		for (String prefix : new String[] {"@claude", "@c "}) {
			if (lower.startsWith(prefix)) {
				String rest = m.substring(prefix.length());
				if (prefix.equals("@claude") && !rest.isEmpty() && !Character.isWhitespace(rest.charAt(0)) && rest.charAt(0) != ',' && rest.charAt(0) != ':') {
					continue; // e.g. "@claudette": not for us
				}
				return rest.replaceFirst("^[\\s,:]+", "").strip();
			}
		}
		return null;
	}

	private LiteralArgumentBuilder<FabricClientCommandSource> command() {
		return ClientCommands.literal("claude")
				.executes(c -> {
					talkMode = !talkMode;
					c.getSource().sendFeedback(say(talkMode
							? "Talk mode on: everything you type in chat now goes to me, not the server. Type /claude again to go back to normal chat."
							: "Talk mode off: chat goes to the server again."));
					return 1;
				})
				.then(ClientCommands.literal("help").executes(this::help))
				.then(toggle("voice", "Voice replies", v -> config.voiceReplies = v))
				.then(toggle("screen", "Screenshots when you ask", v -> config.sendScreenshot = v))
				.then(toggle("chat", "Sending recent chat", v -> config.sendRecentChat = v))
				.then(toggle("companion", "The companion", v -> config.showCompanion = v))
				.then(ClientCommands.literal("kit").executes(c -> {
					ask("Rate my PvP kit: armor, enchantments, weapon, totems, pearls, food and potions. What's the single most important upgrade?");
					return 1;
				}))
				.then(ClientCommands.literal("yes").executes(c -> {
					confirm(Minecraft.getInstance());
					return 1;
				}))
				.then(ClientCommands.literal("no").executes(c -> {
					pendingCommand = null;
					pendingOrders = null;
					c.getSource().sendFeedback(say("Cancelled."));
					return 1;
				}))
				.then(ClientCommands.literal("waypoints").executes(c -> {
					Minecraft mc = Minecraft.getInstance();
					String list = waypoints.describe(mc);
					c.getSource().sendFeedback(say("Waypoints here:\n" + list.strip()));
					return 1;
				}))
				.then(ClientCommands.literal("waypoint")
						.then(ClientCommands.literal("add").then(ClientCommands.argument("name", StringArgumentType.greedyString()).executes(c -> {
							Minecraft mc = Minecraft.getInstance();
							c.getSource().sendFeedback(say(waypoints.add(mc, StringArgumentType.getString(c, "name"), markedBlock(mc), null)));
							return 1;
						})))
						.then(ClientCommands.literal("delete").then(ClientCommands.argument("name", StringArgumentType.greedyString()).executes(c -> {
							c.getSource().sendFeedback(say(waypoints.delete(Minecraft.getInstance(), StringArgumentType.getString(c, "name"))));
							return 1;
						})))
						.then(ClientCommands.literal("hide").then(ClientCommands.argument("name", StringArgumentType.greedyString()).executes(c -> {
							c.getSource().sendFeedback(say(waypoints.setVisible(Minecraft.getInstance(), StringArgumentType.getString(c, "name"), false)));
							return 1;
						})))
						.then(ClientCommands.literal("show").then(ClientCommands.argument("name", StringArgumentType.greedyString()).executes(c -> {
							c.getSource().sendFeedback(say(waypoints.setVisible(Minecraft.getInstance(), StringArgumentType.getString(c, "name"), true)));
							return 1;
						}))))
				.then(ClientCommands.literal("materials").executes(c -> {
					openNext = new MaterialsScreen(null, schematics);
					return 1;
				}))
				.then(ClientCommands.literal("debug").executes(c -> {
					openNext = new PerceptionDebugScreen(() -> debugLines(Minecraft.getInstance()));
					return 1;
				}))
				.then(ClientCommands.literal("schematics").executes(c -> {
					c.getSource().sendFeedback(say(schematics.describe(Minecraft.getInstance()).strip()));
					return 1;
				}))
				.then(ClientCommands.literal("schematic")
						.then(ClientCommands.literal("load").then(ClientCommands.argument("name", StringArgumentType.greedyString()).executes(c -> {
							c.getSource().sendFeedback(say(schematics.load(Minecraft.getInstance(), StringArgumentType.getString(c, "name"), null)));
							return 1;
						})))
						.then(ClientCommands.literal("here").executes(c -> {
							Minecraft mc = Minecraft.getInstance();
							if (mc.player != null) c.getSource().sendFeedback(say(schematics.move(mc.player.blockPosition())));
							return 1;
						}))
						.then(ClientCommands.literal("rotate").executes(c -> {
							c.getSource().sendFeedback(say(schematics.rotate(1)));
							return 1;
						}))
						.then(ClientCommands.literal("up").executes(c -> {
							c.getSource().sendFeedback(say(schematics.stepLayer(1)));
							return 1;
						}))
						.then(ClientCommands.literal("down").executes(c -> {
							c.getSource().sendFeedback(say(schematics.stepLayer(-1)));
							return 1;
						}))
						.then(ClientCommands.literal("all").executes(c -> {
							c.getSource().sendFeedback(say(schematics.layer(null)));
							return 1;
						}))
						.then(ClientCommands.literal("materials").executes(c -> {
							openNext = new MaterialsScreen(null, schematics);
							return 1;
						}))
						.then(ClientCommands.literal("unload").executes(c -> {
							c.getSource().sendFeedback(say(schematics.unload()));
							return 1;
						}))
						.then(ClientCommands.literal("folder").executes(c -> {
							openFolder(schematics.folder());
							return 1;
						})))
				.then(ClientCommands.literal("memory").executes(c -> {
					openFile(memory.file());
					return 1;
				}))
				.then(ClientCommands.literal("settings").executes(c -> {
					openSettingsNextTick = true;
					return 1;
				}))
				.then(ClientCommands.literal("stop").executes(c -> {
					voice.stopSpeaking();
					bridge.cancel();
					priceItem = null;
					priceJobs.clear();
					pendingOpenCommand = null;
					pricePages.clear();
					followUp = false;
					cancelOrders(Minecraft.getInstance());
					companion.setThinking(false);
					c.getSource().sendFeedback(say("Stopped."));
					return 1;
				}))
				.then(ClientCommands.argument("message", StringArgumentType.greedyString()).executes(c -> {
					ask(StringArgumentType.getString(c, "message"));
					return 1;
				}));
	}

	private LiteralArgumentBuilder<FabricClientCommandSource> toggle(String name, String label, java.util.function.Consumer<Boolean> set) {
		return ClientCommands.literal(name)
				.then(ClientCommands.literal("on").executes(c -> setToggle(c, label, set, true)))
				.then(ClientCommands.literal("off").executes(c -> setToggle(c, label, set, false)));
	}

	private int setToggle(CommandContext<FabricClientCommandSource> c, String label, java.util.function.Consumer<Boolean> set, boolean value) {
		set.accept(value);
		config.save();
		if (!config.voiceReplies) voice.stopSpeaking();
		c.getSource().sendFeedback(say(label + (value ? " on." : " off.")));
		return 1;
	}

	private int help(CommandContext<FabricClientCommandSource> c) {
		String key = talkKey.getTranslatedKeyMessage().getString();
		c.getSource().sendFeedback(say("/claude debug shows everything I can see. Talk to me by typing  @claude <message>  or  /claude <message>, type /claude alone for talk mode (all chat goes to me), or press "
				+ key + " to speak (hold it while you talk). Only you see my replies: nothing goes to the server. "
				+ "Hold " + key + " in the auction house or a shop to ask about it. /claude waypoint add <name> marks the block you look at, /claude waypoints lists them, /claude kit rates your PvP kit, /claude memory opens my notebook, /claude settings opens settings, /claude stop stops me."));
		return 1;
	}

	private void tick(Minecraft mc) {
		companion.tick(mc, config.showCompanion);
		schematics.tick(mc);
		perception.tick(mc);
		if (openNext != null) {
			Screen next = openNext;
			openNext = null;
			mc.gui.setScreen(next);
		}

		if (openSettingsNextTick) {
			openSettingsNextTick = false;
			mc.gui.setScreen(settingsScreen(null));
		}

		while (confirmKey.consumeClick()) {
			confirm(mc);
		}
		if (pendingCommand != null && System.currentTimeMillis() > pendingCommandUntil) pendingCommand = null;
		if (pendingOrders != null && System.currentTimeMillis() > pendingOrdersUntil) pendingOrders = null;
		orderBot.tick(mc);
		while (companionKey.consumeClick()) {
			config.showCompanion = !config.showCompanion;
			config.save();
			mc.gui.hud.setOverlayMessage(say("Companion " + (config.showCompanion ? "shown" : "hidden")), false);
		}
		if (voice.usesWhisper()) {
			// Hold to talk: record while the key is down, send when it's let go.
			while (talkKey.consumeClick()) {
				// presses are handled through isDown below
			}
			Screen open = mc.gui.screen();
			boolean down = open == null ? talkKey.isDown() : (open instanceof AbstractContainerScreen<?> && menuTalkDown);
			if (down && !recording) {
				recording = startRecording(mc);
			} else if (!down && recording) {
				recording = false;
				stopRecording(mc);
			}
		} else {
			while (talkKey.consumeClick()) {
				startListening(mc);
			}
		}

		if (priceItem != null) tickPriceCheck(mc);
		if (pendingOpenCommand != null && pendingOpenTicks == 0 && mc.gui.screen() == null) {
			mc.gui.setScreen(new HoldScreen("Stopping you to open the menu...", () -> pendingOpenCommand = null));
		}
		if (pendingOpenCommand != null && !orderBot.busy() && stopPlayer(mc, ++pendingOpenTicks)) {
			String cmd = pendingOpenCommand, item = pendingOpenItem;
			pendingOpenCommand = null;
			openMarket(mc, cmd, item);
		}
		if (mc.level == null) talkMode = false;
		if (talkMode && mc.gui.screen() instanceof net.minecraft.client.gui.screens.ChatScreen && --talkHintTicks <= 0) {
			talkHintTicks = 40;
			mc.gui.hud.setOverlayMessage(say("Talk mode: chat goes to Claude (type /claude to stop)"), false);
		}

		if (pendingQuestion != null && --pendingTicks <= 0) {
			String q = pendingQuestion;
			pendingQuestion = null;
			send(mc, q, false);
		}

		// After you die: one short tip. Gear is noted at the moment of death, before it drops.
		boolean dead = mc.player != null && mc.player.isDeadOrDying();
		if (dead && !wasDead && config.deathTips && System.currentTimeMillis() - lastDeathTip > 20_000) {
			deathSnapshot = GameContext.describe(mc);
			deathTipTicks = 20; // wait a second for the death message to arrive in chat
		}
		wasDead = dead;
		if (deathTipTicks > 0 && --deathTipTicks == 0) {
			if (!bridge.isBusy() && pendingQuestion == null && deathSnapshot != null) {
				lastDeathTip = System.currentTimeMillis();
				companion.setThinking(true);
				send(mc, "I just died. Using the death message in chat, my gear and the gear of any players near me, give me ONE short, concrete tip for next time (1 or 2 sentences). No AH or ORDERS tags.", true);
			}
			deathSnapshot = null;
		}
	}

	/**
	 * Stops you so a menu can open: lets go of the movement keys and waits until you've (nearly) stopped,
	 * at most about half a second. Returns true when it's time to open.
	 */
	static boolean stopPlayer(Minecraft mc, int ticksWaited) {
		if (mc.player == null) return true;
		KeyMapping.releaseAll();
		mc.player.setSprinting(false);
		var v = mc.player.getDeltaMovement();
		boolean still = v.x * v.x + v.z * v.z < 0.0025 || mc.player.isPassenger() || mc.player.getAbilities().flying;
		return (still && ticksWaited >= 2) || ticksWaited >= 12;
	}

	/** Starts checking up to three items: auction house and buy orders for each. */
	private void startPriceCheck(Minecraft mc, List<String> items) {
		startPriceCheck(mc, items, false);
	}

	private void startPriceCheck(Minecraft mc, List<String> items, boolean ordersOnly) {
		priceJobs.clear();
		priceResults.clear();
		priceItems.clear();
		for (String raw : items) {
			String item = raw.replaceAll("[^A-Za-z0-9 _'\\-]", "").replaceAll("\\s+", " ").strip();
			if (item.isEmpty() || item.length() > 40 || priceItems.contains(item) || priceItems.size() >= MAX_PRICE_ITEMS) continue;
			priceItems.add(item);
			if (!ordersOnly) priceJobs.add(new PriceJob(item, false));
			if (!config.ordersCommand.isBlank()) priceJobs.add(new PriceJob(item, true));
		}
		if (priceJobs.isEmpty()) return;
		companion.setThinking(true);
		nextPriceJob(mc);
	}

	private void nextPriceJob(Minecraft mc) {
		priceJob = priceJobs.pollFirst();
		if (priceJob == null) {
			finishPriceCheck(mc);
			return;
		}
		priceItem = priceJob.item();
		pricePhase = 0;
		pricePhaseTicks = 0;
		pricePages.clear();
		priceSeen = null;
		priceLoadTicks = 0;
		priceWaitTicks = 100;
	}

	/** Pages to read per menu: fewer when checking several items, to keep the question small. */
	private int pagesFor(PriceJob job) {
		boolean several = priceItems.size() > 1;
		int ah = Math.max(1, Math.min(10, config.ahPages));
		return job.orders() ? (several ? 1 : 2) : ah;
	}

	private void tickPriceCheck(Minecraft mc) {
		if (pricePhase == 0) {
			if (pricePhaseTicks == 0 && mc.gui.screen() == null) {
				mc.gui.setScreen(new HoldScreen("Stopping you to check prices...", () -> {
					if (priceItem != null) cancelPriceCheck(Minecraft.getInstance(), "Price check cancelled.");
				}));
			}
			if (!stopPlayer(mc, ++pricePhaseTicks)) return;
			if (!openMarket(mc, priceJob.orders() ? config.ordersCommand : config.ahCommand, priceJob.item())) {
				endPriceJob(mc, "(couldn't open)");
				return;
			}
			mc.gui.hud.setOverlayMessage(say("Checking " + (priceJob.orders() ? "orders" : "AH") + " for " + priceJob.item() + "..."), false);
			pricePhase = 1;
			return;
		}
		if (pricePhase == 2) {
			// A short pause between menus, so the server isn't sent commands back to back.
			if (++pricePhaseTicks >= 12) nextPriceJob(mc);
			return;
		}
		Screen open = mc.gui.screen();
		String menu = open instanceof AbstractContainerScreen<?> ? GameContext.describeMenu(mc) : null;
		if (menu == null) {
			if (!pricePages.isEmpty()) {
				endPriceJob(mc, null);
			} else if (priceLoadTicks > 0) {
				cancelPriceCheck(mc, "Price check cancelled: the menu was closed.");
			} else if (--priceWaitTicks <= 0) {
				endPriceJob(mc, "(the menu didn't open)");
			}
			return;
		}
		AbstractContainerScreen<?> screen = (AbstractContainerScreen<?>) open;
		if (looksLikeBuyScreen(screen.getTitle().getString())) {
			// We only ever click the page arrow, so this shouldn't happen; if it does, touch nothing.
			cancelPriceCheck(mc, "I stopped the price check because a buy screen opened. I never buy anything: close it or press Esc.");
			return;
		}
		priceLoadTicks++;
		if (priceSeen == null) {
			if (priceLoadTicks < 15) return; // let the first page's listings arrive
		} else if (menu.equals(priceSeen)) {
			if (++priceClickTicks > 60) endPriceJob(mc, null); // the arrow did nothing: last page
			return;
		} else if (++priceChangeTicks < 12) {
			return; // the next page is arriving
		}
		pricePages.add(menu.length() > 4000 && priceItems.size() > 1 ? menu.substring(0, 4000) + "\n(rest of page cut)\n" : menu);
		Slot next = pricePages.size() < pagesFor(priceJob) ? nextPageArrow(mc, screen) : null;
		if (next == null || mc.gameMode == null) {
			endPriceJob(mc, null);
			return;
		}
		priceSeen = menu;
		priceClickTicks = 0;
		priceChangeTicks = 0;
		mc.gui.hud.setOverlayMessage(say("Checking page " + (pricePages.size() + 1) + "..."), false);
		mc.gameMode.handleContainerInput(screen.getMenu().containerId, next.index, 0, ContainerInput.PICKUP, mc.player);
	}

	/** Saves what this job read, closes the menu and moves on after a short pause. */
	private void endPriceJob(Minecraft mc, String problem) {
		closeMenu(mc);
		String what = priceJob.item() + ": " + (priceJob.orders() ? "buy orders" : "auction house");
		if (problem != null || pricePages.isEmpty()) {
			priceResults.add("[" + what + "] " + (problem == null ? "(nothing read)" : problem) + "\n");
		} else {
			for (int i = 0; i < pricePages.size(); i++) priceResults.add("[" + what + ", page " + (i + 1) + "]\n" + pricePages.get(i));
		}
		pricePages.clear();
		if (priceJobs.isEmpty()) {
			finishPriceCheck(mc);
		} else {
			pricePhase = 2;
			pricePhaseTicks = 0;
		}
	}

	/** Words that mean the player wants Claude to look at their screen; only then is a screenshot taken. */
	private static final Pattern WANTS_SCREENSHOT = Pattern.compile("(?i)screenshot|screen ?shot|\\bscreen\\b|\\bpic(ture)?\\b|\\bphoto\\b"
			+ "|look(ing)? at|take a look|have a look|can you see|do you see|what do you see|you see this"
			+ "|what('?s| is) (this|that)|what am i (looking|staring) at");

	private static final Pattern NEXT_PAGE = Pattern.compile("(?i)next|forward|scroll ?down|page ?down|\\bdown\\b|[→▶►»▼⬇↓⏩]");
	private static final Pattern NOT_NEXT = Pattern.compile("(?i)back|prev|previous|\\bup\\b|close|exit|refresh|sort|filter|search|category|[←◀◄«▲⬆↑⏪]");

	/**
	 * The next-page / scroll-down arrow of the open menu, or null. To be safe it must be named like a page arrow
	 * and sit in the menu's bottom row or right-hand column, where the navigation buttons are, never among the listings.
	 */
	private static Slot nextPageArrow(Minecraft mc, AbstractContainerScreen<?> screen) {
		List<Slot> own = new ArrayList<>();
		for (Slot slot : screen.getMenu().slots) if (slot.container != mc.player.getInventory()) own.add(slot);
		int size = own.size();
		for (int i = 0; i < size; i++) {
			Slot slot = own.get(i);
			if (!slot.hasItem()) continue;
			boolean navigationSpot = i >= size - 9 || (size % 9 == 0 && i % 9 == 8);
			if (!navigationSpot) continue;
			String name = slot.getItem().getHoverName().getString();
			if (NEXT_PAGE.matcher(name).find() && !NOT_NEXT.matcher(name).find()) return slot;
		}
		return null;
	}

	private static boolean looksLikeBuyScreen(String title) {
		return title.matches("(?is).*\\b(confirm|purchase|buy|checkout)\\b.*");
	}

	private void cancelPriceCheck(Minecraft mc, String message) {
		closeMenu(mc); // like pressing Esc: on a buy screen that cancels it
		companion.setThinking(false);
		chat(mc, say(message));
		priceItem = null;
		priceJob = null;
		priceJobs.clear();
		pricePages.clear();
		priceResults.clear();
		orderRequest = null;
	}

	/** Closes the auction house the price check opened, if it's still open. */
	private static void closeMenu(Minecraft mc) {
		if (mc.player != null && mc.gui.screen() instanceof AbstractContainerScreen<?>) mc.player.closeContainer();
		if (mc.gui.screen() instanceof HoldScreen) mc.gui.setScreen(null);
	}

	private void finishPriceCheck(Minecraft mc) {
		closeMenu(mc);
		List<String> items = new ArrayList<>(priceItems);
		List<String> results = new ArrayList<>(priceResults);
		priceItem = null;
		priceJob = null;
		priceJobs.clear();
		priceResults.clear();
		pricePages.clear();
		if (results.isEmpty() || bridge.isBusy()) {
			companion.setThinking(false);
			orderRequest = null;
			return;
		}
		if (orderRequest != null) {
			StringBuilder q = new StringBuilder("(Order check, not typed by the player.) The player wants to place buy orders in /orders for: ");
			for (String[] o : orderRequest) {
				q.append(o[0]).append(" x").append(o[1]);
				if (!o[2].isBlank()) q.append(" (the player said ").append(o[2]).append(" each)");
				q.append("; ");
			}
			q.append("Below are the buy orders other people have now for each item. Only count orders that really are that item, and work out the price for ONE item. "
					+ "Pick the price per item for each new order: just above the best current order so it fills first, as a round number; if the player named a price, use theirs. "
					+ "Reply with 1 or 2 short sentences giving the best current order, your price and the total cost, and one [[ORDER_PLACE: item id, amount, price per item]] tag per item, "
					+ "for example [[ORDER_PLACE: diamond, 64, 150]]. Plain numbers, no $ or K. The player confirms before anything is ordered. No other tags.\n\n");
			for (String r : results) q.append(r).append('\n');
			orderRequest = null;
			followUp = true;
			orderFollowUp = true;
			send(mc, q.toString(), false);
			return;
		}
		String list = String.join(", ", items);
		StringBuilder q = new StringBuilder("(Price check, not typed by the player.) I checked " + list
				+ " on the auction house (people selling) and in buy orders (people buying). What I read is below. "
				+ "Only count listings and orders that really are that item. Work out the price for ONE item everywhere (price divided by amount). "
				+ "Then give ONE short summary, one or two sentences per item: on the AH the cheapest price for 1 and the cheapest way to get 64 "
				+ "(a stack of 64 compared with 64 singles), and in buy orders the best price someone pays for 1 (and for 64), so the player knows "
				+ "where to buy cheapest and what they could sell for right away. ");
		if (config.webAccess) q.append("Also look up on donut.build or donut.coflnet.com what these sell for on DonutSMP and say if the prices look cheap or expensive. ");
		q.append("Save the prices with [[REMEMBER:]], one note per item. Don't use AH, ORDERS, PRICE or COMMAND tags.\n\n");
		for (String r : results) q.append(r).append('\n');
		followUp = true;
		send(mc, q.toString(), false);
	}

	private boolean recording;

	private boolean startRecording(Minecraft mc) {
		if (mc.player == null) return false;
		if (bridge.isBusy() || pendingQuestion != null) {
			mc.gui.hud.setOverlayMessage(say("Still thinking about your last message..."), false);
			return false;
		}
		boolean ok = voice.startRecording(err -> mc.execute(() -> chat(mc, error(err))));
		if (ok) mc.gui.hud.setOverlayMessage(say("Listening... let go of " + talkKey.getTranslatedKeyMessage().getString() + " when you're done"), false);
		return ok;
	}

	private void stopRecording(Minecraft mc) {
		mc.gui.hud.setOverlayMessage(say("Working out what you said..."), false);
		voice.stopRecording(text -> mc.execute(() -> {
			if (text.isBlank()) {
				mc.gui.hud.setOverlayMessage(say("I didn't catch that. Hold " + talkKey.getTranslatedKeyMessage().getString() + " while you talk."), false);
			} else {
				ask(text);
			}
		}), err -> mc.execute(() -> chat(mc, error(err))));
	}

	private void startListening(Minecraft mc) {
		if (mc.player == null) return;
		if (!Voice.canListen()) {
			chat(mc, error("Push-to-talk only works on Windows. Type @claude <message> instead."));
			return;
		}
		if (voice.isListening()) return;
		if (bridge.isBusy()) {
			mc.gui.hud.setOverlayMessage(say("Still thinking about your last message..."), false);
			return;
		}
		mc.gui.hud.setOverlayMessage(say("Listening... say one sentence"), false);
		voice.listenWithWindows(text -> mc.execute(() -> {
			if (text.isBlank()) {
				mc.gui.hud.setOverlayMessage(say("I didn't catch that. Press " + talkKey.getTranslatedKeyMessage().getString() + " and try again."), false);
			} else {
				ask(text);
			}
		}), err -> mc.execute(() -> chat(mc, error(err))));
	}

	/** Shows the question and queues it to be sent a few ticks later. */
	private void ask(String question) {
		Minecraft mc = Minecraft.getInstance();
		if (question.isBlank()) {
			chat(mc, say("Type something after @claude, like  @claude what should I build?"));
			return;
		}
		if (bridge.isBusy() || pendingQuestion != null || priceItem != null) {
			chat(mc, error("I'm still thinking about your last message. Use /claude stop to cancel it."));
			return;
		}
		chat(mc, Component.literal("[You → Claude] ").withStyle(ChatFormatting.DARK_AQUA)
				.append(Component.literal(question).withStyle(ChatFormatting.GRAY)));
		long t0 = System.nanoTime();
		voice.stopSpeaking();
		long stopMs = (System.nanoTime() - t0) / 1_000_000;
		if (stopMs > 100) LOG.warn("Stopping the voice took {} ms", stopMs);
		companion.setThinking(true);
		pendingQuestion = question;
		pendingTicks = 3;
	}

	/** How long each part of building the last question took on the game thread, for /claude debug. */
	private volatile String lastTimings = "(no question yet)";

	/** Measures parts of the work done on the game thread. */
	private static final class Laps {
		private final long start = System.nanoTime();
		private long last = start;
		private final Map<String, Long> parts = new java.util.LinkedHashMap<>();

		void lap(String name) {
			long now = System.nanoTime();
			parts.merge(name, (now - last) / 1_000_000, Long::sum);
			last = now;
		}

		long totalMs() {
			return (System.nanoTime() - start) / 1_000_000;
		}

		String describe() {
			StringBuilder b = new StringBuilder();
			parts.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
					.forEach(e -> b.append(b.length() > 0 ? ", " : "").append(e.getKey()).append(' ').append(e.getValue()).append(" ms"));
			return b.toString();
		}
	}

	private void send(Minecraft mc, String question, boolean deathTip) {
		Laps laps = new Laps();
		try {
			buildAndSend(mc, question, deathTip, laps);
		} finally {
			long total = laps.totalMs();
			lastTimings = total + " ms on the game thread: " + laps.describe();
			if (total > 150) {
				LOG.warn("Building the question took {}", lastTimings);
				chat(mc, Component.literal("[Claude debug] Building your question froze the game for " + total + " ms (" + laps.describe() + "). Tell Claude Code which part is slow.")
						.withStyle(ChatFormatting.DARK_GRAY));
			}
		}
	}

	private void buildAndSend(Minecraft mc, String question, boolean deathTip, Laps laps) {
		if (!deathTip) mc.gui.hud.setOverlayMessage(say("Claude is thinking..."), false);
		StringBuilder prompt = new StringBuilder(RULES);
		if (config.webAccess) {
			prompt.append("[Web access is on]\nYou may use WebSearch and WebFetch when the answer needs current information: prices ")
					.append("(for in-game prices use the DonutSMP auction trackers donut.build/items/<item_id> and donut.coflnet.com first; ")
					.append("ignore sites that sell items for real money like eldorado.gg, ebay, kinguin, odealo, gameboost: those are dollar prices, not in-game money, and real-money trading is against server rules), ")
					.append("DonutSMP wiki pages, commands, updates. Only look things up when it helps; say in a few words where the information came from ")
					.append("(for example \"the DonutSMP wiki says\"), no links or source lists, and keep the reply short.\n\n");
		}
		laps.lap("rules");
		String notes = memory.read();
		prompt.append("[Your notebook]\n").append(notes.isEmpty() ? "(empty)" : notes).append("\n\n");
		laps.lap("notebook");
		if (deathTip && deathSnapshot != null) {
			prompt.append("[Game info at the moment of death]\n").append(deathSnapshot).append('\n');
			prompt.append("[What happened just before, oldest first]\n").append(perception.describeEvents(15)).append('\n');
		} else {
			prompt.append("[Game info]\n").append(GameContext.describe(mc)).append('\n');
			laps.lap("game info");
			prompt.append("[Waypoints on this server]\n").append(waypoints.describe(mc)).append('\n');
			laps.lap("waypoints");
			prompt.append("[Recent events, oldest first]\n").append(perception.describeEvents(12)).append('\n');
			laps.lap("events");
			String tab = ABOUT_PLAYERS.matcher(question).find() ? perception.describeTabList(mc) : null;
			if (tab != null) prompt.append("[Tab list]\n").append(tab).append('\n');
			laps.lap("tab list");
			if (schematics.isLoaded() || ABOUT_BUILDING.matcher(question).find()) prompt.append("[Schematics]\n").append(schematics.describe(mc)).append('\n');
			laps.lap("schematics");
			String sidebar = GameContext.describeSidebar(mc);
			if (sidebar != null) prompt.append("[Scoreboard sidebar]\n").append(sidebar).append('\n');
			laps.lap("scoreboard");
			if (GameContext.enderChest() != null && GameContext.describeMenu(mc) == null && ABOUT_STORAGE.matcher(question).find()) {
				prompt.append("[Ender chest, as last seen]\n").append(GameContext.enderChest()).append('\n');
			}
			if (ABOUT_MODS.matcher(question).find()) prompt.append("[Installed mods]\n").append(GameContext.describeMods()).append("\n\n");
			String commands = config.suggestCommands && ABOUT_COMMANDS.matcher(question).find() ? GameContext.describeCommands(mc) : null;
			if (commands != null) prompt.append("[Commands this server allows]\n").append(commands).append("\n\n");
			laps.lap("mods and commands");
			String menu = followUp ? null : GameContext.describeMenu(mc);
			if (menu != null) prompt.append("[Open menu: what the player is looking at]\n").append(menu).append('\n');
			laps.lap("open menu");
		}
		if (config.sendRecentChat) {
			var lines = context.recentChat();
			if (!lines.isEmpty()) {
				prompt.append("[Recent chat, oldest first]\n");
				lines.forEach(l -> prompt.append(l).append('\n'));
				prompt.append('\n');
			}
		}
		laps.lap("chat");

		if (config.sendScreenshot && mc.level != null && !deathTip && !followUp && WANTS_SCREENSHOT.matcher(question).find()) {
			Path file = workDir.resolve("screen.png");
			try {
				Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), 2, image -> CompletableFuture.runAsync(() -> {
					boolean ok = save(image, file);
					if (ok) prompt.append("[Screenshot]\nWhat the player sees right now is saved at ./screen.png\n\n");
					finishPrompt(mc, prompt, question, false);
				}, Async.POOL));
				laps.lap("screenshot");
				return;
			} catch (Exception e) {
				LOG.warn("Screenshot failed", e);
			}
		}
		finishPrompt(mc, prompt, question, deathTip);
		laps.lap("starting Claude");
	}

	private static boolean save(NativeImage image, Path file) {
		try (image) {
			Files.createDirectories(file.getParent());
			image.writeToFile(file);
			return true;
		} catch (Exception e) {
			LOG.warn("Could not save screenshot", e);
			return false;
		}
	}

	private void finishPrompt(Minecraft mc, StringBuilder prompt, String question, boolean deathTip) {
		synchronized (history) {
			if (!history.isEmpty()) {
				prompt.append("[Conversation so far, oldest first]\n");
				history.forEach(h -> prompt.append(h).append('\n'));
				prompt.append('\n');
			}
		}
		prompt.append(deathTip ? "[Event]\n" : "[Player says]\n").append(question).append('\n');
		bridge.ask(prompt.toString(), raw -> mc.execute(() -> {
			long t0 = System.nanoTime();
			try {
				handleReply(mc, raw, question, deathTip);
			} finally {
				long ms = (System.nanoTime() - t0) / 1_000_000;
				lastTimings += "; handling the reply " + ms + " ms";
				if (ms > 150) {
					LOG.warn("Handling the reply took {} ms", ms);
					chat(mc, Component.literal("[Claude debug] Handling the reply froze the game for " + ms + " ms. Tell Claude Code.").withStyle(ChatFormatting.DARK_GRAY));
				}
			}
		}), err -> mc.execute(() -> {
			followUp = false;
			companion.setThinking(false);
			mc.gui.hud.setOverlayMessage(Component.empty(), false);
			chat(mc, error(err));
		}));
	}

	private void handleReply(Minecraft mc, String raw, String question, boolean deathTip) {
		{
			companion.setThinking(false);
			mc.gui.hud.setOverlayMessage(Component.empty(), false);
			boolean noActions = deathTip || followUp;
			boolean placing = orderFollowUp && !deathTip;
			followUp = false;
			orderFollowUp = false;
			String reply = handleTags(mc, raw, !noActions, placing);
			synchronized (history) {
				String asked = deathTip ? "(I died)" : question.startsWith("(Price check") ? "(price check)" : clip(question, 300);
				history.addLast("Player: " + asked + "\nYou: " + clip(reply, 400));
				while (history.size() > HISTORY) history.removeFirst();
			}
			if (reply.isBlank()) return;
			chat(mc, Component.literal(deathTip ? "[Claude tip] " : "[Claude] ").withStyle(ChatFormatting.AQUA)
					.append(Component.literal(reply).withStyle(ChatFormatting.WHITE)));
			if (config.voiceReplies) voice.speak(reply);
		}
	}

	/** Acts on Claude's tags and returns the reply without them. */
	private String handleTags(Minecraft mc, String reply, boolean allowCommands, boolean allowOrders) {
		Matcher m = TAG.matcher(reply);
		List<String[]> orderAsks = new ArrayList<>();
		List<OrderBot.Order> placeOrders = new ArrayList<>();
		boolean opened = false;
		List<String> priceRequests = new ArrayList<>();
		int remembered = 0;
		while (m.find()) {
			String kind = m.group(1).toUpperCase(Locale.ROOT);
			String value = m.group(2) == null ? "" : m.group(2).strip();
			switch (kind) {
				case "REMEMBER" -> {
					memory.remember(value);
					remembered++;
				}
				case "FORGET" -> memory.forget(value);
				case "AH", "ORDERS" -> {
					if (allowCommands && !opened && config.menuCommands && !value.isBlank()) {
						// Stop the player first, then open it on a later tick.
						pendingOpenCommand = kind.equals("AH") ? config.ahCommand : config.ordersCommand;
						pendingOpenItem = value;
						pendingOpenTicks = 0;
						opened = true;
					}
				}
				case "SCHEMATIC_LOAD", "SCHEMATIC_MOVE", "SCHEMATIC_ROTATE", "SCHEMATIC_LAYER", "SCHEMATIC_UNLOAD" -> {
					if (allowCommands) chat(mc, say(schematicTag(mc, kind, value)));
				}
				case "PRICE" -> {
					if (allowCommands && config.menuCommands) {
						for (String item : value.split("\\s*(,|;|\\band\\b)\\s*")) if (!item.isBlank()) priceRequests.add(item);
					}
				}
				case "WAYPOINT_ADD", "WAYPOINT_EDIT", "WAYPOINT_DELETE" -> chat(mc, say(waypointTag(mc, kind, value)));
				case "ORDER" -> {
					if (allowCommands && config.menuCommands) {
						for (String one : value.split("\\s*;\\s*")) {
							String[] f = one.split("\\s*,\\s*");
							if (f.length < 2 || f[0].isBlank() || orderAsks.size() >= 2) continue;
							long n = (long) parseMoney(f[1]);
							if (n < 1 || n > 1_000_000) continue;
							orderAsks.add(new String[] {f[0].strip(), Long.toString(n), f.length > 2 ? f[2].strip() : ""});
						}
					}
				}
				case "ORDER_PLACE" -> {
					if (allowOrders && placeOrders.size() < 2) {
						String[] f = value.split("\\s*,\\s*");
						if (f.length >= 3) {
							long n = (long) parseMoney(f[1]);
							double each = parseMoney(f[2]);
							if (n >= 1 && n <= 1_000_000 && each > 0) placeOrders.add(new OrderBot.Order(f[0].strip(), itemName(f[0]), (int) n, each));
						}
					}
				}
				case "COMMAND" -> {
					if (allowCommands && config.suggestCommands) offerCommand(mc, value);
				}
				default -> { }
			}
		}
		if (!placeOrders.isEmpty()) offerOrders(mc, placeOrders);
		if (!orderAsks.isEmpty() && priceItem == null && !orderBot.busy()) {
			if (config.ordersCommand.isBlank()) {
				chat(mc, error("Set an orders command in Claude settings first."));
			} else {
				pendingOpenCommand = null;
				orderRequest = orderAsks;
				List<String> ids = new ArrayList<>();
				for (String[] o : orderAsks) ids.add(o[0].replace('_', ' '));
				startPriceCheck(mc, ids, true);
				priceRequests.clear();
			}
		}
		if (!priceRequests.isEmpty() && priceItem == null && !orderBot.busy()) {
			pendingOpenCommand = null; // a price check opens its own menus
			startPriceCheck(mc, priceRequests);
		}
		if (remembered > 0) mc.gui.hud.setOverlayMessage(say("Saved to my notebook"), false);
		String text = TAG.matcher(reply).replaceAll("");
		// Web answers often end with a "Sources:" list of links: fine on a page, bad in chat and read aloud.
		text = text.replaceAll("(?is)\\n\\s*\\**sources?\\**:.*$", "");
		text = text.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)]+)\\)", "$1"); // [name](link) -> name
		text = text.replace("`", "").replace("**", "").replace("__", "");
		return text.replaceAll("[ \\t]{2,}", " ").strip();
	}

	/** Shows Claude's suggested command with Run / Cancel; nothing is sent until you confirm. */
	private void offerCommand(Minecraft mc, String command) {
		String cmd = command.replaceAll("[\\r\\n]", " ").strip();
		if (cmd.startsWith("/")) cmd = cmd.substring(1);
		if (cmd.isEmpty() || cmd.length() > 100) return;
		pendingCommand = cmd;
		pendingCommandUntil = System.currentTimeMillis() + 30_000;
		String key = confirmKey.getTranslatedKeyMessage().getString();
		MutableComponent run = Component.literal("[Run]").withStyle(s -> s.withColor(ChatFormatting.GREEN).withBold(true)
				.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/claude yes"))
				.withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(Component.literal("Run /" + pendingCommand))));
		MutableComponent cancel = Component.literal("[Cancel]").withStyle(s -> s.withColor(ChatFormatting.RED)
				.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/claude no")));
		chat(mc, say("Run ").append(Component.literal("/" + cmd).withStyle(ChatFormatting.YELLOW))
				.append(Component.literal("? Press " + key + " or ").withStyle(ChatFormatting.GRAY))
				.append(run).append(Component.literal(" ")).append(cancel));
	}

	/** Shows the orders Claude priced with the total; nothing is ordered until you press Y or click [Order]. */
	private void offerOrders(Minecraft mc, List<OrderBot.Order> orders) {
		pendingOrders = orders;
		pendingOrdersUntil = System.currentTimeMillis() + 60_000;
		double total = 0;
		List<String> parts = new ArrayList<>();
		for (OrderBot.Order o : orders) {
			parts.add(o.amount() + " " + o.name() + " at " + OrderBot.money(o.price()) + " each (" + OrderBot.money(o.total()) + ")");
			total += o.total();
		}
		String key = confirmKey.getTranslatedKeyMessage().getString();
		MutableComponent go = Component.literal("[Order]").withStyle(s -> s.withColor(ChatFormatting.GREEN).withBold(true)
				.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/claude yes")));
		MutableComponent cancel = Component.literal("[Cancel]").withStyle(s -> s.withColor(ChatFormatting.RED)
				.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/claude no")));
		chat(mc, say("Place buy order" + (orders.size() > 1 ? "s" : "") + ": " + String.join("; ", parts) + ". Total ")
				.append(Component.literal(OrderBot.money(total)).withStyle(ChatFormatting.YELLOW))
				.append(Component.literal(" (plus the server's order tax). Press " + key + " or ").withStyle(ChatFormatting.GRAY))
				.append(go).append(Component.literal(" ")).append(cancel));
	}

	/** Y / [Run] / [Order]: the orders waiting for you, else the suggested command. */
	private void confirm(Minecraft mc) {
		if (pendingOrders != null) {
			List<OrderBot.Order> orders = pendingOrders;
			pendingOrders = null;
			if (orderBot.busy() || priceItem != null) {
				chat(mc, error("I'm still busy with the last order or price check. Ask again in a moment."));
				return;
			}
			pendingOpenCommand = null;
			orderBot.start(mc, orders);
		} else if (pendingCommand != null) {
			runPendingCommand(mc);
		}
	}

	private void cancelOrders(Minecraft mc) {
		pendingOrders = null;
		orderRequest = null;
		orderFollowUp = false;
		orderBot.cancel(mc, null);
	}

	/** "150", "1.5k", "$2,000", "64" -> the number, or -1. */
	static double parseMoney(String text) {
		Matcher m = Pattern.compile("(\\d[\\d,]*(?:\\.\\d+)?)\\s*([kKmMbB])?").matcher(text == null ? "" : text);
		if (!m.find()) return -1;
		double v = Double.parseDouble(m.group(1).replace(",", ""));
		String suffix = m.group(2) == null ? "" : m.group(2).toLowerCase(Locale.ROOT);
		return v * switch (suffix) { case "k" -> 1e3; case "m" -> 1e6; case "b" -> 1e9; default -> 1; };
	}

	/** The item's English name from its id ("iron_ingot" -> "Iron Ingot"). */
	private static String itemName(String id) {
		String clean = id.toLowerCase(Locale.ROOT).strip().replace(' ', '_');
		Identifier key = Identifier.tryParse(clean.contains(":") ? clean : "minecraft:" + clean);
		if (key != null) {
			var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(key);
			if (item.isPresent() && item.get() != net.minecraft.world.item.Items.AIR) return new net.minecraft.world.item.ItemStack(item.get()).getHoverName().getString();
		}
		StringBuilder b = new StringBuilder();
		for (String w : clean.replace(':', ' ').replace('_', ' ').split(" ")) {
			if (w.isEmpty() || w.equals("minecraft")) continue;
			b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1)).append(' ');
		}
		return b.toString().strip();
	}

	private void runPendingCommand(Minecraft mc) {
		String cmd = pendingCommand;
		pendingCommand = null;
		if (cmd == null || mc.getConnection() == null) return;
		chat(mc, say("Running /" + cmd));
		mc.getConnection().sendCommand(cmd);
	}

	/** Everything the companion currently knows, for /claude debug. */
	private List<String> debugLines(Minecraft mc) {
		List<String> out = new ArrayList<>();
		if (mc.player == null || mc.level == null) {
			out.add("Join a world to see what I detect.");
			return out;
		}
		java.util.function.BiConsumer<String, String> section = (title, text) -> {
			out.add("[" + title + "]");
			if (text == null || text.isBlank()) out.add("  (nothing)");
			else for (String l : text.strip().split("\n")) out.add("  " + l);
			out.add("");
		};
		section.accept("Last question (time on the game thread)", lastTimings);
		section.accept("Game state", GameContext.describe(mc));
		section.accept("Perception", String.join("\n", perception.stateLines()));
		section.accept("Recent events, oldest first", perception.describeEvents(60));
		section.accept("Scoreboard sidebar", GameContext.describeSidebar(mc));
		section.accept("Tab list", perception.describeTabList(mc));
		section.accept("Recent chat", String.join("\n", context.recentChat()));
		section.accept("Waypoints", waypoints.describe(mc));
		section.accept("Schematics", schematics.describe(mc));
		section.accept("Ender chest, as last seen", GameContext.enderChest());
		section.accept("Installed mods", GameContext.describeMods());
		String commands = GameContext.describeCommands(mc);
		section.accept("Server commands", commands);
		return out;
	}

	/** Carries out a schematic tag from Claude and returns what happened. */
	private String schematicTag(Minecraft mc, String kind, String value) {
		String[] parts = value.split("\\|", -1);
		for (int i = 0; i < parts.length; i++) parts[i] = parts[i].strip();
		switch (kind) {
			case "SCHEMATIC_LOAD" -> {
				BlockPos at = parts.length > 1 ? Waypoints.parsePos(parts[1]) : null;
				return schematics.load(mc, parts[0], at);
			}
			case "SCHEMATIC_MOVE" -> {
				BlockPos to = Waypoints.parsePos(parts[0]);
				if (to == null && mc.player != null) to = mc.player.blockPosition();
				return to == null ? "Where should it go?" : schematics.move(to);
			}
			case "SCHEMATIC_ROTATE" -> {
				int degrees = 90;
				try {
					if (!parts[0].isEmpty()) degrees = Integer.parseInt(parts[0].replaceAll("[^0-9-]", ""));
				} catch (NumberFormatException ignored) {
				}
				return schematics.rotate(Math.floorDiv(degrees, 90));
			}
			case "SCHEMATIC_LAYER" -> {
				String v = parts[0].toLowerCase(Locale.ROOT);
				if (v.isEmpty() || v.equals("all")) return schematics.layer(null);
				if (v.equals("up") || v.equals("next")) return schematics.stepLayer(1);
				if (v.equals("down")) return schematics.stepLayer(-1);
				try {
					return schematics.layer(Integer.parseInt(v.replaceAll("[^0-9-]", "")));
				} catch (NumberFormatException e) {
					return "Which layer? Give a y level or all.";
				}
			}
			default -> {
				return schematics.unload();
			}
		}
	}

	/** Carries out a waypoint tag from Claude and returns what happened. */
	private String waypointTag(Minecraft mc, String kind, String value) {
		String[] parts = value.split("\\|", -1);
		for (int i = 0; i < parts.length; i++) parts[i] = parts[i].strip();
		String name = parts[0];
		switch (kind) {
			case "WAYPOINT_ADD" -> {
				Waypoints.Shape shape = parts.length > 1 ? Waypoints.parseShape(parts[1]) : null;
				if (shape == null) shape = Waypoints.Shape.single(markedBlock(mc));
				String color = parts.length > 2 ? parts[2].toLowerCase(Locale.ROOT) : null;
				return waypoints.add(mc, name, shape, color);
			}
			case "WAYPOINT_EDIT" -> {
				String newName = parts.length > 1 && !parts[1].equals("-") ? parts[1] : null;
				Waypoints.Shape pos = parts.length > 2 && !parts[2].equals("-") ? Waypoints.parseShape(parts[2]) : null;
				String color = parts.length > 3 && !parts[3].equals("-") ? parts[3].toLowerCase(Locale.ROOT) : null;
				return waypoints.edit(mc, name, newName, pos, color);
			}
			default -> {
				return waypoints.delete(mc, name);
			}
		}
	}

	/** The block you're looking at (within reach), or else the block you're standing on. */
	private static BlockPos markedBlock(Minecraft mc) {
		if (mc.hitResult instanceof BlockHitResult bh && mc.hitResult.getType() == HitResult.Type.BLOCK) return bh.getBlockPos();
		return mc.player == null ? BlockPos.ZERO : mc.player.blockPosition().below();
	}

	/** Runs the auction house / orders command for an item, if the item name is plain text. */
	private boolean openMarket(Minecraft mc, String template, String item) {
		String clean = item.replaceAll("[^A-Za-z0-9 _'\\-]", "").replaceAll("\\s+", " ").strip();
		if (clean.isEmpty() || clean.length() > 40 || mc.getConnection() == null || mc.player == null) return false;
		String cmd = template.strip();
		if (cmd.startsWith("/")) cmd = cmd.substring(1);
		cmd = cmd.replace("{item}", clean.toLowerCase(Locale.ROOT)).strip();
		if (cmd.isEmpty()) return false;
		chat(mc, say("Opening /" + cmd));
		mc.getConnection().sendCommand(cmd);
		return true;
	}

	static void openFolder(Path dir) {
		try {
			Files.createDirectories(dir);
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			if (os.contains("win")) new ProcessBuilder("explorer.exe", dir.toString()).start();
			else if (os.contains("mac")) new ProcessBuilder("open", dir.toString()).start();
			else new ProcessBuilder("xdg-open", dir.toString()).start();
		} catch (Exception e) {
			LOG.warn("Could not open {}", dir, e);
		}
	}

	static void openFile(Path file) {
		try {
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			if (os.contains("win")) new ProcessBuilder("notepad.exe", file.toString()).start();
			else if (os.contains("mac")) new ProcessBuilder("open", "-t", file.toString()).start();
			else new ProcessBuilder("xdg-open", file.toString()).start();
		} catch (Exception e) {
			LOG.warn("Could not open {}", file, e);
		}
	}

	private static void chat(Minecraft mc, Component c) {
		if (mc.gui != null) mc.gui.hud.getChat().addClientSystemMessage(c);
	}

	static MutableComponent sayLine(String text) {
		return say(text);
	}

	private static MutableComponent say(String text) {
		return Component.literal("[Claude] ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal(text).withStyle(ChatFormatting.GRAY));
	}

	private static MutableComponent error(String text) {
		return Component.literal("[Claude] ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal(text).withStyle(ChatFormatting.RED));
	}
}
