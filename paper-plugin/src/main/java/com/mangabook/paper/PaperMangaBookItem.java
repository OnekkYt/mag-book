package com.mangabook.paper;

import net.kyori.adventure.text.Component;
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
import java.util.Optional;

public final class PaperMangaBookItem {
    private final NamespacedKey keyBlank;
    private final NamespacedKey keyBookId;
    private final NamespacedKey keyTitle;
    private final NamespacedKey keyAuthor;
    private final NamespacedKey keyPageCount;
    private final NamespacedKey keyRtl;
    private final NamespacedKey keySpread;
    private final NamespacedKey keyCurrentPage;

    public PaperMangaBookItem(Plugin plugin) {
        this.keyBlank = new NamespacedKey(plugin, "blank");
        this.keyBookId = new NamespacedKey(plugin, "book_id");
        this.keyTitle = new NamespacedKey(plugin, "title");
        this.keyAuthor = new NamespacedKey(plugin, "author");
        this.keyPageCount = new NamespacedKey(plugin, "page_count");
        this.keyRtl = new NamespacedKey(plugin, "rtl");
        this.keySpread = new NamespacedKey(plugin, "spread");
        this.keyCurrentPage = new NamespacedKey(plugin, "current_page");
    }

    public ItemStack createBlankMangaBook() {
        ItemStack stack = new ItemStack(Material.BOOK, 1);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text("Blank Mag Book", NamedTextColor.GOLD)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                    Component.text("Right-click or press M to bind PDFs, manga or images", NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false),
                    Component.text("Consumed in Survival when binding a book", NamedTextColor.YELLOW)
                            .decoration(TextDecoration.ITALIC, false),
                    Component.text("Combine with a Mag Book to clone copies", NamedTextColor.DARK_GRAY)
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
        return meta != null && meta.getPersistentDataContainer().has(keyBlank, PersistentDataType.BYTE);
    }

    public boolean isBindMaterial(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return isBlankMangaBook(stack) || stack.getType() == Material.WRITABLE_BOOK;
    }

    public ItemStack createBoundMangaBook(ProtocolCodec.BookRecord data) {
        ItemStack stack = new ItemStack(Material.WRITTEN_BOOK, 1);
        BookMeta meta = (BookMeta) stack.getItemMeta();
        if (meta != null) {
            String safeTitle = data.title() == null || data.title().isBlank() ? "Manga Book" : data.title().trim();
            String bookMetaTitle = safeTitle.length() > 32 ? safeTitle.substring(0, 32) : safeTitle;
            String safeAuthor = data.author() == null || data.author().isBlank() ? "MangaBook" : data.author().trim();

            meta.setTitle(bookMetaTitle);
            meta.setAuthor(safeAuthor);
            meta.setGeneration(BookMeta.Generation.ORIGINAL);

            meta.displayName(Component.text(safeTitle, NamedTextColor.AQUA)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(buildLore(data));

            // Clean fallback cover page for vanilla players without the Fabric mod
            Component cover = Component.text("[Mag Book]\n", NamedTextColor.DARK_BLUE)
                    .append(Component.text(safeTitle + "\n", NamedTextColor.BLACK))
                    .append(Component.text("by " + safeAuthor + "\n", NamedTextColor.DARK_GRAY))
                    .append(Component.text("Pages: " + data.pageCount() + " (" + (data.rightToLeft() ? "RTL" : "LTR") + ")\n\n", NamedTextColor.DARK_AQUA))
                    .append(Component.text("Install the Mag Book Fabric mod to read full HD pages right inside Minecraft!\n\n", NamedTextColor.DARK_GRAY))
                    .append(Component.text("ID: " + data.bookId(), NamedTextColor.GRAY));
            meta.pages(List.of(cover));

            writePdc(meta.getPersistentDataContainer(), data);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public Optional<ProtocolCodec.BookRecord> readBoundMangaBook(ItemStack stack) {
        if (stack == null || stack.getType() != Material.WRITTEN_BOOK || !stack.hasItemMeta()) {
            return Optional.empty();
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return Optional.empty();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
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
        return Optional.of(new ProtocolCodec.BookRecord(bookId, title, author, pageCount, rtl, spread, currentPage));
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
        pdc.set(keyBookId, PersistentDataType.STRING, data.bookId());
        pdc.set(keyTitle, PersistentDataType.STRING, data.title());
        pdc.set(keyAuthor, PersistentDataType.STRING, data.author());
        pdc.set(keyPageCount, PersistentDataType.INTEGER, data.pageCount());
        pdc.set(keyRtl, PersistentDataType.BYTE, (byte) (data.rightToLeft() ? 1 : 0));
        pdc.set(keySpread, PersistentDataType.BYTE, (byte) (data.twoPageSpread() ? 1 : 0));
        pdc.set(keyCurrentPage, PersistentDataType.INTEGER, data.currentPage());
    }

    private List<Component> buildLore(ProtocolCodec.BookRecord data) {
        List<Component> lore = new ArrayList<>();
        if (data.author() != null && !data.author().isBlank()) {
            lore.add(Component.text("by " + data.author(), NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false));
        }
        String dir = data.rightToLeft() ? "Manga (RTL)" : "Comic (LTR)";
        lore.add(Component.text(data.pageCount() + " pages • " + dir, NamedTextColor.AQUA)
                .decoration(TextDecoration.ITALIC, false));
        if (data.currentPage() > 0) {
            lore.add(Component.text("Bookmark: Page " + (data.currentPage() + 1) + " / " + data.pageCount(), NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false));
        }
        lore.add(Component.text("Right-click to read (HD)", NamedTextColor.DARK_GRAY)
                .decoration(TextDecoration.ITALIC, false));
        return lore;
    }
}
