package com.mangabook.client;

import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.ConversionOptions;
import com.mangabook.converter.MangaConverter;
import com.mangabook.converter.VanillaBookExporter;
import com.mangabook.converter.VanillaBrailleBookWriter;
import com.mangabook.item.MangaBookItem;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ClientBookActions {
    private static final int OFFHAND_PACKET_SLOT = 40;
    // Generous 2.6s cooldown between ANY two ServerboundEditBookPackets so multi-volume books
    // NEVER trigger Paper/Spigot/Proxy "Book edited too quickly!"
    private static final long MIN_BOOK_EDIT_INTERVAL_MS = 2600L;

    private static volatile int serverMode = 0; // 0 = unknown/none, 1 = Fabric, 2 = Paper
    private static volatile long lastBookEditSentMs = 0L;

    private static final AtomicBoolean CANCEL_FLAG = new AtomicBoolean(false);
    private static volatile boolean operationRunning = false;
    private static volatile Future<?> activeWorkerFuture = null;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MagBook-Converter");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService UPLOAD_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MagBook-Uploader");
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

    public static boolean isOperationRunning() {
        return operationRunning;
    }

    public static void cancelCurrentOperation() {
        CANCEL_FLAG.set(true);
        Future<?> f = activeWorkerFuture;
        if (f != null && !f.isDone()) {
            f.cancel(true);
        }
    }

    private static void startWorkerTask(Runnable task) {
        CANCEL_FLAG.set(false);
        operationRunning = true;
        activeWorkerFuture = WORKER.submit(() -> {
            try {
                task.run();
            } finally {
                operationRunning = false;
                activeWorkerFuture = null;
            }
        });
    }

    private static boolean cancellableSleep(long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (CANCEL_FLAG.get() || Thread.currentThread().isInterrupted()) {
                return false;
            }
            long rem = Math.min(100L, deadline - System.currentTimeMillis());
            if (rem <= 0) break;
            try {
                Thread.sleep(rem);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !CANCEL_FLAG.get();
    }

    public static boolean hasServerSupport() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null) return false;
        return serverMode != 0 || ClientPlayNetworking.canSend(ModNetworking.GiveMangaBookPayload.TYPE);
    }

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
                    String lower = customName.getString().toLowerCase(Locale.ROOT);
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
                MangaBookData data = MangaBookItem.getBookData(stack);
                if (data != null && data.isValid() && bookId.equals(data.bookId())) {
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

    private static String checkMaterialError(boolean vanillaMode) {
        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();
        boolean effectiveVanilla = !paper && vanillaMode;

        if (!serverSupported) {
            if (countHotbarBookAndQuills() <= 0) {
                return "Put a vanilla Book and Quill in your hotbar (slots 1-9) first!";
            }
            return null;
        }
        if (isCreative()) return null;

        if (paper) {
            if (countPaperBlankBooks() <= 0) {
                return "Need 1 Blank Mag Book (Book + Ink Sac + Paper) or Book & Quill in inventory!";
            }
        } else if (effectiveVanilla) {
            if (countVanillaMaterials() <= 0) {
                return "Need at least 1 Blank Mag Book or Book and Quill in inventory!";
            }
        } else {
            if (countBlankBooks() <= 0) {
                return "Need 1 Blank Mag Book in inventory! Craft with Book + Ink Sac + Paper.";
            }
        }
        return null;
    }

    /**
     * Converts & binds a PDF, MP4 video, CBZ/ZIP archive, folder, or image into a Mag Book v2!
     */
    public static void convertAndGive(
            Path sourcePath,
            ConversionOptions options,
            boolean vanillaMode,
            boolean consumeBlankBook,
            MangaConverter.ProgressListener progress,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        if (sourcePath != null && Files.isRegularFile(sourcePath)
                && MangaConverter.isSupportedVideo(sourcePath.getFileName().toString())) {
            convertAndGiveMp4(sourcePath, options.title(), options.author(), progress, onSuccess, onError);
            return;
        }

        String matErr = checkMaterialError(vanillaMode);
        if (matErr != null) {
            if (onError != null) onError.accept(matErr);
            return;
        }

        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();
        boolean effectiveVanillaMode = !paper && vanillaMode;

        startWorkerTask(() -> {
            try {
                MangaBookData data = MangaConverter.convert(sourcePath, options, progress, CANCEL_FLAG);
                if (CANCEL_FLAG.get()) {
                    throw new MangaConverter.CancelledException();
                }

                if (!serverSupported) {
                    if (progress != null) {
                        progress.onProgress(1, 1, "Writing Mag Book v2 pages to Book & Quill...");
                    }
                    List<VanillaBrailleBookWriter.VanillaVolume> volumes = VanillaBrailleBookWriter.buildVolumes(data);
                    writeVolumesToHotbarQuills(data, volumes, true, progress, onSuccess, onError);
                    return;
                }

                if (effectiveVanillaMode) {
                    if (progress != null) {
                        progress.onProgress(1, 1, "Generating vanilla Written Book pages...");
                    }
                    List<ItemStack> vanillaBooks = VanillaBookExporter.createVanillaBooks(data);
                    if (CANCEL_FLAG.get()) throw new MangaConverter.CancelledException();

                    Minecraft.getInstance().execute(() -> {
                        int limit = isCreative() ? vanillaBooks.size() : Math.min(vanillaBooks.size(), countVanillaMaterials());
                        if (limit <= 0) {
                            if (onError != null) onError.accept("Out of Blank Mag Books / Book and Quills!");
                            return;
                        }
                        sendVanillaBooksToServer(vanillaBooks.subList(0, limit));
                        if (limit < vanillaBooks.size()) {
                            sendChatFeedback("Bound " + limit + " of " + vanillaBooks.size()
                                    + " volumes (ran out of Book & Quills / Blank Mag Books).", ChatFormatting.YELLOW);
                        }
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                } else {
                    Minecraft.getInstance().execute(() -> {
                        if (!isCreative()) {
                            int available = paper ? countPaperBlankBooks() : countBlankBooks();
                            if (available <= 0) {
                                if (onError != null) onError.accept("Need 1 Blank Mag Book in your inventory to bind!");
                                return;
                            }
                        }
                        sendMangaBookToServer(data, true);
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                    uploadPagesIfRemoteServer(data);
                    if (CloudBackendClient.isEnabled()) {
                        CloudBackendClient.uploadBookAsync(data, null, null);
                    }
                }
            } catch (MangaConverter.CancelledException ce) {
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept("Cancelled.");
                });
            } catch (Exception e) {
                MangaBookMod.LOGGER.error("Conversion failed for {}", sourcePath, e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    /**
     * Uploads an MP4 file (enforcing 20 MB normal / 1024 MB (1 GB) VIP limit), transcodes on Mag Book v2 cloud,
     * and binds it as a playable MP4 Media Book!
     */
    public static void convertAndGiveMp4(
            Path mp4Path,
            String title,
            String author,
            MangaConverter.ProgressListener progress,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        String matErr = checkMaterialError(false);
        if (matErr != null) {
            if (onError != null) onError.accept(matErr);
            return;
        }
        String playerName = getPlayerName();
        boolean serverSupported = hasServerSupport();

        startWorkerTask(() -> {
            try {
                MangaBookData data = CloudBackendClient.uploadMp4Sync(
                        mp4Path, title, author, playerName, CANCEL_FLAG, progress
                );
                if (CANCEL_FLAG.get()) {
                    throw new MangaConverter.CancelledException();
                }

                if (!serverSupported) {
                    if (progress != null) {
                        progress.onProgress(5, 5, "Signing MP4 Book & Quill...");
                    }
                    List<VanillaBrailleBookWriter.VanillaVolume> vols = VanillaBrailleBookWriter.buildVolumes(data);
                    writeVolumesToHotbarQuills(data, vols, false, progress, onSuccess, onError);
                } else {
                    Minecraft.getInstance().execute(() -> {
                        sendMangaBookToServer(data, true);
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                    uploadPagesIfRemoteServer(data);
                }
            } catch (MangaConverter.CancelledException ce) {
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept("Cancelled.");
                });
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("MP4 creation failed: {}", e.getMessage());
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    /**
     * Creates a Code Editor Book (PHP, Java, Python, JS, etc.):
     *  - Modded players see syntax-highlighted dark IDE CodeBookReaderScreen with Copy Code + Edit Copy.
     *  - Unmodded players read every line cleanly in vanilla Written Book pages!
     */
    public static void createAndGiveCodeBook(
            String title,
            String author,
            String language,
            String code,
            boolean vanillaMode,
            MangaConverter.ProgressListener progress,
            Consumer<MangaBookData> onSuccess,
            Consumer<String> onError
    ) {
        if (code == null || code.isBlank()) {
            if (onError != null) onError.accept("Code cannot be empty!");
            return;
        }
        String matErr = checkMaterialError(vanillaMode);
        if (matErr != null) {
            if (onError != null) onError.accept(matErr);
            return;
        }

        String lang = (language == null || language.isBlank()) ? "php" : language.toLowerCase(Locale.ROOT);
        String cleanTitle = (title == null || title.isBlank()) ? (lang.toUpperCase(Locale.ROOT) + " Script") : title.trim();
        String cleanAuthor = (author == null || author.isBlank()) ? getPlayerName() : author.trim();

        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();
        boolean effectiveVanilla = !paper && vanillaMode;

        startWorkerTask(() -> {
            try {
                if (progress != null) progress.onProgress(1, 3, "Saving " + lang.toUpperCase(Locale.ROOT) + " code book...");
                String shortHash = UUID.randomUUID().toString().substring(0, 6);
                String bookId = BookStorage.sanitizeBookId(cleanTitle + "_" + shortHash);
                MangaBookData data = MangaBookData.code(bookId, cleanTitle, cleanAuthor, lang);

                BookStorage.saveMetadata(data);
                BookStorage.saveCode(bookId, cleanTitle, cleanAuthor, lang, code);

                if (CANCEL_FLAG.get()) throw new MangaConverter.CancelledException();

                // Upload to Cloud Backend so all modded players get full code & syntax highlighting
                if (CloudBackendClient.isEnabled()) {
                    CloudBackendClient.uploadCodeAsync(
                            data, lang, code,
                            msg -> sendChatFeedback(msg, ChatFormatting.AQUA),
                            err -> sendChatFeedback(err, ChatFormatting.YELLOW)
                    );
                }

                if (!serverSupported) {
                    if (progress != null) progress.onProgress(2, 3, "Writing code pages to hotbar Book & Quill...");
                    List<VanillaBrailleBookWriter.VanillaVolume> vols = VanillaBrailleBookWriter.buildCodeVolumes(data, lang, code);
                    writeVolumesToHotbarQuills(data, vols, false, progress, onSuccess, onError);
                    return;
                }

                if (effectiveVanilla) {
                    List<ItemStack> books = VanillaBookExporter.createVanillaCodeBooks(data, lang, code);
                    Minecraft.getInstance().execute(() -> {
                        int limit = isCreative() ? books.size() : Math.min(books.size(), countVanillaMaterials());
                        if (limit <= 0) {
                            if (onError != null) onError.accept("Out of Book & Quills / Blank Mag Books!");
                            return;
                        }
                        sendVanillaBooksToServer(books.subList(0, limit));
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                } else {
                    // Send code chunks to Paper/Fabric server BEFORE GiveMangaBookPayload so Paper builds
                    // syntax-highlighted readable code pages for vanilla players immediately!
                    if (progress != null) progress.onProgress(2, 3, "Uploading code to server...");
                    uploadCodeToServerSync(bookId, lang, code);
                    if (CANCEL_FLAG.get()) throw new MangaConverter.CancelledException();

                    Minecraft.getInstance().execute(() -> {
                        sendMangaBookToServer(data, true);
                        if (onSuccess != null) onSuccess.accept(data);
                    });
                }
            } catch (MangaConverter.CancelledException ce) {
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept("Cancelled.");
                });
            } catch (Exception e) {
                MangaBookMod.LOGGER.error("Code book creation failed", e);
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) onError.accept(msg);
                });
            }
        });
    }

    private static void uploadCodeToServerSync(String bookId, String lang, String code) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null || !hasServerSupport()) return;
        byte[] bytes = code.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > ModNetworking.MAX_CODE_BYTES) return;

        List<byte[]> chunks = PageChunkAssembler.split(bytes);
        int total = chunks.size();
        for (int c = 0; c < total; c++) {
            if (CANCEL_FLAG.get() || mc.getConnection() == null) return;
            int chunkIdx = c;
            byte[] chunkData = chunks.get(c);
            mc.execute(() -> {
                if (ClientPlayNetworking.canSend(ModNetworking.UploadCodeChunkPayload.TYPE)) {
                    ClientPlayNetworking.send(new ModNetworking.UploadCodeChunkPayload(bookId, lang, chunkIdx, total, chunkData));
                }
            });
            if (!cancellableSleep(25)) return;
        }
        // Small grace delay so server processes final code chunk before GiveMangaBookPayload
        cancellableSleep(120);
    }

    private static void writeVolumesToHotbarQuills(
            MangaBookData data,
            List<VanillaBrailleBookWriter.VanillaVolume> volumes,
            boolean uploadPagesToCloud,
            MangaConverter.ProgressListener progress,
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
                    onError.accept("Put a vanilla Book and Quill in your hotbar (slots 1-9) first!");
                }
            });
            return;
        }

        int count = Math.min(volumes.size(), slots.size());
        int signed = 0;
        boolean cancelled = false;

        for (int i = 0; i < count; i++) {
            if (CANCEL_FLAG.get()) {
                cancelled = true;
                break;
            }
            // Wait >= 2.6s since last ServerboundEditBookPacket so multi-book signing NEVER hits "Book edited too quickly!"
            long elapsed = System.currentTimeMillis() - lastBookEditSentMs;
            if (elapsed < MIN_BOOK_EDIT_INTERVAL_MS) {
                long waitMs = MIN_BOOK_EDIT_INTERVAL_MS - elapsed;
                if (progress != null) {
                    progress.onProgress(i, count, "Signing book " + (i + 1) + "/" + count + " (anti-spam cooldown)...");
                }
                if (!cancellableSleep(waitMs)) {
                    cancelled = true;
                    break;
                }
            }
            if (CANCEL_FLAG.get()) {
                cancelled = true;
                break;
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
            signed++;
            if (progress != null) {
                progress.onProgress(volNum, count, "Signed volume " + volNum + "/" + count);
            }
            if (count > 1 && volNum < count) {
                sendChatFeedback("Signed volume " + volNum + "/" + count + " (waiting 2.6s for server cooldown)...",
                        ChatFormatting.GRAY);
            }
        }

        if (cancelled) {
            int finalSigned = signed;
            Minecraft.getInstance().execute(() -> {
                if (onError != null) {
                    onError.accept(finalSigned > 0
                            ? "Cancelled after signing " + finalSigned + "/" + count + " volume(s)."
                            : "Cancelled.");
                }
            });
            return;
        }

        if (uploadPagesToCloud && CloudBackendClient.isEnabled()) {
            CloudBackendClient.uploadBookAsync(
                    data,
                    msg -> sendChatFeedback(msg, ChatFormatting.AQUA),
                    err -> sendChatFeedback(err, ChatFormatting.YELLOW)
            );
        }

        int finalCount = signed;
        int totalVols = volumes.size();
        Minecraft.getInstance().execute(() -> {
            if (finalCount < totalVols) {
                sendChatFeedback("Signed " + finalCount + " of " + totalVols
                        + " volume(s) (put more Book & Quills in hotbar for remaining volumes).", ChatFormatting.YELLOW);
            } else {
                sendChatFeedback("Signed " + finalCount + " Mag Book v2 Written Book(s)! Right-click to open, Shift+Right-click for vanilla view.",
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
                if (onError != null) onError.accept("Put a vanilla Book and Quill in your hotbar (slots 1-9) first!");
                return;
            }
            startWorkerTask(() -> {
                try {
                    List<VanillaBrailleBookWriter.VanillaVolume> vols;
                    if (data.isCode()) {
                        String code = BookStorage.loadCode(data.bookId()).map(BookStorage.CodeDocument::code).orElse("");
                        vols = VanillaBrailleBookWriter.buildCodeVolumes(data, data.codeLanguage(), code);
                    } else {
                        vols = VanillaBrailleBookWriter.buildVolumes(data);
                    }
                    writeVolumesToHotbarQuills(data, vols, !data.isCode() && !data.isVideo(), null,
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

        String matErr = checkMaterialError(vanillaMode);
        if (matErr != null) {
            if (onError != null) onError.accept(matErr);
            return;
        }

        boolean paper = isPaperServer();
        boolean effectiveVanilla = !paper && vanillaMode;

        if (!effectiveVanilla) {
            startWorkerTask(() -> {
                if (data.isCode()) {
                    BookStorage.loadCode(data.bookId())
                            .ifPresent(doc -> uploadCodeToServerSync(data.bookId(), doc.language(), doc.code()));
                }
                Minecraft.getInstance().execute(() -> {
                    sendMangaBookToServer(data, true);
                    if (onDone != null) {
                        onDone.accept((isCreative() ? "Gave" : "Bound") + " Mag Book: " + data.title());
                    }
                });
                if (!data.isCode()) {
                    uploadPagesIfRemoteServer(data);
                }
            });
            return;
        }

        startWorkerTask(() -> {
            try {
                List<ItemStack> vanillaBooks = VanillaBookExporter.createVanillaBooks(data);
                Minecraft.getInstance().execute(() -> {
                    int limit = isCreative() ? vanillaBooks.size() : Math.min(vanillaBooks.size(), countVanillaMaterials());
                    if (limit <= 0) {
                        if (onError != null) onError.accept("Need a Blank Mag Book or Book and Quill to print!");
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
        String matErr = checkMaterialError(vanillaMode);
        if (matErr != null) {
            if (onError != null) onError.accept(matErr);
            return;
        }

        boolean serverSupported = hasServerSupport();
        boolean paper = isPaperServer();
        boolean creative = isCreative();
        boolean effectiveVanilla = !paper && vanillaMode;

        int availableBooks;
        if (!serverSupported) {
            availableBooks = countHotbarBookAndQuills();
        } else if (creative) {
            availableBooks = Integer.MAX_VALUE;
        } else if (paper) {
            availableBooks = countPaperBlankBooks();
        } else {
            availableBooks = effectiveVanilla ? countVanillaMaterials() : countBlankBooks();
        }

        startWorkerTask(() -> {
            List<Path> items = MangaConverter.findImportableItems();
            if (items.isEmpty()) {
                Minecraft.getInstance().execute(() -> {
                    if (onError != null) {
                        onError.accept("Import folder is empty! Place .mp4, .pdf, .cbz, .zip, images, or folders in: "
                                + BookStorage.getImportDir());
                    }
                });
                return;
            }

            int created = 0;
            int remainingBudget = availableBooks;
            boolean stoppedByMaterials = false;
            boolean cancelled = false;
            String author = getPlayerName();

            for (int i = 0; i < items.size(); i++) {
                if (CANCEL_FLAG.get()) {
                    cancelled = true;
                    break;
                }
                if ((!serverSupported || !creative) && remainingBudget <= 0) {
                    stoppedByMaterials = true;
                    break;
                }
                Path item = items.get(i);
                String defaultTitle = MangaConverter.deriveDefaultTitle(item);
                int itemIndex = i;
                try {
                    MangaBookData data;
                    if (Files.isRegularFile(item) && MangaConverter.isSupportedVideo(item.getFileName().toString())) {
                        data = CloudBackendClient.uploadMp4Sync(item, defaultTitle, author, author, CANCEL_FLAG, (d, t, s) -> {
                            if (progress != null) {
                                progress.onProgress(itemIndex * 100 + (t > 0 ? d * 100 / t : 0),
                                        items.size() * 100, "[" + (itemIndex + 1) + "/" + items.size() + "] " + s);
                            }
                        });
                    } else {
                        ConversionOptions opts = new ConversionOptions(
                                defaultTitle, author, rightToLeft, twoPageSpread,
                                autoSplitTall, autoSplitWide, false, ConversionOptions.DEFAULT_MAX_PAGE_HEIGHT
                        );
                        data = MangaConverter.convert(item, opts, (done, tot, status) -> {
                            if (progress != null) {
                                progress.onProgress(itemIndex * 100 + (tot > 0 ? (done * 100 / tot) : 0),
                                        items.size() * 100,
                                        "[" + (itemIndex + 1) + "/" + items.size() + "] " + status);
                            }
                        }, CANCEL_FLAG);
                    }

                    if (CANCEL_FLAG.get()) {
                        cancelled = true;
                        break;
                    }

                    if (!serverSupported) {
                        List<VanillaBrailleBookWriter.VanillaVolume> vols = VanillaBrailleBookWriter.buildVolumes(data);
                        int toUse = Math.min(vols.size(), remainingBudget);
                        if (toUse > 0) {
                            writeVolumesToHotbarQuills(data, vols.subList(0, toUse), !data.isVideo(), progress, null, null);
                            if (CANCEL_FLAG.get()) {
                                cancelled = true;
                                break;
                            }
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
                } catch (MangaConverter.CancelledException ce) {
                    cancelled = true;
                    break;
                } catch (Exception e) {
                    MangaBookMod.LOGGER.warn("Skipping {} during batch import: {}", item, e.getMessage());
                }
            }

            int finalCreated = created;
            boolean finalStopped = stoppedByMaterials;
            boolean finalCancelled = cancelled;
            Minecraft.getInstance().execute(() -> {
                if (finalCancelled) {
                    if (onError != null) {
                        onError.accept(finalCreated > 0
                                ? "Cancelled after importing " + finalCreated + " book(s)."
                                : "Cancelled.");
                    }
                } else if (finalCreated > 0) {
                    if (onComplete != null) {
                        String suffix = finalStopped ? " (stopped: ran out of blank books / hotbar quills)" : "";
                        onComplete.accept((serverSupported && creative ? "Imported " : "Bound ") + finalCreated + " book(s)" + suffix);
                    }
                } else {
                    if (onError != null) {
                        onError.accept("No valid items found in import folder.");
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
