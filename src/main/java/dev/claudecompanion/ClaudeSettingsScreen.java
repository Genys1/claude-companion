package dev.claudecompanion;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Claude's settings, opened from the button in the pause menu. */
public final class ClaudeSettingsScreen extends Screen {
	/** Installed Windows voices, looked up once per game launch. */
	private static List<String> voices;
	private static boolean lookingUpVoices;

	private final Screen parent;
	private final Config config;
	private final Voice voice;
	private final Runnable onStop;
	private final Memory memory;

	private java.util.function.Function<Screen, Screen> materials;

	/** Adds the "Farm materials" button, which opens this screen. */
	public ClaudeSettingsScreen withMaterials(java.util.function.Function<Screen, Screen> materials) {
		this.materials = materials;
		return this;
	}

	public ClaudeSettingsScreen(Screen parent, Config config, Voice voice, Memory memory, Runnable onStop) {
		super(Component.literal("Claude settings"));
		this.parent = parent;
		this.config = config;
		this.voice = voice;
		this.onStop = onStop;
		this.memory = memory;
	}

	@Override
	protected void init() {
		if (voices == null && !lookingUpVoices) {
			lookingUpVoices = true;
			Voice.listWindowsVoices(found -> minecraft.execute(() -> {
				voices = found;
				lookingUpVoices = false;
				if (minecraft.gui.screen() == this) rebuildWidgets();
			}));
		}

		int w = 150;
		int gap = 10;
		int left = width / 2 - w - gap / 2;
		int right = width / 2 + gap / 2;
		int y = topY();
		int row = 21;

		// Left column: voice.
		addRenderableWidget(CycleButton.onOffBuilder(config.voiceReplies)
				.create(left, y, w, 20, Component.literal("Voice replies"), (b, v) -> {
					config.voiceReplies = v;
					if (!v) voice.stopSpeaking();
					config.save();
				}));
		addRenderableWidget(new Slider(left, y + row, w, "Voice volume", config.voiceVolume / 100.0) {
			@Override
			String valueText() {
				return Math.round(value * 100) + "%";
			}

			@Override
			void apply() {
				config.voiceVolume = (int) Math.round(value * 100);
			}
		});
		addRenderableWidget(new Slider(left, y + row * 2, w, "Voice speed", (config.voiceRate + 10) / 20.0) {
			@Override
			String valueText() {
				int r = rate();
				return r == 0 ? "normal" : (r > 0 ? "+" : "") + r;
			}

			@Override
			void apply() {
				config.voiceRate = rate();
			}

			private int rate() {
				return (int) Math.round(value * 20) - 10;
			}
		});

		List<String> choices = new ArrayList<>(Voice.voiceChoices(voices));
		if (!choices.contains(config.voiceName)) choices.add(config.voiceName);
		CycleButton<String> voicePicker = addRenderableWidget(CycleButton.<String>builder(v -> Component.literal(Voice.voiceLabel(v)), config.voiceName)
				.withValues(choices)
				.create(left, y + row * 3, w, 20, Component.literal("Voice"), (b, v) -> {
					config.voiceName = v;
					config.save();
				}));
		voicePicker.setTooltip(Tooltip.create(Component.literal(
				"Natural voices sound much more human. Each one downloads once (about 60 MB) the first time it speaks."
						+ (voices == null ? " Looking up your Windows voices..." : ""))));

		addRenderableWidget(Button.builder(Component.literal("Test voice"), b -> {
			config.save();
			voice.speak("Hi! This is how I sound. Ask me anything by typing at Claude in chat.");
		}).bounds(left, y + row * 4, w, 20).build());

		// Right column: what Claude sees, the companion, and the rest.
		addRenderableWidget(CycleButton.onOffBuilder(config.sendScreenshot)
				.create(right, y, w, 20, Component.literal("Screenshots"), (b, v) -> {
					config.sendScreenshot = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("When on, Claude only takes a screenshot when you ask it to look: \"take a screenshot\", \"what is this?\", \"look at this\". Off: never.")));
		addRenderableWidget(CycleButton.onOffBuilder(config.sendRecentChat)
				.create(right, y + row, w, 20, Component.literal("Send chat"), (b, v) -> {
					config.sendRecentChat = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("Claude sees the last few chat lines with each question.")));
		addRenderableWidget(CycleButton.onOffBuilder(config.showCompanion)
				.create(right, y + row * 2, w, 20, Component.literal("Companion"), (b, v) -> {
					config.showCompanion = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("The floating Claude next to you. Only you can see it.")));
		addRenderableWidget(Button.builder(Component.literal("Edit personality"), b -> openPersonality())
				.bounds(right, y + row * 3, w, 20)
				.tooltip(Component.literal("Opens CLAUDE.md, where you can change how Claude talks."))
				.build());
		addRenderableWidget(Button.builder(Component.literal("Stop talking"), b -> {
			voice.stopSpeaking();
			onStop.run();
		}).bounds(right, y + row * 4, w, 20).build());

		addRenderableWidget(CycleButton.<String>builder(v -> Component.literal(v.equals("windows") ? "Windows (old)" : "Whisper"), config.speechEngine.equalsIgnoreCase("windows") ? "windows" : "whisper")
				.withValues("whisper", "windows")
				.create(left, y + row * 5, w, 20, Component.literal("Hearing"), (b, v) -> {
					config.speechEngine = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal(
						"Whisper: hold the talk key while you speak, let go to send. Much more accurate, runs on your PC, downloads once. Windows: the older built-in recognizer.")));
		addRenderableWidget(CycleButton.<String>builder(v -> Component.literal(v.equals("small.en") ? "Accurate" : "Fast"), "small.en".equals(config.whisperModel) ? "small.en" : "base.en")
				.withValues("base.en", "small.en")
				.create(right, y + row * 5, w, 20, Component.literal("Whisper"), (b, v) -> {
					config.whisperModel = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal(
						"Fast: 150 MB download, answers quickly. Accurate: 490 MB, understands you better but takes a few seconds longer.")));

		addRenderableWidget(CycleButton.onOffBuilder(config.deathTips)
				.create(left, y + row * 6, w, 20, Component.literal("Death tips"), (b, v) -> {
					config.deathTips = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("After you die, Claude gives one short tip for next time.")));
		addRenderableWidget(CycleButton.onOffBuilder(config.menuCommands)
				.create(right, y + row * 6, w, 20, Component.literal("Open AH/orders"), (b, v) -> {
					config.menuCommands = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal(
						"When you ask, Claude opens the auction house or orders searched for an item (/" + config.ahCommand + ", /" + config.ordersCommand + "). Only when you ask.")));
		addRenderableWidget(CycleButton.onOffBuilder(config.webAccess)
				.create(left, y + row * 7, w, 20, Component.literal("Web access"), (b, v) -> {
					config.webAccess = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal(
						"Claude may search the web and read pages, like price sites and the DonutSMP wiki. Answers that need it take 10-30 seconds. It can only read, never log in or buy.")));
		addRenderableWidget(Button.builder(Component.literal("Edit notebook"), b -> ClaudeCompanionClient.openFile(memory.file()))
				.bounds(right, y + row * 7, w, 20)
				.tooltip(Component.literal("Claude's notebook of prices, trades and things you asked it to remember."))
				.build());
		addRenderableWidget(CycleButton.onOffBuilder(config.showWaypoints)
				.create(left, y + row * 8, w, 20, Component.literal("Waypoints"), (b, v) -> {
					config.showWaypoints = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("Show waypoint highlights in the world. Ask Claude to add, change or delete waypoints, or use /claude waypoint add <name>.")));
		addRenderableWidget(CycleButton.onOffBuilder(config.suggestCommands)
				.create(right, y + row * 8, w, 20, Component.literal("Commands"), (b, v) -> {
					config.suggestCommands = v;
					config.save();
				})).setTooltip(Tooltip.create(Component.literal("Claude can suggest server commands (like /home or /sell). Each one only runs after you press Y or click Run.")));
		if (materials != null) {
			addRenderableWidget(Button.builder(Component.literal("Farm materials"), b -> minecraft.gui.setScreen(materials.apply(this)))
					.bounds(left, y + row * 9 + 4, w, 20)
					.tooltip(Component.literal("Blocks the loaded schematic still needs, and what you're missing."))
					.build());
			addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose())
					.bounds(right, y + row * 9 + 4, w, 20).build());
		} else {
			addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose())
					.bounds(width / 2 - 100, y + row * 9 + 4, 200, 20).build());
		}
	}

	private void openPersonality() {
		var file = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("claude-companion").resolve("CLAUDE.md");
		ClaudeBridge.writeDefaultInstructions(file.getParent());
		try {
			String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
			if (os.contains("win")) new ProcessBuilder("notepad.exe", file.toString()).start();
			else if (os.contains("mac")) new ProcessBuilder("open", "-t", file.toString()).start();
			else new ProcessBuilder("xdg-open", file.toString()).start();
		} catch (Exception e) {
			ClaudeCompanionClient.LOG.warn("Could not open {}", file, e);
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		super.extractRenderState(g);
		g.centeredText(font, title, width / 2, topY() - 14, 0xFFFFFFFF);
	}

	private int topY() {
		return Math.max(20, height / 2 - 112);
	}

	@Override
	public void onClose() {
		config.save();
		minecraft.gui.setScreen(parent);
	}

	/** A 0..1 slider that saves when you let go. */
	private abstract class Slider extends AbstractSliderButton {
		private final String label;

		Slider(int x, int y, int w, String label, double value) {
			super(x, y, w, 20, Component.empty(), Math.max(0, Math.min(1, value)));
			this.label = label;
			updateMessage();
		}

		abstract String valueText();

		abstract void apply();

		@Override
		protected void updateMessage() {
			setMessage(Component.literal(label + ": " + valueText()));
		}

		@Override
		protected void applyValue() {
			apply();
			config.save();
		}
	}
}
