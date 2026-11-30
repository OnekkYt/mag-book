package com.mangabook.client;

import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.ConversionOptions;
import com.mangabook.converter.MangaConverter;
import com.mangabook.converter.VanillaBookExporter;
import com.mangabook.converter.VanillaBrailleBookWriter;
import com.mangabook.network.ModNetworking;
import com.mangabook.network.PageChunkAssembler;
import com.mangabook.registry.ModComponents;
import com.mangabook.registry.ModItems;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundEditBookPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class ClientBookActions {
    private static final int OFFHAND_PACKET_SLOT = 40;
    // Paper/Spigot rejects ServerboundEditBookPacket sent faster than 20 ticks (1.0s) with "Book edited too quickly!"
    private static final long MIN_BOOK_EDIT_INTERVAL_MS = 1650L;

    private static volatile int serverMode = 0; // 0 = unknown/none, 1 = Fabric, 2 = Paper
    private static volatile long lastBookEditSentMs = 0L;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MangaBook-Converter");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService UPLOAD_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MangaBook-Uploader");
        t.setDaemon(true);
        return t;
    });

    private ClientBookActions() {
    }

    public static void setServerMode(int mode) {
        serverMode = mode;
    }

    public static void resetServerMode() {
        serverMode = 0;
    }

    /**
     * True when connected to a Fabric server with MangaBook OR a Paper server with MangaBookPaper plugin!
     */
    public static boolean hasServerSupport() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null) return false;
        return serverMode != 0 || ClientPlayNetworking.canSend(ModNetworking.GiveMangaBookPayload.TYPE);
    }

    /**
     * True specifically when connected to a Paper server running MangaBookPaper plugin.
     */
    public static boolean isPaperServer() {
        if (serverMode == ModNetworking.SERVER_MODE_PAPER) return true;
        if (serverMode == ModNetworking.SERVER_MODE_FABRIC) return false;
        return ClientPlayNetworking.canSend(ModNetworking.GiveMangaBookPayload.TYPE)
                && !ClientPlayNetworking.canSend(ModNetworking.GiveVanillaBookPayload.TYPE);
    }

    public static boolean isCreative() {
        Minecraft mc = Minecraft.getInstance();
        return mc.player != null && mc.player.isCreative();
    }

    public static int countItemInInventory(Item item) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        Inventory inv = mc.player.getInventory();
        int total = 0;
        int size = inv.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.is(item)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    public static int countBlankBooks() {
        return countItemInInventory(ModItems.BLANK_MANGA_BOOK);
    }

    /**
     * Counts Blank Manga Books created by the Paper plugin (minecraft:book named "Blank Manga Book")
     * plus vanilla Book & Quills (minecraft:writable_book), both accepted by MangaBookPaper!
     */
    public static int countPaperBlankBooks() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        Inventory inv = mc.player.getInventory();
        int total = 0;
        int size = inv.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.is(Items.WRITABLE_BOOK)) {
                total += stack.getCount();
            } else if (stack.is(Items.BOOK)) {
                Component customName = stack.get(DataComponents.CUSTOM_NAME);
                if (customName != null) {
                    String lower = customName.getString().toLowerCase();
                    if (lower.contains("blank mag book") || lower.contains("blank manga book")) {
                        total += stack.getCount();
                    }
                }
            }
        }
        return total;
    }

    public static int countVanillaMaterials() {
        return countItemInInventory(ModItems.BLANK_MANGA_BOOK) + countItemInInventory(Items.WRITABLE_BOOK);
    }

    public static List<Integer> findHotbarBookAndQuillSlots() {
        List<Integer> slots = new ArrayList<>();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return slots;
        Inventory inv = mc.player.getInventory();

        int selected = inv.getSelectedSlot();
        if (selected >= 0 && selected < 9 && inv.getItem(selected).is(Items.WRITABLE_BOOK)) {
            slots.add(selected);
        }
        if (mc.player.getOffhandItem().is(Items.WRITABLE_BOOK)) {
            slots.add(OFFHAND_PACKET_SLOT);
        }
        for (int i = 0; i < 9; i++) {
            if (i == selected) continue;
            if (inv.getItem(i).is(Items.WRITABLE_BOOK)) {
                slots.add(i);
            }
        }
        return slots;
    }

    public static int countHotbarBookAndQuills() {
        return findHotbarBookAndQuillSlots().size();
    }

    public static boolean hasPhysicalBookInInventory(String bookId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || bookId == null || bookId.isBlank()) return false;
        Inventory inv = mc.player.getInventory();
        int size = inv.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.is(ModItems.MANGA_BOOK)) {
                MangaBookData data = stack.get(ModComponents.MANGA_BOOK_DATA);
                if (data != null && bookId.equals(data.bookId())) {
                    return true;
                }
            } else if (stack.is(Items.WRITTEN_BOOK)) {
                Optional<String> embeddedId = VanillaBrailleBookWriter.extractBookIdFromWrittenBook(stack);
                if (embeddedId.isPresent() && bookId.equals(embeddedId.get())) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void convertAndGive(
            Path sourcePath,
            ConversionOptions options,
            boolean vanillaMode,
            boolean consumeBlankBook,
            MangaConverter.ProgressListener progress,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();

        if (!serverSupported) {
            if (countHotbarBookAndQuills() <= 0) {
                if (onError != null) {
                    onError.accept("Put a vanilla Book and Quill in your hotbar (slots 1-9) to write manga on this server!");
                }
                return;
            }
            convertAndWriteToVanillaBookAndQuill(sourcePath, options, progress, onSuccess, onError);
            return;
        }

        // Paper server always uses HD Manga Books (backed by Paper WrittenBook + PDC + chunked HD sync)
        boolean effectiveVanillaMode = !paper && vanillaMode;

        if (!isCreative()) {
            if (paper) {
                if (countPaperBlankBooks() <= 0) {
                    if (onError != null) {
                        onError.accept("Need 1 Blank Manga Book (Book + Ink Sac + Paper) or Book & Quill in inventory!");
                    }
                    return;
                }
            } else if (effectiveVanillaMode) {
                if (countVanillaMaterials() <= 0) {
                    if (onError != null) {
                        onError.accept("Need at least 1 Blank Manga Book or Book and Quill in your inventory!");
                    }
                    return;
                }
            } else {
                if (countBlankBooks() <= 0) {
                    if (onError != null) {
                        onError.accept("Need 1 Blank Manga Book in your inventory! Craft with Book + Ink Sac + Paper.");
                    }
                    return;
                }
            }
        }

        WORKER.submit(() -> {
            try {
                MangaBookData data = MangaConverter.convert(sourcePath, options, progress);
                if (effectiveVanillaMode) {
                    if (progress != null) {
                        progress.onProgress(1, 1, "Generating vanilla Written Book pages...");
                    }
                    List<ItemStack> vanillaBooks = VanillaBookExporter.createVanillaBooks(data);
                    Minecraft.getInstance().execute(() -> {
                        int limit = isCreative() ? vanillaBooks.size() : Math.min(vanillaBooks.size(), countVanillaMaterials());
                        if (limit <= 0) {
                            if (onError != null) {
                                onError.accept("Out of Blank Manga Books / Book and Quills!");
                            }
                            return;
                        }
                        sendVanillaBooksToServer(vanillaBooks.subList(0, limit));
                        if (limit < vanillaBooks.size()) {
                            sendChatFeedback("Bound " + limit + " of " + vanillaBooks.size()
                                    + " volumes (ran out of Book & Quills / Blank Manga Books).", ChatFormatting.YELLOW);
                        }
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                } else {
                    Minecraft.getInstance().execute(() -> {
                        if (!isCreative()) {
                            int available = paper ? countPaperBlankBooks() : countBlankBooks();
                            if (available <= 0) {
                                if (onError != null) {
                                    onError.accept("Need 1 Blank Manga Book in your inventory to bind!");
                                }
                                return;
                            }
                        }
                        sendMangaBookToServer(data, true);
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                    uploadPagesIfRemoteServer(data);
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.error("Conversion failed for {}", sourcePath, e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    private static void convertAndWriteToVanillaBookAndQuill(
            Path sourcePath,
            ConversionOptions options,
            MangaConverter.ProgressListener progress,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        WORKER.submit(() -> {
            try {
                MangaBookData data = MangaConverter.convert(sourcePath, options, progress);
                if (progress != null) {
                    progress.onProgress(1, 1, "Writing Braille manga pages to Book & Quill...");
                }
                List<VanillaBrailleBookWriter.VanillaVolume> volumes = VanillaBrailleBookWriter.buildVolumes(data);
                writeVolumesToHotbarQuills(data, volumes, onSuccess, onError);
            } catch (Exception e) {
                MangaBookMod.LOGGER.error("Vanilla multiplayer conversion failed for {}", sourcePath, e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    private static void writeVolumesToHotbarQuills(
            MangaBookData data,
            List<VanillaBrailleBookWriter.VanillaVolume> volumes,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        if (volumes.isEmpty()) {
            Minecraft.getInstance().execute(() -> {
                if (onError != null) onError.accept("No pages were generated.");
            });
            return;
        }

        List<Integer> slots = new ArrayList<>();
        Object lock = new Object();
        Minecraft.getInstance().execute(() -> {
            synchronized (lock) {
                slots.addAll(findHotbarBookAndQuillSlots());
                lock.notifyAll();
            }
        });
        synchronized (lock) {
            try {
                lock.wait(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        if (slots.isEmpty()) {
            Minecraft.getInstance().execute(() -> {
                if (onError != null) {
                    onError.accept("Put a vanilla Book and Quill in your hotbar (slots 1-9) to write this manga!");
                }
            });
            return;
        }

        int count = Math.min(volumes.size(), slots.size());
        for (int i = 0; i < count; i++) {
            // Respect Paper/Spigot's book edit rate limit (>= 1.65s between any two ServerboundEditBookPackets)
            long elapsed = System.currentTimeMillis() - lastBookEditSentMs;
            if (elapsed < MIN_BOOK_EDIT_INTERVAL_MS) {
                try {
                    Thread.sleep(MIN_BOOK_EDIT_INTERVAL_MS - elapsed);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            VanillaBrailleBookWriter.VanillaVolume vol = volumes.get(i);
            int slot = slots.get(i);
            int volNum = i + 1;
            lastBookEditSentMs = System.currentTimeMillis();
            Minecraft.getInstance().execute(() -> {
                ClientPacketListener conn = Minecraft.getInstance().getConnection();
                if (conn != null) {
                    conn.send(new ServerboundEditBookPacket(slot, vol.pages(), Optional.of(vol.title())));
                }
            });
            if (count > 1 && volNum < count) {
                sendChatFeedback("Signed volume " + volNum + "/" + count + " (pausing briefly for server rate limit)...",
                        ChatFormatting.GRAY);
            }
        }

        int finalCount = count;
        int totalVols = volumes.size();

        // Automatically upload metadata + HD pages to the standalone Cloud Backend so friends can read in HD!
        if (CloudBackendClient.isEnabled()) {
            CloudBackendClient.uploadBookAsync(
                    data,
                    msg -> sendChatFeedback(msg, ChatFormatting.AQUA),
                    err -> sendChatFeedback(err, ChatFormatting.YELLOW)
            );
        }

        Minecraft.getInstance().execute(() -> {
            if (finalCount < totalVols) {
                sendChatFeedback("Signed " + finalCount + " of " + totalVols
                        + " volume(s) (put more Book & Quills in hotbar for remaining volumes).", ChatFormatting.YELLOW);
            } else {
                String cloudNote = CloudBackendClient.isEnabled() ? " Syncing HD pages to cloud for friends..." : "";
                sendChatFeedback("Signed " + finalCount + " vanilla Written Book(s)! Right-click for HD reader, Shift+Right-click for vanilla view." + cloudNote,
                        ChatFormatting.GREEN);
            }
            if (onSuccess != null) onSuccess.accept(data);
        });
    }

    public static void giveExistingBook(
            MangaBookData data,
            boolean vanillaMode,
            Consumer<String> onDone,
            Consumer<String> onError
    ) {
        if (!hasServerSupport()) {
            if (countHotbarBookAndQuills() <= 0) {
                if (onError != null) {
                    onError.accept("Put a vanilla Book and Quill in your hotbar (slots 1-9) first!");
                }
                return;
            }
            WORKER.submit(() -> {
                try {
                    List<VanillaBrailleBookWriter.VanillaVolume> vols = VanillaBrailleBookWriter.buildVolumes(data);
                    writeVolumesToHotbarQuills(data, vols,
                            d -> {
                                if (onDone != null) onDone.accept("Wrote '" + d.title() + "' to hotbar Book & Quill!");
                            },
                            onError);
                } catch (Exception e) {
                    String msg = e.getMessage() != null ? e.getMessage() : "Failed to write book";
                    Minecraft.getInstance().execute(() -> {
                        if (onError != null) onError.accept(msg);
                    });
                }
            });
            return;
        }

        boolean paper = isPaperServer();
        boolean effectiveVanilla = !paper && vanillaMode;

        if (!isCreative()) {
            if (paper) {
                if (countPaperBlankBooks() <= 0) {
                    if (onError != null) {
                        onError.accept("Need 1 Blank Manga Book (Book + Ink Sac + Paper) or Book & Quill!");
                    }
                    return;
                }
            } else if (!effectiveVanilla && countBlankBooks() <= 0) {
                if (onError != null) {
                    onError.accept("Need 1 Blank Manga Book to bind a copy! (Craft: Book + Ink Sac + Paper)");
                }
                return;
            } else if (effectiveVanilla && countVanillaMaterials() <= 0) {
                if (onError != null) {
                    onError.accept("Need at least 1 Blank Manga Book or Book and Quill to print!");
                }
                return;
            }
        }

        if (!effectiveVanilla) {
            sendMangaBookToServer(data, true);
            uploadPagesIfRemoteServer(data);
            if (onDone != null) {
                onDone.accept((isCreative() ? "Gave" : "Bound") + " Manga Book: " + data.title());
            }
            return;
        }

        WORKER.submit(() -> {
            try {
                List<ItemStack> vanillaBooks = VanillaBookExporter.createVanillaBooks(data);
                Minecraft.getInstance().execute(() -> {
                    int limit = isCreative() ? vanillaBooks.size() : Math.min(vanillaBooks.size(), countVanillaMaterials());
                    if (limit <= 0) {
                        if (onError != null) onError.accept("Need a Blank Manga Book or Book and Quill to print!");
                        return;
                    }
                    sendVanillaBooksToServer(vanillaBooks.subList(0, limit));
                    if (onDone != null) {
                        onDone.accept("Printed " + limit + " vanilla Written Book(s) for " + data.title());
                    }
                });
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : "Export failed";
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    public static void importAllFromImportFolder(
            boolean vanillaMode,
            boolean rightToLeft,
            boolean twoPageSpread,
            boolean autoSplitTall,
            boolean autoSplitWide,
            MangaConverter.ProgressListener progress,
            Consumer<String> onComplete,
            Consumer<String> onError
    ) {
        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();
        boolean creative = isCreative();
        boolean effectiveVanilla = !paper && vanillaMode;

        int availableBooks;
        if (!serverSupported) {
            availableBooks = countHotbarBookAndQuills();
            if (availableBooks <= 0) {
                if (onError != null) {
                    onError.accept("Put Book and Quill(s) in your hotbar (slots 1-9) to import on this server!");
                }
                return;
            }
        } else if (creative) {
            availableBooks = Integer.MAX_VALUE;
        } else if (paper) {
            availableBooks = countPaperBlankBooks();
            if (availableBooks <= 0) {
                if (onError != null) {
                    onError.accept("Need Blank Manga Book(s) (Book + Ink Sac + Paper) or Book & Quill(s) in inventory!");
                }
                return;
            }
        } else {
            availableBooks = effectiveVanilla ? countVanillaMaterials() : countBlankBooks();
            if (availableBooks <= 0) {
                if (onError != null) {
                    onError.accept(effectiveVanilla
                            ? "Need Blank Manga Books or Book & Quills in your inventory!"
                            : "Need Blank Manga Books in your inventory! Craft with Book + Ink Sac + Paper.");
                }
                return;
            }
        }

        WORKER.submit(() -> {
            List<Path> items = MangaConverter.findImportableItems();
            if (items.isEmpty()) {
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) {
                        onError.accept("Import folder is empty! Place .cbz, .zip, images, or folders in: "
                                + BookStorage.getImportDir());
                    }
                });
                return;
            }

            int created = 0;
            int remainingBudget = availableBooks;
            boolean stoppedByMaterials = false;
            String author = getPlayerName();

            for (int i = 0; i < items.size(); i++) {
                if ((!serverSupported || !creative) && remainingBudget <= 0) {
                    stoppedByMaterials = true;
                    break;
                }
                Path item = items.get(i);
                String defaultTitle = MangaConverter.deriveDefaultTitle(item);
                int itemIndex = i;
                ConversionOptions opts = new ConversionOptions(
                        defaultTitle,
                        author,
                        rightToLeft,
                        twoPageSpread,
                        autoSplitTall,
                        autoSplitWide,
                        false,
                        ConversionOptions.DEFAULT_MAX_PAGE_HEIGHT
                );
                try {
                    MangaBookData data = MangaConverter.convert(item, opts, (done, tot, status) -> {
                        if (progress != null) {
                            progress.onProgress(itemIndex * 100 + (tot > 0 ? (done * 100 / tot) : 0),
                                    items.size() * 100,
                                    "[" + (itemIndex + 1) + "/" + items.size() + "] " + status);
                        }
                    });
                    if (!serverSupported) {
                        List<VanillaBrailleBookWriter.VanillaVolume> vols = VanillaBrailleBookWriter.buildVolumes(data);
                        int toUse = Math.min(vols.size(), remainingBudget);
                        if (toUse > 0) {
                            writeVolumesToHotbarQuills(data, vols.subList(0, toUse), null, null);
                            remainingBudget -= toUse;
                            created++;
                        }
                        if (toUse < vols.size()) {
                            stoppedByMaterials = true;
                            break;
                        }
                    } else if (effectiveVanilla) {
                        List<ItemStack> books = VanillaBookExporter.createVanillaBooks(data);
                        int toSend = creative ? books.size() : Math.min(books.size(), remainingBudget);
                        if (toSend > 0) {
                            List<ItemStack> slice = books.subList(0, toSend);
                            Minecraft.getInstance().execute(() -> sendVanillaBooksToServer(slice));
                            if (!creative) remainingBudget -= toSend;
                            created++;
                        }
                        if (toSend < books.size()) {
                            stoppedByMaterials = true;
                            break;
                        }
                    } else {
                        Minecraft.getInstance().execute(() -> sendMangaBookToServer(data, true));
                        uploadPagesIfRemoteServer(data);
                        if (!creative) remainingBudget--;
                        created++;
                    }
                } catch (Exception e) {
                    MangaBookMod.LOGGER.warn("Skipping {} during batch import: {}", item, e.getMessage());
                }
            }

            int finalCreated = created;
            boolean finalStopped = stoppedByMaterials;
            Minecraft.getInstance().execute(() -> {
                if (finalCreated > 0) {
                    if (onComplete != null) {
                        String suffix = finalStopped ? " (stopped: ran out of blank books / hotbar quills)" : "";
                        onComplete.accept((serverSupported && creative ? "Imported " : "Bound ") + finalCreated + " book(s)" + suffix);
                    }
                } else {
                    if (onError != null) {
                        onError.accept("No valid images found in import folder.");
                    }
                }
            });
        });
    }

    public static void sendChatFeedback(String message, ChatFormatting color) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(
                        Component.literal("[Mag Book] ").withStyle(ChatFormatting.GOLD)
                                .append(Component.literal(message).withStyle(color))
                );
            }
        });
    }

    private static void sendMangaBookToServer(MangaBookData data, boolean consumeBlankBook) {
        if (ClientPlayNetworking.canSend(ModNetworking.GiveMangaBookPayload.TYPE)) {
            ClientPlayNetworking.send(new ModNetworking.GiveMangaBookPayload(data, consumeBlankBook));
        }
    }

    private static void sendVanillaBooksToServer(List<ItemStack> books) {
        if (ClientPlayNetworking.canSend(ModNetworking.GiveVanillaBookPayload.TYPE)) {
            for (ItemStack book : books) {
                ClientPlayNetworking.send(new ModNetworking.GiveVanillaBookPayload(book));
            }
        }
    }

    /**
     * Streams PNG pages in <= 24 KB chunks to a remote Fabric OR Paper server so every player
     * with the client mod can read shared Manga Books in full HD!
     */
    private static void uploadPagesIfRemoteServer(MangaBookData data) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.hasSingleplayerServer() || !hasServerSupport()) {
            return;
        }
        UPLOAD_WORKER.submit(() -> {
            for (int i = 0; i < data.pageCount(); i++) {
                try {
                    if (mc.getConnection() == null) return;
                    byte[] bytes = BookStorage.readPageBytes(data.bookId(), i);
                    if (bytes == null || bytes.length == 0 || bytes.length > ModNetworking.MAX_PAGE_BYTES) {
                        continue;
                    }
                    List<byte[]> chunks = PageChunkAssembler.split(bytes);
                    int total = chunks.size();
                    int pageIdx = i;
                    for (int c = 0; c < total; c++) {
                        if (mc.getConnection() == null) return;
                        int chunkIdx = c;
                        byte[] chunkData = chunks.get(c);
                        mc.execute(() -> {
                            if (ClientPlayNetworking.canSend(ModNetworking.UploadPageChunkPayload.TYPE)) {
                                ClientPlayNetworking.send(new ModNetworking.UploadPageChunkPayload(
                                        data.bookId(), pageIdx, chunkIdx, total, chunkData));
                            }
                        });
                        // Gentle 20ms pacing per 24KB chunk (~1.2 MB/s) so Paper/Velocity never drops packets
                        Thread.sleep(20);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (IOException e) {
                    MangaBookMod.LOGGER.warn("Failed uploading page {} of {}", i, data.bookId(), e);
                }
            }
        });
    }

    public static String getPlayerName() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            return mc.player.getName().getString();
        }
        return "Player";
    }
}
