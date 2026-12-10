package com.discordvoicebridge.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.DetectedVersion;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The server converts the whole command tree at startup
 * ({@code SuggestionBox.fromFullTree}) and sends it to every joining client,
 * and only nodes vanilla can carry survive that conversion:
 * <ul>
 *   <li>argument types must be registered serializable arguments - a
 *       mod-defined {@code ArgumentType} (the original lambda-based user
 *       argument of /dvc) fails every join with "Invalid player data",</li>
 *   <li>suggestion providers must be {@code CustomSuggestion} wrappers - on
 *       26.4 a plain Brigadier provider is rejected by
 *       {@code CustomSuggestion.castOrThrow},</li>
 *   <li>requirements must be {@code PermissionProviderCheck}s (or brigadier's
 *       untouched default) - on 26.4 anything else throws
 *       "Unsupported predicate ... use PermissionProviderCheck instead".</li>
 * </ul>
 * These tests fail the build if any of the three creeps back into the /dvc
 * tree.
 */
class DvcCommandSerializationTest {

    @BeforeAll
    static void bootstrapRegistries() {
        // Commands' static initializers read vanilla registries, which are only
        // filled after this call (the real server does the same on startup).
        SharedConstants.setVersion(DetectedVersion.BUILT_IN);
        Bootstrap.bootStrap();
    }

    @Test
    void dvcTreeUsesOnlyVanillaArgumentTypes() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DvcCommand.register(dispatcher, Commands.CommandSelection.DEDICATED);

        assertFalse(dispatcher.getRoot().getChildren().isEmpty(),
                "/dvc was not registered on the dispatcher");

        List<Class<?>> argumentTypes = new ArrayList<>();
        collectArgumentTypes(dispatcher.getRoot(), argumentTypes);
        assertFalse(argumentTypes.isEmpty(), "no arguments found under /dvc - walk is broken");

        for (Class<?> type : argumentTypes) {
            assertFalse(type.getName().startsWith("com.discordvoicebridge"),
                    "mod-defined ArgumentType in the /dvc tree breaks command sync (\"Invalid player data\" on join): "
                            + type);
        }
    }

    /**
     * 26.4: runs vanilla's own tree-conversion checks (the ones executed by
     * {@code SuggestionBox.fromFullTree} on every server start) against the
     * whole /dvc tree - requirements, argument types and suggestion providers.
     */
    @Test
    void dvcTreeSurvivesVanillaTreeConversion() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        DvcCommand.register(dispatcher, Commands.CommandSelection.DEDICATED);

        assertFalse(dispatcher.getRoot().getChildren().isEmpty(),
                "/dvc was not registered on the dispatcher");

        for (CommandNode<CommandSourceStack> child : dispatcher.getRoot().getChildren()) {
            assertConvertible(child);
        }
    }

    private static void assertConvertible(CommandNode<CommandSourceStack> node) {
        // Throws UnsupportedOperationException for any requirement that is
        // neither a PermissionProviderCheck nor brigadier's default predicate.
        Predicate<CommandSourceStack> converted =
                CommandBox.convertNodePermissionCheck(node.getRequirement());
        assertNotNull(converted,
                "requirement at node '" + node.getName() + "' would crash the command-tree conversion");

        if (node instanceof ArgumentCommandNode<?, ?> argument) {
            assertNotNull(SerializableArgument.castOrThrow(argument.getType()),
                    "argument type at node '" + node.getName()
                            + "' is not a registered serializable argument (join fails with \"Invalid player data\")");
            SuggestionProvider<CommandSourceStack> suggestions = argument.getCustomSuggestions();
            if (suggestions != null) {
                assertNotNull(CustomSuggestion.castOrThrow(suggestions),
                        "suggestion provider at node '" + node.getName()
                                + "' is not a CustomSuggestion wrapper (crashes the tree conversion)");
            }
        }

        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            assertConvertible(child);
        }
    }

    private static void collectArgumentTypes(CommandNode<CommandSourceStack> node, List<Class<?>> types) {
        if (node instanceof ArgumentCommandNode<?, ?> argument) {
            types.add(argument.getType().getClass());
        }
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            collectArgumentTypes(child, types);
        }
    }
}
