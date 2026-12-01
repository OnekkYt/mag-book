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
import java.util.Locale;
import java.util.Optional;

/**
 * Mag Book v2 vanilla Written Book writer (for zero-plugin multiplayer via ServerboundEditBookPacket).
 * Intentionally incompatible with legacy v1 books (requires [Mag Book v2] header).
 * Includes the download link (https://github.com/OnekkYt/mag-book) on Page 1.
 */
public final class VanillaBrailleBookWriter {
    public static final String COVER_HEADER = "[Mag Book v2]";
    public static final String LEGACY_HEADER_V1 = "[Mag Book]";
    public static final String LEGACY_HEADER_MANGA = "[MangaBook]";
    public static final String DOWNLOAD_URL = "https://github.com/OnekkYt/mag-book";
    public static final String ID_PREFIX = "ID: ";

    private static final int CHAR_COLS = 17;
    private static final int CHAR_ROWS = 13;
    private static final int PIXEL_W = CHAR_COLS * 2;
    private static final int PIXEL_H = CHAR_ROWS * 4;

    public static final int MAX_IMAGE_PAGES_PER_VOLUME = 99;
    public static final int MAX_VANILLA_TITLE_LEN = 16;

    // Code wrapping for vanilla books (114px wide x 14 lines -> ~18 chars/line x 13 lines safely)
    private static final int CODE_LINE_CHARS = 18;
    private static final int CODE_LINES_PER_PAGE = 13;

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
            // Even for video/empty preview, create at least a cover volume so the v2 ID & link are written
            String title = buildSafeTitle(data.title(), 1, 1);
            volumes.add(new VanillaVolume(title, List.of(buildCoverPage(data, 1, 1, 1, 1)), 0, 0));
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

    /**
     * Paginates source code (PHP, Java, Python, etc.) into plain readable vanilla Written Book volumes
     * so even players WITHOUT the mod can read every line of code directly in vanilla Minecraft!
     */
    public static List<VanillaVolume> buildCodeVolumes(MangaBookData data, String language, String code) {
        List<String> wrappedLines = wrapCodeLines(code == null ? "" : code);
        List<String> codePages = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int lineCount = 0;

        for (String line : wrappedLines) {
            if (lineCount >= CODE_LINES_PER_PAGE || current.length() + line.length() + 1 > 980) {
                codePages.add(current.toString());
                current.setLength(0);
                lineCount = 0;
            }
            if (lineCount > 0) current.append('\n');
            current.append(line);
            lineCount++;
        }
        if (!current.isEmpty() || codePages.isEmpty()) {
            codePages.add(current.toString());
        }

        List<VanillaVolume> volumes = new ArrayList<>();
        int totalVols = (codePages.size() + MAX_IMAGE_PAGES_PER_VOLUME - 1) / MAX_IMAGE_PAGES_PER_VOLUME;
        for (int vol = 0; vol < totalVols; vol++) {
            int from = vol * MAX_IMAGE_PAGES_PER_VOLUME;
            int to = Math.min(codePages.size(), from + MAX_IMAGE_PAGES_PER_VOLUME);
            String title = buildSafeTitle(data.title(), vol + 1, totalVols);
            List<String> pages = new ArrayList<>((to - from) + 1);
            pages.add(buildCodeCoverPage(data, language, vol + 1, totalVols, codePages.size()));
            pages.addAll(codePages.subList(from, to));
            volumes.add(new VanillaVolume(title, pages, from, to - 1));
        }
        return volumes;
    }

    public static List<String> wrapCodeLines(String code) {
        List<String> out = new ArrayList<>();
        String normalized = code.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "  ");
        String[] rawLines = normalized.split("\n", -1);
        for (String raw : rawLines) {
            // Strip section signs so vanilla servers never reject pages
            String clean = raw.replace("§", "");
            if (clean.length() <= CODE_LINE_CHARS) {
                out.add(clean);
            } else {
                int pos = 0;
                while (pos < clean.length()) {
                    int end = Math.min(clean.length(), pos + CODE_LINE_CHARS);
                    out.add(clean.substring(pos, end));
                    pos = end;
                }
            }
        }
        return out;
    }

    private static String buildSafeTitle(String rawTitle, int volumeNum, int totalVolumes) {
        String clean = (rawTitle == null || rawTitle.isBlank()) ? "Mag Book" : rawTitle.trim();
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
        if (data.isVideo()) {
            sb.append("Type: MP4 Video\n");
        } else if (totalVols > 1) {
            sb.append("Vol ").append(volNum).append("/").append(totalVols)
                    .append(" (p.").append(firstPage).append("-").append(lastPage).append(")\n");
        } else {
            sb.append("Pages: ").append(data.pageCount()).append(" (")
                    .append(data.rightToLeft() ? "RTL" : "LTR").append(")\n");
        }
        sb.append("\nDownload Mag Book:\n");
        sb.append(DOWNLOAD_URL).append("\n\n");
        sb.append(ID_PREFIX).append(data.bookId());
        return sb.toString();
    }

    private static String buildCodeCoverPage(MangaBookData data, String language, int volNum, int totalVols, int totalCodePages) {
        String langLabel = (language == null || language.isBlank() ? "CODE" : language.toUpperCase(Locale.ROOT));
        StringBuilder sb = new StringBuilder();
        sb.append(COVER_HEADER).append('\n');
        sb.append(data.title()).append('\n');
        sb.append("Code: ").append(langLabel);
        if (totalVols > 1) {
            sb.append(" (Vol ").append(volNum).append("/").append(totalVols).append(")");
        }
        sb.append('\n');
        sb.append("Pages: ").append(totalCodePages).append("\n\n");
        sb.append("Download Mag Book:\n");
        sb.append(DOWNLOAD_URL).append("\n\n");
        sb.append(ID_PREFIX).append(data.bookId());
        return sb.toString();
    }

    /**
     * Recognizes both v2 ([Mag Book v2]) and legacy v1 ([Mag Book], [MangaBook]) Written Books.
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
        if (text == null || (!text.contains(COVER_HEADER)
                && !text.contains(LEGACY_HEADER_V1)
                && !text.contains(LEGACY_HEADER_MANGA))) {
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

        double[][] lum = new double[PIXEL_H][PIXEL_W];
        for (int y = 0; y < PIXEL_H; y++) {
            for (int x = 0; x < PIXEL_W; x++) {
                int rgb = scaled.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int gr = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                double v = 0.299 * r + 0.587 * gr + 0.114 * b;
                v = 128.0 + (v - 128.0) * 1.15;
                lum[y][x] = Math.max(0.0, Math.min(255.0, v));
            }
        }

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
