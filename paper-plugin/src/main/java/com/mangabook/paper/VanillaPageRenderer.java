package com.mangabook.paper;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds readable vanilla Minecraft Written Books for players WITHOUT the Mag Book Fabric mod:
 *  - Code Books (PHP, Java, Python, etc.): syntax-colored readable code pages directly in vanilla books!
 *  - Image/PDF/Manga Books: crisp 224x250 Bitmap-Font Resource Pack OR colored Braille fallback!
 *  - MP4 Video Books: cover page with https://github.com/OnekkYt/mag-book + keyframe previews!
 */
public final class VanillaPageRenderer {
    public static final Key FONT_PAGES = Key.key("mangabook", "pages");
    public static final String DOWNLOAD_URL = PaperMangaBookItem.DOWNLOAD_URL;

    private static final int CHAR_COLS = 17;
    private static final int CHAR_ROWS = 13;
    private static final int PIXEL_W = CHAR_COLS * 2;
    private static final int PIXEL_H = CHAR_ROWS * 4;

    public static final int PAGES_PER_SLICE = 98;

    private static final int CODE_LINE_CHARS = 18;
    private static final int CODE_LINES_PER_PAGE = 13;

    private static final Set<String> CODE_KEYWORDS = Set.of(
            "php", "echo", "print", "function", "return", "if", "else", "elseif", "for", "foreach",
            "as", "while", "switch", "case", "break", "continue", "class", "interface", "new",
            "public", "private", "protected", "static", "const", "var", "let", "def", "import",
            "from", "try", "catch", "throw", "true", "false", "null", "void", "int", "string", "boolean"
    );

    private static final int[][] BRAILLE_BITS = {
            {0x01, 0x08},
            {0x02, 0x10},
            {0x04, 0x20},
            {0x40, 0x80}
    };

    private final PaperBookStorage storage;
    private final ResourcePackManager packManager;
    private final Map<String, Component> brailleCache = new ConcurrentHashMap<>();

    public VanillaPageRenderer(PaperBookStorage storage, ResourcePackManager packManager) {
        this.storage = storage;
        this.packManager = packManager;
    }

    public void invalidate(String bookId, int pageIndex) {
        brailleCache.remove(PaperBookStorage.sanitizeBookId(bookId) + ":" + pageIndex);
    }

    public void clearCache() {
        brailleCache.clear();
    }

    public List<Component> buildCodePages(ProtocolCodec.BookRecord data, String code) {
        String lang = (data.codeLanguage() == null || data.codeLanguage().isBlank())
                ? "php" : data.codeLanguage().toLowerCase(Locale.ROOT);
        List<Component> pages = new ArrayList<>();

        TextComponent.Builder cover = Component.text();
        cover.append(Component.text("[Mag Book v2]\n", NamedTextColor.DARK_BLUE, TextDecoration.BOLD));
        cover.append(Component.text(data.title() + "\n", NamedTextColor.BLACK, TextDecoration.BOLD));
        if (data.author() != null && !data.author().isBlank()) {
            cover.append(Component.text("by " + data.author() + "\n", NamedTextColor.DARK_GRAY));
        }
        cover.append(Component.text("Code: " + lang.toUpperCase(Locale.ROOT) + "\n\n", NamedTextColor.DARK_GREEN));
        cover.append(Component.text("Turn page to read code.\n\n", NamedTextColor.DARK_GRAY));
        cover.append(Component.text("Download Mag Book:\n", NamedTextColor.DARK_GRAY));
        cover.append(Component.text(DOWNLOAD_URL + "\n\n", NamedTextColor.BLUE, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(DOWNLOAD_URL)));
        cover.append(Component.text("ID: " + data.bookId(), NamedTextColor.GRAY));
        pages.add(cover.build());

        List<String> wrapped = wrapCodeLines(code == null ? "" : code);
        int maxCodePages = 99;
        for (int start = 0; start < wrapped.size() && pages.size() <= maxCodePages; start += CODE_LINES_PER_PAGE) {
            int end = Math.min(wrapped.size(), start + CODE_LINES_PER_PAGE);
            TextComponent.Builder pageB = Component.text();
            for (int i = start; i < end; i++) {
                if (i > start) pageB.append(Component.newline());
                pageB.append(highlightCodeLine(wrapped.get(i), lang));
            }
            pages.add(pageB.build());
        }
        return pages;
    }

    private static List<String> wrapCodeLines(String code) {
        List<String> out = new ArrayList<>();
        String normalized = code.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "  ");
        for (String raw : normalized.split("\n", -1)) {
            if (raw.length() <= CODE_LINE_CHARS) {
                out.add(raw);
            } else {
                int pos = 0;
                while (pos < raw.length()) {
                    int end = Math.min(raw.length(), pos + CODE_LINE_CHARS);
                    out.add(raw.substring(pos, end));
                    pos = end;
                }
            }
        }
        return out;
    }

    private static Component highlightCodeLine(String line, String lang) {
        if (line == null || line.isEmpty()) return Component.empty();
        if ("text".equals(lang)) return Component.text(line, TextColor.color(0x1A1A1A));
        boolean isPhp = "php".equals(lang);
        boolean isPy = "python".equals(lang);
        TextComponent.Builder out = Component.text();
        int n = line.length();
        int i = 0;
        while (i < n) {
            char c = line.charAt(i);
            if (isPhp && (line.startsWith("<?php", i) || line.startsWith("<?=", i) || line.startsWith("?>", i))) {
                String tag = line.startsWith("<?php", i) ? "<?php" : line.substring(i, i + 2);
                if (line.startsWith("<?=", i)) tag = "<?=";
                out.append(Component.text(tag, TextColor.color(0xB01030)));
                i += tag.length();
                continue;
            }
            if ((c == '/' && i + 1 < n && line.charAt(i + 1) == '/') || (c == '#' && (isPhp || isPy))) {
                out.append(Component.text(line.substring(i), TextColor.color(0x6B7280)));
                break;
            }
            if (c == '"' || c == '\'') {
                int start = i++;
                while (i < n) {
                    char sc = line.charAt(i);
                    if (sc == '\\' && i + 1 < n) { i += 2; continue; }
                    i++;
                    if (sc == c) break;
                }
                out.append(Component.text(line.substring(start, i), TextColor.color(0x1A7F37)));
                continue;
            }
            if (isPhp && c == '$' && i + 1 < n && (Character.isLetter(line.charAt(i + 1)) || line.charAt(i + 1) == '_')) {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(line.charAt(i)) || line.charAt(i) == '_')) i++;
                out.append(Component.text(line.substring(start, i), TextColor.color(0x0369A1)));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i++;
                while (i < n && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '.')) i++;
                out.append(Component.text(line.substring(start, i), TextColor.color(0xB45309)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(line.charAt(i)) || line.charAt(i) == '_')) i++;
                String word = line.substring(start, i);
                int rgb = CODE_KEYWORDS.contains(word.toLowerCase(Locale.ROOT)) ? 0x7E22CE : 0x1F2937;
                out.append(Component.text(word, TextColor.color(rgb)));
                continue;
            }
            int start = i++;
            while (i < n && !Character.isLetterOrDigit(line.charAt(i)) && line.charAt(i) != '_'
                    && line.charAt(i) != '"' && line.charAt(i) != '\'' && line.charAt(i) != '/'
                    && line.charAt(i) != '#' && line.charAt(i) != '$' && line.charAt(i) != '<') {
                i++;
            }
            out.append(Component.text(line.substring(start, i), TextColor.color(0x374151)));
        }
        return out.build();
    }

    public ItemStack buildVanillaViewBook(ProtocolCodec.BookRecord data, int startPage, boolean useResourcePack) {
        if (data.isCode()) {
            String code = storage.loadCode(data.bookId()).orElse("// Code not uploaded yet.");
            List<Component> codePages = buildCodePages(data, code);
            ItemStack book = new ItemStack(Material.WRITTEN_BOOK, 1);
            BookMeta meta = (BookMeta) book.getItemMeta();
            if (meta != null) {
                String safeTitle = data.title() == null || data.title().isBlank() ? "Code Book" : data.title();
                meta.setTitle(safeTitle.length() > 32 ? safeTitle.substring(0, 32) : safeTitle);
                meta.setAuthor(data.author() == null || data.author().isBlank() ? "Mag Book" : data.author());
                meta.setGeneration(BookMeta.Generation.ORIGINAL);
                meta.pages(codePages);
                book.setItemMeta(meta);
            }
            return book;
        }

        int totalPages = Math.max(1, data.pageCount());
        int clampedStart = Math.max(0, Math.min(startPage, totalPages - 1));
        int endExclusive = Math.min(totalPages, clampedStart + PAGES_PER_SLICE);

        List<Component> bookPages = new ArrayList<>((endExclusive - clampedStart) + 2);

        boolean anyGlyphUsed = false;
        List<Component> artPages = new ArrayList<>(endExclusive - clampedStart);

        for (int i = clampedStart; i < endExclusive; i++) {
            Character glyph = (useResourcePack && packManager != null)
                    ? packManager.getGlyphChar(data.bookId(), i)
                    : null;

            if (glyph != null) {
                anyGlyphUsed = true;
                artPages.add(Component.text(String.valueOf(glyph))
                        .font(FONT_PAGES)
                        .color(NamedTextColor.WHITE));
            } else {
                Component braille = getOrRenderBraillePage(data.bookId(), i);
                if (braille != null) {
                    artPages.add(braille);
                } else {
                    artPages.add(Component.text("\n\n  Page " + (i + 1) + " / " + totalPages + "\n\n", NamedTextColor.DARK_GRAY)
                            .append(Component.text("  Still uploading...\n  Reopen in a moment.", NamedTextColor.GRAY)));
                }
            }
        }

        bookPages.add(buildHeaderPage(data, clampedStart, endExclusive, anyGlyphUsed, useResourcePack));
        bookPages.addAll(artPages);

        if (clampedStart > 0 || endExclusive < totalPages) {
            bookPages.add(buildNavPage(data, clampedStart, endExclusive, totalPages));
        }

        ItemStack book = new ItemStack(Material.WRITTEN_BOOK, 1);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (meta != null) {
            String safeTitle = data.title() == null || data.title().isBlank() ? "Mag Book" : data.title();
            meta.setTitle(safeTitle.length() > 32 ? safeTitle.substring(0, 32) : safeTitle);
            meta.setAuthor(data.author() == null || data.author().isBlank() ? "Mag Book" : data.author());
            meta.setGeneration(BookMeta.Generation.ORIGINAL);
            meta.pages(bookPages);
            book.setItemMeta(meta);
        }
        return book;
    }

    private Component buildHeaderPage(
            ProtocolCodec.BookRecord data,
            int start,
            int endExclusive,
            boolean showingHdGlyphs,
            boolean playerHasPack
    ) {
        TextComponent.Builder b = Component.text();
        b.append(Component.text("[Mag Book v2]\n", NamedTextColor.DARK_BLUE, TextDecoration.BOLD));
        b.append(Component.text(data.title() + "\n", NamedTextColor.BLACK));
        if (data.author() != null && !data.author().isBlank()) {
            b.append(Component.text("by " + data.author() + "\n", NamedTextColor.DARK_GRAY));
        }
        if (data.isVideo()) {
            b.append(Component.text("MP4 Video Preview\n", NamedTextColor.DARK_PURPLE));
        } else {
            b.append(Component.text("Pages " + (start + 1) + "-" + endExclusive + " / " + data.pageCount() + "\n", NamedTextColor.DARK_AQUA));
        }
        b.append(Component.text("\nDownload Mag Book:\n", NamedTextColor.DARK_GRAY));
        b.append(Component.text(DOWNLOAD_URL + "\n\n", NamedTextColor.BLUE, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(DOWNLOAD_URL)));

        if (showingHdGlyphs) {
            b.append(Component.text("HD Resource Pack Active!\n", NamedTextColor.DARK_GREEN, TextDecoration.BOLD));
        } else if (packManager != null && packManager.isEnabled() && !playerHasPack) {
            b.append(Component.text("[Load Clear HD Images]\n", NamedTextColor.DARK_GREEN, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.runCommand("/mangabookpack")));
        }

        if (start > 0) {
            int prevStart = Math.max(0, start - PAGES_PER_SLICE);
            b.append(Component.text("\n[<< Prev " + PAGES_PER_SLICE + " Pages]", NamedTextColor.BLUE, TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.runCommand("/mangabookview " + data.bookId() + " " + prevStart)));
        }
        return b.build();
    }

    private Component buildNavPage(ProtocolCodec.BookRecord data, int start, int endExclusive, int totalPages) {
        TextComponent.Builder b = Component.text();
        b.append(Component.text(data.title() + "\n\n", NamedTextColor.BLACK, TextDecoration.BOLD));
        b.append(Component.text("Finished pages " + (start + 1) + "-" + endExclusive + " of " + totalPages + ".\n\n", NamedTextColor.DARK_GRAY));

        if (endExclusive < totalPages) {
            b.append(Component.text("[Next Pages >>]\n\n", NamedTextColor.DARK_GREEN, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.runCommand("/mangabookview " + data.bookId() + " " + endExclusive)));
        }
        if (start > 0) {
            int prevStart = Math.max(0, start - PAGES_PER_SLICE);
            b.append(Component.text("[<< Previous Pages]\n", NamedTextColor.BLUE, TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.runCommand("/mangabookview " + data.bookId() + " " + prevStart)));
        }
        return b.build();
    }

    private Component getOrRenderBraillePage(String bookId, int pageIndex) {
        String key = PaperBookStorage.sanitizeBookId(bookId) + ":" + pageIndex;
        Component cached = brailleCache.get(key);
        if (cached != null) return cached;
        try {
            byte[] png = storage.readPage(bookId, pageIndex);
            if (png == null || png.length == 0) return null;
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            if (img == null) return null;
            Component rendered = renderImageToColoredBraille(img);
            if (brailleCache.size() > 600) brailleCache.clear();
            brailleCache.put(key, rendered);
            return rendered;
        } catch (IOException e) {
            return null;
        }
    }

    public static Component renderImageToColoredBraille(BufferedImage src) {
        BufferedImage scaled = new BufferedImage(PIXEL_W, PIXEL_H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, PIXEL_W, PIXEL_H);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        double scale = Math.min((double) PIXEL_W / src.getWidth(), (double) PIXEL_H / src.getHeight());
        int drawW = Math.max(1, (int) Math.round(src.getWidth() * scale));
        int drawH = Math.max(1, (int) Math.round(src.getHeight() * scale));
        int offX = (PIXEL_W - drawW) / 2;
        int offY = (PIXEL_H - drawH) / 2;
        g.drawImage(src, offX, offY, drawW, drawH, null);
        g.dispose();

        int[][] rgbGrid = new int[PIXEL_H][PIXEL_W];
        double[][] lum = new double[PIXEL_H][PIXEL_W];
        for (int y = 0; y < PIXEL_H; y++) {
            for (int x = 0; x < PIXEL_W; x++) {
                int rgb = scaled.getRGB(x, y);
                rgbGrid[y][x] = rgb;
                int r = (rgb >> 16) & 0xFF;
                int gr = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                double v = 0.299 * r + 0.587 * gr + 0.114 * b;
                v = 128.0 + (v - 128.0) * 1.18;
                lum[y][x] = Math.max(0.0, Math.min(255.0, v));
            }
        }

        boolean[][] ink = new boolean[PIXEL_H][PIXEL_W];
        for (int y = 0; y < PIXEL_H; y++) {
            for (int x = 0; x < PIXEL_W; x++) {
                double oldVal = lum[y][x];
                boolean isDark = oldVal < 142.0;
                ink[y][x] = isDark;
                double newVal = isDark ? 0.0 : 255.0;
                double err = oldVal - newVal;

                if (x + 1 < PIXEL_W) lum[y][x + 1] += err * (7.0 / 16.0);
                if (y + 1 < PIXEL_H) {
                    if (x > 0) lum[y + 1][x - 1] += err * (3.0 / 16.0);
                    lum[y + 1][x] += err * (5.0 / 16.0);
                    if (x + 1 < PIXEL_W) lum[y + 1][x + 1] += err * (1.0 / 16.0);
                }
            }
        }

        TextComponent.Builder root = Component.text();
        for (int row = 0; row < CHAR_ROWS; row++) {
            int runColor = -1;
            StringBuilder run = new StringBuilder();

            for (int col = 0; col < CHAR_COLS; col++) {
                int mask = 0;
                int rSum = 0, gSum = 0, bSum = 0, inkCount = 0;
                int baseY = row * 4;
                int baseX = col * 2;

                for (int dy = 0; dy < 4; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        if (ink[baseY + dy][baseX + dx]) {
                            mask |= BRAILLE_BITS[dy][dx];
                            int px = rgbGrid[baseY + dy][baseX + dx];
                            rSum += (px >> 16) & 0xFF;
                            gSum += (px >> 8) & 0xFF;
                            bSum += px & 0xFF;
                            inkCount++;
                        }
                    }
                }

                char brailleChar = (char) (0x2800 + mask);
                int cellColor;
                if (inkCount > 0) {
                    int r = (rSum / inkCount) & 0xF0;
                    int gr = (gSum / inkCount) & 0xF0;
                    int b = (bSum / inkCount) & 0xF0;
                    cellColor = (r << 16) | (gr << 8) | b;
                } else {
                    cellColor = 0x000000;
                }

                if (cellColor == runColor) {
                    run.append(brailleChar);
                } else {
                    if (!run.isEmpty()) {
                        root.append(Component.text(run.toString(), TextColor.color(runColor)));
                    }
                    runColor = cellColor;
                    run.setLength(0);
                    run.append(brailleChar);
                }
            }

            if (!run.isEmpty()) {
                root.append(Component.text(run.toString(), TextColor.color(runColor)));
            }
            if (row < CHAR_ROWS - 1) {
                root.append(Component.newline());
            }
        }

        return root.build();
    }
}
