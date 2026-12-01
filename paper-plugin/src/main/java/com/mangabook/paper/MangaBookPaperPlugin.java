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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MangaBookPaperPlugin extends JavaPlugin implements PluginMessageListener, Listener {
    public static final String CH_SERVER_HELLO = "mangabook:server_hello_v2";
    public static final String CH_OPEN_BOOK = "mangabook:open_book_v2";
    public static final String CH_GIVE_MANGA_BOOK = "mangabook:give_manga_book_v2";
    public static final String CH_UPDATE_BOOK_PAGE = "mangabook:update_book_page_v2";
    public static final String CH_UPLOAD_PAGE_CHUNK = "mangabook:upload_page_chunk_v2";
    public static final String CH_UPLOAD_CODE_CHUNK = "mangabook:upload_code_chunk_v2";
    public static final String CH_REQUEST_PAGE = "mangabook:request_page_v2";
    public static final String CH_SEND_PAGE_CHUNK = "mangabook:send_page_chunk_v2";

    private static final int SERVER_MODE_PAPER = 2;

    private static final List<String> DEFAULT_VIPS = List.of(
            "lubieloki", "AdamMickiewicz", "Onekk_", "Empik", "bzimienny", "Ertiii21"
    );

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private PaperBookStorage storage;
    private PaperMangaBookItem bookItems;
    private ResourcePackManager packManager;
    private VanillaPageRenderer vanillaRenderer;
    private final ProtocolCodec.ChunkAssembler chunkAssembler = new ProtocolCodec.ChunkAssembler();
    private final ProtocolCodec.ChunkAssembler codeAssembler = new ProtocolCodec.ChunkAssembler();
    private ExecutorService ioExecutor;
    private NamespacedKey blankBookRecipeKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        ensureDefaultVips();

        try {
            this.storage = new PaperBookStorage(getDataFolder().toPath());
        } catch (IOException e) {
            getLogger().severe("Failed to create MagBook v2 storage folder: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.bookItems = new PaperMangaBookItem(this);
        this.packManager = new ResourcePackManager(this, this.storage);
        this.packManager.start();
        this.vanillaRenderer = new VanillaPageRenderer(this.storage, this.packManager);
        this.ioExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "MagBookPaper-IO");
            t.setDaemon(true);
            return t;
        });

        registerChannels();
        registerRecipes();
        getServer().getPluginManager().registerEvents(this, this);

        getLogger().info("MagBookPaper v2.0.0 enabled! MP4 Media + Code Books + HD Sync + /magbookvip manager ready!");
    }

    private void ensureDefaultVips() {
        List<String> existing = getConfig().getStringList("mp4.vip-players");
        if (existing.isEmpty()) {
            getConfig().set("mp4.vip-players", new ArrayList<>(DEFAULT_VIPS));
            saveConfig();
        }
    }

    @Override
    public void onDisable() {
        getServer().getMessenger().unregisterIncomingPluginChannel(this);
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        chunkAssembler.clear();
        codeAssembler.clear();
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
        messenger.registerIncomingPluginChannel(this, CH_UPLOAD_CODE_CHUNK, this);
        messenger.registerIncomingPluginChannel(this, CH_REQUEST_PAGE, this);

        messenger.registerOutgoingPluginChannel(this, CH_SERVER_HELLO);
        messenger.registerOutgoingPluginChannel(this, CH_OPEN_BOOK);
        messenger.registerOutgoingPluginChannel(this, CH_SEND_PAGE_CHUNK);
    }

    private void registerRecipes() {
        blankBookRecipeKey = new NamespacedKey(this, "blank_mag_book_v2");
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
                player.sendActionBar(Component.text("Mag Book HD Vanilla Pack loaded! Right-click books to read clear images.", NamedTextColor.GREEN));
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
            getLogger().info("Mag Book v2 Fabric client detected for " + event.getPlayer().getName());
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
        if (!hasPack && !data.isCode()) {
            player.sendActionBar(Component.text("Rendering Mag Book pages... (Use /mangabookpack for crisp images!)", NamedTextColor.YELLOW));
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
            List<Component> initPages = fresh.isCode()
                    ? storage.loadCode(fresh.bookId()).map(c -> vanillaRenderer.buildCodePages(fresh, c)).orElse(null)
                    : null;
            ItemStack result = bookItems.createBoundMangaBook(fresh, initPages);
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
                case CH_UPLOAD_CODE_CHUNK -> handleUploadCodeChunk(player, message);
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
                ProtocolCodec.FORMAT_VERSION,
                safeId,
                raw.title(),
                raw.author(),
                Math.min(5000, raw.pageCount()),
                raw.rightToLeft(),
                raw.twoPageSpread(),
                0,
                raw.contentType(),
                raw.codeLanguage()
        );

        if (player.getGameMode() != GameMode.CREATIVE) {
            if (!consumeBindMaterial(player)) {
                player.sendMessage(Component.text("[Mag Book] ", NamedTextColor.GOLD)
                        .append(Component.text("You need a Blank Mag Book (Book + Ink Sac + Paper) or Book & Quill in your inventory!", NamedTextColor.RED)));
                return;
            }
        }

        List<Component> initPages = null;
        if (data.isCode()) {
            Optional<String> codeOpt = storage.loadCode(safeId);
            if (codeOpt.isPresent()) {
                initPages = vanillaRenderer.buildCodePages(data, codeOpt.get());
            }
        }

        ItemStack book = bookItems.createBoundMangaBook(data, initPages);
        var leftover = player.getInventory().addItem(book);
        for (ItemStack drop : leftover.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), drop);
        }
        player.playSound(player.getLocation(), Sound.ITEM_BOOK_PUT, 0.8f, 1.05f);
        getLogger().info(player.getName() + " bound Mag Book v2 [" + data.contentType() + "] '"
                + data.title() + "' (id=" + safeId + ")");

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

    private void handleUploadCodeChunk(Player player, byte[] message) {
        ProtocolCodec.Reader r = new ProtocolCodec.Reader(message);
        String bookId = PaperBookStorage.sanitizeBookId(r.readString(128));
        String language = r.readString(32);
        int chunkIndex = r.readVarInt();
        int totalChunks = r.readVarInt();
        byte[] data = r.readByteArray(ProtocolCodec.CHUNK_SIZE + 1024);

        if (data.length == 0) return;
        byte[] complete = codeAssembler.acceptChunk("code:" + bookId, chunkIndex, totalChunks, data);
        if (complete != null && complete.length <= ProtocolCodec.MAX_CODE_BYTES) {
            String codeText = new String(complete, StandardCharsets.UTF_8);
            try {
                storage.saveCode(bookId, language, codeText);
            } catch (IOException e) {
                getLogger().warning("Failed saving code for " + bookId + ": " + e.getMessage());
            }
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

    private void syncVipToCloudAsync(CommandSender sender, String action, String username) {
        String url = getConfig().getString("cloud-backend.url", "").trim();
        String token = getConfig().getString("cloud-backend.admin-token", "").trim();
        if (url.isEmpty() || token.isEmpty()) {
            return;
        }
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        final String endpoint = url + "/api/v2/vip/" + action;

        ioExecutor.submit(() -> {
            try {
                String json = "{\"username\":\"" + username.replace("\"", "") + "\"}";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("X-Admin-Token", token)
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                Bukkit.getScheduler().runTask(this, () -> {
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        sender.sendMessage(Component.text("[Mag Book] Synced VIP change to Cloud Backend!", NamedTextColor.AQUA));
                    } else {
                        sender.sendMessage(Component.text("[Mag Book] Cloud VIP sync HTTP " + resp.statusCode()
                                + " (check cloud-backend.admin-token in config.yml).", NamedTextColor.YELLOW));
                    }
                });
            } catch (Exception e) {
                Bukkit.getScheduler().runTask(this, () ->
                        sender.sendMessage(Component.text("[Mag Book] Cloud VIP sync failed: " + e.getMessage(), NamedTextColor.YELLOW)));
            }
        });
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase();

        if (cmd.equals("magbookvip")) {
            if (!sender.hasPermission("magbook.admin") && !sender.isOp()) {
                sender.sendMessage(Component.text("[Mag Book] You don't have permission (magbook.admin).", NamedTextColor.RED));
                return true;
            }
            List<String> vips = new ArrayList<>(getConfig().getStringList("mp4.vip-players"));
            if (args.length == 0 || args[0].equalsIgnoreCase("list")) {
                int vipLimit = getConfig().getInt("mp4.vip-limit-mb", 250);
                int normLimit = getConfig().getInt("mp4.normal-limit-mb", 20);
                sender.sendMessage(Component.text("[Mag Book v2] MP4 Limits — Normal: " + normLimit
                        + " MB | VIP (" + vips.size() + "): " + vipLimit + " MB", NamedTextColor.GOLD));
                sender.sendMessage(Component.text("VIP Players: " + String.join(", ", vips), NamedTextColor.AQUA));
                return true;
            }
            if ((args[0].equalsIgnoreCase("add") || args[0].equalsIgnoreCase("remove")) && args.length >= 2) {
                String target = args[1].trim();
                if (!target.matches("^[A-Za-z0-9_]{1,24}$")) {
                    sender.sendMessage(Component.text("[Mag Book] Invalid Minecraft username: " + target, NamedTextColor.RED));
                    return true;
                }
                if (args[0].equalsIgnoreCase("add")) {
                    boolean exists = vips.stream().anyMatch(u -> u.equalsIgnoreCase(target));
                    if (exists) {
                        sender.sendMessage(Component.text("[Mag Book] " + target + " is already a VIP.", NamedTextColor.YELLOW));
                        return true;
                    }
                    vips.add(target);
                    getConfig().set("mp4.vip-players", vips);
                    saveConfig();
                    sender.sendMessage(Component.text("[Mag Book] Added " + target + " to MP4 VIP list!", NamedTextColor.GREEN));
                    syncVipToCloudAsync(sender, "add", target);
                } else {
                    boolean removed = vips.removeIf(u -> u.equalsIgnoreCase(target));
                    if (!removed) {
                        sender.sendMessage(Component.text("[Mag Book] " + target + " was not on the VIP list.", NamedTextColor.YELLOW));
                        return true;
                    }
                    getConfig().set("mp4.vip-players", vips);
                    saveConfig();
                    sender.sendMessage(Component.text("[Mag Book] Removed " + target + " from MP4 VIP list.", NamedTextColor.YELLOW));
                    syncVipToCloudAsync(sender, "remove", target);
                }
                return true;
            }
            sender.sendMessage(Component.text("Usage: /magbookvip <list|add|remove> [player]", NamedTextColor.YELLOW));
            return true;
        }

        if (cmd.equals("mangabookpack")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can load the resource pack.");
                return true;
            }
            if (packManager == null || !packManager.isEnabled()) {
                player.sendMessage(Component.text("[Mag Book] Server resource pack is disabled in config.yml.", NamedTextColor.RED));
                return true;
            }
            if (!packManager.hasReadyPack()) {
                player.sendMessage(Component.text("[Mag Book] No pages uploaded to the server yet — bind a Mag Book v2 first!", NamedTextColor.YELLOW));
                return true;
            }
            player.sendMessage(Component.text("[Mag Book] Sending HD Vanilla Book Resource Pack (" + packManager.getGlyphCount() + " pages)...", NamedTextColor.GREEN));
            packManager.pushPackToPlayer(player, true);
            return true;
        }

        if (cmd.equals("mangabookview")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can view Mag Books.");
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
                player.sendMessage(Component.text("[Mag Book] You must be carrying that Mag Book v2 to view its pages!", NamedTextColor.RED));
                return true;
            }

            openVanillaBookAsync(player, dataOpt.get(), startPage);
            return true;
        }

        if (args.length > 0 && args[0].equalsIgnoreCase("blank")) {
            if (sender instanceof Player player) {
                if (player.getGameMode() == GameMode.CREATIVE || player.isOp()) {
                    player.getInventory().addItem(bookItems.createBlankMangaBook());
                    player.sendMessage(Component.text("[Mag Book] Given 1 Blank Mag Book.", NamedTextColor.GREEN));
                } else {
                    player.sendMessage(Component.text("[Mag Book] Craft a Blank Mag Book in Survival with: Book + Ink Sac + Paper!", NamedTextColor.YELLOW));
                }
                return true;
            }
        }
        String packStatus = (packManager != null && packManager.isEnabled())
                ? ("HD Vanilla Pack: ON (" + packManager.getGlyphCount() + " pages, use /mangabookpack)")
                : "HD Vanilla Pack: OFF";
        sender.sendMessage(Component.text("[MagBookPaper v2.0.0] Active! " + packStatus + " | VIPs: /magbookvip list", NamedTextColor.GOLD));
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
