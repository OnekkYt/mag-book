package com.mangabook.client.gui;

import com.mangabook.client.PageTextureCache;
import com.mangabook.component.MangaBookData;
import com.mangabook.network.ModNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

/**
 * Full-resolution interactive Manga & Image Book Reader screen.
 * Supports two-page book spread & single-page layouts, RTL manga & LTR comic reading order,
 * zoom & pan, keyboard/mouse-wheel navigation, parchment/dark themes, and persistent bookmarks.
 */
public class MangaBookReaderScreen extends Screen {
    private static final int HEADER_HEIGHT = 28;
    private static final int FOOTER_HEIGHT = 36;

    private final MangaBookData bookData;
    private final ItemStack vanillaBookStack;
    private int currentPage;
    private boolean rightToLeft;
    private boolean twoPageSpread;
    private boolean darkTheme = false;

    private float zoom = 1.0f;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private boolean draggingPan = false;
    private double lastDragX = 0.0;
    private double lastDragY = 0.0;

    private Button prevButton;
    private Button nextButton;
    private Button firstButton;
    private Button lastButton;
    private Button spreadButton;
    private Button dirButton;
    private Button themeButton;
    private Button zoomOutButton;
    private Button zoomResetButton;
    private Button zoomInButton;

    private int viewX0, viewY0, viewX1, viewY1;

    public MangaBookReaderScreen(MangaBookData bookData) {
        this(bookData, ItemStack.EMPTY);
    }

    public MangaBookReaderScreen(MangaBookData bookData, ItemStack vanillaBookStack) {
        super(Component.literal(bookData.title()));
        this.bookData = bookData;
        this.vanillaBookStack = vanillaBookStack == null ? ItemStack.EMPTY : vanillaBookStack;
        this.rightToLeft = bookData.rightToLeft();
        this.twoPageSpread = bookData.twoPageSpread();
        this.currentPage = clampPage(bookData.currentPage());
    }

    @Override
    protected void init() {
        super.init();
        int footerY = this.height - FOOTER_HEIGHT + 8;
        int centerX = this.width / 2;

        // Navigation buttons (centered in footer)
        this.firstButton = this.addRenderableWidget(Button.builder(Component.literal("|<"), b -> goToFirst())
                .bounds(centerX - 132, footerY, 24, 20).build());
        this.prevButton = this.addRenderableWidget(Button.builder(Component.literal("<"), b -> turnLeft())
                .bounds(centerX - 104, footerY, 28, 20).build());
        this.nextButton = this.addRenderableWidget(Button.builder(Component.literal(">"), b -> turnRight())
                .bounds(centerX + 76, footerY, 28, 20).build());
        this.lastButton = this.addRenderableWidget(Button.builder(Component.literal(">|"), b -> goToLast())
                .bounds(centerX + 108, footerY, 24, 20).build());

        // Left side footer toggles
        this.spreadButton = this.addRenderableWidget(Button.builder(getSpreadLabel(), b -> {
            this.twoPageSpread = !this.twoPageSpread;
            this.currentPage = clampPage(this.currentPage);
            resetZoom();
            updateButtonStates();
        }).bounds(8, footerY, 56, 20).build());

        this.dirButton = this.addRenderableWidget(Button.builder(getDirLabel(), b -> {
            this.rightToLeft = !this.rightToLeft;
            updateButtonStates();
        }).bounds(68, footerY, 44, 20).build());

        this.themeButton = this.addRenderableWidget(Button.builder(getThemeLabel(), b -> {
            this.darkTheme = !this.darkTheme;
            updateButtonStates();
        }).bounds(116, footerY, 44, 20).build());

        if (!vanillaBookStack.isEmpty()) {
            this.addRenderableWidget(Button.builder(Component.literal("Vanilla"), b -> {
                BookViewScreen.BookAccess access = BookViewScreen.BookAccess.fromItem(vanillaBookStack);
                this.minecraft.gui.setScreen(new BookViewScreen(access));
            }).bounds(164, footerY, 48, 20).build());
        }

        // Right side footer zoom & close
        int closeX = this.width - 54;
        this.addRenderableWidget(Button.builder(Component.literal("Close"), b -> this.onClose())
                .bounds(closeX, footerY, 46, 20).build());

        this.zoomInButton = this.addRenderableWidget(Button.builder(Component.literal("+"), b -> adjustZoom(0.25f))
                .bounds(closeX - 24, footerY, 20, 20).build());
        this.zoomResetButton = this.addRenderableWidget(Button.builder(getZoomLabel(), b -> resetZoom())
                .bounds(closeX - 66, footerY, 40, 20).build());
        this.zoomOutButton = this.addRenderableWidget(Button.builder(Component.literal("-"), b -> adjustZoom(-0.25f))
                .bounds(closeX - 88, footerY, 20, 20).build());

        updateButtonStates();
        prefetchNearbyPages();
    }

    private Component getSpreadLabel() {
        return Component.literal(twoPageSpread ? "2-Page" : "1-Page");
    }

    private Component getDirLabel() {
        return Component.literal(rightToLeft ? "RTL" : "LTR");
    }

    private Component getThemeLabel() {
        return Component.literal(darkTheme ? "Dark" : "Book");
    }

    private Component getZoomLabel() {
        return Component.literal(Math.round(zoom * 100) + "%");
    }

    private void updateButtonStates() {
        if (spreadButton != null) spreadButton.setMessage(getSpreadLabel());
        if (dirButton != null) dirButton.setMessage(getDirLabel());
        if (themeButton != null) themeButton.setMessage(getThemeLabel());
        if (zoomResetButton != null) zoomResetButton.setMessage(getZoomLabel());

        boolean canForward = canStepForward();
        boolean canBack = canStepBack();
        if (rightToLeft) {
            if (prevButton != null) prevButton.active = canForward;
            if (nextButton != null) nextButton.active = canBack;
            if (firstButton != null) firstButton.active = canForward;
            if (lastButton != null) lastButton.active = canBack;
        } else {
            if (prevButton != null) prevButton.active = canBack;
            if (nextButton != null) nextButton.active = canForward;
            if (firstButton != null) firstButton.active = canBack;
            if (lastButton != null) lastButton.active = canForward;
        }
    }

    private int pageStep() {
        return twoPageSpread ? 2 : 1;
    }

    private int clampPage(int page) {
        if (bookData.pageCount() <= 0) return 0;
        int clamped = Math.max(0, Math.min(page, bookData.pageCount() - 1));
        if (twoPageSpread && clamped % 2 == 1) {
            clamped = Math.max(0, clamped - 1);
        }
        return clamped;
    }

    private boolean canStepForward() {
        return currentPage + pageStep() < bookData.pageCount();
    }

    private boolean canStepBack() {
        return currentPage > 0;
    }

    private void stepForward() {
        if (!canStepForward()) return;
        currentPage = clampPage(currentPage + pageStep());
        onPageChanged();
    }

    private void stepBack() {
        if (!canStepBack()) return;
        currentPage = clampPage(currentPage - pageStep());
        onPageChanged();
    }

    private void turnLeft() {
        if (rightToLeft) stepForward();
        else stepBack();
    }

    private void turnRight() {
        if (rightToLeft) stepBack();
        else stepForward();
    }

    private void goToFirst() {
        int target = rightToLeft ? clampPage(bookData.pageCount() - 1) : 0;
        if (target != currentPage) {
            currentPage = target;
            onPageChanged();
        }
    }

    private void goToLast() {
        int target = rightToLeft ? 0 : clampPage(bookData.pageCount() - 1);
        if (target != currentPage) {
            currentPage = target;
            onPageChanged();
        }
    }

    private void onPageChanged() {
        resetZoom();
        playPageTurnSound();
        updateButtonStates();
        prefetchNearbyPages();
    }

    private void playPageTurnSound() {
        this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BOOK_PAGE_TURN, 1.0F));
    }

    private void adjustZoom(float delta) {
        this.zoom = Math.max(1.0f, Math.min(5.0f, this.zoom + delta));
        if (this.zoom <= 1.01f) {
            this.zoom = 1.0f;
            this.panX = 0.0f;
            this.panY = 0.0f;
        }
        updateButtonStates();
    }

    private void resetZoom() {
        this.zoom = 1.0f;
        this.panX = 0.0f;
        this.panY = 0.0f;
        updateButtonStates();
    }

    private void prefetchNearbyPages() {
        int total = bookData.pageCount();
        for (int offset = -2; offset <= 4; offset++) {
            int idx = currentPage + offset;
            if (idx >= 0 && idx < total) {
                PageTextureCache.prefetch(bookData.bookId(), idx, total);
            }
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int bgColor = darkTheme ? 0xEE0D0E12 : 0xD81B1612;
        graphics.fill(0, 0, this.width, this.height, bgColor);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        this.extractBackground(graphics, mouseX, mouseY, partialTick);

        int barBg = darkTheme ? 0xE014161D : 0xE83B281B;
        int barBorder = darkTheme ? 0xFF2B3040 : 0xFF6B4C32;
        graphics.fill(0, 0, this.width, HEADER_HEIGHT, barBg);
        graphics.fill(0, HEADER_HEIGHT - 1, this.width, HEADER_HEIGHT, barBorder);

        String headerTitle = bookData.title();
        if (bookData.author() != null && !bookData.author().isBlank()) {
            headerTitle += "  —  " + bookData.author();
        }
        graphics.centeredText(this.font, headerTitle, this.width / 2, 10, 0xFFF5ECD7);

        String hint = rightToLeft ? "Manga RTL (← Next | → Prev)" : "Comic LTR (← Prev | → Next)";
        int hintW = this.font.width(hint);
        if (this.width > 420) {
            graphics.text(this.font, hint, this.width - hintW - 10, 10, 0xFFA8A095);
        }

        int footerTop = this.height - FOOTER_HEIGHT;
        graphics.fill(0, footerTop, this.width, this.height, barBg);
        graphics.fill(0, footerTop, this.width, footerTop + 1, barBorder);

        int marginX = 8;
        int marginY = 6;
        viewX0 = marginX;
        viewY0 = HEADER_HEIGHT + marginY;
        viewX1 = this.width - marginX;
        viewY1 = footerTop - marginY;

        int availW = Math.max(40, viewX1 - viewX0);
        int availH = Math.max(40, viewY1 - viewY0);

        if (twoPageSpread && bookData.pageCount() > 1) {
            renderTwoPageSpread(graphics, viewX0, viewY0, availW, availH);
        } else {
            renderSinglePage(graphics, viewX0, viewY0, availW, availH, currentPage);
        }

        String pageLabel = buildPageLabel();
        graphics.centeredText(this.font, pageLabel, this.width / 2, footerTop + 14, 0xFFF5ECD7);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private String buildPageLabel() {
        int total = bookData.pageCount();
        if (twoPageSpread && currentPage + 1 < total) {
            int p1 = currentPage + 1;
            int p2 = currentPage + 2;
            return rightToLeft
                    ? (p2 + " - " + p1 + " / " + total)
                    : (p1 + " - " + p2 + " / " + total);
        }
        return (currentPage + 1) + " / " + total;
    }

    private void renderSinglePage(GuiGraphicsExtractor graphics, int areaX, int areaY, int areaW, int areaH, int pageIdx) {
        PageTextureCache.LoadedPage page = PageTextureCache.getOrLoad(bookData.bookId(), pageIdx);
        double aspect = (page != null && page.height() > 0) ? (double) page.width() / page.height() : 0.707;

        int drawH = areaH - (darkTheme ? 4 : 16);
        int drawW = (int) Math.round(drawH * aspect);
        if (drawW > areaW - (darkTheme ? 4 : 20)) {
            drawW = areaW - (darkTheme ? 4 : 20);
            drawH = (int) Math.round(drawW / aspect);
        }
        drawW = Math.max(20, drawW);
        drawH = Math.max(20, drawH);

        int x0 = areaX + (areaW - drawW) / 2;
        int y0 = areaY + (areaH - drawH) / 2;
        int x1 = x0 + drawW;
        int y1 = y0 + drawH;

        drawBookFrame(graphics, x0, y0, x1, y1, false);
        drawPageContent(graphics, page, pageIdx, x0, y0, x1, y1);
    }

    private void renderTwoPageSpread(GuiGraphicsExtractor graphics, int areaX, int areaY, int areaW, int areaH) {
        int firstIdx = currentPage;
        int secondIdx = currentPage + 1 < bookData.pageCount() ? currentPage + 1 : -1;

        int leftPageIdx = rightToLeft ? secondIdx : firstIdx;
        int rightPageIdx = rightToLeft ? firstIdx : secondIdx;

        PageTextureCache.LoadedPage leftTex = leftPageIdx >= 0 ? PageTextureCache.getOrLoad(bookData.bookId(), leftPageIdx) : null;
        PageTextureCache.LoadedPage rightTex = rightPageIdx >= 0 ? PageTextureCache.getOrLoad(bookData.bookId(), rightPageIdx) : null;

        double leftAspect = (leftTex != null && leftTex.height() > 0) ? (double) leftTex.width() / leftTex.height() : 0.707;
        double rightAspect = (rightTex != null && rightTex.height() > 0) ? (double) rightTex.width() / rightTex.height() : leftAspect;
        double pageAspect = (leftAspect + rightAspect) * 0.5;

        int spineGap = darkTheme ? 2 : 5;
        int padX = darkTheme ? 6 : 16;
        int padY = darkTheme ? 4 : 10;

        int maxSpreadW = Math.max(40, areaW - padX);
        int maxSpreadH = Math.max(40, areaH - padY);

        int pageH = maxSpreadH;
        int singlePageW = (int) Math.round(pageH * pageAspect);
        if (singlePageW * 2 + spineGap > maxSpreadW) {
            singlePageW = Math.max(20, (maxSpreadW - spineGap) / 2);
            pageH = (int) Math.round(singlePageW / pageAspect);
        }

        int totalW = singlePageW * 2 + spineGap;
        int x0 = areaX + (areaW - totalW) / 2;
        int y0 = areaY + (areaH - pageH) / 2;
        int x1 = x0 + totalW;
        int y1 = y0 + pageH;

        drawBookFrame(graphics, x0, y0, x1, y1, true);

        int leftX0 = x0;
        int leftX1 = x0 + singlePageW;
        int rightX0 = leftX1 + spineGap;
        int rightX1 = x1;

        if (leftPageIdx >= 0) {
            drawPageContent(graphics, leftTex, leftPageIdx, leftX0, y0, leftX1, y1);
        } else {
            drawBlankPage(graphics, leftX0, y0, leftX1, y1, "End of Book");
        }

        if (rightPageIdx >= 0) {
            drawPageContent(graphics, rightTex, rightPageIdx, rightX0, y0, rightX1, y1);
        } else {
            drawBlankPage(graphics, rightX0, y0, rightX1, y1, "End of Book");
        }

        int spineMid = leftX1 + spineGap / 2;
        graphics.fill(leftX1 - 3, y0, leftX1, y1, 0x30000000);
        graphics.fill(leftX1, y0, rightX0, y1, darkTheme ? 0xFF181A22 : 0xFF5A402A);
        graphics.fill(rightX0, y0, rightX0 + 3, y1, 0x30000000);
        graphics.fill(spineMid, y0, spineMid + 1, y1, 0x55000000);
    }

    private void drawBookFrame(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, boolean spread) {
        graphics.fill(x0 + 4, y0 + 5, x1 + 6, y1 + 7, 0x66000000);

        if (darkTheme) {
            graphics.fill(x0 - 2, y0 - 2, x1 + 2, y1 + 2, 0xFF282D3A);
            graphics.fill(x0, y0, x1, y1, 0xFF111318);
        } else {
            graphics.fill(x0 - 8, y0 - 6, x1 + 8, y1 + 6, 0xFF5E3A21);
            graphics.outline(x0 - 8, y0 - 6, (x1 - x0) + 16, (y1 - y0) + 12, 0xFF3A2212);
            graphics.fill(x0 - 4, y0 - 3, x1 + 4, y1 + 3, 0xFFE6D7B9);
            graphics.fill(x0 - 2, y0 - 1, x1 + 2, y1 + 1, 0xFFF7EEDB);
            graphics.fill(x0, y0, x1, y1, 0xFFFAF6EC);
        }
    }

    private void drawPageContent(
            GuiGraphicsExtractor graphics,
            PageTextureCache.LoadedPage page,
            int pageIdx,
            int x0,
            int y0,
            int x1,
            int y1
    ) {
        if (page == null) {
            int bg = darkTheme ? 0xFF1A1D26 : 0xFFF4EAD5;
            graphics.fill(x0, y0, x1, y1, bg);
            String msg = PageTextureCache.isFailed(bookData.bookId(), pageIdx)
                    ? "Page " + (pageIdx + 1) + " missing"
                    : "Loading page " + (pageIdx + 1) + "...";
            int textColor = darkTheme ? 0xFFCCCCCC : 0xFF5C4732;
            graphics.centeredText(this.font, msg, (x0 + x1) / 2, (y0 + y1) / 2 - 4, textColor);
            return;
        }

        float invZoom = 1.0f / zoom;
        float halfSpan = invZoom * 0.5f;
        float maxPan = Math.max(0.0f, 0.5f - halfSpan);
        float clampedPanX = Math.max(-maxPan, Math.min(maxPan, panX));
        float clampedPanY = Math.max(-maxPan, Math.min(maxPan, panY));
        this.panX = clampedPanX;
        this.panY = clampedPanY;

        float u0 = 0.5f - halfSpan + clampedPanX;
        float u1 = 0.5f + halfSpan + clampedPanX;
        float v0 = 0.5f - halfSpan + clampedPanY;
        float v1 = 0.5f + halfSpan + clampedPanY;

        graphics.blit(page.textureId(), x0, y0, x1, y1, u0, u1, v0, v1);
    }

    private void drawBlankPage(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, String label) {
        int bg = darkTheme ? 0xFF161820 : 0xFFF5ECD7;
        graphics.fill(x0, y0, x1, y1, bg);
        graphics.centeredText(this.font, label, (x0 + x1) / 2, (y0 + y1) / 2 - 4, 0xFF887A68);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == GLFW.GLFW_KEY_LEFT || key == GLFW.GLFW_KEY_A) {
            turnLeft();
            return true;
        }
        if (key == GLFW.GLFW_KEY_RIGHT || key == GLFW.GLFW_KEY_D) {
            turnRight();
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_DOWN || key == GLFW.GLFW_KEY_SPACE) {
            stepForward();
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_UP) {
            stepBack();
            return true;
        }
        if (key == GLFW.GLFW_KEY_HOME) {
            currentPage = 0;
            onPageChanged();
            return true;
        }
        if (key == GLFW.GLFW_KEY_END) {
            currentPage = clampPage(bookData.pageCount() - 1);
            onPageChanged();
            return true;
        }
        if (key == GLFW.GLFW_KEY_S) {
            twoPageSpread = !twoPageSpread;
            currentPage = clampPage(currentPage);
            resetZoom();
            updateButtonStates();
            return true;
        }
        if (key == GLFW.GLFW_KEY_R) {
            rightToLeft = !rightToLeft;
            updateButtonStates();
            return true;
        }
        if (key == GLFW.GLFW_KEY_T) {
            darkTheme = !darkTheme;
            updateButtonStates();
            return true;
        }
        if (key == GLFW.GLFW_KEY_EQUAL || key == GLFW.GLFW_KEY_KP_ADD) {
            adjustZoom(0.25f);
            return true;
        }
        if (key == GLFW.GLFW_KEY_MINUS || key == GLFW.GLFW_KEY_KP_SUBTRACT) {
            adjustZoom(-0.25f);
            return true;
        }
        if (key == GLFW.GLFW_KEY_0 || key == GLFW.GLFW_KEY_KP_0) {
            resetZoom();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (this.minecraft.hasControlDown()) {
            adjustZoom(scrollY > 0 ? 0.25f : -0.25f);
            return true;
        }
        // When zoomed in, scroll vertically through the page like a real PDF reader!
        if (zoom > 1.01f) {
            panY -= (float) (scrollY * 0.09f / zoom);
            return true;
        }
        if (scrollY < 0) {
            stepForward();
            return true;
        } else if (scrollY > 0) {
            stepBack();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (super.mouseClicked(event, isDoubleClick)) {
            return true;
        }
        double mx = event.x();
        double my = event.y();
        if (my > HEADER_HEIGHT && my < this.height - FOOTER_HEIGHT) {
            if (event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                if (isDoubleClick) {
                    if (zoom > 1.05f) {
                        resetZoom();
                    } else {
                        this.zoom = 2.0f;
                        // Focus near clicked region
                        float relY = (float) ((my - viewY0) / Math.max(1.0, viewY1 - viewY0)) - 0.5f;
                        this.panY = relY * 0.5f;
                        updateButtonStates();
                    }
                    return true;
                }
                if (zoom > 1.01f) {
                    draggingPan = true;
                    lastDragX = mx;
                    lastDragY = my;
                    return true;
                }
                if (mx < this.width / 2.0) {
                    turnLeft();
                } else {
                    turnRight();
                }
                return true;
            } else if (event.button() == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
                if (zoom > 1.01f) {
                    resetZoom();
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (draggingPan && zoom > 1.01f) {
            double dx = event.x() - lastDragX;
            double dy = event.y() - lastDragY;
            lastDragX = event.x();
            lastDragY = event.y();
            float scale = 1.0f / (Math.max(200, Math.min(viewX1 - viewX0, viewY1 - viewY0)) * zoom);
            panX -= (float) (dx * scale);
            panY -= (float) (dy * scale);
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (draggingPan && event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            draggingPan = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public void onClose() {
        if (vanillaBookStack.isEmpty() && ClientPlayNetworking.canSend(ModNetworking.UpdateBookPagePayload.TYPE)) {
            ClientPlayNetworking.send(new ModNetworking.UpdateBookPagePayload(
                    bookData.bookId(),
                    currentPage,
                    rightToLeft,
                    twoPageSpread
            ));
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
