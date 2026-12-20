package dev.claudecompanion;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Farm materials: every block the loaded schematic needs, with how many are still to place,
 * how many you carry and what's still missing. Counts refresh twice a second. Scroll with the mouse wheel.
 */
public final class MaterialsScreen extends Screen {
	private final Screen parent;
	private final Schematics schematics;
	private boolean onlyMissing;
	private List<Schematics.MaterialRow> rows = List.of();
	private long builtAt;
	private int scroll;
	private static final int ROW = 20;

	public MaterialsScreen(Screen parent, Schematics schematics) {
		super(Component.literal("Farm materials"));
		this.parent = parent;
		this.schematics = schematics;
	}

	@Override
	protected void init() {
		addRenderableWidget(CycleButton.booleanBuilder(Component.literal("Still missing"), Component.literal("Everything"), onlyMissing)
				.create(width / 2 - 154, height - 26, 150, 20, Component.literal("Show"), (b, v) -> {
					onlyMissing = v;
					scroll = 0;
					builtAt = 0;
				}));
		addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose()).bounds(width / 2 + 4, height - 26, 150, 20).build());
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(parent);
	}

	/** "3 stacks + 12", or just "40". */
	private static String amount(int n) {
		if (n < 64) return Integer.toString(n);
		int stacks = n / 64, rest = n % 64;
		return stacks + (stacks == 1 ? " stack" : " stacks") + (rest > 0 ? " + " + rest : "");
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		super.extractRenderState(g);
		Minecraft mc = Minecraft.getInstance();
		if (System.currentTimeMillis() - builtAt > 500) {
			rows = schematics.materialRows(mc);
			if (onlyMissing) rows = rows.stream().filter(r -> r.missing() > 0).toList();
			builtAt = System.currentTimeMillis();
		}
		if (!schematics.isLoaded()) {
			g.centeredText(font, "Farm materials", width / 2, 12, 0xFFFFFF55);
			g.centeredText(font, "No schematic is loaded.", width / 2, height / 2 - 20, 0xFFFFFFFF);
			g.centeredText(font, "Put a .litematic file in the folder (/claude schematic folder),", width / 2, height / 2 - 6, 0xFFAAAAAA);
			g.centeredText(font, "then type /claude schematic load <name> in chat.", width / 2, height / 2 + 6, 0xFFAAAAAA);
			return;
		}
		int[] p = schematics.progress();
		int pct = p[1] == 0 ? 0 : p[0] * 100 / p[1];
		g.centeredText(font, "Farm materials: " + schematics.name(), width / 2, 8, 0xFFFFFF55);
		g.centeredText(font, p[0] + " of " + p[1] + " blocks placed (" + pct + "%)", width / 2, 20, 0xFFAAAAAA);

		int listW = Math.min(420, width - 20);
		int x0 = (width - listW) / 2;
		int colLeft = x0 + listW - 210, colHave = x0 + listW - 140, colMissing = x0 + listW - 70;
		int top = 36;
		g.text(font, "Block", x0 + 22, top, 0xFFCCCCCC);
		g.text(font, "Left", colLeft, top, 0xFFCCCCCC);
		g.text(font, "Have", colHave, top, 0xFFCCCCCC);
		g.text(font, "Missing", colMissing, top, 0xFFCCCCCC);
		int listTop = top + 12, listBottom = height - 32;
		int visible = Math.max(1, (listBottom - listTop) / ROW);
		scroll = Math.max(0, Math.min(scroll, Math.max(0, rows.size() - visible)));
		if (rows.isEmpty()) {
			g.centeredText(font, onlyMissing ? "You have everything you need!" : "(empty)", width / 2, listTop + 20, 0xFF55FF55);
		}
		int missingTotal = 0;
		for (Schematics.MaterialRow r : rows) missingTotal += r.missing();
		int y = listTop;
		for (int i = scroll; i < rows.size() && i < scroll + visible; i++) {
			Schematics.MaterialRow r = rows.get(i);
			if (i % 2 == 0) g.fill(x0, y - 2, x0 + listW, y + ROW - 2, 0x30FFFFFF);
			ItemStack icon = new ItemStack(r.block().asItem());
			if (!icon.isEmpty() && icon.getItem() != Items.AIR) g.item(icon, x0 + 2, y);
			String name = r.block().getName().getString();
			int nameMax = colLeft - (x0 + 22) - 6;
			if (font.width(name) > nameMax) name = font.plainSubstrByWidth(name, nameMax - 6) + "..";
			int textY = y + 5;
			g.text(font, name, x0 + 22, textY, r.left() == 0 ? 0xFF77FF77 : 0xFFFFFFFF);
			g.text(font, r.left() == 0 ? "done" : amount(r.left()), colLeft, textY, 0xFFFFFFFF);
			g.text(font, amount(r.have()), colHave, textY, 0xFFAAAAAA);
			g.text(font, r.missing() == 0 ? "-" : amount(r.missing()), colMissing, textY, r.missing() == 0 ? 0xFF77FF77 : 0xFFFF7777);
			y += ROW;
		}
		String footer = missingTotal == 0 ? "Nothing missing" : "Missing in total: " + amount(missingTotal) + " (" + (missingTotal + 1727) / 1728 + " shulker box" + ((missingTotal + 1727) / 1728 == 1 ? "" : "es") + ")";
		g.text(font, footer, x0, listBottom - 2, missingTotal == 0 ? 0xFF77FF77 : 0xFFFFAA55);
		if (rows.size() > visible) {
			String more = (scroll + 1) + "-" + Math.min(rows.size(), scroll + visible) + " of " + rows.size() + " (scroll)";
			g.text(font, more, x0 + listW - font.width(more), listBottom - 2, 0xFF888888);
		}
	}

	@Override
	public boolean mouseScrolled(double x, double y, double dx, double dy) {
		scroll -= (int) Math.signum(dy) * 2;
		return true;
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
