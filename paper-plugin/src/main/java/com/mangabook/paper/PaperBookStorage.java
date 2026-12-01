package com.mangabook.paper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;

/**
 * Mag Book v2 Paper storage manager (uses books_v2/, incompatible with legacy v1 books).
 */
public final class PaperBookStorage {
    private final Path booksDir;

    public PaperBookStorage(Path pluginDataFolder) throws IOException {
        this.booksDir = pluginDataFolder.resolve("books_v2");
        Files.createDirectories(this.booksDir);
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

    public Path getBookDir(String bookId) {
        return booksDir.resolve(sanitizeBookId(bookId));
    }

    public Path getPageFile(String bookId, int pageIndex) {
        return getBookDir(bookId).resolve(String.format(Locale.ROOT, "page_%04d.png", pageIndex + 1));
    }

    public Path getCodeFile(String bookId) {
        return getBookDir(bookId).resolve("code.txt");
    }

    public boolean hasPage(String bookId, int pageIndex) {
        if (bookId == null || bookId.isBlank() || pageIndex < 0) return false;
        return Files.isRegularFile(getPageFile(bookId, pageIndex));
    }

    public void writePage(String bookId, int pageIndex, byte[] pngBytes) throws IOException {
        Path file = getPageFile(bookId, pageIndex);
        Files.createDirectories(file.getParent());
        Files.write(file, pngBytes);
    }

    public byte[] readPage(String bookId, int pageIndex) throws IOException {
        Path file = getPageFile(bookId, pageIndex);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return Files.readAllBytes(file);
    }

    public void saveCode(String bookId, String language, String code) throws IOException {
        Path dir = getBookDir(bookId);
        Files.createDirectories(dir);
        Files.writeString(getCodeFile(bookId), code == null ? "" : code, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("code.lang"), language == null ? "php" : language.toLowerCase(Locale.ROOT), StandardCharsets.UTF_8);
    }

    public Optional<String> loadCode(String bookId) {
        Path file = getCodeFile(bookId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void saveMetadata(ProtocolCodec.BookRecord data) throws IOException {
        Path dir = getBookDir(data.bookId());
        Files.createDirectories(dir);
        Properties props = new Properties();
        props.setProperty("format_version", Integer.toString(ProtocolCodec.FORMAT_VERSION));
        props.setProperty("book_id", sanitizeBookId(data.bookId()));
        props.setProperty("title", data.title() == null ? "Mag Book" : data.title());
        props.setProperty("author", data.author() == null ? "Unknown" : data.author());
        props.setProperty("page_count", Integer.toString(data.pageCount()));
        props.setProperty("rtl", Boolean.toString(data.rightToLeft()));
        props.setProperty("spread", Boolean.toString(data.twoPageSpread()));
        props.setProperty("content_type", data.contentType() == null ? ProtocolCodec.TYPE_PAGES : data.contentType());
        props.setProperty("code_language", data.codeLanguage() == null ? "" : data.codeLanguage());
        try (OutputStream out = Files.newOutputStream(dir.resolve("book.properties"))) {
            props.store(out, "MagBookPaper v2 metadata");
        }
    }

    public Optional<ProtocolCodec.BookRecord> loadMetadata(String bookId) {
        Path file = getBookDir(bookId).resolve("book.properties");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
            int fmt = Integer.parseInt(props.getProperty("format_version", "0"));
            if (fmt != ProtocolCodec.FORMAT_VERSION) {
                return Optional.empty();
            }
            String id = sanitizeBookId(props.getProperty("book_id", bookId));
            String title = props.getProperty("title", id);
            String author = props.getProperty("author", "Unknown");
            int pageCount = Integer.parseInt(props.getProperty("page_count", "0"));
            boolean rtl = Boolean.parseBoolean(props.getProperty("rtl", "true"));
            boolean spread = Boolean.parseBoolean(props.getProperty("spread", "true"));
            String contentType = props.getProperty("content_type", ProtocolCodec.TYPE_PAGES);
            String codeLang = props.getProperty("code_language", "");
            if (pageCount <= 0) return Optional.empty();
            return Optional.of(new ProtocolCodec.BookRecord(fmt, id, title, author, pageCount, rtl, spread, 0, contentType, codeLang));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
