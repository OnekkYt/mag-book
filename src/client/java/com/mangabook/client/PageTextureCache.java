package com.mangabook.client;

import com.mangabook.MangaBookMod;
import com.mangabook.converter.BookStorage;
import com.mangabook.network.ModNetworking;
import com.mangabook.network.PageChunkAssembler;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asynchronous LRU GPU texture cache for MangaBook pages.
 * Resolution order:
 *  1. Local disk cache (<gameDir>/mangabook/books/<bookId>/page_XXXX.png)
 *  2. Connected Fabric/Paper server plugin (if installed)
 *  3. MangaBook Cloud Backend HTTP server (works on ANY unmodded server with zero plugins!)
 */
public final class PageTextureCache {
    private static final int MAX_CACHED_TEXTURES = 14;
    private static final long RETRY_INTERVAL_MS = 4000L;

    private static final ExecutorService LOADER = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "MangaBook-PageLoader");
        t.setDaemon(true);
        return t;
    });

    private static final PageChunkAssembler CLIENT_ASSEMBLER = new PageChunkAssembler();

    private static final LinkedHashMap<String, LoadedPage> CACHE = new LinkedHashMap<>(16, 0.75f, true);
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> REQUESTED_AT = new ConcurrentHashMap<>();
    private static final Set<String> FAILED = ConcurrentHashMap.newKeySet();

    private PageTextureCache() {
    }

    public record LoadedPage(Identifier textureId, DynamicTexture texture, int width, int height) {
    }

    public static String keyOf(String bookId, int pageIndex) {
        return BookStorage.sanitizeBookId(bookId) + ":" + pageIndex;
    }

    public static LoadedPage getOrLoad(String bookId, int pageIndex) {
        if (bookId == null || bookId.isBlank() || pageIndex < 0) return null;
        String safeId = BookStorage.sanitizeBookId(bookId);
        String key = safeId + ":" + pageIndex;

        LoadedPage cached = CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if (FAILED.contains(key)) {
            return null;
        }
        Long reqTime = REQUESTED_AT.get(key);
        if (reqTime != null) {
            if (System.currentTimeMillis() - reqTime < RETRY_INTERVAL_MS) {
                return null;
            }
            REQUESTED_AT.remove(key);
        }
        if (IN_FLIGHT.add(key)) {
            LOADER.submit(() -> loadAsync(safeId, pageIndex, key));
        }
        return null;
    }

    public static boolean isLoading(String bookId, int pageIndex) {
        String key = keyOf(bookId, pageIndex);
        return IN_FLIGHT.contains(key) || REQUESTED_AT.containsKey(key);
    }

    public static boolean isFailed(String bookId, int pageIndex) {
        return FAILED.contains(keyOf(bookId, pageIndex));
    }

    public static void prefetch(String bookId, int pageIndex, int totalPages) {
        if (bookId == null || pageIndex < 0 || pageIndex >= totalPages) return;
        getOrLoad(bookId, pageIndex);
    }

    private static void loadAsync(String safeId, int pageIndex, String key) {
        try {
            // 1. Local disk cache
            byte[] pngBytes = BookStorage.readPageBytes(safeId, pageIndex);
            if (pngBytes != null) {
                decodeAndRegister(safeId, pageIndex, key, pngBytes);
                return;
            }

            // 2. If connected to a server with MangaBook mod/Paper plugin, request over game channel
            if (ClientBookActions.hasServerSupport()
                    && ClientPlayNetworking.canSend(ModNetworking.RequestPageImagePayload.TYPE)) {
                IN_FLIGHT.remove(key);
                REQUESTED_AT.put(key, System.currentTimeMillis());
                Minecraft.getInstance().execute(() -> {
                    if (ClientPlayNetworking.canSend(ModNetworking.RequestPageImagePayload.TYPE)) {
                        ClientPlayNetworking.send(new ModNetworking.RequestPageImagePayload(safeId, pageIndex));
                    }
                });
                return;
            }

            // 3. Standalone Cloud Backend (no Minecraft server plugin required!)
            if (CloudBackendClient.isEnabled()) {
                byte[] cloudBytes = CloudBackendClient.fetchPageBytes(safeId, pageIndex);
                if (cloudBytes != null && cloudBytes.length > 0) {
                    try {
                        BookStorage.writePageBytes(safeId, pageIndex, cloudBytes);
                    } catch (IOException e) {
                        MangaBookMod.LOGGER.warn("Failed caching cloud page {} of {}", pageIndex, safeId, e);
                    }
                    decodeAndRegister(safeId, pageIndex, key, cloudBytes);
                    return;
                }
                // Might still be uploading by the creator — retry cleanly after RETRY_INTERVAL_MS
                IN_FLIGHT.remove(key);
                REQUESTED_AT.put(key, System.currentTimeMillis());
                return;
            }

            IN_FLIGHT.remove(key);
            FAILED.add(key);
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed to load page {} of {}", pageIndex, safeId, e);
            IN_FLIGHT.remove(key);
            FAILED.add(key);
        }
    }

    public static void onPageChunkReceived(String bookId, int pageIndex, int chunkIndex, int totalChunks, byte[] data) {
        String safeId = BookStorage.sanitizeBookId(bookId);
        String key = safeId + ":" + pageIndex;
        REQUESTED_AT.put(key, System.currentTimeMillis());

        byte[] complete = CLIENT_ASSEMBLER.acceptChunk(key, chunkIndex, totalChunks, data);
        if (complete != null) {
            onPageReceivedFromServer(safeId, pageIndex, complete);
        }
    }

    public static void onPageReceivedFromServer(String bookId, int pageIndex, byte[] pngBytes) {
        String safeId = BookStorage.sanitizeBookId(bookId);
        String key = safeId + ":" + pageIndex;
        REQUESTED_AT.remove(key);
        FAILED.remove(key);

        if (pngBytes == null || pngBytes.length == 0) {
            FAILED.add(key);
            return;
        }

        if (IN_FLIGHT.add(key)) {
            LOADER.submit(() -> {
                try {
                    BookStorage.writePageBytes(safeId, pageIndex, pngBytes);
                } catch (IOException e) {
                    MangaBookMod.LOGGER.warn("Failed to cache page {} of {}", Math.max(0, pageIndex), safeId, e);
                }
                decodeAndRegister(safeId, pageIndex, key, pngBytes);
            });
        }
    }

    private static void decodeAndRegister(String safeId, int pageIndex, String key, byte[] pngBytes) {
        try {
            NativeImage image = NativeImage.read(new ByteArrayInputStream(pngBytes));
            int width = image.getWidth();
            int height = image.getHeight();
            Identifier texId = Identifier.fromNamespaceAndPath(
                    MangaBookMod.MOD_ID,
                    "dynamic/page_" + safeId + "_" + pageIndex
            );

            Minecraft.getInstance().execute(() -> {
                try {
                    // Use LINEAR GPU texture filtering instead of NEAREST so downscaled PDF/manga text is smooth & legible!
                    DynamicTexture dynTex = new DynamicTexture(() -> texId.toString(), image) {
                        {
                            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                        }

                        @Override
                        public GpuSampler getSampler() {
                            return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                        }
                    };
                    Minecraft.getInstance().getTextureManager().register(texId, dynTex);

                    LoadedPage prev = CACHE.put(key, new LoadedPage(texId, dynTex, width, height));
                    if (prev != null) {
                        prev.texture().close();
                    }
                    evictOldIfNeeded();
                } catch (Exception e) {
                    image.close();
                    FAILED.add(key);
                    MangaBookMod.LOGGER.warn("Failed to upload texture for {}", key, e);
                } finally {
                    IN_FLIGHT.remove(key);
                }
            });
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed to decode PNG for {}", key, e);
            IN_FLIGHT.remove(key);
            FAILED.add(key);
        }
    }

    private static void evictOldIfNeeded() {
        Minecraft mc = Minecraft.getInstance();
        Iterator<Map.Entry<String, LoadedPage>> it = CACHE.entrySet().iterator();
        while (CACHE.size() > MAX_CACHED_TEXTURES && it.hasNext()) {
            Map.Entry<String, LoadedPage> oldest = it.next();
            it.remove();
            mc.getTextureManager().release(oldest.getValue().textureId());
            oldest.getValue().texture().close();
        }
    }

    public static void clearAll() {
        CLIENT_ASSEMBLER.clear();
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            for (LoadedPage page : CACHE.values()) {
                mc.getTextureManager().release(page.textureId());
                page.texture().close();
            }
            CACHE.clear();
            IN_FLIGHT.clear();
            REQUESTED_AT.clear();
            FAILED.clear();
        });
    }
}
