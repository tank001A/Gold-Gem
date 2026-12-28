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
    private static final Map<UUID, Long> raylerCooldown = new HashMap<>(); // wall-clock milliseconds
    private static final Map<UUID, Long> blitzCooldown = new HashMap<>();
    private static final Map<UUID, Long> blitzLastUse = new HashMap<>();
    private static final Map<UUID, Integer> killStreak = new HashMap<>();
    private static final Map<UUID, Integer> bonusHearts = new HashMap<>();
    private static final Map<UUID, Beam> beams = new HashMap<>();
    private static final Map<UUID, Blitz> blitzes = new HashMap<>();
    private static final Map<UUID, FrozenProjectile> frozen = new HashMap<>();
    private static final Map<UUID, net.minecraft.resources.ResourceKey<Level>> prophecyDimensions = new HashMap<>();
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
                    // CERTAIN STATE: a precise, star-shaped golden rupture.
                    Vec3 impact = living.position().add(0, living.getBbHeight() * 0.62, 0);
                    starburst(serverLevel, impact, 0xFFD700, 1.0);
                    ring(serverLevel, impact, 1.35, 32, ParticleTypes.WAX_ON);
                    serverLevel.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF), impact.x, impact.y, impact.z, 1, 0, 0, 0, 0);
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
            long now = System.currentTimeMillis();

            if (held.isEmpty()) {
                long ready = raylerCooldown.getOrDefault(serverPlayer.getUUID(), 0L);
                if (now >= ready) {
                    Vec3 direction = serverPlayer.getLookAngle().normalize();
                    beams.put(serverPlayer.getUUID(), new Beam(serverLevel(serverPlayer), serverPlayer.position(), direction, 300));
                    raylerCooldown.put(serverPlayer.getUUID(),
                            now + 3L * 60L * 60L * 1000L);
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
                prophecyDimensions.remove(player.getUUID());
                restoreProjectiles(player);
                removeBonusHearts(player);
                continue;
            }
            net.minecraft.resources.ResourceKey<Level> currentDimension = player.level().dimension();
            net.minecraft.resources.ResourceKey<Level> previousDimension =
                    prophecyDimensions.put(player.getUUID(), currentDimension);
            if (previousDimension != null && !previousDimension.equals(currentDimension)) {
                // Do not leave projectiles suspended in the dimension the holder left.
                restoreProjectiles(player);
            }
            tickMisfortune(player);
            tickRayler(player);
            tickBlitz(player);
            tickProphecy(player);
        }
        Iterator<Map.Entry<UUID, FrozenProjectile>> orphaned = frozen.entrySet().iterator();
        while (orphaned.hasNext()) {
            Map.Entry<UUID, FrozenProjectile> entry = orphaned.next();
            if (server.getPlayerList().getPlayer(entry.getValue().owner) != null) continue;
            for (ServerLevel level : server.getAllLevels()) {
                Entity entity = level.getEntity(entry.getKey());
                if (entity instanceof Projectile projectile && projectile.isAlive()) {
                    projectile.setDeltaMovement(entry.getValue().velocity);
                    projectile.setNoGravity(entry.getValue().noGravity);
                    break;
                }
            }
            prophecyDimensions.remove(entry.getValue().owner);
            orphaned.remove();
        }
        // Abilities that require a continuously online holder must not linger
        // after disconnecting midway through a sequence.
        beams.keySet().removeIf(id -> server.getPlayerList().getPlayer(id) == null);
        blitzes.keySet().removeIf(id -> server.getPlayerList().getPlayer(id) == null);
        prophecyDimensions.keySet().removeIf(id -> server.getPlayerList().getPlayer(id) == null);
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
            ServerLevel level = serverLevel(killer);
            Vec3 centre = killer.position().add(0, 1.0, 0);
            ring(level, centre, 3.0, 72, ParticleTypes.WAX_ON);
            ring(level, centre, 1.5, 48, ParticleTypes.END_ROD);
            starburst(level, centre, 0xFFFFFF, 1.8);
            killer.playSound(net.minecraft.sounds.SoundEvents.BEACON_DEACTIVATE, 1.2F, 0.55F);
            return;
        }
        int gained = Math.min(10, bonusHearts.getOrDefault(killer.getUUID(), 0) + 1);
        bonusHearts.put(killer.getUUID(), gained);
        applyBonusHearts(killer, gained);
        Vec3 centre = killer.position().add(0, 1.0, 0);
        starburst(serverLevel(killer), centre, 0xFFD700, 0.75 + gained * 0.06);
        killer.playSound(net.minecraft.sounds.SoundEvents.AMETHYST_BLOCK_CHIME, 0.65F, 0.8F + gained * 0.04F);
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
        killStreak.remove(player.getUUID());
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
                p -> p != holder && p.isAlive() && p.distanceToSqr(holder) <= 20.0 * 20.0);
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
            ServerLevel level = serverLevel(holder);
            Vec3 centre = victim.position().add(0, 0.9, 0);
            // MISFORTUNE: a collapsing white-gold halo, then a vertical implosion.
            ring(level, centre, 3.2, 56, ParticleTypes.WAX_ON);
            ring(level, centre, 1.7, 36, ParticleTypes.END_ROD);
            column(level, victim.getX(), victim.getY(), victim.getZ(), 5.5, 18);
            starburst(level, centre, 0xFFFFFF, 0.8);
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
        ServerLevel level = serverLevel(holder);
        Vec3 impact = target.position().add(0, 1.0, 0);
        // Each zig-zag strike leaves a sharp, fading gold-white afterimage.
        ring(level, impact, 1.0 + step * 0.35, 28, ParticleTypes.WAX_ON);
        starburst(level, impact, 0xFFD700, 0.65);
        level.sendParticles(ParticleTypes.END_ROD, impact.x, impact.y, impact.z,
                26, 0.65, 0.9, 0.65, 0.035);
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
        Vec3 epicentre = Vec3.atCenterOf(center).add(0, 0.5, 0);
        // Final Blitz impact: concentric shock-rings and a towering white-gold crown.
        ring(level, epicentre, radius * 0.65, 96, ParticleTypes.WAX_ON);
        ring(level, epicentre, radius, 128, ParticleTypes.END_ROD);
        column(level, epicentre.x, epicentre.y - 1, epicentre.z, 9, 36);
        starburst(level, epicentre, 0xFFFFFF, 1.8);
        level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF),
                epicentre.x, epicentre.y, epicentre.z, 1, 0, 0, 0, 0);
    }

    private static void tickRayler(ServerPlayer holder) {
        Beam beam = beams.get(holder.getUUID());
        if (beam == null) return;
        if (beam.ticksLeft-- <= 0) {
            beams.remove(holder.getUUID());
            return;
        }
        ServerLevel level = serverLevel(holder);
        if (beam.level != level) {
            beams.remove(holder.getUUID());
            return;
        }
        Vec3 lateral = beam.direction.cross(new Vec3(0, 1, 0));
        // A perfectly vertical beam has no horizontal perpendicular; choose a stable
        // fallback axis so its width and cross-section remain defined.
        if (lateral.lengthSqr() < 1.0E-8) {
            lateral = new Vec3(1, 0, 0);
        } else {
            lateral = lateral.normalize();
        }
        Vec3 vertical = beam.direction.cross(lateral).normalize();
        // Process a cursor through the full sampled beam volume. This caps block
        // lookups as well as block destruction, and guarantees later sections are reached.
        final int widthSamples = 21;
        final int heightSamples = 21;
        final int distanceSamples = 55;
        final int totalSamples = widthSamples * heightSamples * distanceSamples;
        int processed = 0;
        while (processed < 500 && beam.blockCursor < totalSamples) {
            int sampleIndex = beam.blockCursor++;
            int heightIndex = sampleIndex % heightSamples;
            int widthIndex = (sampleIndex / heightSamples) % widthSamples;
            int distanceIndex = sampleIndex / (heightSamples * widthSamples);
            double distance = 1 + distanceIndex * 2;
            double width = -40 + widthIndex * 4;
            double height = -40 + heightIndex * 4;
            Vec3 sample = beam.origin.add(beam.direction.scale(distance))
                    .add(lateral.scale(width)).add(vertical.scale(height));
            BlockPos pos = BlockPos.containing(sample.x, sample.y, sample.z);
            var state = level.getBlockState(pos);
            if (!state.isAir() && !state.is(Blocks.BEDROCK) && !state.is(Blocks.BARRIER)
                    && !state.is(Blocks.END_PORTAL) && !state.is(Blocks.END_GATEWAY)
                    && !state.is(Blocks.NETHER_PORTAL)) {
                level.destroyBlock(pos, false);
            }
            processed++;
        }
        AABB area = new AABB(beam.origin, beam.origin)
                .expandTowards(beam.direction.scale(110)).inflate(40);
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
        // RAYLER: a persistent hypersonic corridor with a white core and gold edges.
        for (int distance = 4; distance <= 108; distance += 8) {
            Vec3 point = beam.origin.add(beam.direction.scale(distance));
            ringAlong(level, point, lateral, vertical, 3.5, 24, ParticleTypes.END_ROD);
            level.sendParticles(ParticleTypes.WAX_ON, point.x, point.y, point.z,
                    12, 1.8, 1.8, 1.8, 0.015);
            level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF), point.x, point.y, point.z,
                    1, 0, 0, 0, 0);
        }
        level.sendParticles(ParticleTypes.END_ROD,
                beam.origin.x + beam.direction.x * 55,
                beam.origin.y + beam.direction.y * 55,
                beam.origin.z + beam.direction.z * 55,
                90, 3.0, 3.0, 3.0, 0.08);
    }

    private static void tickProphecy(ServerPlayer holder) {
        ServerLevel level = serverLevel(holder);
        List<Projectile> projectiles = level.getEntitiesOfClass(Projectile.class,
                holder.getBoundingBox().inflate(64), p -> p.getOwner() != holder);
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
                // PROPHECY overload: convert the suspended projectile into a gold detonation.
                Vec3 burst = projectile.position();
                ring(level, burst, 1.8, 40, ParticleTypes.WAX_ON);
                starburst(level, burst, 0xFFD700, 1.1);
                level.sendParticles(ColorParticleOption.create(ParticleTypes.FLASH, 0xFFFFFF), burst.x, burst.y, burst.z, 1, 0, 0, 0, 0);
                projectile.discard();
                frozen.remove(projectile.getUUID());
            }
        }
    }

    private static void restoreProjectiles(ServerPlayer holder) {
        Iterator<Map.Entry<UUID, FrozenProjectile>> iterator = frozen.entrySet().iterator();
        MinecraftServer server = serverLevel(holder).getServer();
        while (iterator.hasNext()) {
            Map.Entry<UUID, FrozenProjectile> entry = iterator.next();
            FrozenProjectile state = entry.getValue();
            if (!state.owner.equals(holder.getUUID())) continue;

            // A holder can change dimensions while Prophecy is active. Search every
            // loaded dimension so a projectile frozen before the transition is restored.
            for (ServerLevel level : server.getAllLevels()) {
                Entity entity = level.getEntity(entry.getKey());
                if (entity instanceof Projectile projectile && projectile.isAlive()) {
                    projectile.setDeltaMovement(state.velocity);
                    projectile.setNoGravity(state.noGravity);
                    break;
                }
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
                        && p.distanceToSqr(holder) <= 50.0 * 50.0
                        && p.position().subtract(holder.getEyePosition()).normalize().dot(look) > 0.97)
                .stream().min(Comparator.comparingDouble(p -> p.distanceTo(holder))).orElse(null);
        if (target == null) return;

        for (ServerPlayer victim : level.getEntitiesOfClass(ServerPlayer.class,
                holder.getBoundingBox().inflate(50),
                p -> p != holder && p.isAlive() && p.distanceToSqr(holder) <= 50.0 * 50.0)) {
            victim.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 6 * 20, 0));
            drainArmour(victim);
            Vec3 mark = victim.position().add(0, 0.2, 0);
            // A narrow, brilliant pillar with three ascending orbital rings.
            column(level, victim.getX(), victim.getY(), victim.getZ(), 14, 64);
            ring(level, mark, 2.0, 48, ParticleTypes.WAX_ON);
            ring(level, mark.add(0, 3.0, 0), 1.5, 40, ParticleTypes.END_ROD);
            ring(level, mark.add(0, 6.0, 0), 1.0, 32, ParticleTypes.WAX_ON);
            starburst(level, mark.add(0, 7.0, 0), 0xFFFFFF, 1.3);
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

    /** Dense radial star with alternating gold and white arms. */
    private static void starburst(ServerLevel level, Vec3 centre, int colour, double scale) {
        for (int arm = 0; arm < 8; arm++) {
            double angle = Math.PI * 2.0 * arm / 8.0;
            for (int step = 1; step <= 7; step++) {
                double distance = step * 0.34 * scale;
                double x = centre.x + Math.cos(angle) * distance;
                double z = centre.z + Math.sin(angle) * distance;
                double y = centre.y + Math.sin(angle * 2.0) * distance * 0.18;
                level.sendParticles(ColorParticleOption.create(ParticleTypes.ENTITY_EFFECT,
                        arm % 2 == 0 ? colour : 0xFFFFFF), x, y, z, 1, 0, 0, 0, 0);
            }
        }
    }

    /** Flat horizontal ring; particle count is intentionally bounded. */
    private static void ring(ServerLevel level, Vec3 centre, double radius, int points,
                             net.minecraft.core.particles.ParticleOptions particle) {
        for (int i = 0; i < points; i++) {
            double angle = Math.PI * 2.0 * i / points;
            double x = centre.x + Math.cos(angle) * radius;
            double z = centre.z + Math.sin(angle) * radius;
            level.sendParticles(particle, x, centre.y, z, 1, 0, 0, 0, 0);
        }
    }

    /** Vertical column made from interleaved white and gold particles. */
    private static void column(ServerLevel level, double x, double y, double z,
                               double height, int steps) {
        for (int i = 0; i < steps; i++) {
            double h = height * i / steps;
            double angle = i * 0.72;
            double radius = 0.18 + 0.55 * (i / (double) steps);
            double px = x + Math.cos(angle) * radius;
            double pz = z + Math.sin(angle) * radius;
            level.sendParticles(ParticleTypes.END_ROD, px, y + h, pz, 1, 0, 0, 0, 0);
            level.sendParticles(ParticleTypes.WAX_ON, x - Math.cos(angle) * radius,
                    y + h, z - Math.sin(angle) * radius, 1, 0, 0, 0, 0);
        }
    }

    /** Circular cross-section perpendicular to the beam's travel direction. */
    private static void ringAlong(ServerLevel level, Vec3 centre, Vec3 lateral, Vec3 vertical,
                                  double radius, int points,
                                  net.minecraft.core.particles.ParticleOptions particle) {
        for (int i = 0; i < points; i++) {
            double angle = Math.PI * 2.0 * i / points;
            Vec3 point = centre.add(lateral.scale(Math.cos(angle) * radius))
                    .add(vertical.scale(Math.sin(angle) * radius));
            level.sendParticles(particle, point.x, point.y, point.z, 1, 0, 0, 0, 0);
        }
    }

    private static ServerLevel serverLevel(ServerPlayer player) {
        return (ServerLevel) player.level();
    }

    private static final class Beam {
        final ServerLevel level;
        final Vec3 origin;
        final Vec3 direction;
        int ticksLeft;
        int blockCursor;
        Beam(ServerLevel level, Vec3 origin, Vec3 direction, int ticksLeft) {
            this.level = level;
            this.origin = origin;
            this.direction = direction;
            this.ticksLeft = ticksLeft;
            this.blockCursor = 0;
        }
    }

    private record Blitz(UUID target, int step) {}
    private record FrozenProjectile(UUID owner, long since, Vec3 velocity, boolean noGravity) {}
}
