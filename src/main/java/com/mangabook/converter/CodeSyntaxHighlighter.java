package com.mangabook.converter;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lightweight syntax highlighter for PHP, Java, Python, JavaScript, HTML, CSS, SQL, JSON, C/C++, and Text.
 * Supports both dark-theme IDE rendering (CodeBookReaderScreen) and light-parchment vanilla book rendering.
 */
public final class CodeSyntaxHighlighter {
    public static final List<String> LANGUAGES = List.of(
            "php", "java", "python", "js", "html", "css", "sql", "json", "cpp", "text"
    );

    private static final Set<String> PHP_KEYWORDS = Set.of(
            "php", "echo", "print", "function", "return", "if", "else", "elseif", "endif",
            "for", "foreach", "as", "while", "do", "switch", "case", "default", "break", "continue",
            "class", "interface", "trait", "extends", "implements", "new", "public", "private",
            "protected", "static", "final", "abstract", "const", "var", "global", "try", "catch",
            "finally", "throw", "namespace", "use", "require", "require_once", "include", "include_once",
            "true", "false", "null", "array", "match", "fn", "isset", "empty", "unset", "die", "exit"
    );

    private static final Set<String> GENERAL_KEYWORDS = Set.of(
            "public", "private", "protected", "class", "interface", "record", "enum", "struct",
            "extends", "implements", "import", "package", "from", "export", "default", "async", "await",
            "function", "def", "lambda", "fn", "func", "void", "int", "long", "double", "float",
            "boolean", "bool", "char", "byte", "string", "var", "let", "const", "final", "static",
            "return", "if", "else", "elif", "for", "while", "do", "switch", "case", "break", "continue",
            "try", "catch", "except", "finally", "throw", "raise", "new", "this", "self", "super",
            "true", "false", "null", "none", "undefined", "select", "where", "insert", "into", "update",
            "delete", "create", "table", "join", "order", "group", "by", "values", "and", "or", "not"
    );

    private CodeSyntaxHighlighter() {
    }

    public record Token(String text, int darkColor, int lightColor) {
    }

    public static String detectLanguageFromFilename(String fileName) {
        if (fileName == null) return "php";
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".php") || lower.endsWith(".phtml")) return "php";
        if (lower.endsWith(".java")) return "java";
        if (lower.endsWith(".py")) return "python";
        if (lower.endsWith(".js") || lower.endsWith(".ts") || lower.endsWith(".jsx") || lower.endsWith(".tsx")) return "js";
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xml")) return "html";
        if (lower.endsWith(".css") || lower.endsWith(".scss")) return "css";
        if (lower.endsWith(".sql")) return "sql";
        if (lower.endsWith(".json")) return "json";
        if (lower.endsWith(".c") || lower.endsWith(".cpp") || lower.endsWith(".h") || lower.endsWith(".hpp")) return "cpp";
        return "text";
    }

    public static boolean isSupportedCodeFile(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".php") || lower.endsWith(".phtml") || lower.endsWith(".java")
                || lower.endsWith(".py") || lower.endsWith(".js") || lower.endsWith(".ts")
                || lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".css")
                || lower.endsWith(".sql") || lower.endsWith(".json") || lower.endsWith(".c")
                || lower.endsWith(".cpp") || lower.endsWith(".h") || lower.endsWith(".txt")
                || lower.endsWith(".md") || lower.endsWith(".yml") || lower.endsWith(".yaml");
    }

    public static List<Token> tokenizeLine(String line, String language) {
        List<Token> tokens = new ArrayList<>();
        if (line == null || line.isEmpty()) {
            return tokens;
        }
        String lang = language == null ? "text" : language.toLowerCase(Locale.ROOT);
        if (lang.equals("text")) {
            tokens.add(new Token(line, 0xFFE2E8F0, 0xFF1A1A1A));
            return tokens;
        }

        boolean isPhp = lang.equals("php");
        boolean isPy = lang.equals("python");
        int n = line.length();
        int i = 0;

        while (i < n) {
            char c = line.charAt(i);

            // PHP tags <?php, <?=, ?>
            if (isPhp && line.startsWith("<?php", i)) {
                tokens.add(new Token("<?php", 0xFFFF6B8B, 0xFFB01030));
                i += 5;
                continue;
            }
            if (isPhp && (line.startsWith("<?=", i) || line.startsWith("?>", i))) {
                String tag = line.startsWith("<?=", i) ? "<?=" : "?>";
                tokens.add(new Token(tag, 0xFFFF6B8B, 0xFFB01030));
                i += tag.length();
                continue;
            }

            // Line comments (// or #)
            if ((c == '/' && i + 1 < n && line.charAt(i + 1) == '/')
                    || (c == '#' && (isPy || isPhp))
                    || (c == '-' && i + 1 < n && line.charAt(i + 1) == '-' && lang.equals("sql"))) {
                tokens.add(new Token(line.substring(i), 0xFF7A889E, 0xFF6B7280));
                break;
            }

            // Block comment start on same line /* ... */
            if (c == '/' && i + 1 < n && line.charAt(i + 1) == '*') {
                int end = line.indexOf("*/", i + 2);
                int to = end >= 0 ? end + 2 : n;
                tokens.add(new Token(line.substring(i, to), 0xFF7A889E, 0xFF6B7280));
                i = to;
                continue;
            }

            // Strings ("..." or '...')
            if (c == '"' || c == '\'') {
                int start = i++;
                while (i < n) {
                    char sc = line.charAt(i);
                    if (sc == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (sc == c) break;
                }
                tokens.add(new Token(line.substring(start, i), 0xFF98E08C, 0xFF1A7F37));
                continue;
            }

            // PHP $variables
            if (isPhp && c == '$' && i + 1 < n && (Character.isLetter(line.charAt(i + 1)) || line.charAt(i + 1) == '_')) {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(line.charAt(i)) || line.charAt(i) == '_')) i++;
                tokens.add(new Token(line.substring(start, i), 0xFF7DD3FC, 0xFF0369A1));
                continue;
            }

            // Numbers
            if (Character.isDigit(c)) {
                int start = i++;
                while (i < n && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '.' || line.charAt(i) == 'x' || line.charAt(i) == 'X')) {
                    i++;
                }
                tokens.add(new Token(line.substring(start, i), 0xFFFBBF24, 0xFFB45309));
                continue;
            }

            // Identifiers & keywords
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(line.charAt(i)) || line.charAt(i) == '_')) i++;
                String word = line.substring(start, i);
                String lw = word.toLowerCase(Locale.ROOT);
                boolean kw = isPhp ? PHP_KEYWORDS.contains(lw) : GENERAL_KEYWORDS.contains(lw);
                if (kw) {
                    tokens.add(new Token(word, 0xFFC084FC, 0xFF7E22CE));
                } else if (i < n && line.charAt(i) == '(') {
                    tokens.add(new Token(word, 0xFF60A5FA, 0xFF1D4ED8));
                } else {
                    tokens.add(new Token(word, 0xFFE2E8F0, 0xFF1F2937));
                }
                continue;
            }

            // HTML tags <tag>
            if (lang.equals("html") && (c == '<' || c == '>')) {
                tokens.add(new Token(String.valueOf(c), 0xFFFF7B72, 0xFFB91C1C));
                i++;
                continue;
            }

            // Punctuation / whitespace
            int start = i++;
            while (i < n) {
                char nc = line.charAt(i);
                if (Character.isLetterOrDigit(nc) || nc == '_' || nc == '"' || nc == '\''
                        || nc == '/' || nc == '#' || nc == '$' || nc == '<' || nc == '>') {
                    break;
                }
                i++;
            }
            tokens.add(new Token(line.substring(start, i), 0xFFCBD5E1, 0xFF374151));
        }

        return tokens;
    }

    public static Component highlightLineForVanillaBook(String line, String language) {
        MutableComponent out = Component.empty();
        for (Token t : tokenizeLine(line, language)) {
            out.append(Component.literal(t.text())
                    .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(t.lightColor() & 0xFFFFFF))));
        }
        return out;
    }
}
