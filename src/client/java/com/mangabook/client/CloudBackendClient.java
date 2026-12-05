package com.mangabook.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.MangaConverter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * HTTP client for the Mag Book v2 Cloud Backend (/api/v2/...).
 * Supports:
 *  - HD image/PDF/manga pages
 *  - MP4 video upload & transcoding (20 MB normal limit / 1024 MB (1 GB) VIP limit)
 *  - Code Editor books (PHP, Java, Python, etc.)
 *  - Live VIP list query (/api/v2/vip)
 */
public final class CloudBackendClient {
    public static final String DEFAULT_BACKEND_URL = "http://141.147.6.91/mangabook";
    public static final int DEFAULT_NORMAL_MP4_LIMIT_MB = 20;
    public static final int DEFAULT_VIP_MP4_LIMIT_MB = 1024;

    private static final Set<String> FALLBACK_VIPS = Set.of(
            "lubieloki", "adammickiewicz", "onekk_", "empik", "bzimienny", "ertiii21"
    );

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService CLOUD_EXECUTOR = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "MagBook-Cloud");
        t.setDaemon(true);
        return t;
    });

    private static volatile CloudConfig cachedConfig = null;
    private static volatile Set<String> cachedVipUsersLower = new HashSet<>(FALLBACK_VIPS);
    private static volatile int cachedNormalLimitMb = DEFAULT_NORMAL_MP4_LIMIT_MB;
    private static volatile int cachedVipLimitMb = DEFAULT_VIP_MP4_LIMIT_MB;

    private CloudBackendClient() {
    }

    private static Path getConfigFile() {
        return BookStorage.getRootDir().resolve("config.json");
    }

    public static synchronized CloudConfig getConfig() {
        if (cachedConfig != null) {
            return cachedConfig;
        }
        Path file = getConfigFile();
        if (Files.isRegularFile(file)) {
            try {
                CloudConfig loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), CloudConfig.class);
                if (loaded != null && loaded.backendUrl != null && !loaded.backendUrl.isBlank()) {
                    cachedConfig = new CloudConfig(normalizeUrl(loaded.backendUrl), loaded.cloudEnabled);
                    return cachedConfig;
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Failed reading mangabook/config.json, using default backend", e);
            }
        }
        cachedConfig = new CloudConfig(DEFAULT_BACKEND_URL, true);
        saveConfig(cachedConfig);
        return cachedConfig;
    }

    public static synchronized void setBackendUrl(String url) {
        String normalized = normalizeUrl(url);
        boolean enabled = !normalized.isEmpty();
        cachedConfig = new CloudConfig(enabled ? normalized : DEFAULT_BACKEND_URL, enabled);
        saveConfig(cachedConfig);
        refreshVipInfoAsync();
    }

    public static boolean isEnabled() {
        CloudConfig cfg = getConfig();
        return cfg.cloudEnabled && cfg.backendUrl != null && !cfg.backendUrl.isBlank();
    }

    public static String getBackendUrl() {
        return getConfig().backendUrl;
    }

    public static boolean isPlayerVip(String playerName) {
        if (playerName == null || playerName.isBlank()) return false;
        return cachedVipUsersLower.contains(playerName.trim().toLowerCase(Locale.ROOT));
    }

    public static int getMp4LimitMb(String playerName) {
        return isPlayerVip(playerName) ? cachedVipLimitMb : cachedNormalLimitMb;
    }

    public static long getMp4LimitBytes(String playerName) {
        return getMp4LimitMb(playerName) * 1024L * 1024L;
    }

    public static void refreshVipInfoAsync() {
        if (!isEnabled()) return;
        CLOUD_EXECUTOR.submit(CloudBackendClient::fetchVipInfoSync);
    }

    public static void fetchVipInfoSync() {
        if (!isEnabled()) return;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(getBackendUrl() + "/api/v2/vip"))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                VipInfoResponse info = GSON.fromJson(resp.body(), VipInfoResponse.class);
                if (info != null) {
                    if (info.vipUsers != null) {
                        Set<String> set = new HashSet<>();
                        for (String u : info.vipUsers) {
                            if (u != null && !u.isBlank()) {
                                set.add(u.trim().toLowerCase(Locale.ROOT));
                            }
                        }
                        cachedVipUsersLower = set;
                    }
                    if (info.normalLimitMb > 0) cachedNormalLimitMb = info.normalLimitMb;
                    if (info.vipLimitMb > 0) cachedVipLimitMb = info.vipLimitMb;
                }
            }
        } catch (Exception e) {
            MangaBookMod.LOGGER.debug("VIP list fetch skipped: {}", e.getMessage());
        }
    }

    private static void saveConfig(CloudConfig cfg) {
        try {
            Files.createDirectories(getConfigFile().getParent());
            Files.writeString(getConfigFile(), GSON.toJson(cfg), StandardCharsets.UTF_8);
        } catch (IOException e) {
            MangaBookMod.LOGGER.warn("Failed saving mangabook/config.json", e);
        }
    }

    private static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static void uploadBookAsync(
            MangaBookData data,
            Consumer<String> onSuccess,
            Consumer<String> onError
    ) {
        if (!isEnabled() || data == null || !data.isValid()) {
            return;
        }
        String baseUrl = getBackendUrl();
        String safeId = BookStorage.sanitizeBookId(data.bookId());

        CLOUD_EXECUTOR.submit(() -> {
            try {
                CloudMeta meta = new CloudMeta(
                        MangaBookData.FORMAT_VERSION,
                        safeId,
                        data.title(),
                        data.author(),
                        data.pageCount(),
                        data.rightToLeft(),
                        data.twoPageSpread(),
                        data.contentType(),
                        data.codeLanguage()
                );
                String metaJson = GSON.toJson(meta);
                HttpRequest metaReq = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/v2/books/" + safeId + "/meta"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(metaJson, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> metaResp = HTTP.send(metaReq, HttpResponse.BodyHandlers.ofString());
                if (metaResp.statusCode() < 200 || metaResp.statusCode() >= 300) {
                    throw new IOException("Cloud v2 meta upload HTTP " + metaResp.statusCode());
                }

                int uploaded = 0;
                for (int i = 0; i < data.pageCount(); i++) {
                    byte[] png = BookStorage.readPageBytes(safeId, i);
                    if (png == null || png.length == 0) continue;

                    HttpRequest pageReq = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/v2/books/" + safeId + "/pages/" + i))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "image/png")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(png))
                            .build();
                    HttpResponse<String> pageResp = HTTP.send(pageReq, HttpResponse.BodyHandlers.ofString());
                    if (pageResp.statusCode() >= 200 && pageResp.statusCode() < 300) {
                        uploaded++;
                    } else {
                        MangaBookMod.LOGGER.warn("Cloud page {} upload failed with HTTP {}", i, pageResp.statusCode());
                    }
                }

                if (onSuccess != null) {
                    onSuccess.accept("Synced '" + data.title() + "' (" + uploaded + "/" + data.pageCount()
                            + " HD pages) to Mag Book v2 cloud!");
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Cloud upload failed for {}: {}", safeId, e.getMessage());
                if (onError != null) {
                    onError.accept("Cloud sync failed: " + e.getMessage());
                }
            }
        });
    }

    public static void uploadCodeAsync(
            MangaBookData data,
            String language,
            String code,
            Consumer<String> onSuccess,
            Consumer<String> onError
    ) {
        if (!isEnabled() || data == null || !data.isValid()) {
            return;
        }
        String baseUrl = getBackendUrl();
        String safeId = BookStorage.sanitizeBookId(data.bookId());

        CLOUD_EXECUTOR.submit(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("title", data.title());
                body.addProperty("author", data.author());
                body.addProperty("language", language == null ? "php" : language.toLowerCase(Locale.ROOT));
                body.addProperty("code", code == null ? "" : code);

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/v2/books/" + safeId + "/code"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("Cloud code upload HTTP " + resp.statusCode() + ": " + resp.body());
                }
                if (onSuccess != null) {
                    onSuccess.accept("Synced Code Book '" + data.title() + "' (" + language.toUpperCase(Locale.ROOT) + ") to cloud!");
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Code cloud upload failed for {}: {}", safeId, e.getMessage());
                if (onError != null) {
                    onError.accept("Cloud code sync failed: " + e.getMessage());
                }
            }
        });
    }

    /**
     * Uploads an MP4 video to the Mag Book v2 Cloud Backend, enforcing 20 MB normal / 1024 MB (1 GB) VIP limits.
     * The server transcodes it into video.mbv + audio.wav + keyframe preview PNGs, which are then
     * downloaded into local BookStorage so playback is instant and shareable with everyone!
     */
    public static MangaBookData uploadMp4Sync(
            Path mp4Path,
            String title,
            String author,
            String playerName,
            AtomicBoolean cancelFlag,
            MangaConverter.ProgressListener progress
    ) throws IOException {
        if (!isEnabled()) {
            throw new IOException("Cloud Backend is required to transcode MP4 videos.");
        }
        if (mp4Path == null || !Files.isRegularFile(mp4Path)) {
            throw new IOException("MP4 file does not exist: " + mp4Path);
        }
        if (cancelFlag != null && cancelFlag.get()) {
            throw new MangaConverter.CancelledException();
        }

        // Refresh VIP list from backend before checking limits so server-added VIPs work immediately!
        fetchVipInfoSync();

        long fileSize = Files.size(mp4Path);
        boolean vip = isPlayerVip(playerName);
        long limitBytes = getMp4LimitBytes(playerName);
        int limitMb = getMp4LimitMb(playerName);
        if (fileSize > limitBytes) {
            double sizeMb = fileSize / (1024.0 * 1024.0);
            throw new IOException(String.format(Locale.ROOT,
                    "MP4 is %.1f MB! %s players are limited to %d MB.",
                    sizeMb, vip ? "VIP" : "Normal", limitMb));
        }

        String cleanTitle = (title == null || title.isBlank()) ? MangaConverter.deriveDefaultTitle(mp4Path) : title.trim();
        String cleanAuthor = (author == null || author.isBlank()) ? (playerName == null ? "Unknown" : playerName) : author.trim();
        String shortHash = UUID.randomUUID().toString().substring(0, 6);
        String bookId = BookStorage.sanitizeBookId(cleanTitle + "_" + shortHash);
        String baseUrl = getBackendUrl();

        if (progress != null) {
            progress.onProgress(1, 5, String.format(Locale.ROOT,
                    "Uploading MP4 (%.1f MB%s) & transcoding...", fileSize / (1024.0 * 1024.0), vip ? " VIP" : ""));
        }

        if (cancelFlag != null && cancelFlag.get()) {
            throw new MangaConverter.CancelledException();
        }

        HttpRequest uploadReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v2/books/" + bookId + "/media"))
                .timeout(Duration.ofSeconds(900))
                .header("Content-Type", "video/mp4")
                .header("X-MC-Player", playerName == null ? "" : playerName)
                .header("X-Book-Title", sanitizeHeader(cleanTitle))
                .header("X-Book-Author", sanitizeHeader(cleanAuthor))
                .POST(HttpRequest.BodyPublishers.ofFile(mp4Path))
                .build();

        HttpResponse<String> resp;
        try {
            resp = HTTP.send(uploadReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new MangaConverter.CancelledException();
        }

        if (cancelFlag != null && cancelFlag.get()) {
            throw new MangaConverter.CancelledException();
        }

        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String errMsg = extractJsonError(resp.body(), "MP4 upload failed (HTTP " + resp.statusCode() + ")");
            throw new IOException(errMsg);
        }

        int previewPages = 1;
        boolean hasAudio = false;
        try {
            JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (obj.has("meta") && obj.get("meta").isJsonObject()) {
                JsonObject meta = obj.getAsJsonObject("meta");
                if (meta.has("pageCount")) previewPages = Math.max(1, meta.get("pageCount").getAsInt());
                if (meta.has("hasAudio")) hasAudio = meta.get("hasAudio").getAsBoolean();
            }
        } catch (Exception ignored) {
        }

        if (progress != null) {
            progress.onProgress(3, 5, "Downloading playable video bundle...");
        }
        if (cancelFlag != null && cancelFlag.get()) {
            throw new MangaConverter.CancelledException();
        }

        if (!downloadVideoBundle(bookId)) {
            throw new IOException("Transcoded video bundle could not be downloaded.");
        }

        if (hasAudio && (cancelFlag == null || !cancelFlag.get())) {
            if (progress != null) {
                progress.onProgress(4, 5, "Downloading audio track...");
            }
            downloadAudio(bookId);
        }

        // Download preview keyframes for vanilla Braille cover/preview
        for (int i = 0; i < previewPages; i++) {
            if (cancelFlag != null && cancelFlag.get()) {
                BookStorage.deleteBook(bookId);
                throw new MangaConverter.CancelledException();
            }
            byte[] png = fetchPageBytes(bookId, i);
            if (png != null && png.length > 16) {
                BookStorage.writePageBytes(bookId, i, png);
            }
        }

        MangaBookData data = MangaBookData.video(bookId, cleanTitle, cleanAuthor, previewPages);
        BookStorage.saveMetadata(data);

        if (progress != null) {
            progress.onProgress(5, 5, "MP4 ready!");
        }
        return data;
    }

    public static boolean downloadVideoBundle(String bookId) {
        if (!isEnabled() || bookId == null || bookId.isBlank()) return false;
        String safeId = BookStorage.sanitizeBookId(bookId);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(getBackendUrl() + "/api/v2/books/" + safeId + "/video_bundle"))
                    .timeout(Duration.ofSeconds(120))
                    .GET()
                    .build();
            Path out = BookStorage.getVideoBundleFile(safeId);
            Files.createDirectories(out.getParent());
            HttpResponse<Path> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofFile(out));
            if (resp.statusCode() == 200 && Files.isRegularFile(out) && Files.size(out) > 16) {
                return true;
            }
            Files.deleteIfExists(out);
            return false;
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed downloading video bundle for {}: {}", safeId, e.getMessage());
            return false;
        }
    }

    public static boolean downloadAudio(String bookId) {
        if (!isEnabled() || bookId == null || bookId.isBlank()) return false;
        String safeId = BookStorage.sanitizeBookId(bookId);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(getBackendUrl() + "/api/v2/books/" + safeId + "/audio"))
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();
            Path out = BookStorage.getAudioFile(safeId);
            Files.createDirectories(out.getParent());
            HttpResponse<Path> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofFile(out));
            if (resp.statusCode() == 200 && Files.isRegularFile(out) && Files.size(out) > 44) {
                return true;
            }
            Files.deleteIfExists(out);
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public static Optional<BookStorage.CodeDocument> fetchCode(String bookId) {
        if (!isEnabled() || bookId == null || bookId.isBlank()) return Optional.empty();
        String safeId = BookStorage.sanitizeBookId(bookId);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(getBackendUrl() + "/api/v2/books/" + safeId + "/code"))
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return Optional.empty();
            BookStorage.CodeDocument doc = GSON.fromJson(resp.body(), BookStorage.CodeDocument.class);
            if (doc == null || doc.formatVersion() != MangaBookData.FORMAT_VERSION || doc.code() == null) {
                return Optional.empty();
            }
            BookStorage.saveCode(safeId, doc.title(), doc.author(), doc.language(), doc.code());
            return Optional.of(doc);
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed fetching code for {}: {}", safeId, e.getMessage());
            return Optional.empty();
        }
    }

    public static void fetchCodeAsync(String bookId, Consumer<Optional<BookStorage.CodeDocument>> callback) {
        CLOUD_EXECUTOR.submit(() -> {
            Optional<BookStorage.CodeDocument> doc = fetchCode(bookId);
            if (callback != null) callback.accept(doc);
        });
    }

    public static Optional<MangaBookData> fetchMetadata(String bookId) {
        if (!isEnabled() || bookId == null || bookId.isBlank()) {
            return Optional.empty();
        }
        String safeId = BookStorage.sanitizeBookId(bookId);
        String baseUrl = getBackendUrl();
        String[] endpoints = {
                baseUrl + "/api/v2/books/" + safeId + "/meta",
                baseUrl + "/api/books/" + safeId + "/meta"
        };
        for (String endpoint : endpoints) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(10))
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    continue;
                }
                CloudMeta m = GSON.fromJson(resp.body(), CloudMeta.class);
                if (m == null || m.pageCount <= 0) {
                    continue;
                }
                MangaBookData data = new MangaBookData(
                        MangaBookData.FORMAT_VERSION,
                        safeId,
                        m.title != null ? m.title : safeId,
                        m.author != null ? m.author : "Unknown",
                        m.pageCount,
                        m.rightToLeft,
                        m.twoPageSpread,
                        0,
                        m.contentType != null && !m.contentType.isBlank() ? m.contentType : MangaBookData.TYPE_PAGES,
                        m.codeLanguage != null ? m.codeLanguage : ""
                );
                BookStorage.saveMetadata(data);
                return Optional.of(data);
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Failed fetching cloud metadata for {} ({}): {}", safeId, endpoint, e.getMessage());
            }
        }
        return Optional.empty();
    }

    public static void fetchMetadataAsync(String bookId, Consumer<Optional<MangaBookData>> callback) {
        CLOUD_EXECUTOR.submit(() -> {
            Optional<MangaBookData> result = fetchMetadata(bookId);
            if (callback != null) {
                callback.accept(result);
            }
        });
    }

    public static byte[] fetchPageBytes(String bookId, int pageIndex) {
        if (!isEnabled() || bookId == null || bookId.isBlank() || pageIndex < 0) {
            return null;
        }
        String safeId = BookStorage.sanitizeBookId(bookId);
        String baseUrl = getBackendUrl();
        String[] endpoints = {
                baseUrl + "/api/v2/books/" + safeId + "/pages/" + pageIndex,
                baseUrl + "/api/books/" + safeId + "/pages/" + pageIndex
        };
        for (String endpoint : endpoints) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 16) {
                    return resp.body();
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Failed fetching cloud page {} of {}: {}", pageIndex, safeId, e.getMessage());
            }
        }
        return null;
    }

    private static String sanitizeHeader(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 32 && c <= 126) {
                sb.append(c);
            } else if (c > 126) {
                sb.append('_');
            }
        }
        return sb.toString().trim();
    }

    private static String extractJsonError(String body, String fallback) {
        if (body == null || body.isBlank()) return fallback;
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            if (obj.has("error")) return obj.get("error").getAsString();
        } catch (Exception ignored) {
        }
        return fallback;
    }

    public record CloudConfig(String backendUrl, boolean cloudEnabled) {
    }

    private record VipInfoResponse(List<String> vipUsers, int normalLimitMb, int vipLimitMb) {
    }

    private record CloudMeta(
            int formatVersion,
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread,
            String contentType,
            String codeLanguage
    ) {
    }
}
