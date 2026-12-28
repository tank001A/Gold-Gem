package dev.tank001a.goldgem;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.ColorParticleOption;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Server-only Mark of the Beast state.
 *
 * Marks and per-target cooldowns are kept in memory for the current server
 * session. A marked target receives glowing for five Minecraft minutes.
 */
public final class MarkService {
    private static final long MARK_COOLDOWN_TICKS = 10L * 24_000L;
    private static final int GLOW_TICKS = 5 * 60 * 20;

    private static final Map<UUID, LinkedHashMap<UUID, Long>> MARKS = new HashMap<>();
    private static final Map<UUID, Map<UUID, Long>> COOLDOWNS = new HashMap<>();

    private MarkService() {
    }

    public static boolean mark(ServerPlayer marker, ServerPlayer target, MinecraftServer server) {
        if (marker.getUUID().equals(target.getUUID())) {
            marker.sendSystemMessage(Component.literal("You cannot mark yourself.").withStyle(ChatFormatting.RED));
            return false;
        }

        long now = server.overworld().getGameTime();
        Map<UUID, Long> personalCooldowns =
            COOLDOWNS.computeIfAbsent(marker.getUUID(), ignored -> new HashMap<>());

        long nextAvailable = personalCooldowns.getOrDefault(target.getUUID(), 0L);
        if (now < nextAvailable) {
            long remaining = nextAvailable - now;
            long days = Math.max(1L, (remaining + 24_000L - 1L) / 24_000L);
            marker.sendSystemMessage(
                Component.literal("That player is protected from another mark for " + days + " more Minecraft day(s).")
                    .withStyle(ChatFormatting.GOLD)
            );
            return false;
        }

        personalCooldowns.put(target.getUUID(), now + MARK_COOLDOWN_TICKS);
        MARKS.computeIfAbsent(marker.getUUID(), ignored -> new LinkedHashMap<>())
            .put(target.getUUID(), now);

        target.addEffect(new MobEffectInstance(MobEffects.GLOWING, GLOW_TICKS, 0, false, true, true));
        markVisual((ServerLevel) target.level(), target);
        marker.playSound(net.minecraft.sounds.SoundEvents.BEACON_ACTIVATE, 1.0F, 0.7F);

        giveCompassIfNeeded(marker);
        marker.sendSystemMessage(
            Component.literal("MARK CONFIRMED: " + target.getName().getString())
                .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
        );
        return true;
    }

    public static boolean isMarkedBy(ServerPlayer marker, ServerPlayer target) {
        return MARKS.getOrDefault(marker.getUUID(), new LinkedHashMap<>()).containsKey(target.getUUID());
    }

    public static List<ServerPlayer> getOnlineMarkedPlayers(ServerPlayer marker, MinecraftServer server) {
        List<ServerPlayer> online = new ArrayList<>();
        for (UUID targetId : MARKS.getOrDefault(marker.getUUID(), new LinkedHashMap<>()).keySet()) {
            ServerPlayer target = server.getPlayerList().getPlayer(targetId);
            if (target != null) {
                online.add(target);
            }
        }
        return online;
    }

    public static void showCompassMenu(ServerPlayer marker, MinecraftServer server) {
        List<ServerPlayer> targets = getOnlineMarkedPlayers(marker, server);
        marker.sendSystemMessage(Component.literal("✦ THE BEAST'S REGISTER ✦")
            .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));

        if (targets.isEmpty()) {
            marker.sendSystemMessage(Component.literal("No marked players are currently online.")
                .withStyle(ChatFormatting.GRAY));
            return;
        }

        marker.sendSystemMessage(Component.literal("Select a name to travel to their location:")
            .withStyle(ChatFormatting.WHITE));

        for (ServerPlayer target : targets) {
            String name = target.getGameProfile().name();
            Component option = Component.literal("  ◆ " + name)
                .setStyle(Style.EMPTY
                    .withColor(ChatFormatting.GOLD)
                    .withUnderlined(true)
                    .withClickEvent(new ClickEvent.RunCommand("/goldgem teleport " + name))
                    .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(
                        Component.literal("Teleport to " + name)
                    )));
            marker.sendSystemMessage(option);
        }
    }

    public static boolean teleportToMarked(ServerPlayer marker, ServerPlayer target) {
        if (!GoldGem.isGoldGem(marker.getOffhandItem())) {
            marker.sendSystemMessage(Component.literal("The GOLD GEM must be held in your offhand.")
                .withStyle(ChatFormatting.RED));
            return false;
        }
        if (!isMarkedBy(marker, target)) {
            marker.sendSystemMessage(Component.literal("That player is not in your register.")
                .withStyle(ChatFormatting.RED));
            return false;
        }

        if (marker.level().dimension() != target.level().dimension()) {
            marker.sendSystemMessage(Component.literal("That player is in another dimension.")
                .withStyle(ChatFormatting.RED));
            return false;
        }

        markVisual((ServerLevel) marker.level(), marker);
        marker.teleportTo(target.getX(), target.getY(), target.getZ());
        markVisual((ServerLevel) target.level(), marker);
        marker.playSound(net.minecraft.sounds.SoundEvents.ENDERMAN_TELEPORT, 1.0F, 0.55F);
        marker.sendSystemMessage(Component.literal("The GOLD GEM answers your command.")
            .withStyle(ChatFormatting.GOLD));
        return true;
    }


    /** A distinct gold-white sigil: two orbiting rings and a rising column. */
    private static void markVisual(ServerLevel level, ServerPlayer player) {
        Vec3 centre = player.position().add(0, 0.15, 0);
        for (int i = 0; i < 64; i++) {
            double angle = Math.PI * 2.0 * i / 64.0;
            double radius = 1.15;
            double x = centre.x + Math.cos(angle) * radius;
            double z = centre.z + Math.sin(angle) * radius;
            level.sendParticles(ColorParticleOption.create(ParticleTypes.ENTITY_EFFECT,
                i % 2 == 0 ? 0xFFD700 : 0xFFFFFF), x, centre.y, z, 1, 0, 0, 0, 0);
            if (i % 4 == 0) {
                double upperRadius = 0.72;
                level.sendParticles(ParticleTypes.END_ROD,
                    centre.x + Math.cos(-angle * 1.7) * upperRadius,
                    centre.y + 1.0 + i * 0.045,
                    centre.z + Math.sin(-angle * 1.7) * upperRadius,
                    1, 0, 0, 0, 0);
            }
        }
        for (int y = 0; y < 12; y++) {
            double angle = y * 0.8;
            level.sendParticles(ParticleTypes.WAX_ON,
                player.getX() + Math.cos(angle) * 0.25,
                player.getY() + y * 0.35,
                player.getZ() + Math.sin(angle) * 0.25,
                1, 0, 0, 0, 0);
        }
        level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF),
            player.getX(), player.getY() + 1.0, player.getZ(), 1, 0, 0, 0, 0);
    }

    public static boolean isGoldCompass(ItemStack stack) {
        if (stack.isEmpty() || !stack.is(Items.COMPASS)) {
            return false;
        }
        CustomData customData = stack.get(DataComponents.CUSTOM_DATA);
        return customData != null && customData.copyTag()
            .getBoolean("goldgem:mark_compass").orElse(false);
    }

    private static void giveCompassIfNeeded(ServerPlayer player) {
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            if (isGoldCompass(player.getInventory().getItem(slot))) {
                return;
            }
        }

        ItemStack compass = new ItemStack(Items.COMPASS);
        compass.set(DataComponents.CUSTOM_NAME,
            Component.literal("GOLD GEM Compass").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        compass.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);

        CompoundTag tag = new CompoundTag();
        tag.putBoolean("goldgem:mark_compass", true);
        compass.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        if (!player.getInventory().add(compass)) {
            player.drop(compass, false, net.minecraft.util.Prediction.SERVER_ONLY);
        }
    }
}
