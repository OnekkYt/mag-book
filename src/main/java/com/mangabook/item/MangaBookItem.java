package com.mangabook.item;

import com.mangabook.component.MangaBookData;
import com.mangabook.registry.ModComponents;
import com.mangabook.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.level.Level;

import java.util.function.Consumer;

public class MangaBookItem extends Item {
    public MangaBookItem(Properties properties) {
        super(properties);
    }

    public static ItemStack createStack(MangaBookData data) {
        ItemStack stack = new ItemStack(ModItems.MANGA_BOOK);
        stack.set(ModComponents.MANGA_BOOK_DATA, data);
        return stack;
    }

    public static MangaBookData getBookData(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        MangaBookData v2 = stack.get(ModComponents.MANGA_BOOK_DATA);
        if (v2 != null && v2.isValid()) return v2;
        MangaBookData v1 = stack.get(ModComponents.LEGACY_MANGA_BOOK_DATA);
        return (v1 != null && v1.isValid()) ? v1 : null;
    }

    @Override
    public Component getName(ItemStack stack) {
        MangaBookData data = getBookData(stack);
        if (data != null && data.isValid() && data.title() != null && !data.title().isBlank()) {
            return Component.literal(data.title());
        }
        return super.getName(stack);
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide()) {
            MangaBookData data = getBookData(stack);
            if (data != null && data.isValid()) {
                ClientScreenHooks.openReader(stack);
            } else {
                ClientScreenHooks.openCreator();
            }
        }
        return InteractionResult.SUCCESS;
    }

    @Override
    public void appendHoverText(
            ItemStack stack,
            TooltipContext context,
            TooltipDisplay tooltipDisplay,
            Consumer<Component> tooltipAdder,
            TooltipFlag flag
    ) {
        MangaBookData data = getBookData(stack);
        if (data != null && data.isValid()) {
            if (data.author() != null && !data.author().isBlank()) {
                tooltipAdder.accept(Component.literal("by " + data.author()).withStyle(ChatFormatting.GRAY));
            }
            if (data.isVideo()) {
                tooltipAdder.accept(Component.literal("MP4 Media Book (v2)").withStyle(ChatFormatting.LIGHT_PURPLE));
                tooltipAdder.accept(Component.literal("Right-click to play video").withStyle(ChatFormatting.DARK_GRAY));
            } else if (data.isCode()) {
                String lang = data.codeLanguage() == null || data.codeLanguage().isBlank()
                        ? "CODE" : data.codeLanguage().toUpperCase();
                tooltipAdder.accept(Component.literal("Code Book (" + lang + ") • v2").withStyle(ChatFormatting.GREEN));
                tooltipAdder.accept(Component.literal("Right-click to read / copy code").withStyle(ChatFormatting.DARK_GRAY));
            } else {
                String dirLabel = data.rightToLeft() ? "Manga (RTL)" : "Comic (LTR)";
                tooltipAdder.accept(Component.literal(data.pageCount() + " pages • " + dirLabel + " • v2")
                        .withStyle(ChatFormatting.AQUA));
                if (data.currentPage() > 0) {
                    tooltipAdder.accept(Component.literal("Bookmark: Page " + (data.currentPage() + 1) + " / " + data.pageCount())
                            .withStyle(ChatFormatting.YELLOW));
                }
                tooltipAdder.accept(Component.literal("Right-click to read").withStyle(ChatFormatting.DARK_GRAY));
            }
        } else {
            tooltipAdder.accept(Component.literal("Unbound Mag Book v2 — Right-click to open creator")
                    .withStyle(ChatFormatting.GRAY));
        }
    }
}
