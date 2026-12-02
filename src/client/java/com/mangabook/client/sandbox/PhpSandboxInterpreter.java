package com.mangabook.client.sandbox;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 100% pure-Java, strictly sandboxed PHP interpreter for Mag Book v2.1+.
 * - Supports mixed HTML + <?php ... ?> + <?= expr ?> templates
 * - Variables, string interpolation ("Hello $name"), arrays (indexed & associative),
 *   functions, if/elseif/else, for, foreach, while, do-while, switch, safe stdlib
 * - Strictly blocks filesystem, network, and OS command execution
 * - Protected against infinite loops (max steps + wall-clock deadline + recursion cap)
 */
public final class PhpSandboxInterpreter {
    private static final int MAX_STEPS = 25_000;
    private static final long MAX_TIME_MS = 1200L;
    private static final int MAX_OUTPUT_CHARS = 65_536;
    private static final int MAX_CALL_DEPTH = 48;

    private static final Set<String> BLOCKED_FUNCTIONS = Set.of(
            "exec", "shell_exec", "system", "passthru", "popen", "proc_open", "pcntl_exec",
            "eval", "assert", "file_get_contents", "file_put_contents", "fopen", "fread",
            "fwrite", "unlink", "rmdir", "mkdir", "rename", "copy", "chmod", "chown",
            "scandir", "glob", "readfile", "include", "include_once", "require", "require_once",
            "curl_init", "curl_exec", "fsockopen", "mail", "phpinfo", "getenv", "putenv"
    );

    public record ExecutionResult(String output, List<String> errors, boolean haltedByLimit) {
    }

    public record RuntimeContext(String playerName, int x, int y, int z, String dimension) {
        public static RuntimeContext fallback() {
            return new RuntimeContext("Player", 0, 64, 0, "overworld");
        }
    }

    private PhpSandboxInterpreter() {
    }

    public static ExecutionResult execute(String source, RuntimeContext ctx) {
        if (source == null) return new ExecutionResult("", List.of(), false);
        RuntimeContext safeCtx = ctx == null ? RuntimeContext.fallback() : ctx;

        StringBuilder out = new StringBuilder();
        List<String> errors = new ArrayList<>();
        Runner runner = new Runner(safeCtx, out, errors);

        try {
            // If source contains <?php or <?= tags, parse as mixed HTML + PHP template;
            // otherwise treat the entire source as PHP code!
            if (source.contains("<?php") || source.contains("<?=")) {
                executeTemplate(source, runner);
            } else {
                runner.runCode(source);
            }
        } catch (LimitExceededException le) {
            errors.add(le.getMessage());
            return new ExecutionResult(out.toString(), errors, true);
        } catch (RuntimeException re) {
            errors.add("PHP Error: " + (re.getMessage() != null ? re.getMessage() : re.getClass().getSimpleName()));
        }
        return new ExecutionResult(out.toString(), errors, false);
    }

    private static void executeTemplate(String src, Runner runner) {
        int i = 0;
        int n = src.length();
        while (i < n) {
            int openShort = src.indexOf("<?=", i);
            int openFull = src.indexOf("<?php", i);
            int nextOpen = -1;
            boolean isEchoTag = false;
            if (openShort >= 0 && (openFull < 0 || openShort < openFull)) {
                nextOpen = openShort;
                isEchoTag = true;
            } else if (openFull >= 0) {
                nextOpen = openFull;
                isEchoTag = false;
            }

            if (nextOpen < 0) {
                runner.emit(src.substring(i));
                break;
            }
            if (nextOpen > i) {
                runner.emit(src.substring(i, nextOpen));
            }
            int codeStart = nextOpen + (isEchoTag ? 3 : 5);
            int close = src.indexOf("?>", codeStart);
            String block = (close >= 0) ? src.substring(codeStart, close) : src.substring(codeStart);
            if (isEchoTag) {
                runner.runCode("echo " + block.trim() + ";");
            } else {
                runner.runCode(block);
            }
            if (close < 0) break;
            i = close + 2;
            // Match standard PHP behavior: strip single trailing newline immediately after ?>
            if (i < n && src.charAt(i) == '\r') i++;
            if (i < n && src.charAt(i) == '\n') i++;
        }
    }

    // --- Tokenizer ---

    private enum TokType {
        EOF, NUMBER, STRING_SINGLE, STRING_DOUBLE, VAR, IDENT, OP, PUNCT
    }

    private record Tok(TokType type, String text) {
    }

    private static List<Tok> tokenize(String code) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        int n = code.length();
        while (i < n) {
            char c = code.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Comments: //, #, /* */
            if ((c == '/' && i + 1 < n && code.charAt(i + 1) == '/') || c == '#') {
                while (i < n && code.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
                int end = code.indexOf("*/", i + 2);
                i = end >= 0 ? end + 2 : n;
                continue;
            }
            // Strings
            if (c == '\'' || c == '"') {
                char quote = c;
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < n) {
                    char sc = code.charAt(i++);
                    if (sc == '\\' && i < n) {
                        char esc = code.charAt(i++);
                        if (quote == '"') {
                            switch (esc) {
                                case 'n' -> sb.append('\n');
                                case 'r' -> sb.append('\r');
                                case 't' -> sb.append('\t');
                                case '"' -> sb.append('"');
                                case '\\' -> sb.append('\\');
                                case '$' -> sb.append("\\$");
                                default -> sb.append('\\').append(esc);
                            }
                        } else {
                            if (esc == '\'' || esc == '\\') sb.append(esc);
                            else sb.append('\\').append(esc);
                        }
                    } else if (sc == quote) {
                        break;
                    } else {
                        sb.append(sc);
                    }
                }
                out.add(new Tok(quote == '"' ? TokType.STRING_DOUBLE : TokType.STRING_SINGLE, sb.toString()));
                continue;
            }
            // Variable $name
            if (c == '$' && i + 1 < n && (Character.isLetter(code.charAt(i + 1)) || code.charAt(i + 1) == '_')) {
                int start = ++i;
                while (i < n && (Character.isLetterOrDigit(code.charAt(i)) || code.charAt(i) == '_')) i++;
                out.add(new Tok(TokType.VAR, code.substring(start, i)));
                continue;
            }
            // Numbers
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(code.charAt(i + 1)))) {
                int start = i++;
                while (i < n && (Character.isDigit(code.charAt(i)) || code.charAt(i) == '.')) i++;
                out.add(new Tok(TokType.NUMBER, code.substring(start, i)));
                continue;
            }
            // Identifiers / keywords
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(code.charAt(i)) || code.charAt(i) == '_')) i++;
                out.add(new Tok(TokType.IDENT, code.substring(start, i)));
                continue;
            }
            // 3-char operators
            if (i + 2 < n) {
                String s3 = code.substring(i, i + 3);
                if (s3.equals("===") || s3.equals("!==") || s3.equals("<=>")) {
                    out.add(new Tok(TokType.OP, s3));
                    i += 3;
                    continue;
                }
            }
            // 2-char operators
            if (i + 1 < n) {
                String s2 = code.substring(i, i + 2);
                if (s2.equals("==") || s2.equals("!=") || s2.equals("<=") || s2.equals(">=")
                        || s2.equals("&&") || s2.equals("||") || s2.equals("++") || s2.equals("--")
                        || s2.equals("+=") || s2.equals("-=") || s2.equals("*=") || s2.equals("/=")
                        || s2.equals(".=") || s2.equals("=>") || s2.equals("??") || s2.equals("**")
                        || s2.equals("->")) {
                    out.add(new Tok(TokType.OP, s2));
                    i += 2;
                    continue;
                }
            }
            // 1-char punctuation / operator
            String s1 = String.valueOf(c);
            if ("(){}[];,:?".indexOf(c) >= 0) {
                out.add(new Tok(TokType.PUNCT, s1));
            } else {
                out.add(new Tok(TokType.OP, s1));
            }
            i++;
        }
        out.add(new Tok(TokType.EOF, ""));
        return out;
    }

    // --- Runtime & Recursive-Descent Evaluator ---

    private static final class LimitExceededException extends RuntimeException {
        LimitExceededException(String msg) {
            super(msg);
        }
    }

    private static final class ReturnSignal extends RuntimeException {
        final Object value;
        ReturnSignal(Object v) {
            super(null, null, false, false);
            this.value = v;
        }
    }

    private static final class BreakSignal extends RuntimeException {
        BreakSignal() { super(null, null, false, false); }
    }

    private static final class ContinueSignal extends RuntimeException {
        ContinueSignal() { super(null, null, false, false); }
    }

    private record UserFunction(List<String> params, List<Object> defaults, List<Tok> bodyTokens) {
    }

    private static final class Runner {
        private final RuntimeContext ctx;
        private final StringBuilder out;
        private final List<String> errors;
        private final long deadlineMs;
        private final Random random = new Random();

        private int steps = 0;
        private int callDepth = 0;
        private Map<String, Object> globals = new LinkedHashMap<>();
        private Map<String, Object> currentScope;
        private final Map<String, UserFunction> functions = new LinkedHashMap<>();

        private List<Tok> tokens = List.of();
        private int pos = 0;

        Runner(RuntimeContext ctx, StringBuilder out, List<String> errors) {
            this.ctx = ctx;
            this.out = out;
            this.errors = errors;
            this.deadlineMs = System.currentTimeMillis() + MAX_TIME_MS;
            this.currentScope = globals;

            // Pre-populate read-only $_SERVER with safe Minecraft context
            Map<Object, Object> serverArr = new LinkedHashMap<>();
            serverArr.put("PLAYER", ctx.playerName());
            serverArr.put("POS_X", (double) ctx.x());
            serverArr.put("POS_Y", (double) ctx.y());
            serverArr.put("POS_Z", (double) ctx.z());
            serverArr.put("DIMENSION", ctx.dimension());
            serverArr.put("SOFTWARE", "MagBook-Sandbox/2.1");
            globals.put("_SERVER", serverArr);
        }

        void emit(String text) {
            if (text == null || text.isEmpty()) return;
            if (out.length() + text.length() > MAX_OUTPUT_CHARS) {
                int rem = Math.max(0, MAX_OUTPUT_CHARS - out.length());
                if (rem > 0) out.append(text, 0, rem);
                throw new LimitExceededException("Output limit exceeded (" + MAX_OUTPUT_CHARS + " chars).");
            }
            out.append(text);
        }

        void tick() {
            if (++steps > MAX_STEPS) {
                throw new LimitExceededException("Execution limit exceeded (infinite loop protection).");
            }
            if ((steps & 255) == 0 && System.currentTimeMillis() > deadlineMs) {
                throw new LimitExceededException("Execution timed out (" + MAX_TIME_MS + "ms limit).");
            }
        }

        void runCode(String code) {
            List<Tok> prevTokens = this.tokens;
            int prevPos = this.pos;
            this.tokens = tokenize(code);
            this.pos = 0;
            try {
                while (!isEof()) {
                    executeStatement();
                }
            } finally {
                this.tokens = prevTokens;
                this.pos = prevPos;
            }
        }

        private Tok peek() {
            return pos < tokens.size() ? tokens.get(pos) : new Tok(TokType.EOF, "");
        }

        private Tok peek(int offset) {
            int idx = pos + offset;
            return idx < tokens.size() ? tokens.get(idx) : new Tok(TokType.EOF, "");
        }

        private Tok next() {
            Tok t = peek();
            if (pos < tokens.size()) pos++;
            return t;
        }

        private boolean isEof() {
            return peek().type == TokType.EOF;
        }

        private boolean match(TokType type, String text) {
            Tok t = peek();
            if (t.type == type && t.text.equals(text)) {
                pos++;
                return true;
            }
            return false;
        }

        private boolean matchIdent(String kw) {
            Tok t = peek();
            if (t.type == TokType.IDENT && t.text.equalsIgnoreCase(kw)) {
                pos++;
                return true;
            }
            return false;
        }

        private void expect(TokType type, String text) {
            if (!match(type, text)) {
                throw new RuntimeException("Expected '" + text + "' but found '" + peek().text + "'");
            }
        }

        private void executeStatement() {
            tick();
            if (isEof()) return;
            if (match(TokType.PUNCT, ";")) return;

            if (match(TokType.PUNCT, "{")) {
                while (!isEof() && !match(TokType.PUNCT, "}")) {
                    executeStatement();
                }
                return;
            }

            if (matchIdent("echo") || matchIdent("print")) {
                do {
                    Object val = parseExpression();
                    emit(phpToString(val));
                } while (match(TokType.PUNCT, ","));
                match(TokType.PUNCT, ";");
                return;
            }

            if (matchIdent("if")) {
                executeIf();
                return;
            }
            if (matchIdent("while")) {
                executeWhile();
                return;
            }
            if (matchIdent("do")) {
                executeDoWhile();
                return;
            }
            if (matchIdent("for")) {
                executeFor();
                return;
            }
            if (matchIdent("foreach")) {
                executeForeach();
                return;
            }
            if (matchIdent("switch")) {
                executeSwitch();
                return;
            }
            if (matchIdent("function")) {
                parseFunctionDef();
                return;
            }
            if (matchIdent("return")) {
                Object val = null;
                if (!peek().text.equals(";") && !isEof()) {
                    val = parseExpression();
                }
                match(TokType.PUNCT, ";");
                throw new ReturnSignal(val);
            }
            if (matchIdent("break")) {
                match(TokType.PUNCT, ";");
                throw new BreakSignal();
            }
            if (matchIdent("continue")) {
                match(TokType.PUNCT, ";");
                throw new ContinueSignal();
            }
            if (matchIdent("global")) {
                do {
                    if (peek().type == TokType.VAR) {
                        String name = next().text;
                        if (globals.containsKey(name)) {
                            currentScope.put(name, globals.get(name));
                        }
                    }
                } while (match(TokType.PUNCT, ","));
                match(TokType.PUNCT, ";");
                return;
            }

            parseExpression();
            match(TokType.PUNCT, ";");
        }

        private void skipStatement() {
            if (isEof()) return;
            if (match(TokType.PUNCT, "{")) {
                int depth = 1;
                while (!isEof() && depth > 0) {
                    Tok t = next();
                    if (t.type == TokType.PUNCT && t.text.equals("{")) depth++;
                    else if (t.type == TokType.PUNCT && t.text.equals("}")) depth--;
                }
                return;
            }
            if (matchIdent("if")) {
                skipParenGroup();
                skipStatement();
                while (matchIdent("elseif")) {
                    skipParenGroup();
                    skipStatement();
                }
                if (matchIdent("else")) skipStatement();
                return;
            }
            if (matchIdent("while") || matchIdent("for") || matchIdent("foreach")) {
                skipParenGroup();
                skipStatement();
                return;
            }
            if (matchIdent("switch")) {
                skipParenGroup();
                skipStatement();
                return;
            }
            while (!isEof()) {
                Tok t = next();
                if (t.type == TokType.PUNCT && t.text.equals(";")) break;
                if (t.type == TokType.PUNCT && t.text.equals("{")) {
                    int depth = 1;
                    while (!isEof() && depth > 0) {
                        Tok inner = next();
                        if (inner.type == TokType.PUNCT && inner.text.equals("{")) depth++;
                        else if (inner.type == TokType.PUNCT && inner.text.equals("}")) depth--;
                    }
                    break;
                }
            }
        }

        private void skipParenGroup() {
            if (!match(TokType.PUNCT, "(")) return;
            int depth = 1;
            while (!isEof() && depth > 0) {
                Tok t = next();
                if (t.type == TokType.PUNCT && t.text.equals("(")) depth++;
                else if (t.type == TokType.PUNCT && t.text.equals(")")) depth--;
            }
        }

        private void executeIf() {
            expect(TokType.PUNCT, "(");
            boolean cond = isTruthy(parseExpression());
            expect(TokType.PUNCT, ")");
            boolean executed = false;
            if (cond) {
                executeStatement();
                executed = true;
            } else {
                skipStatement();
            }
            while (matchIdent("elseif") || (peek().type == TokType.IDENT && peek().text.equalsIgnoreCase("else")
                    && peek(1).type == TokType.IDENT && peek(1).text.equalsIgnoreCase("if"))) {
                if (peek().text.equalsIgnoreCase("if")) next();
                expect(TokType.PUNCT, "(");
                if (!executed) {
                    boolean c2 = isTruthy(parseExpression());
                    expect(TokType.PUNCT, ")");
                    if (c2) {
                        executeStatement();
                        executed = true;
                    } else {
                        skipStatement();
                    }
                } else {
                    int depth = 1;
                    while (!isEof() && depth > 0) {
                        Tok t = next();
                        if (t.type == TokType.PUNCT && t.text.equals("(")) depth++;
                        else if (t.type == TokType.PUNCT && t.text.equals(")")) depth--;
                    }
                    skipStatement();
                }
            }
            if (matchIdent("else")) {
                if (!executed) executeStatement();
                else skipStatement();
            }
        }

        private void executeWhile() {
            expect(TokType.PUNCT, "(");
            int condPos = pos;
            while (true) {
                tick();
                pos = condPos;
                boolean cond = isTruthy(parseExpression());
                expect(TokType.PUNCT, ")");
                if (!cond) {
                    skipStatement();
                    break;
                }
                try {
                    executeStatement();
                } catch (BreakSignal b) {
                    pos = condPos;
                    int d = 1;
                    while (!isEof() && d > 0) {
                        Tok t = next();
                        if (t.type == TokType.PUNCT && t.text.equals("(")) d++;
                        else if (t.type == TokType.PUNCT && t.text.equals(")")) d--;
                    }
                    skipStatement();
                    break;
                } catch (ContinueSignal c) {
                    // loop back to condPos
                }
            }
        }

        private void executeDoWhile() {
            int bodyPos = pos;
            while (true) {
                tick();
                pos = bodyPos;
                boolean broke = false;
                try {
                    executeStatement();
                } catch (BreakSignal b) {
                    broke = true;
                    pos = bodyPos;
                    skipStatement();
                } catch (ContinueSignal c) {
                    pos = bodyPos;
                    skipStatement();
                }
                matchIdent("while");
                expect(TokType.PUNCT, "(");
                boolean cond = !broke && isTruthy(parseExpression());
                expect(TokType.PUNCT, ")");
                match(TokType.PUNCT, ";");
                if (!cond) break;
            }
        }

        private void executeFor() {
            expect(TokType.PUNCT, "(");
            if (!peek().text.equals(";")) {
                parseExpression();
                while (match(TokType.PUNCT, ",")) parseExpression();
            }
            expect(TokType.PUNCT, ";");

            int condPos = pos;
            while (!isEof() && !peek().text.equals(";")) next();
            expect(TokType.PUNCT, ";");

            int stepPos = pos;
            int depth = 0;
            while (!isEof()) {
                if (peek().type == TokType.PUNCT && peek().text.equals("(")) depth++;
                else if (peek().type == TokType.PUNCT && peek().text.equals(")")) {
                    if (depth == 0) break;
                    depth--;
                }
                next();
            }
            expect(TokType.PUNCT, ")");
            int bodyPos = pos;

            while (true) {
                tick();
                pos = condPos;
                boolean cond = true;
                if (!peek().text.equals(";")) {
                    cond = isTruthy(parseExpression());
                }
                if (!cond) {
                    pos = bodyPos;
                    skipStatement();
                    break;
                }
                pos = bodyPos;
                try {
                    executeStatement();
                } catch (BreakSignal b) {
                    pos = bodyPos;
                    skipStatement();
                    break;
                } catch (ContinueSignal ignored) {
                }
                pos = stepPos;
                if (!peek().text.equals(")")) {
                    parseExpression();
                    while (match(TokType.PUNCT, ",")) parseExpression();
                }
            }
        }

        @SuppressWarnings("unchecked")
        private void executeForeach() {
            expect(TokType.PUNCT, "(");
            Object iterable = parseExpression();
            if (!matchIdent("as")) throw new RuntimeException("Expected 'as' in foreach");
            Tok firstVar = next();
            if (firstVar.type != TokType.VAR) throw new RuntimeException("Expected variable in foreach");
            String keyVar = null;
            String valVar = firstVar.text;
            if (match(TokType.OP, "=>")) {
                keyVar = firstVar.text;
                Tok secondVar = next();
                if (secondVar.type != TokType.VAR) throw new RuntimeException("Expected value variable in foreach");
                valVar = secondVar.text;
            }
            expect(TokType.PUNCT, ")");
            int bodyPos = pos;

            if (iterable instanceof Map<?, ?> map) {
                List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
                for (Map.Entry<?, ?> entry : entries) {
                    tick();
                    if (keyVar != null) currentScope.put(keyVar, entry.getKey());
                    currentScope.put(valVar, entry.getValue());
                    pos = bodyPos;
                    try {
                        executeStatement();
                    } catch (BreakSignal b) {
                        break;
                    } catch (ContinueSignal ignored) {
                    }
                }
            }
            pos = bodyPos;
            skipStatement();
        }

        private void executeSwitch() {
            expect(TokType.PUNCT, "(");
            Object target = parseExpression();
            expect(TokType.PUNCT, ")");
            expect(TokType.PUNCT, "{");
            boolean matched = false;
            try {
                while (!isEof() && !match(TokType.PUNCT, "}")) {
                    if (matchIdent("case")) {
                        Object caseVal = parseExpression();
                        expect(TokType.PUNCT, ":");
                        if (phpEquals(target, caseVal)) matched = true;
                    } else if (matchIdent("default")) {
                        expect(TokType.PUNCT, ":");
                        matched = true;
                    } else {
                        if (matched) executeStatement();
                        else skipStatement();
                    }
                }
            } catch (BreakSignal b) {
                // Skip to closing } of switch
                int depth = 1;
                while (!isEof() && depth > 0) {
                    Tok t = next();
                    if (t.type == TokType.PUNCT && t.text.equals("{")) depth++;
                    else if (t.type == TokType.PUNCT && t.text.equals("}")) depth--;
                }
            }
        }

        private void parseFunctionDef() {
            Tok nameTok = next();
            if (nameTok.type != TokType.IDENT) throw new RuntimeException("Expected function name");
            String fnName = nameTok.text.toLowerCase(Locale.ROOT);
            expect(TokType.PUNCT, "(");
            List<String> params = new ArrayList<>();
            List<Object> defaults = new ArrayList<>();
            while (!isEof() && !match(TokType.PUNCT, ")")) {
                Tok pTok = next();
                if (pTok.type != TokType.VAR) throw new RuntimeException("Expected parameter variable");
                params.add(pTok.text);
                Object def = null;
                if (match(TokType.OP, "=")) {
                    def = parseExpression();
                }
                defaults.add(def);
                match(TokType.PUNCT, ",");
            }
            expect(TokType.PUNCT, "{");
            List<Tok> body = new ArrayList<>();
            int depth = 1;
            while (!isEof() && depth > 0) {
                Tok t = next();
                if (t.type == TokType.PUNCT && t.text.equals("{")) depth++;
                else if (t.type == TokType.PUNCT && t.text.equals("}")) {
                    depth--;
                    if (depth == 0) break;
                }
                body.add(t);
            }
            body.add(new Tok(TokType.EOF, ""));
            functions.put(fnName, new UserFunction(params, defaults, body));
        }

        // --- Expressions ---

        private Object parseExpression() {
            return parseAssignment();
        }

        @SuppressWarnings("unchecked")
        private Object parseAssignment() {
            if (peek().type == TokType.VAR) {
                int saved = pos;
                String varName = next().text;

                // Array indexing assignment: $arr[$k] = val or $arr[] = val
                if (match(TokType.PUNCT, "[")) {
                    boolean append = match(TokType.PUNCT, "]");
                    Object key = null;
                    if (!append) {
                        key = parseExpression();
                        expect(TokType.PUNCT, "]");
                    }
                    if (peek().type == TokType.OP && isAssignOp(peek().text)) {
                        String op = next().text;
                        Object rhs = parseAssignment();
                        Object existing = currentScope.get(varName);
                        Map<Object, Object> arr;
                        if (existing instanceof Map<?, ?> m) {
                            arr = (Map<Object, Object>) m;
                        } else {
                            arr = new LinkedHashMap<>();
                            currentScope.put(varName, arr);
                        }
                        if (append) {
                            arr.put((double) nextNumericKey(arr), rhs);
                        } else {
                            Object curVal = arr.get(normalizeKey(key));
                            arr.put(normalizeKey(key), applyAssignOp(op, curVal, rhs));
                        }
                        return rhs;
                    }
                    pos = saved;
                } else if (peek().type == TokType.OP && isAssignOp(peek().text)) {
                    String op = next().text;
                    Object rhs = parseAssignment();
                    Object updated = applyAssignOp(op, currentScope.get(varName), rhs);
                    currentScope.put(varName, updated);
                    return updated;
                } else {
                    pos = saved;
                }
            }
            return parseTernary();
        }

        private boolean isAssignOp(String op) {
            return op.equals("=") || op.equals("+=") || op.equals("-=")
                    || op.equals("*=") || op.equals("/=") || op.equals(".=");
        }

        private Object applyAssignOp(String op, Object cur, Object rhs) {
            return switch (op) {
                case "=" -> rhs;
                case "+=" -> toDouble(cur) + toDouble(rhs);
                case "-=" -> toDouble(cur) - toDouble(rhs);
                case "*=" -> toDouble(cur) * toDouble(rhs);
                case "/=" -> {
                    double d = toDouble(rhs);
                    yield d == 0.0 ? 0.0 : toDouble(cur) / d;
                }
                case ".=" -> phpToString(cur) + phpToString(rhs);
                default -> rhs;
            };
        }

        private Object parseTernary() {
            Object left = parseNullCoalesce();
            if (match(TokType.PUNCT, "?")) {
                Object trueVal = parseExpression();
                expect(TokType.PUNCT, ":");
                Object falseVal = parseTernary();
                return isTruthy(left) ? trueVal : falseVal;
            }
            return left;
        }

        private Object parseNullCoalesce() {
            Object left = parseOr();
            while (match(TokType.OP, "??")) {
                Object right = parseOr();
                left = (left != null) ? left : right;
            }
            return left;
        }

        private Object parseOr() {
            Object left = parseAnd();
            while (match(TokType.OP, "||") || matchIdent("or")) {
                Object right = parseAnd();
                left = isTruthy(left) || isTruthy(right);
            }
            return left;
        }

        private Object parseAnd() {
            Object left = parseEquality();
            while (match(TokType.OP, "&&") || matchIdent("and")) {
                Object right = parseEquality();
                left = isTruthy(left) && isTruthy(right);
            }
            return left;
        }

        private Object parseEquality() {
            Object left = parseComparison();
            while (peek().type == TokType.OP && (peek().text.equals("==") || peek().text.equals("===")
                    || peek().text.equals("!=") || peek().text.equals("!=="))) {
                String op = next().text;
                Object right = parseComparison();
                boolean eq = phpEquals(left, right);
                left = (op.startsWith("!")) ? !eq : eq;
            }
            return left;
        }

        private Object parseComparison() {
            Object left = parseAdditive();
            while (peek().type == TokType.OP && (peek().text.equals("<") || peek().text.equals("<=")
                    || peek().text.equals(">") || peek().text.equals(">="))) {
                String op = next().text;
                Object right = parseAdditive();
                double a = toDouble(left);
                double b = toDouble(right);
                left = switch (op) {
                    case "<" -> a < b;
                    case "<=" -> a <= b;
                    case ">" -> a > b;
                    default -> a >= b;
                };
            }
            return left;
        }

        private Object parseAdditive() {
            Object left = parseMultiplicative();
            while (peek().type == TokType.OP && (peek().text.equals("+") || peek().text.equals("-") || peek().text.equals("."))) {
                String op = next().text;
                Object right = parseMultiplicative();
                if (op.equals(".")) {
                    left = phpToString(left) + phpToString(right);
                } else if (op.equals("+")) {
                    left = toDouble(left) + toDouble(right);
                } else {
                    left = toDouble(left) - toDouble(right);
                }
            }
            return left;
        }

        private Object parseMultiplicative() {
            Object left = parseUnary();
            while (peek().type == TokType.OP && (peek().text.equals("*") || peek().text.equals("/")
                    || peek().text.equals("%") || peek().text.equals("**"))) {
                String op = next().text;
                Object right = parseUnary();
                double a = toDouble(left);
                double b = toDouble(right);
                left = switch (op) {
                    case "*" -> a * b;
                    case "/" -> b == 0.0 ? 0.0 : a / b;
                    case "%" -> b == 0.0 ? 0.0 : (double) ((long) a % (long) b);
                    default -> Math.pow(a, b);
                };
            }
            return left;
        }

        private Object parseUnary() {
            if (match(TokType.OP, "!")) return !isTruthy(parseUnary());
            if (match(TokType.OP, "-")) return -toDouble(parseUnary());
            if (match(TokType.OP, "+")) return toDouble(parseUnary());
            if (match(TokType.OP, "++") && peek().type == TokType.VAR) {
                String name = next().text;
                double v = toDouble(currentScope.get(name)) + 1.0;
                currentScope.put(name, v);
                return v;
            }
            if (match(TokType.OP, "--") && peek().type == TokType.VAR) {
                String name = next().text;
                double v = toDouble(currentScope.get(name)) - 1.0;
                currentScope.put(name, v);
                return v;
            }
            return parsePostfix();
        }

        private Object parsePostfix() {
            if (peek().type == TokType.VAR && (peek(1).type == TokType.OP
                    && (peek(1).text.equals("++") || peek(1).text.equals("--")))) {
                String name = next().text;
                String op = next().text;
                double old = toDouble(currentScope.get(name));
                currentScope.put(name, op.equals("++") ? old + 1.0 : old - 1.0);
                return old;
            }
            Object val = parsePrimary();
            while (match(TokType.PUNCT, "[")) {
                Object key = parseExpression();
                expect(TokType.PUNCT, "]");
                if (val instanceof Map<?, ?> m) {
                    val = m.get(normalizeKey(key));
                } else if (val instanceof String s) {
                    int idx = (int) toDouble(key);
                    val = (idx >= 0 && idx < s.length()) ? String.valueOf(s.charAt(idx)) : "";
                } else {
                    val = null;
                }
            }
            return val;
        }

        private Object parsePrimary() {
            tick();
            Tok t = peek();
            if (t.type == TokType.NUMBER) {
                next();
                return Double.parseDouble(t.text);
            }
            if (t.type == TokType.STRING_SINGLE) {
                next();
                return t.text;
            }
            if (t.type == TokType.STRING_DOUBLE) {
                next();
                return interpolateDoubleString(t.text);
            }
            if (t.type == TokType.VAR) {
                next();
                return currentScope.get(t.text);
            }
            if (match(TokType.PUNCT, "(")) {
                Object inner = parseExpression();
                expect(TokType.PUNCT, ")");
                return inner;
            }
            if (match(TokType.PUNCT, "[")) {
                return parseArrayLiteral("]");
            }
            if (t.type == TokType.IDENT) {
                next();
                String low = t.text.toLowerCase(Locale.ROOT);
                if (low.equals("true")) return Boolean.TRUE;
                if (low.equals("false")) return Boolean.FALSE;
                if (low.equals("null")) return null;
                if (low.equals("array") && match(TokType.PUNCT, "(")) {
                    return parseArrayLiteral(")");
                }
                if (match(TokType.PUNCT, "(")) {
                    List<Object> args = new ArrayList<>();
                    while (!isEof() && !match(TokType.PUNCT, ")")) {
                        args.add(parseExpression());
                        match(TokType.PUNCT, ",");
                    }
                    return callFunction(low, args);
                }
                return t.text;
            }
            next();
            return null;
        }

        private Map<Object, Object> parseArrayLiteral(String closeDelim) {
            Map<Object, Object> map = new LinkedHashMap<>();
            int nextIdx = 0;
            while (!isEof() && !match(TokType.PUNCT, closeDelim)) {
                Object first = parseExpression();
                if (match(TokType.OP, "=>")) {
                    Object val = parseExpression();
                    map.put(normalizeKey(first), val);
                } else {
                    map.put((double) nextIdx++, first);
                }
                match(TokType.PUNCT, ",");
            }
            return map;
        }

        private String interpolateDoubleString(String raw) {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            int n = raw.length();
            while (i < n) {
                char c = raw.charAt(i);
                if (c == '\\' && i + 1 < n && raw.charAt(i + 1) == '$') {
                    sb.append('$');
                    i += 2;
                    continue;
                }
                if (c == '{' && i + 1 < n && raw.charAt(i + 1) == '$') {
                    int close = raw.indexOf('}', i + 2);
                    if (close > i + 2) {
                        String expr = raw.substring(i + 1, close);
                        sb.append(phpToString(evalSubExpression(expr)));
                        i = close + 1;
                        continue;
                    }
                }
                if (c == '$' && i + 1 < n && (Character.isLetter(raw.charAt(i + 1)) || raw.charAt(i + 1) == '_')) {
                    int start = ++i;
                    while (i < n && (Character.isLetterOrDigit(raw.charAt(i)) || raw.charAt(i) == '_')) i++;
                    String vname = raw.substring(start, i);
                    sb.append(phpToString(currentScope.get(vname)));
                    continue;
                }
                sb.append(c);
                i++;
            }
            return sb.toString();
        }

        private Object evalSubExpression(String expr) {
            List<Tok> prevTokens = this.tokens;
            int prevPos = this.pos;
            this.tokens = tokenize(expr);
            this.pos = 0;
            try {
                return parseExpression();
            } finally {
                this.tokens = prevTokens;
                this.pos = prevPos;
            }
        }

        @SuppressWarnings("unchecked")
        private Object callFunction(String name, List<Object> args) {
            tick();
            if (BLOCKED_FUNCTIONS.contains(name)) {
                errors.add("Sandbox blocked unsafe PHP function: " + name + "()");
                return "";
            }
            // User-defined function
            UserFunction uf = functions.get(name);
            if (uf != null) {
                if (++callDepth > MAX_CALL_DEPTH) {
                    throw new LimitExceededException("Max recursion depth exceeded (" + MAX_CALL_DEPTH + ").");
                }
                Map<String, Object> prevScope = currentScope;
                List<Tok> prevTokens = tokens;
                int prevPos = pos;

                Map<String, Object> local = new LinkedHashMap<>();
                for (int i = 0; i < uf.params.size(); i++) {
                    Object v = i < args.size() ? args.get(i) : uf.defaults.get(i);
                    local.put(uf.params.get(i), v);
                }
                currentScope = local;
                tokens = uf.bodyTokens;
                pos = 0;
                try {
                    while (!isEof()) {
                        executeStatement();
                    }
                    return null;
                } catch (ReturnSignal ret) {
                    return ret.value;
                } finally {
                    currentScope = prevScope;
                    tokens = prevTokens;
                    pos = prevPos;
                    callDepth--;
                }
            }

            // Built-in safe stdlib
            return switch (name) {
                case "mc_player" -> ctx.playerName();
                case "mc_pos" -> ctx.x() + ", " + ctx.y() + ", " + ctx.z();
                case "mc_dimension" -> ctx.dimension();
                case "strlen" -> args.isEmpty() ? 0.0 : (double) phpToString(args.get(0)).length();
                case "strtoupper" -> args.isEmpty() ? "" : phpToString(args.get(0)).toUpperCase(Locale.ROOT);
                case "strtolower" -> args.isEmpty() ? "" : phpToString(args.get(0)).toLowerCase(Locale.ROOT);
                case "ucfirst" -> {
                    String s = args.isEmpty() ? "" : phpToString(args.get(0));
                    yield s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
                }
                case "trim" -> args.isEmpty() ? "" : phpToString(args.get(0)).trim();
                case "substr" -> {
                    if (args.size() < 2) yield "";
                    String s = phpToString(args.get(0));
                    int start = (int) toDouble(args.get(1));
                    if (start < 0) start = Math.max(0, s.length() + start);
                    if (start >= s.length()) yield "";
                    if (args.size() >= 3) {
                        int len = Math.max(0, (int) toDouble(args.get(2)));
                        yield s.substring(start, Math.min(s.length(), start + len));
                    }
                    yield s.substring(start);
                }
                case "str_replace" -> args.size() < 3 ? "" :
                        phpToString(args.get(2)).replace(phpToString(args.get(0)), phpToString(args.get(1)));
                case "str_repeat" -> {
                    if (args.size() < 2) yield "";
                    String s = phpToString(args.get(0));
                    int times = Math.max(0, Math.min(200, (int) toDouble(args.get(1))));
                    yield s.repeat(times);
                }
                case "str_contains" -> args.size() >= 2 && phpToString(args.get(0)).contains(phpToString(args.get(1)));
                case "str_starts_with" -> args.size() >= 2 && phpToString(args.get(0)).startsWith(phpToString(args.get(1)));
                case "str_ends_with" -> args.size() >= 2 && phpToString(args.get(0)).endsWith(phpToString(args.get(1)));
                case "strpos" -> {
                    if (args.size() < 2) yield Boolean.FALSE;
                    int idx = phpToString(args.get(0)).indexOf(phpToString(args.get(1)));
                    yield idx >= 0 ? (double) idx : Boolean.FALSE;
                }
                case "htmlspecialchars" -> args.isEmpty() ? "" : phpToString(args.get(0))
                        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
                case "nl2br" -> args.isEmpty() ? "" : phpToString(args.get(0)).replace("\n", "<br>\n");
                case "count", "sizeof" -> (!args.isEmpty() && args.get(0) instanceof Map<?, ?> m) ? (double) m.size() : 0.0;
                case "implode", "join" -> {
                    if (args.size() < 2 || !(args.get(1) instanceof Map<?, ?> m)) yield "";
                    String sep = phpToString(args.get(0));
                    StringBuilder sb = new StringBuilder();
                    boolean first = true;
                    for (Object v : m.values()) {
                        if (!first) sb.append(sep);
                        sb.append(phpToString(v));
                        first = false;
                    }
                    yield sb.toString();
                }
                case "explode" -> {
                    Map<Object, Object> arr = new LinkedHashMap<>();
                    if (args.size() >= 2) {
                        String sep = phpToString(args.get(0));
                        String str = phpToString(args.get(1));
                        String[] parts = sep.isEmpty() ? new String[]{str} : str.split(java.util.regex.Pattern.quote(sep), -1);
                        for (int i = 0; i < parts.length; i++) arr.put((double) i, parts[i]);
                    }
                    yield arr;
                }
                case "range" -> {
                    Map<Object, Object> arr = new LinkedHashMap<>();
                    if (args.size() >= 2) {
                        int a = (int) toDouble(args.get(0));
                        int b = (int) toDouble(args.get(1));
                        int step = args.size() >= 3 ? Math.max(1, Math.abs((int) toDouble(args.get(2)))) : 1;
                        int idx = 0;
                        if (a <= b) {
                            for (int x = a; x <= b && idx < 500; x += step) arr.put((double) idx++, (double) x);
                        } else {
                            for (int x = a; x >= b && idx < 500; x -= step) arr.put((double) idx++, (double) x);
                        }
                    }
                    yield arr;
                }
                case "array_keys" -> {
                    Map<Object, Object> arr = new LinkedHashMap<>();
                    if (!args.isEmpty() && args.get(0) instanceof Map<?, ?> m) {
                        int i = 0;
                        for (Object k : m.keySet()) arr.put((double) i++, k);
                    }
                    yield arr;
                }
                case "array_values" -> {
                    Map<Object, Object> arr = new LinkedHashMap<>();
                    if (!args.isEmpty() && args.get(0) instanceof Map<?, ?> m) {
                        int i = 0;
                        for (Object v : m.values()) arr.put((double) i++, v);
                    }
                    yield arr;
                }
                case "array_reverse" -> {
                    Map<Object, Object> arr = new LinkedHashMap<>();
                    if (!args.isEmpty() && args.get(0) instanceof Map<?, ?> m) {
                        List<Object> vals = new ArrayList<>(m.values());
                        Collections.reverse(vals);
                        for (int i = 0; i < vals.size(); i++) arr.put((double) i, vals.get(i));
                    }
                    yield arr;
                }
                case "in_array" -> {
                    if (args.size() < 2 || !(args.get(1) instanceof Map<?, ?> m)) yield Boolean.FALSE;
                    for (Object v : m.values()) {
                        if (phpEquals(args.get(0), v)) yield Boolean.TRUE;
                    }
                    yield Boolean.FALSE;
                }
                case "abs" -> args.isEmpty() ? 0.0 : Math.abs(toDouble(args.get(0)));
                case "floor" -> args.isEmpty() ? 0.0 : Math.floor(toDouble(args.get(0)));
                case "ceil" -> args.isEmpty() ? 0.0 : Math.ceil(toDouble(args.get(0)));
                case "round" -> {
                    if (args.isEmpty()) yield 0.0;
                    double v = toDouble(args.get(0));
                    int dec = args.size() >= 2 ? (int) toDouble(args.get(1)) : 0;
                    double mult = Math.pow(10, Math.max(0, Math.min(8, dec)));
                    yield Math.round(v * mult) / mult;
                }
                case "sqrt" -> args.isEmpty() ? 0.0 : Math.sqrt(Math.max(0, toDouble(args.get(0))));
                case "pow" -> args.size() < 2 ? 0.0 : Math.pow(toDouble(args.get(0)), toDouble(args.get(1)));
                case "min" -> args.stream().mapToDouble(Runner::toDouble).min().orElse(0.0);
                case "max" -> args.stream().mapToDouble(Runner::toDouble).max().orElse(0.0);
                case "sin" -> args.isEmpty() ? 0.0 : Math.sin(toDouble(args.get(0)));
                case "cos" -> args.isEmpty() ? 0.0 : Math.cos(toDouble(args.get(0)));
                case "pi" -> Math.PI;
                case "rand", "mt_rand" -> {
                    int lo = args.size() >= 2 ? (int) toDouble(args.get(0)) : 0;
                    int hi = args.size() >= 2 ? (int) toDouble(args.get(1)) : 100;
                    if (hi < lo) { int tmp = lo; lo = hi; hi = tmp; }
                    yield (double) (lo + random.nextInt(Math.max(1, hi - lo + 1)));
                }
                case "number_format" -> {
                    double v = args.isEmpty() ? 0.0 : toDouble(args.get(0));
                    int dec = args.size() >= 2 ? Math.max(0, Math.min(8, (int) toDouble(args.get(1)))) : 0;
                    yield String.format(Locale.ROOT, "%,." + dec + "f", v);
                }
                case "date" -> {
                    String fmt = args.isEmpty() ? "Y-m-d H:i:s" : phpToString(args.get(0));
                    LocalDateTime now = LocalDateTime.now();
                    String javaFmt = fmt.replace("Y", "yyyy").replace("m", "MM").replace("d", "dd")
                            .replace("H", "HH").replace("i", "mm").replace("s", "ss");
                    try {
                        yield now.format(DateTimeFormatter.ofPattern(javaFmt));
                    } catch (Exception e) {
                        yield now.toString();
                    }
                }
                case "time" -> (double) (System.currentTimeMillis() / 1000L);
                case "isset" -> !args.isEmpty() && args.get(0) != null;
                case "empty" -> args.isEmpty() || !isTruthy(args.get(0));
                case "intval" -> args.isEmpty() ? 0.0 : (double) ((long) toDouble(args.get(0)));
                case "floatval" -> args.isEmpty() ? 0.0 : toDouble(args.get(0));
                case "strval" -> args.isEmpty() ? "" : phpToString(args.get(0));
                case "print_r", "var_dump" -> {
                    String s = args.isEmpty() ? "NULL" : formatDebug(args.get(0));
                    boolean ret = args.size() >= 2 && isTruthy(args.get(1));
                    if (!ret) emit(s + "\n");
                    yield s;
                }
                case "json_encode" -> args.isEmpty() ? "null" : toJson(args.get(0));
                default -> {
                    errors.add("Unknown PHP function: " + name + "()");
                    yield null;
                }
            };
        }

        private static Object normalizeKey(Object k) {
            if (k instanceof Double d) return d;
            return phpToString(k);
        }

        private static int nextNumericKey(Map<Object, Object> arr) {
            int max = -1;
            for (Object k : arr.keySet()) {
                if (k instanceof Double d && d == Math.floor(d)) {
                    max = Math.max(max, d.intValue());
                }
            }
            return max + 1;
        }

        private static boolean isTruthy(Object v) {
            if (v == null) return false;
            if (v instanceof Boolean b) return b;
            if (v instanceof Double d) return d != 0.0 && !Double.isNaN(d);
            if (v instanceof String s) return !s.isEmpty() && !s.equals("0");
            if (v instanceof Map<?, ?> m) return !m.isEmpty();
            return true;
        }

        private static double toDouble(Object v) {
            if (v == null) return 0.0;
            if (v instanceof Double d) return d;
            if (v instanceof Boolean b) return b ? 1.0 : 0.0;
            if (v instanceof String s) {
                try {
                    return Double.parseDouble(s.trim());
                } catch (NumberFormatException e) {
                    return 0.0;
                }
            }
            return 0.0;
        }

        private static boolean phpEquals(Object a, Object b) {
            if (a == null && b == null) return true;
            if (a == null || b == null) return false;
            if (a instanceof Double da && b instanceof Double db) return Math.abs(da - db) < 1e-9;
            return phpToString(a).equals(phpToString(b));
        }

        private static String phpToString(Object v) {
            if (v == null) return "";
            if (v instanceof Boolean b) return b ? "1" : "";
            if (v instanceof Double d) {
                if (Double.isNaN(d) || Double.isInfinite(d)) return String.valueOf(d);
                if (d == Math.floor(d) && Math.abs(d) < 1e15) return String.valueOf(d.longValue());
                return String.valueOf(d);
            }
            if (v instanceof Map<?, ?>) return "Array";
            return String.valueOf(v);
        }

        private static String formatDebug(Object v) {
            if (v instanceof Map<?, ?> m) {
                StringBuilder sb = new StringBuilder("Array ( ");
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(", ");
                    sb.append("[").append(phpToString(e.getKey())).append("] => ").append(formatDebug(e.getValue()));
                    first = false;
                }
                return sb.append(" )").toString();
            }
            return phpToString(v);
        }

        private static String toJson(Object v) {
            if (v == null) return "null";
            if (v instanceof Boolean b) return b ? "true" : "false";
            if (v instanceof Double) return phpToString(v);
            if (v instanceof Map<?, ?> m) {
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(",");
                    sb.append("\"").append(phpToString(e.getKey()).replace("\"", "\\\"")).append("\":")
                            .append(toJson(e.getValue()));
                    first = false;
                }
                return sb.append("}").toString();
            }
            return "\"" + phpToString(v).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
        }
    }
}
