package com.mangabook.paper;

import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Dynamically builds and serves a Minecraft 26.2 Resource Pack mapping Private Use Area Unicode
 * codepoints (\uE001..\uF8FF) to crisp 224x250 RGBA bitmap font PNGs of every uploaded MangaBook page.
 *
 * This lets 100% VANILLA Minecraft clients (ZERO mods installed!) view real full-color, sharp
 * manga/image pages right inside vanilla Written Books!
 */
public final class ResourcePackManager {
    // Deterministic pack UUID so pushing an updated pack cleanly replaces the previous MangaBook pack
    public static final UUID PACK_UUID = UUID.fromString("8a2e1f60-9c44-4d7a-b7c1-77a91c34e001");

    // Minecraft 26.2 FontTexture sheet is 256x256 -> keep glyphs <= 224x250 so every glyph stitches cleanly!
    private static final int GLYPH_MAX_W = 224;
    private static final int GLYPH_MAX_H = 250;
    // Display height inside vanilla Written Book (text box is 114x128 GUI points; ascent=7 aligns top to line 1!)
    private static final int DISPLAY_HEIGHT = 122;
    private static final int DISPLAY_ASCENT = 7;

    private static final int FIRST_CODEPOINT = 0xE001;
    private static final int MAX_CODEPOINT = 0xF8FF;

    private final JavaPlugin plugin;
    private final PaperBookStorage storage;
    private final Path dataDir;
    private final Path glyphCacheDir;
    private final Path glyphMapFile;
    private final Path packZipFile;

    private final boolean enabled;
    private final String publicHost;
    private final String bindHost;
    private final int port;
    private final boolean autoPush;
    private final boolean vanillaOnly;

    private HttpServer httpServer;
    private ExecutorService buildExecutor;

    // key = "bookId:pageIndex" -> PUA char
    private final Map<String, Character> glyphMap = new ConcurrentHashMap<>();
    private final Set<UUID> loadedPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String> lastPushedHash = new ConcurrentHashMap<>();

    private volatile byte[] currentPackBytes = null;
    private volatile byte[] currentSha1Bytes = null;
    private volatile String currentSha1Hex = "";
    private BukkitTask pendingRebuildTask = null;
    private volatile boolean dirty = false;

    public ResourcePackManager(JavaPlugin plugin, PaperBookStorage storage) {
        this.plugin = plugin;
        this.storage = storage;
        this.dataDir = plugin.getDataFolder().toPath();
        this.glyphCacheDir = dataDir.resolve("pack_cache");
        this.glyphMapFile = dataDir.resolve("glyph_map.properties");
        this.packZipFile = dataDir.resolve("mangabook-pack.zip");

        this.enabled = plugin.getConfig().getBoolean("resource-pack.enabled", true);
        this.publicHost = plugin.getConfig().getString("resource-pack.public-host", "127.0.0.1");
        this.bindHost = plugin.getConfig().getString("resource-pack.bind-host", "0.0.0.0");
        this.port = plugin.getConfig().getInt("resource-pack.port", 8099);
        this.autoPush = plugin.getConfig().getBoolean("resource-pack.auto-push", true);
        this.vanillaOnly = plugin.getConfig().getBoolean("resource-pack.vanilla-only", true);
    }

    public boolean isEnabled() {
        return enabled && httpServer != null;
    }

    public boolean isAutoPush() {
        return autoPush;
    }

    public boolean isVanillaOnly() {
        return vanillaOnly;
    }

    public boolean hasPackLoaded(UUID playerId) {
        return loadedPlayers.contains(playerId);
    }

    public void markPackStatus(UUID playerId, boolean loaded) {
        if (loaded) {
            loadedPlayers.add(playerId);
        } else {
            loadedPlayers.remove(playerId);
        }
    }

    public void removePlayer(UUID playerId) {
        loadedPlayers.remove(playerId);
        lastPushedHash.remove(playerId);
    }

    public Character getGlyphChar(String bookId, int pageIndex) {
        return glyphMap.get(PaperBookStorage.sanitizeBookId(bookId) + ":" + pageIndex);
    }

    public boolean hasReadyPack() {
        return currentPackBytes != null && currentSha1Bytes != null && !glyphMap.isEmpty();
    }

    public int getGlyphCount() {
        return glyphMap.size();
    }

    public String getPackUrl() {
        return "http://" + publicHost + ":" + port + "/pack/" + currentSha1Hex + ".zip";
    }

    public void start() {
        if (!enabled) {
            plugin.getLogger().info("Dynamic Resource Pack server is disabled in config.yml.");
            return;
        }
        try {
            Files.createDirectories(glyphCacheDir);
            loadGlyphMap();

            this.buildExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "MangaBookPaper-PackBuilder");
                t.setDaemon(true);
                return t;
            });

            this.httpServer = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
            this.httpServer.createContext("/pack/", exchange -> {
                byte[] bytes = currentPackBytes;
                if (bytes == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/zip");
                exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            this.httpServer.setExecutor(Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "MangaBookPaper-HTTP");
                t.setDaemon(true);
                return t;
            }));
            this.httpServer.start();

            plugin.getLogger().info("MangaBook HD Resource Pack HTTP server started on " + bindHost + ":" + port
                    + " (public URL base: http://" + publicHost + ":" + port + "/pack/)");

            // Build pack immediately for any books already stored on disk
            buildExecutor.submit(() -> rebuildPackInternal(false));
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to start MangaBook Resource Pack HTTP server on port " + port + ": " + e.getMessage());
            httpServer = null;
        }
    }

    public void stop() {
        synchronized (this) {
            if (pendingRebuildTask != null) {
                pendingRebuildTask.cancel();
                pendingRebuildTask = null;
            }
        }
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
        if (buildExecutor != null) {
            buildExecutor.shutdownNow();
        }
        loadedPlayers.clear();
        lastPushedHash.clear();
    }

    /**
     * Called on every incoming upload chunk to reset the trailing debounce timer so the pack
     * is NEVER rebuilt or pushed mid-upload.
     */
    public void notifyUploadActivity() {
        if (!isEnabled()) return;
        rescheduleTrailingRebuild(false);
    }

    /**
     * Marks new pages ready and schedules a single trailing rebuild 5 seconds after ALL upload
     * chunks stop arriving (so even a 100-page manga only rebuilds & pushes ONCE!).
     */
    public void scheduleRebuildAndPush() {
        if (!isEnabled()) return;
        dirty = true;
        rescheduleTrailingRebuild(true);
    }

    private void rescheduleTrailingRebuild(boolean forceSchedule) {
        if (!forceSchedule && !dirty) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            synchronized (this) {
                if (pendingRebuildTask != null) {
                    pendingRebuildTask.cancel();
                }
                pendingRebuildTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    synchronized (this) {
                        pendingRebuildTask = null;
                    }
                    if (!dirty) return;
                    dirty = false;
                    if (buildExecutor != null && !buildExecutor.isShutdown()) {
                        buildExecutor.submit(() -> rebuildPackInternal(true));
                    }
                }, 100L); // 5 seconds of upload quiet before rebuilding ONCE
            }
        });
    }

    public void pushPackToPlayer(Player player, boolean forcePrompt) {
        if (!isEnabled() || !hasReadyPack()) {
            return;
        }
        if (!forcePrompt && vanillaOnly && player.getListeningPluginChannels().contains(MangaBookPaperPlugin.CH_OPEN_BOOK)) {
            return;
        }
        String hash = currentSha1Hex;
        byte[] sha1 = currentSha1Bytes;
        if (sha1 == null || hash.isEmpty()) return;

        // Never push the exact same resource pack hash twice unless player explicitly ran /mangabookpack
        if (!forcePrompt && hash.equals(lastPushedHash.get(player.getUniqueId()))) {
            return;
        }
        lastPushedHash.put(player.getUniqueId(), hash);

        String url = getPackUrl();
        String prompt = "Enable Mag Book HD Pack to view crisp full-color pages in vanilla books!";
        player.addResourcePack(PACK_UUID, url, sha1, prompt, false);
    }

    private void rebuildPackInternal(boolean pushToOnlinePlayers) {
        try {
            List<PageEntry> allPages = discoverAllStoredPages();
            if (allPages.isEmpty()) {
                return;
            }

            // Assign stable PUA codepoints for every page
            boolean mapChanged = false;
            int nextCp = findNextFreeCodepoint();
            for (PageEntry entry : allPages) {
                if (!glyphMap.containsKey(entry.key())) {
                    if (nextCp > MAX_CODEPOINT) {
                        plugin.getLogger().warning("Reached max PUA glyph capacity (" + (MAX_CODEPOINT - FIRST_CODEPOINT) + " pages)!");
                        break;
                    }
                    glyphMap.put(entry.key(), (char) nextCp);
                    nextCp++;
                    mapChanged = true;
                }
            }
            if (mapChanged) {
                saveGlyphMap();
            }

            // Build pack ZIP in memory
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            StringBuilder fontJson = new StringBuilder();
            fontJson.append("{\n  \"providers\": [\n");

            int writtenProviders = 0;
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                // 1. pack.mcmeta (Minecraft 26.2 format = 88)
                String packMcmeta = """
                        {
                          "pack": {
                            "description": "Mag Book High-Res Vanilla Book Pages",
                            "min_format": 88,
                            "max_format": 88
                          }
                        }
                        """;
                zos.putNextEntry(new ZipEntry("pack.mcmeta"));
                zos.write(packMcmeta.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                // 2. Write each scaled glyph PNG (<= 224x250 RGBA) and register in font JSON
                for (PageEntry entry : allPages) {
                    Character ch = glyphMap.get(entry.key());
                    if (ch == null) continue;

                    byte[] glyphPng = getOrCreateGlyphPng(entry);
                    if (glyphPng == null) continue;

                    String texName = entry.bookId() + "_" + String.format(Locale.ROOT, "%04d", entry.pageIndex() + 1) + ".png";
                    String zipTexPath = "assets/mangabook/textures/font/pages/" + texName;
                    zos.putNextEntry(new ZipEntry(zipTexPath));
                    zos.write(glyphPng);
                    zos.closeEntry();

                    if (writtenProviders > 0) {
                        fontJson.append(",\n");
                    }
                    String unicodeEscape = String.format(Locale.ROOT, "\\u%04X", (int) ch);
                    fontJson.append("    {\n")
                            .append("      \"type\": \"bitmap\",\n")
                            .append("      \"file\": \"mangabook:font/pages/").append(texName).append("\",\n")
                            .append("      \"ascent\": ").append(DISPLAY_ASCENT).append(",\n")
                            .append("      \"height\": ").append(DISPLAY_HEIGHT).append(",\n")
                            .append("      \"chars\": [\"").append(unicodeEscape).append("\"]\n")
                            .append("    }");
                    writtenProviders++;
                }

                fontJson.append("\n  ]\n}\n");

                // 3. assets/mangabook/font/pages.json
                zos.putNextEntry(new ZipEntry("assets/mangabook/font/pages.json"));
                zos.write(fontJson.toString().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }

            if (writtenProviders == 0) {
                return;
            }

            byte[] zipBytes = baos.toByteArray();
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] sha1 = md.digest(zipBytes);
            String sha1Hex = HexFormat.of().formatHex(sha1);

            Files.write(packZipFile, zipBytes);
            this.currentPackBytes = zipBytes;
            this.currentSha1Bytes = sha1;
            this.currentSha1Hex = sha1Hex;

            plugin.getLogger().info("Built MangaBook HD Resource Pack: " + writtenProviders + " page glyphs ("
                    + (zipBytes.length / 1024) + " KB, sha1=" + sha1Hex.substring(0, 8) + ")");

            if (pushToOnlinePlayers && autoPush) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    for (Player player : Bukkit.getOnlinePlayers()) {
                        pushPackToPlayer(player, false);
                    }
                });
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Failed building MangaBook Resource Pack: " + e.getMessage());
        }
    }

    private byte[] getOrCreateGlyphPng(PageEntry entry) {
        String cacheName = entry.bookId() + "_" + String.format(Locale.ROOT, "%04d", entry.pageIndex() + 1) + ".png";
        Path cachedFile = glyphCacheDir.resolve(cacheName);
        try {
            if (Files.isRegularFile(cachedFile)) {
                return Files.readAllBytes(cachedFile);
            }
            byte[] rawPng = storage.readPage(entry.bookId(), entry.pageIndex());
            if (rawPng == null || rawPng.length == 0) return null;

            BufferedImage src = ImageIO.read(new ByteArrayInputStream(rawPng));
            if (src == null) return null;

            // Scale cleanly into <= 224x250 keeping aspect ratio, centered on crisp paper-white frame
            double scale = Math.min((double) GLYPH_MAX_W / src.getWidth(), (double) GLYPH_MAX_H / src.getHeight());
            int drawW = Math.max(8, Math.min(GLYPH_MAX_W, (int) Math.round(src.getWidth() * scale)));
            int drawH = Math.max(8, Math.min(GLYPH_MAX_H, (int) Math.round(src.getHeight() * scale)));

            // Always use exact GLYPH_MAX_H tall canvas so DISPLAY_HEIGHT (122) keeps consistent vertical framing,
            // and exact GLYPH_MAX_W wide canvas so images are horizontally centered on the book page!
            BufferedImage glyph = new BufferedImage(GLYPH_MAX_W, GLYPH_MAX_H, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = glyph.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            int offX = (GLYPH_MAX_W - drawW) / 2;
            int offY = (GLYPH_MAX_H - drawH) / 2;
            // Subtle white backdrop behind the artwork + 1px soft frame
            g.setColor(Color.WHITE);
            g.fillRect(offX, offY, drawW, drawH);
            g.drawImage(src, offX, offY, drawW, drawH, null);
            g.setColor(new Color(0xC8, 0xBE, 0xAC, 255));
            g.drawRect(offX, offY, Math.max(1, drawW - 1), Math.max(1, drawH - 1));
            // 1 tiny nearly-invisible anchor pixel in bottom-right so BitmapProvider preserves full centered width
            glyph.setRGB(GLYPH_MAX_W - 1, GLYPH_MAX_H - 1, 0x02FFFFFF);
            g.dispose();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(glyph, "PNG", out);
            byte[] pngBytes = out.toByteArray();
            Files.write(cachedFile, pngBytes);
            return pngBytes;
        } catch (IOException e) {
            return null;
        }
    }

    private List<PageEntry> discoverAllStoredPages() throws IOException {
        Map<String, PageEntry> byKey = new LinkedHashMap<>();
        Path[] dirs = { dataDir.resolve("books_v2"), dataDir.resolve("books") };
        for (Path booksDir : dirs) {
            if (!Files.isDirectory(booksDir)) {
                continue;
            }
            try (Stream<Path> bookDirs = Files.list(booksDir)) {
                bookDirs.filter(Files::isDirectory).sorted().forEach(bookDir -> {
                    String bookId = PaperBookStorage.sanitizeBookId(bookDir.getFileName().toString());
                    try (Stream<Path> files = Files.list(bookDir)) {
                        files.filter(Files::isRegularFile)
                                .map(p -> p.getFileName().toString())
                                .filter(name -> name.startsWith("page_") && name.endsWith(".png"))
                                .sorted()
                                .forEach(name -> {
                                    try {
                                        String num = name.substring(5, name.length() - 4);
                                        int idx = Integer.parseInt(num) - 1;
                                        if (idx >= 0) {
                                            PageEntry e = new PageEntry(bookId, idx);
                                            byKey.putIfAbsent(e.key(), e);
                                        }
                                    } catch (NumberFormatException ignored) {
                                    }
                                });
                    } catch (IOException ignored) {
                    }
                });
            }
        }
        List<PageEntry> entries = new ArrayList<>(byKey.values());
        entries.sort(Comparator.comparing(PageEntry::bookId).thenComparingInt(PageEntry::pageIndex));
        return entries;
    }

    private int findNextFreeCodepoint() {
        int maxUsed = FIRST_CODEPOINT - 1;
        for (char c : glyphMap.values()) {
            if (c > maxUsed) maxUsed = c;
        }
        return maxUsed + 1;
    }

    private void loadGlyphMap() {
        if (!Files.isRegularFile(glyphMapFile)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(glyphMapFile)) {
            props.load(in);
            for (String key : props.stringPropertyNames()) {
                int cp = Integer.parseInt(props.getProperty(key), 16);
                if (cp >= FIRST_CODEPOINT && cp <= MAX_CODEPOINT) {
                    glyphMap.put(key, (char) cp);
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Failed reading glyph_map.properties: " + e.getMessage());
        }
    }

    private void saveGlyphMap() {
        Properties props = new Properties();
        Map<String, Character> sorted = new LinkedHashMap<>();
        glyphMap.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        for (var e : sorted.entrySet()) {
            props.setProperty(e.getKey(), Integer.toHexString(e.getValue()));
        }
        try (OutputStream out = Files.newOutputStream(glyphMapFile)) {
            props.store(out, "MangaBookPaper PUA glyph assignments");
        } catch (IOException e) {
            plugin.getLogger().warning("Failed saving glyph_map.properties: " + e.getMessage());
        }
    }

    private record PageEntry(String bookId, int pageIndex) {
        String key() {
            return bookId + ":" + pageIndex;
        }
    }
}
