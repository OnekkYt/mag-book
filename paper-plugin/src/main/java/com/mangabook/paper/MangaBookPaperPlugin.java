package com.mangabook.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MangaBookPaperPlugin extends JavaPlugin implements PluginMessageListener, Listener {
    public static final String CH_SERVER_HELLO = "mangabook:server_hello";
    public static final String CH_OPEN_BOOK = "mangabook:open_book";
    public static final String CH_GIVE_MANGA_BOOK = "mangabook:give_manga_book";
    public static final String CH_UPDATE_BOOK_PAGE = "mangabook:update_book_page";
    public static final String CH_UPLOAD_PAGE_CHUNK = "mangabook:upload_page_chunk";
    public static final String CH_REQUEST_PAGE = "mangabook:request_page";
    public static final String CH_SEND_PAGE_CHUNK = "mangabook:send_page_chunk";

    private static final int SERVER_MODE_PAPER = 2;

    private PaperBookStorage storage;
    private PaperMangaBookItem bookItems;
    private ResourcePackManager packManager;
    private VanillaPageRenderer vanillaRenderer;
    private final ProtocolCodec.ChunkAssembler chunkAssembler = new ProtocolCodec.ChunkAssembler();
    private ExecutorService ioExecutor;
    private NamespacedKey blankBookRecipeKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        try {
            this.storage = new PaperBookStorage(getDataFolder().toPath());
        } catch (IOException e) {
            getLogger().severe("Failed to create MangaBook storage folder: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.bookItems = new PaperMangaBookItem(this);
        this.packManager = new ResourcePackManager(this, this.storage);
        this.packManager.start();
        this.vanillaRenderer = new VanillaPageRenderer(this.storage, this.packManager);
        this.ioExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "MangaBookPaper-IO");
            t.setDaemon(true);
            return t;
        });

        registerChannels();
        registerRecipes();
        getServer().getPluginManager().registerEvents(this, this);

        getLogger().info("MangaBookPaper enabled! HD Fabric sync + dynamic Bitmap-Font Resource Pack for crisp vanilla books!");
    }

    @Override
    public void onDisable() {
        getServer().getMessenger().unregisterIncomingPluginChannel(this);
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        chunkAssembler.clear();
        if (vanillaRenderer != null) {
            vanillaRenderer.clearCache();
        }
        if (packManager != null) {
            packManager.stop();
        }
        if (ioExecutor != null) {
            ioExecutor.shutdownNow();
        }
    }

    private void registerChannels() {
        var messenger = getServer().getMessenger();
        messenger.registerIncomingPluginChannel(this, CH_GIVE_MANGA_BOOK, this);
        messenger.registerIncomingPluginChannel(this, CH_UPDATE_BOOK_PAGE, this);
        messenger.registerIncomingPluginChannel(this, CH_UPLOAD_PAGE_CHUNK, this);
        messenger.registerIncomingPluginChannel(this, CH_REQUEST_PAGE, this);

        messenger.registerOutgoingPluginChannel(this, CH_SERVER_HELLO);
        messenger.registerOutgoingPluginChannel(this, CH_OPEN_BOOK);
        messenger.registerOutgoingPluginChannel(this, CH_SEND_PAGE_CHUNK);
    }

    private void registerRecipes() {
        blankBookRecipeKey = new NamespacedKey(this, "blank_manga_book");
        ShapelessRecipe blankRecipe = new ShapelessRecipe(blankBookRecipeKey, bookItems.createBlankMangaBook());
        blankRecipe.addIngredient(Material.BOOK);
        blankRecipe.addIngredient(Material.INK_SAC);
        blankRecipe.addIngredient(Material.PAPER);
        getServer().addRecipe(blankRecipe);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (blankBookRecipeKey != null) {
            player.discoverRecipe(blankBookRecipeKey);
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline()) return;
            if (player.getListeningPluginChannels().contains(CH_SERVER_HELLO)) {
                sendServerHello(player);
            }
            if (packManager != null && packManager.isEnabled() && packManager.isAutoPush() && packManager.hasReadyPack()) {
                packManager.pushPackToPlayer(player, false);
            }
        }, 25L);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (packManager != null) {
            packManager.removePlayer(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onResourcePackStatus(PlayerResourcePackStatusEvent event) {
        if (!ResourcePackManager.PACK_UUID.equals(event.getID())) {
            return;
        }
        Player player = event.getPlayer();
        switch (event.getStatus()) {
            case SUCCESSFULLY_LOADED -> {
                packManager.markPackStatus(player.getUniqueId(), true);
                player.sendActionBar(Component.text("MangaBook HD Vanilla Pack loaded! Right-click books to read clear images.", NamedTextColor.GREEN));
            }
            case DECLINED, FAILED_DOWNLOAD, INVALID_URL, FAILED_RELOAD, DISCARDED -> {
                packManager.markPackStatus(player.getUniqueId(), false);
            }
            default -> {}
        }
    }

    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event) {
        if (CH_SERVER_HELLO.equals(event.getChannel())) {
            getLogger().info("MangaBook Fabric client detected for " + event.getPlayer().getName());
            sendServerHello(event.getPlayer());
        }
    }

    private void sendServerHello(Player player) {
        byte[] payload = new ProtocolCodec.Writer().writeVarInt(SERVER_MODE_PAPER).toByteArray();
        player.sendPluginMessage(this, CH_SERVER_HELLO, payload);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        ItemStack stack = event.getItem();
        if (stack == null || stack.isEmpty()) return;

        Player player = event.getPlayer();
        boolean hasClientMod = player.getListeningPluginChannels().contains(CH_OPEN_BOOK);

        if (bookItems.isBlankMangaBook(stack)) {
            if (hasClientMod) {
                event.setCancelled(true);
                sendOpenBook(player, ProtocolCodec.BookRecord.EMPTY);
            }
            return;
        }

        Optional<ProtocolCodec.BookRecord> bookOpt = bookItems.readBoundMangaBook(stack);
        if (bookOpt.isPresent()) {
            ProtocolCodec.BookRecord bookData = bookOpt.get();
            event.setCancelled(true);

            if (hasClientMod && !player.isSneaking()) {
                sendOpenBook(player, bookData);
            } else {
                openVanillaBookAsync(player, bookData, 0);
            }
        }
    }

    private void openVanillaBookAsync(Player player, ProtocolCodec.BookRecord data, int startPage) {
        boolean hasPack = packManager != null && packManager.hasPackLoaded(player.getUniqueId());
        if (!hasPack) {
            player.sendActionBar(Component.text("Rendering manga pages... (Use /mangabookpack for crisp real images!)", NamedTextColor.YELLOW));
        }
        ioExecutor.submit(() -> {
            ItemStack rendered = vanillaRenderer.buildVanillaViewBook(data, startPage, hasPack);
            Bukkit.getScheduler().runTask(this, () -> {
                if (player.isOnline()) {
                    player.openBook(rendered);
                }
            });
        });
    }

    @EventHandler
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        CraftingInventory inv = event.getInventory();
        ItemStack[] matrix = inv.getMatrix();

        ProtocolCodec.BookRecord sourceData = null;
        int blankCount = 0;

        for (ItemStack item : matrix) {
            if (item == null || item.getType() == Material.AIR) continue;
            Optional<ProtocolCodec.BookRecord> bound = bookItems.readBoundMangaBook(item);
            if (bound.isPresent()) {
                if (sourceData != null) return;
                sourceData = bound.get();
            } else if (bookItems.isBindMaterial(item)) {
                blankCount++;
            } else {
                return;
            }
        }

        if (sourceData != null && blankCount > 0) {
            ProtocolCodec.BookRecord fresh = sourceData.withReadingState(0, sourceData.rightToLeft(), sourceData.twoPageSpread());
            ItemStack result = bookItems.createBoundMangaBook(fresh);
            result.setAmount(blankCount);
            inv.setResult(result);
        }
    }

    @EventHandler
    public void onCraftItem(CraftItemEvent event) {
        ItemStack result = event.getInventory().getResult();
        if (result == null || bookItems.readBoundMangaBook(result).isEmpty()) {
            return;
        }
        CraftingInventory inv = event.getInventory();
        ItemStack[] matrix = inv.getMatrix();
        int sourceSlot = -1;
        ItemStack originalCopy = null;

        for (int i = 0; i < matrix.length; i++) {
            if (matrix[i] != null && bookItems.readBoundMangaBook(matrix[i]).isPresent()) {
                sourceSlot = i;
                originalCopy = matrix[i].clone();
                originalCopy.setAmount(1);
                break;
            }
        }

        if (sourceSlot >= 0 && originalCopy != null) {
            int slotToRestore = sourceSlot;
            ItemStack toRestore = originalCopy;
            Bukkit.getScheduler().runTask(this, () -> {
                ItemStack current = inv.getMatrix()[slotToRestore];
                if (current == null || current.getType() == Material.AIR) {
                    ItemStack[] updated = inv.getMatrix();
                    updated[slotToRestore] = toRestore;
                    inv.setMatrix(updated);
                }
            });
        }
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        try {
            switch (channel) {
                case CH_GIVE_MANGA_BOOK -> handleGiveMangaBook(player, message);
                case CH_UPDATE_BOOK_PAGE -> handleUpdateBookPage(player, message);
                case CH_UPLOAD_PAGE_CHUNK -> handleUploadPageChunk(player, message);
                case CH_REQUEST_PAGE -> handleRequestPage(player, message);
                default -> {}
            }
        } catch (Exception e) {
            getLogger().warning("Invalid packet on " + channel + " from " + player.getName() + ": " + e.getMessage());
        }
    }

    private void handleGiveMangaBook(Player player, byte[] message) {
        ProtocolCodec.Reader r = new ProtocolCodec.Reader(message);
        ProtocolCodec.BookRecord raw = r.readBookRecord();
        r.readBoolean();
        if (!raw.isValid()) return;

        String safeId = PaperBookStorage.sanitizeBookId(raw.bookId());
        ProtocolCodec.BookRecord data = new ProtocolCodec.BookRecord(
                safeId,
                raw.title(),
                raw.author(),
                Math.min(5000, raw.pageCount()),
                raw.rightToLeft(),
                raw.twoPageSpread(),
                0
        );

        if (player.getGameMode() != GameMode.CREATIVE) {
            if (!consumeBindMaterial(player)) {
                player.sendMessage(Component.text("[MangaBook] ", NamedTextColor.GOLD)
                        .append(Component.text("You need a Blank Manga Book (Book + Ink Sac + Paper) or Book & Quill in your inventory!", NamedTextColor.RED)));
                return;
            }
        }

        ItemStack book = bookItems.createBoundMangaBook(data);
        var leftover = player.getInventory().addItem(book);
        for (ItemStack drop : leftover.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), drop);
        }
        player.playSound(player.getLocation(), Sound.ITEM_BOOK_PUT, 0.8f, 1.05f);
        getLogger().info(player.getName() + " bound Manga Book '" + data.title() + "' (" + data.pageCount() + " pages, id=" + safeId + ")");

        ioExecutor.submit(() -> {
            try {
                storage.saveMetadata(data);
            } catch (IOException e) {
                getLogger().warning("Failed saving metadata for " + safeId + ": " + e.getMessage());
            }
        });
    }

    private void handleUpdateBookPage(Player player, byte[] message) {
        ProtocolCodec.Reader r = new ProtocolCodec.Reader(message);
        String bookId = PaperBookStorage.sanitizeBookId(r.readString(128));
        int currentPage = r.readVarInt();
        boolean rtl = r.readBoolean();
        boolean spread = r.readBoolean();

        PlayerInventory inv = player.getInventory();
        if (bookItems.updateReadingState(inv.getItemInMainHand(), bookId, currentPage, rtl, spread)) {
            return;
        }
        bookItems.updateReadingState(inv.getItemInOffHand(), bookId, currentPage, rtl, spread);
    }

    private void handleUploadPageChunk(Player player, byte[] message) {
        ProtocolCodec.Reader r = new ProtocolCodec.Reader(message);
        String bookId = PaperBookStorage.sanitizeBookId(r.readString(128));
        int pageIndex = r.readVarInt();
        int chunkIndex = r.readVarInt();
        int totalChunks = r.readVarInt();
        byte[] data = r.readByteArray(ProtocolCodec.CHUNK_SIZE + 1024);

        if (pageIndex < 0 || pageIndex > 5000 || data.length == 0) return;

        // Reset the trailing debounce timer on every chunk so we never rebuild mid-upload!
        if (packManager != null) {
            packManager.notifyUploadActivity();
        }

        String key = bookId + ":" + pageIndex;
        byte[] complete = chunkAssembler.acceptChunk(key, chunkIndex, totalChunks, data);
        if (complete != null && complete.length <= ProtocolCodec.MAX_PAGE_BYTES) {
            ioExecutor.submit(() -> {
                try {
                    if (!storage.hasPage(bookId, pageIndex)) {
                        storage.writePage(bookId, pageIndex, complete);
                        vanillaRenderer.invalidate(bookId, pageIndex);
                        if (packManager != null) {
                            packManager.scheduleRebuildAndPush();
                        }
                    }
                } catch (IOException e) {
                    getLogger().warning("Failed writing page " + pageIndex + " of " + bookId + ": " + e.getMessage());
                }
            });
        }
    }

    private void handleRequestPage(Player player, byte[] message) {
        ProtocolCodec.Reader r = new ProtocolCodec.Reader(message);
        String bookId = PaperBookStorage.sanitizeBookId(r.readString(128));
        int pageIndex = r.readVarInt();
        if (pageIndex < 0 || pageIndex > 5000) return;

        ioExecutor.submit(() -> {
            try {
                byte[] fullBytes = storage.readPage(bookId, pageIndex);
                if (fullBytes == null || fullBytes.length == 0 || fullBytes.length > ProtocolCodec.MAX_PAGE_BYTES) {
                    return;
                }
                List<byte[]> chunks = ProtocolCodec.splitChunks(fullBytes);
                int total = chunks.size();
                for (int c = 0; c < total; c++) {
                    int chunkIdx = c;
                    byte[] chunkData = chunks.get(c);
                    byte[] packet = new ProtocolCodec.Writer()
                            .writeString(bookId)
                            .writeVarInt(pageIndex)
                            .writeVarInt(chunkIdx)
                            .writeVarInt(total)
                            .writeByteArray(chunkData)
                            .toByteArray();
                    long delayTicks = chunkIdx / 2L;
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        if (player.isOnline()) {
                            player.sendPluginMessage(this, CH_SEND_PAGE_CHUNK, packet);
                        }
                    }, delayTicks);
                }
            } catch (IOException e) {
                getLogger().warning("Failed reading page " + pageIndex + " of " + bookId + ": " + e.getMessage());
            }
        });
    }

    private void sendOpenBook(Player player, ProtocolCodec.BookRecord data) {
        byte[] payload = new ProtocolCodec.Writer().writeBookRecord(data).toByteArray();
        player.sendPluginMessage(this, CH_OPEN_BOOK, payload);
    }

    private boolean consumeBindMaterial(Player player) {
        PlayerInventory inv = player.getInventory();
        if (shrinkIfMatches(inv.getItemInMainHand(), true) || shrinkIfMatches(inv.getItemInOffHand(), true)) {
            return true;
        }
        if (shrinkIfMatches(inv.getItemInMainHand(), false) || shrinkIfMatches(inv.getItemInOffHand(), false)) {
            return true;
        }
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s != null && bookItems.isBlankMangaBook(s)) {
                s.setAmount(s.getAmount() - 1);
                return true;
            }
        }
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s != null && s.getType() == Material.WRITABLE_BOOK) {
                s.setAmount(s.getAmount() - 1);
                return true;
            }
        }
        return false;
    }

    private boolean shrinkIfMatches(ItemStack stack, boolean blankOnly) {
        if (stack == null || stack.isEmpty()) return false;
        boolean match = blankOnly ? bookItems.isBlankMangaBook(stack) : (stack.getType() == Material.WRITABLE_BOOK);
        if (match) {
            stack.setAmount(stack.getAmount() - 1);
            return true;
        }
        return false;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase();

        if (cmd.equals("mangabookpack")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can load the resource pack.");
                return true;
            }
            if (packManager == null || !packManager.isEnabled()) {
                player.sendMessage(Component.text("[MangaBook] Server resource pack is disabled in config.yml.", NamedTextColor.RED));
                return true;
            }
            if (!packManager.hasReadyPack()) {
                player.sendMessage(Component.text("[MangaBook] No manga pages uploaded to the server yet — bind a manga book first!", NamedTextColor.YELLOW));
                return true;
            }
            player.sendMessage(Component.text("[MangaBook] Sending HD Vanilla Book Resource Pack (" + packManager.getGlyphCount() + " pages)...", NamedTextColor.GREEN));
            packManager.pushPackToPlayer(player, true);
            return true;
        }

        if (cmd.equals("mangabookview")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can view manga books.");
                return true;
            }
            if (args.length < 1) {
                player.sendMessage(Component.text("Usage: /mangabookview <bookId> [startPage]", NamedTextColor.RED));
                return true;
            }
            String bookId = PaperBookStorage.sanitizeBookId(args[0]);
            int startPage = 0;
            if (args.length >= 2) {
                try {
                    startPage = Math.max(0, Integer.parseInt(args[1]));
                } catch (NumberFormatException ignored) {
                }
            }

            Optional<ProtocolCodec.BookRecord> dataOpt = findCarriedBook(player, bookId);
            if (dataOpt.isEmpty() && player.getGameMode() == GameMode.CREATIVE) {
                dataOpt = storage.loadMetadata(bookId);
            }
            if (dataOpt.isEmpty()) {
                player.sendMessage(Component.text("[MangaBook] You must be carrying that Manga Book to view its pages!", NamedTextColor.RED));
                return true;
            }

            openVanillaBookAsync(player, dataOpt.get(), startPage);
            return true;
        }

        if (args.length > 0 && args[0].equalsIgnoreCase("blank")) {
            if (sender instanceof Player player) {
                if (player.getGameMode() == GameMode.CREATIVE || player.isOp()) {
                    player.getInventory().addItem(bookItems.createBlankMangaBook());
                    player.sendMessage(Component.text("[MangaBook] Given 1 Blank Manga Book.", NamedTextColor.GREEN));
                } else {
                    player.sendMessage(Component.text("[MangaBook] Craft a Blank Manga Book in Survival with: Book + Ink Sac + Paper!", NamedTextColor.YELLOW));
                }
                return true;
            }
        }
        String packStatus = (packManager != null && packManager.isEnabled())
                ? ("HD Vanilla Pack: ON (" + packManager.getGlyphCount() + " pages, use /mangabookpack)")
                : "HD Vanilla Pack: OFF";
        sender.sendMessage(Component.text("[MangaBookPaper] Active! " + packStatus, NamedTextColor.GOLD));
        return true;
    }

    private Optional<ProtocolCodec.BookRecord> findCarriedBook(Player player, String bookId) {
        PlayerInventory inv = player.getInventory();
        for (ItemStack item : inv.getContents()) {
            Optional<ProtocolCodec.BookRecord> rec = bookItems.readBoundMangaBook(item);
            if (rec.isPresent() && rec.get().bookId().equals(bookId)) {
                return rec;
            }
        }
        return Optional.empty();
    }
}
