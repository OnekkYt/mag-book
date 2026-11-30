package com.mangabook.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * HTTP client for the standalone MangaBook Cloud Backend (no Minecraft server plugin required!).
 * Uploads bound books' metadata + HD PNG pages and streams them to friends on ANY server.
 */
public final class CloudBackendClient {
    public static final String DEFAULT_BACKEND_URL = "http://141.147.6.91/mangabook";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final ExecutorService CLOUD_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "MangaBook-Cloud");
        t.setDaemon(true);
        return t;
    });

    private static volatile CloudConfig cachedConfig = null;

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
    }

    public static boolean isEnabled() {
        CloudConfig cfg = getConfig();
        return cfg.cloudEnabled && cfg.backendUrl != null && !cfg.backendUrl.isBlank();
    }

    public static String getBackendUrl() {
        return getConfig().backendUrl;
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
                // 1. Upload metadata
                CloudMeta meta = new CloudMeta(
                        safeId,
                        data.title(),
                        data.author(),
                        data.pageCount(),
                        data.rightToLeft(),
                        data.twoPageSpread()
                );
                String metaJson = GSON.toJson(meta);
                HttpRequest metaReq = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/books/" + safeId + "/meta"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(metaJson, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> metaResp = HTTP.send(metaReq, HttpResponse.BodyHandlers.ofString());
                if (metaResp.statusCode() < 200 || metaResp.statusCode() >= 300) {
                    throw new IOException("Cloud meta upload HTTP " + metaResp.statusCode());
                }

                // 2. Upload all PNG pages
                int uploaded = 0;
                for (int i = 0; i < data.pageCount(); i++) {
                    byte[] png = BookStorage.readPageBytes(safeId, i);
                    if (png == null || png.length == 0) continue;

                    HttpRequest pageReq = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/books/" + safeId + "/pages/" + i))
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
                            + " HD pages) to cloud! Friends with MangaBook can now read it in HD.");
                }
            } catch (Exception e) {
                MangaBookMod.LOGGER.warn("Cloud upload failed for {}: {}", safeId, e.getMessage());
                if (onError != null) {
                    onError.accept("Cloud sync failed: " + e.getMessage());
                }
            }
        });
    }

    public static Optional<MangaBookData> fetchMetadata(String bookId) {
        if (!isEnabled() || bookId == null || bookId.isBlank()) {
            return Optional.empty();
        }
        String safeId = BookStorage.sanitizeBookId(bookId);
        String baseUrl = getBackendUrl();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/books/" + safeId + "/meta"))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return Optional.empty();
            }
            CloudMeta m = GSON.fromJson(resp.body(), CloudMeta.class);
            if (m == null || m.pageCount <= 0) {
                return Optional.empty();
            }
            MangaBookData data = new MangaBookData(
                    safeId,
                    m.title != null ? m.title : safeId,
                    m.author != null ? m.author : "Unknown",
                    m.pageCount,
                    m.rightToLeft,
                    m.twoPageSpread,
                    0
            );
            BookStorage.saveMetadata(data);
            return Optional.of(data);
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed fetching cloud metadata for {}: {}", safeId, e.getMessage());
            return Optional.empty();
        }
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
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/books/" + safeId + "/pages/" + pageIndex))
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 16) {
                return resp.body();
            }
            return null;
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed fetching cloud page {} of {}: {}", pageIndex, safeId, e.getMessage());
            return null;
        }
    }

    public record CloudConfig(String backendUrl, boolean cloudEnabled) {
    }

    private record CloudMeta(
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread
    ) {
    }
}
