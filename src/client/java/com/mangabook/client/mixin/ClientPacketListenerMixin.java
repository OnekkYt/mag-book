package com.mangabook.client.mixin;

import com.mangabook.client.ClientBookActions;
import com.mangabook.client.CloudBackendClient;
import com.mangabook.client.gui.MangaBookReaderScreen;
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
 * Intercepts vanilla ClientboundOpenBookPacket when right-clicking a MangaBook-tagged Written Book
 * on unmodded servers (no server plugin needed!):
 *  - If pages exist locally -> opens HD MangaBookReaderScreen immediately with ZERO flash!
 *  - If not on disk yet -> fetches metadata & streams HD pages from the MangaBook Cloud Backend!
 *  - Hold Shift + Right-Click anytime to open the vanilla Braille Written Book screen instead.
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
            mc.execute(() -> mc.gui.setScreen(new MangaBookReaderScreen(data, copy)));
            return;
        }

        // Not cached locally yet (e.g. a friend handed us this vanilla Written Book!) -> fetch from Cloud Backend
        if (CloudBackendClient.isEnabled()) {
            ci.cancel();
            ClientBookActions.sendChatFeedback("Loading HD manga from cloud...", ChatFormatting.YELLOW);
            CloudBackendClient.fetchMetadataAsync(bookId, cloudOpt -> mc.execute(() -> {
                if (cloudOpt.isPresent()) {
                    mc.gui.setScreen(new MangaBookReaderScreen(cloudOpt.get(), copy));
                } else {
                    ClientBookActions.sendChatFeedback("Book not found on cloud yet — opening vanilla Braille view.", ChatFormatting.GRAY);
                    mc.gui.setScreen(new BookViewScreen(BookViewScreen.BookAccess.fromItem(copy)));
                }
            }));
        }
    }
}
