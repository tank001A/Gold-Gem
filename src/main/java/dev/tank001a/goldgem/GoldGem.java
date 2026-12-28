package dev.tank001a.goldgem;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.world.InteractionResult;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.ChatFormatting;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GoldGem implements ModInitializer {
    public static final String MOD_ID = "goldgem";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
            dispatcher.register(
                Commands.literal("goldgem")
                    .then(Commands.literal("give")
                        .requires(source -> source.permissions().hasPermission(
                            new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                        .executes(context -> {
                            ServerPlayer player = context.getSource().getPlayerOrException();
                            giveGem(player);
                            context.getSource().sendSuccess(
                                () -> Component.literal("GOLD GEM given to " + player.getName().getString() + "."),
                                true
                            );
                            return 1;
                        })
                        .then(Commands.argument("target", EntityArgument.player())
                            .executes(context -> {
                                ServerPlayer target = EntityArgument.getPlayer(context, "target");
                                giveGem(target);
                                context.getSource().sendSuccess(
                                    () -> Component.literal("GOLD GEM given to " + target.getName().getString() + "."),
                                    true
                                );
                                return 1;
                            })
                        )
                    )
                    .then(Commands.literal("teleport")
                        .then(Commands.argument("target", StringArgumentType.word())
                            .executes(context -> {
                                ServerPlayer player = context.getSource().getPlayerOrException();
                                MinecraftServer server = context.getSource().getServer();
                                String name = StringArgumentType.getString(context, "target");
                                ServerPlayer target = server.getPlayerList().getPlayerByName(name);
                                if (target == null) {
                                    context.getSource().sendFailure(Component.literal("That player is not online."));
                                    return 0;
                                }
                                return MarkService.teleportToMarked(player, target) ? 1 : 0;
                            })
                        )
                    )
            )
        );

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, boundChatType) -> {
            String text = message.decoratedContent().getString().trim();
            if (!text.endsWith("*") || !isGoldGem(sender.getOffhandItem())) {
                return true;
            }

            String targetName = text.substring(0, text.length() - 1).trim();
            if (targetName.isEmpty()) {
                return true;
            }

            MinecraftServer server = ((ServerLevel) sender.level()).getServer();
            if (server == null) {
                return true;
            }

            ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
            if (target == null) {
                sender.sendSystemMessage(Component.literal("No online player named " + targetName + ".")
                    .withStyle(ChatFormatting.RED));
                return false;
            }

            MarkService.mark(sender, target, server);
            return false;
        });

        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || level.isClientSide()) {
                return InteractionResult.PASS;
            }

            ItemStack held = serverPlayer.getItemInHand(hand);
            if (MarkService.isGoldCompass(held) && isGoldGem(serverPlayer.getOffhandItem())) {
                MinecraftServer server = ((ServerLevel) serverPlayer.level()).getServer();
                if (server != null) {
                    MarkService.showCompassMenu(serverPlayer, server);
                }
                return InteractionResult.SUCCESS;
            }

            return InteractionResult.PASS;
        });

        AbilityEngine.register();

        // Prophecy's protection is absolute for the holder: even a projectile
        // entering the protected area between server ticks cannot damage them.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (!(entity instanceof ServerPlayer player)
                    || !isGoldGem(player.getOffhandItem())) {
                return true;
            }
            if (source.getDirectEntity() instanceof Projectile projectile) {
                return projectile.getOwner() == player;
            }
            return true;
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (entity instanceof ServerPlayer dead) {
                if (isGoldGem(dead.getOffhandItem())) {
                    AbilityEngine.onHolderDeath(dead);
                }
                if (damageSource.getEntity() instanceof ServerPlayer killer && killer != dead) {
                    AbilityEngine.onPlayerKill(killer);
                }
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(GoldGem::onServerTick);
        LOGGER.info("GOLD GEM initialised for Minecraft 26.3.");
    }

    private static void onServerTick(MinecraftServer server) {
        GemRuntime.tick(server);
        AbilityEngine.tick(server);
    }

    public static void giveGem(ServerPlayer player) {
        ItemStack gem = new ItemStack(Items.GOLD_INGOT);
        gem.set(DataComponents.CUSTOM_NAME,
            Component.literal("GOLD GEM").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        gem.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);

        CompoundTag data = new CompoundTag();
        data.putBoolean("goldgem:relic", true);
        gem.set(DataComponents.CUSTOM_DATA, CustomData.of(data));

        if (!player.getInventory().add(gem)) {
            player.drop(gem, false, net.minecraft.util.Prediction.SERVER_ONLY);
        }
    }

    public static boolean isGoldGem(ItemStack stack) {
        if (stack.isEmpty() || !stack.is(Items.GOLD_INGOT)) {
            return false;
        }
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().getBoolean("goldgem:relic").orElse(false);
    }
}
