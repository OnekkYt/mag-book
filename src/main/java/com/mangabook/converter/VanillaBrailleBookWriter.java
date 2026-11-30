package com.mangabook.converter;

import com.mangabook.component.MangaBookData;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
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
import java.util.Optional;

/**
 * Converts MangaBook pages into plain UTF-8 Unicode Braille pages (36x52 sub-pixels per page)
 * suitable for vanilla ServerboundEditBookPacket on ANY multiplayer server (Vanilla, Paper, Spigot, Realms).
 *
 * Page 1 is a clean cover page carrying a compact [MangaBook] ID marker so clients with
 * MangaBook installed automatically open the full-resolution HD reader when right-clicking the book,
 * while vanilla clients read the crisp Braille manga pages directly!
 */
public final class VanillaBrailleBookWriter {
    public static final String COVER_HEADER = "[Mag Book]";
    public static final String LEGACY_COVER_HEADER = "[MangaBook]";
    public static final String ID_PREFIX = "ID: ";

    // Braille cell = 2x4 dots. 17 cols x 13 rows = 34x52 sub-pixels (~233 chars/page, well under 1024 limit)
    private static final int CHAR_COLS = 17;
    private static final int CHAR_ROWS = 13;
    private static final int PIXEL_W = CHAR_COLS * 2;
    private static final int PIXEL_H = CHAR_ROWS * 4;

    // 1 cover page + up to 99 image pages = 100 max vanilla book pages
    public static final int MAX_IMAGE_PAGES_PER_VOLUME = 99;
    public static final int MAX_VANILLA_TITLE_LEN = 16;

    // Standard Unicode Braille dot bit offsets inside U+2800..U+28FF:
    // col 0: rows 0,1,2,3 -> bits 0,1,2,6 (0x01, 0x02, 0x04, 0x40)
    // col 1: rows 0,1,2,3 -> bits 3,4,5,7 (0x08, 0x10, 0x20, 0x80)
    private static final int[][] BRAILLE_BITS = {
            {0x01, 0x08},
            {0x02, 0x10},
            {0x04, 0x20},
            {0x40, 0x80}
    };

    private VanillaBrailleBookWriter() {
    }

    public record VanillaVolume(String title, List<String> pages, int startPageIndex, int endPageIndex) {
    }

    public static List<VanillaVolume> buildVolumes(MangaBookData data) throws IOException {
        List<String> renderedPages = new ArrayList<>();
        for (int i = 0; i < data.pageCount(); i++) {
            byte[] png = BookStorage.readPageBytes(data.bookId(), i);
            if (png == null) continue;
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            if (img == null) continue;
            renderedPages.add(renderImageToBraille(img));
        }

        List<VanillaVolume> volumes = new ArrayList<>();
        if (renderedPages.isEmpty()) {
            return volumes;
        }

        int totalVols = (renderedPages.size() + MAX_IMAGE_PAGES_PER_VOLUME - 1) / MAX_IMAGE_PAGES_PER_VOLUME;
        for (int vol = 0; vol < totalVols; vol++) {
            int from = vol * MAX_IMAGE_PAGES_PER_VOLUME;
            int to = Math.min(renderedPages.size(), from + MAX_IMAGE_PAGES_PER_VOLUME);

            String title = buildSafeTitle(data.title(), vol + 1, totalVols);
            List<String> pages = new ArrayList<>((to - from) + 1);
            pages.add(buildCoverPage(data, vol + 1, totalVols, from + 1, to));
            pages.addAll(renderedPages.subList(from, to));

            volumes.add(new VanillaVolume(title, pages, from, to - 1));
        }
        return volumes;
    }

    private static String buildSafeTitle(String rawTitle, int volumeNum, int totalVolumes) {
        String clean = (rawTitle == null || rawTitle.isBlank()) ? "Mag Book" : rawTitle.trim();
        // Strip control / section characters so strict servers never reject the title
        clean = clean.replaceAll("[\\r\\n\\t§]", "").trim();
        if (clean.isEmpty()) clean = "Mag Book";

        if (totalVolumes <= 1) {
            return clean.length() > MAX_VANILLA_TITLE_LEN
                    ? clean.substring(0, MAX_VANILLA_TITLE_LEN).trim()
                    : clean;
        }
        String suffix = " #" + volumeNum;
        int maxBase = MAX_VANILLA_TITLE_LEN - suffix.length();
        String base = clean.length() > maxBase ? clean.substring(0, Math.max(1, maxBase)).trim() : clean;
        return base + suffix;
    }

    private static String buildCoverPage(MangaBookData data, int volNum, int totalVols, int firstPage, int lastPage) {
        StringBuilder sb = new StringBuilder();
        sb.append(COVER_HEADER).append('\n');
        sb.append(data.title()).append('\n');
        if (totalVols > 1) {
            sb.append("Volume ").append(volNum).append(" / ").append(totalVols).append('\n');
            sb.append("Pages ").append(firstPage).append("-").append(lastPage)
                    .append(" of ").append(data.pageCount()).append('\n');
        } else {
            sb.append("Pages: ").append(data.pageCount()).append('\n');
        }
        sb.append("Mode: ").append(data.rightToLeft() ? "Manga (RTL)" : "Comic (LTR)").append("\n\n");
        sb.append("Turn page to read.\n");
        sb.append("Install Mag Book for\nfull HD pages!\n\n");
        sb.append(ID_PREFIX).append(data.bookId());
        return sb.toString();
    }

    /**
     * Extracts the Mag Book bookId from a signed vanilla Written Book if it was created by Mag Book.
     */
    public static Optional<String> extractBookIdFromWrittenBook(ItemStack stack) {
        if (stack == null || !stack.is(Items.WRITTEN_BOOK)) {
            return Optional.empty();
        }
        WrittenBookContent content = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
        if (content == null || content.pages().isEmpty()) {
            return Optional.empty();
        }
        Filterable<Component> firstPage = content.pages().get(0);
        String text = firstPage.raw().getString();
        if (text == null || (!text.contains(COVER_HEADER) && !text.contains(LEGACY_COVER_HEADER))) {
            return Optional.empty();
        }
        int idx = text.indexOf(ID_PREFIX);
        if (idx < 0) return Optional.empty();
        String rest = text.substring(idx + ID_PREFIX.length()).trim();
        int newline = rest.indexOf('\n');
        if (newline >= 0) {
            rest = rest.substring(0, newline).trim();
        }
        if (rest.isEmpty()) return Optional.empty();
        return Optional.of(BookStorage.sanitizeBookId(rest));
    }

    /**
     * Converts an image into Floyd-Steinberg dithered Unicode Braille art (34x52 dots).
     * Dark ink pixels become raised Braille dots (dark on light vanilla book parchment!).
     */
    public static String renderImageToBraille(BufferedImage src) {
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

        // Compute grayscale luminance buffer [0..255] with slight contrast boost for manga readability
        double[][] lum = new double[PIXEL_H][PIXEL_W];
        for (int y = 0; y < PIXEL_H; y++) {
            for (int x = 0; x < PIXEL_W; x++) {
                int rgb = scaled.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int gr = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                double v = 0.299 * r + 0.587 * gr + 0.114 * b;
                // Gentle contrast stretch around midpoint 128
                v = 128.0 + (v - 128.0) * 1.15;
                lum[y][x] = Math.max(0.0, Math.min(255.0, v));
            }
        }

        // Floyd-Steinberg error diffusion dithering (true = dark ink dot)
        boolean[][] ink = new boolean[PIXEL_H][PIXEL_W];
        for (int y = 0; y < PIXEL_H; y++) {
            for (int x = 0; x < PIXEL_W; x++) {
                double oldVal = lum[y][x];
                boolean isDark = oldVal < 138.0;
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

        StringBuilder sb = new StringBuilder(CHAR_ROWS * (CHAR_COLS + 1));
        for (int row = 0; row < CHAR_ROWS; row++) {
            for (int col = 0; col < CHAR_COLS; col++) {
                int mask = 0;
                int baseY = row * 4;
                int baseX = col * 2;
                for (int dy = 0; dy < 4; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        if (ink[baseY + dy][baseX + dx]) {
                            mask |= BRAILLE_BITS[dy][dx];
                        }
                    }
                }
                sb.append((char) (0x2800 + mask));
            }
            if (row < CHAR_ROWS - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }
}
