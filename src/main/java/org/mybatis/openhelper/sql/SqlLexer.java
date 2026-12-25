package org.mybatis.openhelper.sql;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Independent, zero-dependency SQL lexer supporting MyBatis {@code #{...}} / {@code ${...}}
 * placeholders, quoted identifiers ({@code `}, {@code "}, {@code []}), strings, numbers,
 * comments, and operators.
 */
public final class SqlLexer {
    public enum Kind {
        WORD,
        QUOTED_IDENT,
        STRING,
        NUMBER,
        PLACEHOLDER_HASH,
        PLACEHOLDER_DOLLAR,
        PUNCT,
        OPERATOR,
        LINE_COMMENT,
        BLOCK_COMMENT
    }

    public static final class Token {
        public final Kind kind;
        public final String text;
        public final String unquoted;
        public final int start;
        public final int end;

        public Token(@NotNull Kind kind, @NotNull String text, @NotNull String unquoted, int start, int end) {
            this.kind = kind;
            this.text = text;
            this.unquoted = unquoted;
            this.start = start;
            this.end = end;
        }

        public boolean isKeyword(@NotNull String kw) {
            return kind == Kind.WORD && text.equalsIgnoreCase(kw);
        }

        public boolean isIdent() {
            return kind == Kind.WORD || kind == Kind.QUOTED_IDENT;
        }

        public boolean isPunct(@NotNull String p) {
            return kind == Kind.PUNCT && text.equals(p);
        }

        public boolean isOperator(@NotNull String op) {
            return kind == Kind.OPERATOR && text.equals(op);
        }

        public String upper() {
            return text.toUpperCase(Locale.ROOT);
        }
    }

    public static final class LexResult {
        public final List<Token> allTokens;
        public final List<Token> significantTokens;
        public final boolean hasUnclosedLiteralOrComment;

        public LexResult(@NotNull List<Token> allTokens, @NotNull List<Token> significantTokens,
                         boolean hasUnclosedLiteralOrComment) {
            this.allTokens = allTokens;
            this.significantTokens = significantTokens;
            this.hasUnclosedLiteralOrComment = hasUnclosedLiteralOrComment;
        }
    }

    private SqlLexer() {}

    @NotNull
    public static LexResult lex(@NotNull String sql) {
        List<Token> all = new ArrayList<>();
        List<Token> sig = new ArrayList<>();
        boolean unclosed = false;
        int n = sql.length();
        int i = 0;

        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Line comment: -- ...
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < n && sql.charAt(i) != '\n') i++;
                String t = sql.substring(start, i);
                all.add(new Token(Kind.LINE_COMMENT, t, t, start, i));
                continue;
            }
            // Block comment: /* ... */
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                boolean closed = false;
                while (i + 1 < n) {
                    if (sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        i += 2;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    i = n;
                    unclosed = true;
                }
                String t = sql.substring(start, i);
                all.add(new Token(Kind.BLOCK_COMMENT, t, t, start, i));
                continue;
            }
            // MyBatis placeholders: #{...} and ${...}
            if ((c == '#' || c == '$') && i + 1 < n && sql.charAt(i + 1) == '{') {
                int start = i;
                boolean isDollar = c == '$';
                i += 2;
                int depth = 1;
                boolean inStr = false;
                char quote = 0;
                while (i < n && depth > 0) {
                    char ch = sql.charAt(i);
                    if (inStr) {
                        if (ch == '\\' && i + 1 < n) {
                            i += 2;
                            continue;
                        }
                        if (ch == quote) inStr = false;
                    } else if (ch == '\'' || ch == '"') {
                        inStr = true;
                        quote = ch;
                    } else if (ch == '{') {
                        depth++;
                    } else if (ch == '}') {
                        depth--;
                    }
                    i++;
                }
                if (depth != 0 || inStr) {
                    unclosed = true;
                }
                String raw = sql.substring(start, i);
                String inner = raw.length() >= 3 && raw.endsWith("}")
                        ? raw.substring(2, raw.length() - 1).trim()
                        : raw.substring(2).trim();
                Token tok = new Token(isDollar ? Kind.PLACEHOLDER_DOLLAR : Kind.PLACEHOLDER_HASH,
                        raw, inner, start, i);
                all.add(tok);
                sig.add(tok);
                continue;
            }
            // Single-quoted string literal
            if (c == '\'') {
                int start = i++;
                StringBuilder val = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (ch == '\'' && i + 1 < n && sql.charAt(i + 1) == '\'') {
                        val.append('\'');
                        i += 2;
                    } else if (ch == '\\' && i + 1 < n) {
                        val.append(sql.charAt(i + 1));
                        i += 2;
                    } else if (ch == '\'') {
                        i++;
                        closed = true;
                        break;
                    } else {
                        val.append(ch);
                        i++;
                    }
                }
                if (!closed) unclosed = true;
                Token tok = new Token(Kind.STRING, sql.substring(start, i), val.toString(), start, i);
                all.add(tok);
                sig.add(tok);
                continue;
            }
            // Quoted identifier: `...`, "...", [...]
            if (c == '`' || c == '"' || c == '[') {
                char close = c == '[' ? ']' : c;
                int start = i++;
                boolean closed = false;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (ch == close) {
                        i++;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) unclosed = true;
                String raw = sql.substring(start, i);
                String unquoted = closed ? raw.substring(1, raw.length() - 1) : raw.substring(1);
                Token tok = new Token(Kind.QUOTED_IDENT, raw, unquoted, start, i);
                all.add(tok);
                sig.add(tok);
                continue;
            }
            // Identifier or keyword
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }
                String word = sql.substring(start, i);
                Token tok = new Token(Kind.WORD, word, word, start, i);
                all.add(tok);
                sig.add(tok);
                continue;
            }
            // Number literal
            if (Character.isDigit(c)) {
                int start = i++;
                while (i < n && (Character.isDigit(sql.charAt(i)) || sql.charAt(i) == '.')) {
                    i++;
                }
                String num = sql.substring(start, i);
                Token tok = new Token(Kind.NUMBER, num, num, start, i);
                all.add(tok);
                sig.add(tok);
                continue;
            }
            // Multi-char operators
            if (i + 1 < n) {
                char next = sql.charAt(i + 1);
                if ((c == '<' && (next == '=' || next == '>'))
                        || (c == '>' && next == '=')
                        || (c == '!' && next == '=')
                        || (c == '|' && next == '|')
                        || (c == ':' && next == ':')) {
                    String op = sql.substring(i, i + 2);
                    Token tok = new Token(Kind.OPERATOR, op, op, i, i + 2);
                    all.add(tok);
                    sig.add(tok);
                    i += 2;
                    continue;
                }
            }
            // Punctuation vs single-char operator
            if (c == '(' || c == ')' || c == ',' || c == '.' || c == ';') {
                String p = String.valueOf(c);
                Token tok = new Token(Kind.PUNCT, p, p, i, i + 1);
                all.add(tok);
                sig.add(tok);
                i++;
                continue;
            }
            String op = String.valueOf(c);
            Token tok = new Token(Kind.OPERATOR, op, op, i, i + 1);
            all.add(tok);
            sig.add(tok);
            i++;
        }

        return new LexResult(all, sig, unclosed);
    }
}
