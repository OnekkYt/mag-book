package com.mangabook.client.gui;

import com.mangabook.client.ClientBookActions;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.ConversionOptions;
import com.mangabook.converter.MangaConverter;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * In-game MangaBook Creator & Library Screen.
 * Seamlessly adapts to:
 *  - Singleplayer / Fabric Server (HD Manga Book + Blank Manga Book survival cost)
 *  - Paper Server with MangaBookPaper plugin (Full HD Manga Book + server page sharing + Blank Manga Book / Book & Quill)
 *  - Unmodded Vanilla/Paper Server (writes Braille + HD-linked books directly to hotbar Book & Quills)
 */
public class MangaCreatorScreen extends Screen {
    public enum Tab {
        CREATE,
        LIBRARY
    }

    private static final int PANEL_WIDTH = 388;
    private static final int PANEL_HEIGHT = 264;
    private static final int LIBRARY_ROWS_PER_PAGE = 5;

    private Tab activeTab;

    private String pathValue = "";
    private String titleValue = "";
    private String authorValue = "";
    private boolean vanillaMode = false;
    private boolean rightToLeft = true;
    private boolean twoPageSpread = true;
    private boolean autoSplitTall = true;
    private boolean autoSplitWide = false;
    private boolean trimMargins = false;

    private volatile boolean converting = false;
    private volatile int progressDone = 0;
    private volatile int progressTotal = 1;
    private volatile String statusMessage = "Drag & drop a .pdf, .cbz/.zip, manga folder, or image onto this window!";
    private volatile int statusColor = 0xFFB8C4D4;

    private EditBox pathBox;
    private EditBox titleBox;
    private EditBox authorBox;
    private Button formatButton;
    private Button convertButton;
    private Button importAllButton;

    private List<MangaBookData> libraryBooks = List.of();
    private int libraryOffset = 0;

    public MangaCreatorScreen(Tab initialTab) {
        super(Component.literal("Mag Book Creator & Library"));
        this.activeTab = initialTab;
        this.authorValue = ClientBookActions.getPlayerName();
    }

    @Override
    protected void init() {
        super.init();
        int panelX = (this.width - PANEL_WIDTH) / 2;
        int panelY = Math.max(10, (this.height - PANEL_HEIGHT) / 2);

        Button createTabBtn = this.addRenderableWidget(Button.builder(Component.literal("Create Book"), b -> {
            if (activeTab != Tab.CREATE) {
                activeTab = Tab.CREATE;
                rebuildWidgets();
            }
        }).bounds(panelX + 10, panelY + 25, 108, 20).build());
        createTabBtn.active = (activeTab != Tab.CREATE);

        Button libraryTabBtn = this.addRenderableWidget(Button.builder(Component.literal("My Library"), b -> {
            if (activeTab != Tab.LIBRARY) {
                activeTab = Tab.LIBRARY;
                libraryOffset = 0;
                rebuildWidgets();
            }
        }).bounds(panelX + 122, panelY + 25, 108, 20).build());
        libraryTabBtn.active = (activeTab != Tab.LIBRARY);

        this.addRenderableWidget(Button.builder(Component.literal("Open Import Folder"), b -> {
            Path importDir = BookStorage.getImportDir();
            Util.getPlatform().openPath(importDir);
            setStatus("Opened: " + importDir, 0xFF88E0A0);
        }).bounds(panelX + PANEL_WIDTH - 134, panelY + 25, 124, 20).build());

        if (activeTab == Tab.CREATE) {
            initCreateTab(panelX, panelY);
        } else {
            initLibraryTab(panelX, panelY);
        }

        this.addRenderableWidget(Button.builder(Component.literal("Close"), b -> this.onClose())
                .bounds(panelX + PANEL_WIDTH - 62, panelY + PANEL_HEIGHT - 26, 52, 20).build());
    }

    private void initCreateTab(int panelX, int panelY) {
        boolean serverSupported = ClientBookActions.hasServerSupport();
        boolean paper = ClientBookActions.isPaperServer();
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;

        this.pathBox = new EditBox(this.font, x, panelY + 78, w, 18, Component.literal("Source Path"));
        this.pathBox.setMaxLength(1024);
        this.pathBox.setValue(this.pathValue);
        this.pathBox.setResponder(val -> {
            this.pathValue = val;
            if (this.titleValue.isBlank() && !val.isBlank()) {
                try {
                    Path p = Path.of(stripQuotes(val));
                    String derived = MangaConverter.deriveDefaultTitle(p);
                    if (this.titleBox != null) {
                        this.titleBox.setValue(derived);
                    }
                } catch (Exception ignored) {
                }
            }
        });
        this.addRenderableWidget(this.pathBox);

        int halfW = (w - 8) / 2;
        this.titleBox = new EditBox(this.font, x, panelY + 112, halfW, 18, Component.literal("Book Title"));
        this.titleBox.setMaxLength(80);
        this.titleBox.setValue(this.titleValue);
        this.titleBox.setResponder(val -> this.titleValue = val);
        this.addRenderableWidget(this.titleBox);

        this.authorBox = new EditBox(this.font, x + halfW + 8, panelY + 112, halfW, 18, Component.literal("Author"));
        this.authorBox.setMaxLength(48);
        this.authorBox.setValue(this.authorValue);
        this.authorBox.setResponder(val -> this.authorValue = val);
        this.addRenderableWidget(this.authorBox);

        int row1Y = panelY + 138;
        int row2Y = panelY + 162;
        int row3Y = panelY + 186;

        String formatLabel;
        if (!serverSupported) {
            formatLabel = "Format: Book & Quill (MP)";
        } else if (paper) {
            formatLabel = "Format: HD Manga (Paper)";
        } else {
            formatLabel = "Format: " + (vanillaMode ? "Vanilla Pixel Book" : "HD Manga Book");
        }
        this.formatButton = this.addRenderableWidget(Button.builder(
                Component.literal(formatLabel),
                b -> {
                    if (!ClientBookActions.hasServerSupport() || ClientBookActions.isPaperServer()) return;
                    vanillaMode = !vanillaMode;
                    b.setMessage(Component.literal("Format: " + (vanillaMode ? "Vanilla Pixel Book" : "HD Manga Book")));
                    refreshActionButtonLabels();
                }).bounds(x, row1Y, halfW, 20).build());
        this.formatButton.active = serverSupported && !paper;

        this.addRenderableWidget(Button.builder(
                Component.literal("Direction: " + (rightToLeft ? "Manga (RTL)" : "Comic (LTR)")),
                b -> {
                    rightToLeft = !rightToLeft;
                    b.setMessage(Component.literal("Direction: " + (rightToLeft ? "Manga (RTL)" : "Comic (LTR)")));
                }).bounds(x + halfW + 8, row1Y, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Layout: " + (twoPageSpread ? "2-Page Spread" : "1-Page")),
                b -> {
                    twoPageSpread = !twoPageSpread;
                    b.setMessage(Component.literal("Layout: " + (twoPageSpread ? "2-Page Spread" : "1-Page")));
                }).bounds(x, row2Y, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Split Tall Strips: " + (autoSplitTall ? "ON" : "OFF")),
                b -> {
                    autoSplitTall = !autoSplitTall;
                    b.setMessage(Component.literal("Split Tall Strips: " + (autoSplitTall ? "ON" : "OFF")));
                }).bounds(x + halfW + 8, row2Y, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Split 2-Page Scans: " + (autoSplitWide ? "ON" : "OFF")),
                b -> {
                    autoSplitWide = !autoSplitWide;
                    b.setMessage(Component.literal("Split 2-Page Scans: " + (autoSplitWide ? "ON" : "OFF")));
                }).bounds(x, row3Y, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
                Component.literal("Trim Margins: " + (trimMargins ? "ON" : "OFF")),
                b -> {
                    trimMargins = !trimMargins;
                    b.setMessage(Component.literal("Trim Margins: " + (trimMargins ? "ON" : "OFF")));
                }).bounds(x + halfW + 8, row3Y, halfW, 20).build());

        int actionY = panelY + PANEL_HEIGHT - 26;
        this.convertButton = this.addRenderableWidget(Button.builder(
                getConvertButtonLabel(),
                b -> startSingleConversion()
        ).bounds(x, actionY, 154, 20).build());

        this.importAllButton = this.addRenderableWidget(Button.builder(
                getImportAllButtonLabel(),
                b -> startBatchImport()
        ).bounds(x + 160, actionY, 146, 20).build());

        refreshActionButtonLabels();
    }

    private Component getConvertButtonLabel() {
        if (!ClientBookActions.hasServerSupport()) {
            return Component.literal("Write to Book & Quill");
        }
        if (ClientBookActions.isCreative()) {
            return Component.literal("Convert & Get Book");
        }
        if (ClientBookActions.isPaperServer()) {
            return Component.literal("Bind Manga (1 Book)");
        }
        return Component.literal(vanillaMode ? "Print Vanilla (1 Book)" : "Bind Manga (1 Blank)");
    }

    private Component getImportAllButtonLabel() {
        if (!ClientBookActions.hasServerSupport()) {
            return Component.literal("Write All to Quills");
        }
        if (ClientBookActions.isCreative()) {
            return Component.literal("Import All from Folder");
        }
        return Component.literal("Bind All from Folder");
    }

    private void refreshActionButtonLabels() {
        if (convertButton != null) {
            convertButton.setMessage(getConvertButtonLabel());
            convertButton.active = !converting;
        }
        if (importAllButton != null) {
            importAllButton.setMessage(getImportAllButtonLabel());
            importAllButton.active = !converting;
        }
    }

    private void initLibraryTab(int panelX, int panelY) {
        this.libraryBooks = BookStorage.listBooks();
        int maxOffset = Math.max(0, libraryBooks.size() - LIBRARY_ROWS_PER_PAGE);
        if (libraryOffset > maxOffset) libraryOffset = maxOffset;

        boolean serverSupported = ClientBookActions.hasServerSupport();
        boolean paper = ClientBookActions.isPaperServer();
        boolean creative = ClientBookActions.isCreative();
        int x = panelX + 12;
        int startY = panelY + 72;
        int rowHeight = 28;

        int end = Math.min(libraryBooks.size(), libraryOffset + LIBRARY_ROWS_PER_PAGE);
        for (int i = libraryOffset; i < end; i++) {
            MangaBookData book = libraryBooks.get(i);
            int rowY = startY + (i - libraryOffset) * rowHeight;

            this.addRenderableWidget(Button.builder(Component.literal("Read"), b -> {
                if (creative || ClientBookActions.hasPhysicalBookInInventory(book.bookId())) {
                    this.minecraft.gui.setScreen(new MangaBookReaderScreen(book));
                } else {
                    setStatus(serverSupported
                            ? "Carry this Manga Book in your inventory (or click Bind) to read in Survival!"
                            : "Write this book to a Book & Quill (or carry it) to read in Survival!", 0xFFFFB066);
                }
            }).bounds(panelX + PANEL_WIDTH - 202, rowY + 3, 40, 20).build());

            if (serverSupported && !paper) {
                String bindLabel = creative ? "Give" : "Bind (1)";
                this.addRenderableWidget(Button.builder(Component.literal(bindLabel), b -> {
                    ClientBookActions.giveExistingBook(book, false,
                            msg -> setStatus(msg, 0xFF88E0A0),
                            err -> setStatus(err, 0xFFFF7777));
                }).bounds(panelX + PANEL_WIDTH - 158, rowY + 3, 50, 20).build());

                String vanillaLabel = creative ? "Vanilla" : "Print";
                this.addRenderableWidget(Button.builder(Component.literal(vanillaLabel), b -> {
                    setStatus("Printing vanilla Written Book for " + book.title() + "...", 0xFFFFE088);
                    ClientBookActions.giveExistingBook(book, true,
                            msg -> setStatus(msg, 0xFF88E0A0),
                            err -> setStatus(err, 0xFFFF7777));
                }).bounds(panelX + PANEL_WIDTH - 104, rowY + 3, 50, 20).build());
            } else if (paper) {
                String bindLabel = creative ? "Give HD Book" : "Bind HD (1)";
                this.addRenderableWidget(Button.builder(Component.literal(bindLabel), b -> {
                    ClientBookActions.giveExistingBook(book, false,
                            msg -> setStatus(msg, 0xFF88E0A0),
                            err -> setStatus(err, 0xFFFF7777));
                }).bounds(panelX + PANEL_WIDTH - 158, rowY + 3, 104, 20).build());
            } else {
                this.addRenderableWidget(Button.builder(Component.literal("Write Quill"), b -> {
                    setStatus("Writing '" + book.title() + "' to hotbar Book & Quill...", 0xFFFFE088);
                    ClientBookActions.giveExistingBook(book, true,
                            msg -> setStatus(msg, 0xFF88E0A0),
                            err -> setStatus(err, 0xFFFF7777));
                }).bounds(panelX + PANEL_WIDTH - 158, rowY + 3, 104, 20).build());
            }

            this.addRenderableWidget(Button.builder(Component.literal("X"), b -> {
                BookStorage.deleteBook(book.bookId());
                setStatus("Removed from library: " + book.title(), 0xFFFFB088);
                rebuildWidgets();
            }).bounds(panelX + PANEL_WIDTH - 50, rowY + 3, 22, 20).build());
        }

        int navY = panelY + PANEL_HEIGHT - 26;
        Button upBtn = this.addRenderableWidget(Button.builder(Component.literal("Prev"), b -> {
            libraryOffset = Math.max(0, libraryOffset - LIBRARY_ROWS_PER_PAGE);
            rebuildWidgets();
        }).bounds(x, navY, 54, 20).build());
        upBtn.active = libraryOffset > 0;

        Button downBtn = this.addRenderableWidget(Button.builder(Component.literal("Next"), b -> {
            libraryOffset = Math.min(maxOffset, libraryOffset + LIBRARY_ROWS_PER_PAGE);
            rebuildWidgets();
        }).bounds(x + 58, navY, 54, 20).build());
        downBtn.active = libraryOffset + LIBRARY_ROWS_PER_PAGE < libraryBooks.size();

        this.addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> rebuildWidgets())
                .bounds(x + 118, navY, 64, 20).build());
    }

    private void startSingleConversion() {
        if (converting) return;

        boolean serverSupported = ClientBookActions.hasServerSupport();
        boolean paper = ClientBookActions.isPaperServer();
        if (!serverSupported) {
            if (ClientBookActions.countHotbarBookAndQuills() <= 0) {
                setStatus("Hold a vanilla Book and Quill in your hotbar (slots 1-9) first!", 0xFFFF7777);
                return;
            }
        } else if (!ClientBookActions.isCreative()) {
            if (paper) {
                if (ClientBookActions.countPaperBlankBooks() <= 0) {
                    setStatus("Need 1 Blank Manga Book (Book + Ink Sac + Paper) or Book & Quill!", 0xFFFF7777);
                    return;
                }
            } else if (!vanillaMode && ClientBookActions.countBlankBooks() <= 0) {
                setStatus("Need 1 Blank Manga Book in inventory! Craft: Book + Ink Sac + Paper.", 0xFFFF7777);
                return;
            } else if (vanillaMode && ClientBookActions.countVanillaMaterials() <= 0) {
                setStatus("Need a Blank Manga Book or Book and Quill in inventory!", 0xFFFF7777);
                return;
            }
        }

        String cleaned = stripQuotes(pathValue);
        if (cleaned.isBlank()) {
            setStatus("Please enter a path or drag & drop a manga folder / .cbz / image here!", 0xFFFF9966);
            return;
        }
        Path source;
        try {
            source = Path.of(cleaned);
        } catch (Exception e) {
            setStatus("Invalid path: " + cleaned, 0xFFFF7777);
            return;
        }
        if (!Files.exists(source)) {
            setStatus("File or folder not found: " + cleaned, 0xFFFF7777);
            return;
        }

        converting = true;
        progressDone = 0;
        progressTotal = 1;
        setButtonsEnabled(false);
        setStatus("Starting conversion...", 0xFFFFE088);

        String finalTitle = titleValue.isBlank() ? MangaConverter.deriveDefaultTitle(source) : titleValue.trim();
        String finalAuthor = authorValue.isBlank() ? ClientBookActions.getPlayerName() : authorValue.trim();

        ConversionOptions opts = new ConversionOptions(
                finalTitle,
                finalAuthor,
                rightToLeft,
                twoPageSpread,
                autoSplitTall,
                autoSplitWide,
                trimMargins,
                ConversionOptions.DEFAULT_MAX_PAGE_HEIGHT
        );

        ClientBookActions.convertAndGive(
                source,
                opts,
                vanillaMode,
                true,
                (done, total, msg) -> {
                    progressDone = done;
                    progressTotal = Math.max(1, total);
                    statusMessage = msg;
                    statusColor = 0xFFFFE088;
                },
                data -> {
                    converting = false;
                    progressDone = progressTotal;
                    setButtonsEnabled(true);
                    if (!serverSupported) {
                        setStatus("Signed vanilla Book: " + data.title() + " (" + data.pageCount() + " pages) — Right-click for HD!", 0xFF88E0A0);
                    } else if (paper) {
                        setStatus("Bound HD Manga Book on Paper: " + data.title() + " (" + data.pageCount() + " pages, syncing...)", 0xFF88E0A0);
                    } else {
                        String kind = vanillaMode ? "Vanilla Written Book" : "HD Manga Book";
                        setStatus("Bound " + kind + ": " + data.title() + " (" + data.pageCount() + " pages)!", 0xFF88E0A0);
                    }
                },
                err -> {
                    converting = false;
                    setButtonsEnabled(true);
                    setStatus("Error: " + err, 0xFFFF7777);
                }
        );
    }

    private void startBatchImport() {
        if (converting) return;
        converting = true;
        progressDone = 0;
        progressTotal = 1;
        setButtonsEnabled(false);
        setStatus("Scanning import folder...", 0xFFFFE088);

        ClientBookActions.importAllFromImportFolder(
                vanillaMode,
                rightToLeft,
                twoPageSpread,
                autoSplitTall,
                autoSplitWide,
                (done, total, msg) -> {
                    progressDone = done;
                    progressTotal = Math.max(1, total);
                    statusMessage = msg;
                    statusColor = 0xFFFFE088;
                },
                msg -> {
                    converting = false;
                    progressDone = progressTotal;
                    setButtonsEnabled(true);
                    setStatus(msg, 0xFF88E0A0);
                },
                err -> {
                    converting = false;
                    setButtonsEnabled(true);
                    setStatus(err, 0xFFFF7777);
                }
        );
    }

    private void setButtonsEnabled(boolean enabled) {
        if (convertButton != null) convertButton.active = enabled;
        if (importAllButton != null) importAllButton.active = enabled;
    }

    private void setStatus(String message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        if (paths == null || paths.isEmpty()) return;

        Path chosen = paths.get(0);
        if (paths.size() > 1 && Files.isRegularFile(chosen) && chosen.getParent() != null) {
            boolean allImages = paths.stream()
                    .allMatch(p -> Files.isRegularFile(p) && MangaConverter.isSupportedImage(p.getFileName().toString()));
            if (allImages) {
                chosen = chosen.getParent();
            }
        }

        this.pathValue = chosen.toAbsolutePath().toString();
        this.titleValue = MangaConverter.deriveDefaultTitle(chosen);
        this.activeTab = Tab.CREATE;
        setStatus("Loaded dropped source: " + chosen.getFileName() + " — ready to bind!", 0xFF88E0A0);
        rebuildWidgets();
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xCC0D1018);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        this.extractBackground(graphics, mouseX, mouseY, partialTick);

        int panelX = (this.width - PANEL_WIDTH) / 2;
        int panelY = Math.max(10, (this.height - PANEL_HEIGHT) / 2);

        graphics.fill(panelX - 2, panelY - 2, panelX + PANEL_WIDTH + 2, panelY + PANEL_HEIGHT + 2, 0xFF3E4C66);
        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, 0xF0171B26);

        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + 21, 0xFF232B3D);
        graphics.centeredText(this.font, "Mag Book — Auto PDF, Manga & Image to Book Converter",
                panelX + PANEL_WIDTH / 2, panelY + 6, 0xFFF5E6C8);

        renderMaterialBanner(graphics, panelX + 10, panelY + 49, PANEL_WIDTH - 20);

        if (activeTab == Tab.CREATE) {
            renderCreateTabLabels(graphics, panelX, panelY);
        } else {
            renderLibraryTabRows(graphics, panelX, panelY);
        }

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void renderMaterialBanner(GuiGraphicsExtractor graphics, int x, int y, int w) {
        boolean serverSupported = ClientBookActions.hasServerSupport();
        boolean paper = ClientBookActions.isPaperServer();
        boolean creative = ClientBookActions.isCreative();
        String bannerText;
        int bgColor;
        int textColor;

        if (!serverSupported) {
            int quills = ClientBookActions.countHotbarBookAndQuills();
            boolean cloud = com.mangabook.client.CloudBackendClient.isEnabled();
            if (quills > 0) {
                bannerText = cloud
                        ? ("Cloud HD Sync: " + quills + " Book & Quill(s) in hotbar • Friends read HD without plugin!")
                        : ("Vanilla Multiplayer: " + quills + " Book & Quill(s) in hotbar • Writes Braille + HD!");
                bgColor = 0xFF1A2A38;
                textColor = 0xFF8CE0FF;
            } else {
                bannerText = cloud
                        ? "Cloud HD Sync Ready: Put a Book & Quill in your hotbar (slots 1-9)!"
                        : "Vanilla Multiplayer: Put a Book & Quill in your hotbar (slots 1-9)!";
                bgColor = 0xFF332022;
                textColor = 0xFFFF9688;
            }
        } else if (paper) {
            if (creative) {
                bannerText = "Paper Server Connected (Creative) — Full HD Manga Books & Sharing!";
                bgColor = 0xFF1C2D2B;
                textColor = 0xFF8CE6C2;
            } else {
                int paperBlanks = ClientBookActions.countPaperBlankBooks();
                if (paperBlanks > 0) {
                    bannerText = "Paper Server: " + paperBlanks + " Blank Manga Book / Quill(s) ready • Full HD Sync!";
                    bgColor = 0xFF1D2B22;
                    textColor = 0xFF90E8A0;
                } else {
                    bannerText = "Paper Server: 0 Blank Books — Craft Book + Ink Sac + Paper (or Book & Quill)";
                    bgColor = 0xFF332022;
                    textColor = 0xFFFF9688;
                }
            }
        } else if (creative) {
            bannerText = "Creative Mode — Unlimited free book binding & reading";
            bgColor = 0xFF1C2D2B;
            textColor = 0xFF8CE6C2;
        } else {
            int blanks = ClientBookActions.countBlankBooks();
            int vanillaMats = ClientBookActions.countVanillaMaterials();
            if (activeTab == Tab.CREATE && vanillaMode) {
                if (vanillaMats > 0) {
                    bannerText = "Survival: " + vanillaMats + " Blank Book / Book & Quill ready (1 per volume)";
                    bgColor = 0xFF1D2B22;
                    textColor = 0xFF90E8A0;
                } else {
                    bannerText = "Survival: 0 Book & Quills / Blank Books — Craft: Book + Ink Sac + Paper";
                    bgColor = 0xFF332022;
                    textColor = 0xFFFF9688;
                }
            } else {
                if (blanks > 0) {
                    bannerText = "Survival: " + blanks + " Blank Manga Book(s) ready • Clone via Crafting Table";
                    bgColor = 0xFF1D2B22;
                    textColor = 0xFF90E8A0;
                } else {
                    bannerText = "Survival: 0 Blank Manga Books — Craft with Book + Ink Sac + Paper";
                    bgColor = 0xFF332022;
                    textColor = 0xFFFF9688;
                }
            }
        }

        graphics.fill(x, y, x + w, y + 14, bgColor);
        graphics.text(this.font, clipText(bannerText, w - 8), x + 4, y + 3, textColor);
    }

    private void renderCreateTabLabels(GuiGraphicsExtractor graphics, int panelX, int panelY) {
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;
        int halfW = (w - 8) / 2;

        graphics.text(this.font, "Path (or Drag & Drop .pdf, .cbz, .zip, folder, image):", x, panelY + 67, 0xFFD0DAE8);
        graphics.text(this.font, "Book Title:", x, panelY + 101, 0xFFD0DAE8);
        graphics.text(this.font, "Author:", x + halfW + 8, panelY + 101, 0xFFD0DAE8);

        int barY = panelY + 212;
        graphics.fill(x, barY, x + w, barY + 6, 0xFF262E40);
        if (converting || progressDone > 0) {
            float ratio = Math.max(0f, Math.min(1f, (float) progressDone / Math.max(1, progressTotal)));
            int fillW = (int) (w * ratio);
            graphics.fill(x, barY, x + fillW, barY + 6, converting ? 0xFF4CA8FF : 0xFF48D18A);
        }

        String clippedStatus = clipText(statusMessage, w);
        graphics.text(this.font, clippedStatus, x, barY + 10, statusColor);
    }

    private void renderLibraryTabRows(GuiGraphicsExtractor graphics, int panelX, int panelY) {
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;
        int startY = panelY + 72;
        int rowHeight = 28;
        boolean creative = ClientBookActions.isCreative();

        if (libraryBooks.isEmpty()) {
            graphics.centeredText(this.font, "No books converted yet!",
                    panelX + PANEL_WIDTH / 2, panelY + 124, 0xFFB8C4D4);
            graphics.centeredText(this.font, "Use 'Create Book' to bind a .cbz, folder, or image!",
                    panelX + PANEL_WIDTH / 2, panelY + 140, 0xFF7D8B9E);
        } else {
            int end = Math.min(libraryBooks.size(), libraryOffset + LIBRARY_ROWS_PER_PAGE);
            for (int i = libraryOffset; i < end; i++) {
                MangaBookData book = libraryBooks.get(i);
                int rowY = startY + (i - libraryOffset) * rowHeight;

                graphics.fill(x, rowY, x + w, rowY + rowHeight - 2, (i % 2 == 0) ? 0xFF1F2636 : 0xFF1B2130);
                String titleClipped = clipText(book.title(), 160);
                graphics.text(this.font, titleClipped, x + 6, rowY + 4, 0xFFF5E6C8);

                boolean carried = creative || ClientBookActions.hasPhysicalBookInInventory(book.bookId());
                String badge = creative ? "" : (carried ? " • In Bag" : " • Not Carried");
                String meta = book.pageCount() + "p • " + (book.rightToLeft() ? "RTL" : "LTR") + badge;
                graphics.text(this.font, clipText(meta, 160), x + 6, rowY + 15, carried ? 0xFF8FA3BF : 0xFF787E8C);
            }
        }

        String clippedStatus = clipText(statusMessage, w);
        graphics.text(this.font, clippedStatus, x, panelY + PANEL_HEIGHT - 40, statusColor);
    }

    private String clipText(String text, int maxWidth) {
        if (text == null) return "";
        if (this.font.width(text) <= maxWidth) return text;
        String ellipsis = "...";
        int targetW = maxWidth - this.font.width(ellipsis);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            sb.append(text.charAt(i));
            if (this.font.width(sb.toString()) > targetW) {
                sb.setLength(Math.max(0, sb.length() - 1));
                break;
            }
        }
        return sb + ellipsis;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
