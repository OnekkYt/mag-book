package com.mangabook.client.gui;

import com.mangabook.client.CloudBackendClient;
import com.mangabook.client.sandbox.HtmlBookEngine;
import com.mangabook.client.sandbox.JsSandboxInterpreter;
import com.mangabook.client.sandbox.PhpSandboxInterpreter;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.CodeSyntaxHighlighter;
import com.mangabook.network.ModNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Dark IDE-style syntax-highlighted reader AND live sandboxed runner for Mag Book v2 Code Books.
 * - Auto-runs HTML/CSS, PHP, and JavaScript directly on open!
 * - Interactive HTML <button onclick="mc_give(...) / mc.give(...)"> dispatches verified Paper actions.
 * - Books containing mc.* / mc_* functions hide View Code / Copy / Edit Copy (except for lubieloki).
 */
public class CodeBookReaderScreen extends Screen {
    private static final int HEADER_HEIGHT = 28;
    private static final int FOOTER_HEIGHT = 34;
    private static final int LINE_HEIGHT = 11;
    private static final String CODE_VIEW_OWNER = "lubieloki";
    private static final Pattern MC_FUNCTION_PATTERN = Pattern.compile(
            "(?i)\\b(?:mc\\.[a-z0-9_]+|mc_[a-z0-9_]+\\s*\\(|minecraft\\.[a-z0-9_]+)"
    );
    private static final AtomicInteger NEXT_ACTION_REQ_ID = new AtomicInteger(1);
    private static volatile CodeBookReaderScreen activeReaderScreen = null;

    private final Map<Integer, Object> pendingActionCallbacks = new ConcurrentHashMap<>();

    private final MangaBookData bookData;
    private final ItemStack vanillaBookStack;
    private final Screen returnScreen;

    private volatile boolean loading = false;
    private volatile String language;
    private volatile String rawCode = "";
    private volatile List<String> lines = List.of();
    private volatile String statusBanner = "";

    private boolean runMode = false;
    private HtmlBookEngine engine = null;
    private HtmlBookEngine.DomElement focusedInput = null;
    private int scrollLine = 0;
    private int runScrollY = 0;
    private int lastRunContentHeight = 0;
    private int boxX0, boxY0, boxX1, boxY1;

    private Button runToggleBtn;
    private Button rerunBtn;

    public CodeBookReaderScreen(MangaBookData bookData) {
        this(bookData, ItemStack.EMPTY);
    }

    public CodeBookReaderScreen(MangaBookData bookData, ItemStack vanillaBookStack) {
        super(Component.literal(bookData.title()));
        this.bookData = bookData;
        this.vanillaBookStack = vanillaBookStack == null ? ItemStack.EMPTY : vanillaBookStack;
        this.returnScreen = null;
        this.language = (bookData.codeLanguage() == null || bookData.codeLanguage().isBlank())
                ? "php" : bookData.codeLanguage().toLowerCase(Locale.ROOT);
        this.runMode = HtmlBookEngine.isExecutableLanguage(this.language);
        loadCodeContent();
    }

    /**
     * Live Test-Run preview constructor used directly from MangaCreatorScreen's Code Editor tab.
     */
    public CodeBookReaderScreen(String title, String language, String inlineCode, Screen returnScreen) {
        super(Component.literal(title == null || title.isBlank() ? "Live Preview" : title));
        this.language = (language == null || language.isBlank()) ? "php" : language.toLowerCase(Locale.ROOT);
        this.bookData = MangaBookData.code("preview", this.getTitle().getString(), "", this.language);
        this.vanillaBookStack = ItemStack.EMPTY;
        this.returnScreen = returnScreen;
        applyCode(this.language, inlineCode == null ? "" : inlineCode);
        this.runMode = HtmlBookEngine.isExecutableLanguage(this.language);
        if (this.runMode) {
            executeCurrentCode();
        }
    }

    private boolean isCodeViewLocked() {
        if (returnScreen != null) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null
                && CODE_VIEW_OWNER.equalsIgnoreCase(mc.player.getName().getString())) {
            return false;
        }
        return rawCode != null && MC_FUNCTION_PATTERN.matcher(rawCode).find();
    }

    private void loadCodeContent() {
        Optional<BookStorage.CodeDocument> local = BookStorage.loadCode(bookData.bookId());
        if (local.isPresent()) {
            applyCode(local.get().language(), local.get().code());
            if (HtmlBookEngine.isExecutableLanguage(this.language)) {
                this.runMode = true;
                executeCurrentCode();
            }
            return;
        }
        String fallbackFromVanilla = extractCodeFromVanillaBook(vanillaBookStack);
        if (!fallbackFromVanilla.isBlank()) {
            applyCode(this.language, fallbackFromVanilla);
            if (HtmlBookEngine.isExecutableLanguage(this.language)) {
                this.runMode = true;
                executeCurrentCode();
            }
        }
        if (CloudBackendClient.isEnabled()) {
            loading = true;
            CloudBackendClient.fetchCodeAsync(bookData.bookId(), opt -> Minecraft.getInstance().execute(() -> {
                loading = false;
                if (opt.isPresent()) {
                    applyCode(opt.get().language(), opt.get().code());
                    if (HtmlBookEngine.isExecutableLanguage(this.language) || isCodeViewLocked()) {
                        this.runMode = true;
                        executeCurrentCode();
                    }
                    if (this.minecraft != null && this.width > 0) {
                        this.rebuildWidgets();
                    }
                } else if (rawCode.isBlank()) {
                    statusBanner = "Code not found on cloud yet.";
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

    private PhpSandboxInterpreter.RuntimeContext buildMcContext() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            String dim = mc.level != null ? mc.level.dimension().identifier().getPath() : "overworld";
            return new PhpSandboxInterpreter.RuntimeContext(
                    mc.player.getName().getString(),
                    mc.player.blockPosition().getX(),
                    mc.player.blockPosition().getY(),
                    mc.player.blockPosition().getZ(),
                    dim
            );
        }
        return PhpSandboxInterpreter.RuntimeContext.fallback();
    }

    public static void deliverActionResult(int requestId, boolean ok, String output) {
        CodeBookReaderScreen screen = activeReaderScreen;
        if (screen == null || screen.engine == null) return;
        Object cb = screen.pendingActionCallbacks.remove(requestId);
        screen.engine.deliverCommandResult(cb, ok, output);
        if (cb == null && output != null && !output.isBlank()) {
            String firstLine = output.split("\\R", 2)[0].trim();
            if (!firstLine.isEmpty()) {
                screen.statusBanner = firstLine;
            }
        }
    }

    private void executeCurrentCode() {
        this.runScrollY = 0;
        this.focusedInput = null;
        this.pendingActionCallbacks.clear();
        activeReaderScreen = this;

        HtmlBookEngine.McGiveHandler giveHandler = (material, amount, customName) -> {
            String safeMat = material.replaceAll("[^a-zA-Z0-9_:-]", "").toLowerCase(Locale.ROOT);
            int safeAmt = Math.max(1, Math.min(2304, amount));
            if (safeMat.isEmpty()) return;
            if (returnScreen != null) {
                this.statusBanner = "Preview: mc.give(" + safeMat + ", " + safeAmt + ")";
                return;
            }
            if (ClientPlayNetworking.canSend(ModNetworking.BookActionPayload.TYPE)) {
                int reqId = NEXT_ACTION_REQ_ID.getAndIncrement();
                ClientPlayNetworking.send(new ModNetworking.BookActionPayload(
                        reqId, bookData.bookId(), ModNetworking.ACTION_TYPE_GIVE, safeMat, safeAmt, false
                ));
                this.statusBanner = "Claimed " + safeAmt + "x " + safeMat + "!";
            }
        };

        HtmlBookEngine.McCommandHandler cmdHandler = (command, logToConsole, callbackFn) -> {
            String clean = command == null ? "" : command.trim();
            while (clean.startsWith("/")) clean = clean.substring(1).trim();
            if (clean.isEmpty()) return;
            if (returnScreen != null) {
                this.statusBanner = "Preview: mc.r(\"" + clean + "\")";
                return;
            }
            if (ClientPlayNetworking.canSend(ModNetworking.BookActionPayload.TYPE)) {
                int reqId = NEXT_ACTION_REQ_ID.getAndIncrement();
                if (callbackFn != null) {
                    pendingActionCallbacks.put(reqId, callbackFn);
                }
                ClientPlayNetworking.send(new ModNetworking.BookActionPayload(
                        reqId, bookData.bookId(), ModNetworking.ACTION_TYPE_COMMAND, clean, 0, logToConsole
                ));
            }
        };

        this.engine = HtmlBookEngine.run(this.language, this.rawCode, buildMcContext(), giveHandler, cmdHandler);
        this.statusBanner = "";
        updateRunButtons();
    }

    @Override
    protected void init() {
        super.init();
        boolean codeLocked = isCodeViewLocked();
        if (codeLocked) {
            this.runMode = true;
            if (this.engine == null && !this.rawCode.isBlank()) {
                executeCurrentCode();
            }
        }
        int footerY = this.height - FOOTER_HEIGHT + 7;

        int x = 10;
        if (HtmlBookEngine.isExecutableLanguage(language)) {
            if (!codeLocked) {
                this.runToggleBtn = this.addRenderableWidget(Button.builder(
                        Component.literal(runMode ? "View Code" : "Run"),
                        b -> {
                            runMode = !runMode;
                            if (runMode && engine == null) {
                                executeCurrentCode();
                            }
                            updateRunButtons();
                        }).bounds(x, footerY, 64, 20).build());
                x += 68;
            } else {
                this.runToggleBtn = null;
            }

            this.rerunBtn = this.addRenderableWidget(Button.builder(Component.literal("Re-run"), b -> {
                runMode = true;
                executeCurrentCode();
            }).bounds(x, footerY, 50, 20).build());
            x += 54;
        } else {
            this.runToggleBtn = null;
            this.rerunBtn = null;
        }

        if (!codeLocked) {
            this.addRenderableWidget(Button.builder(Component.literal("Copy"), b -> {
                if (!rawCode.isEmpty()) {
                    this.minecraft.keyboardHandler.setClipboard(rawCode);
                    this.statusBanner = "Copied " + rawCode.length() + " chars to clipboard!";
                }
            }).bounds(x, footerY, 44, 20).build());
            x += 48;

            if (returnScreen == null) {
                this.addRenderableWidget(Button.builder(Component.literal("Edit Copy"), b -> {
                    this.minecraft.gui.setScreen(new MangaCreatorScreen(bookData.title(), language, rawCode));
                }).bounds(x, footerY, 64, 20).build());
                x += 68;
            }

            if (!vanillaBookStack.isEmpty()) {
                this.addRenderableWidget(Button.builder(Component.literal("Vanilla"), b -> {
                    BookViewScreen.BookAccess access = BookViewScreen.BookAccess.fromItem(vanillaBookStack);
                    this.minecraft.gui.setScreen(new BookViewScreen(access));
                }).bounds(x, footerY, 52, 20).build());
            }
        }

        String closeLabel = returnScreen != null ? "Back" : "Close";
        this.addRenderableWidget(Button.builder(Component.literal(closeLabel), b -> this.onClose())
                .bounds(this.width - 58, footerY, 48, 20).build());

        updateRunButtons();
    }

    private void updateRunButtons() {
        if (runToggleBtn != null) {
            runToggleBtn.setMessage(Component.literal(runMode ? "View Code" : "Run"));
        }
        if (rerunBtn != null) {
            rerunBtn.active = runMode;
        }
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

        String modeTag = runMode ? "[LIVE " + language.toUpperCase(Locale.ROOT) + "] "
                : "[" + language.toUpperCase(Locale.ROOT) + "] ";
        String titleLine = modeTag + bookData.title();
        if (bookData.author() != null && !bookData.author().isBlank()) {
            titleLine += "  —  " + bookData.author();
        }
        graphics.centeredText(this.font, titleLine, this.width / 2, 10, runMode ? 0xFF7EE787 : 0xFFF0F6FC);

        int padX = Math.max(16, (this.width - 560) / 2);
        boxX0 = padX;
        boxY0 = HEADER_HEIGHT + 8;
        boxX1 = this.width - padX;
        boxY1 = this.height - FOOTER_HEIGHT - 8;

        graphics.fill(boxX0 - 1, boxY0 - 1, boxX1 + 1, boxY1 + 1, runMode ? 0xFF3FB950 : 0xFF30363D);

        if (runMode) {
            renderRunViewport(graphics, mouseX, mouseY);
        } else {
            renderCodeViewport(graphics);
        }

        // Footer bar
        int footerTop = this.height - FOOTER_HEIGHT;
        graphics.fill(0, footerTop, this.width, this.height, 0xFF161B22);
        graphics.fill(0, footerTop, this.width, footerTop + 1, 0xFF30363D);

        String info;
        if (!statusBanner.isEmpty()) {
            info = statusBanner;
        } else if (runMode) {
            info = "Sandbox Active • Click buttons or scroll";
        } else {
            info = "Lines " + (lines.isEmpty() ? 0 : (scrollLine + 1)) + "-" + Math.min(lines.size(), scrollLine + visibleLineCount())
                    + " / " + lines.size();
        }
        int infoX = Math.min(this.width - 140, Math.max(290, this.width / 2 + 70));
        graphics.centeredText(this.font, clipToWidth(info, Math.max(80, this.width - 310)), infoX, footerTop + 13,
                statusBanner.isEmpty() ? 0xFF8B949E : 0xFF7EE787);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void renderCodeViewport(GuiGraphicsExtractor graphics) {
        graphics.fill(boxX0, boxY0, boxX1, boxY1, 0xFF0D1117);
        int gutterW = 34;
        graphics.fill(boxX0, boxY0, boxX0 + gutterW, boxY1, 0xFF131820);
        graphics.fill(boxX0 + gutterW, boxY0, boxX0 + gutterW + 1, boxY1, 0xFF21262D);

        if (loading && lines.isEmpty()) {
            graphics.centeredText(this.font, "Loading code from Mag Book v2 cloud...", (boxX0 + boxX1) / 2, (boxY0 + boxY1) / 2 - 4, 0xFF8B949E);
            return;
        }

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

        if (lines.size() > vis) {
            int trackH = (boxY1 - boxY0) - 8;
            int thumbH = Math.max(18, trackH * vis / Math.max(1, lines.size()));
            int maxScroll = Math.max(1, lines.size() - vis);
            int thumbY = boxY0 + 4 + (trackH - thumbH) * scrollLine / maxScroll;
            graphics.fill(boxX1 - 5, boxY0 + 4, boxX1 - 2, boxY1 - 4, 0xFF1C2128);
            graphics.fill(boxX1 - 5, thumbY, boxX1 - 2, thumbY + thumbH, 0xFF58A6FF);
        }
    }

    private void renderRunViewport(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (engine == null) {
            executeCurrentCode();
        }
        int bg = engine.hasHtmlView() ? engine.getBodyBgColor() : 0xFF0B0F17;
        graphics.fill(boxX0, boxY0, boxX1, boxY1, bg);

        // Alert banner if JS called alert(...)
        int contentTop = boxY0 + 6;
        if (!engine.getLastAlert().isEmpty()) {
            graphics.fill(boxX0 + 6, contentTop, boxX1 - 6, contentTop + 18, 0xFF3B2E12);
            graphics.outline(boxX0 + 6, contentTop, (boxX1 - boxX0) - 12, 18, 0xFFD29922);
            graphics.text(this.font, clipToWidth("Alert: " + engine.getLastAlert(), (boxX1 - boxX0) - 24),
                    boxX0 + 12, contentTop + 5, 0xFFFFE088);
            contentTop += 22;
        }

        // Reserve bottom console strip when in HTML view AND console/errors exist
        List<JsSandboxInterpreter.ConsoleEntry> logs = engine.getConsoleLogs();
        List<String> errs = engine.getErrors();
        boolean showConsoleStrip = engine.hasHtmlView() && (!logs.isEmpty() || !errs.isEmpty());
        int consoleH = showConsoleStrip ? Math.min(68, 16 + (logs.size() + errs.size()) * 11) : 0;
        int viewBottom = boxY1 - consoleH - 4;
        int viewH = Math.max(24, viewBottom - contentTop);
        int contentW = Math.max(40, (boxX1 - boxX0) - 24);

        // Reset hitboxes before layout pass
        for (HtmlBookEngine.DomElement el : engine.getElements()) {
            el.hitX0 = el.hitY0 = el.hitX1 = el.hitY1 = -1;
        }

        int cursorY = contentTop - runScrollY;
        int startCursorY = cursorY;

        if (engine.hasHtmlView()) {
            for (HtmlBookEngine.DomElement el : engine.getElements()) {
                cursorY = renderDomElement(graphics, el, boxX0 + 12, cursorY, contentW, contentTop, viewBottom, mouseX, mouseY);
            }
            if (engine.getElements().isEmpty()) {
                graphics.centeredText(this.font, "(Empty HTML page)", (boxX0 + boxX1) / 2, contentTop + 20, 0xFF8B949E);
            }
        } else {
            // Console / Plain Text Output mode (for pure PHP echo or pure JS console.log)
            List<String> outLines = engine.getPlainOutputLines();
            for (String rawLine : outLines) {
                for (String wrapped : wrapText(rawLine, contentW)) {
                    if (cursorY >= contentTop - 10 && cursorY + 9 <= viewBottom) {
                        graphics.text(this.font, wrapped, boxX0 + 12, cursorY, 0xFFE6EDF3);
                    }
                    cursorY += 11;
                }
            }
            for (JsSandboxInterpreter.ConsoleEntry entry : logs) {
                int col = switch (entry.level()) {
                    case "error" -> 0xFFFF7B72;
                    case "warn" -> 0xFFF2CC60;
                    case "alert" -> 0xFFFFD33D;
                    default -> 0xFF79C0FF;
                };
                String prefix = entry.level().equals("log") ? "> " : ("[" + entry.level().toUpperCase(Locale.ROOT) + "] ");
                for (String wrapped : wrapText(prefix + entry.text(), contentW)) {
                    if (cursorY >= contentTop - 10 && cursorY + 9 <= viewBottom) {
                        graphics.text(this.font, wrapped, boxX0 + 12, cursorY, col);
                    }
                    cursorY += 11;
                }
            }
            for (String err : errs) {
                for (String wrapped : wrapText("ERROR: " + err, contentW)) {
                    if (cursorY >= contentTop - 10 && cursorY + 9 <= viewBottom) {
                        graphics.text(this.font, wrapped, boxX0 + 12, cursorY, 0xFFFF7B72);
                    }
                    cursorY += 11;
                }
            }
            if (outLines.isEmpty() && logs.isEmpty() && errs.isEmpty()) {
                graphics.centeredText(this.font, "(Script finished with no output — use echo or console.log)",
                        (boxX0 + boxX1) / 2, contentTop + 20, 0xFF8B949E);
            }
        }

        lastRunContentHeight = Math.max(0, cursorY - startCursorY);
        int maxRunScroll = Math.max(0, lastRunContentHeight - viewH);
        if (runScrollY > maxRunScroll) runScrollY = maxRunScroll;

        // Scrollbar for Run viewport
        if (lastRunContentHeight > viewH) {
            int trackH = Math.max(16, viewBottom - contentTop);
            int thumbH = Math.max(18, trackH * viewH / Math.max(1, lastRunContentHeight));
            int thumbY = contentTop + (trackH - thumbH) * runScrollY / Math.max(1, maxRunScroll);
            graphics.fill(boxX1 - 5, contentTop, boxX1 - 2, viewBottom, 0xFF1C2128);
            graphics.fill(boxX1 - 5, thumbY, boxX1 - 2, thumbY + thumbH, 0xFF3FB950);
        }

        // Bottom Console strip in HTML mode
        if (showConsoleStrip) {
            int cy0 = boxY1 - consoleH;
            graphics.fill(boxX0, cy0, boxX1, boxY1, 0xFF0A0D12);
            graphics.fill(boxX0, cy0, boxX1, cy0 + 1, 0xFF30363D);
            graphics.text(this.font, "Console:", boxX0 + 8, cy0 + 3, 0xFF8B949E);
            int ly = cy0 + 14;
            for (String err : errs) {
                if (ly + 9 > boxY1) break;
                graphics.text(this.font, clipToWidth("! " + err, contentW), boxX0 + 8, ly, 0xFFFF7B72);
                ly += 10;
            }
            int startIdx = Math.max(0, logs.size() - 4);
            for (int i = startIdx; i < logs.size(); i++) {
                if (ly + 9 > boxY1) break;
                JsSandboxInterpreter.ConsoleEntry e = logs.get(i);
                int col = e.level().equals("error") ? 0xFFFF7B72 : (e.level().equals("warn") ? 0xFFF2CC60 : 0xFF79C0FF);
                graphics.text(this.font, clipToWidth("> " + e.text(), contentW), boxX0 + 8, ly, col);
                ly += 10;
            }
        }
    }

    private int renderDomElement(
            GuiGraphicsExtractor graphics,
            HtmlBookEngine.DomElement el,
            int x,
            int y,
            int maxW,
            int clipTop,
            int clipBottom,
            int mouseX,
            int mouseY
    ) {
        if (el.kind == HtmlBookEngine.BlockKind.RULE) {
            if (y + 4 >= clipTop && y + 5 <= clipBottom) {
                graphics.fill(x, y + 4, x + maxW, y + 5, 0xFF3D485C);
            }
            return y + 10;
        }

        Integer customColor = HtmlBookEngine.parseColor(el.styles.get("color"));
        Integer customBg = HtmlBookEngine.parseColor(el.styles.getOrDefault("background-color", el.styles.get("background")));

        if (el.kind == HtmlBookEngine.BlockKind.INPUT) {
            int inW = Math.min(maxW, 180);
            int inH = 20;
            int ix = el.centered ? (x + (maxW - inW) / 2) : x;
            int iy = y + 2;

            if (iy >= clipTop - 2 && iy + inH <= clipBottom + 2) {
                boolean focused = (el == focusedInput);
                int bg = customBg != null ? customBg : 0xFF0D1117;
                int border = focused ? 0xFF58A6FF : 0xFF30363D;
                graphics.fill(ix, iy, ix + inW, iy + inH, bg);
                graphics.outline(ix, iy, inW, inH, border);

                String val = el.value == null ? "" : el.value;
                boolean showCursor = focused && ((System.currentTimeMillis() / 500L) % 2L == 0L);
                if (val.isEmpty() && !focused) {
                    String ph = el.placeholder == null ? "" : el.placeholder;
                    graphics.text(this.font, clipToWidth(ph, inW - 10), ix + 5, iy + 6, 0xFF6E7681);
                } else {
                    String display = val + (showCursor ? "_" : "");
                    int fg = customColor != null ? customColor : 0xFFF0F6FC;
                    graphics.text(this.font, clipToWidth(display, inW - 10), ix + 5, iy + 6, fg);
                }

                el.hitX0 = ix;
                el.hitY0 = iy;
                el.hitX1 = ix + inW;
                el.hitY1 = iy + inH;
            }
            return iy + inH + 6;
        }

        if (el.kind == HtmlBookEngine.BlockKind.BUTTON) {
            String label = el.text.isEmpty() ? "Button" : el.text;
            int btnW = Math.min(maxW, Math.max(58, this.font.width(label) + 18));
            int btnH = 20;
            int bx = el.centered ? (x + (maxW - btnW) / 2) : x;
            int by = y + 2;

            if (by >= clipTop - 2 && by + btnH <= clipBottom + 2) {
                boolean hovered = mouseX >= bx && mouseX <= bx + btnW && mouseY >= by && mouseY <= by + btnH;
                int bg = customBg != null ? customBg : (hovered ? 0xFF2B6CB0 : 0xFF1F4E82);
                int border = hovered ? 0xFF79C0FF : 0xFF388BFD;
                int fg = customColor != null ? customColor : 0xFFFFFFFF;
                graphics.fill(bx, by, bx + btnW, by + btnH, bg);
                graphics.outline(bx, by, btnW, btnH, border);
                graphics.centeredText(this.font, clipToWidth(label, btnW - 8), bx + btnW / 2, by + 6, fg);

                el.hitX0 = bx;
                el.hitY0 = by;
                el.hitX1 = bx + btnW;
                el.hitY1 = by + btnH;
            }
            return by + btnH + 5;
        }

        if (el.kind == HtmlBookEngine.BlockKind.LINK) {
            String label = el.text.isEmpty() ? el.href : el.text;
            int lw = Math.min(maxW, this.font.width(label));
            int lx = el.centered ? (x + (maxW - lw) / 2) : x;
            if (y >= clipTop && y + 10 <= clipBottom) {
                boolean hovered = mouseX >= lx && mouseX <= lx + lw && mouseY >= y && mouseY <= y + 11;
                int fg = customColor != null ? customColor : (hovered ? 0xFFA5D6FF : 0xFF58A6FF);
                graphics.text(this.font, clipToWidth(label, maxW), lx, y, fg);
                graphics.fill(lx, y + 9, lx + lw, y + 10, fg);
                el.hitX0 = lx;
                el.hitY0 = y;
                el.hitX1 = lx + lw;
                el.hitY1 = y + 11;
            }
            return y + 13;
        }

        int defaultColor = switch (el.kind) {
            case HEADING1 -> 0xFFFFD33D;
            case HEADING2 -> 0xFF79C0FF;
            case HEADING3 -> 0xFF7EE787;
            case CODE_PRE -> 0xFFA5D6FF;
            default -> engine.getBodyTextColor();
        };
        int fg = customColor != null ? customColor : defaultColor;

        int pad = (customBg != null || el.kind == HtmlBookEngine.BlockKind.CODE_PRE) ? 5 : 0;
        int innerW = Math.max(24, maxW - pad * 2);
        List<String> wrappedLines = new ArrayList<>();
        for (String sub : el.text.split("\n", -1)) {
            wrappedLines.addAll(wrapText(sub, innerW));
        }
        int lineStep = (el.kind == HtmlBookEngine.BlockKind.HEADING1) ? 13 : 11;
        int blockH = wrappedLines.size() * lineStep + pad * 2;

        if ((customBg != null || el.kind == HtmlBookEngine.BlockKind.CODE_PRE)
                && y + blockH >= clipTop && y <= clipBottom) {
            int drawTop = Math.max(clipTop, y);
            int drawBot = Math.min(clipBottom, y + blockH);
            if (drawBot > drawTop) {
                int fillBg = customBg != null ? customBg : 0xFF161B22;
                graphics.fill(x, drawTop, x + maxW, drawBot, fillBg);
            }
        }

        int curY = y + pad;
        for (String line : wrappedLines) {
            if (curY >= clipTop - 2 && curY + 9 <= clipBottom) {
                int tx = el.centered ? (x + pad + Math.max(0, (innerW - this.font.width(line)) / 2)) : (x + pad);
                graphics.text(this.font, line, tx, curY, fg);
                if (el.bold && el.kind == HtmlBookEngine.BlockKind.HEADING1) {
                    // Subtle faux-bold double draw for H1 headings
                    graphics.text(this.font, line, tx + 1, curY, fg);
                }
            }
            curY += lineStep;
        }

        int extraSpacing = switch (el.kind) {
            case HEADING1 -> 6;
            case HEADING2, HEADING3 -> 4;
            case LIST_ITEM -> 1;
            default -> 4;
        };
        return y + blockH + extraSpacing;
    }

    private List<String> wrapText(String text, int maxW) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            result.add("");
            return result;
        }
        if (this.font.width(text) <= maxW) {
            result.add(text);
            return result;
        }
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            line.append(c);
            if (this.font.width(line.toString()) > maxW) {
                if (line.length() > 1) {
                    line.setLength(line.length() - 1);
                    result.add(line.toString());
                    line.setLength(0);
                    line.append(c);
                } else {
                    result.add(line.toString());
                    line.setLength(0);
                }
            }
        }
        if (!line.isEmpty()) result.add(line.toString());
        return result;
    }

    private String clipToWidth(String text, int maxW) {
        if (text == null || maxW <= 4) return "";
        if (this.font.width(text) <= maxW) return text;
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
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (super.mouseClicked(event, isDoubleClick)) {
            focusedInput = null;
            return true;
        }
        if (runMode && engine != null && event.button() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            for (HtmlBookEngine.DomElement el : engine.getElements()) {
                if (el.hitX0 >= 0 && mx >= el.hitX0 && mx <= el.hitX1 && my >= el.hitY0 && my <= el.hitY1) {
                    if (el.kind == HtmlBookEngine.BlockKind.INPUT) {
                        focusedInput = el;
                        return true;
                    }
                    focusedInput = null;
                    this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                    engine.triggerElementClick(el);
                    return true;
                }
            }
            focusedInput = null;
        }
        return false;
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (runMode && focusedInput != null && event.isAllowedChatCharacter()) {
            String cur = focusedInput.value == null ? "" : focusedInput.value;
            if (cur.length() < 64) {
                focusedInput.setValue(cur + event.codepointAsString());
            }
            return true;
        }
        return super.charTyped(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (runMode) {
            if (scrollY < 0) runScrollY += 24;
            else if (scrollY > 0) runScrollY = Math.max(0, runScrollY - 24);
            return true;
        }
        if (scrollY < 0) scrollLine += 3;
        else if (scrollY > 0) scrollLine -= 3;
        clampScroll();
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (runMode && focusedInput != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE) {
                focusedInput = null;
                return true;
            }
            if (key == GLFW.GLFW_KEY_BACKSPACE) {
                String cur = focusedInput.value == null ? "" : focusedInput.value;
                if (!cur.isEmpty()) {
                    focusedInput.setValue(cur.substring(0, cur.length() - 1));
                }
                return true;
            }
            if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
                focusedInput = null;
                if (engine != null) {
                    for (HtmlBookEngine.DomElement el : engine.getElements()) {
                        if (el.kind == HtmlBookEngine.BlockKind.BUTTON && el.onclick != null && !el.onclick.isBlank()) {
                            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                            engine.triggerElementClick(el);
                            break;
                        }
                    }
                }
                return true;
            }
            return true;
        }
        if (runMode) {
            if (key == GLFW.GLFW_KEY_DOWN || key == GLFW.GLFW_KEY_S) { runScrollY += 18; return true; }
            if (key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_W) { runScrollY = Math.max(0, runScrollY - 18); return true; }
            if (key == GLFW.GLFW_KEY_PAGE_DOWN) { runScrollY += 120; return true; }
            if (key == GLFW.GLFW_KEY_PAGE_UP) { runScrollY = Math.max(0, runScrollY - 120); return true; }
            return super.keyPressed(event);
        }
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
    public void onClose() {
        if (activeReaderScreen == this) {
            activeReaderScreen = null;
        }
        pendingActionCallbacks.clear();
        if (returnScreen != null) {
            this.minecraft.gui.setScreen(returnScreen);
            return;
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
