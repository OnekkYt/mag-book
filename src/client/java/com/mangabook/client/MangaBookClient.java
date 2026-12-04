package com.mangabook.client;

import com.mangabook.MangaBookMod;
import com.mangabook.client.command.MangaBookCommands;
import com.mangabook.client.gui.CodeBookReaderScreen;
import com.mangabook.client.gui.MangaBookReaderScreen;
import com.mangabook.client.gui.MangaCreatorScreen;
import com.mangabook.client.gui.MediaBookPlayerScreen;
import com.mangabook.component.MangaBookData;
import com.mangabook.item.ClientScreenHooks;
import com.mangabook.item.MangaBookItem;
import com.mangabook.network.ModNetworking;
import com.mangabook.registry.ModComponents;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

public class MangaBookClient implements ClientModInitializer {
    private static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "main")
    );

    private static KeyMapping openCreatorKey;

    public static Screen createReaderScreen(MangaBookData data, ItemStack vanillaBookStack) {
        if (data == null || !data.isValid()) {
            return new MangaCreatorScreen(MangaCreatorScreen.Tab.CREATE);
        }
        if (data.isVideo()) {
            return new MediaBookPlayerScreen(data, vanillaBookStack);
        }
        if (data.isCode()) {
            return new CodeBookReaderScreen(data, vanillaBookStack);
        }
        return new MangaBookReaderScreen(data, vanillaBookStack);
    }

    @Override
    public void onInitializeClient() {
        ClientScreenHooks.register(
                stack -> {
                    MangaBookData data = MangaBookItem.getBookData(stack);
                    Minecraft.getInstance().gui.setScreen(createReaderScreen(data, ItemStack.EMPTY));
                },
                () -> Minecraft.getInstance().gui.setScreen(new MangaCreatorScreen(MangaCreatorScreen.Tab.CREATE))
        );

        ClientPlayNetworking.registerGlobalReceiver(ModNetworking.ServerHelloPayload.TYPE, (payload, context) -> {
            ClientBookActions.setServerMode(payload.serverMode());
        });

        ClientPlayNetworking.registerGlobalReceiver(ModNetworking.OpenBookPayload.TYPE, (payload, context) -> {
            MangaBookData data = payload.data();
            context.client().execute(() -> {
                context.client().gui.setScreen(createReaderScreen(data, ItemStack.EMPTY));
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(ModNetworking.SendPageChunkPayload.TYPE, (payload, context) -> {
            PageTextureCache.onPageChunkReceived(
                    payload.bookId(),
                    payload.pageIndex(),
                    payload.chunkIndex(),
                    payload.totalChunks(),
                    payload.data()
            );
        });

        ClientPlayNetworking.registerGlobalReceiver(ModNetworking.BookActionResultPayload.TYPE, (payload, context) -> {
            context.client().execute(() -> {
                CodeBookReaderScreen.deliverActionResult(payload.requestId(), payload.ok(), payload.output());
            });
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            CloudBackendClient.refreshVipInfoAsync();
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            ClientBookActions.cancelCurrentOperation();
            ClientBookActions.resetServerMode();
            PageTextureCache.clearAll();
        });

        openCreatorKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.mangabook.open_creator",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_M,
                KEY_CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openCreatorKey.consumeClick()) {
                if (client.gui.screen() == null) {
                    client.gui.setScreen(new MangaCreatorScreen(MangaCreatorScreen.Tab.CREATE));
                }
            }
        });

        MangaBookCommands.register();
    }
}
