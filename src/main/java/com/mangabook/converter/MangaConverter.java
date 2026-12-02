package com.mangabook.converter;

import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Automatically converts PDF documents, manga archives (.cbz/.zip), folders of images,
 * or single images into book-proportioned PNG pages saved under BookStorage.
 */
public final class MangaConverter {
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".wbmp", ".webp"
    );
    private static final Set<String> ARCHIVE_EXTENSIONS = Set.of(".cbz", ".zip");

    // Target page ratio (~B6/A5 manga page: height / width ~ 1.42)
    private static final double TARGET_PAGE_ASPECT = 1.42;
    // Tall webtoon strip threshold
    private static final double TALL_STRIP_ASPECT_THRESHOLD = 2.25;
    // Wide two-page spread threshold
    private static final double DOUBLE_SPREAD_RATIO_THRESHOLD = 1.28;

    private MangaConverter() {
    }

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(int completed, int total, String status);
    }

    public static final class CancelledException extends IOException {
        public CancelledException() {
            super("Operation cancelled");
        }
    }

    public static boolean isSupportedImage(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String ext : IMAGE_EXTENSIONS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    public static boolean isSupportedArchive(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String ext : ARCHIVE_EXTENSIONS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    public static boolean isSupportedPdf(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    public static boolean isSupportedVideo(String fileName) {
        return fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".mp4");
    }

    public static String deriveDefaultTitle(Path sourcePath) {
        Path fileName = sourcePath.getFileName();
        if (fileName == null) return "Mag Book";
        String name = fileName.toString();
        int dot = name.lastIndexOf('.');
        if (dot > 0 && (isSupportedImage(name) || isSupportedArchive(name) || isSupportedPdf(name)
                || isSupportedVideo(name) || CodeSyntaxHighlighter.isSupportedCodeFile(name))) {
            name = name.substring(0, dot);
        }
        name = name.replace('_', ' ').replaceAll("\\s+", " ").trim();
        return name.isEmpty() ? "Mag Book" : name;
    }

    public static MangaBookData convert(Path sourcePath, ConversionOptions options, ProgressListener listener) throws IOException {
        return convert(sourcePath, options, listener, null);
    }

    public static MangaBookData convert(
            Path sourcePath,
            ConversionOptions options,
            ProgressListener listener,
            AtomicBoolean cancelFlag
    ) throws IOException {
        if (sourcePath == null || !Files.exists(sourcePath)) {
            throw new IOException("Path does not exist: " + sourcePath);
        }
        if (cancelFlag != null && cancelFlag.get()) {
            throw new CancelledException();
        }

        if (Files.isRegularFile(sourcePath) && isSupportedPdf(sourcePath.getFileName().toString())) {
            return convertPdf(sourcePath, options, listener, cancelFlag);
        }

        List<ImageSource> sources = collectImageSources(sourcePath);
        if (sources.isEmpty()) {
            throw new IOException("No supported images (PNG, JPG, GIF, BMP, PDF, MP4) found in: " + sourcePath.getFileName());
        }

        String title = (options.title() == null || options.title().isBlank())
                ? deriveDefaultTitle(sourcePath)
                : options.title().trim();
        String author = (options.author() == null || options.author().isBlank())
                ? "Unknown"
                : options.author().trim();

        String shortHash = UUID.randomUUID().toString().substring(0, 6);
        String bookId = BookStorage.sanitizeBookId(title + "_" + shortHash);
        Path bookDir = BookStorage.getBookDir(bookId);
        Files.createDirectories(bookDir);

        int totalInputs = sources.size();
        int outputPageIndex = 0;

        try {
            for (int i = 0; i < totalInputs; i++) {
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new CancelledException();
                }
                ImageSource src = sources.get(i);
                if (listener != null) {
                    listener.onProgress(i, totalInputs, "Processing " + src.displayName() + " (" + (i + 1) + "/" + totalInputs + ")");
                }

                BufferedImage loaded = src.load();
                if (loaded == null) {
                    MangaBookMod.LOGGER.warn("Skipping unreadable image: {}", src.displayName());
                    continue;
                }

                outputPageIndex = writeProcessedPages(loaded, options, bookId, outputPageIndex);
            }
        } catch (IOException e) {
            BookStorage.deleteBook(bookId);
            throw e;
        }

        if (outputPageIndex == 0) {
            BookStorage.deleteBook(bookId);
            throw new IOException("Failed to decode any images from: " + sourcePath.getFileName());
        }

        MangaBookData data = MangaBookData.pages(
                bookId,
                title,
                author,
                outputPageIndex,
                options.rightToLeft(),
                options.twoPageSpread(),
                0
        );
        BookStorage.saveMetadata(data);

        if (listener != null) {
            listener.onProgress(totalInputs, totalInputs, "Done! Created " + outputPageIndex + " pages.");
        }
        return data;
    }

    /**
     * Streams a PDF file one page at a time via Apache PDFBox 3.x so even 300+ page manga PDFs
     * convert crisply with low RAM usage.
     */
    private static MangaBookData convertPdf(
            Path pdfPath,
            ConversionOptions options,
            ProgressListener listener,
            AtomicBoolean cancelFlag
    ) throws IOException {
        String title = (options.title() == null || options.title().isBlank())
                ? deriveDefaultTitle(pdfPath)
                : options.title().trim();
        String author = (options.author() == null || options.author().isBlank())
                ? "Unknown"
                : options.author().trim();

        String shortHash = UUID.randomUUID().toString().substring(0, 6);
        String bookId = BookStorage.sanitizeBookId(title + "_" + shortHash);
        Path bookDir = BookStorage.getBookDir(bookId);
        Files.createDirectories(bookDir);

        int outputPageIndex = 0;
        int totalPdfPages;

        try (PDDocument document = Loader.loadPDF(pdfPath.toFile())) {
            totalPdfPages = document.getNumberOfPages();
            if (totalPdfPages <= 0) {
                BookStorage.deleteBook(bookId);
                throw new IOException("PDF has no pages: " + pdfPath.getFileName());
            }

            PDFRenderer renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(false);
            // Render PDFs at high resolution (~2400px / 200-300 DPI) so even small book text & footnotes are crisp!
            int pdfMaxH = Math.max(ConversionOptions.DEFAULT_PDF_PAGE_HEIGHT, options.maxPageHeight());
            float targetH = Math.max(1200, Math.min(2800, pdfMaxH));
            ConversionOptions pdfOpts = new ConversionOptions(
                    options.title(),
                    options.author(),
                    options.rightToLeft(),
                    options.twoPageSpread(),
                    options.autoSplitTallStrips(),
                    options.autoSplitDoubleSpreads(),
                    false, // PDF uses smart whitespace trimming below
                    pdfMaxH
            );

            for (int i = 0; i < totalPdfPages; i++) {
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new CancelledException();
                }
                if (listener != null) {
                    listener.onProgress(i, totalPdfPages, "Rendering HD PDF page " + (i + 1) + "/" + totalPdfPages);
                }
                PDPage pdPage = document.getPage(i);
                PDRectangle box = pdPage.getCropBox();
                float pageHeightPt = (box != null && box.getHeight() > 0) ? box.getHeight() : 792f;
                float dpi = Math.max(180f, Math.min(300f, (targetH / pageHeightPt) * 72f));

                BufferedImage rendered = renderer.renderImageWithDPI(i, dpi, ImageType.RGB);
                rendered = trimPdfWhitespace(rendered);
                outputPageIndex = writeProcessedPages(rendered, pdfOpts, bookId, outputPageIndex);
            }
        } catch (InvalidPasswordException e) {
            BookStorage.deleteBook(bookId);
            throw new IOException("PDF is password-protected: " + pdfPath.getFileName(), e);
        } catch (IOException e) {
            BookStorage.deleteBook(bookId);
            throw e;
        }

        if (outputPageIndex == 0) {
            BookStorage.deleteBook(bookId);
            throw new IOException("Failed to render any pages from PDF: " + pdfPath.getFileName());
        }

        MangaBookData data = MangaBookData.pages(
                bookId,
                title,
                author,
                outputPageIndex,
                options.rightToLeft(),
                options.twoPageSpread(),
                0
        );
        BookStorage.saveMetadata(data);

        if (listener != null) {
            listener.onProgress(totalPdfPages, totalPdfPages, "Done! Created " + outputPageIndex + " pages from PDF.");
        }
        return data;
    }

    private static int writeProcessedPages(
            BufferedImage loaded,
            ConversionOptions options,
            String bookId,
            int outputPageIndex
    ) throws IOException {
        List<BufferedImage> processedPages = processImageIntoPages(loaded, options);
        for (BufferedImage page : processedPages) {
            BufferedImage finalPage = scaleIfNeeded(page, options.maxPageHeight());
            Path outFile = BookStorage.getPageFile(bookId, outputPageIndex);
            ImageIO.write(finalPage, "PNG", outFile.toFile());
            outputPageIndex++;
        }
        return outputPageIndex;
    }

    /**
     * Scans the import directory for all convertible items (PDFs, archives, folders, standalone images).
     */
    public static List<Path> findImportableItems() {
        Path importDir = BookStorage.getImportDir();
        List<Path> items = new ArrayList<>();
        try (Stream<Path> stream = Files.list(importDir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith(".")) return;
                if (Files.isDirectory(p) || isSupportedPdf(name) || isSupportedArchive(name)
                        || isSupportedImage(name) || isSupportedVideo(name)) {
                    items.add(p);
                }
            });
        } catch (IOException e) {
            MangaBookMod.LOGGER.warn("Failed to scan import folder", e);
        }
        items.sort((a, b) -> NaturalOrderComparator.INSTANCE.compare(
                a.getFileName().toString(), b.getFileName().toString()));
        return items;
    }

    private static List<ImageSource> collectImageSources(Path sourcePath) throws IOException {
        List<ImageSource> sources = new ArrayList<>();

        if (Files.isDirectory(sourcePath)) {
            List<Path> imagePaths = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(sourcePath)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> !isHiddenOrMacMeta(sourcePath.relativize(p).toString()))
                        .filter(p -> isSupportedImage(p.getFileName().toString()))
                        .forEach(imagePaths::add);
            }
            imagePaths.sort((a, b) -> NaturalOrderComparator.INSTANCE.compare(
                    sourcePath.relativize(a).toString(),
                    sourcePath.relativize(b).toString()
            ));
            for (Path p : imagePaths) {
                sources.add(new FileImageSource(p, sourcePath.relativize(p).toString()));
            }
        } else if (isSupportedArchive(sourcePath.getFileName().toString())) {
            List<String> entryNames = new ArrayList<>();
            try (ZipFile zip = new ZipFile(sourcePath.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    if (isHiddenOrMacMeta(name)) continue;
                    if (isSupportedImage(name)) {
                        entryNames.add(name);
                    }
                }
            }
            entryNames.sort(NaturalOrderComparator.INSTANCE);
            for (String entryName : entryNames) {
                sources.add(new ZipImageSource(sourcePath, entryName));
            }
        } else if (isSupportedImage(sourcePath.getFileName().toString())) {
            sources.add(new FileImageSource(sourcePath, sourcePath.getFileName().toString()));
        } else {
            throw new IOException("Unsupported file type: " + sourcePath.getFileName()
                    + " (expected a .pdf, .cbz, .zip, folder, or PNG/JPG/GIF/BMP image)");
        }

        return sources;
    }

    private static boolean isHiddenOrMacMeta(String pathStr) {
        String normalized = pathStr.replace('\\', '/');
        if (normalized.contains("__MACOSX/")) return true;
        String[] parts = normalized.split("/");
        for (String part : parts) {
            if (part.startsWith(".")) return true;
        }
        return false;
    }

    private static List<BufferedImage> processImageIntoPages(BufferedImage input, ConversionOptions options) {
        BufferedImage rgb = ensureArgb(input);
        if (options.trimMargins()) {
            rgb = trimSolidMargins(rgb);
        }

        int w = rgb.getWidth();
        int h = rgb.getHeight();
        List<BufferedImage> pages = new ArrayList<>();

        if (options.autoSplitTallStrips() && (double) h / w >= TALL_STRIP_ASPECT_THRESHOLD) {
            pages.addAll(splitTallStrip(rgb));
            return pages;
        }

        if (options.autoSplitDoubleSpreads() && (double) w / h >= DOUBLE_SPREAD_RATIO_THRESHOLD) {
            int mid = w / 2;
            BufferedImage leftHalf = copySubimage(rgb, 0, 0, mid, h);
            BufferedImage rightHalf = copySubimage(rgb, mid, 0, w - mid, h);
            if (options.rightToLeft()) {
                pages.add(rightHalf);
                pages.add(leftHalf);
            } else {
                pages.add(leftHalf);
                pages.add(rightHalf);
            }
            return pages;
        }

        pages.add(rgb);
        return pages;
    }

    private static List<BufferedImage> splitTallStrip(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        int idealPageHeight = Math.max(200, (int) Math.round(w * TARGET_PAGE_ASPECT));
        int searchRadius = Math.max(20, (int) (idealPageHeight * 0.18));

        List<BufferedImage> slices = new ArrayList<>();
        int y = 0;
        while (y < h) {
            int remaining = h - y;
            if (remaining <= idealPageHeight * 1.25) {
                slices.add(copySubimage(img, 0, y, w, remaining));
                break;
            }
            int targetCut = y + idealPageHeight;
            int minY = Math.max(y + idealPageHeight / 2, targetCut - searchRadius);
            int maxY = Math.min(h - 60, targetCut + searchRadius);

            int bestCut = targetCut;
            double bestScore = Double.MAX_VALUE;
            for (int candidate = minY; candidate <= maxY; candidate += 2) {
                double variance = rowVariance(img, candidate);
                double distPenalty = Math.abs(candidate - targetCut) * 0.02;
                double score = variance + distPenalty;
                if (score < bestScore) {
                    bestScore = score;
                    bestCut = candidate;
                }
            }

            int sliceH = bestCut - y;
            if (sliceH > 0) {
                slices.add(copySubimage(img, 0, y, w, sliceH));
            }
            y = bestCut;
        }
        return slices;
    }

    private static double rowVariance(BufferedImage img, int y) {
        int w = img.getWidth();
        int step = Math.max(1, w / 96);
        double sum = 0;
        double sumSq = 0;
        int count = 0;
        for (int x = 0; x < w; x += step) {
            int rgb = img.getRGB(x, y);
            int r = (rgb >> 16) & 0xFF;
            int g = (rgb >> 8) & 0xFF;
            int b = rgb & 0xFF;
            double lum = 0.299 * r + 0.587 * g + 0.114 * b;
            sum += lum;
            sumSq += lum * lum;
            count++;
        }
        if (count == 0) return 0;
        double mean = sum / count;
        return Math.max(0.0, (sumSq / count) - (mean * mean));
    }

    private static BufferedImage trimSolidMargins(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        if (w < 32 || h < 32) return img;

        int bgColor = img.getRGB(0, 0);
        int top = 0;
        int bottom = h - 1;
        int left = 0;
        int right = w - 1;

        while (top < h / 4 && isUniformRow(img, top, bgColor)) top++;
        while (bottom > h * 3 / 4 && isUniformRow(img, bottom, bgColor)) bottom--;
        while (left < w / 4 && isUniformCol(img, left, top, bottom, bgColor)) left++;
        while (right > w * 3 / 4 && isUniformCol(img, right, top, bottom, bgColor)) right--;

        int pad = 4;
        top = Math.max(0, top - pad);
        left = Math.max(0, left - pad);
        bottom = Math.min(h - 1, bottom + pad);
        right = Math.min(w - 1, right + pad);

        int newW = right - left + 1;
        int newH = bottom - top + 1;
        if (newW < w / 2 || newH < h / 2 || (newW == w && newH == h)) {
            return img;
        }
        return copySubimage(img, left, top, newW, newH);
    }

    private static boolean isUniformRow(BufferedImage img, int y, int bg) {
        int w = img.getWidth();
        int step = Math.max(1, w / 64);
        for (int x = 0; x < w; x += step) {
            if (!colorClose(img.getRGB(x, y), bg)) return false;
        }
        return true;
    }

    private static boolean isUniformCol(BufferedImage img, int x, int top, int bottom, int bg) {
        int step = Math.max(1, (bottom - top) / 64);
        for (int y = top; y <= bottom; y += step) {
            if (!colorClose(img.getRGB(x, y), bg)) return false;
        }
        return true;
    }

    private static boolean colorClose(int c1, int c2) {
        int dr = Math.abs(((c1 >> 16) & 0xFF) - ((c2 >> 16) & 0xFF));
        int dg = Math.abs(((c1 >> 8) & 0xFF) - ((c2 >> 8) & 0xFF));
        int db = Math.abs((c1 & 0xFF) - (c2 & 0xFF));
        return dr + dg + db < 28;
    }

    /**
     * Smart PDF margin trimmer: removes excessive empty white margins (often 30-40% of A4 book PDFs)
     * while keeping a clean ~3% reading border so text appears much larger and clearer on screen.
     */
    private static BufferedImage trimPdfWhitespace(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        if (w < 120 || h < 120) return img;

        // Only trim light/white-paper PDF pages
        int corner = img.getRGB(4, 4);
        int cr = (corner >> 16) & 0xFF;
        int cg = (corner >> 8) & 0xFF;
        int cb = corner & 0xFF;
        if (cr < 230 || cg < 230 || cb < 230) {
            return img;
        }

        int minX = w, minY = h, maxX = -1, maxY = -1;
        // Scan with step=2 for speed (at 2400px, 2px stride still catches every single text glyph!)
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r < 242 || g < 242 || b < 242) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }

        // Blank page or tiny sparse title-only page -> don't over-zoom
        if (maxX <= minX || maxY <= minY) return img;
        int contentW = maxX - minX;
        int contentH = maxY - minY;
        if (contentW < w * 0.30 || contentH < h * 0.25) {
            return img;
        }

        int padX = Math.max(24, w / 28);
        int padY = Math.max(28, h / 28);
        int cropX0 = Math.max(0, minX - padX);
        int cropY0 = Math.max(0, minY - padY);
        int cropX1 = Math.min(w - 1, maxX + padX);
        int cropY1 = Math.min(h - 1, maxY + padY);

        int newW = cropX1 - cropX0 + 1;
        int newH = cropY1 - cropY0 + 1;
        // Only crop if we actually save noticeable wasted space
        if (newW >= w * 0.94 && newH >= h * 0.94) {
            return img;
        }
        return copySubimage(img, cropX0, cropY0, newW, newH);
    }

    private static BufferedImage scaleIfNeeded(BufferedImage src, int maxHeight) {
        int maxH = Math.max(256, Math.min(2800, maxHeight));
        int maxW = maxH;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxW && h <= maxH) {
            return src;
        }
        double scale = Math.min((double) maxW / w, (double) maxH / h);
        int newW = Math.max(1, (int) Math.round(w * scale));
        int newH = Math.max(1, (int) Math.round(h * scale));

        BufferedImage out = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(src, 0, 0, newW, newH, null);
        g.dispose();
        return out;
    }

    private static BufferedImage ensureArgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_ARGB) {
            return src;
        }
        BufferedImage copy = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = copy.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, src.getWidth(), src.getHeight());
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return copy;
    }

    private static BufferedImage copySubimage(BufferedImage src, int x, int y, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, w, h, x, y, x + w, y + h, null);
        g.dispose();
        return out;
    }

    private interface ImageSource {
        String displayName();
        BufferedImage load() throws IOException;
    }

    private record FileImageSource(Path path, String displayName) implements ImageSource {
        @Override
        public BufferedImage load() throws IOException {
            return ImageIO.read(path.toFile());
        }
    }

    private record ZipImageSource(Path archivePath, String entryName) implements ImageSource {
        @Override
        public String displayName() {
            int slash = entryName.lastIndexOf('/');
            return slash >= 0 ? entryName.substring(slash + 1) : entryName;
        }

        @Override
        public BufferedImage load() throws IOException {
            try (ZipFile zip = new ZipFile(archivePath.toFile())) {
                ZipEntry entry = zip.getEntry(entryName);
                if (entry == null) return null;
                try (InputStream is = zip.getInputStream(entry)) {
                    byte[] bytes = is.readAllBytes();
                    return ImageIO.read(new ByteArrayInputStream(bytes));
                }
            }
        }
    }
}
