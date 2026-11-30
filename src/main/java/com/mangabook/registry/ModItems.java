package com.mangabook.registry;

import com.mangabook.MangaBookMod;
import com.mangabook.item.BlankMangaBookItem;
import com.mangabook.item.MangaBookItem;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;

import java.util.function.Function;

public final class ModItems {
    public static final Item BLANK_MANGA_BOOK = registerItem(
            "blank_manga_book",
            BlankMangaBookItem::new,
            new Item.Properties().stacksTo(16)
    );

    public static final Item MANGA_BOOK = registerItem(
            "manga_book",
            MangaBookItem::new,
            new Item.Properties().stacksTo(1)
    );

    private ModItems() {
    }

    private static Item registerItem(String name, Function<Item.Properties, Item> factory, Item.Properties properties) {
        Identifier id = Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, name);
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, id);
        Item item = factory.apply(properties.setId(key));
        return Registry.register(BuiltInRegistries.ITEM, key, item);
    }

    public static void register() {
        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.TOOLS_AND_UTILITIES).register(output -> {
            output.accept(BLANK_MANGA_BOOK);
        });
    }
}
