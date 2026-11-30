package com.mangabook;

import com.mangabook.converter.BookStorage;
import com.mangabook.network.ModNetworking;
import com.mangabook.registry.ModComponents;
import com.mangabook.registry.ModItems;
import com.mangabook.registry.ModRecipes;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MangaBookMod implements ModInitializer {
    public static final String MOD_ID = "mangabook";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        BookStorage.ensureDirectories();
        ModComponents.register();
        ModItems.register();
        ModRecipes.register();
        ModNetworking.register();
        LOGGER.info("MangaBook initialized! Import folder: {}", BookStorage.getImportDir());
    }
}
