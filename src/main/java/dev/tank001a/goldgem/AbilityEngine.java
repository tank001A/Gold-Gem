package dev.tank001a.goldgem;

import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.ColorParticleOption;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Prediction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Server-side gameplay abilities for GOLD GEM.
 *
 * This class deliberately keeps expensive world edits incremental and bounded.
 * It contains no client-only classes and therefore works with vanilla clients.
 */
public final class AbilityEngine {
    private static final long TICKS_PER_DAY = 24_000L;
    private static final Map<UUID, Long> misfortuneNext = new HashMap<>();
    private static final Map<UUID, Long> raylerCooldown = new HashMap<>();
    private static final Map<UUID, Long> blitzCooldown = new HashMap<>();
    private static final Map<UUID, Long> blitzLastUse = new HashMap<>();
    private static final Map<UUID, Integer> killStreak = new HashMap<>();
    private static final Map<UUID, Integer> bonusHearts = new HashMap<>();
    private static final Map<UUID, Beam> beams = new HashMap<>();
    private static final Map<UUID, Blitz> blitzes = new HashMap<>();
    private static final Map<UUID, FrozenProjectile> frozen = new HashMap<>();
    private static final Map<UUID, Long> ladderLastUse = new HashMap<>();
    private static final Random RANDOM = new Random();

    private AbilityEngine() {}

    public static void register() {
        AttackEntityCallback.EVENT.register((player, world, hand, target, hit) -> {
            if (!(player instanceof ServerPlayer attacker) || world.isClientSide()
                    || !GoldGem.isGoldGem(attacker.getOffhandItem())) {
                return InteractionResult.PASS;
            }

            if (attacker.getMainHandItem().is(Items.GOLDEN_APPLE)
                    && target instanceof ServerPlayer victim) {
                long now = serverLevel(attacker).getGameTime();
                if (now >= blitzCooldown.getOrDefault(attacker.getUUID(), 0L)) {
                    startBlitz(attacker, victim);
                    blitzCooldown.put(attacker.getUUID(), now + 5L * 60L * 20L);
                    return InteractionResult.SUCCESS;
                }
            }

            if (target instanceof ServerPlayer victim) {
                if (RANDOM.nextDouble() < 0.005) stealUtilityItem(attacker, victim);
            }

            if (target instanceof LivingEntity living && RANDOM.nextDouble() < 0.001) {
                float damage = (float) attacker.getAttributeValue(
                        net.minecraft.world.entity.ai.attributes.Attributes.ATTACK_DAMAGE);
                DamageSource source = attacker.damageSources().playerAttack(attacker);
                living.hurt(source, Math.max(1.0F, damage * 2.0F));
                if (living.level() instanceof ServerLevel serverLevel) {
                    serverLevel.sendParticles(ParticleTypes.FIREWORK,
                            living.getX(), living.getY() + living.getBbHeight() * 0.65,
                            living.getZ(), 1, 0.15, 0.15, 0.15, 0.0);
                }
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });

        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || level.isClientSide()
                    || !GoldGem.isGoldGem(serverPlayer.getOffhandItem())
                    || !serverPlayer.isShiftKeyDown()) {
                return InteractionResult.PASS;
            }

            ItemStack held = serverPlayer.getItemInHand(hand);
            long now = serverLevel(serverPlayer).getGameTime();

            if (held.isEmpty()) {
                long ready = raylerCooldown.getOrDefault(serverPlayer.getUUID(), 0L);
                if (now >= ready) {
                    Vec3 direction = serverPlayer.getLookAngle().normalize();
                    beams.put(serverPlayer.getUUID(), new Beam(serverPlayer.position(), direction, 300));
                    raylerCooldown.put(serverPlayer.getUUID(),
                            now + 3L * 60L * 60L * 20L);
                    serverPlayer.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                            "THE RAYLER HAS BEEN RELEASED").withStyle(net.minecraft.ChatFormatting.GOLD));
                    return InteractionResult.SUCCESS;
                }
            }
            if (held.is(Items.GOLDEN_CARROT)) {
                applyJacobsLadder(serverPlayer);
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });
    }

    public static void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            boolean active = GoldGem.isGoldGem(player.getOffhandItem());
            if (!active) {
                beams.remove(player.getUUID());
                blitzes.remove(player.getUUID());
                restoreProjectiles(player);
                removeBonusHearts(player);
                continue;
            }
            tickMisfortune(player);
            tickRayler(player);
            tickBlitz(player);
            tickProphecy(player);
        }
        frozen.entrySet().removeIf(e -> server.getPlayerList().getPlayer(e.getValue().owner) == null);
    }

    /** Call this from the server's player-death/kill event when the killer is known. */
    public static void onPlayerKill(ServerPlayer killer) {
        if (!GoldGem.isGoldGem(killer.getOffhandItem())) return;
        int streak = killStreak.merge(killer.getUUID(), 1, Integer::sum);
        if (streak >= 3) {
            killStreak.put(killer.getUUID(), 0);
            bonusHearts.put(killer.getUUID(), 0);
            applyBonusHearts(killer, 0);
            killer.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "GLUTTONY: your gained hearts have been consumed.").withStyle(net.minecraft.ChatFormatting.GOLD));
            return;
        }
        int gained = Math.min(10, bonusHearts.getOrDefault(killer.getUUID(), 0) + 1);
        bonusHearts.put(killer.getUUID(), gained);
        applyBonusHearts(killer, gained);
    }

    public static void onHolderDeath(ServerPlayer player) {
        killStreak.put(player.getUUID(), 0);
        bonusHearts.put(player.getUUID(), 0);
        applyBonusHearts(player, 0);
    }

    private static void applyBonusHearts(ServerPlayer player, int hearts) {
        // Vanilla health is restored to its base value when the relic is unequipped.
        var attribute = player.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH);
        if (attribute == null) return;
        attribute.removeModifier(Identifier.fromNamespaceAndPath("goldgem", "bonus_hearts"));
        if (hearts > 0) {
            attribute.addPermanentModifier(new net.minecraft.world.entity.ai.attributes.AttributeModifier(
                    Identifier.fromNamespaceAndPath("goldgem", "bonus_hearts"),
                    hearts * 2.0,
                    net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.ADD_VALUE));
        }
        player.setHealth(Math.min(player.getHealth(), player.getMaxHealth()));
    }

    private static void removeBonusHearts(ServerPlayer player) {
        bonusHearts.remove(player.getUUID());
        applyBonusHearts(player, 0);
    }

    private static void tickMisfortune(ServerPlayer holder) {
        long now = serverLevel(holder).getGameTime();
        long next = misfortuneNext.computeIfAbsent(holder.getUUID(),
                id -> now + 20L * (20 + RANDOM.nextInt(100)));
        if (now < next) return;
        misfortuneNext.put(holder.getUUID(), now + 20L * (25 + RANDOM.nextInt(155)));

        List<ServerPlayer> caught = serverLevel(holder).getEntitiesOfClass(ServerPlayer.class,
                new AABB(holder.blockPosition()).inflate(20),
                p -> p != holder && p.isAlive());
        if (caught.isEmpty()) return;

        // Collections.shuffle mutates its input, so use a mutable copy rather than List.of().
        List<Holder<net.minecraft.world.effect.MobEffect>> pool = new ArrayList<>(List.of(
                MobEffects.SLOWNESS, MobEffects.WEAKNESS, MobEffects.BLINDNESS,
                MobEffects.MINING_FATIGUE, MobEffects.NAUSEA, MobEffects.POISON,
                MobEffects.WITHER, MobEffects.LEVITATION));
        int count = Math.max(1, 8 - caught.size() / 2);
        for (ServerPlayer victim : caught) {
            Collections.shuffle(pool, RANDOM);
            int effects = Math.min(count, pool.size());
            for (int i = 0; i < effects; i++) {
                victim.addEffect(new MobEffectInstance(pool.get(i), 20 * 20, 0));
            }
            float damage = 1.0F + RANDOM.nextFloat() * 19.0F;
            victim.hurt(holder.damageSources().magic(), damage);
            serverLevel(holder).sendParticles(ParticleTypes.END_ROD,
                    victim.getX(), victim.getY() + 1, victim.getZ(),
                    14, 0.5, 0.8, 0.5, 0.01);
        }
    }

    private static void stealUtilityItem(ServerPlayer holder, ServerPlayer victim) {
        List<Integer> eligible = new ArrayList<>();
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = victim.getInventory().getItem(slot);
            if (isUtility(stack)) eligible.add(slot);
        }
        if (eligible.isEmpty()) return;
        int slot = eligible.get(RANDOM.nextInt(eligible.size()));
        ItemStack stolen = victim.getInventory().removeItem(slot, victim.getInventory().getItem(slot).getCount());
        if (!stolen.isEmpty() && !holder.getInventory().add(stolen)) {
            holder.drop(stolen, true, Prediction.SERVER_ONLY);
        }
        victim.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                "A golden force has taken an item from your inventory."));
        holder.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                "ICHOR: an item has been claimed.").withStyle(net.minecraft.ChatFormatting.GOLD));
    }

    private static boolean isUtility(ItemStack s) {
        if (s.isEmpty()) return false;
        return s.is(Items.WIND_CHARGE) || s.is(Items.SPLASH_POTION) || s.is(Items.BREEZE_ROD)
                || s.is(Items.EXPERIENCE_BOTTLE) || s.is(Items.COBWEB)
                || s.is(Items.GOLDEN_APPLE) || s.is(Items.ENCHANTED_GOLDEN_APPLE)
                || s.is(Items.GOLDEN_CARROT) || s.is(Items.ENDER_PEARL)
                || s.is(Items.TORCH) || s.is(Items.CHEST) || s.is(Items.STONE_PRESSURE_PLATE)
                || s.getItem() instanceof net.minecraft.world.item.BlockItem;
    }

    private static void startBlitz(ServerPlayer holder, ServerPlayer target) {
        blitzes.put(holder.getUUID(), new Blitz(target.getUUID(), 0));
        holder.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                "GILDED BLITZ").withStyle(net.minecraft.ChatFormatting.GOLD, net.minecraft.ChatFormatting.BOLD));
    }

    private static void tickBlitz(ServerPlayer holder) {
        Blitz blitz = blitzes.get(holder.getUUID());
        if (blitz == null) return;
        ServerPlayer target = serverLevel(holder).getServer().getPlayerList().getPlayer(blitz.target);
        if (target == null || !target.isAlive() || target.level() != holder.level()) {
            blitzes.remove(holder.getUUID());
            return;
        }
        int step = blitz.step;
        Vec3 side = target.getLookAngle().cross(new Vec3(0, 1, 0)).normalize();
        double offset = step == 1 ? 2.0 : -2.0;
        holder.teleportTo(target.getX() + side.x * offset, target.getY(),
                target.getZ() + side.z * offset);
        target.hurt(holder.damageSources().playerAttack(holder), 6.0F);
        serverLevel(holder).sendParticles(ParticleTypes.WAX_ON,
                target.getX(), target.getY() + 1, target.getZ(), 8, 0.4, 0.7, 0.4, 0.01);
        if (step >= 2) {
            explodeAround(serverLevel(target), target.blockPosition(), 5);
            blitzes.remove(holder.getUUID());
        } else {
            blitzes.put(holder.getUUID(), new Blitz(blitz.target, step + 1));
        }
    }

    private static void explodeAround(ServerLevel level, BlockPos center, int radius) {
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-radius, -2, -radius),
                center.offset(radius, 2, radius))) {
            if (pos.distSqr(center) > radius * radius) continue;
            var state = level.getBlockState(pos);
            if (state.isAir() || state.is(Blocks.BEDROCK) || state.is(Blocks.BARRIER)
                    || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)
                    || state.is(Blocks.NETHER_PORTAL)) continue;
            level.destroyBlock(pos, false);
        }
        level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF), center.getX() + 0.5, center.getY() + 1,
                center.getZ() + 0.5, 1, 0, 0, 0, 0);
    }

    private static void tickRayler(ServerPlayer holder) {
        Beam beam = beams.get(holder.getUUID());
        if (beam == null) return;
        if (beam.ticksLeft-- <= 0) {
            beams.remove(holder.getUUID());
            return;
        }
        ServerLevel level = serverLevel(holder);
        Vec3 lateral = new Vec3(-beam.direction.z, 0, beam.direction.x).normalize();
        int budget = 500;
        for (int distance = 1; distance <= 110 && budget > 0; distance += 2) {
            Vec3 point = beam.origin.add(beam.direction.scale(distance));
            for (int width = -40; width <= 40 && budget > 0; width += 4) {
                Vec3 column = point.add(lateral.scale(width));
                for (int y = -2; y <= 2 && budget > 0; y += 2) {
                    BlockPos pos = BlockPos.containing(column.x, column.y + y, column.z);
                    var state = level.getBlockState(pos);
                    if (!state.isAir() && !state.is(Blocks.BEDROCK) && !state.is(Blocks.BARRIER)
                            && !state.is(Blocks.END_PORTAL) && !state.is(Blocks.END_GATEWAY)
                            && !state.is(Blocks.NETHER_PORTAL)) {
                        level.destroyBlock(pos, false);
                        budget--;
                    }
                }
            }
        }
        AABB area = new AABB(beam.origin, beam.origin).expandTowards(beam.direction.scale(110)).inflate(40, 3, 40);
        for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, area,
                e -> e != holder && e.isAlive())) {
            Vec3 relative = entity.position().subtract(beam.origin);
            double along = relative.dot(beam.direction);
            if (along < 0 || along > 110) continue;
            Vec3 nearest = beam.origin.add(beam.direction.scale(along));
            if (entity.position().distanceTo(nearest) <= 40) {
                entity.hurt(holder.damageSources().magic(), 6.0F);
            }
        }
        level.sendParticles(ParticleTypes.END_ROD,
                beam.origin.x + beam.direction.x * 55,
                beam.origin.y + beam.direction.y * 55,
                beam.origin.z + beam.direction.z * 55,
                18, 1.0, 1.0, 1.0, 0.02);
    }

    private static void tickProphecy(ServerPlayer holder) {
        ServerLevel level = serverLevel(holder);
        List<Projectile> projectiles = level.getEntitiesOfClass(Projectile.class,
                holder.getBoundingBox().inflate(12), p -> p.getOwner() != holder);
        long now = level.getGameTime();
        boolean overload = projectiles.size() > 20;
        for (Projectile projectile : projectiles) {
            FrozenProjectile state = frozen.get(projectile.getUUID());
            if (state == null) {
                state = new FrozenProjectile(holder.getUUID(), now, projectile.getDeltaMovement(),
                        projectile.isNoGravity());
                frozen.put(projectile.getUUID(), state);
            }
            projectile.setDeltaMovement(Vec3.ZERO);
            projectile.setNoGravity(true);
            if (overload && now - state.since >= 40L) {
                BlockPos pos = projectile.blockPosition();
                if (level.getBlockState(pos).isAir()) {
                    level.setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 3);
                } else {
                    level.sendParticles(ParticleTypes.WAX_ON, projectile.getX(), projectile.getY(),
                            projectile.getZ(), 12, 0.35, 0.35, 0.35, 0.02);
                }
                projectile.discard();
                frozen.remove(projectile.getUUID());
            }
        }
    }

    private static void restoreProjectiles(ServerPlayer holder) {
        Iterator<Map.Entry<UUID, FrozenProjectile>> iterator = frozen.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, FrozenProjectile> entry = iterator.next();
            FrozenProjectile state = entry.getValue();
            if (!state.owner.equals(holder.getUUID())) continue;
            Entity entity = serverLevel(holder).getEntity(entry.getKey());
            if (entity instanceof Projectile projectile && projectile.isAlive()) {
                projectile.setDeltaMovement(state.velocity);
                projectile.setNoGravity(state.noGravity);
            }
            iterator.remove();
        }
    }

    private static void applyJacobsLadder(ServerPlayer holder) {
        long now = serverLevel(holder).getGameTime();
        if (now - ladderLastUse.getOrDefault(holder.getUUID(), Long.MIN_VALUE / 2) < 20L) return;
        ladderLastUse.put(holder.getUUID(), now);
        ServerLevel level = serverLevel(holder);
        Vec3 look = holder.getLookAngle().normalize();
        ServerPlayer target = level.getEntitiesOfClass(ServerPlayer.class,
                holder.getBoundingBox().inflate(50),
                p -> p != holder && p.isAlive()
                        && p.position().subtract(holder.getEyePosition()).normalize().dot(look) > 0.97)
                .stream().min(Comparator.comparingDouble(p -> p.distanceTo(holder))).orElse(null);
        if (target == null) return;

        for (ServerPlayer victim : level.getEntitiesOfClass(ServerPlayer.class,
                holder.getBoundingBox().inflate(50), p -> p != holder && p.isAlive())) {
            victim.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 6 * 20, 0));
            drainArmour(victim);
            level.sendParticles(ParticleTypes.END_ROD, victim.getX(), victim.getY() + 1.0,
                    victim.getZ(), 24, 0.5, 1.0, 0.5, 0.02);
        }
        level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF), target.getX(), target.getY() + 1.0,
                target.getZ(), 1, 0, 0, 0, 0);
    }

    private static void drainArmour(ServerPlayer player) {
        for (net.minecraft.world.entity.EquipmentSlot slot :
                net.minecraft.world.entity.EquipmentSlot.values()) {
            if (!slot.isArmor()) continue;
            ItemStack armour = player.getItemBySlot(slot);
            if (armour.isEmpty() || !armour.isDamageableItem()) continue;
            int amount = Math.max(1, armour.getMaxDamage() / 2);
            armour.hurtAndBreak(amount, player, slot);
        }
    }

    private static ServerLevel serverLevel(ServerPlayer player) {
        return (ServerLevel) player.level();
    }

    private static final class Beam {
        final Vec3 origin;
        final Vec3 direction;
        int ticksLeft;
        Beam(Vec3 origin, Vec3 direction, int ticksLeft) {
            this.origin = origin;
            this.direction = direction;
            this.ticksLeft = ticksLeft;
        }
    }

    private record Blitz(UUID target, int step) {}
    private record FrozenProjectile(UUID owner, long since, Vec3 velocity, boolean noGravity) {}
}
