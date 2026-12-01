package com.mangabook.converter;

import com.mangabook.component.MangaBookData;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Exports a converted MangaBook into one or more vanilla minecraft:written_book items
 * using colored Unicode full-block (█) pixel art that fits cleanly inside vanilla book pages.
 */
public final class VanillaBookExporter {
    // Vanilla book text area is ~114px wide x 14 lines tall.
    // Full block '\u2588' is 9px wide (8+1) -> 12 columns = 108px <= 114px, 14 rows.
    private static final int COLS = 12;
    private static final int ROWS = 14;
    private static final int MAX_PAGES_PER_BOOK = 100;
    private static final char BLOCK_CHAR = '\u2588';

    private VanillaBookExporter() {
    }

    public static List<ItemStack> createVanillaBooks(MangaBookData data) throws IOException {
        if (data.isCode()) {
            String code = BookStorage.loadCode(data.bookId()).map(BookStorage.CodeDocument::code).orElse("");
            return createVanillaCodeBooks(data, data.codeLanguage(), code);
        }
        List<Filterable<Component>> allPages = new ArrayList<>();
        allPages.add(Filterable.passThrough(buildCoverComponent(data, null)));
        for (int i = 0; i < data.pageCount(); i++) {
            byte[] png = BookStorage.readPageBytes(data.bookId(), i);
            if (png == null) continue;
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            if (img == null) continue;
            allPages.add(Filterable.passThrough(renderImageToPageComponent(img)));
        }

        return packIntoVolumes(data, allPages);
    }

    public static List<ItemStack> createVanillaCodeBooks(MangaBookData data, String language, String code) {
        String lang = (language == null || language.isBlank()) ? "php" : language.toLowerCase();
        List<Filterable<Component>> allPages = new ArrayList<>();
        allPages.add(Filterable.passThrough(buildCoverComponent(data, lang)));

        List<String> wrapped = VanillaBrailleBookWriter.wrapCodeLines(code == null ? "" : code);
        final int linesPerPage = 13;
        for (int start = 0; start < wrapped.size(); start += linesPerPage) {
            int end = Math.min(wrapped.size(), start + linesPerPage);
            MutableComponent pageComp = Component.empty();
            for (int i = start; i < end; i++) {
                if (i > start) pageComp.append(Component.literal("\n"));
                pageComp.append(CodeSyntaxHighlighter.highlightLineForVanillaBook(wrapped.get(i), lang));
            }
            allPages.add(Filterable.passThrough(pageComp));
        }
        return packIntoVolumes(data, allPages);
    }

    private static Component buildCoverComponent(MangaBookData data, String codeLang) {
        MutableComponent c = Component.empty();
        c.append(Component.literal(VanillaBrailleBookWriter.COVER_HEADER + "\n")
                .withStyle(Style.EMPTY.withBold(true).withColor(TextColor.fromRgb(0x8B4513))));
        c.append(Component.literal(data.title() + "\n")
                .withStyle(Style.EMPTY.withBold(true).withColor(TextColor.fromRgb(0x1E1E1E))));
        if (codeLang != null) {
            c.append(Component.literal("Code: " + codeLang.toUpperCase() + "\n")
                    .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x1A7F37))));
        } else if (data.isVideo()) {
            c.append(Component.literal("Type: MP4 Video\n")
                    .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x7E22CE))));
        } else {
            c.append(Component.literal("Pages: " + data.pageCount() + "\n")
                    .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x444444))));
        }
        c.append(Component.literal("\nDownload Mag Book:\n")
                .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x333333))));
        c.append(Component.literal(VanillaBrailleBookWriter.DOWNLOAD_URL + "\n\n")
                .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x0055AA)).withUnderlined(true)));
        c.append(Component.literal(VanillaBrailleBookWriter.ID_PREFIX + data.bookId())
                .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x777777))));
        return c;
    }

    private static List<ItemStack> packIntoVolumes(MangaBookData data, List<Filterable<Component>> allPages) {
        List<ItemStack> books = new ArrayList<>();
        if (allPages.isEmpty()) {
            return books;
        }

        int totalVolumes = (allPages.size() + MAX_PAGES_PER_BOOK - 1) / MAX_PAGES_PER_BOOK;
        for (int vol = 0; vol < totalVolumes; vol++) {
            int from = vol * MAX_PAGES_PER_BOOK;
            int to = Math.min(allPages.size(), from + MAX_PAGES_PER_BOOK);
            List<Filterable<Component>> volPages = allPages.subList(from, to);

            String volTitle = totalVolumes == 1
                    ? data.title()
                    : data.title() + " (" + (vol + 1) + "/" + totalVolumes + ")";
            if (volTitle.length() > WrittenBookContent.TITLE_MAX_LENGTH) {
                volTitle = volTitle.substring(0, WrittenBookContent.TITLE_MAX_LENGTH);
            }

            WrittenBookContent content = new WrittenBookContent(
                    Filterable.passThrough(volTitle),
                    data.author() == null || data.author().isBlank() ? "Mag Book" : data.author(),
                    0,
                    new ArrayList<>(volPages),
                    true
            );

            ItemStack stack = new ItemStack(Items.WRITTEN_BOOK);
            stack.set(DataComponents.WRITTEN_BOOK_CONTENT, content);
            books.add(stack);
        }
        return books;
    }

    private static Component renderImageToPageComponent(BufferedImage src) {
        BufferedImage scaled = new BufferedImage(COLS, ROWS, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, COLS, ROWS);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        // Preserve aspect ratio centered inside COLS x ROWS
        double scale = Math.min((double) COLS / src.getWidth(), (double) ROWS / src.getHeight());
        int drawW = Math.max(1, (int) Math.round(src.getWidth() * scale));
        int drawH = Math.max(1, (int) Math.round(src.getHeight() * scale));
        int offX = (COLS - drawW) / 2;
        int offY = (ROWS - drawH) / 2;
        g.drawImage(src, offX, offY, drawW, drawH, null);
        g.dispose();

        MutableComponent root = Component.empty();
        for (int y = 0; y < ROWS; y++) {
            int runColor = -1;
            StringBuilder run = new StringBuilder();

            for (int x = 0; x < COLS; x++) {
                // Quantize slightly (6-bit per channel) so adjacent similar pixels merge cleanly
                int rgb = quantizeRgb(scaled.getRGB(x, y));
                if (rgb == runColor) {
                    run.append(BLOCK_CHAR);
                } else {
                    if (!run.isEmpty()) {
                        root.append(Component.literal(run.toString())
                                .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(runColor))));
                    }
                    runColor = rgb;
                    run.setLength(0);
                    run.append(BLOCK_CHAR);
                }
            }
            if (!run.isEmpty()) {
                root.append(Component.literal(run.toString())
                        .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(runColor))));
            }
            if (y < ROWS - 1) {
                root.append(Component.literal("\n"));
            }
        }
        return root;
    }

    private static int quantizeRgb(int argb) {
        int r = ((argb >> 16) & 0xFF) & 0xFC;
        int g = ((argb >> 8) & 0xFF) & 0xFC;
        int b = (argb & 0xFF) & 0xFC;
        return (r << 16) | (g << 8) | b;
    }
}
