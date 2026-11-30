package com.mangabook.registry;

import com.mangabook.MangaBookMod;
import com.mangabook.recipe.MangaBookCloningRecipe;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.crafting.RecipeSerializer;

public final class ModRecipes {
    public static final RecipeSerializer<MangaBookCloningRecipe> MANGA_BOOK_CLONING = Registry.register(
            BuiltInRegistries.RECIPE_SERIALIZER,
            Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "crafting_special_manga_cloning"),
            new RecipeSerializer<>(MangaBookCloningRecipe.MAP_CODEC, MangaBookCloningRecipe.STREAM_CODEC)
    );

    private ModRecipes() {
    }

    public static void register() {
        // Static initializer registers recipe serializers
    }
}
