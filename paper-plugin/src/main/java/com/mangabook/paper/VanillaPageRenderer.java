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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds readable vanilla Minecraft Written Books for players WITHOUT the Fabric mod:
 *  - When the player has accepted the MangaBook Server Resource Pack -> renders REAL CRISP 224x250 full-color PNG
 *    pages directly inside the vanilla book via custom bitmap font glyphs (mangabook:pages)!
 *  - Fallback (if player declined pack or pack still building) -> renders colored Unicode Braille (34x52 dots).
 */
public final class VanillaPageRenderer {
    public static final Key FONT_PAGES = Key.key("mangabook", "pages");

    private static final int CHAR_COLS = 17;
    private static final int CHAR_ROWS = 13;
    private static final int PIXEL_W = CHAR_COLS * 2;
    private static final int PIXEL_H = CHAR_ROWS * 4;

    // 1 cover page + 98 art pages + optional 1 nav page = max 100 vanilla pages
    public static final int PAGES_PER_SLICE = 98;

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

    public ItemStack buildVanillaViewBook(ProtocolCodec.BookRecord data, int startPage, boolean useResourcePack) {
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
                // Color MUST be WHITE so vanilla book black text doesn't tint the bitmap PNG black!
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

        // Cover / Chapter header page
        bookPages.add(buildHeaderPage(data, clampedStart, endExclusive, anyGlyphUsed, useResourcePack));
        bookPages.addAll(artPages);

        if (clampedStart > 0 || endExclusive < totalPages) {
            bookPages.add(buildNavPage(data, clampedStart, endExclusive, totalPages));
        }

        ItemStack book = new ItemStack(Material.WRITTEN_BOOK, 1);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (meta != null) {
            String safeTitle = data.title() == null || data.title().isBlank() ? "Manga Book" : data.title();
            meta.setTitle(safeTitle.length() > 32 ? safeTitle.substring(0, 32) : safeTitle);
            meta.setAuthor(data.author() == null || data.author().isBlank() ? "MangaBook" : data.author());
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
        b.append(Component.text("[MangaBook]\n", NamedTextColor.DARK_BLUE, TextDecoration.BOLD));
        b.append(Component.text(data.title() + "\n", NamedTextColor.BLACK));
        if (data.author() != null && !data.author().isBlank()) {
            b.append(Component.text("by " + data.author() + "\n", NamedTextColor.DARK_GRAY));
        }
        b.append(Component.text("Pages " + (start + 1) + "-" + endExclusive + " / " + data.pageCount() + "\n", NamedTextColor.DARK_AQUA));
        b.append(Component.text("Mode: " + (data.rightToLeft() ? "Manga (RTL)" : "Comic (LTR)") + "\n\n", NamedTextColor.GRAY));

        if (showingHdGlyphs) {
            b.append(Component.text("HD Resource Pack Active!\n", NamedTextColor.DARK_GREEN, TextDecoration.BOLD));
            b.append(Component.text("Turn page to read.\n", NamedTextColor.DARK_GRAY));
        } else {
            b.append(Component.text("Turn page to read\n(Braille fallback).\n\n", NamedTextColor.DARK_GRAY));
            if (packManager != null && packManager.isEnabled() && !playerHasPack) {
                b.append(Component.text("[Load Clear HD Images]\n", NamedTextColor.DARK_GREEN, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.runCommand("/mangabookpack")));
            }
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
        if (cached != null) {
            return cached;
        }
        try {
            byte[] png = storage.readPage(bookId, pageIndex);
            if (png == null || png.length == 0) {
                return null;
            }
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            if (img == null) {
                return null;
            }
            Component rendered = renderImageToColoredBraille(img);
            if (brailleCache.size() > 600) {
                brailleCache.clear();
            }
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
