package dev.claudecompanion;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * A see-through "please wait" screen shown while the mod stops you before opening a server menu.
 * Any open screen makes Minecraft stop reading the movement keys, so holding W can't keep you walking,
 * and the server's menu simply replaces it. Esc cancels; it closes itself if no menu shows up.
 */
public final class HoldScreen extends Screen {
	private final Runnable onCancel;
	private int age;

	public HoldScreen(String text, Runnable onCancel) {
		super(Component.literal(text));
		this.onCancel = onCancel;
	}

	@Override
	public void tick() {
		if (++age > 120 && minecraft != null && minecraft.gui.screen() == this) minecraft.gui.setScreen(null);
	}

	@Override
	public void onClose() {
		super.onClose();
		if (onCancel != null) onCancel.run();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		super.extractRenderState(g);
		g.centeredText(font, "[Claude] " + title.getString(), width / 2, height / 2 - 10, 0xFF55FFFF);
		g.centeredText(font, "Esc to cancel", width / 2, height / 2 + 4, 0xFFAAAAAA);
	}
}
