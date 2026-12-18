package dev.claudecompanion;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.phys.Vec3;

/**
 * A floating companion that exists only on this client. It is added to the client's own copy
 * of the world with an id the server never uses, can't be clicked or hit (so no packet about it
 * is ever sent), and never pushes the player.
 */
public final class Companion {
	private static final int ENTITY_ID = -1_742_001;

	private Allay allay;
	private ClientLevel spawnedIn;
	private int age;
	private boolean thinking;

	public void setThinking(boolean thinking) {
		this.thinking = thinking;
		if (allay != null) allay.setDancing(thinking);
	}

	/** Called every client tick. */
	public void tick(Minecraft mc, boolean enabled) {
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (!enabled || level == null || player == null) {
			remove();
			return;
		}
		if (allay == null || spawnedIn != level || allay.isRemoved()) {
			remove();
			spawn(level, player);
		}
		age++;

		// Float beside the player's right shoulder, a little behind, bobbing gently.
		float yaw = player.getYRot() * Mth.DEG_TO_RAD;
		Vec3 forward = new Vec3(-Mth.sin(yaw), 0, Mth.cos(yaw));
		Vec3 right = new Vec3(-forward.z, 0, forward.x);
		double bob = Math.sin(age * 0.08) * 0.12;
		Vec3 target = player.position()
				.add(right.scale(1.3))
				.add(forward.scale(-0.5))
				.add(0, player.getBbHeight() * 0.85 + bob, 0);

		Vec3 now = allay.position();
		Vec3 next = now.distanceTo(target) > 10 ? target : now.add(target.subtract(now).scale(0.2));
		allay.setPos(next.x, next.y, next.z);

		// Look at the player while thinking, otherwise look where the player looks.
		float faceYaw;
		float facePitch;
		if (thinking) {
			Vec3 toPlayer = player.getEyePosition().subtract(next);
			faceYaw = (float) (Mth.atan2(toPlayer.z, toPlayer.x) * Mth.RAD_TO_DEG) - 90f;
			facePitch = (float) -(Mth.atan2(toPlayer.y, toPlayer.horizontalDistance()) * Mth.RAD_TO_DEG);
		} else {
			faceYaw = player.getYRot();
			facePitch = player.getXRot() * 0.5f;
		}
		allay.setYRot(faceYaw);
		allay.setXRot(facePitch);
		allay.setYHeadRot(faceYaw);
		allay.setYBodyRot(faceYaw);
	}

	private void spawn(ClientLevel level, LocalPlayer player) {
		allay = new Allay(EntityTypes.ALLAY, level) {
			@Override
			protected void pushEntities() {
				// Never push the player: that would move them on this client only.
			}

			@Override
			public boolean isPushable() {
				return false;
			}

			@Override
			public boolean isPickable() {
				// The crosshair goes through it, so you can't attack or use it by accident.
				return false;
			}

			@Override
			public boolean isAttackable() {
				return false;
			}

			@Override
			public boolean canBeHitByProjectile() {
				return false;
			}
		};
		allay.setId(ENTITY_ID);
		allay.setNoGravity(true);
		allay.noPhysics = true;
		allay.setSilent(true);
		allay.setCustomName(Component.literal("Claude").withStyle(ChatFormatting.AQUA));
		allay.setCustomNameVisible(true);
		allay.setDancing(thinking);
		Vec3 p = player.position().add(0, player.getBbHeight(), 0);
		allay.snapTo(p.x, p.y, p.z, player.getYRot(), 0);
		level.addEntity(allay);
		spawnedIn = level;
	}

	public void remove() {
		if (allay != null && spawnedIn != null && !allay.isRemoved()) {
			spawnedIn.removeEntity(allay.getId(), Entity.RemovalReason.DISCARDED);
		}
		allay = null;
		spawnedIn = null;
	}
}
