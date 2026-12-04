package com.mangabook.client.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified interactive execution engine for PHP, HTML/CSS, and JavaScript books in Mag Book v2.1+.
 * - PHP executes through PhpSandboxInterpreter; if it outputs HTML, it feeds straight into the HTML+JS DOM!
 * - HTML parses headings, text, lists, cards/divs, inline styles, <style> CSS rules, <button onclick>,
 *   <a onclick/href>, <pre>/<code>, <hr>, and <script> blocks.
 * - JavaScript executes through JsSandboxInterpreter with live document.getElementById() DOM updates
 *   and interactive <button onclick="..."> click handling!
 */
public final class HtmlBookEngine implements JsSandboxInterpreter.DomBridge {
    private static final Pattern TAG_PATTERN = Pattern.compile(
            "<(/?)([a-zA-Z][a-zA-Z0-9-]*)([^>]*)>", Pattern.DOTALL
    );
    private static final Pattern ATTR_PATTERN = Pattern.compile(
            "([a-zA-Z0-9_-]+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+)))?"
    );
    private static final Pattern STYLE_BLOCK_PATTERN = Pattern.compile(
            "(?is)<style[^>]*>(.*?)</style>"
    );
    private static final Pattern SCRIPT_BLOCK_PATTERN = Pattern.compile(
            "(?is)<script[^>]*>(.*?)</script>"
    );
    private static final Pattern HTML_DETECT_PATTERN = Pattern.compile(
            "(?i)<\\s*(html|body|head|h[1-6]|p|div|span|b|strong|i|em|u|br|hr|ul|ol|li|button|input|a|table|tr|td|th|pre|code|style|script|center|blockquote|section|header|footer)\\b"
    );

    public enum BlockKind {
        HEADING1, HEADING2, HEADING3, TEXT, CODE_PRE, BUTTON, INPUT, RULE, LIST_ITEM, LINK
    }

    public static final class DomElement implements JsSandboxInterpreter.DomElementHandle {
        public final String tag;
        public final String id;
        public final String cssClass;
        public final BlockKind kind;
        public final String onclick;
        public final String href;
        public final Map<String, String> styles = new LinkedHashMap<>();
        public String text;
        public String value;
        public String placeholder = "";
        public boolean bold;
        public boolean centered;

        // Transient screen hit-box filled during rendering (for clickable buttons/links)
        public int hitX0, hitY0, hitX1, hitY1;

        public DomElement(String tag, String id, String cssClass, BlockKind kind, String text, String onclick, String href) {
            this.tag = tag;
            this.id = id == null ? "" : id;
            this.cssClass = cssClass == null ? "" : cssClass;
            this.kind = kind;
            this.text = text == null ? "" : text;
            this.value = this.text;
            this.onclick = onclick == null ? "" : onclick;
            this.href = href == null ? "" : href;
        }

        @Override
        public String getText() {
            return text;
        }

        @Override
        public void setText(String newText) {
            this.text = stripSimpleTags(newText == null ? "" : newText);
        }

        @Override
        public String getValue() {
            return value;
        }

        @Override
        public void setValue(String newValue) {
            this.value = newValue == null ? "" : newValue;
            this.text = this.value;
        }

        @Override
        public String getStyle(String prop) {
            return styles.getOrDefault(normalizeCssProp(prop), "");
        }

        @Override
        public void setStyle(String prop, String val) {
            if (prop != null && val != null) {
                styles.put(normalizeCssProp(prop), val.trim());
            }
        }
    }

    public interface McGiveHandler {
        void onGive(String material, int amount, String customName);
    }

    public interface McCommandHandler {
        void onCommand(String command, boolean logToConsole, Object callbackFn);
    }

    private final String language;
    private final JsSandboxInterpreter js;
    private final List<DomElement> elements = new ArrayList<>();
    private final Map<String, DomElement> elementsById = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> cssRules = new LinkedHashMap<>();
    private final List<String> plainOutputLines = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private String lastAlert = "";
    private McGiveHandler mcGiveHandler = null;
    private McCommandHandler mcCommandHandler = null;
    private int bodyBgColor = 0xFF0F141E;
    private int bodyTextColor = 0xFFE6EDF3;
    private boolean hasHtmlView = false;

    private HtmlBookEngine(String language, PhpSandboxInterpreter.RuntimeContext mcCtx) {
        this.language = language == null ? "php" : language.toLowerCase(Locale.ROOT);
        this.js = new JsSandboxInterpreter(this, mcCtx);
    }

    public static boolean isExecutableLanguage(String lang) {
        if (lang == null) return false;
        String l = lang.toLowerCase(Locale.ROOT);
        return l.equals("php") || l.equals("html") || l.equals("js");
    }

    public static HtmlBookEngine run(String language, String source, PhpSandboxInterpreter.RuntimeContext mcCtx) {
        return run(language, source, mcCtx, null, null);
    }

    public static HtmlBookEngine run(
            String language,
            String source,
            PhpSandboxInterpreter.RuntimeContext mcCtx,
            McGiveHandler giveHandler,
            McCommandHandler cmdHandler
    ) {
        String lang = (language == null || language.isBlank()) ? "php" : language.toLowerCase(Locale.ROOT);
        HtmlBookEngine engine = new HtmlBookEngine(lang, mcCtx);
        engine.mcGiveHandler = giveHandler;
        engine.mcCommandHandler = cmdHandler;
        String code = source == null ? "" : source;

        if (lang.equals("php")) {
            PhpSandboxInterpreter.ExecutionResult res = PhpSandboxInterpreter.execute(code, mcCtx);
            engine.errors.addAll(res.errors());
            String out = res.output();
            if (HTML_DETECT_PATTERN.matcher(out).find()) {
                engine.hasHtmlView = true;
                engine.parseAndRunHtml(out);
            } else {
                engine.appendPlainOutput(out);
            }
        } else if (lang.equals("html")) {
            engine.hasHtmlView = true;
            engine.parseAndRunHtml(code);
        } else if (lang.equals("js")) {
            engine.js.execute(code);
        } else {
            engine.appendPlainOutput(code);
        }

        return engine;
    }

    private void appendPlainOutput(String text) {
        if (text == null || text.isEmpty()) return;
        String norm = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String line : norm.split("\n", -1)) {
            plainOutputLines.add(line);
        }
    }

    private void parseAndRunHtml(String html) {
        // 1. Extract and parse <style> rules
        Matcher sm = STYLE_BLOCK_PATTERN.matcher(html);
        while (sm.find()) {
            parseCssBlock(sm.group(1));
        }
        String withoutStyle = sm.replaceAll("");

        // Apply body CSS if defined
        Map<String, String> bodyRule = cssRules.get("body");
        if (bodyRule != null) {
            Integer bg = parseColor(bodyRule.getOrDefault("background-color", bodyRule.get("background")));
            if (bg != null) bodyBgColor = bg;
            Integer fg = parseColor(bodyRule.get("color"));
            if (fg != null) bodyTextColor = fg;
        }

        // 2. Extract <script> blocks (executed AFTER DOM elements are built so getElementById works!)
        List<String> scripts = new ArrayList<>();
        Matcher scm = SCRIPT_BLOCK_PATTERN.matcher(withoutStyle);
        while (scm.find()) {
            scripts.add(scm.group(1));
        }
        String bodyHtml = scm.replaceAll("");
        // Strip <head>...</head> and <!-- comments -->
        bodyHtml = bodyHtml.replaceAll("(?is)<head[^>]*>.*?</head>", "");
        bodyHtml = bodyHtml.replaceAll("(?s)<!--.*?-->", "");

        // 3. Parse DOM elements
        parseHtmlFragment(bodyHtml);

        // 4. Execute <script> blocks in order
        for (String script : scripts) {
            js.execute(script);
        }
    }

    private void parseHtmlFragment(String html) {
        if (html == null || html.isBlank()) return;
        Matcher m = TAG_PATTERN.matcher(html);

        String activeBlockTag = "p";
        String activeId = "";
        String activeClass = "";
        String activeOnclick = "";
        String activeHref = "";
        Map<String, String> activeInlineStyles = new LinkedHashMap<>();
        boolean inPre = false;
        boolean inBold = false;
        boolean inCenter = false;
        int olCounter = 0;
        boolean inOl = false;

        StringBuilder buf = new StringBuilder();
        int lastEnd = 0;

        while (m.find()) {
            String between = html.substring(lastEnd, m.start());
            lastEnd = m.end();
            appendTextSegment(buf, between, inPre);

            boolean closing = "/".equals(m.group(1));
            String tag = m.group(2).toLowerCase(Locale.ROOT);
            Map<String, String> attrs = parseAttributes(m.group(3));

            if (tag.equals("body")) {
                if (!closing) {
                    Map<String, String> st = parseInlineStyle(attrs.get("style"));
                    Integer bg = parseColor(st.getOrDefault("background-color", st.get("background")));
                    if (bg != null) bodyBgColor = bg;
                    Integer fg = parseColor(st.get("color"));
                    if (fg != null) bodyTextColor = fg;
                }
                continue;
            }
            if (tag.equals("html") || tag.equals("meta") || tag.equals("title") || tag.equals("link") || tag.equals("doctype")) {
                continue;
            }
            if (tag.equals("br")) {
                buf.append('\n');
                continue;
            }
            if (tag.equals("hr")) {
                flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                elements.add(new DomElement("hr", "", "", BlockKind.RULE, "", "", ""));
                continue;
            }
            if (tag.equals("input")) {
                if (!closing) {
                    flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                    String inId = attrs.getOrDefault("id", "");
                    String inClass = attrs.getOrDefault("class", "");
                    String inVal = decodeHtmlEntities(attrs.getOrDefault("value", ""));
                    String inPh = decodeHtmlEntities(attrs.getOrDefault("placeholder", "Type here..."));
                    DomElement inputEl = new DomElement("input", inId, inClass, BlockKind.INPUT, inVal, "", "");
                    inputEl.value = inVal;
                    inputEl.placeholder = inPh;
                    inputEl.centered = inCenter;
                    applyRule(inputEl.styles, cssRules.get("input"));
                    if (!inClass.isEmpty()) {
                        for (String cls : inClass.split("\\s+")) {
                            applyRule(inputEl.styles, cssRules.get("." + cls));
                        }
                    }
                    if (!inId.isEmpty()) {
                        applyRule(inputEl.styles, cssRules.get("#" + inId));
                    }
                    applyRule(inputEl.styles, parseInlineStyle(attrs.get("style")));
                    Map<String, String> bRule = cssRules.get("body");
                    if ("center".equalsIgnoreCase(inputEl.styles.get("text-align"))
                            || (bRule != null && "center".equalsIgnoreCase(bRule.get("text-align")))) {
                        inputEl.centered = true;
                    }
                    elements.add(inputEl);
                    if (!inId.isEmpty()) {
                        elementsById.put(inId, inputEl);
                    }
                }
                continue;
            }
            if (tag.equals("b") || tag.equals("strong")) {
                inBold = !closing;
                continue;
            }
            if (tag.equals("center")) {
                if (closing) {
                    flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                    inCenter = false;
                } else {
                    flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                    inCenter = true;
                }
                continue;
            }
            if (tag.equals("ol")) {
                flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                inOl = !closing;
                olCounter = 0;
                continue;
            }
            if (tag.equals("ul")) {
                flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                inOl = false;
                continue;
            }

            if (isBlockOrInteractiveTag(tag)) {
                if (!closing) {
                    flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                    activeBlockTag = tag;
                    activeId = attrs.getOrDefault("id", "");
                    activeClass = attrs.getOrDefault("class", "");
                    activeOnclick = attrs.getOrDefault("onclick", "");
                    activeHref = attrs.getOrDefault("href", "");
                    activeInlineStyles = parseInlineStyle(attrs.get("style"));
                    if (tag.equals("pre") || tag.equals("code")) inPre = true;
                    if (tag.equals("li")) {
                        if (inOl) buf.append(++olCounter).append(". ");
                        else buf.append("• ");
                    }
                } else {
                    flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
                    if (tag.equals("pre") || tag.equals("code")) inPre = false;
                    activeBlockTag = "p";
                    activeId = "";
                    activeClass = "";
                    activeOnclick = "";
                    activeHref = "";
                    activeInlineStyles = new LinkedHashMap<>();
                }
            }
        }

        if (lastEnd < html.length()) {
            appendTextSegment(buf, html.substring(lastEnd), inPre);
        }
        flushElement(buf, activeBlockTag, activeId, activeClass, activeOnclick, activeHref, activeInlineStyles, inBold, inCenter);
    }

    private static boolean isBlockOrInteractiveTag(String tag) {
        return switch (tag) {
            case "h1", "h2", "h3", "h4", "h5", "h6", "p", "div", "span", "section", "header",
                 "footer", "blockquote", "li", "pre", "code", "button", "a", "tr", "td", "th" -> true;
            default -> false;
        };
    }

    private void appendTextSegment(StringBuilder buf, String seg, boolean preserveWhitespace) {
        if (seg == null || seg.isEmpty()) return;
        String decoded = decodeHtmlEntities(seg);
        if (preserveWhitespace) {
            buf.append(decoded);
        } else {
            String collapsed = decoded.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ");
            if (buf.isEmpty()) collapsed = collapsed.stripLeading();
            buf.append(collapsed);
        }
    }

    private void flushElement(
            StringBuilder buf,
            String tag,
            String id,
            String cssClass,
            String onclick,
            String href,
            Map<String, String> inlineStyles,
            boolean bold,
            boolean centered
    ) {
        String text = buf.toString();
        buf.setLength(0);
        if (!tag.equals("pre")) {
            text = text.trim();
        }
        // Keep elements with an id even if empty so JS document.getElementById(id) can populate them!
        if (text.isEmpty() && id.isEmpty() && !tag.equals("button")) {
            return;
        }
        BlockKind kind = switch (tag) {
            case "h1" -> BlockKind.HEADING1;
            case "h2" -> BlockKind.HEADING2;
            case "h3", "h4", "h5", "h6" -> BlockKind.HEADING3;
            case "pre", "code" -> BlockKind.CODE_PRE;
            case "button" -> BlockKind.BUTTON;
            case "li" -> BlockKind.LIST_ITEM;
            case "a" -> BlockKind.LINK;
            default -> BlockKind.TEXT;
        };

        DomElement el = new DomElement(tag, id, cssClass, kind, text, onclick, href);
        el.bold = bold || kind == BlockKind.HEADING1 || kind == BlockKind.HEADING2 || kind == BlockKind.HEADING3;
        el.centered = centered;

        // Merge CSS rules in specificity order: tag -> .class -> #id -> inline style
        applyRule(el.styles, cssRules.get(tag));
        if (!cssClass.isEmpty()) {
            for (String cls : cssClass.split("\\s+")) {
                applyRule(el.styles, cssRules.get("." + cls));
            }
        }
        if (!id.isEmpty()) {
            applyRule(el.styles, cssRules.get("#" + id));
        }
        applyRule(el.styles, inlineStyles);

        if ("center".equalsIgnoreCase(el.styles.get("text-align"))) {
            el.centered = true;
        }
        if ("bold".equalsIgnoreCase(el.styles.get("font-weight"))) {
            el.bold = true;
        }

        elements.add(el);
        if (!id.isEmpty()) {
            elementsById.put(id, el);
        }
    }

    private static void applyRule(Map<String, String> target, Map<String, String> rule) {
        if (rule != null) target.putAll(rule);
    }

    private void parseCssBlock(String css) {
        if (css == null || css.isBlank()) return;
        String clean = css.replaceAll("(?s)/\\*.*?\\*/", "");
        Pattern rulePat = Pattern.compile("([^{]+)\\{([^}]*)\\}");
        Matcher m = rulePat.matcher(clean);
        while (m.find()) {
            String selectors = m.group(1).trim();
            Map<String, String> decls = parseInlineStyle(m.group(2));
            for (String sel : selectors.split(",")) {
                String s = sel.trim().toLowerCase(Locale.ROOT);
                if (!s.isEmpty()) {
                    cssRules.computeIfAbsent(s, k -> new LinkedHashMap<>()).putAll(decls);
                }
            }
        }
    }

    private static Map<String, String> parseAttributes(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        Matcher m = ATTR_PATTERN.matcher(raw);
        while (m.find()) {
            String k = m.group(1).toLowerCase(Locale.ROOT);
            String v = m.group(2) != null ? m.group(2)
                    : (m.group(3) != null ? m.group(3)
                    : (m.group(4) != null ? m.group(4) : ""));
            map.put(k, decodeHtmlEntities(v));
        }
        return map;
    }

    private static Map<String, String> parseInlineStyle(String style) {
        Map<String, String> map = new LinkedHashMap<>();
        if (style == null || style.isBlank()) return map;
        for (String decl : style.split(";")) {
            int colon = decl.indexOf(':');
            if (colon > 0) {
                String k = normalizeCssProp(decl.substring(0, colon));
                String v = decl.substring(colon + 1).trim();
                if (!k.isEmpty() && !v.isEmpty()) map.put(k, v);
            }
        }
        return map;
    }

    private static String normalizeCssProp(String prop) {
        if (prop == null) return "";
        // Convert JS camelCase like backgroundColor -> background-color
        StringBuilder sb = new StringBuilder();
        for (char c : prop.trim().toCharArray()) {
            if (Character.isUpperCase(c)) {
                sb.append('-').append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stripSimpleTags(String html) {
        return decodeHtmlEntities(html.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("<[^>]+>", ""));
    }

    private static String decodeHtmlEntities(String s) {
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ");
    }

    public static Integer parseColor(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String c = raw.trim().toLowerCase(Locale.ROOT);
        if (c.startsWith("#")) {
            String hex = c.substring(1);
            try {
                if (hex.length() == 3) {
                    int r = Integer.parseInt(hex.substring(0, 1), 16) * 17;
                    int g = Integer.parseInt(hex.substring(1, 2), 16) * 17;
                    int b = Integer.parseInt(hex.substring(2, 3), 16) * 17;
                    return 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                if (hex.length() == 6) {
                    return 0xFF000000 | Integer.parseInt(hex, 16);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return switch (c) {
            case "white" -> 0xFFFFFFFF;
            case "black" -> 0xFF000000;
            case "red", "crimson" -> 0xFFFF5555;
            case "green", "lime" -> 0xFF55FF55;
            case "darkgreen" -> 0xFF228B22;
            case "blue" -> 0xFF5599FF;
            case "cyan", "aqua" -> 0xFF55FFFF;
            case "yellow" -> 0xFFFFFF55;
            case "gold", "orange" -> 0xFFFFAA00;
            case "purple", "magenta", "violet" -> 0xFFCC66FF;
            case "pink" -> 0xFFFF88CC;
            case "gray", "grey" -> 0xFFAAAAAA;
            case "darkgray", "darkgrey" -> 0xFF444444;
            case "lightgray", "lightgrey" -> 0xFFDDDDDD;
            default -> null;
        };
    }

    // --- DomBridge implementation ---

    @Override
    public JsSandboxInterpreter.DomElementHandle getElementById(String id) {
        return elementsById.get(id);
    }

    @Override
    public void documentWrite(String html) {
        if (html == null || html.isEmpty()) return;
        hasHtmlView = true;
        parseHtmlFragment(html);
    }

    @Override
    public void onAlert(String message) {
        this.lastAlert = message == null ? "" : message;
    }

    public void setMcGiveHandler(McGiveHandler handler) {
        this.mcGiveHandler = handler;
    }

    public void setMcCommandHandler(McCommandHandler handler) {
        this.mcCommandHandler = handler;
    }

    @Override
    public void onMcGive(String material, int amount, String customName) {
        if (mcGiveHandler != null) {
            mcGiveHandler.onGive(material, amount, customName);
        }
    }

    @Override
    public void onMcCommand(String command, boolean logToConsole, Object callbackFn) {
        if (mcCommandHandler != null) {
            mcCommandHandler.onCommand(command, logToConsole, callbackFn);
        }
    }

    public void deliverCommandResult(Object callbackFn, boolean ok, String output) {
        js.deliverCommandResult(callbackFn, ok, output);
    }

    public boolean triggerElementClick(DomElement el) {
        if (el == null) return false;
        if (el.onclick != null && !el.onclick.isBlank()) {
            js.execute(el.onclick);
            return true;
        }
        if (el.href != null && !el.href.isBlank()) {
            if (el.href.toLowerCase(Locale.ROOT).startsWith("javascript:")) {
                js.execute(el.href.substring("javascript:".length()));
            } else {
                this.lastAlert = "Link: " + el.href;
            }
            return true;
        }
        return false;
    }

    // --- Accessors ---

    public String getLanguage() { return language; }
    public boolean hasHtmlView() { return hasHtmlView; }
    public int getBodyBgColor() { return bodyBgColor; }
    public int getBodyTextColor() { return bodyTextColor; }
    public List<DomElement> getElements() { return elements; }
    public List<String> getPlainOutputLines() { return plainOutputLines; }
    public List<JsSandboxInterpreter.ConsoleEntry> getConsoleLogs() { return js.getConsoleLogs(); }
    public List<String> getErrors() { return errors; }
    public String getLastAlert() { return lastAlert; }
    public void clearAlert() { this.lastAlert = ""; }
}
