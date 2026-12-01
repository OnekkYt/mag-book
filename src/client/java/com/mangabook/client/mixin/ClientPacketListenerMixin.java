package com.mangabook.client.mixin;

import com.mangabook.client.ClientBookActions;
import com.mangabook.client.CloudBackendClient;
import com.mangabook.client.MangaBookClient;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.VanillaBrailleBookWriter;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundOpenBookPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

/**
 * Intercepts vanilla ClientboundOpenBookPacket ONLY for Mag Book v2 Written Books ([Mag Book v2] header).
 * Old v1 books are ignored and open as normal vanilla books.
 * Routes PAGES -> MangaBookReaderScreen, VIDEO -> MediaBookPlayerScreen, CODE -> CodeBookReaderScreen.
 * Hold Shift + Right-Click anytime to open the vanilla Written Book screen instead.
 */
@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {
    @Inject(method = "handleOpenBook", at = @At("HEAD"), cancellable = true)
    private void mangabook$interceptOpenBook(ClientboundOpenBookPacket packet, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.isShiftKeyDown()) {
            return;
        }
        ItemStack stack = mc.player.getItemInHand(packet.getHand());
        if (!stack.is(Items.WRITTEN_BOOK)) {
            return;
        }
        // Strictly v2 only — old v1 books return empty and open normally
        Optional<String> bookIdOpt = VanillaBrailleBookWriter.extractBookIdFromWrittenBook(stack);
        if (bookIdOpt.isEmpty()) {
            return;
        }
        String bookId = bookIdOpt.get();
        ItemStack copy = stack.copy();

        Optional<MangaBookData> localData = BookStorage.loadMetadata(bookId);
        if (localData.isPresent()) {
            ci.cancel();
            MangaBookData data = localData.get();
            mc.execute(() -> mc.gui.setScreen(MangaBookClient.createReaderScreen(data, copy)));
            return;
        }

        if (CloudBackendClient.isEnabled()) {
            ci.cancel();
            ClientBookActions.sendChatFeedback("Loading Mag Book v2 from cloud...", ChatFormatting.YELLOW);
            CloudBackendClient.fetchMetadataAsync(bookId, cloudOpt -> mc.execute(() -> {
                if (cloudOpt.isPresent()) {
                    mc.gui.setScreen(MangaBookClient.createReaderScreen(cloudOpt.get(), copy));
                } else {
                    ClientBookActions.sendChatFeedback("Book not found on cloud yet — opening vanilla view.", ChatFormatting.GRAY);
                    mc.gui.setScreen(new BookViewScreen(BookViewScreen.BookAccess.fromItem(copy)));
                }
            }));
        }
    }
}
