package com.mangabook.network;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Splits PNG page bytes into <= 24 KB chunks and reassembles them safely.
 * Keeps every custom payload well below Minecraft & Paper's 32,767-byte plugin channel limit.
 */
public final class PageChunkAssembler {
    public static final int CHUNK_SIZE = 24 * 1024; // 24 KB per packet
    public static final int MAX_CHUNKS = 400;       // Up to ~9.6 MB per page
    private static final long STALE_MS = 60_000L;

    private final Map<String, PartialPage> pending = new ConcurrentHashMap<>();

    public static List<byte[]> split(byte[] fullBytes) {
        List<byte[]> chunks = new ArrayList<>();
        if (fullBytes == null || fullBytes.length == 0) {
            return chunks;
        }
        int total = (fullBytes.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
        for (int i = 0; i < total; i++) {
            int offset = i * CHUNK_SIZE;
            int len = Math.min(CHUNK_SIZE, fullBytes.length - offset);
            byte[] slice = new byte[len];
            System.arraycopy(fullBytes, offset, slice, 0, len);
            chunks.add(slice);
        }
        return chunks;
    }

    /**
     * Adds an incoming chunk and returns the complete reassembled byte[] once all chunks have arrived,
     * or null if more chunks are still pending.
     */
    public byte[] acceptChunk(String key, int chunkIndex, int totalChunks, byte[] data) {
        if (key == null || data == null || totalChunks <= 0 || totalChunks > MAX_CHUNKS
                || chunkIndex < 0 || chunkIndex >= totalChunks) {
            return null;
        }
        if (totalChunks == 1) {
            pending.remove(key);
            return data;
        }

        cleanupStale();
        PartialPage entry = pending.compute(key, (k, existing) -> {
            if (existing == null || existing.totalChunks != totalChunks) {
                return new PartialPage(totalChunks);
            }
            return existing;
        });

        synchronized (entry) {
            if (entry.chunks[chunkIndex] == null) {
                entry.chunks[chunkIndex] = data;
                entry.receivedCount++;
            }
            entry.lastUpdated = System.currentTimeMillis();

            if (entry.receivedCount >= entry.totalChunks) {
                pending.remove(key);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (byte[] chunk : entry.chunks) {
                    if (chunk == null) return null;
                    out.writeBytes(chunk);
                }
                return out.toByteArray();
            }
        }
        return null;
    }

    public void clear() {
        pending.clear();
    }

    private void cleanupStale() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(e -> now - e.getValue().lastUpdated > STALE_MS);
    }

    private static final class PartialPage {
        final int totalChunks;
        final byte[][] chunks;
        int receivedCount = 0;
        long lastUpdated = System.currentTimeMillis();

        PartialPage(int totalChunks) {
            this.totalChunks = totalChunks;
            this.chunks = new byte[totalChunks][];
        }
    }
}
