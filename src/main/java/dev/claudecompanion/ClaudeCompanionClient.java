package dev.claudecompanion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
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
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;

public final class ClaudeCompanionClient implements ClientModInitializer {
	public static final String MOD_ID = "claude-companion";
	public static final Logger LOG = LoggerFactory.getLogger(MOD_ID);

	private Config config;
	private Path workDir;
	private ClaudeBridge bridge;
	private Voice voice;
	private final Companion companion = new Companion();
	private final GameContext context = new GameContext();

	private KeyMapping talkKey;
	private KeyMapping companionKey;

	private boolean openSettingsNextTick;

	/** A question waiting a few ticks so the chat screen has closed before the screenshot. */
	private String pendingQuestion;
	private int pendingTicks;

	@Override
	public void onInitializeClient() {
		config = Config.load(FabricLoader.getInstance().getConfigDir().resolve("claude-companion.properties"));
		workDir = FabricLoader.getInstance().getGameDir().resolve("claude-companion");
		ClaudeBridge.writeDefaultInstructions(workDir);
		bridge = new ClaudeBridge(config, workDir);
		voice = new Voice(config, msg -> {
			Minecraft mc = Minecraft.getInstance();
			mc.execute(() -> mc.gui.hud.setOverlayMessage(say(msg), false));
		});

		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
		talkKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claude-companion.talk", InputConstants.KEY_B, category));
		companionKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.claude-companion.companion", InputConstants.KEY_J, category));

		// "@claude ..." in chat goes to Claude and is never sent to the server.
		ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
			String question = stripPrefix(message);
			if (question == null) return true;
			ask(question);
			return false;
		});

		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) -> context.addChatLine(message.getString()));
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) context.addChatLine(message.getString());
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> dispatcher.register(command()));

		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
		ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> {
			if (screen instanceof PauseScreen pause && pause.showsPauseMenu()) addSettingsButton(screen);
		});
		ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> {
			voice.shutdown();
			bridge.cancel();
		});
	}

	private Screen settingsScreen(Screen parent) {
		return new ClaudeSettingsScreen(parent, config, voice, () -> {
			bridge.cancel();
			pendingQuestion = null;
			companion.setThinking(false);
		});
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
				.executes(c -> help(c))
				.then(ClientCommands.literal("help").executes(this::help))
				.then(toggle("voice", "Voice replies", v -> config.voiceReplies = v))
				.then(toggle("screen", "Sending screenshots", v -> config.sendScreenshot = v))
				.then(toggle("chat", "Sending recent chat", v -> config.sendRecentChat = v))
				.then(toggle("companion", "The companion", v -> config.showCompanion = v))
				.then(ClientCommands.literal("settings").executes(c -> {
					openSettingsNextTick = true;
					return 1;
				}))
				.then(ClientCommands.literal("stop").executes(c -> {
					voice.stopSpeaking();
					bridge.cancel();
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
		c.getSource().sendFeedback(say("Talk to me by typing  @claude <message>  in chat, or press "
				+ key + " to speak (hold it while you talk). Only you see my replies: nothing goes to the server. "
				+ "Settings: the Claude button in the pause menu, or /claude settings. /claude stop stops me talking."));
		return 1;
	}

	private void tick(Minecraft mc) {
		companion.tick(mc, config.showCompanion);

		if (openSettingsNextTick) {
			openSettingsNextTick = false;
			mc.gui.setScreen(settingsScreen(null));
		}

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
			boolean down = talkKey.isDown() && mc.gui.screen() == null;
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

		if (pendingQuestion != null && --pendingTicks <= 0) {
			String q = pendingQuestion;
			pendingQuestion = null;
			send(mc, q);
		}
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
		if (bridge.isBusy() || pendingQuestion != null) {
			chat(mc, error("I'm still thinking about your last message. Use /claude stop to cancel it."));
			return;
		}
		chat(mc, Component.literal("[You → Claude] ").withStyle(ChatFormatting.DARK_AQUA)
				.append(Component.literal(question).withStyle(ChatFormatting.GRAY)));
		voice.stopSpeaking();
		companion.setThinking(true);
		pendingQuestion = question;
		pendingTicks = 3;
	}

	private void send(Minecraft mc, String question) {
		mc.gui.hud.setOverlayMessage(say("Claude is thinking..."), false);
		StringBuilder prompt = new StringBuilder();
		prompt.append("[Game info]\n").append(GameContext.describe(mc)).append('\n');
		if (config.sendRecentChat) {
			var lines = context.recentChat();
			if (!lines.isEmpty()) {
				prompt.append("[Recent chat, oldest first]\n");
				lines.forEach(l -> prompt.append(l).append('\n'));
				prompt.append('\n');
			}
		}

		if (config.sendScreenshot && mc.level != null) {
			Path file = workDir.resolve("screen.png");
			try {
				Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), 2, image -> CompletableFuture.runAsync(() -> {
					boolean ok = save(image, file);
					if (ok) prompt.append("[Screenshot]\nWhat the player sees right now is saved at ./screen.png\n\n");
					finishPrompt(mc, prompt, question);
				}));
				return;
			} catch (Exception e) {
				LOG.warn("Screenshot failed", e);
			}
		}
		finishPrompt(mc, prompt, question);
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

	private void finishPrompt(Minecraft mc, StringBuilder prompt, String question) {
		prompt.append("[Player says]\n").append(question).append('\n');
		bridge.ask(prompt.toString(), reply -> mc.execute(() -> {
			companion.setThinking(false);
			mc.gui.hud.setOverlayMessage(Component.empty(), false);
			chat(mc, Component.literal("[Claude] ").withStyle(ChatFormatting.AQUA)
					.append(Component.literal(reply).withStyle(ChatFormatting.WHITE)));
			if (config.voiceReplies) voice.speak(reply);
		}), err -> mc.execute(() -> {
			companion.setThinking(false);
			mc.gui.hud.setOverlayMessage(Component.empty(), false);
			chat(mc, error(err));
		}));
	}

	private static void chat(Minecraft mc, Component c) {
		if (mc.gui != null) mc.gui.hud.getChat().addClientSystemMessage(c);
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
