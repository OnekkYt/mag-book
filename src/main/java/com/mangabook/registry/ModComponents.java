package com.mangabook.registry;

import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

public final class ModComponents {
    // New v2 data component ID — intentionally incompatible with v1 items
    public static final DataComponentType<MangaBookData> MANGA_BOOK_DATA = Registry.register(
            BuiltInRegistries.DATA_COMPONENT_TYPE,
            Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "mag_book_data_v2"),
            DataComponentType.<MangaBookData>builder()
                    .persistent(MangaBookData.CODEC)
                    .networkSynchronized(MangaBookData.STREAM_CODEC)
                    .build()
    );

    private ModComponents() {
    }

    public static void register() {
        // Static initializer registers components
    }
}
