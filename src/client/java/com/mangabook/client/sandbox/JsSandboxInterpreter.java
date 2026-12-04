package com.mangabook.client.sandbox;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * 100% pure-Java, strictly sandboxed JavaScript interpreter for Mag Book v2.1+.
 * - Supports let/const/var, numbers, strings, template literals (`Hi ${x}`), arrays, objects,
 *   if/else, for, for..of, while, functions, console.log, alert, Math.*, JSON.stringify
 * - Includes live DOM bridge (document.getElementById(id), .textContent, .innerHTML, .style.color,
 *   .style.backgroundColor, .value, document.write) so <button onclick="..."> works live in books!
 * - Strictly sandboxed: max steps + deadline + recursion cap, zero filesystem/network/OS access.
 */
public final class JsSandboxInterpreter {
    private static final int MAX_STEPS = 25_000;
    private static final long MAX_TIME_MS = 1200L;
    private static final int MAX_CALL_DEPTH = 48;

    public interface DomBridge {
        DomElementHandle getElementById(String id);
        void documentWrite(String html);
        void onAlert(String message);
        default void onMcGive(String material, int amount, String customName) {
        }
        default void onMcCommand(String command, boolean logToConsole, Object callbackFn) {
        }
    }

    public interface DomElementHandle {
        String getText();
        void setText(String text);
        String getValue();
        void setValue(String value);
        String getStyle(String prop);
        void setStyle(String prop, String value);
    }

    public record ConsoleEntry(String level, String text) {
    }

    private final List<ConsoleEntry> consoleLogs = new ArrayList<>();
    private final Map<String, Object> globals = new LinkedHashMap<>();
    private final Map<String, Object> mcObject = new LinkedHashMap<>();
    private final Map<String, UserFn> functions = new LinkedHashMap<>();
    private final Random random = new Random();
    private DomBridge domBridge;

    private Map<String, Object> scope = globals;
    private int steps = 0;
    private int callDepth = 0;
    private long deadlineMs = 0L;

    private List<Tok> tokens = List.of();
    private int pos = 0;

    public JsSandboxInterpreter(DomBridge domBridge, PhpSandboxInterpreter.RuntimeContext mcCtx) {
        this.domBridge = domBridge;
        PhpSandboxInterpreter.RuntimeContext safe = mcCtx == null
                ? PhpSandboxInterpreter.RuntimeContext.fallback() : mcCtx;
        mcObject.put("player", safe.playerName());
        mcObject.put("x", (double) safe.x());
        mcObject.put("y", (double) safe.y());
        mcObject.put("z", (double) safe.z());
        mcObject.put("dimension", safe.dimension());
        mcObject.put("give", (BuiltinMethod) this::invokeMcGive);
        mcObject.put("r", (BuiltinMethod) this::invokeMcCommand);
        mcObject.put("lastOutput", "");
        mcObject.put("lastOk", Boolean.FALSE);
        globals.put("minecraft", mcObject);
        globals.put("mc", mcObject);
        globals.put("console", "BUILTIN_CONSOLE");
        globals.put("document", "BUILTIN_DOCUMENT");
        globals.put("Math", "BUILTIN_MATH");
        globals.put("JSON", "BUILTIN_JSON");
        globals.put("Date", "BUILTIN_DATE");
    }

    public void setDomBridge(DomBridge bridge) {
        this.domBridge = bridge;
    }

    public List<ConsoleEntry> getConsoleLogs() {
        return consoleLogs;
    }

    public void execute(String code) {
        if (code == null || code.isBlank()) return;
        this.steps = 0;
        this.callDepth = 0;
        this.deadlineMs = System.currentTimeMillis() + MAX_TIME_MS;

        List<Tok> prevTokens = this.tokens;
        int prevPos = this.pos;
        this.tokens = tokenize(code);
        this.pos = 0;
        try {
            while (!isEof()) {
                execStatement();
            }
        } catch (LimitException le) {
            consoleLogs.add(new ConsoleEntry("error", le.getMessage()));
        } catch (RuntimeException re) {
            consoleLogs.add(new ConsoleEntry("error", "JS Error: " + (re.getMessage() != null ? re.getMessage() : re.getClass().getSimpleName())));
        } finally {
            this.tokens = prevTokens;
            this.pos = prevPos;
        }
    }

    // --- Tokenizer ---

    private enum TokType { EOF, NUMBER, STRING, TEMPLATE, IDENT, OP, PUNCT }
    private record Tok(TokType type, String text) {}

    private static List<Tok> tokenize(String code) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        int n = code.length();
        while (i < n) {
            char c = code.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '/') {
                while (i < n && code.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
                int end = code.indexOf("*/", i + 2);
                i = end >= 0 ? end + 2 : n;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char q = c;
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < n) {
                    char sc = code.charAt(i++);
                    if (sc == '\\' && i < n) {
                        char esc = code.charAt(i++);
                        switch (esc) {
                            case 'n' -> sb.append('\n');
                            case 'r' -> sb.append('\r');
                            case 't' -> sb.append('\t');
                            case '\\' -> sb.append('\\');
                            case '\'' -> sb.append('\'');
                            case '"' -> sb.append('"');
                            case '`' -> sb.append('`');
                            default -> sb.append(esc);
                        }
                    } else if (sc == q) {
                        break;
                    } else {
                        sb.append(sc);
                    }
                }
                out.add(new Tok(q == '`' ? TokType.TEMPLATE : TokType.STRING, sb.toString()));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i++;
                while (i < n && (Character.isDigit(code.charAt(i)) || code.charAt(i) == '.')) i++;
                out.add(new Tok(TokType.NUMBER, code.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(code.charAt(i)) || code.charAt(i) == '_' || code.charAt(i) == '$')) i++;
                out.add(new Tok(TokType.IDENT, code.substring(start, i)));
                continue;
            }
            if (i + 2 < n) {
                String s3 = code.substring(i, i + 3);
                if (s3.equals("===") || s3.equals("!==")) {
                    out.add(new Tok(TokType.OP, s3));
                    i += 3;
                    continue;
                }
            }
            if (i + 1 < n) {
                String s2 = code.substring(i, i + 2);
                if (s2.equals("==") || s2.equals("!=") || s2.equals("<=") || s2.equals(">=")
                        || s2.equals("&&") || s2.equals("||") || s2.equals("++") || s2.equals("--")
                        || s2.equals("+=") || s2.equals("-=") || s2.equals("*=") || s2.equals("/=")
                        || s2.equals("=>") || s2.equals("**") || s2.equals("??")) {
                    out.add(new Tok(TokType.OP, s2));
                    i += 2;
                    continue;
                }
            }
            String s1 = String.valueOf(c);
            if ("(){}[];,:?.".indexOf(c) >= 0) {
                out.add(new Tok(TokType.PUNCT, s1));
            } else {
                out.add(new Tok(TokType.OP, s1));
            }
            i++;
        }
        out.add(new Tok(TokType.EOF, ""));
        return out;
    }

    private static final class LimitException extends RuntimeException {
        LimitException(String m) { super(m); }
    }
    private static final class ReturnSignal extends RuntimeException {
        final Object value;
        ReturnSignal(Object v) { super(null, null, false, false); this.value = v; }
    }
    private static final class BreakSignal extends RuntimeException {
        BreakSignal() { super(null, null, false, false); }
    }
    private static final class ContinueSignal extends RuntimeException {
        ContinueSignal() { super(null, null, false, false); }
    }

    private record UserFn(List<String> params, List<Tok> body) {}
    private record StyleProxy(DomElementHandle el) {}

    private void tick() {
        if (++steps > MAX_STEPS) throw new LimitException("JS execution limit exceeded (infinite loop protection).");
        if ((steps & 255) == 0 && System.currentTimeMillis() > deadlineMs) {
            throw new LimitException("JS execution timed out (" + MAX_TIME_MS + "ms limit).");
        }
    }

    private Tok peek() { return pos < tokens.size() ? tokens.get(pos) : new Tok(TokType.EOF, ""); }
    private Tok peek(int off) { int idx = pos + off; return idx < tokens.size() ? tokens.get(idx) : new Tok(TokType.EOF, ""); }
    private Tok next() { Tok t = peek(); if (pos < tokens.size()) pos++; return t; }
    private boolean isEof() { return peek().type == TokType.EOF; }

    private boolean match(TokType type, String text) {
        Tok t = peek();
        if (t.type == type && t.text.equals(text)) { pos++; return true; }
        return false;
    }

    private void expect(TokType type, String text) {
        if (!match(type, text)) throw new RuntimeException("Expected '" + text + "', found '" + peek().text + "'");
    }

    private void execStatement() {
        tick();
        if (isEof() || match(TokType.PUNCT, ";")) return;
        if (match(TokType.PUNCT, "{")) {
            while (!isEof() && !match(TokType.PUNCT, "}")) execStatement();
            return;
        }
        if (match(TokType.IDENT, "let") || match(TokType.IDENT, "const") || match(TokType.IDENT, "var")) {
            do {
                Tok name = next();
                if (name.type != TokType.IDENT) throw new RuntimeException("Expected variable name");
                Object val = null;
                if (match(TokType.OP, "=")) val = parseExpression();
                scope.put(name.text, val);
            } while (match(TokType.PUNCT, ","));
            match(TokType.PUNCT, ";");
            return;
        }
        if (match(TokType.IDENT, "if")) { execIf(); return; }
        if (match(TokType.IDENT, "while")) { execWhile(); return; }
        if (match(TokType.IDENT, "for")) { execFor(); return; }
        if (match(TokType.IDENT, "function")) { parseFunctionDecl(); return; }
        if (match(TokType.IDENT, "return")) {
            Object v = (!peek().text.equals(";") && !peek().text.equals("}") && !isEof()) ? parseExpression() : null;
            match(TokType.PUNCT, ";");
            throw new ReturnSignal(v);
        }
        if (match(TokType.IDENT, "break")) { match(TokType.PUNCT, ";"); throw new BreakSignal(); }
        if (match(TokType.IDENT, "continue")) { match(TokType.PUNCT, ";"); throw new ContinueSignal(); }

        parseExpression();
        match(TokType.PUNCT, ";");
    }

    private void skipStatement() {
        if (isEof()) return;
        if (match(TokType.PUNCT, "{")) {
            int d = 1;
            while (!isEof() && d > 0) {
                Tok t = next();
                if (t.type == TokType.PUNCT && t.text.equals("{")) d++;
                else if (t.type == TokType.PUNCT && t.text.equals("}")) d--;
            }
            return;
        }
        if (match(TokType.IDENT, "if")) {
            skipParens();
            skipStatement();
            if (match(TokType.IDENT, "else")) skipStatement();
            return;
        }
        if (match(TokType.IDENT, "while") || match(TokType.IDENT, "for")) {
            skipParens();
            skipStatement();
            return;
        }
        while (!isEof()) {
            Tok t = next();
            if (t.type == TokType.PUNCT && t.text.equals(";")) break;
            if (t.type == TokType.PUNCT && t.text.equals("{")) {
                int d = 1;
                while (!isEof() && d > 0) {
                    Tok inner = next();
                    if (inner.type == TokType.PUNCT && inner.text.equals("{")) d++;
                    else if (inner.type == TokType.PUNCT && inner.text.equals("}")) d--;
                }
                break;
            }
        }
    }

    private void skipParens() {
        if (!match(TokType.PUNCT, "(")) return;
        int d = 1;
        while (!isEof() && d > 0) {
            Tok t = next();
            if (t.type == TokType.PUNCT && t.text.equals("(")) d++;
            else if (t.type == TokType.PUNCT && t.text.equals(")")) d--;
        }
    }

    private void execIf() {
        expect(TokType.PUNCT, "(");
        boolean c = isTruthy(parseExpression());
        expect(TokType.PUNCT, ")");
        if (c) {
            execStatement();
            if (match(TokType.IDENT, "else")) skipStatement();
        } else {
            skipStatement();
            if (match(TokType.IDENT, "else")) execStatement();
        }
    }

    private void execWhile() {
        expect(TokType.PUNCT, "(");
        int condPos = pos;
        while (true) {
            tick();
            pos = condPos;
            boolean c = isTruthy(parseExpression());
            expect(TokType.PUNCT, ")");
            if (!c) { skipStatement(); break; }
            try {
                execStatement();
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
            } catch (ContinueSignal ignored) {
            }
        }
    }

    private void execFor() {
        expect(TokType.PUNCT, "(");
        // Check for (let x of arr)
        int saved = pos;
        if (match(TokType.IDENT, "let") || match(TokType.IDENT, "const") || match(TokType.IDENT, "var")) {
            if (peek().type == TokType.IDENT && peek(1).type == TokType.IDENT && peek(1).text.equals("of")) {
                String varName = next().text;
                next(); // 'of'
                Object iter = parseExpression();
                expect(TokType.PUNCT, ")");
                int bodyPos = pos;
                if (iter instanceof List<?> list) {
                    for (Object item : new ArrayList<>(list)) {
                        tick();
                        scope.put(varName, item);
                        pos = bodyPos;
                        try { execStatement(); }
                        catch (BreakSignal b) { break; }
                        catch (ContinueSignal ignored) {}
                    }
                }
                pos = bodyPos;
                skipStatement();
                return;
            }
        }
        pos = saved;

        if (!peek().text.equals(";")) {
            if (match(TokType.IDENT, "let") || match(TokType.IDENT, "var") || match(TokType.IDENT, "const")) {
                String vn = next().text;
                Object val = match(TokType.OP, "=") ? parseExpression() : null;
                scope.put(vn, val);
            } else {
                parseExpression();
            }
        }
        expect(TokType.PUNCT, ";");
        int condPos = pos;
        while (!isEof() && !peek().text.equals(";")) next();
        expect(TokType.PUNCT, ";");
        int stepPos = pos;
        int d = 0;
        while (!isEof()) {
            if (peek().type == TokType.PUNCT && peek().text.equals("(")) d++;
            else if (peek().type == TokType.PUNCT && peek().text.equals(")")) {
                if (d == 0) break;
                d--;
            }
            next();
        }
        expect(TokType.PUNCT, ")");
        int bodyPos = pos;

        while (true) {
            tick();
            pos = condPos;
            boolean c = peek().text.equals(";") || isTruthy(parseExpression());
            if (!c) { pos = bodyPos; skipStatement(); break; }
            pos = bodyPos;
            try { execStatement(); }
            catch (BreakSignal b) { pos = bodyPos; skipStatement(); break; }
            catch (ContinueSignal ignored) {}
            pos = stepPos;
            if (!peek().text.equals(")")) parseExpression();
        }
    }

    private void parseFunctionDecl() {
        Tok nameTok = next();
        if (nameTok.type != TokType.IDENT) throw new RuntimeException("Expected function name");
        expect(TokType.PUNCT, "(");
        List<String> params = new ArrayList<>();
        while (!isEof() && !match(TokType.PUNCT, ")")) {
            params.add(next().text);
            match(TokType.PUNCT, ",");
        }
        expect(TokType.PUNCT, "{");
        List<Tok> body = new ArrayList<>();
        int d = 1;
        while (!isEof() && d > 0) {
            Tok t = next();
            if (t.type == TokType.PUNCT && t.text.equals("{")) d++;
            else if (t.type == TokType.PUNCT && t.text.equals("}")) {
                d--;
                if (d == 0) break;
            }
            body.add(t);
        }
        body.add(new Tok(TokType.EOF, ""));
        UserFn fn = new UserFn(params, body);
        functions.put(nameTok.text, fn);
        scope.put(nameTok.text, fn);
    }

    // --- Expressions ---

    private Object parseExpression() {
        return parseAssignment();
    }

    private Object parseAssignment() {
        int saved = pos;
        Object left = parseTernary();
        if (peek().type == TokType.OP && isAssignOp(peek().text)) {
            // Re-parse LHS target cleanly for assignment
            String op = next().text;
            Object rhs = parseAssignment();
            return assignToTarget(saved, op, rhs);
        }
        return left;
    }

    private boolean isAssignOp(String op) {
        return op.equals("=") || op.equals("+=") || op.equals("-=") || op.equals("*=") || op.equals("/=");
    }

    @SuppressWarnings("unchecked")
    private Object assignToTarget(int startPos, String op, Object rhs) {
        int endPos = pos;
        pos = startPos;
        try {
            if (peek().type != TokType.IDENT) return rhs;
            String rootName = next().text;
            if (peek().type == TokType.OP && isAssignOp(peek().text)) {
                Object cur = lookupVar(rootName);
                Object nv = applyAssignOp(op, cur, rhs);
                storeVar(rootName, nv);
                return nv;
            }
            Object curObj = lookupVar(rootName);
            while (true) {
                if (match(TokType.PUNCT, ".")) {
                    String prop = next().text;
                    if (peek().type == TokType.OP && isAssignOp(peek().text)) {
                        Object nv = setProperty(curObj, prop, op, rhs);
                        return nv;
                    }
                    curObj = getProperty(curObj, prop);
                } else if (match(TokType.PUNCT, "[")) {
                    Object key = parseExpression();
                    expect(TokType.PUNCT, "]");
                    if (peek().type == TokType.OP && isAssignOp(peek().text)) {
                        if (curObj instanceof List<?> list) {
                            List<Object> ml = (List<Object>) list;
                            int idx = (int) toDouble(key);
                            Object curVal = (idx >= 0 && idx < ml.size()) ? ml.get(idx) : null;
                            Object nv = applyAssignOp(op, curVal, rhs);
                            while (ml.size() <= idx) ml.add(null);
                            if (idx >= 0) ml.set(idx, nv);
                            return nv;
                        }
                        if (curObj instanceof Map<?, ?> m) {
                            Map<String, Object> mm = (Map<String, Object>) m;
                            String k = jsToString(key);
                            Object nv = applyAssignOp(op, mm.get(k), rhs);
                            mm.put(k, nv);
                            return nv;
                        }
                        return rhs;
                    }
                    curObj = getIndex(curObj, key);
                } else if (match(TokType.PUNCT, "(")) {
                    List<Object> args = new ArrayList<>();
                    while (!isEof() && !match(TokType.PUNCT, ")")) {
                        args.add(parseExpression());
                        match(TokType.PUNCT, ",");
                    }
                    // Handle document.getElementById('x').textContent = ...
                    curObj = invokeLastCall(startPos, curObj, args);
                } else {
                    break;
                }
            }
            return rhs;
        } finally {
            pos = endPos;
        }
    }

    private Object invokeLastCall(int startPos, Object fnObj, List<Object> args) {
        if (fnObj instanceof UserFn uf) return callUserFn(uf, args);
        if (fnObj instanceof BuiltinMethod bm) return bm.call(args);
        return null;
    }

    @FunctionalInterface
    private interface BuiltinMethod {
        Object call(List<Object> args);
    }

    @SuppressWarnings("unchecked")
    private Object setProperty(Object obj, String prop, String op, Object rhs) {
        if (obj instanceof DomElementHandle el) {
            String cur = prop.equals("value") ? el.getValue() : el.getText();
            String nv = jsToString(applyAssignOp(op, cur, rhs));
            if (prop.equals("value")) el.setValue(nv);
            else el.setText(nv);
            return nv;
        }
        if (obj instanceof StyleProxy sp) {
            String nv = jsToString(applyAssignOp(op, sp.el.getStyle(prop), rhs));
            sp.el.setStyle(prop, nv);
            return nv;
        }
        if (obj instanceof Map<?, ?> m) {
            Map<String, Object> mm = (Map<String, Object>) m;
            Object nv = applyAssignOp(op, mm.get(prop), rhs);
            mm.put(prop, nv);
            return nv;
        }
        return rhs;
    }

    private Object applyAssignOp(String op, Object cur, Object rhs) {
        return switch (op) {
            case "=" -> rhs;
            case "+=" -> (cur instanceof String || rhs instanceof String)
                    ? jsToString(cur) + jsToString(rhs)
                    : toDouble(cur) + toDouble(rhs);
            case "-=" -> toDouble(cur) - toDouble(rhs);
            case "*=" -> toDouble(cur) * toDouble(rhs);
            case "/=" -> { double d = toDouble(rhs); yield d == 0.0 ? 0.0 : toDouble(cur) / d; }
            default -> rhs;
        };
    }

    private Object parseTernary() {
        Object left = parseOr();
        if (match(TokType.PUNCT, "?")) {
            Object t = parseExpression();
            expect(TokType.PUNCT, ":");
            Object f = parseTernary();
            return isTruthy(left) ? t : f;
        }
        return left;
    }

    private Object parseOr() {
        Object left = parseAnd();
        while (match(TokType.OP, "||") || match(TokType.OP, "??")) {
            boolean nullish = tokens.get(pos - 1).text.equals("??");
            Object right = parseAnd();
            left = nullish ? (left != null ? left : right) : (isTruthy(left) ? left : right);
        }
        return left;
    }

    private Object parseAnd() {
        Object left = parseEquality();
        while (match(TokType.OP, "&&")) {
            Object right = parseEquality();
            left = isTruthy(left) ? right : left;
        }
        return left;
    }

    private Object parseEquality() {
        Object left = parseComparison();
        while (peek().type == TokType.OP && (peek().text.equals("==") || peek().text.equals("===")
                || peek().text.equals("!=") || peek().text.equals("!=="))) {
            String op = next().text;
            Object right = parseComparison();
            boolean eq = jsEquals(left, right);
            left = op.startsWith("!") ? !eq : eq;
        }
        return left;
    }

    private Object parseComparison() {
        Object left = parseAdditive();
        while (peek().type == TokType.OP && (peek().text.equals("<") || peek().text.equals("<=")
                || peek().text.equals(">") || peek().text.equals(">="))) {
            String op = next().text;
            Object right = parseAdditive();
            double a = toDouble(left), b = toDouble(right);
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
        while (peek().type == TokType.OP && (peek().text.equals("+") || peek().text.equals("-"))) {
            String op = next().text;
            Object right = parseMultiplicative();
            if (op.equals("+")) {
                if (left instanceof String || right instanceof String) {
                    left = jsToString(left) + jsToString(right);
                } else {
                    left = toDouble(left) + toDouble(right);
                }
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
            double a = toDouble(left), b = toDouble(right);
            left = switch (op) {
                case "*" -> a * b;
                case "/" -> b == 0.0 ? Double.NaN : a / b;
                case "%" -> b == 0.0 ? Double.NaN : a % b;
                default -> Math.pow(a, b);
            };
        }
        return left;
    }

    private Object parseUnary() {
        if (match(TokType.OP, "!")) return !isTruthy(parseUnary());
        if (match(TokType.OP, "-")) return -toDouble(parseUnary());
        if (match(TokType.OP, "+")) return toDouble(parseUnary());
        if (match(TokType.IDENT, "typeof")) {
            Object v = parseUnary();
            if (v == null) return "undefined";
            if (v instanceof Boolean) return "boolean";
            if (v instanceof Double) return "number";
            if (v instanceof String) return "string";
            if (v instanceof UserFn || v instanceof BuiltinMethod) return "function";
            return "object";
        }
        if (match(TokType.OP, "++") && peek().type == TokType.IDENT) {
            String name = next().text;
            double v = toDouble(lookupVar(name)) + 1.0;
            storeVar(name, v);
            return v;
        }
        if (match(TokType.OP, "--") && peek().type == TokType.IDENT) {
            String name = next().text;
            double v = toDouble(lookupVar(name)) - 1.0;
            storeVar(name, v);
            return v;
        }
        return parsePostfix();
    }

    private Object parsePostfix() {
        if (peek().type == TokType.IDENT && peek(1).type == TokType.OP
                && (peek(1).text.equals("++") || peek(1).text.equals("--"))) {
            String name = next().text;
            String op = next().text;
            double old = toDouble(lookupVar(name));
            storeVar(name, op.equals("++") ? old + 1.0 : old - 1.0);
            return old;
        }
        Object cur = parsePrimary();
        while (true) {
            if (match(TokType.PUNCT, ".")) {
                String prop = next().text;
                cur = getProperty(cur, prop);
            } else if (match(TokType.PUNCT, "[")) {
                Object key = parseExpression();
                expect(TokType.PUNCT, "]");
                cur = getIndex(cur, key);
            } else if (match(TokType.PUNCT, "(")) {
                List<Object> args = new ArrayList<>();
                while (!isEof() && !match(TokType.PUNCT, ")")) {
                    args.add(parseExpression());
                    match(TokType.PUNCT, ",");
                }
                if (cur instanceof UserFn uf) cur = callUserFn(uf, args);
                else if (cur instanceof BuiltinMethod bm) cur = bm.call(args);
                else cur = null;
            } else {
                break;
            }
        }
        return cur;
    }

    private Object parsePrimary() {
        tick();
        Tok t = peek();
        if (t.type == TokType.NUMBER) { next(); return Double.parseDouble(t.text); }
        if (t.type == TokType.STRING) { next(); return t.text; }
        if (t.type == TokType.TEMPLATE) { next(); return evalTemplate(t.text); }
        if (match(TokType.PUNCT, "(")) {
            Object v = parseExpression();
            expect(TokType.PUNCT, ")");
            return v;
        }
        if (match(TokType.PUNCT, "[")) {
            List<Object> arr = new ArrayList<>();
            while (!isEof() && !match(TokType.PUNCT, "]")) {
                arr.add(parseExpression());
                match(TokType.PUNCT, ",");
            }
            return arr;
        }
        if (match(TokType.PUNCT, "{")) {
            Map<String, Object> obj = new LinkedHashMap<>();
            while (!isEof() && !match(TokType.PUNCT, "}")) {
                Tok k = next();
                expect(TokType.PUNCT, ":");
                Object v = parseExpression();
                obj.put(k.text, v);
                match(TokType.PUNCT, ",");
            }
            return obj;
        }
        if (t.type == TokType.IDENT) {
            next();
            return switch (t.text) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                case "null", "undefined" -> null;
                case "NaN" -> Double.NaN;
                case "Infinity" -> Double.POSITIVE_INFINITY;
                case "console" -> "BUILTIN_CONSOLE";
                case "document" -> "BUILTIN_DOCUMENT";
                case "Math" -> "BUILTIN_MATH";
                case "JSON" -> "BUILTIN_JSON";
                case "Date" -> "BUILTIN_DATE";
                case "alert" -> (BuiltinMethod) args -> {
                    String msg = args.isEmpty() ? "" : jsToString(args.get(0));
                    consoleLogs.add(new ConsoleEntry("alert", msg));
                    if (domBridge != null) domBridge.onAlert(msg);
                    return null;
                };
                case "mc_give", "give" -> (BuiltinMethod) this::invokeMcGive;
                case "mc_r" -> (BuiltinMethod) this::invokeMcCommand;
                case "function" -> parseAnonymousFunctionExpr();
                case "parseInt" -> (BuiltinMethod) args -> args.isEmpty() ? Double.NaN : (double) ((long) toDouble(args.get(0)));
                case "parseFloat", "Number" -> (BuiltinMethod) args -> args.isEmpty() ? 0.0 : toDouble(args.get(0));
                case "String" -> (BuiltinMethod) args -> args.isEmpty() ? "" : jsToString(args.get(0));
                case "Boolean" -> (BuiltinMethod) args -> !args.isEmpty() && isTruthy(args.get(0));
                default -> lookupVar(t.text);
            };
        }
        next();
        return null;
    }

    private Object invokeMcGive(List<Object> args) {
        if (args == null || args.isEmpty()) return null;
        String material = jsToString(args.get(0)).trim();
        if (material.isEmpty()) return null;
        int amount = args.size() >= 2 ? Math.max(1, (int) Math.round(toDouble(args.get(1)))) : 1;
        String customName = args.size() >= 3 ? jsToString(args.get(2)).trim() : "";
        if (domBridge != null) {
            domBridge.onMcGive(material, amount, customName);
        }
        return Boolean.TRUE;
    }

    /**
     * mc.r("command")
     * mc.r("command", true)                   -> also logs to server console
     * mc.r("command", function(out, ok) {})   -> receives captured command output in JS
     * mc.r("command", true, function(out) {}) -> logs to server console AND returns output to JS
     */
    private Object invokeMcCommand(List<Object> args) {
        if (args == null || args.isEmpty()) return null;
        String command = jsToString(args.get(0)).trim();
        if (command.isEmpty()) return null;
        boolean logToConsole = false;
        Object callback = null;
        for (int i = 1; i < args.size(); i++) {
            Object a = args.get(i);
            if (a instanceof Boolean b) {
                logToConsole = b;
            } else if (a instanceof UserFn || a instanceof BuiltinMethod) {
                callback = a;
            }
        }
        if (domBridge != null) {
            domBridge.onMcCommand(command, logToConsole, callback);
        }
        return Boolean.TRUE;
    }

    private UserFn parseAnonymousFunctionExpr() {
        // Optional function name before '('
        if (peek().type == TokType.IDENT) next();
        expect(TokType.PUNCT, "(");
        List<String> params = new ArrayList<>();
        while (!isEof() && !match(TokType.PUNCT, ")")) {
            params.add(next().text);
            match(TokType.PUNCT, ",");
        }
        expect(TokType.PUNCT, "{");
        List<Tok> body = new ArrayList<>();
        int d = 1;
        while (!isEof() && d > 0) {
            Tok t = next();
            if (t.type == TokType.PUNCT && t.text.equals("{")) d++;
            else if (t.type == TokType.PUNCT && t.text.equals("}")) {
                d--;
                if (d == 0) break;
            }
            body.add(t);
        }
        body.add(new Tok(TokType.EOF, ""));
        return new UserFn(params, body);
    }

    public void deliverCommandResult(Object callbackFn, boolean ok, String output) {
        String safeOut = output == null ? "" : output;
        mcObject.put("lastOutput", safeOut);
        mcObject.put("lastOk", ok);

        this.steps = 0;
        this.callDepth = 0;
        this.deadlineMs = System.currentTimeMillis() + MAX_TIME_MS;
        List<Object> cbArgs = List.of(safeOut, ok);
        try {
            if (callbackFn instanceof UserFn uf) {
                callUserFn(uf, cbArgs);
            } else if (callbackFn instanceof BuiltinMethod bm) {
                bm.call(cbArgs);
            }
            Object globalHandler = globals.get("onMcOutput");
            if (globalHandler instanceof UserFn guf && globalHandler != callbackFn) {
                callUserFn(guf, cbArgs);
            }
        } catch (RuntimeException re) {
            consoleLogs.add(new ConsoleEntry("error", "JS Callback Error: " + (re.getMessage() != null ? re.getMessage() : re.getClass().getSimpleName())));
        }
    }

    private String evalTemplate(String raw) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int n = raw.length();
        while (i < n) {
            if (raw.charAt(i) == '$' && i + 1 < n && raw.charAt(i + 1) == '{') {
                int end = raw.indexOf('}', i + 2);
                if (end > i + 2) {
                    String expr = raw.substring(i + 2, end);
                    List<Tok> prevT = tokens;
                    int prevP = pos;
                    tokens = tokenize(expr);
                    pos = 0;
                    try {
                        sb.append(jsToString(parseExpression()));
                    } finally {
                        tokens = prevT;
                        pos = prevP;
                    }
                    i = end + 1;
                    continue;
                }
            }
            sb.append(raw.charAt(i++));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Object getProperty(Object obj, String prop) {
        if ("BUILTIN_CONSOLE".equals(obj)) {
            return (BuiltinMethod) args -> {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) sb.append(' ');
                    sb.append(formatForConsole(args.get(i)));
                }
                String lvl = prop.equals("error") ? "error" : (prop.equals("warn") ? "warn" : "log");
                consoleLogs.add(new ConsoleEntry(lvl, sb.toString()));
                return null;
            };
        }
        if ("BUILTIN_DOCUMENT".equals(obj)) {
            if (prop.equals("getElementById") || prop.equals("querySelector")) {
                return (BuiltinMethod) args -> {
                    if (args.isEmpty() || domBridge == null) return null;
                    String id = jsToString(args.get(0)).replaceFirst("^#", "");
                    return domBridge.getElementById(id);
                };
            }
            if (prop.equals("write") || prop.equals("writeln")) {
                return (BuiltinMethod) args -> {
                    if (domBridge != null && !args.isEmpty()) {
                        domBridge.documentWrite(jsToString(args.get(0)));
                    }
                    return null;
                };
            }
            return null;
        }
        if ("BUILTIN_MATH".equals(obj)) {
            return switch (prop) {
                case "PI" -> Math.PI;
                case "E" -> Math.E;
                case "floor" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.floor(toDouble(a.get(0)));
                case "ceil" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.ceil(toDouble(a.get(0)));
                case "round" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : (double) Math.round(toDouble(a.get(0)));
                case "abs" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.abs(toDouble(a.get(0)));
                case "sqrt" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.sqrt(toDouble(a.get(0)));
                case "pow" -> (BuiltinMethod) a -> a.size() < 2 ? Double.NaN : Math.pow(toDouble(a.get(0)), toDouble(a.get(1)));
                case "random" -> (BuiltinMethod) a -> random.nextDouble();
                case "min" -> (BuiltinMethod) a -> a.stream().mapToDouble(JsSandboxInterpreter::toDouble).min().orElse(Double.POSITIVE_INFINITY);
                case "max" -> (BuiltinMethod) a -> a.stream().mapToDouble(JsSandboxInterpreter::toDouble).max().orElse(Double.NEGATIVE_INFINITY);
                case "sin" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.sin(toDouble(a.get(0)));
                case "cos" -> (BuiltinMethod) a -> a.isEmpty() ? Double.NaN : Math.cos(toDouble(a.get(0)));
                default -> null;
            };
        }
        if ("BUILTIN_JSON".equals(obj)) {
            if (prop.equals("stringify")) {
                return (BuiltinMethod) a -> a.isEmpty() ? "null" : toJson(a.get(0));
            }
            return null;
        }
        if ("BUILTIN_DATE".equals(obj)) {
            if (prop.equals("now")) {
                return (BuiltinMethod) a -> (double) System.currentTimeMillis();
            }
            return null;
        }
        if (obj instanceof DomElementHandle el) {
            return switch (prop) {
                case "textContent", "innerText", "innerHTML" -> el.getText();
                case "value" -> el.getValue();
                case "style" -> new StyleProxy(el);
                default -> null;
            };
        }
        if (obj instanceof StyleProxy sp) {
            return sp.el.getStyle(prop);
        }
        if (obj instanceof String s) {
            return switch (prop) {
                case "length" -> (double) s.length();
                case "toUpperCase" -> (BuiltinMethod) a -> s.toUpperCase(Locale.ROOT);
                case "toLowerCase" -> (BuiltinMethod) a -> s.toLowerCase(Locale.ROOT);
                case "trim" -> (BuiltinMethod) a -> s.trim();
                case "includes" -> (BuiltinMethod) a -> !a.isEmpty() && s.contains(jsToString(a.get(0)));
                case "replace" -> (BuiltinMethod) a -> a.size() < 2 ? s : s.replace(jsToString(a.get(0)), jsToString(a.get(1)));
                case "split" -> (BuiltinMethod) a -> {
                    String sep = a.isEmpty() ? "" : jsToString(a.get(0));
                    String[] parts = sep.isEmpty() ? s.split("") : s.split(java.util.regex.Pattern.quote(sep), -1);
                    List<Object> list = new ArrayList<>();
                    Collections.addAll(list, parts);
                    return list;
                };
                case "slice", "substring" -> (BuiltinMethod) a -> {
                    int st = a.isEmpty() ? 0 : (int) toDouble(a.get(0));
                    int en = a.size() >= 2 ? (int) toDouble(a.get(1)) : s.length();
                    if (st < 0) st = Math.max(0, s.length() + st);
                    if (en < 0) en = Math.max(0, s.length() + en);
                    st = Math.max(0, Math.min(s.length(), st));
                    en = Math.max(st, Math.min(s.length(), en));
                    return s.substring(st, en);
                };
                default -> null;
            };
        }
        if (obj instanceof List<?> list) {
            List<Object> ml = (List<Object>) list;
            return switch (prop) {
                case "length" -> (double) ml.size();
                case "push" -> (BuiltinMethod) a -> { ml.addAll(a); return (double) ml.size(); };
                case "pop" -> (BuiltinMethod) a -> ml.isEmpty() ? null : ml.remove(ml.size() - 1);
                case "join" -> (BuiltinMethod) a -> {
                    String sep = a.isEmpty() ? "," : jsToString(a.get(0));
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < ml.size(); i++) {
                        if (i > 0) sb.append(sep);
                        sb.append(jsToString(ml.get(i)));
                    }
                    return sb.toString();
                };
                case "includes" -> (BuiltinMethod) a -> !a.isEmpty() && ml.stream().anyMatch(x -> jsEquals(x, a.get(0)));
                case "reverse" -> (BuiltinMethod) a -> { Collections.reverse(ml); return ml; };
                default -> null;
            };
        }
        if (obj instanceof Map<?, ?> m) {
            return m.get(prop);
        }
        return null;
    }

    private Object getIndex(Object obj, Object key) {
        if (obj instanceof List<?> list) {
            int idx = (int) toDouble(key);
            return (idx >= 0 && idx < list.size()) ? list.get(idx) : null;
        }
        if (obj instanceof Map<?, ?> m) return m.get(jsToString(key));
        if (obj instanceof String s) {
            int idx = (int) toDouble(key);
            return (idx >= 0 && idx < s.length()) ? String.valueOf(s.charAt(idx)) : null;
        }
        return null;
    }

    private Object callUserFn(UserFn fn, List<Object> args) {
        if (++callDepth > MAX_CALL_DEPTH) throw new LimitException("JS max recursion depth exceeded.");
        Map<String, Object> prevScope = this.scope;
        List<Tok> prevTokens = this.tokens;
        int prevPos = this.pos;

        Map<String, Object> local = new LinkedHashMap<>();
        for (int i = 0; i < fn.params.size(); i++) {
            local.put(fn.params.get(i), i < args.size() ? args.get(i) : null);
        }
        this.scope = local;
        this.tokens = fn.body;
        this.pos = 0;
        try {
            while (!isEof()) execStatement();
            return null;
        } catch (ReturnSignal ret) {
            return ret.value;
        } finally {
            this.scope = prevScope;
            this.tokens = prevTokens;
            this.pos = prevPos;
            callDepth--;
        }
    }

    private Object lookupVar(String name) {
        if (scope.containsKey(name)) return scope.get(name);
        if (globals.containsKey(name)) return globals.get(name);
        if (functions.containsKey(name)) return functions.get(name);
        return null;
    }

    private void storeVar(String name, Object val) {
        if (scope != globals && !scope.containsKey(name) && globals.containsKey(name)) {
            globals.put(name, val);
        } else {
            scope.put(name, val);
        }
    }

    private static boolean isTruthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Double d) return d != 0.0 && !Double.isNaN(d);
        if (v instanceof String s) return !s.isEmpty();
        return true;
    }

    private static double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Double d) return d;
        if (v instanceof Boolean b) return b ? 1.0 : 0.0;
        if (v instanceof String s) {
            try { return Double.parseDouble(s.trim()); }
            catch (NumberFormatException e) { return Double.NaN; }
        }
        return Double.NaN;
    }

    private static boolean jsEquals(Object a, Object b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a instanceof Double da && b instanceof Double db) return Math.abs(da - db) < 1e-9;
        return jsToString(a).equals(jsToString(b));
    }

    public static String jsToString(Object v) {
        if (v == null) return "undefined";
        if (v instanceof Boolean b) return b ? "true" : "false";
        if (v instanceof Double d) {
            if (Double.isNaN(d)) return "NaN";
            if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
            if (d == Math.floor(d) && Math.abs(d) < 1e15) return String.valueOf(d.longValue());
            return String.valueOf(d);
        }
        if (v instanceof List<?> || v instanceof Map<?, ?>) return toJson(v);
        return String.valueOf(v);
    }

    private static String formatForConsole(Object v) {
        return v == null ? "undefined" : jsToString(v);
    }

    private static String toJson(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean b) return b ? "true" : "false";
        if (v instanceof Double) return jsToString(v);
        if (v instanceof List<?> list) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(toJson(list.get(i)));
            }
            return sb.append("]").toString();
        }
        if (v instanceof Map<?, ?> m) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(", ");
                sb.append("\"").append(e.getKey()).append("\": ").append(toJson(e.getValue()));
                first = false;
            }
            return sb.append("}").toString();
        }
        return "\"" + jsToString(v).replace("\"", "\\\"") + "\"";
    }
}
