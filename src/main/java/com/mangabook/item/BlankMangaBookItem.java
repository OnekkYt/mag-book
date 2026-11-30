package com.mangabook.item;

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

public class BlankMangaBookItem extends Item {
    public BlankMangaBookItem(Properties properties) {
        super(properties);
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        if (level.isClientSide()) {
            ClientScreenHooks.openCreator();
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
        tooltipAdder.accept(Component.literal("Right-click to bind .pdf, .cbz, .zip, folders or images")
                .withStyle(ChatFormatting.GRAY));
        tooltipAdder.accept(Component.literal("Consumed when binding a book in Survival")
                .withStyle(ChatFormatting.YELLOW));
        tooltipAdder.accept(Component.literal("Combine with a Manga Book to clone copies")
                .withStyle(ChatFormatting.DARK_GRAY));
    }
}
