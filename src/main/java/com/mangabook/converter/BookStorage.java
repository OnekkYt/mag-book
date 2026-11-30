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
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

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
        Path dir = getRootDir().resolve("books");
        ensureDir(dir);
        return dir;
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

    public static boolean hasPage(String bookId, int pageIndex) {
        if (bookId == null || bookId.isBlank() || pageIndex < 0) return false;
        return Files.isRegularFile(getPageFile(bookId, pageIndex));
    }

    public static byte[] readPageBytes(String bookId, int pageIndex) throws IOException {
        Path file = getPageFile(bookId, pageIndex);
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

    public static void saveMetadata(MangaBookData data) throws IOException {
        Path bookDir = getBookDir(data.bookId());
        Files.createDirectories(bookDir);
        BookManifest manifest = new BookManifest(
                data.bookId(),
                data.title(),
                data.author(),
                data.pageCount(),
                data.rightToLeft(),
                data.twoPageSpread(),
                System.currentTimeMillis()
        );
        Path metaFile = bookDir.resolve("book.json");
        Files.writeString(metaFile, GSON.toJson(manifest), StandardCharsets.UTF_8);
    }

    public static Optional<MangaBookData> loadMetadata(String bookId) {
        Path metaFile = getBookDir(bookId).resolve("book.json");
        if (!Files.isRegularFile(metaFile)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(metaFile, StandardCharsets.UTF_8);
            BookManifest m = GSON.fromJson(json, BookManifest.class);
            if (m == null || m.bookId == null || m.pageCount <= 0) {
                return Optional.empty();
            }
            return Optional.of(new MangaBookData(
                    sanitizeBookId(m.bookId),
                    m.title != null ? m.title : m.bookId,
                    m.author != null ? m.author : "Unknown",
                    m.pageCount,
                    m.rightToLeft,
                    m.twoPageSpread,
                    0
            ));
        } catch (Exception e) {
            MangaBookMod.LOGGER.warn("Failed to read book metadata for {}", bookId, e);
            return Optional.empty();
        }
    }

    public static List<MangaBookData> listBooks() {
        List<BookManifest> manifests = new ArrayList<>();
        Path booksDir = getBooksDir();
        try (Stream<Path> dirs = Files.list(booksDir)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path metaFile = dir.resolve("book.json");
                if (Files.isRegularFile(metaFile)) {
                    try {
                        String json = Files.readString(metaFile, StandardCharsets.UTF_8);
                        BookManifest m = GSON.fromJson(json, BookManifest.class);
                        if (m != null && m.bookId != null && m.pageCount > 0) {
                            manifests.add(m);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        } catch (IOException e) {
            MangaBookMod.LOGGER.warn("Failed to list books directory", e);
        }

        manifests.sort(Comparator.comparingLong((BookManifest m) -> m.createdAt).reversed());
        List<MangaBookData> result = new ArrayList<>(manifests.size());
        for (BookManifest m : manifests) {
            result.add(new MangaBookData(
                    sanitizeBookId(m.bookId),
                    m.title != null ? m.title : m.bookId,
                    m.author != null ? m.author : "Unknown",
                    m.pageCount,
                    m.rightToLeft,
                    m.twoPageSpread,
                    0
            ));
        }
        return result;
    }

    public static boolean deleteBook(String bookId) {
        Path bookDir = getBookDir(bookId);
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
            MangaBookMod.LOGGER.warn("Failed to delete book {}", bookId, e);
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

    private record BookManifest(
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread,
            long createdAt
    ) {
    }
}
