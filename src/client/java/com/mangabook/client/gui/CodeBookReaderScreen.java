package com.mangabook.client.gui;

import com.mangabook.client.CloudBackendClient;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.CodeSyntaxHighlighter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Dark IDE-style syntax-highlighted reader for Mag Book v2 Code Books (PHP, Java, Python, etc.).
 * Modded players get line numbers, syntax colors, Copy Code, and Edit Copy;
 * Vanilla players without the mod still read the entire code cleanly in the vanilla Written Book!
 */
public class CodeBookReaderScreen extends Screen {
    private static final int HEADER_HEIGHT = 28;
    private static final int FOOTER_HEIGHT = 34;
    private static final int LINE_HEIGHT = 11;

    private final MangaBookData bookData;
    private final ItemStack vanillaBookStack;

    private volatile boolean loading = false;
    private volatile String language;
    private volatile String rawCode = "";
    private volatile List<String> lines = List.of();
    private volatile String statusBanner = "";

    private int scrollLine = 0;

    public CodeBookReaderScreen(MangaBookData bookData) {
        this(bookData, ItemStack.EMPTY);
    }

    public CodeBookReaderScreen(MangaBookData bookData, ItemStack vanillaBookStack) {
        super(Component.literal(bookData.title()));
        this.bookData = bookData;
        this.vanillaBookStack = vanillaBookStack == null ? ItemStack.EMPTY : vanillaBookStack;
        this.language = (bookData.codeLanguage() == null || bookData.codeLanguage().isBlank())
                ? "php" : bookData.codeLanguage().toLowerCase(Locale.ROOT);
        loadCodeContent();
    }

    private void loadCodeContent() {
        Optional<BookStorage.CodeDocument> local = BookStorage.loadCode(bookData.bookId());
        if (local.isPresent()) {
            applyCode(local.get().language(), local.get().code());
            return;
        }
        // Fallback: try fetching from Cloud Backend; also parse vanilla pages as immediate fallback
        String fallbackFromVanilla = extractCodeFromVanillaBook(vanillaBookStack);
        if (!fallbackFromVanilla.isBlank()) {
            applyCode(this.language, fallbackFromVanilla);
        }
        if (CloudBackendClient.isEnabled()) {
            loading = true;
            CloudBackendClient.fetchCodeAsync(bookData.bookId(), opt -> Minecraft.getInstance().execute(() -> {
                loading = false;
                if (opt.isPresent()) {
                    applyCode(opt.get().language(), opt.get().code());
                } else if (rawCode.isBlank()) {
                    statusBanner = "Code not found on cloud yet — click Vanilla to read book pages.";
                }
            }));
        }
    }

    private void applyCode(String lang, String code) {
        if (lang != null && !lang.isBlank()) {
            this.language = lang.toLowerCase(Locale.ROOT);
        }
        this.rawCode = code == null ? "" : code;
        String norm = this.rawCode.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ");
        String[] split = norm.split("\n", -1);
        List<String> list = new ArrayList<>(split.length);
        for (String s : split) list.add(s);
        this.lines = list;
        this.scrollLine = 0;
    }

    private static String extractCodeFromVanillaBook(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "";
        var content = stack.get(net.minecraft.core.component.DataComponents.WRITTEN_BOOK_CONTENT);
        if (content == null || content.pages().size() <= 1) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < content.pages().size(); i++) {
            if (i > 1) sb.append('\n');
            sb.append(content.pages().get(i).raw().getString());
        }
        return sb.toString();
    }

    @Override
    protected void init() {
        super.init();
        int footerY = this.height - FOOTER_HEIGHT + 7;

        int x = 10;
        this.addRenderableWidget(Button.builder(Component.literal("Copy Code"), b -> {
            if (!rawCode.isEmpty()) {
                this.minecraft.keyboardHandler.setClipboard(rawCode);
                this.statusBanner = "Copied " + rawCode.length() + " chars (" + lines.size() + " lines) to clipboard!";
            }
        }).bounds(x, footerY, 76, 20).build());
        x += 80;

        this.addRenderableWidget(Button.builder(Component.literal("Edit Copy"), b -> {
            this.minecraft.gui.setScreen(new MangaCreatorScreen(bookData.title(), language, rawCode));
        }).bounds(x, footerY, 72, 20).build());
        x += 76;

        if (!vanillaBookStack.isEmpty()) {
            this.addRenderableWidget(Button.builder(Component.literal("Vanilla"), b -> {
                BookViewScreen.BookAccess access = BookViewScreen.BookAccess.fromItem(vanillaBookStack);
                this.minecraft.gui.setScreen(new BookViewScreen(access));
            }).bounds(x, footerY, 56, 20).build());
        }

        this.addRenderableWidget(Button.builder(Component.literal("Close"), b -> this.onClose())
                .bounds(this.width - 60, footerY, 50, 20).build());
    }

    private int visibleLineCount() {
        int areaH = Math.max(40, (this.height - FOOTER_HEIGHT - 12) - (HEADER_HEIGHT + 12));
        return Math.max(1, areaH / LINE_HEIGHT);
    }

    private void clampScroll() {
        int maxScroll = Math.max(0, lines.size() - visibleLineCount());
        if (scrollLine < 0) scrollLine = 0;
        if (scrollLine > maxScroll) scrollLine = maxScroll;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xF00D1117);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        this.extractBackground(graphics, mouseX, mouseY, partialTick);

        // Header bar
        graphics.fill(0, 0, this.width, HEADER_HEIGHT, 0xFF161B22);
        graphics.fill(0, HEADER_HEIGHT - 1, this.width, HEADER_HEIGHT, 0xFF30363D);

        String langTag = "[" + language.toUpperCase(Locale.ROOT) + "] ";
        String titleLine = langTag + bookData.title();
        if (bookData.author() != null && !bookData.author().isBlank()) {
            titleLine += "  —  " + bookData.author();
        }
        graphics.centeredText(this.font, titleLine, this.width / 2, 10, 0xFFF0F6FC);

        // Code viewport box
        int padX = Math.max(16, (this.width - 560) / 2);
        int boxX0 = padX;
        int boxY0 = HEADER_HEIGHT + 8;
        int boxX1 = this.width - padX;
        int boxY1 = this.height - FOOTER_HEIGHT - 8;

        graphics.fill(boxX0 - 1, boxY0 - 1, boxX1 + 1, boxY1 + 1, 0xFF30363D);
        graphics.fill(boxX0, boxY0, boxX1, boxY1, 0xFF0D1117);

        int gutterW = 34;
        graphics.fill(boxX0, boxY0, boxX0 + gutterW, boxY1, 0xFF131820);
        graphics.fill(boxX0 + gutterW, boxY0, boxX0 + gutterW + 1, boxY1, 0xFF21262D);

        if (loading && lines.isEmpty()) {
            graphics.centeredText(this.font, "Loading code from Mag Book v2 cloud...", (boxX0 + boxX1) / 2, (boxY0 + boxY1) / 2 - 4, 0xFF8B949E);
        } else {
            clampScroll();
            int vis = visibleLineCount();
            int maxCodeX = boxX1 - 8;
            int y = boxY0 + 6;
            for (int i = scrollLine; i < Math.min(lines.size(), scrollLine + vis); i++) {
                String numStr = String.valueOf(i + 1);
                int numW = this.font.width(numStr);
                graphics.text(this.font, numStr, boxX0 + gutterW - numW - 5, y, 0xFF6E7681);

                String lineText = lines.get(i);
                List<CodeSyntaxHighlighter.Token> tokens = CodeSyntaxHighlighter.tokenizeLine(lineText, language);
                int cx = boxX0 + gutterW + 8;
                for (CodeSyntaxHighlighter.Token tok : tokens) {
                    if (cx >= maxCodeX) break;
                    String drawText = tok.text();
                    int tw = this.font.width(drawText);
                    if (cx + tw > maxCodeX) {
                        drawText = clipToWidth(drawText, maxCodeX - cx);
                        tw = this.font.width(drawText);
                    }
                    if (!drawText.isEmpty()) {
                        graphics.text(this.font, drawText, cx, y, tok.darkColor());
                        cx += tw;
                    }
                }
                y += LINE_HEIGHT;
            }

            // Scrollbar indicator
            if (lines.size() > vis) {
                int trackH = (boxY1 - boxY0) - 8;
                int thumbH = Math.max(18, trackH * vis / Math.max(1, lines.size()));
                int maxScroll = Math.max(1, lines.size() - vis);
                int thumbY = boxY0 + 4 + (trackH - thumbH) * scrollLine / maxScroll;
                graphics.fill(boxX1 - 5, boxY0 + 4, boxX1 - 2, boxY1 - 4, 0xFF1C2128);
                graphics.fill(boxX1 - 5, thumbY, boxX1 - 2, thumbY + thumbH, 0xFF58A6FF);
            }
        }

        // Footer bar
        int footerTop = this.height - FOOTER_HEIGHT;
        graphics.fill(0, footerTop, this.width, this.height, 0xFF161B22);
        graphics.fill(0, footerTop, this.width, footerTop + 1, 0xFF30363D);

        String info = !statusBanner.isEmpty()
                ? statusBanner
                : ("Lines " + (lines.isEmpty() ? 0 : (scrollLine + 1)) + "-" + Math.min(lines.size(), scrollLine + visibleLineCount())
                + " / " + lines.size() + "  •  Scroll or Up/Down");
        graphics.centeredText(this.font, info, this.width / 2 + 40, footerTop + 13, statusBanner.isEmpty() ? 0xFF8B949E : 0xFF7EE787);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private String clipToWidth(String text, int maxW) {
        if (maxW <= 4) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            sb.append(text.charAt(i));
            if (this.font.width(sb.toString()) > maxW) {
                sb.setLength(Math.max(0, sb.length() - 1));
                break;
            }
        }
        return sb.toString();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY < 0) scrollLine += 3;
        else if (scrollY > 0) scrollLine -= 3;
        clampScroll();
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == GLFW.GLFW_KEY_DOWN || key == GLFW.GLFW_KEY_S) {
            scrollLine += 1;
            clampScroll();
            return true;
        }
        if (key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_W) {
            scrollLine -= 1;
            clampScroll();
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_DOWN) {
            scrollLine += visibleLineCount();
            clampScroll();
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_UP) {
            scrollLine -= visibleLineCount();
            clampScroll();
            return true;
        }
        if (key == GLFW.GLFW_KEY_HOME) {
            scrollLine = 0;
            return true;
        }
        if (key == GLFW.GLFW_KEY_END) {
            scrollLine = Math.max(0, lines.size() - visibleLineCount());
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
