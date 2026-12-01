package com.mangabook.converter;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Mag Book v2 storage manager (stores under books_v2/, incompatible with legacy v1 books).
 */
public final class BookStorage {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private BookStorage() {
    }

    public static Path getRootDir() {
        Path root = FabricLoader.getInstance().getGameDir().resolve("mangabook");
        ensureDir(root);
        return root;
    }

    public static Path getBooksDir() {
        Path dir = getRootDir().resolve("books_v2");
        ensureDir(dir);
        return dir;
    }

    public static Path getLegacyBooksDir() {
        return getRootDir().resolve("books");
    }

    public static Path getLegacyBookDir(String bookId) {
        String safe = sanitizeBookId(bookId);
        return getLegacyBooksDir().resolve(safe);
    }

    public static Path getImportDir() {
        Path dir = getRootDir().resolve("import");
        ensureDir(dir);
        return dir;
    }

    public static void ensureDirectories() {
        getBooksDir();
        getImportDir();
    }

    public static String sanitizeBookId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "book";
        }
        String lower = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_");
        lower = lower.replaceAll("_+", "_").replaceAll("^_|_$", "");
        if (lower.isEmpty()) {
            lower = "book";
        }
        if (lower.length() > 48) {
            lower = lower.substring(0, 48);
        }
        return lower;
    }

    public static Path getBookDir(String bookId) {
        String safe = sanitizeBookId(bookId);
        return getBooksDir().resolve(safe);
    }

    public static Path getPageFile(String bookId, int pageIndex) {
        return getBookDir(bookId).resolve(String.format(Locale.ROOT, "page_%04d.png", pageIndex + 1));
    }

    private static Path resolveExistingPageFile(String bookId, int pageIndex) {
        Path v2 = getPageFile(bookId, pageIndex);
        if (Files.isRegularFile(v2)) return v2;
        Path v1 = getLegacyBookDir(bookId).resolve(String.format(Locale.ROOT, "page_%04d.png", pageIndex + 1));
        return Files.isRegularFile(v1) ? v1 : v2;
    }

    public static Path getVideoBundleFile(String bookId) {
        return getBookDir(bookId).resolve("video.mbv");
    }

    public static Path getAudioFile(String bookId) {
        return getBookDir(bookId).resolve("audio.wav");
    }

    public static Path getCodeFile(String bookId) {
        return getBookDir(bookId).resolve("code.json");
    }

    public static boolean hasPage(String bookId, int pageIndex) {
        if (bookId == null || bookId.isBlank() || pageIndex < 0) return false;
        return Files.isRegularFile(resolveExistingPageFile(bookId, pageIndex));
    }

    public static byte[] readPageBytes(String bookId, int pageIndex) throws IOException {
        Path file = resolveExistingPageFile(bookId, pageIndex);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return Files.readAllBytes(file);
    }

    public static void writePageBytes(String bookId, int pageIndex, byte[] pngBytes) throws IOException {
        Path bookDir = getBookDir(bookId);
        Files.createDirectories(bookDir);
        Files.write(getPageFile(bookId, pageIndex), pngBytes);
    }

    public static void saveCode(String bookId, String title, String author, String language, String code) throws IOException {
        Path bookDir = getBookDir(bookId);
        Files.createDirectories(bookDir);
        CodeDocument doc = new CodeDocument(
                MangaBookData.FORMAT_VERSION,
                sanitizeBookId(bookId),
                title,
                author,
                language == null ? "php" : language.toLowerCase(Locale.ROOT),
                code == null ? "" : code
        );
        Files.writeString(getCodeFile(bookId), GSON.toJson(doc), StandardCharsets.UTF_8);
    }

    public static Optional<CodeDocument> loadCode(String bookId) {
        Path file = getCodeFile(bookId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            CodeDocument doc = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), CodeDocument.class);
            if (doc == null || doc.formatVersion != MangaBookData.FORMAT_VERSION || doc.code == null) {
                return Optional.empty();
            }
            return Optional.of(doc);
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed to read code file for {}", bookId, e);
            return Optional.empty();
        }
    }

    public static void saveMetadata(MangaBookData data) throws IOException {
        Path bookDir = getBookDir(data.bookId());
        Files.createDirectories(bookDir);
        BookManifest manifest = new BookManifest(
                MangaBookData.FORMAT_VERSION,
                sanitizeBookId(data.bookId()),
                data.title(),
                data.author(),
                data.pageCount(),
                data.rightToLeft(),
                data.twoPageSpread(),
                data.contentType() == null ? MangaBookData.TYPE_PAGES : data.contentType(),
                data.codeLanguage() == null ? "" : data.codeLanguage(),
                System.currentTimeMillis()
        );
        Path metaFile = bookDir.resolve("book.json");
        Files.writeString(metaFile, GSON.toJson(manifest), StandardCharsets.UTF_8);
    }

    public static Optional<MangaBookData> loadMetadata(String bookId) {
        Path metaFile = getBookDir(bookId).resolve("book.json");
        if (!Files.isRegularFile(metaFile)) {
            metaFile = getLegacyBookDir(bookId).resolve("book.json");
            if (!Files.isRegularFile(metaFile)) {
                return Optional.empty();
            }
        }
        try {
            String json = Files.readString(metaFile, StandardCharsets.UTF_8);
            BookManifest m = GSON.fromJson(json, BookManifest.class);
            if (m == null || m.bookId == null || m.pageCount <= 0) {
                return Optional.empty();
            }
            int fmt = (m.formatVersion >= 1 && m.formatVersion <= MangaBookData.FORMAT_VERSION)
                    ? MangaBookData.FORMAT_VERSION : MangaBookData.FORMAT_VERSION;
            return Optional.of(new MangaBookData(
                    fmt,
                    sanitizeBookId(m.bookId),
                    m.title != null ? m.title : m.bookId,
                    m.author != null ? m.author : "Unknown",
                    m.pageCount,
                    m.rightToLeft,
                    m.twoPageSpread,
                    0,
                    m.contentType != null && !m.contentType.isBlank() ? m.contentType : MangaBookData.TYPE_PAGES,
                    m.codeLanguage != null ? m.codeLanguage : ""
            ));
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed to read book metadata for {}", bookId, e);
            return Optional.empty();
        }
    }

    public static List<MangaBookData> listBooks() {
        Map<String, BookManifest> byId = new LinkedHashMap<>();
        collectManifestsFromDir(getBooksDir(), byId);
        Path legacyDir = getLegacyBooksDir();
        if (Files.isDirectory(legacyDir)) {
            collectManifestsFromDir(legacyDir, byId);
        }

        List<BookManifest> manifests = new ArrayList<>(byId.values());
        manifests.sort(Comparator.comparingLong((BookManifest m) -> m.createdAt).reversed());
        List<MangaBookData> result = new ArrayList<>(manifests.size());
        for (BookManifest m : manifests) {
            result.add(new MangaBookData(
                    MangaBookData.FORMAT_VERSION,
                    sanitizeBookId(m.bookId),
                    m.title != null ? m.title : m.bookId,
                    m.author != null ? m.author : "Unknown",
                    m.pageCount,
                    m.rightToLeft,
                    m.twoPageSpread,
                    0,
                    m.contentType != null && !m.contentType.isBlank() ? m.contentType : MangaBookData.TYPE_PAGES,
                    m.codeLanguage != null ? m.codeLanguage : ""
            ));
        }
        return result;
    }

    private static void collectManifestsFromDir(Path booksDir, Map<String, BookManifest> target) {
        try (Stream<Path> dirs = Files.list(booksDir)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path metaFile = dir.resolve("book.json");
                if (Files.isRegularFile(metaFile)) {
                    try {
                        String json = Files.readString(metaFile, StandardCharsets.UTF_8);
                        BookManifest m = GSON.fromJson(json, BookManifest.class);
                        if (m != null && m.bookId != null && m.pageCount > 0) {
                            target.putIfAbsent(sanitizeBookId(m.bookId), m);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        } catch (IOException e) {
            MangaBookMod.LOGGER.warn("Failed to list books directory {}", booksDir, e);
        }
    }

    public static boolean deleteBook(String bookId) {
        boolean deleted = deleteDirectory(getBookDir(bookId));
        if (deleteDirectory(getLegacyBookDir(bookId))) {
            deleted = true;
        }
        return deleted;
    }

    private static boolean deleteDirectory(Path bookDir) {
        if (!Files.exists(bookDir)) return false;
        try (Stream<Path> walk = Files.walk(bookDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
            return true;
        } catch (IOException e) {
            MangaBookMod.LOGGER.warn("Failed to delete book dir {}", bookDir, e);
            return false;
        }
    }

    private static void ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            MangaBookMod.LOGGER.error("Failed to create directory {}", dir, e);
        }
    }

    public record CodeDocument(
            int formatVersion,
            String bookId,
            String title,
            String author,
            String language,
            String code
    ) {
    }

    private record BookManifest(
            int formatVersion,
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread,
            String contentType,
            String codeLanguage,
            long createdAt
    ) {
    }
}
