package org.mybatis.openhelper.navigation;

import com.intellij.openapi.util.TextRange;

import java.util.*;

/**
 * Lightweight, zero-dependency OGNL expression parser and XML entity offset mapper
 * for MyBatis dynamic SQL attributes ({@code if/@test}, {@code when/@test},
 * {@code bind/@value}, {@code foreach/@collection}) and {@code ${...}} expressions.
 */
final class OgnlParser {
    private static final Set<String> LITERALS = Set.of("null", "true", "false");
    private static final Set<String> KEYWORDS = Set.of(
            "and", "or", "not", "in", "instanceof", "new",
            "eq", "neq", "lt", "lte", "gt", "gte",
            "shl", "shr", "ushr", "band", "bor", "xor"
    );
    private static final Set<String> VALUE_KEYWORDS = Set.of(
            "and", "or", "not", "in",
            "eq", "neq", "lt", "lte", "gt", "gte",
            "shl", "shr", "ushr", "band", "bor", "xor"
    );
    private static final Set<String> OGNL_MAP_PROPERTIES = Set.of(
            "size", "keys", "keySet", "values", "isEmpty"
    );

    static boolean isOgnlMapProperty(String name) {
        return name != null && OGNL_MAP_PROPERTIES.contains(name);
    }

    static final class DecodedText {
        final String text;
        final int[] rawStarts;
        final int[] rawEnds;

        DecodedText(String text, int[] rawStarts, int[] rawEnds) {
            this.text = text;
            this.rawStarts = rawStarts;
            this.rawEnds = rawEnds;
        }

        int rawStart(int decodedIndex) {
            if (text.isEmpty()) return 0;
            if (decodedIndex >= text.length()) return rawEnds[text.length() - 1];
            return rawStarts[decodedIndex];
        }

        int rawEnd(int decodedEndExclusive) {
            if (text.isEmpty() || decodedEndExclusive <= 0) return 0;
            return rawEnds[Math.min(decodedEndExclusive, text.length()) - 1];
        }

        boolean hasEncodedChar(int decodedStart, int decodedEndExclusive) {
            for (int i = decodedStart; i < decodedEndExclusive && i < text.length(); i++) {
                if (rawEnds[i] - rawStarts[i] != 1) return true;
            }
            return false;
        }
    }

    static final class Segment {
        final String name;
        final int rawStart;
        final int rawEnd;
        final boolean methodCall;
        final int argCount;
        final boolean indexed;
        final boolean indexNumeric;
        final boolean indexString;
        final boolean encoded;

        Segment(String name, int rawStart, int rawEnd, boolean methodCall, int argCount, boolean encoded) {
            this(name, rawStart, rawEnd, methodCall, argCount, false, false, false, encoded);
        }

        private Segment(String name, int rawStart, int rawEnd, boolean methodCall, int argCount,
                        boolean indexed, boolean indexNumeric, boolean indexString, boolean encoded) {
            this.name = name;
            this.rawStart = rawStart;
            this.rawEnd = rawEnd;
            this.methodCall = methodCall;
            this.argCount = argCount;
            this.indexed = indexed;
            this.indexNumeric = indexNumeric;
            this.indexString = indexString;
            this.encoded = encoded;
        }

        static Segment index(int rawStart, int rawEnd, boolean indexNumeric, boolean indexString, boolean encoded) {
            return new Segment(null, rawStart, rawEnd, false, -1, true, indexNumeric, indexString, encoded);
        }

        TextRange range(int baseOffset) {
            return new TextRange(baseOffset + rawStart, baseOffset + rawEnd);
        }
    }

    static final class PathRef {
        final List<Segment> segments;

        PathRef(List<Segment> segments) {
            this.segments = segments;
        }

        Segment root() {
            return segments.get(0);
        }
    }

    enum ExprKind {
        PATH,
        STRING,
        BOOLEAN,
        NUMBER,
        NULL,
        INDEX,
        UNKNOWN
    }

    static final class ExprInfo {
        final ExprKind kind;
        final PathRef path;
        final ExprInfo base;

        ExprInfo(ExprKind kind, PathRef path, ExprInfo base) {
            this.kind = kind;
            this.path = path;
            this.base = base;
        }

        static final ExprInfo UNKNOWN = new ExprInfo(ExprKind.UNKNOWN, null, null);
        static final ExprInfo STRING = new ExprInfo(ExprKind.STRING, null, null);
        static final ExprInfo BOOLEAN = new ExprInfo(ExprKind.BOOLEAN, null, null);
        static final ExprInfo NUMBER = new ExprInfo(ExprKind.NUMBER, null, null);
        static final ExprInfo NULL = new ExprInfo(ExprKind.NULL, null, null);
    }

    static final class ParseResult {
        final boolean valid;
        final boolean renameSafe;
        final List<PathRef> paths;
        final ExprInfo rootExpr;

        ParseResult(boolean valid, boolean renameSafe, List<PathRef> paths, ExprInfo rootExpr) {
            this.valid = valid;
            this.renameSafe = renameSafe;
            this.paths = paths;
            this.rootExpr = rootExpr;
        }
    }

    static final class QualifierStep {
        enum Kind { PROPERTY, METHOD_CALL, INDEX }

        final Kind kind;
        final String name;
        final boolean indexNumeric;
        final boolean indexString;
        final int argCount;

        private QualifierStep(Kind kind, String name, boolean indexNumeric, boolean indexString, int argCount) {
            this.kind = kind;
            this.name = name;
            this.indexNumeric = indexNumeric;
            this.indexString = indexString;
            this.argCount = argCount;
        }

        static QualifierStep property(String name) {
            return new QualifierStep(Kind.PROPERTY, name, false, false, -1);
        }

        static QualifierStep methodCall(String name, int argCount) {
            return new QualifierStep(Kind.METHOD_CALL, name, false, false, argCount);
        }

        static QualifierStep index(boolean indexNumeric, boolean indexString) {
            return new QualifierStep(Kind.INDEX, null, indexNumeric, indexString, -1);
        }
    }

    static final class CompletionContext {
        final List<QualifierStep> qualifierSteps;
        final String prefix;

        CompletionContext(List<QualifierStep> qualifierSteps, String prefix) {
            this.qualifierSteps = qualifierSteps;
            this.prefix = prefix;
        }
    }

    private enum TokKind {
        IDENT, NUMBER, STRING, OP, LPAREN, RPAREN, LBRACKET, RBRACKET,
        LBRACE, RBRACE, DOT, COMMA, QUESTION, COLON, AT, HASH, EOF, INVALID
    }

    private static final class Token {
        final TokKind kind;
        final String text;
        final int decStart;
        final int decEnd;

        Token(TokKind kind, String text, int decStart, int decEnd) {
            this.kind = kind;
            this.text = text;
            this.decStart = decStart;
            this.decEnd = decEnd;
        }
    }

    private OgnlParser() {}

    static DecodedText decodeXml(String raw) {
        int n = raw.length();
        StringBuilder out = new StringBuilder(n);
        int[] starts = new int[n];
        int[] ends = new int[n];
        int outLen = 0;
        int i = 0;
        while (i < n) {
            char c = raw.charAt(i);
            if (c == '&') {
                int semi = raw.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 10) {
                    String entity = raw.substring(i + 1, semi);
                    Character decoded = decodeEntity(entity);
                    if (decoded != null) {
                        out.append(decoded.charValue());
                        starts[outLen] = i;
                        ends[outLen] = semi + 1;
                        outLen++;
                        i = semi + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            starts[outLen] = i;
            ends[outLen] = i + 1;
            outLen++;
            i++;
        }
        return new DecodedText(out.toString(), Arrays.copyOf(starts, outLen), Arrays.copyOf(ends, outLen));
    }

    static DecodedText rawIdentity(String raw) {
        int n = raw.length();
        int[] starts = new int[n];
        int[] ends = new int[n];
        for (int i = 0; i < n; i++) {
            starts[i] = i;
            ends[i] = i + 1;
        }
        return new DecodedText(raw, starts, ends);
    }

    private static Character decodeEntity(String entity) {
        switch (entity) {
            case "lt": return '<';
            case "gt": return '>';
            case "amp": return '&';
            case "quot": return '"';
            case "apos": return '\'';
            default:
                if (entity.startsWith("#")) {
                    try {
                        int code = entity.startsWith("#x") || entity.startsWith("#X")
                                ? Integer.parseInt(entity.substring(2), 16)
                                : Integer.parseInt(entity.substring(1), 10);
                        if (code >= 0 && code <= 0xFFFF) return (char) code;
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
                return null;
        }
    }

    static ParseResult parseAttribute(String rawInner) {
        return parse(decodeXml(rawInner));
    }

    static ParseResult parseRaw(String raw) {
        return parse(rawIdentity(raw));
    }

    /**
     * Parses a MyBatis {@code #{...}} placeholder property path (supporting single {@code [index]} per segment,
     * such as {@code list[0].name} or {@code map[key].name}) into a {@link PathRef} without treating
     * literal bracket keys as OGNL variable references.
     */
    static PathRef parsePlaceholderPath(DecodedText decoded) {
        if (decoded == null || decoded.text.isEmpty()) return null;
        String text = decoded.text;
        int n = text.length();
        List<Segment> segments = new ArrayList<>();
        int i = 0;
        while (i < n) {
            int nameStart = i;
            while (i < n && text.charAt(i) != '.' && text.charAt(i) != '[') i++;
            String name = text.substring(nameStart, i);
            if (!name.matches(ParameterModel.NAME)) return null;
            boolean encoded = decoded.hasEncodedChar(nameStart, i);
            segments.add(new Segment(name, decoded.rawStart(nameStart), decoded.rawEnd(i), false, -1, encoded));
            if (i < n && text.charAt(i) == '[') {
                int open = i;
                int close = text.indexOf(']', open + 1);
                if (close < 0 || close == open + 1) return null;
                String idxText = text.substring(open + 1, close);
                boolean numeric = isDigits(idxText);
                if (!numeric && !idxText.matches("[a-zA-Z_][a-zA-Z_0-9_-]*")) return null;
                boolean idxEncoded = decoded.hasEncodedChar(open, close + 1);
                segments.add(Segment.index(decoded.rawStart(open), decoded.rawEnd(close + 1), numeric, !numeric, idxEncoded));
                i = close + 1;
            }
            if (i < n) {
                if (text.charAt(i) != '.') return null;
                i++;
                if (i == n) return null;
            }
        }
        return segments.isEmpty() ? null : new PathRef(segments);
    }

    /**
     * Parses a dotted/indexed {@code #{...}} qualifier prefix ending with {@code '.'}
     * (e.g. {@code "user.children[0]."}) into {@link QualifierStep}s.
     */
    static List<QualifierStep> parsePlaceholderQualifier(String qualifierWithTrailingDot) {
        if (qualifierWithTrailingDot == null || qualifierWithTrailingDot.isEmpty()) {
            return Collections.emptyList();
        }
        String trimmed = qualifierWithTrailingDot.endsWith(".")
                ? qualifierWithTrailingDot.substring(0, qualifierWithTrailingDot.length() - 1)
                : qualifierWithTrailingDot;
        PathRef path = parsePlaceholderPath(rawIdentity(trimmed));
        if (path == null) return null;
        List<QualifierStep> steps = new ArrayList<>(path.segments.size());
        for (Segment seg : path.segments) {
            steps.add(seg.indexed
                    ? QualifierStep.index(seg.indexNumeric, seg.indexString)
                    : QualifierStep.property(seg.name));
        }
        return steps;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    static ParseResult parse(DecodedText decoded) {
        List<Token> tokens = tokenize(decoded.text);
        if (tokens.size() == 1 && tokens.get(0).kind == TokKind.EOF) {
            return new ParseResult(false, false, Collections.emptyList(), ExprInfo.UNKNOWN);
        }
        Parser parser = new Parser(decoded, tokens);
        ExprInfo root = parser.parseExpression();
        if (parser.peek().kind != TokKind.EOF) {
            parser.valid = false;
            parser.renameSafe = false;
        }
        return new ParseResult(parser.valid, parser.valid && parser.renameSafe, parser.paths, root);
    }

    /**
     * Extracts completion context (qualifier chain + identifier prefix) at the end of a partial OGNL snippet.
     * Returns null inside string literals, static references, numeric literals, or invalid positions.
     */
    static CompletionContext completionContext(String rawPrefix, boolean decodeXmlEntities) {
        DecodedText decoded = decodeXmlEntities ? decodeXml(rawPrefix) : rawIdentity(rawPrefix);
        String text = decoded.text;
        List<Token> tokens = tokenize(text);
        if (!tokens.isEmpty() && tokens.get(tokens.size() - 1).kind == TokKind.INVALID) {
            return null;
        }
        // Drop trailing EOF
        List<Token> list = tokens.subList(0, tokens.size() - 1);
        if (list.isEmpty()) {
            return new CompletionContext(Collections.emptyList(), "");
        }
        // Check if cursor is directly attached to the last token (no trailing whitespace)
        boolean trailingSpace = !text.isEmpty() && Character.isWhitespace(text.charAt(text.length() - 1));
        Token last = list.get(list.size() - 1);

        // Inside/right after an unclosed static reference "@foo.Bar@" -> do not suggest params for class/member
        if (inStaticReference(list, trailingSpace)) {
            return null;
        }

        if (trailingSpace) {
            // After an operator, keyword, opening bracket/paren, comma, ?, :
            if (isExpectingValueAfter(last)) {
                return new CompletionContext(Collections.emptyList(), "");
            }
            return null;
        }

        if (last.kind == TokKind.DOT) {
            List<QualifierStep> chain = extractQualifierChain(list, list.size() - 1);
            return chain == null ? null : new CompletionContext(chain, "");
        }
        if (last.kind == TokKind.IDENT) {
            if (list.size() >= 2 && list.get(list.size() - 2).kind == TokKind.DOT) {
                List<QualifierStep> chain = extractQualifierChain(list, list.size() - 2);
                return chain == null ? null : new CompletionContext(chain, last.text);
            }
            if (list.size() >= 2) {
                Token prev = list.get(list.size() - 2);
                if (prev.kind == TokKind.HASH || prev.kind == TokKind.AT) return null;
                if (!isExpectingValueAfter(prev)) return null;
            }
            return new CompletionContext(Collections.emptyList(), last.text);
        }
        if (isExpectingValueAfter(last) && last.kind != TokKind.IDENT) {
            return new CompletionContext(Collections.emptyList(), "");
        }
        return null;
    }

    private static boolean inStaticReference(List<Token> list, boolean trailingSpace) {
        int atCount = 0;
        for (Token t : list) {
            if (t.kind == TokKind.AT) atCount++;
        }
        if (atCount % 2 == 1) return true;
        if (!trailingSpace && !list.isEmpty()) {
            int n = list.size();
            if (list.get(n - 1).kind == TokKind.AT) return true;
            if (n >= 2 && list.get(n - 1).kind == TokKind.IDENT && list.get(n - 2).kind == TokKind.AT) return true;
        }
        return false;
    }

    private static boolean isExpectingValueAfter(Token token) {
        switch (token.kind) {
            case OP:
            case LPAREN:
            case LBRACKET:
            case LBRACE:
            case COMMA:
            case QUESTION:
            case COLON:
                return true;
            case IDENT:
                return VALUE_KEYWORDS.contains(token.text);
            default:
                return false;
        }
    }

    private static List<QualifierStep> extractQualifierChain(List<Token> list, int dotIndex) {
        LinkedList<QualifierStep> chain = new LinkedList<>();
        int idx = dotIndex - 1;
        while (idx >= 0) {
            while (idx >= 0 && list.get(idx).kind == TokKind.RBRACKET) {
                int open = findMatchingOpen(list, idx);
                if (open < 0 || open + 1 == idx) return null;
                boolean numeric = idx == open + 2 && list.get(open + 1).kind == TokKind.NUMBER;
                boolean string = idx == open + 2 && list.get(open + 1).kind == TokKind.STRING;
                chain.addFirst(QualifierStep.index(numeric, string));
                idx = open - 1;
            }
            if (idx < 0) return null;
            Token t = list.get(idx);
            if (t.kind == TokKind.RPAREN) {
                int open = findMatchingOpen(list, idx);
                if (open < 2 || list.get(open - 1).kind != TokKind.IDENT
                        || list.get(open - 2).kind != TokKind.DOT) {
                    return null;
                }
                Token methodTok = list.get(open - 1);
                if (LITERALS.contains(methodTok.text) || KEYWORDS.contains(methodTok.text)) {
                    return null;
                }
                chain.addFirst(QualifierStep.methodCall(methodTok.text, argCountBetween(list, open, idx)));
                idx = open - 3;
                continue;
            }
            if (t.kind != TokKind.IDENT || LITERALS.contains(t.text) || KEYWORDS.contains(t.text)) {
                return null;
            }
            if (idx >= 1 && list.get(idx - 1).kind == TokKind.HASH) {
                int hashIdx = idx - 1;
                if ("root".equals(t.text)
                        || ("this".equals(t.text) && !isInsideProjectionOrChain(list, hashIdx))) {
                    if (hashIdx > 0 && !isExpectingValueAfter(list.get(hashIdx - 1))) {
                        return null;
                    }
                    if (!chain.isEmpty() && chain.getFirst().kind != QualifierStep.Kind.PROPERTY) {
                        return null;
                    }
                    return chain;
                }
                return null;
            }
            chain.addFirst(QualifierStep.property(t.text));
            idx--;
            if (idx >= 0 && list.get(idx).kind == TokKind.DOT) {
                idx--;
            } else {
                if (idx >= 0 && list.get(idx).kind == TokKind.AT) {
                    return null;
                }
                if (idx >= 0 && !isExpectingValueAfter(list.get(idx))) {
                    return null;
                }
                break;
            }
        }
        return chain.isEmpty() || chain.getFirst().kind != QualifierStep.Kind.PROPERTY ? null : chain;
    }

    private static int argCountBetween(List<Token> list, int open, int close) {
        if (close == open + 1) return 0;
        int args = 1;
        int depth = 0;
        for (int i = open + 1; i < close; i++) {
            TokKind k = list.get(i).kind;
            if (k == TokKind.LPAREN || k == TokKind.LBRACKET || k == TokKind.LBRACE) depth++;
            else if (k == TokKind.RPAREN || k == TokKind.RBRACKET || k == TokKind.RBRACE) depth--;
            else if (k == TokKind.COMMA && depth == 0) args++;
        }
        return args;
    }

    private static int findMatchingOpen(List<Token> list, int closeIdx) {
        Deque<TokKind> expected = new ArrayDeque<>();
        for (int i = closeIdx; i >= 0; i--) {
            TokKind k = list.get(i).kind;
            if (k == TokKind.RBRACKET) expected.push(TokKind.LBRACKET);
            else if (k == TokKind.RPAREN) expected.push(TokKind.LPAREN);
            else if (k == TokKind.RBRACE) expected.push(TokKind.LBRACE);
            else if (k == TokKind.LBRACKET || k == TokKind.LPAREN || k == TokKind.LBRACE) {
                if (expected.isEmpty() || expected.pop() != k) return -1;
                if (expected.isEmpty()) return i;
            }
        }
        return -1;
    }

    /**
     * Returns {@code true} if {@code pos} lies inside an unclosed OGNL projection/selection
     * ({@code .{...}}, {@code .?{...}}, {@code .^{...}}) or parenthesized chain ({@code .(...)})
     * where {@code #this} is rebound to a sub-element instead of {@code #root}.
     */
    private static boolean isInsideProjectionOrChain(List<Token> list, int pos) {
        Deque<Boolean> scopes = new ArrayDeque<>();
        for (int i = 0; i < pos; i++) {
            Token t = list.get(i);
            if (t.kind == TokKind.LBRACE) {
                boolean isProj = (i >= 1 && list.get(i - 1).kind == TokKind.DOT)
                        || (i >= 2 && list.get(i - 2).kind == TokKind.DOT
                        && (list.get(i - 1).kind == TokKind.QUESTION
                        || (list.get(i - 1).kind == TokKind.OP && "^".equals(list.get(i - 1).text))));
                scopes.push(isProj);
            } else if (t.kind == TokKind.LPAREN) {
                boolean isChain = i >= 1 && list.get(i - 1).kind == TokKind.DOT;
                scopes.push(isChain);
            } else if (t.kind == TokKind.RBRACE || t.kind == TokKind.RPAREN) {
                if (!scopes.isEmpty()) scopes.pop();
            }
        }
        for (Boolean rebound : scopes) {
            if (rebound) return true;
        }
        return false;
    }

    private static List<Token> tokenize(String s) {
        List<Token> out = new ArrayList<>();
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (isIdentStart(c)) {
                int start = i++;
                while (i < n && isIdentPart(s.charAt(i))) i++;
                out.add(new Token(TokKind.IDENT, s.substring(start, i), start, i));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                if (i < n && s.charAt(i) == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1))) {
                    i++;
                    while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                }
                out.add(new Token(TokKind.NUMBER, s.substring(start, i), start, i));
                continue;
            }
            if (c == '\'' || c == '"') {
                int start = i++;
                boolean closed = false;
                while (i < n) {
                    char ch = s.charAt(i++);
                    if (ch == '\\' && i < n) {
                        i++;
                        continue;
                    }
                    if (ch == c) {
                        closed = true;
                        break;
                    }
                }
                if (!closed) {
                    out.add(new Token(TokKind.INVALID, s.substring(start), start, n));
                    return out;
                }
                out.add(new Token(TokKind.STRING, s.substring(start, i), start, i));
                continue;
            }
            // Three-char / two-char operators
            if (i + 2 < n && s.startsWith(">>>", i)) {
                out.add(new Token(TokKind.OP, ">>>", i, i + 3));
                i += 3;
                continue;
            }
            if (i + 1 < n) {
                String two = s.substring(i, i + 2);
                if ("==".equals(two) || "!=".equals(two) || "<=".equals(two) || ">=".equals(two)
                        || "&&".equals(two) || "||".equals(two) || "<<".equals(two) || ">>".equals(two)) {
                    out.add(new Token(TokKind.OP, two, i, i + 2));
                    i += 2;
                    continue;
                }
            }
            int start = i++;
            switch (c) {
                case '(': out.add(new Token(TokKind.LPAREN, "(", start, i)); break;
                case ')': out.add(new Token(TokKind.RPAREN, ")", start, i)); break;
                case '[': out.add(new Token(TokKind.LBRACKET, "[", start, i)); break;
                case ']': out.add(new Token(TokKind.RBRACKET, "]", start, i)); break;
                case '{': out.add(new Token(TokKind.LBRACE, "{", start, i)); break;
                case '}': out.add(new Token(TokKind.RBRACE, "}", start, i)); break;
                case '.': out.add(new Token(TokKind.DOT, ".", start, i)); break;
                case ',': out.add(new Token(TokKind.COMMA, ",", start, i)); break;
                case '?': out.add(new Token(TokKind.QUESTION, "?", start, i)); break;
                case ':': out.add(new Token(TokKind.COLON, ":", start, i)); break;
                case '@': out.add(new Token(TokKind.AT, "@", start, i)); break;
                case '#': out.add(new Token(TokKind.HASH, "#", start, i)); break;
                case '+': case '-': case '*': case '/': case '%':
                case '!': case '~': case '<': case '>': case '&': case '|': case '^':
                    out.add(new Token(TokKind.OP, String.valueOf(c), start, i));
                    break;
                default:
                    out.add(new Token(TokKind.INVALID, String.valueOf(c), start, i));
                    return out;
            }
        }
        out.add(new Token(TokKind.EOF, "", n, n));
        return out;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static final class Parser {
        final DecodedText decoded;
        final List<Token> tokens;
        final List<PathRef> paths = new ArrayList<>();
        int pos = 0;
        boolean valid = true;
        boolean renameSafe = true;

        Parser(DecodedText decoded, List<Token> tokens) {
            this.decoded = decoded;
            this.tokens = tokens;
        }

        Token peek() {
            return tokens.get(pos);
        }

        Token peek(int offset) {
            int idx = pos + offset;
            return idx < tokens.size() ? tokens.get(idx) : tokens.get(tokens.size() - 1);
        }

        Token next() {
            Token t = tokens.get(pos);
            if (pos + 1 < tokens.size()) pos++;
            return t;
        }

        boolean match(TokKind kind) {
            if (peek().kind == kind) {
                next();
                return true;
            }
            return false;
        }

        boolean matchOp(String... ops) {
            Token t = peek();
            if (t.kind == TokKind.OP || t.kind == TokKind.IDENT) {
                for (String op : ops) {
                    if (op.equals(t.text)) {
                        next();
                        return true;
                    }
                }
            }
            return false;
        }

        ExprInfo parseExpression() {
            return parseTernary();
        }

        private ExprInfo parseTernary() {
            ExprInfo cond = parseOr();
            if (match(TokKind.QUESTION)) {
                ExprInfo thenExpr = parseExpression();
                if (!match(TokKind.COLON)) {
                    valid = false;
                    renameSafe = false;
                    return ExprInfo.UNKNOWN;
                }
                ExprInfo elseExpr = parseExpression();
                if (thenExpr.kind == ExprKind.STRING && elseExpr.kind == ExprKind.STRING) return ExprInfo.STRING;
                return ExprInfo.UNKNOWN;
            }
            return cond;
        }

        private ExprInfo parseOr() {
            ExprInfo left = parseAnd();
            while (matchOp("||", "or")) {
                parseAnd();
                left = ExprInfo.BOOLEAN;
            }
            return left;
        }

        private ExprInfo parseAnd() {
            ExprInfo left = parseBitOr();
            while (matchOp("&&", "and")) {
                parseBitOr();
                left = ExprInfo.BOOLEAN;
            }
            return left;
        }

        private ExprInfo parseBitOr() {
            ExprInfo left = parseBitXor();
            while (matchOp("|", "bor")) {
                parseBitXor();
                left = ExprInfo.NUMBER;
            }
            return left;
        }

        private ExprInfo parseBitXor() {
            ExprInfo left = parseBitAnd();
            while (matchOp("^", "xor")) {
                parseBitAnd();
                left = ExprInfo.NUMBER;
            }
            return left;
        }

        private ExprInfo parseBitAnd() {
            ExprInfo left = parseEquality();
            while (matchOp("&", "band")) {
                parseEquality();
                left = ExprInfo.NUMBER;
            }
            return left;
        }

        private ExprInfo parseEquality() {
            ExprInfo left = parseRelational();
            while (matchOp("==", "!=", "eq", "neq")) {
                parseRelational();
                left = ExprInfo.BOOLEAN;
            }
            return left;
        }

        private ExprInfo parseRelational() {
            ExprInfo left = parseShift();
            while (true) {
                if (matchOp("<", "<=", ">", ">=", "lt", "lte", "gt", "gte", "in")) {
                    parseShift();
                    left = ExprInfo.BOOLEAN;
                } else if (peek().kind == TokKind.IDENT && "not".equals(peek().text)
                        && peek(1).kind == TokKind.IDENT && "in".equals(peek(1).text)) {
                    next();
                    next();
                    parseShift();
                    left = ExprInfo.BOOLEAN;
                } else if (peek().kind == TokKind.IDENT && "instanceof".equals(peek().text)) {
                    next();
                    parseTypeName();
                    left = ExprInfo.BOOLEAN;
                } else {
                    break;
                }
            }
            return left;
        }

        private void parseTypeName() {
            if (peek().kind != TokKind.IDENT) {
                valid = false;
                renameSafe = false;
                return;
            }
            next();
            while (match(TokKind.DOT)) {
                if (peek().kind != TokKind.IDENT) {
                    valid = false;
                    renameSafe = false;
                    return;
                }
                next();
            }
        }

        private ExprInfo parseShift() {
            ExprInfo left = parseAdditive();
            while (matchOp("<<", ">>", ">>>", "shl", "shr", "ushr")) {
                parseAdditive();
                left = ExprInfo.NUMBER;
            }
            return left;
        }

        private ExprInfo parseAdditive() {
            ExprInfo left = parseMultiplicative();
            while (true) {
                if (matchOp("+")) {
                    ExprInfo right = parseMultiplicative();
                    if (left.kind == ExprKind.STRING || right.kind == ExprKind.STRING) {
                        left = ExprInfo.STRING;
                    } else if (left.kind == ExprKind.NUMBER && right.kind == ExprKind.NUMBER) {
                        left = ExprInfo.NUMBER;
                    } else {
                        left = ExprInfo.UNKNOWN;
                    }
                } else if (matchOp("-")) {
                    parseMultiplicative();
                    left = ExprInfo.NUMBER;
                } else {
                    break;
                }
            }
            return left;
        }

        private ExprInfo parseMultiplicative() {
            ExprInfo left = parseUnary();
            while (matchOp("*", "/", "%")) {
                parseUnary();
                left = ExprInfo.NUMBER;
            }
            return left;
        }

        private ExprInfo parseUnary() {
            if (matchOp("!", "not")) {
                parseUnary();
                return ExprInfo.BOOLEAN;
            }
            if (matchOp("+", "-", "~")) {
                parseUnary();
                return ExprInfo.NUMBER;
            }
            return parsePostfix();
        }

        private ExprInfo parsePostfix() {
            ExprInfo base = parsePrimary();
            while (true) {
                if (match(TokKind.DOT)) {
                    // OGNL projection/selection: .{...}, .?{...}, .^{...}, .${...}
                    if (peek().kind == TokKind.LBRACE || peek().kind == TokKind.QUESTION
                            || (peek().kind == TokKind.OP && "^".equals(peek().text))) {
                        renameSafe = false;
                        skipProjection();
                        base = ExprInfo.UNKNOWN;
                        continue;
                    }
                    if (peek().kind != TokKind.IDENT) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    Token seg = next();
                    boolean isCall = false;
                    int argCount = -1;
                    if (match(TokKind.LPAREN)) {
                        isCall = true;
                        argCount = parseArgList();
                    }
                    if (base.kind == ExprKind.PATH && base.path != null) {
                        boolean encoded = decoded.hasEncodedChar(seg.decStart, seg.decEnd);
                        if (encoded) renameSafe = false;
                        base.path.segments.add(new Segment(seg.text,
                                decoded.rawStart(seg.decStart), decoded.rawEnd(seg.decEnd), isCall, argCount, encoded));
                    } else {
                        base = ExprInfo.UNKNOWN;
                    }
                } else if (match(TokKind.LBRACKET)) {
                    int openDec = tokens.get(pos - 1).decStart;
                    if (peek().kind == TokKind.RBRACKET) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    int indexStartPos = pos;
                    parseExpression();
                    int commaOrClosePos = pos;
                    if (!match(TokKind.RBRACKET)) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    boolean indexNumeric = commaOrClosePos == indexStartPos + 1
                            && tokens.get(indexStartPos).kind == TokKind.NUMBER;
                    boolean indexString = commaOrClosePos == indexStartPos + 1
                            && tokens.get(indexStartPos).kind == TokKind.STRING;
                    int closeDec = tokens.get(pos - 1).decEnd;
                    if (base.kind == ExprKind.PATH && base.path != null) {
                        boolean encoded = decoded.hasEncodedChar(openDec, closeDec);
                        base.path.segments.add(Segment.index(
                                decoded.rawStart(openDec), decoded.rawEnd(closeDec),
                                indexNumeric, indexString, encoded));
                    } else {
                        base = new ExprInfo(ExprKind.INDEX, null, base);
                    }
                } else {
                    break;
                }
            }
            return base;
        }

        private void skipProjection() {
            if (peek().kind != TokKind.LBRACE) next();
            if (!match(TokKind.LBRACE)) {
                valid = false;
                return;
            }
            int depth = 1;
            while (depth > 0 && peek().kind != TokKind.EOF) {
                Token t = next();
                if (t.kind == TokKind.LBRACE) depth++;
                else if (t.kind == TokKind.RBRACE) depth--;
                else if (t.kind == TokKind.INVALID) {
                    valid = false;
                    return;
                }
            }
            if (depth != 0) valid = false;
        }

        private int parseArgList() {
            if (match(TokKind.RPAREN)) return 0;
            int count = 1;
            parseExpression();
            while (match(TokKind.COMMA)) {
                count++;
                parseExpression();
            }
            if (!match(TokKind.RPAREN)) {
                valid = false;
                renameSafe = false;
                return -1;
            }
            return count;
        }

        private ExprInfo parsePrimary() {
            Token t = peek();
            switch (t.kind) {
                case NUMBER:
                    next();
                    return ExprInfo.NUMBER;
                case STRING:
                    next();
                    return ExprInfo.STRING;
                case LPAREN: {
                    next();
                    ExprInfo inner = parseExpression();
                    if (!match(TokKind.RPAREN)) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    return inner;
                }
                case LBRACE: {
                    // OGNL list literal: {'a', 'b'}
                    next();
                    if (!match(TokKind.RBRACE)) {
                        parseExpression();
                        while (match(TokKind.COMMA)) {
                            parseExpression();
                        }
                        if (!match(TokKind.RBRACE)) {
                            valid = false;
                            renameSafe = false;
                        }
                    }
                    return ExprInfo.UNKNOWN;
                }
                case HASH: {
                    // OGNL map literal #{ 'k' : v } or context variable #root / #this / #other
                    next();
                    if (match(TokKind.LBRACE)) {
                        renameSafe = false;
                        if (!match(TokKind.RBRACE)) {
                            parseMapEntry();
                            while (match(TokKind.COMMA)) {
                                parseMapEntry();
                            }
                            if (!match(TokKind.RBRACE)) valid = false;
                        }
                        return ExprInfo.UNKNOWN;
                    }
                    if (peek().kind == TokKind.IDENT) {
                        Token ctxVar = next();
                        if (("root".equals(ctxVar.text) || "this".equals(ctxVar.text))
                                && peek().kind == TokKind.DOT && peek(1).kind == TokKind.IDENT) {
                            Token member = peek(1);
                            boolean isCall = peek(2).kind == TokKind.LPAREN;
                            if (!isCall
                                    && !OGNL_MAP_PROPERTIES.contains(member.text)
                                    && !KEYWORDS.contains(member.text)
                                    && !LITERALS.contains(member.text)) {
                                next(); // consume DOT
                                next(); // consume member IDENT
                                boolean encoded = decoded.hasEncodedChar(member.decStart, member.decEnd);
                                if (encoded) renameSafe = false;
                                List<Segment> segs = new ArrayList<>();
                                segs.add(new Segment(member.text,
                                        decoded.rawStart(member.decStart), decoded.rawEnd(member.decEnd),
                                        false, -1, encoded));
                                PathRef ref = new PathRef(segs);
                                paths.add(ref);
                                return new ExprInfo(ExprKind.PATH, ref, null);
                            }
                        }
                        // Bare #root / #this, #root['k'], #root.containsKey(...), #root.size, or #otherVar:
                        // fail closed for rename and Add @Param without false-positive warnings.
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    renameSafe = false;
                    valid = false;
                    return ExprInfo.UNKNOWN;
                }
                case AT: {
                    // Static class / method / field reference: @pkg.Cls@member(...)
                    next();
                    parseTypeName();
                    if (!match(TokKind.AT)) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    if (peek().kind != TokKind.IDENT) {
                        valid = false;
                        renameSafe = false;
                        return ExprInfo.UNKNOWN;
                    }
                    next();
                    if (match(TokKind.LPAREN)) {
                        parseArgList();
                    }
                    return ExprInfo.UNKNOWN;
                }
                case IDENT: {
                    String name = t.text;
                    if ("null".equals(name)) {
                        next();
                        return ExprInfo.NULL;
                    }
                    if ("true".equals(name) || "false".equals(name)) {
                        next();
                        return ExprInfo.BOOLEAN;
                    }
                    if ("new".equals(name)) {
                        next();
                        renameSafe = false;
                        parseTypeName();
                        if (match(TokKind.LPAREN)) {
                            parseArgList();
                        } else if (match(TokKind.LBRACKET)) {
                            if (peek().kind != TokKind.RBRACKET) parseExpression();
                            if (!match(TokKind.RBRACKET)) valid = false;
                        }
                        return ExprInfo.UNKNOWN;
                    }
                    if (KEYWORDS.contains(name)) {
                        valid = false;
                        renameSafe = false;
                        next();
                        return ExprInfo.UNKNOWN;
                    }
                    next();
                    boolean isCall = false;
                    if (match(TokKind.LPAREN)) {
                        // Standalone call on root object (e.g. getName()), not a variable root.
                        isCall = true;
                        renameSafe = false;
                        parseArgList();
                        return ExprInfo.UNKNOWN;
                    }
                    boolean encoded = decoded.hasEncodedChar(t.decStart, t.decEnd);
                    if (encoded) renameSafe = false;
                    List<Segment> segs = new ArrayList<>();
                    segs.add(new Segment(name, decoded.rawStart(t.decStart), decoded.rawEnd(t.decEnd), isCall, -1, encoded));
                    PathRef ref = new PathRef(segs);
                    paths.add(ref);
                    return new ExprInfo(ExprKind.PATH, ref, null);
                }
                default:
                    valid = false;
                    renameSafe = false;
                    if (t.kind != TokKind.EOF) next();
                    return ExprInfo.UNKNOWN;
            }
        }

        private void parseMapEntry() {
            parseExpression();
            if (!match(TokKind.COLON)) {
                valid = false;
                return;
            }
            parseExpression();
        }
    }
}
