package com.mangabook.recipe;

import com.mangabook.component.MangaBookData;
import com.mangabook.item.MangaBookItem;
import com.mangabook.registry.ModComponents;
import com.mangabook.registry.ModItems;
import com.mangabook.registry.ModRecipes;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.NonNullList;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

/**
 * Survival-friendly crafting recipe to copy a bound Manga Book using Blank Manga Books.
 * Place 1 Manga Book + 1..8 Blank Manga Books in a crafting grid to duplicate it,
 * keeping the original Manga Book intact (just like vanilla Written Book cloning).
 */
public class MangaBookCloningRecipe extends CustomRecipe {
    public static final MapCodec<MangaBookCloningRecipe> MAP_CODEC = MapCodec.unit(MangaBookCloningRecipe::new);
    public static final StreamCodec<RegistryFriendlyByteBuf, MangaBookCloningRecipe> STREAM_CODEC =
            StreamCodec.unit(new MangaBookCloningRecipe());

    @Override
    public boolean matches(CraftingInput input, Level level) {
        ItemStack sourceBook = ItemStack.EMPTY;
        int blankCount = 0;

        for (int i = 0; i < input.size(); i++) {
            ItemStack stack = input.getItem(i);
            if (stack.isEmpty()) continue;

            if (stack.is(ModItems.MANGA_BOOK)) {
                if (!sourceBook.isEmpty()) return false;
                MangaBookData data = stack.get(ModComponents.MANGA_BOOK_DATA);
                if (data == null || !data.isValid()) return false;
                sourceBook = stack;
            } else if (stack.is(ModItems.BLANK_MANGA_BOOK)) {
                blankCount++;
            } else {
                return false;
            }
        }
        return !sourceBook.isEmpty() && blankCount > 0;
    }

    @Override
    public ItemStack assemble(CraftingInput input) {
        ItemStack sourceBook = ItemStack.EMPTY;
        int blankCount = 0;

        for (int i = 0; i < input.size(); i++) {
            ItemStack stack = input.getItem(i);
            if (stack.isEmpty()) continue;

            if (stack.is(ModItems.MANGA_BOOK)) {
                if (!sourceBook.isEmpty()) return ItemStack.EMPTY;
                sourceBook = stack;
            } else if (stack.is(ModItems.BLANK_MANGA_BOOK)) {
                blankCount++;
            } else {
                return ItemStack.EMPTY;
            }
        }

        if (sourceBook.isEmpty() || blankCount <= 0) {
            return ItemStack.EMPTY;
        }
        MangaBookData data = sourceBook.get(ModComponents.MANGA_BOOK_DATA);
        if (data == null || !data.isValid()) {
            return ItemStack.EMPTY;
        }

        // Fresh copy starts at page 1 (index 0)
        MangaBookData freshCopy = data.withReadingState(0, data.rightToLeft(), data.twoPageSpread());
        ItemStack result = MangaBookItem.createStack(freshCopy);
        result.setCount(blankCount);
        return result;
    }

    @Override
    public NonNullList<ItemStack> getRemainingItems(CraftingInput input) {
        NonNullList<ItemStack> remaining = NonNullList.withSize(input.size(), ItemStack.EMPTY);
        for (int i = 0; i < remaining.size(); i++) {
            ItemStack stack = input.getItem(i);
            if (stack.is(ModItems.MANGA_BOOK)) {
                remaining.set(i, stack.copyWithCount(1));
                break;
            }
        }
        return remaining;
    }

    @Override
    public RecipeSerializer<MangaBookCloningRecipe> getSerializer() {
        return ModRecipes.MANGA_BOOK_CLONING;
    }
}
