package com.mangabook.paper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wire-compatible Minecraft VarInt / ByteBufCodecs encoder & decoder shared with Mag Book v2 Fabric mod.
 * Intentionally incompatible with v1 (requires formatVersion == 2).
 */
public final class ProtocolCodec {
    public static final int FORMAT_VERSION = 2;
    public static final String TYPE_PAGES = "PAGES";
    public static final String TYPE_VIDEO = "VIDEO";
    public static final String TYPE_CODE = "CODE";

    public static final int CHUNK_SIZE = 24 * 1024; // 24 KB <= 32 KB Paper plugin message limit
    public static final int MAX_CHUNKS = 200;
    public static final int MAX_PAGE_BYTES = 4 * 1024 * 1024;
    public static final int MAX_CODE_BYTES = 512 * 1024;
    private static final long STALE_MS = 60_000L;

    private ProtocolCodec() {
    }

    public record BookRecord(
            int formatVersion,
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread,
            int currentPage,
            String contentType,
            String codeLanguage
    ) {
        public static final BookRecord EMPTY = new BookRecord(
                FORMAT_VERSION, "", "Blank Mag Book", "", 0, true, true, 0, TYPE_PAGES, ""
        );

        public boolean isValid() {
            return formatVersion >= 1 && formatVersion <= FORMAT_VERSION && bookId != null && !bookId.isBlank() && pageCount > 0;
        }

        public boolean isVideo() {
            return TYPE_VIDEO.equalsIgnoreCase(contentType);
        }

        public boolean isCode() {
            return TYPE_CODE.equalsIgnoreCase(contentType);
        }

        public BookRecord withReadingState(int newPage, boolean rtl, boolean spread) {
            int clamped = pageCount <= 0 ? 0 : Math.max(0, Math.min(newPage, pageCount - 1));
            return new BookRecord(FORMAT_VERSION, bookId, title, author, pageCount, rtl, spread, clamped,
                    contentType == null || contentType.isBlank() ? TYPE_PAGES : contentType,
                    codeLanguage == null ? "" : codeLanguage);
        }
    }

    public static final class Reader {
        private final byte[] buf;
        private int pos = 0;

        public Reader(byte[] buf) {
            this.buf = buf;
        }

        public int readVarInt() {
            int numRead = 0;
            int result = 0;
            byte read;
            do {
                if (pos >= buf.length) {
                    throw new IllegalArgumentException("Unexpected EOF while reading VarInt");
                }
                read = buf[pos++];
                int value = (read & 0x7F);
                result |= (value << (7 * numRead));
                numRead++;
                if (numRead > 5) {
                    throw new IllegalArgumentException("VarInt is too big");
                }
            } while ((read & 0x80) != 0);
            return result;
        }

        public boolean readBoolean() {
            if (pos >= buf.length) {
                throw new IllegalArgumentException("Unexpected EOF while reading boolean");
            }
            return buf[pos++] != 0;
        }

        public String readString(int maxBytes) {
            int len = readVarInt();
            if (len < 0 || len > maxBytes || pos + len > buf.length) {
                throw new IllegalArgumentException("Invalid UTF-8 string length: " + len);
            }
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        public byte[] readByteArray(int maxBytes) {
            int len = readVarInt();
            if (len < 0 || len > maxBytes || pos + len > buf.length) {
                throw new IllegalArgumentException("Invalid byte array length: " + len);
            }
            byte[] out = new byte[len];
            System.arraycopy(buf, pos, out, 0, len);
            pos += len;
            return out;
        }

        public BookRecord readBookRecord() {
            int formatVersion = readVarInt();
            String bookId = readString(128);
            String title = readString(256);
            String author = readString(128);
            int pageCount = readVarInt();
            boolean rtl = readBoolean();
            boolean spread = readBoolean();
            int currentPage = readVarInt();
            String contentType = readString(32);
            String codeLanguage = readString(32);
            return new BookRecord(formatVersion, bookId, title, author, pageCount, rtl, spread, currentPage, contentType, codeLanguage);
        }
    }

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        public Writer writeVarInt(int value) {
            int v = value;
            do {
                byte temp = (byte) (v & 0x7F);
                v >>>= 7;
                if (v != 0) {
                    temp |= (byte) 0x80;
                }
                out.write(temp);
            } while (v != 0);
            return this;
        }

        public Writer writeBoolean(boolean value) {
            out.write(value ? 1 : 0);
            return this;
        }

        public Writer writeString(String value) {
            byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
            writeVarInt(bytes.length);
            out.writeBytes(bytes);
            return this;
        }

        public Writer writeByteArray(byte[] bytes) {
            byte[] safe = bytes == null ? new byte[0] : bytes;
            writeVarInt(safe.length);
            out.writeBytes(safe);
            return this;
        }

        public Writer writeBookRecord(BookRecord data) {
            writeVarInt(data.formatVersion());
            writeString(data.bookId());
            writeString(data.title());
            writeString(data.author());
            writeVarInt(data.pageCount());
            writeBoolean(data.rightToLeft());
            writeBoolean(data.twoPageSpread());
            writeVarInt(data.currentPage());
            writeString(data.contentType() == null ? TYPE_PAGES : data.contentType());
            writeString(data.codeLanguage() == null ? "" : data.codeLanguage());
            return this;
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    public static List<byte[]> splitChunks(byte[] fullBytes) {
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

    public static final class ChunkAssembler {
        private final Map<String, PartialPage> pending = new ConcurrentHashMap<>();

        public byte[] acceptChunk(String key, int chunkIndex, int totalChunks, byte[] data) {
            if (key == null || data == null || totalChunks <= 0 || totalChunks > MAX_CHUNKS
                    || chunkIndex < 0 || chunkIndex >= totalChunks) {
                return null;
            }
            if (totalChunks == 1) {
                pending.remove(key);
                return data;
            }

            long now = System.currentTimeMillis();
            pending.entrySet().removeIf(e -> now - e.getValue().lastUpdated > STALE_MS);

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
                entry.lastUpdated = now;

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
}
