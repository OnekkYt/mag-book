package com.mangabook.item;

import net.minecraft.world.item.ItemStack;

import java.util.function.Consumer;

/**
 * Clean bridge so common item classes can trigger client-only GUI screens
 * without referencing client classes from the main source set.
 */
public final class ClientScreenHooks {
    private static Consumer<ItemStack> openReaderHandler = stack -> {};
    private static Runnable openCreatorHandler = () -> {};

    private ClientScreenHooks() {
    }

    public static void register(Consumer<ItemStack> openReader, Runnable openCreator) {
        openReaderHandler = openReader;
        openCreatorHandler = openCreator;
    }

    public static void openReader(ItemStack stack) {
        openReaderHandler.accept(stack);
    }

    public static void openCreator() {
        openCreatorHandler.run();
    }
}
