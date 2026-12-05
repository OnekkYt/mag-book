package com.mangabook.client.gui;

import com.mangabook.client.ClientBookActions;
import com.mangabook.client.CloudBackendClient;
import com.mangabook.client.MangaBookClient;
import com.mangabook.client.sandbox.HtmlBookEngine;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.converter.CodeSyntaxHighlighter;
import com.mangabook.converter.ConversionOptions;
import com.mangabook.converter.MangaConverter;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import net.minecraft.world.item.ItemStack;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Mag Book v2 Creator, Code Editor & Library Screen.
 * Supports:
 *  - Media / Books tab: .mp4 videos (20 MB normal / 1024 MB (1 GB) VIP), .pdf, .cbz/.zip, folders, images
 *  - Code Editor tab: write/paste/drop PHP, Java, Python, JS, HTML, CSS, SQL, JSON, C++, Text
 *  - Library tab: browse & open all v2 books (Pages, MP4 Videos, Code Books)
 *  - Dedicated Cancel button to abort conversions, uploads, or multi-book signing anytime
 */
public class MangaCreatorScreen extends Screen {
    public enum Tab {
        CREATE,
        CODE,
        LIBRARY
    }

    private static final int PANEL_WIDTH = 412;
    private static final int PANEL_HEIGHT = 276;
    private static final int LIBRARY_ROWS_PER_PAGE = 5;

    private static final String DEFAULT_PHP_SNIPPET =
            "<?php\n$player = mc_player();\necho \"<h1>Hello $player!</h1>\";\necho \"<p>Position: \" . mc_pos() . \"</p>\";\n"
            + "echo \"<p id='cnt'>Clicks: 0</p>\";\n?>\n"
            + "<button onclick=\"add()\">Click Me!</button>\n"
            + "<script>\nlet n = 0;\nfunction add() {\n  n++;\n  document.getElementById('cnt').textContent = 'Clicks: ' + n;\n}\n</script>";
    private static final String DEFAULT_HTML_SNIPPET =
            "<style>h1 { color: gold; } .card { background-color: #161b22; }</style>\n"
            + "<h1>Interactive Book!</h1>\n"
            + "<p id=\"msg\" class=\"card\">Click the button below!</p>\n"
            + "<button onclick=\"roll()\">Roll Dice</button>\n"
            + "<script>\nfunction roll() {\n  let r = Math.floor(Math.random() * 6) + 1;\n  document.getElementById('msg').textContent = 'You rolled: ' + r;\n}\n</script>";
    private static final String DEFAULT_JS_SNIPPET =
            "console.log('Hello ' + mc.player + '!');\nfor (let i = 1; i <= 5; i++) {\n  console.log('Step #' + i + ' -> ' + (i * i));\n}";

    private Tab activeTab;

    // Media / Books state
    private String pathValue = "";
    private String titleValue = "";
    private String authorValue = "";
    private boolean vanillaMode = false;
    private boolean rightToLeft = true;
    private boolean twoPageSpread = true;
    private boolean autoSplitTall = true;
    private boolean autoSplitWide = false;
    private boolean trimMargins = false;

    // Code Editor state
    private String codeTitleValue = "My PHP Script";
    private String codeLanguage = "php";
    private String codeBodyValue = DEFAULT_PHP_SNIPPET;

    private volatile boolean converting = false;
    private volatile int progressDone = 0;
    private volatile int progressTotal = 1;
    private volatile String statusMessage = "Drag & drop .mp4, .pdf, .cbz/.zip, images, or .php code files!";
    private volatile int statusColor = 0xFFB8C4D4;

    private EditBox pathBox;
    private EditBox titleBox;
    private EditBox authorBox;
    private EditBox codeTitleBox;
    private MultiLineEditBox codeEditBox;
    private Button formatButton;
    private Button convertButton;
    private Button importAllButton;
    private Button writeCodeButton;
    private Button testRunCodeButton;
    private Button cancelButton;

    private List<MangaBookData> libraryBooks = List.of();
    private int libraryOffset = 0;

    public MangaCreatorScreen(Tab initialTab) {
        super(Component.literal("Mag Book v2 — Creator & Code Editor"));
        this.activeTab = initialTab;
        this.authorValue = ClientBookActions.getPlayerName();
        CloudBackendClient.refreshVipInfoAsync();
    }

    /**
     * Opens directly on the Code Editor tab pre-filled with existing code (used by CodeBookReaderScreen "Edit Copy").
     */
    public MangaCreatorScreen(String initialTitle, String initialLanguage, String initialCode) {
        this(Tab.CODE);
        this.codeTitleValue = (initialTitle == null || initialTitle.isBlank()) ? "Edited Code" : initialTitle;
        this.codeLanguage = (initialLanguage == null || initialLanguage.isBlank()) ? "php" : initialLanguage.toLowerCase(Locale.ROOT);
        this.codeBodyValue = (initialCode == null || initialCode.isBlank()) ? DEFAULT_PHP_SNIPPET : initialCode;
    }

    @Override
    protected void init() {
        super.init();
        int panelX = (this.width - PANEL_WIDTH) / 2;
        int panelY = Math.max(8, (this.height - PANEL_HEIGHT) / 2);

        Button createTabBtn = this.addRenderableWidget(Button.builder(Component.literal("Media / Books"), b -> {
            if (activeTab != Tab.CREATE) {
                activeTab = Tab.CREATE;
                rebuildWidgets();
            }
        }).bounds(panelX + 10, panelY + 24, 96, 20).build());
        createTabBtn.active = (activeTab != Tab.CREATE);

        Button codeTabBtn = this.addRenderableWidget(Button.builder(Component.literal("Code Editor"), b -> {
            if (activeTab != Tab.CODE) {
                activeTab = Tab.CODE;
                rebuildWidgets();
            }
        }).bounds(panelX + 110, panelY + 24, 88, 20).build());
        codeTabBtn.active = (activeTab != Tab.CODE);

        Button libraryTabBtn = this.addRenderableWidget(Button.builder(Component.literal("Library"), b -> {
            if (activeTab != Tab.LIBRARY) {
                activeTab = Tab.LIBRARY;
                libraryOffset = 0;
                rebuildWidgets();
            }
        }).bounds(panelX + 202, panelY + 24, 68, 20).build());
        libraryTabBtn.active = (activeTab != Tab.LIBRARY);

        this.addRenderableWidget(Button.builder(Component.literal("Import Folder"), b -> {
            Path importDir = BookStorage.getImportDir();
            Util.getPlatform().openPath(importDir);
            setStatus("Opened: " + importDir, 0xFF88E0A0);
        }).bounds(panelX + PANEL_WIDTH - 104, panelY + 24, 94, 20).build());

        this.convertButton = null;
        this.importAllButton = null;
        this.writeCodeButton = null;
        this.testRunCodeButton = null;

        if (activeTab == Tab.CREATE) {
            initCreateTab(panelX, panelY);
        } else if (activeTab == Tab.CODE) {
            initCodeTab(panelX, panelY);
        } else {
            initLibraryTab(panelX, panelY);
        }

        // Dedicated Cancel button (always visible in footer, enabled while any operation is running)
        int footerY = panelY + PANEL_HEIGHT - 26;
        this.cancelButton = this.addRenderableWidget(Button.builder(Component.literal("Cancel"), b -> {
            if (converting || ClientBookActions.isOperationRunning()) {
                ClientBookActions.cancelCurrentOperation();
                setStatus("Cancelling current operation...", 0xFFFFB066);
                b.active = false;
            }
        }).bounds(panelX + PANEL_WIDTH - 114, footerY, 52, 20).build());
        this.cancelButton.active = converting || ClientBookActions.isOperationRunning();

        this.addRenderableWidget(Button.builder(Component.literal("Close"), b -> this.onClose())
                .bounds(panelX + PANEL_WIDTH - 58, footerY, 48, 20).build());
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
            formatLabel = "Format: HD Book (Paper)";
        } else {
            formatLabel = "Format: " + (vanillaMode ? "Vanilla Pixel Book" : "HD Mag Book v2");
        }
        this.formatButton = this.addRenderableWidget(Button.builder(
                Component.literal(formatLabel),
                b -> {
                    if (!ClientBookActions.hasServerSupport() || ClientBookActions.isPaperServer()) return;
                    vanillaMode = !vanillaMode;
                    b.setMessage(Component.literal("Format: " + (vanillaMode ? "Vanilla Pixel Book" : "HD Mag Book v2")));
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
        ).bounds(x, actionY, 146, 20).build());

        this.importAllButton = this.addRenderableWidget(Button.builder(
                getImportAllButtonLabel(),
                b -> startBatchImport()
        ).bounds(x + 150, actionY, 130, 20).build());

        refreshActionButtonLabels();
    }

    private void initCodeTab(int panelX, int panelY) {
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;

        this.codeTitleBox = new EditBox(this.font, x, panelY + 76, w - 122, 18, Component.literal("Code Title"));
        this.codeTitleBox.setMaxLength(80);
        this.codeTitleBox.setValue(this.codeTitleValue);
        this.codeTitleBox.setResponder(val -> this.codeTitleValue = val);
        this.addRenderableWidget(this.codeTitleBox);

        this.addRenderableWidget(Button.builder(
                Component.literal("Lang: " + codeLanguage.toUpperCase(Locale.ROOT)),
                b -> {
                    boolean wasDefault = codeBodyValue.equals(DEFAULT_PHP_SNIPPET)
                            || codeBodyValue.equals(DEFAULT_HTML_SNIPPET)
                            || codeBodyValue.equals(DEFAULT_JS_SNIPPET);
                    int idx = CodeSyntaxHighlighter.LANGUAGES.indexOf(codeLanguage);
                    codeLanguage = CodeSyntaxHighlighter.LANGUAGES.get((idx + 1) % CodeSyntaxHighlighter.LANGUAGES.size());
                    b.setMessage(Component.literal("Lang: " + codeLanguage.toUpperCase(Locale.ROOT)));
                    if (wasDefault) {
                        if (codeLanguage.equals("php")) codeBodyValue = DEFAULT_PHP_SNIPPET;
                        else if (codeLanguage.equals("html")) codeBodyValue = DEFAULT_HTML_SNIPPET;
                        else if (codeLanguage.equals("js")) codeBodyValue = DEFAULT_JS_SNIPPET;
                        if (this.codeEditBox != null) this.codeEditBox.setValue(codeBodyValue);
                    }
                    if (this.testRunCodeButton != null) {
                        this.testRunCodeButton.active = HtmlBookEngine.isExecutableLanguage(codeLanguage);
                    }
                }).bounds(x + w - 116, panelY + 75, 74, 20).build());

        this.addRenderableWidget(Button.builder(Component.literal("Clear"), b -> {
            this.codeBodyValue = "";
            if (this.codeEditBox != null) this.codeEditBox.setValue("");
        }).bounds(x + w - 38, panelY + 75, 38, 20).build());

        int editorY = panelY + 100;
        int editorH = 114;
        this.codeEditBox = MultiLineEditBox.builder()
                .setX(x)
                .setY(editorY)
                .setPlaceholder(Component.literal("Write or paste PHP / HTML / JS code (or drag & drop a file)..."))
                .build(this.font, w, editorH, Component.literal("Code Editor"));
        this.codeEditBox.setCharacterLimit(65536);
        this.codeEditBox.setValue(this.codeBodyValue);
        this.codeEditBox.setValueListener(val -> this.codeBodyValue = val);
        this.addRenderableWidget(this.codeEditBox);

        int actionY = panelY + PANEL_HEIGHT - 26;
        String btnLabel = ClientBookActions.hasServerSupport()
                ? (ClientBookActions.isCreative() ? "Create Code Book" : "Bind Code Book (1)")
                : "Write Code to Quill";
        this.writeCodeButton = this.addRenderableWidget(Button.builder(
                Component.literal(btnLabel),
                b -> startCodeBookCreation()
        ).bounds(x, actionY, 144, 20).build());
        this.writeCodeButton.active = !converting;

        this.testRunCodeButton = this.addRenderableWidget(Button.builder(
                Component.literal("Test Run"),
                b -> {
                    String currentCode = (codeEditBox != null) ? codeEditBox.getValue() : codeBodyValue;
                    this.codeBodyValue = currentCode;
                    String t = codeTitleValue.isBlank() ? (codeLanguage.toUpperCase(Locale.ROOT) + " Preview") : codeTitleValue.trim();
                    this.minecraft.gui.setScreen(new CodeBookReaderScreen(t, codeLanguage, currentCode, this));
                }
        ).bounds(x + 148, actionY, 68, 20).build());
        this.testRunCodeButton.active = HtmlBookEngine.isExecutableLanguage(codeLanguage);
    }

    private Component getConvertButtonLabel() {
        if (!ClientBookActions.hasServerSupport()) {
            return Component.literal("Write to Book & Quill");
        }
        if (ClientBookActions.isCreative()) {
            return Component.literal("Convert & Get Book");
        }
        if (ClientBookActions.isPaperServer()) {
            return Component.literal("Bind Book (1 Blank)");
        }
        return Component.literal(vanillaMode ? "Print Vanilla (1)" : "Bind Book (1 Blank)");
    }

    private Component getImportAllButtonLabel() {
        if (!ClientBookActions.hasServerSupport()) {
            return Component.literal("Write All Quills");
        }
        if (ClientBookActions.isCreative()) {
            return Component.literal("Import All Folder");
        }
        return Component.literal("Bind All Folder");
    }

    private void refreshActionButtonLabels() {
        boolean busy = converting || ClientBookActions.isOperationRunning();
        if (convertButton != null) {
            convertButton.setMessage(getConvertButtonLabel());
            convertButton.active = !busy;
        }
        if (importAllButton != null) {
            importAllButton.setMessage(getImportAllButtonLabel());
            importAllButton.active = !busy;
        }
        if (writeCodeButton != null) {
            writeCodeButton.active = !busy;
        }
        if (cancelButton != null) {
            cancelButton.active = busy;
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
        int rowHeight = 29;

        int end = Math.min(libraryBooks.size(), libraryOffset + LIBRARY_ROWS_PER_PAGE);
        for (int i = libraryOffset; i < end; i++) {
            MangaBookData book = libraryBooks.get(i);
            int rowY = startY + (i - libraryOffset) * rowHeight;

            String openLabel = book.isVideo() ? "Play" : "Open";
            this.addRenderableWidget(Button.builder(Component.literal(openLabel), b -> {
                if (creative || ClientBookActions.hasPhysicalBookInInventory(book.bookId())) {
                    this.minecraft.gui.setScreen(MangaBookClient.createReaderScreen(book, ItemStack.EMPTY));
                } else {
                    setStatus(serverSupported
                            ? "Carry this Mag Book v2 in your inventory (or click Bind) to open in Survival!"
                            : "Write this book to a Book & Quill (or carry it) to open in Survival!", 0xFFFFB066);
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
                String bindLabel = creative ? "Give Book" : "Bind (1)";
                this.addRenderableWidget(Button.builder(Component.literal(bindLabel), b -> {
                    ClientBookActions.giveExistingBook(book, false,
                            msg -> setStatus(msg, 0xFF88E0A0),
                            err -> setStatus(err, 0xFFFF7777));
                }).bounds(panelX + PANEL_WIDTH - 158, rowY + 3, 104, 20).build());
            } else {
                this.addRenderableWidget(Button.builder(Component.literal("Write Quill"), b -> {
                    converting = true;
                    refreshActionButtonLabels();
                    setStatus("Writing '" + book.title() + "' to hotbar Book & Quill...", 0xFFFFE088);
                    ClientBookActions.giveExistingBook(book, true,
                            msg -> {
                                converting = false;
                                refreshActionButtonLabels();
                                setStatus(msg, 0xFF88E0A0);
                            },
                            err -> {
                                converting = false;
                                refreshActionButtonLabels();
                                setStatus(err, 0xFFFF7777);
                            });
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
        }).bounds(x, navY, 50, 20).build());
        upBtn.active = libraryOffset > 0;

        Button downBtn = this.addRenderableWidget(Button.builder(Component.literal("Next"), b -> {
            libraryOffset = Math.min(maxOffset, libraryOffset + LIBRARY_ROWS_PER_PAGE);
            rebuildWidgets();
        }).bounds(x + 54, navY, 50, 20).build());
        downBtn.active = libraryOffset + LIBRARY_ROWS_PER_PAGE < libraryBooks.size();

        this.addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> rebuildWidgets())
                .bounds(x + 110, navY, 60, 20).build());
    }

    private void startSingleConversion() {
        if (converting) return;

        String cleaned = stripQuotes(pathValue);
        if (cleaned.isBlank()) {
            setStatus("Please enter a path or drag & drop a .mp4, .pdf, .cbz, folder, or image!", 0xFFFF9966);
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

        // If user dropped or typed a code file here, load it straight into Code Editor
        if (Files.isRegularFile(source) && CodeSyntaxHighlighter.isSupportedCodeFile(source.getFileName().toString())) {
            loadCodeFileIntoEditor(source);
            return;
        }

        converting = true;
        progressDone = 0;
        progressTotal = 1;
        refreshActionButtonLabels();
        setStatus(MangaConverter.isSupportedVideo(source.getFileName().toString())
                ? "Preparing MP4 upload..." : "Starting conversion...", 0xFFFFE088);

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
                    refreshActionButtonLabels();
                    String kind = data.isVideo() ? "MP4 Media Book" : "Mag Book v2";
                    setStatus("Created " + kind + ": " + data.title() + "! Right-click to open.", 0xFF88E0A0);
                },
                err -> {
                    converting = false;
                    refreshActionButtonLabels();
                    setStatus(err.startsWith("Cancelled") ? err : ("Error: " + err), 0xFFFF7777);
                }
        );
    }

    private void startCodeBookCreation() {
        if (converting) return;
        String code = (codeEditBox != null) ? codeEditBox.getValue() : codeBodyValue;
        this.codeBodyValue = code;
        if (code == null || code.isBlank()) {
            setStatus("Write or paste some code first!", 0xFFFF9966);
            return;
        }

        converting = true;
        progressDone = 0;
        progressTotal = 3;
        refreshActionButtonLabels();
        setStatus("Creating " + codeLanguage.toUpperCase(Locale.ROOT) + " code book...", 0xFFFFE088);

        String finalTitle = codeTitleValue.isBlank() ? (codeLanguage.toUpperCase(Locale.ROOT) + " Script") : codeTitleValue.trim();
        String finalAuthor = authorValue.isBlank() ? ClientBookActions.getPlayerName() : authorValue.trim();

        ClientBookActions.createAndGiveCodeBook(
                finalTitle,
                finalAuthor,
                codeLanguage,
                code,
                vanillaMode,
                (done, total, msg) -> {
                    progressDone = done;
                    progressTotal = Math.max(1, total);
                    statusMessage = msg;
                    statusColor = 0xFFFFE088;
                },
                data -> {
                    converting = false;
                    progressDone = progressTotal;
                    refreshActionButtonLabels();
                    setStatus("Created Code Book (" + codeLanguage.toUpperCase(Locale.ROOT) + "): " + data.title() + "! Vanilla players can read it too!", 0xFF88E0A0);
                },
                err -> {
                    converting = false;
                    refreshActionButtonLabels();
                    setStatus(err.startsWith("Cancelled") ? err : ("Error: " + err), 0xFFFF7777);
                }
        );
    }

    private void startBatchImport() {
        if (converting) return;
        converting = true;
        progressDone = 0;
        progressTotal = 1;
        refreshActionButtonLabels();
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
                    refreshActionButtonLabels();
                    setStatus(msg, 0xFF88E0A0);
                },
                err -> {
                    converting = false;
                    refreshActionButtonLabels();
                    setStatus(err, 0xFFFF7777);
                }
        );
    }

    private void loadCodeFileIntoEditor(Path file) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.length() > 65000) {
                text = text.substring(0, 65000);
            }
            this.codeTitleValue = MangaConverter.deriveDefaultTitle(file);
            this.codeLanguage = CodeSyntaxHighlighter.detectLanguageFromFilename(file.getFileName().toString());
            this.codeBodyValue = text;
            this.activeTab = Tab.CODE;
            setStatus("Loaded code file: " + file.getFileName() + " (" + codeLanguage.toUpperCase(Locale.ROOT) + ")", 0xFF88E0A0);
            rebuildWidgets();
        } catch (Exception e) {
            setStatus("Failed reading code file: " + e.getMessage(), 0xFFFF7777);
        }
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
        if (Files.isRegularFile(chosen) && CodeSyntaxHighlighter.isSupportedCodeFile(chosen.getFileName().toString())) {
            loadCodeFileIntoEditor(chosen);
            return;
        }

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
        setStatus("Loaded: " + chosen.getFileName() + " — ready to create Mag Book v2!", 0xFF88E0A0);
        rebuildWidgets();
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xCC0D1018);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        this.extractBackground(graphics, mouseX, mouseY, partialTick);

        if (cancelButton != null) {
            cancelButton.active = converting || ClientBookActions.isOperationRunning();
        }

        int panelX = (this.width - PANEL_WIDTH) / 2;
        int panelY = Math.max(8, (this.height - PANEL_HEIGHT) / 2);

        graphics.fill(panelX - 2, panelY - 2, panelX + PANEL_WIDTH + 2, panelY + PANEL_HEIGHT + 2, 0xFF3E4C66);
        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + PANEL_HEIGHT, 0xF0171B26);

        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + 20, 0xFF232B3D);
        graphics.centeredText(this.font, "Mag Book v2 — MP4 Video, PDF, Manga & Code Books",
                panelX + PANEL_WIDTH / 2, panelY + 6, 0xFFF5E6C8);

        renderMaterialBanner(graphics, panelX + 10, panelY + 48, PANEL_WIDTH - 20);

        if (activeTab == Tab.CREATE) {
            renderCreateTabLabels(graphics, panelX, panelY);
        } else if (activeTab == Tab.CODE) {
            renderCodeTabLabels(graphics, panelX, panelY);
        } else {
            renderLibraryTabRows(graphics, panelX, panelY);
        }

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void renderMaterialBanner(GuiGraphicsExtractor graphics, int x, int y, int w) {
        boolean serverSupported = ClientBookActions.hasServerSupport();
        boolean paper = ClientBookActions.isPaperServer();
        boolean creative = ClientBookActions.isCreative();
        String playerName = ClientBookActions.getPlayerName();
        boolean vip = CloudBackendClient.isPlayerVip(playerName);
        int mp4Limit = CloudBackendClient.getMp4LimitMb(playerName);
        String mp4Badge = " • MP4: " + mp4Limit + "MB" + (vip ? " (VIP)" : "");

        String bannerText;
        int bgColor;
        int textColor;

        if (!serverSupported) {
            int quills = ClientBookActions.countHotbarBookAndQuills();
            if (quills > 0) {
                bannerText = "Cloud v2: " + quills + " Book & Quill(s) in hotbar" + mp4Badge;
                bgColor = 0xFF1A2A38;
                textColor = 0xFF8CE0FF;
            } else {
                bannerText = "Put a Book & Quill in your hotbar (slots 1-9)!" + mp4Badge;
                bgColor = 0xFF332022;
                textColor = 0xFFFF9688;
            }
        } else if (paper) {
            if (creative) {
                bannerText = "Paper Server v2 (Creative)" + mp4Badge;
                bgColor = 0xFF1C2D2B;
                textColor = 0xFF8CE6C2;
            } else {
                int paperBlanks = ClientBookActions.countPaperBlankBooks();
                if (paperBlanks > 0) {
                    bannerText = "Paper v2: " + paperBlanks + " Blank Book / Quill(s) ready" + mp4Badge;
                    bgColor = 0xFF1D2B22;
                    textColor = 0xFF90E8A0;
                } else {
                    bannerText = "Paper v2: 0 Blank Books — Craft Book+Ink+Paper (or Quill)" + mp4Badge;
                    bgColor = 0xFF332022;
                    textColor = 0xFFFF9688;
                }
            }
        } else if (creative) {
            bannerText = "Creative Mode (v2)" + mp4Badge;
            bgColor = 0xFF1C2D2B;
            textColor = 0xFF8CE6C2;
        } else {
            int blanks = ClientBookActions.countBlankBooks();
            if (blanks > 0) {
                bannerText = "Survival v2: " + blanks + " Blank Mag Book(s) ready" + mp4Badge;
                bgColor = 0xFF1D2B22;
                textColor = 0xFF90E8A0;
            } else {
                bannerText = "Survival v2: 0 Blank Mag Books (Book + Ink Sac + Paper)" + mp4Badge;
                bgColor = 0xFF332022;
                textColor = 0xFFFF9688;
            }
        }

        graphics.fill(x, y, x + w, y + 14, bgColor);
        graphics.text(this.font, clipText(bannerText, w - 8), x + 4, y + 3, textColor);
    }

    private void renderCreateTabLabels(GuiGraphicsExtractor graphics, int panelX, int panelY) {
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;
        int halfW = (w - 8) / 2;

        graphics.text(this.font, "Path or Drag & Drop (.mp4, .pdf, .cbz, .zip, folder, image):", x, panelY + 67, 0xFFD0DAE8);
        graphics.text(this.font, "Book Title:", x, panelY + 101, 0xFFD0DAE8);
        graphics.text(this.font, "Author:", x + halfW + 8, panelY + 101, 0xFFD0DAE8);

        renderProgressAndStatus(graphics, x, panelY + 214, w);
    }

    private void renderCodeTabLabels(GuiGraphicsExtractor graphics, int panelX, int panelY) {
        int x = panelX + 12;
        int w = PANEL_WIDTH - 24;
        graphics.text(this.font, "Code Book Title (readable even by players without the mod!):", x, panelY + 65, 0xFFD0DAE8);
        renderProgressAndStatus(graphics, x, panelY + 220, w);
    }

    private void renderProgressAndStatus(GuiGraphicsExtractor graphics, int x, int barY, int w) {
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
        int rowHeight = 29;
        boolean creative = ClientBookActions.isCreative();

        if (libraryBooks.isEmpty()) {
            graphics.centeredText(this.font, "No Mag Book v2 books yet!",
                    panelX + PANEL_WIDTH / 2, panelY + 124, 0xFFB8C4D4);
            graphics.centeredText(this.font, "Use 'Media / Books' or 'Code Editor' to create one!",
                    panelX + PANEL_WIDTH / 2, panelY + 140, 0xFF7D8B9E);
        } else {
            int end = Math.min(libraryBooks.size(), libraryOffset + LIBRARY_ROWS_PER_PAGE);
            for (int i = libraryOffset; i < end; i++) {
                MangaBookData book = libraryBooks.get(i);
                int rowY = startY + (i - libraryOffset) * rowHeight;

                graphics.fill(x, rowY, x + w, rowY + rowHeight - 2, (i % 2 == 0) ? 0xFF1F2636 : 0xFF1B2130);
                String typeTag = book.isVideo() ? "[MP4] "
                        : (book.isCode() ? "[" + (book.codeLanguage() == null || book.codeLanguage().isBlank()
                        ? "CODE" : book.codeLanguage().toUpperCase(Locale.ROOT)) + "] " : "");
                String titleClipped = clipText(typeTag + book.title(), 180);
                graphics.text(this.font, titleClipped, x + 6, rowY + 4, 0xFFF5E6C8);

                boolean carried = creative || ClientBookActions.hasPhysicalBookInInventory(book.bookId());
                String badge = creative ? "" : (carried ? " • In Bag" : " • Not Carried");
                String meta = book.isVideo() ? ("MP4 Video" + badge)
                        : (book.isCode() ? ("Code Book" + badge)
                        : (book.pageCount() + "p • " + (book.rightToLeft() ? "RTL" : "LTR") + badge));
                graphics.text(this.font, clipText(meta, 180), x + 6, rowY + 15, carried ? 0xFF8FA3BF : 0xFF787E8C);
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
