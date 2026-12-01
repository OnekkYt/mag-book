package com.mangabook.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public final class PaperMangaBookItem {
    public static final String DOWNLOAD_URL = "https://github.com/OnekkYt/mag-book";

    private final NamespacedKey keyBlank;
    private final NamespacedKey keyBlankLegacy;
    private final NamespacedKey keyFormatVersion;
    private final NamespacedKey keyBookId;
    private final NamespacedKey keyTitle;
    private final NamespacedKey keyAuthor;
    private final NamespacedKey keyPageCount;
    private final NamespacedKey keyRtl;
    private final NamespacedKey keySpread;
    private final NamespacedKey keyCurrentPage;
    private final NamespacedKey keyContentType;
    private final NamespacedKey keyCodeLanguage;

    public PaperMangaBookItem(Plugin plugin) {
        this.keyBlank = new NamespacedKey(plugin, "blank_v2");
        this.keyBlankLegacy = new NamespacedKey(plugin, "blank");
        this.keyFormatVersion = new NamespacedKey(plugin, "format_version");
        this.keyBookId = new NamespacedKey(plugin, "book_id");
        this.keyTitle = new NamespacedKey(plugin, "title");
        this.keyAuthor = new NamespacedKey(plugin, "author");
        this.keyPageCount = new NamespacedKey(plugin, "page_count");
        this.keyRtl = new NamespacedKey(plugin, "rtl");
        this.keySpread = new NamespacedKey(plugin, "spread");
        this.keyCurrentPage = new NamespacedKey(plugin, "current_page");
        this.keyContentType = new NamespacedKey(plugin, "content_type");
        this.keyCodeLanguage = new NamespacedKey(plugin, "code_language");
    }

    public ItemStack createBlankMangaBook() {
        ItemStack stack = new ItemStack(Material.BOOK, 1);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text("Blank Mag Book", NamedTextColor.GOLD)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                    Component.text("Right-click or press M to bind MP4, PDF, Manga or Code", NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false),
                    Component.text("Consumed in Survival when binding a book", NamedTextColor.YELLOW)
                            .decoration(TextDecoration.ITALIC, false),
                    Component.text("Combine with a Mag Book v2 to clone copies", NamedTextColor.DARK_GRAY)
                            .decoration(TextDecoration.ITALIC, false)
            ));
            meta.getPersistentDataContainer().set(keyBlank, PersistentDataType.BYTE, (byte) 1);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public boolean isBlankMangaBook(ItemStack stack) {
        if (stack == null || stack.getType() != Material.BOOK || !stack.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return false;
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.has(keyBlank, PersistentDataType.BYTE) || pdc.has(keyBlankLegacy, PersistentDataType.BYTE);
    }

    public boolean isBindMaterial(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return isBlankMangaBook(stack) || stack.getType() == Material.WRITABLE_BOOK;
    }

    public ItemStack createBoundMangaBook(ProtocolCodec.BookRecord data, List<Component> initialPages) {
        ItemStack stack = new ItemStack(Material.WRITTEN_BOOK, 1);
        BookMeta meta = (BookMeta) stack.getItemMeta();
        if (meta != null) {
            String safeTitle = data.title() == null || data.title().isBlank() ? "Mag Book" : data.title().trim();
            String bookMetaTitle = safeTitle.length() > 32 ? safeTitle.substring(0, 32) : safeTitle;
            String safeAuthor = data.author() == null || data.author().isBlank() ? "Mag Book" : data.author().trim();

            meta.setTitle(bookMetaTitle);
            meta.setAuthor(safeAuthor);
            meta.setGeneration(BookMeta.Generation.ORIGINAL);

            NamedTextColor nameColor = data.isVideo() ? NamedTextColor.LIGHT_PURPLE
                    : (data.isCode() ? NamedTextColor.GREEN : NamedTextColor.AQUA);
            meta.displayName(Component.text(safeTitle, nameColor)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(buildLore(data));

            if (initialPages != null && !initialPages.isEmpty()) {
                meta.pages(initialPages);
            } else {
                meta.pages(List.of(buildDefaultCoverPage(data, safeTitle, safeAuthor)));
            }

            writePdc(meta.getPersistentDataContainer(), data);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public Component buildDefaultCoverPage(ProtocolCodec.BookRecord data, String safeTitle, String safeAuthor) {
        String typeLine;
        if (data.isVideo()) {
            typeLine = "Type: MP4 Video\n";
        } else if (data.isCode()) {
            String lang = (data.codeLanguage() == null || data.codeLanguage().isBlank())
                    ? "CODE" : data.codeLanguage().toUpperCase(Locale.ROOT);
            typeLine = "Code: " + lang + "\n";
        } else {
            typeLine = "Pages: " + data.pageCount() + " (" + (data.rightToLeft() ? "RTL" : "LTR") + ")\n";
        }

        return Component.text("[Mag Book v2]\n", NamedTextColor.DARK_BLUE, TextDecoration.BOLD)
                .append(Component.text(safeTitle + "\n", NamedTextColor.BLACK))
                .append(Component.text("by " + safeAuthor + "\n", NamedTextColor.DARK_GRAY))
                .append(Component.text(typeLine + "\n", NamedTextColor.DARK_AQUA))
                .append(Component.text("Download Mag Book:\n", NamedTextColor.DARK_GRAY))
                .append(Component.text(DOWNLOAD_URL + "\n\n", NamedTextColor.BLUE, TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.openUrl(DOWNLOAD_URL)))
                .append(Component.text("ID: " + data.bookId(), NamedTextColor.GRAY));
    }

    /**
     * Reads both Mag Book v2 and legacy v1 Paper books seamlessly.
     */
    public Optional<ProtocolCodec.BookRecord> readBoundMangaBook(ItemStack stack) {
        if (stack == null || stack.getType() != Material.WRITTEN_BOOK || !stack.hasItemMeta()) {
            return Optional.empty();
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return Optional.empty();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();

        int formatVersion = pdc.getOrDefault(keyFormatVersion, PersistentDataType.INTEGER, 1);
        if (formatVersion < 1 || formatVersion > ProtocolCodec.FORMAT_VERSION) {
            return Optional.empty();
        }

        String bookId = pdc.get(keyBookId, PersistentDataType.STRING);
        Integer pageCount = pdc.get(keyPageCount, PersistentDataType.INTEGER);
        if (bookId == null || bookId.isBlank() || pageCount == null || pageCount <= 0) {
            return Optional.empty();
        }
        String title = pdc.getOrDefault(keyTitle, PersistentDataType.STRING, bookId);
        String author = pdc.getOrDefault(keyAuthor, PersistentDataType.STRING, "Unknown");
        boolean rtl = pdc.getOrDefault(keyRtl, PersistentDataType.BYTE, (byte) 1) != 0;
        boolean spread = pdc.getOrDefault(keySpread, PersistentDataType.BYTE, (byte) 1) != 0;
        int currentPage = pdc.getOrDefault(keyCurrentPage, PersistentDataType.INTEGER, 0);
        String contentType = pdc.getOrDefault(keyContentType, PersistentDataType.STRING, ProtocolCodec.TYPE_PAGES);
        String codeLang = pdc.getOrDefault(keyCodeLanguage, PersistentDataType.STRING, "");
        return Optional.of(new ProtocolCodec.BookRecord(
                ProtocolCodec.FORMAT_VERSION, bookId, title, author, pageCount, rtl, spread, currentPage, contentType, codeLang
        ));
    }

    public boolean updateReadingState(ItemStack stack, String bookId, int currentPage, boolean rtl, boolean spread) {
        Optional<ProtocolCodec.BookRecord> existingOpt = readBoundMangaBook(stack);
        if (existingOpt.isEmpty()) return false;
        ProtocolCodec.BookRecord existing = existingOpt.get();
        if (!existing.bookId().equals(bookId)) return false;

        ProtocolCodec.BookRecord updated = existing.withReadingState(currentPage, rtl, spread);
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return false;

        writePdc(meta.getPersistentDataContainer(), updated);
        meta.lore(buildLore(updated));
        stack.setItemMeta(meta);
        return true;
    }

    private void writePdc(PersistentDataContainer pdc, ProtocolCodec.BookRecord data) {
        pdc.set(keyFormatVersion, PersistentDataType.INTEGER, ProtocolCodec.FORMAT_VERSION);
        pdc.set(keyBookId, PersistentDataType.STRING, data.bookId());
        pdc.set(keyTitle, PersistentDataType.STRING, data.title());
        pdc.set(keyAuthor, PersistentDataType.STRING, data.author());
        pdc.set(keyPageCount, PersistentDataType.INTEGER, data.pageCount());
        pdc.set(keyRtl, PersistentDataType.BYTE, (byte) (data.rightToLeft() ? 1 : 0));
        pdc.set(keySpread, PersistentDataType.BYTE, (byte) (data.twoPageSpread() ? 1 : 0));
        pdc.set(keyCurrentPage, PersistentDataType.INTEGER, data.currentPage());
        pdc.set(keyContentType, PersistentDataType.STRING,
                data.contentType() == null ? ProtocolCodec.TYPE_PAGES : data.contentType());
        pdc.set(keyCodeLanguage, PersistentDataType.STRING,
                data.codeLanguage() == null ? "" : data.codeLanguage());
    }

    private List<Component> buildLore(ProtocolCodec.BookRecord data) {
        List<Component> lore = new ArrayList<>();
        if (data.author() != null && !data.author().isBlank()) {
            lore.add(Component.text("by " + data.author(), NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false));
        }
        if (data.isVideo()) {
            lore.add(Component.text("MP4 Media Book (v2)", NamedTextColor.LIGHT_PURPLE)
                    .decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("Right-click to play video", NamedTextColor.DARK_GRAY)
                    .decoration(TextDecoration.ITALIC, false));
        } else if (data.isCode()) {
            String lang = (data.codeLanguage() == null || data.codeLanguage().isBlank())
                    ? "CODE" : data.codeLanguage().toUpperCase(Locale.ROOT);
            lore.add(Component.text("Code Book (" + lang + ") • v2", NamedTextColor.GREEN)
                    .decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("Readable with or without Mag Book mod!", NamedTextColor.DARK_GRAY)
                    .decoration(TextDecoration.ITALIC, false));
        } else {
            String dir = data.rightToLeft() ? "Manga (RTL)" : "Comic (LTR)";
            lore.add(Component.text(data.pageCount() + " pages • " + dir + " • v2", NamedTextColor.AQUA)
                    .decoration(TextDecoration.ITALIC, false));
            if (data.currentPage() > 0) {
                lore.add(Component.text("Bookmark: Page " + (data.currentPage() + 1) + " / " + data.pageCount(), NamedTextColor.YELLOW)
                        .decoration(TextDecoration.ITALIC, false));
            }
            lore.add(Component.text("Right-click to read (HD)", NamedTextColor.DARK_GRAY)
                    .decoration(TextDecoration.ITALIC, false));
        }
        return lore;
    }
}
