package com.mangabook.client.command;

import com.mangabook.client.ClientBookActions;
import com.mangabook.client.gui.MangaCreatorScreen;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.ConversionOptions;
import com.mangabook.converter.MangaConverter;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

import java.nio.file.Files;
import java.nio.file.Path;

public final class MangaBookCommands {
    private MangaBookCommands() {
    }

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            registerRoot(dispatcher, "magbook");
            registerRoot(dispatcher, "mangabook");
            registerRoot(dispatcher, "mb");
        });
    }

    private static void registerRoot(CommandDispatcher<FabricClientCommandSource> dispatcher, String name) {
        LiteralArgumentBuilder<FabricClientCommandSource> root = ClientCommands.literal(name)
                .executes(ctx -> {
                    openScreenNextTick(MangaCreatorScreen.Tab.CREATE);
                    return 1;
                })
                .then(ClientCommands.literal("gui")
                        .executes(ctx -> {
                            openScreenNextTick(MangaCreatorScreen.Tab.CREATE);
                            return 1;
                        }))
                .then(ClientCommands.literal("code")
                        .executes(ctx -> {
                            openScreenNextTick(MangaCreatorScreen.Tab.CODE);
                            return 1;
                        }))
                .then(ClientCommands.literal("cancel")
                        .executes(ctx -> {
                            ClientBookActions.cancelCurrentOperation();
                            ctx.getSource().sendFeedback(Component.literal("[Mag Book] Cancelled active operation.")
                                    .withStyle(ChatFormatting.YELLOW));
                            return 1;
                        }))
                .then(ClientCommands.literal("library")
                        .executes(ctx -> {
                            openScreenNextTick(MangaCreatorScreen.Tab.LIBRARY);
                            return 1;
                        }))
                .then(ClientCommands.literal("openfolder")
                        .executes(ctx -> {
                            Path importDir = BookStorage.getImportDir();
                            Util.getPlatform().openPath(importDir);
                            ctx.getSource().sendFeedback(Component.literal("[MangaBook] Import folder: " + importDir)
                                    .withStyle(ChatFormatting.GREEN));
                            return 1;
                        }))
                .then(ClientCommands.literal("import")
                        .executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal("[MangaBook] Scanning import folder...")
                                    .withStyle(ChatFormatting.YELLOW));
                            ClientBookActions.importAllFromImportFolder(
                                    false, true, true, true, false,
                                    null,
                                    msg -> ClientBookActions.sendChatFeedback(msg, ChatFormatting.GREEN),
                                    err -> ClientBookActions.sendChatFeedback(err, ChatFormatting.RED)
                            );
                            return 1;
                        }))
                .then(ClientCommands.literal("create")
                        .then(ClientCommands.argument("path", StringArgumentType.greedyString())
                                .executes(ctx -> runConvertCommand(
                                        ctx.getSource(),
                                        StringArgumentType.getString(ctx, "path"),
                                        false
                                ))))
                .then(ClientCommands.literal("vanilla")
                        .then(ClientCommands.argument("path", StringArgumentType.greedyString())
                                .executes(ctx -> runConvertCommand(
                                        ctx.getSource(),
                                        StringArgumentType.getString(ctx, "path"),
                                        true
                                ))))
                .then(ClientCommands.literal("backend")
                        .executes(ctx -> {
                            String url = com.mangabook.client.CloudBackendClient.getBackendUrl();
                            boolean enabled = com.mangabook.client.CloudBackendClient.isEnabled();
                            ctx.getSource().sendFeedback(Component.literal("[MangaBook] Cloud Backend: "
                                            + (enabled ? url : "DISABLED"))
                                    .withStyle(ChatFormatting.AQUA));
                            return 1;
                        })
                        .then(ClientCommands.argument("url", StringArgumentType.greedyString())
                                .executes(ctx -> {
                                    String url = StringArgumentType.getString(ctx, "url").trim();
                                    com.mangabook.client.CloudBackendClient.setBackendUrl(url);
                                    ctx.getSource().sendFeedback(Component.literal("[MangaBook] Updated Cloud Backend URL to: "
                                                    + com.mangabook.client.CloudBackendClient.getBackendUrl())
                                            .withStyle(ChatFormatting.GREEN));
                                    return 1;
                                })));

        dispatcher.register(root);
    }

    private static int runConvertCommand(FabricClientCommandSource source, String rawPath, boolean vanillaMode) {
        String cleaned = rawPath.trim();
        if (cleaned.length() >= 2 && ((cleaned.startsWith("\"") && cleaned.endsWith("\""))
                || (cleaned.startsWith("'") && cleaned.endsWith("'")))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }

        Path path;
        try {
            path = Path.of(cleaned);
        } catch (Exception e) {
            source.sendError(Component.literal("[MangaBook] Invalid path: " + cleaned));
            return 0;
        }

        if (!Files.exists(path)) {
            source.sendError(Component.literal("[MangaBook] Path does not exist: " + cleaned));
            return 0;
        }

        String title = MangaConverter.deriveDefaultTitle(path);
        String author = ClientBookActions.getPlayerName();
        ConversionOptions options = ConversionOptions.defaults(title, author);

        source.sendFeedback(Component.literal("[MangaBook] Converting '" + title + "'...")
                .withStyle(ChatFormatting.YELLOW));

        ClientBookActions.convertAndGive(
                path,
                options,
                vanillaMode,
                false,
                null,
                data -> ClientBookActions.sendChatFeedback(
                        "Created " + (vanillaMode ? "Vanilla Written Book" : "HD Manga Book")
                                + ": " + data.title() + " (" + data.pageCount() + " pages)!",
                        ChatFormatting.GREEN),
                err -> ClientBookActions.sendChatFeedback("Conversion failed: " + err, ChatFormatting.RED)
        );
        return 1;
    }

    private static void openScreenNextTick(MangaCreatorScreen.Tab tab) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> mc.gui.setScreen(new MangaCreatorScreen(tab)));
    }
}
