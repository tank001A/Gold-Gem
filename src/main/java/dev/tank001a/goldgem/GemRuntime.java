package dev.tank001a.goldgem;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.ColorParticleOption;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.util.Prediction;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Server-only runtime for non-combat GOLD GEM effects.
 *
 * Midas Touch checks the inventory count only while the relic is held in the
 * offhand. The first active tick records a baseline, so apples already in the
 * inventory are never converted merely because the player equipped the relic.
 */
public final class GemRuntime {
    private static final Map<UUID, Integer> APPLE_BASELINES = new HashMap<>();

    private GemRuntime() {
    }

    public static void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID playerId = player.getUUID();

            if (!GoldGem.isGoldGem(player.getOffhandItem())) {
                // Effects stop immediately when the relic is no longer in the offhand.
                APPLE_BASELINES.remove(playerId);
                continue;
            }

            Inventory inventory = player.getInventory();
            int currentAppleCount = countApples(inventory);
            Integer previousAppleCount = APPLE_BASELINES.putIfAbsent(playerId, currentAppleCount);

            if (previousAppleCount != null && currentAppleCount > previousAppleCount) {
                int newlyAdded = currentAppleCount - previousAppleCount;
                convertNewApples(player, inventory, newlyAdded);
            }

            // Store the post-conversion count to prevent converted apples being processed again.
            APPLE_BASELINES.put(playerId, countApples(inventory));
        }

        // Remove disconnected players from the small runtime cache.
        APPLE_BASELINES.keySet().removeIf(id ->
            server.getPlayerList().getPlayer(id) == null
        );
    }

    private static int countApples(Inventory inventory) {
        int count = 0;
        int slots = Math.min(36, inventory.getContainerSize());
        for (int slot = 0; slot < slots; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.is(Items.APPLE)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static void convertNewApples(ServerPlayer player, Inventory inventory, int amount) {
        int remaining = amount;

        // Remove only the newly acquired apples; existing apples were included in the baseline.
        int slots = Math.min(36, inventory.getContainerSize());
        for (int slot = 0; slot < slots && remaining > 0; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.is(Items.APPLE)) {
                continue;
            }

            int removed = Math.min(remaining, stack.getCount());
            stack.shrink(removed);
            remaining -= removed;

            if (stack.isEmpty()) {
                inventory.setItem(slot, ItemStack.EMPTY);
            }
        }

        if (remaining <= 0) {
            int enchanted = 0;
            int golden = 0;

            for (int i = 0; i < amount; i++) {
                if (ThreadLocalRandom.current().nextDouble() < 0.03) {
                    enchanted++;
                } else {
                    golden++;
                }
            }

            addOrDrop(player, inventory, new ItemStack(Items.GOLDEN_APPLE, golden));
            addOrDrop(player, inventory, new ItemStack(Items.ENCHANTED_GOLDEN_APPLE, enchanted));
            if (player.level() instanceof ServerLevel level) {
                for (int i = 0; i < 36; i++) {
                    double angle = Math.PI * 2.0 * i / 36.0;
                    double x = player.getX() + Math.cos(angle) * 0.9;
                    double z = player.getZ() + Math.sin(angle) * 0.9;
                    level.sendParticles(ColorParticleOption.create(ParticleTypes.ENTITY_EFFECT,
                        i % 3 == 0 ? 0xFFFFFF : 0xFFD700), x, player.getY() + 1.0, z,
                        1, 0, 0, 0, 0);
                }
                level.sendParticles(ParticleTypes.END_ROD, player.getX(), player.getY() + 1.0,
                    player.getZ(), 18, 0.45, 0.8, 0.45, 0.025);
                player.playSound(net.minecraft.sounds.SoundEvents.AMETHYST_BLOCK_CHIME, 0.8F, 1.25F);
            }
        }
    }

    private static void addOrDrop(ServerPlayer player, Inventory inventory, ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }

        if (!inventory.add(stack)) {
            player.drop(stack, false, Prediction.SERVER_ONLY);
        }
    }
}
