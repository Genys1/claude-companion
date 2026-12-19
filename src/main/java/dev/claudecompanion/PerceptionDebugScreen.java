package dev.claudecompanion;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * /claude debug: everything the companion currently knows, as Claude would get it.
 * Text is rebuilt twice a second, not every frame. Scroll with the mouse wheel.
 */
public final class PerceptionDebugScreen extends Screen {
	private final Supplier<List<String>> source;
	private List<FormattedCharSequence> lines = List.of();
	private long builtAt;
	private int scroll;

	public PerceptionDebugScreen(Supplier<List<String>> source) {
		super(Component.literal("Claude Companion: what I can see"));
		this.source = source;
	}

	private void rebuild() {
		List<FormattedCharSequence> out = new ArrayList<>();
		int wrap = Math.max(100, width - 24);
		for (String line : source.get()) {
			if (line.isEmpty()) {
				out.add(FormattedCharSequence.EMPTY);
				continue;
			}
			boolean heading = line.startsWith("[");
			Component c = Component.literal(line).withStyle(heading ? net.minecraft.ChatFormatting.AQUA : net.minecraft.ChatFormatting.WHITE);
			out.addAll(font.split(c, wrap));
		}
		lines = out;
		builtAt = System.currentTimeMillis();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		super.extractRenderState(g);
		if (System.currentTimeMillis() - builtAt > 500) rebuild();
		g.centeredText(font, title.getString() + "  (scroll, Esc to close)", width / 2, 6, 0xFFFFFF55);
		int lineH = font.lineHeight + 1;
		int visible = Math.max(1, (height - 26) / lineH);
		scroll = Math.max(0, Math.min(scroll, Math.max(0, lines.size() - visible)));
		int y = 20;
		for (int i = scroll; i < lines.size() && i < scroll + visible; i++) {
			g.text(font, lines.get(i), 12, y, 0xFFFFFFFF);
			y += lineH;
		}
	}

	@Override
	public boolean mouseScrolled(double x, double y, double dx, double dy) {
		scroll -= (int) Math.signum(dy) * 3;
		return true;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
