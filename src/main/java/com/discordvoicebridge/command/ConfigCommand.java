package com.discordvoicebridge.command;

import com.discordvoicebridge.DiscordVoiceBridgeMod;
import com.discordvoicebridge.Lang;
import com.discordvoicebridge.config.DiscordVoiceBridgeConfig;
import com.discordvoicebridge.discord.DiscordBotManager;

import me.lucko.fabric.api.permissions.v0.Permissions;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.context.CommandContext;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;

import java.util.List;

import static net.minecraft.commands.Commands.literal;

/**
 * /dvc config - admin-only, chat-based configuration panel with clickable,
 * hoverable components. No Discord commands exist; all configuration is
 * handled in-game.
 */
public class ConfigCommand {

    private static final String PERMISSION = "discord_voice_bridge.admin";

    /**
     * Builds the admin-only {@code config} subtree (panel + toggle/reload/status).
     * Attached under the shared {@code dvc} tree by {@link DvcCommand#register},
     * so {@code /dvc} itself stays available to every player and only
     * {@code /dvc config ...} needs the admin permission.
     */
    public static LiteralArgumentBuilder<CommandSourceStack> configSubtree() {
        // 26.4 only accepts PermissionProviderCheck requirements in the command
        // tree: a fabric-permissions-api predicate crashes the tree sync that
        // runs when a player joins ("Unsupported predicate ... use
        // PermissionProviderCheck instead"), and a PermissionProviderCheck can
        // only evaluate vanilla permission sets, never permission nodes. So the
        // tree gate is always-pass, and the documented check - the
        // discord_voice_bridge.admin node via fabric-permissions-api, falling
        // back to PermissionLevel.OWNERS (4, the default /op level) - runs at
        // execute time in each action via requireAdmin() instead. Without the
        // level fallback, the check would deny EVERYONE on servers without a
        // permission provider (no LuckPerms), and the command would look
        // "unknown" even for OPs.
        return literal("config")
                .requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_ALL))
                .executes(ConfigCommand::showPanel)
                .then(literal("toggle")
                        .then(literal("enabled")
                                .executes(ConfigCommand::toggleEnabled)))
                .then(literal("reload")
                        .executes(ConfigCommand::reload))
                .then(literal("status")
                        .executes(ConfigCommand::status));
    }

    /**
     * The real admin gate for every {@code /dvc config} action: the
     * {@code discord_voice_bridge.admin} node (fabric-permissions-api, so a
     * LuckPerms grant is honoured) with the op-level-4 fallback. Runs at
     * execute time because the 26.4 command tree cannot carry this check
     * (see {@link #configSubtree()}).
     */
    private static boolean requireAdmin(CommandContext<CommandSourceStack> ctx) {
        if (Permissions.check(ctx.getSource(), PERMISSION, PermissionLevel.OWNERS)) {
            return true;
        }
        ctx.getSource().sendFailure(Component.literal(Lang.get("discord_voice_bridge.config.admin_required")));
        return false;
    }

    private static int showPanel(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        if (!requireAdmin(ctx)) {
            return 0;
        }
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        DiscordVoiceBridgeConfig cfg = DiscordVoiceBridgeMod.getConfig();
        DiscordBotManager bot = DiscordVoiceBridgeMod.getDiscordBot();

        Component title = Component.literal(Lang.get("discord_voice_bridge.config.title"))
                .withStyle(Style.EMPTY.withColor(ChatFormatting.GOLD).withBold(true));
        player.sendSystemMessage(title);

        boolean enabled = cfg.isEnabled();
        String enabledValue = enabled ? Lang.get("discord_voice_bridge.config.enabled_true")
                : Lang.get("discord_voice_bridge.config.enabled_false");
        MutableComponent enabledLine = Component.literal(Lang.get("discord_voice_bridge.config.enabled", enabledValue))
                .withStyle(Style.EMPTY.withColor(enabled ? ChatFormatting.GREEN : ChatFormatting.RED));
        Component toggleBtn = button("[toggle]", "/dvc config toggle enabled",
                Lang.get("discord_voice_bridge.config.instruction"));
        player.sendSystemMessage(enabledLine.append(Component.literal(" ")).append(toggleBtn));

        Component reloadBtn = button(Lang.get("discord_voice_bridge.config.reload"), "/dvc config reload",
                Lang.get("discord_voice_bridge.config.instruction"));
        player.sendSystemMessage(reloadBtn);

        Component statusBtn = button(Lang.get("discord_voice_bridge.config.status"), "/dvc config status",
                Lang.get("discord_voice_bridge.config.instruction"));
        player.sendSystemMessage(statusBtn);

        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.group_name", cfg.getGroupName())));
        List<String> legacyIds = cfg.getLegacyUserIds();
        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.legacy_user_ids",
                legacyIds == null || legacyIds.isEmpty()
                        ? Lang.get("discord_voice_bridge.config.legacy_user_ids_none")
                        : String.join(", ", legacyIds))));
        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.voice_channel",
                cfg.getVoiceChannelId() == null || cfg.getVoiceChannelId().isBlank()
                        ? Lang.get("discord_voice_bridge.error.missing_channel") : cfg.getVoiceChannelId())));
        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.file", cfg.getPath()))
                .withStyle(Style.EMPTY.withColor(ChatFormatting.GRAY)));

        String state = bot != null && bot.isRunning()
                ? Lang.get("discord_voice_bridge.config.status_online")
                : Lang.get("discord_voice_bridge.config.status_offline");
        player.sendSystemMessage(Component.literal(state).withStyle(Style.EMPTY.withColor(ChatFormatting.GRAY)));

        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.instruction")));
        return 1;
    }

    private static int toggleEnabled(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        if (!requireAdmin(ctx)) {
            return 0;
        }
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        DiscordVoiceBridgeMod.toggleEnabled();
        DiscordVoiceBridgeConfig cfg = DiscordVoiceBridgeMod.getConfig();
        player.sendSystemMessage(Component.literal(
                cfg.isEnabled()
                        ? Lang.get("discord_voice_bridge.config.toggled_on")
                        : Lang.get("discord_voice_bridge.config.toggled_off"))
                .withStyle(Style.EMPTY.withColor(cfg.isEnabled() ? ChatFormatting.GREEN : ChatFormatting.RED)));
        return showPanel(ctx);
    }

    private static int reload(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        if (!requireAdmin(ctx)) {
            return 0;
        }
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        DiscordVoiceBridgeMod.reloadConfig();
        player.sendSystemMessage(Component.literal(Lang.get("discord_voice_bridge.config.reloaded"))
                .withStyle(Style.EMPTY.withColor(ChatFormatting.GREEN)));
        return showPanel(ctx);
    }

    private static int status(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        if (!requireAdmin(ctx)) {
            return 0;
        }
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        DiscordBotManager bot = DiscordVoiceBridgeMod.getDiscordBot();
        String state = (bot != null && bot.isRunning())
                ? Lang.get("discord_voice_bridge.config.status_online")
                : Lang.get("discord_voice_bridge.config.status_offline");
        player.sendSystemMessage(Component.literal(state));
        return showPanel(ctx);
    }

    private static Component button(String label, String command, String hover) {
        return Component.literal(label)
                .withStyle(Style.EMPTY.withColor(ChatFormatting.AQUA)
                        .withClickEvent(new ClickEvent.RunCommand(command))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(hover))));
    }
}
