package org.mybatis.openhelper.navigation;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.sql.SqlLexer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Conservative, semantic-preserving COUNT SQL builder for MyBatis pagination.
 * <p>
 * Rules:
 * <ul>
 *   <li>Direct {@code SELECT COUNT(1) FROM ...} rewrite is used ONLY for simple, static top-level
 *       {@code SELECT} statements (optionally prefixed by a cleanly parsed {@code WITH} CTE) that contain
 *       no {@code DISTINCT}/{@code GROUP BY}/{@code HAVING}/{@code UNION}/{@code INTERSECT}/{@code EXCEPT}/
 *       {@code MINUS}/aggregates/window functions/subqueries/placeholders in the {@code SELECT} list,
 *       no {@code ${...}} raw interpolation, no dynamic XML tags, no locking/output clauses, and whose
 *       trailing top-level {@code ORDER BY} (if any) can be safely stripped.</li>
 *   <li>Any complex or uncertain construct falls back to a semantic-preserving wrapped count query
 *       {@code SELECT COUNT(1) FROM (...) tmp_count_} (keeping any valid leading {@code WITH} CTE outside
 *       the derived table).</li>
 *   <li>Top-level trailing {@code ORDER BY} is stripped ONLY when it has no placeholders ({@code #{...}} /
 *       {@code ${...}}), no subsequent clauses ({@code LIMIT}/{@code OFFSET}/{@code FETCH}/{@code FOR}/
 *       {@code UNION}/etc.), and lies outside subqueries and dynamic XML tags.</li>
 * </ul>
 */
public final class CountSqlBuilder {
    public enum Strategy {
        DIRECT_COUNT,
        WRAPPED_COUNT
    }

    public static final class CountResult {
        public final String sql;
        public final Strategy strategy;
        public final boolean strippedOrderBy;
        public final boolean complexQuery;
        public final List<String> notes;

        CountResult(@NotNull String sql,
                    @NotNull Strategy strategy,
                    boolean strippedOrderBy,
                    boolean complexQuery,
                    @NotNull List<String> notes) {
            this.sql = sql;
            this.strategy = strategy;
            this.strippedOrderBy = strippedOrderBy;
            this.complexQuery = complexQuery;
            this.notes = Collections.unmodifiableList(notes);
        }
    }

    private static final Set<String> SET_OP_KEYWORDS = Set.of(
            "UNION", "INTERSECT", "EXCEPT", "MINUS"
    );

    private static final Set<String> ORDER_BLOCKING_FOLLOWERS = Set.of(
            "UNION", "INTERSECT", "EXCEPT", "MINUS",
            "LIMIT", "OFFSET", "FETCH", "FOR", "LOCK", "INTO", "OPTION", "WINDOW"
    );

    private static final Set<String> SELECT_MODIFIER_FORCES_WRAP = Set.of(
            "DISTINCT", "DISTINCTROW", "TOP"
    );

    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "COUNT", "SUM", "AVG", "MIN", "MAX",
            "GROUP_CONCAT", "STRING_AGG", "ARRAY_AGG", "JSON_AGG", "JSONB_AGG",
            "JSON_ARRAYAGG", "JSON_OBJECTAGG", "JSONB_OBJECT_AGG",
            "LISTAGG", "XMLAGG", "BIT_AND", "BIT_OR", "BIT_XOR",
            "STD", "STDDEV", "STDDEV_POP", "STDDEV_SAMP", "VARIANCE", "VAR_POP", "VAR_SAMP",
            "BOOL_AND", "BOOL_OR", "EVERY", "ANY_VALUE", "MEDIAN", "PERCENTILE_CONT", "PERCENTILE_DISC"
    );

    private static final Set<String> NON_SELECT_STARTERS = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "CALL", "EXEC", "EXECUTE",
            "CREATE", "ALTER", "DROP", "TRUNCATE", "SHOW", "DESCRIBE", "EXPLAIN"
    );

    private static final Set<String> CLAUSE_DISQUALIFYING_PREV_KEYWORDS = Set.of(
            "SELECT", "AS", "WHERE", "AND", "OR", "SET", "BY", "ON", "HAVING", "WHEN", "THEN", "ELSE", "CASE", "NOT"
    );

    private static final Set<String> CLAUSE_DISQUALIFYING_NEXT_KEYWORDS = Set.of(
            "FROM", "AS", "WHERE", "AND", "OR", "IS", "IN", "LIKE", "BETWEEN", "THEN", "ELSE", "END"
    );

    static final class WithSplit {
        final String ctePrefix;
        final String mainBody;

        WithSplit(@NotNull String ctePrefix, @NotNull String mainBody) {
            this.ctePrefix = ctePrefix;
            this.mainBody = mainBody;
        }
    }

    private CountSqlBuilder() {}

    @NotNull
    public static CountResult build(@NotNull String rawInnerBody) {
        String trimmed = stripTrailingSemicolon(rawInnerBody);
        if (trimmed.isEmpty()) {
            return wrap(trimmed, false, true, List.of("Empty SQL body wrapped conservatively."));
        }

        if (containsMultipleTopLevelStatements(trimmed)) {
            return wrap(trimmed, false, true,
                    List.of("Multiple top-level SQL statements detected; wrapped verbatim without modification."));
        }

        // 1. Dynamic XML tags or CDATA -> always wrap conservatively; hoist static WITH prefix and strip safe static trailing ORDER BY.
        if (containsXmlMarkup(trimmed)) {
            List<String> notes = new ArrayList<>();
            notes.add("Dynamic XML/CDATA detected; using wrapped COUNT(1) subquery to preserve semantics.");
            WithSplit xmlWith = splitLeadingWithCte(trimmed);
            String ctePrefix = xmlWith != null ? xmlWith.ctePrefix : null;
            String body = xmlWith != null ? xmlWith.mainBody : trimmed;
            if (ctePrefix != null) {
                notes.add("Kept leading WITH CTE outside COUNT(1) derived table.");
            }
            String candidate = stripTrailingOrderByAfterDynamicXml(body);
            boolean stripped = !candidate.equals(body);
            return wrapWithOptionalCte(ctePrefix, candidate, stripped, true, notes);
        }

        // Lex entity-decoded, 1-to-1 offset-preserving SQL so &lt;/&gt;/&apos;/&quot;/&#39; are tokenized accurately.
        SqlLexer.LexResult fullLex = SqlLexer.lex(stripXmlTagsPreservingSpaces(trimmed));
        if (fullLex.hasUnclosedLiteralOrComment || fullLex.significantTokens.isEmpty()) {
            return wrap(trimmed, false, true,
                    List.of("Unclosed literal/comment or unreadable SQL; wrapped verbatim without modification."));
        }

        // Check for any ${...} raw interpolation anywhere in the SQL (e.g. ${ew.customSqlSegment} may inject GROUP BY/ORDER BY).
        boolean hasDollarAnywhere = false;
        for (SqlLexer.Token tok : fullLex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                hasDollarAnywhere = true;
                break;
            }
        }

        // 2. Separate optional leading WITH [RECURSIVE] CTE prefix so CTE stays outside COUNT(1) FROM (...).
        String ctePrefix = null;
        String mainSql = trimmed;
        List<String> notes = new ArrayList<>();
        if (fullLex.significantTokens.get(0).isKeyword("WITH")) {
            WithSplit split = splitLeadingWithCte(trimmed);
            if (split != null) {
                ctePrefix = split.ctePrefix;
                mainSql = split.mainBody;
            } else {
                notes.add("Complex or unparsed WITH clause; wrapped verbatim to preserve semantics.");
                return wrap(trimmed, false, true, notes);
            }
        }

        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(mainSql));
        if (lex.hasUnclosedLiteralOrComment || lex.significantTokens.isEmpty()) {
            return wrapWithOptionalCte(ctePrefix, mainSql, false, true,
                    List.of("Unable to parse main SELECT cleanly; wrapped conservatively."));
        }

        List<SqlLexer.Token> tokens = lex.significantTokens;
        if (!tokens.get(0).isKeyword("SELECT")) {
            // Parenthesized set query like "(SELECT ...) UNION (SELECT ...)" or non-SELECT
            OrderByStripResult stripRes = stripTrailingTopLevelOrderByInternal(mainSql, tokens, hasDollarAnywhere);
            notes.add("Non-simple or parenthesized SELECT query; using wrapped COUNT(1) subquery.");
            return wrapWithOptionalCte(ctePrefix, stripRes.sql, stripRes.stripped, true, notes);
        }

        // Attempt safe trailing top-level ORDER BY strip first.
        OrderByStripResult orderStrip = stripTrailingTopLevelOrderByInternal(mainSql, tokens, hasDollarAnywhere);
        String bodyForCount = orderStrip.sql;
        boolean strippedOrderBy = orderStrip.stripped;

        SqlLexer.LexResult bodyLex = strippedOrderBy ? SqlLexer.lex(stripXmlTagsPreservingSpaces(bodyForCount)) : lex;
        List<SqlLexer.Token> bodyTokens = bodyLex.significantTokens;

        // Analyze top-level structure of bodyTokens.
        String wrapReason = findDirectCountBlocker(bodyTokens, hasDollarAnywhere, orderStrip.keptOrderBy);
        if (wrapReason != null) {
            notes.add(wrapReason);
            if (ctePrefix != null) {
                notes.add("Kept leading WITH CTE outside COUNT(1) derived table.");
            }
            return wrapWithOptionalCte(ctePrefix, bodyForCount, strippedOrderBy, true, notes);
        }

        // Safe for direct SELECT COUNT(1) FROM ... rewrite!
        int fromIdx = findTopLevelFromIndex(bodyTokens);
        if (fromIdx <= 0) {
            notes.add("No top-level FROM clause found; wrapped conservatively.");
            return wrapWithOptionalCte(ctePrefix, bodyForCount, strippedOrderBy, true, notes);
        }

        String fromOnwards = bodyForCount.substring(bodyTokens.get(fromIdx).start);
        String directCount = "SELECT COUNT(1) " + fromOnwards;
        if (ctePrefix != null) {
            directCount = ctePrefix + "\n" + directCount;
        }
        return new CountResult(directCount, Strategy.DIRECT_COUNT, strippedOrderBy, ctePrefix != null, notes);
    }

    /**
     * Checks whether top-level SQL contains existing pagination clauses ({@code LIMIT},
     * {@code OFFSET}, {@code FETCH FIRST|NEXT}, {@code SELECT TOP}, or {@code ROWNUM})
     * while ignoring clauses nested inside subqueries, quoted identifiers, string literals, or comments.
     */
    public static boolean containsTopLevelPagination(@NotNull String rawInnerBody) {
        String withoutXmlTags = stripXmlTagsPreservingSpaces(rawInnerBody);
        SqlLexer.LexResult lex = SqlLexer.lex(withoutXmlTags);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token tok = tokens.get(i);
            if (tok.isPunct("(")) {
                depth++;
                continue;
            }
            if (tok.isPunct(")")) {
                if (depth > 0) depth--;
                continue;
            }
            // Skip qualified column names like u.limit, u.offset, or alias.rownum
            boolean precededByDot = i > 0 && tokens.get(i - 1).isPunct(".");
            if (precededByDot) continue;

            if (tok.isKeyword("ROWNUM")) {
                // Oracle ROWNUM pagination may appear inside a wrapping derived table (depth 0 or 1).
                return true;
            }
            if (depth == 0) {
                if ((tok.isKeyword("LIMIT") || tok.isKeyword("OFFSET"))
                        && looksLikePaginationClauseKeyword(tokens, i)) {
                    return true;
                }
                if (tok.isKeyword("FETCH") && i + 1 < tokens.size()
                        && (tokens.get(i + 1).isKeyword("FIRST") || tokens.get(i + 1).isKeyword("NEXT"))) {
                    return true;
                }
                if (tok.isKeyword("SELECT")) {
                    int next = i + 1;
                    while (next < tokens.size() && (tokens.get(next).isKeyword("DISTINCT")
                            || tokens.get(next).isKeyword("ALL"))) {
                        next++;
                    }
                    if (next < tokens.size() && tokens.get(next).isKeyword("TOP")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean looksLikePaginationClauseKeyword(@NotNull List<SqlLexer.Token> tokens, int idx) {
        if (idx > 0) {
            SqlLexer.Token prev = tokens.get(idx - 1);
            if (prev.isPunct(",") || prev.isPunct("(") || prev.kind == SqlLexer.Kind.OPERATOR) {
                return false;
            }
            if (prev.kind == SqlLexer.Kind.WORD && CLAUSE_DISQUALIFYING_PREV_KEYWORDS.contains(prev.upper())) {
                return false;
            }
        }
        if (idx + 1 >= tokens.size()) {
            return false;
        }
        SqlLexer.Token next = tokens.get(idx + 1);
        if (next.isPunct(",") || next.isPunct(")") || next.isPunct(";") || next.kind == SqlLexer.Kind.OPERATOR) {
            return false;
        }
        if (next.kind == SqlLexer.Kind.WORD && CLAUSE_DISQUALIFYING_NEXT_KEYWORDS.contains(next.upper())) {
            return false;
        }
        return true;
    }

    public static boolean containsMultipleTopLevelStatements(@NotNull String rawInnerBody) {
        String withoutXmlTags = stripXmlTagsPreservingSpaces(rawInnerBody);
        SqlLexer.LexResult lex = SqlLexer.lex(withoutXmlTags);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token tok = tokens.get(i);
            if (tok.isPunct("(")) depth++;
            else if (tok.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && tok.isPunct(";")) {
                for (int j = i + 1; j < tokens.size(); j++) {
                    if (!tokens.get(j).isPunct(";")) return true;
                }
            }
        }
        return false;
    }

    public static boolean hasUnclosedLexicalTokens(@NotNull String rawInnerBody) {
        String withoutXmlTags = stripXmlTagsPreservingSpaces(rawInnerBody);
        return SqlLexer.lex(withoutXmlTags).hasUnclosedLiteralOrComment;
    }

    /**
     * Checks whether the SQL contains a top-level {@code ORDER BY} clause (outside parentheses/subqueries).
     */
    public static boolean hasTopLevelOrderBy(@NotNull String rawInnerBody) {
        String withoutXmlTags = stripXmlTagsPreservingSpaces(rawInnerBody);
        SqlLexer.LexResult lex = SqlLexer.lex(withoutXmlTags);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i + 1 < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isKeyword("ORDER") && tokens.get(i + 1).isKeyword("BY")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether {@code rawSql} starts with a leading {@code WITH} clause.
     */
    static boolean startsWithLeadingWith(@NotNull String rawSql) {
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(rawSql));
        return !lex.hasUnclosedLiteralOrComment && !lex.significantTokens.isEmpty()
                && lex.significantTokens.get(0).isKeyword("WITH");
    }

    /**
     * Splits a leading {@code WITH [RECURSIVE] ...} CTE prefix from the main query body.
     * Supports dynamic XML tags inside CTE bodies as long as XML tag depth returns to 0 before the main
     * {@code SELECT} (outside CDATA and XML comments). Returns {@code null} if there is no leading {@code WITH}
     * or if the {@code WITH} clause cannot be split safely.
     */
    @Nullable
    static WithSplit splitLeadingWithCte(@NotNull String rawSql) {
        String trimmed = rawSql.trim();
        if (trimmed.isEmpty()) return null;
        String withoutXml = stripXmlTagsPreservingSpaces(trimmed);
        SqlLexer.LexResult lex = SqlLexer.lex(withoutXml);
        if (lex.hasUnclosedLiteralOrComment || lex.significantTokens.isEmpty()
                || !lex.significantTokens.get(0).isKeyword("WITH")) {
            return null;
        }
        int withOffsetInStripped = lex.significantTokens.get(0).start;
        // A conditional/dynamic XML tag around WITH must never be hoisted outside a count/page wrapper:
        // when the branch is omitted the CTE definition disappears while the main query still references it.
        if (!isAtTopLevelXmlOutsideCdataAndComment(trimmed, withOffsetInStripped)) {
            return null;
        }
        int mainStartInStripped = findMainSelectStartAfterWith(lex.significantTokens);
        if (mainStartInStripped <= 0 || mainStartInStripped >= trimmed.length()) {
            return null;
        }
        if (!isAtTopLevelXmlOutsideCdataAndComment(trimmed, mainStartInStripped)) {
            return null;
        }
        String ctePrefix = trimmed.substring(0, mainStartInStripped).trim();
        String mainBody = trimmed.substring(mainStartInStripped).trim();
        if (ctePrefix.isEmpty() || mainBody.isEmpty()) return null;
        return new WithSplit(ctePrefix, mainBody);
    }

    /**
     * Returns whether {@code rawSql} contains a top-level row-locking clause ({@code FOR UPDATE},
     * {@code FOR SHARE}, {@code FOR NO KEY UPDATE}, {@code FOR KEY SHARE}, or {@code LOCK IN SHARE MODE}),
     * even when enclosed inside dynamic XML tags or CDATA or followed by XML/SQL comments.
     */
    static boolean containsTopLevelLockingClause(@NotNull String rawSql) {
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(rawSql));
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && isLockingClauseStart(tokens, i)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the start character offset in {@code rawSql} of a static top-level trailing row-locking clause
     * ({@code FOR UPDATE ...}, {@code FOR SHARE ...}, {@code FOR NO KEY UPDATE ...},
     * {@code FOR KEY SHARE ...}, or {@code LOCK IN SHARE MODE}), including when followed by trailing
     * SQL or XML comments, or {@code -1} if absent or unsafe to split (e.g. inside dynamic XML or CDATA).
     */
    static int findTrailingLockingClauseOffset(@NotNull String rawSql) {
        String withoutXml = stripXmlTagsPreservingSpaces(rawSql);
        SqlLexer.LexResult lex = SqlLexer.lex(withoutXml);
        if (lex.hasUnclosedLiteralOrComment || lex.significantTokens.isEmpty()) return -1;
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        int lockIdx = -1;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")")) {
                depth--;
                if (depth < 0) return -1;
            } else if (depth == 0) {
                if (isLockingClauseStart(tokens, i)) {
                    lockIdx = i;
                } else if (lockIdx >= 0 && SET_OP_KEYWORDS.contains(t.upper())) {
                    lockIdx = -1;
                }
            }
        }
        if (depth != 0 || lockIdx < 0) return -1;
        int offset = tokens.get(lockIdx).start;
        if (!isAtTopLevelXmlOutsideCdataAndComment(rawSql, offset)) return -1;
        if (hasXmlElementTagOrCdataAfter(rawSql, offset)) return -1;
        return offset;
    }

    private static boolean isLockingClauseStart(@NotNull List<SqlLexer.Token> tokens, int i) {
        if (i > 0 && tokens.get(i - 1).isPunct(".")) return false;
        SqlLexer.Token t = tokens.get(i);
        if (t.isKeyword("FOR") && i + 1 < tokens.size()) {
            SqlLexer.Token next = tokens.get(i + 1);
            if (next.isKeyword("UPDATE") || next.isKeyword("SHARE")) return true;
            if (next.isKeyword("NO") && i + 2 < tokens.size() && tokens.get(i + 2).isKeyword("KEY")) return true;
            if (next.isKeyword("KEY") && i + 2 < tokens.size() && tokens.get(i + 2).isKeyword("SHARE")) return true;
        }
        if (t.isKeyword("LOCK") && i + 2 < tokens.size()
                && tokens.get(i + 1).isKeyword("IN")
                && tokens.get(i + 2).isKeyword("SHARE")) {
            return true;
        }
        return false;
    }

    /**
     * Checks for top-level SQL structures that cannot safely accept appended pagination clauses or
     * subquery wrapping (non-SELECT DML/stored-procedure calls, {@code SELECT ... INTO},
     * {@code FOR XML}/{@code FOR JSON}, SQL Server {@code OPTION (...)}, or stray top-level semicolons).
     */
    static boolean hasNonPaginatableTopLevelStructure(@NotNull String rawSql) {
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(rawSql));
        if (lex.hasUnclosedLiteralOrComment || lex.significantTokens.isEmpty()) return true;
        List<SqlLexer.Token> tokens = lex.significantTokens;
        SqlLexer.Token first = tokens.get(0);
        if (first.kind == SqlLexer.Kind.OPERATOR && "{".equals(first.text)) {
            return true;
        }
        if (first.kind == SqlLexer.Kind.WORD && NON_SELECT_STARTERS.contains(first.upper())) {
            return true;
        }
        // A leading WITH whose main statement is not a parseable SELECT (e.g. WITH ... UPDATE,
        // conditional <if>WITH ...</if>, unhoistable wrapper) must fail closed for pagination.
        if (first.isKeyword("WITH") && splitLeadingWithCte(rawSql) == null) {
            return true;
        }
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
                continue;
            }
            if (t.isPunct(")")) {
                if (depth == 0) return true;
                depth--;
                continue;
            }
            if (depth != 0) continue;
            if (t.isPunct(";")) return true;
            boolean precededByDot = i > 0 && tokens.get(i - 1).isPunct(".");
            if (precededByDot) continue;
            if (t.isKeyword("INTO")) return true;
            if (t.isKeyword("OPTION") && i + 1 < tokens.size() && tokens.get(i + 1).isPunct("(")) {
                return true;
            }
            if (t.isKeyword("FOR") && i + 1 < tokens.size()
                    && (tokens.get(i + 1).isKeyword("XML") || tokens.get(i + 1).isKeyword("JSON"))) {
                return true;
            }
        }
        return depth != 0;
    }

    /**
     * Returns whether a top-level set operation ({@code UNION}/{@code INTERSECT}/{@code EXCEPT}/{@code MINUS})
     * appears outside parentheses, strings, comments and XML tags, ignoring dotted identifiers.
     */
    static boolean containsTopLevelSetOperation(@NotNull String rawSql) {
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(rawSql));
        if (lex.hasUnclosedLiteralOrComment) return true;
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
                continue;
            }
            if (t.isPunct(")")) {
                if (depth > 0) depth--;
                continue;
            }
            if (depth != 0) continue;
            if (i > 0 && tokens.get(i - 1).isPunct(".")) continue;
            if (t.kind == SqlLexer.Kind.WORD && SET_OP_KEYWORDS.contains(t.upper())) return true;
        }
        return false;
    }

    /**
     * Raw {@code ${...}} interpolation can inject arbitrary trailing clauses (ORDER BY/LIMIT/locks/
     * semicolons) that pagination wrapping cannot verify; callers fail closed when present.
     */
    static boolean containsDollarInterpolation(@NotNull String rawSql) {
        return rawSql.contains("${");
    }

    /**
     * Collects root parameter names referenced inside {@code #{...}} / {@code ${...}} placeholders.
     */
    static void collectPlaceholderRoots(@NotNull String rawSql, @NotNull Set<String> out) {
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(rawSql));
        for (SqlLexer.Token tok : lex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_HASH || tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                String expr = tok.unquoted;
                int comma = expr.indexOf(',');
                if (comma >= 0) expr = expr.substring(0, comma).trim();
                int dot = expr.indexOf('.');
                int bracket = expr.indexOf('[');
                int cut = expr.length();
                if (dot >= 0 && dot < cut) cut = dot;
                if (bracket >= 0 && bracket < cut) cut = bracket;
                String root = expr.substring(0, cut).trim();
                if (!root.isEmpty()) out.add(root);
            }
        }
    }

    /**
     * Strips a single trailing top-level SQL semicolon even when followed by trailing SQL or XML comments,
     * while never altering XML entities ({@code &apos;}, {@code &quot;}, {@code &#39;}, etc.),
     * multiple statements, or semicolons inside dynamic XML tags.
     */
    @NotNull
    static String stripTrailingSemicolon(@NotNull String rawSql) {
        String trimmed = rawSql.trim();
        if (trimmed.isEmpty()) return trimmed;
        SqlLexer.LexResult lex = SqlLexer.lex(stripXmlTagsPreservingSpaces(trimmed));
        if (lex.hasUnclosedLiteralOrComment || lex.significantTokens.isEmpty()) {
            return trimmed;
        }
        List<SqlLexer.Token> tokens = lex.significantTokens;
        SqlLexer.Token last = tokens.get(tokens.size() - 1);
        if (!last.isPunct(";")) return trimmed;

        int depth = 0;
        for (int i = 0; i < tokens.size() - 1; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isPunct(";")) {
                // Earlier top-level semicolon (multiple statements or ';;') -> keep verbatim.
                return trimmed;
            }
        }
        if (depth != 0) return trimmed;
        if (!isAtTopLevelXmlOutsideTagAndComment(trimmed, last.start)) return trimmed;
        return (trimmed.substring(0, last.start) + trimmed.substring(last.end)).trim();
    }

    @Nullable
    private static String findDirectCountBlocker(@NotNull List<SqlLexer.Token> tokens,
                                                 boolean hasDollarAnywhere,
                                                 boolean keptOrderBy) {
        if (hasDollarAnywhere) {
            return "Raw ${...} interpolation present; wrapped COUNT(1) subquery preserves dynamic clauses.";
        }
        if (keptOrderBy) {
            return "Trailing ORDER BY retained (placeholder or non-strippable tail); wrapped COUNT(1) subquery avoids aggregate ORDER BY errors.";
        }

        int fromIdx = findTopLevelFromIndex(tokens);
        if (fromIdx <= 0) {
            return "No top-level FROM clause found; wrapped COUNT(1) subquery preserves row semantics.";
        }

        // Inspect SELECT projection list [1, fromIdx)
        int depth = 0;
        for (int i = 1; i < fromIdx; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
                if (i + 1 < fromIdx && (tokens.get(i + 1).isKeyword("SELECT") || tokens.get(i + 1).isKeyword("WITH"))) {
                    return "Subquery in SELECT projection list; wrapped COUNT(1) subquery preserves placeholders and cardinality checks.";
                }
                continue;
            }
            if (t.isPunct(")")) {
                if (depth == 0) {
                    return "Unbalanced closing parenthesis in SELECT projection list; wrapped conservatively.";
                }
                depth--;
                continue;
            }
            if (t.kind == SqlLexer.Kind.PLACEHOLDER_HASH || t.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                return "Placeholder in SELECT projection list; wrapped COUNT(1) subquery preserves parameter bindings.";
            }
            if (depth > 0 && t.isKeyword("SELECT")) {
                return "Nested subquery in SELECT projection list; wrapped COUNT(1) subquery preserves semantics.";
            }
            if (t.isKeyword("OVER")) {
                return "Window function (OVER) in SELECT list; wrapped COUNT(1) subquery preserves semantics.";
            }
            if (t.kind == SqlLexer.Kind.WORD
                    && AGGREGATE_FUNCTIONS.contains(t.upper())
                    && i + 1 < fromIdx
                    && tokens.get(i + 1).isPunct("(")) {
                return "Aggregate function " + t.upper() + "(...) in SELECT list; wrapped COUNT(1) subquery preserves 1-row aggregate semantics.";
            }
            if (depth == 0 && t.kind == SqlLexer.Kind.WORD && SELECT_MODIFIER_FORCES_WRAP.contains(t.upper())) {
                return "SELECT " + t.upper() + " modifier detected; wrapped COUNT(1) subquery preserves distinct/row semantics.";
            }
        }
        if (depth != 0) {
            return "Unbalanced parentheses in SELECT list; wrapped conservatively.";
        }

        // Inspect top-level clauses from FROM onwards [fromIdx, end)
        depth = 0;
        for (int i = fromIdx; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
                continue;
            }
            if (t.isPunct(")")) {
                if (depth == 0) {
                    return "Unbalanced closing parenthesis in SQL; wrapped conservatively.";
                }
                depth--;
                continue;
            }
            if (depth != 0) continue;

            if (t.kind == SqlLexer.Kind.WORD) {
                String up = t.upper();
                if (SET_OP_KEYWORDS.contains(up)) {
                    return "Top-level " + up + " set operation detected; wrapped COUNT(1) subquery preserves combined row count.";
                }
                if (up.equals("GROUP") && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("BY")) {
                    return "Top-level GROUP BY detected; wrapped COUNT(1) subquery counts groups instead of raw rows.";
                }
                if (up.equals("HAVING")) {
                    return "Top-level HAVING clause detected; wrapped COUNT(1) subquery preserves grouped/filtered count.";
                }
                if (up.equals("QUALIFY")) {
                    return "Top-level QUALIFY clause detected; wrapped COUNT(1) subquery preserves window filter.";
                }
                if (up.equals("WINDOW")) {
                    return "Top-level WINDOW clause detected; wrapped COUNT(1) subquery preserves semantics.";
                }
                if (up.equals("FOR") && i + 1 < tokens.size()
                        && (tokens.get(i + 1).isKeyword("UPDATE")
                        || tokens.get(i + 1).isKeyword("SHARE")
                        || tokens.get(i + 1).isKeyword("NO")
                        || tokens.get(i + 1).isKeyword("KEY"))) {
                    return "Row-locking FOR clause detected; wrapped conservatively.";
                }
                if (up.equals("LOCK") && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("IN")) {
                    return "LOCK IN SHARE MODE detected; wrapped conservatively.";
                }
                if (up.equals("INTO")) {
                    return "SELECT ... INTO clause detected; wrapped conservatively.";
                }
                if (up.equals("ORDER") && i + 1 < tokens.size()
                        && (tokens.get(i + 1).isKeyword("BY") || tokens.get(i + 1).isKeyword("SIBLINGS"))) {
                    return "Top-level ORDER clause retained; wrapped COUNT(1) subquery avoids aggregate ORDER BY errors.";
                }
                if (up.equals("CONNECT") && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("BY")) {
                    return "Hierarchical CONNECT BY clause detected; wrapped COUNT(1) subquery preserves semantics.";
                }
                if (up.equals("PIVOT") || up.equals("UNPIVOT")) {
                    return "PIVOT/UNPIVOT clause detected; wrapped COUNT(1) subquery preserves row semantics.";
                }
                if (up.equals("LIMIT") || up.equals("OFFSET") || up.equals("FETCH")) {
                    if (up.equals("FETCH") || looksLikePaginationClauseKeyword(tokens, i)) {
                        return "Top-level pagination clause detected; wrapped conservatively.";
                    }
                }
            }
        }
        if (depth != 0) {
            return "Unbalanced parentheses in SQL; wrapped conservatively.";
        }
        return null;
    }

    private static int findTopLevelFromIndex(@NotNull List<SqlLexer.Token> tokens) {
        int depth = 0;
        for (int i = 1; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isKeyword("FROM")) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Parses a leading {@code WITH [RECURSIVE] cte_name [(cols)] AS (...), ...} clause and returns
     * the character offset of the main {@code SELECT} (or {@code (} starting a parenthesized SELECT),
     * or {@code -1} if the WITH clause cannot be parsed unambiguously.
     */
    private static int findMainSelectStartAfterWith(@NotNull List<SqlLexer.Token> tokens) {
        int n = tokens.size();
        if (n < 6 || !tokens.get(0).isKeyword("WITH")) return -1;
        int i = 1;
        if (i < n && tokens.get(i).isKeyword("RECURSIVE")) i++;

        while (i < n) {
            // CTE name
            if (!tokens.get(i).isIdent()) return -1;
            i++;
            // Optional column list: (c1, c2)
            if (i < n && tokens.get(i).isPunct("(")) {
                i = skipBalancedParens(tokens, i);
                if (i < 0) return -1;
            }
            // AS
            if (i >= n || !tokens.get(i).isKeyword("AS")) return -1;
            i++;
            // Optional PostgreSQL 12+ MATERIALIZED / NOT MATERIALIZED
            if (i < n && tokens.get(i).isKeyword("NOT") && i + 1 < n && tokens.get(i + 1).isKeyword("MATERIALIZED")) {
                i += 2;
            } else if (i < n && tokens.get(i).isKeyword("MATERIALIZED")) {
                i++;
            }
            // CTE body: (...)
            if (i >= n || !tokens.get(i).isPunct("(")) return -1;
            i = skipBalancedParens(tokens, i);
            if (i < 0) return -1;

            // Optional Oracle/PG SEARCH or CYCLE clause -> fail closed
            if (i < n && tokens.get(i).isPunct(",")) {
                i++;
                continue;
            }
            if (i < n && (tokens.get(i).isKeyword("SELECT") || tokens.get(i).isPunct("("))) {
                return tokens.get(i).start;
            }
            return -1;
        }
        return -1;
    }

    private static int skipBalancedParens(@NotNull List<SqlLexer.Token> tokens, int openIdx) {
        if (openIdx >= tokens.size() || !tokens.get(openIdx).isPunct("(")) return -1;
        int depth = 0;
        for (int i = openIdx; i < tokens.size(); i++) {
            if (tokens.get(i).isPunct("(")) depth++;
            else if (tokens.get(i).isPunct(")")) {
                depth--;
                if (depth == 0) return i + 1;
            }
        }
        return -1;
    }

    private static final class OrderByStripResult {
        final String sql;
        final boolean stripped;
        final boolean keptOrderBy;

        OrderByStripResult(String sql, boolean stripped, boolean keptOrderBy) {
            this.sql = sql;
            this.stripped = stripped;
            this.keptOrderBy = keptOrderBy;
        }
    }

    @NotNull
    private static OrderByStripResult stripTrailingTopLevelOrderByInternal(@NotNull String sql,
                                                                           @NotNull List<SqlLexer.Token> tokens,
                                                                           boolean hasDollarAnywhere) {
        // Never rewrite malformed / unbalanced parenthesis SQL; downstream blocker wraps conservatively.
        int balance = 0;
        for (SqlLexer.Token t : tokens) {
            if (t.isPunct("(")) {
                balance++;
            } else if (t.isPunct(")")) {
                if (balance == 0) return new OrderByStripResult(sql, false, false);
                balance--;
            }
        }
        if (balance != 0) return new OrderByStripResult(sql, false, false);

        // Preserve ORDER BY when SELECT TOP is present (TOP row selection depends on ORDER BY).
        if (!tokens.isEmpty() && tokens.get(0).isKeyword("SELECT")) {
            int k = 1;
            while (k < tokens.size() && (tokens.get(k).isKeyword("DISTINCT") || tokens.get(k).isKeyword("ALL"))) k++;
            if (k < tokens.size() && tokens.get(k).isKeyword("TOP")) {
                return new OrderByStripResult(sql, false, true);
            }
        }

        int depth = 0;
        int lastOrderIdx = -1;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
            } else if (t.isPunct(")")) {
                if (depth > 0) depth--;
            } else if (depth == 0 && t.isKeyword("ORDER")
                    && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("BY")) {
                lastOrderIdx = i;
            } else if (depth == 0 && lastOrderIdx >= 0
                    && t.kind == SqlLexer.Kind.WORD
                    && ORDER_BLOCKING_FOLLOWERS.contains(t.upper())) {
                // ORDER BY is followed by UNION/LIMIT/OFFSET/FETCH/FOR UPDATE/etc. -> do not strip.
                lastOrderIdx = -1;
            }
        }
        if (lastOrderIdx <= 0) {
            return new OrderByStripResult(sql, false, false);
        }

        // Check whether ORDER BY tail contains any placeholder (#{...} or ${...}).
        for (int i = lastOrderIdx; i < tokens.size(); i++) {
            SqlLexer.Kind k = tokens.get(i).kind;
            if (k == SqlLexer.Kind.PLACEHOLDER_HASH || k == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                return new OrderByStripResult(sql, false, true);
            }
        }
        // If ${...} appeared directly before ORDER BY (e.g. `${ew.customSqlSegment} ORDER BY ...`), stay safe only
        // if ORDER BY itself is clearly separate; wait: if ${...} is present anywhere, stripping a static trailing
        // ORDER BY with no placeholders is still safe ONLY when the preceding token is not incomplete,
        // so conservatively keep ORDER BY when ${...} appears right before it.
        if (hasDollarAnywhere && lastOrderIdx > 0
                && tokens.get(lastOrderIdx - 1).kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
            return new OrderByStripResult(sql, false, true);
        }

        String stripped = sql.substring(0, tokens.get(lastOrderIdx).start).trim();
        if (stripped.isEmpty()) {
            return new OrderByStripResult(sql, false, true);
        }
        return new OrderByStripResult(stripped, true, false);
    }

    /**
     * For bodies with dynamic XML tags (e.g. {@code <where><if ...>...</where> ORDER BY id DESC}),
     * safely strips a trailing static top-level {@code ORDER BY ...} ONLY when it lies strictly after
     * the last XML tag at XML depth 0, has balanced parentheses throughout, no CDATA after/overlapping it,
     * no placeholders in the {@code ORDER BY} clause, and no following {@code LIMIT}/{@code FOR UPDATE}/etc.
     */
    @NotNull
    private static String stripTrailingOrderByAfterDynamicXml(@NotNull String xmlBody) {
        int lastCdataOpen = xmlBody.lastIndexOf("<![CDATA[");
        if (lastCdataOpen >= 0 && xmlBody.indexOf("]]>", lastCdataOpen + 9) < 0) {
            return xmlBody;
        }
        // Lex the full entity/tag-stripped SQL and find a trailing top-level ORDER BY at XML depth 0
        // with no XML element tags or CDATA following it (trailing XML comments are allowed).
        String strippedAll = stripXmlTagsPreservingSpaces(xmlBody);
        SqlLexer.LexResult fullLex = SqlLexer.lex(strippedAll);
        if (fullLex.hasUnclosedLiteralOrComment || fullLex.significantTokens.isEmpty()) {
            return xmlBody;
        }
        List<SqlLexer.Token> tokens = fullLex.significantTokens;
        int depth = 0;
        int lastOrderIdx = -1;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token tok = tokens.get(i);
            if (tok.isPunct("(")) {
                depth++;
            } else if (tok.isPunct(")")) {
                depth--;
                if (depth < 0) return xmlBody;
            } else if (depth == 0 && tok.isKeyword("ORDER")
                    && i + 1 < tokens.size() && tokens.get(i + 1).isKeyword("BY")) {
                lastOrderIdx = i;
            } else if (depth == 0 && lastOrderIdx >= 0
                    && tok.kind == SqlLexer.Kind.WORD
                    && ORDER_BLOCKING_FOLLOWERS.contains(tok.upper())) {
                lastOrderIdx = -1;
            }
        }
        if (depth != 0 || lastOrderIdx <= 0 || lastOrderIdx + 2 >= tokens.size()) {
            return xmlBody;
        }
        int orderOffset = tokens.get(lastOrderIdx).start;
        if (!isAtTopLevelXmlOutsideCdataAndComment(xmlBody, orderOffset)) {
            return xmlBody;
        }
        if (hasXmlElementTagOrCdataAfter(xmlBody, orderOffset)) {
            return xmlBody;
        }
        // Refuse stripping if ${...} appears anywhere before ORDER BY or any placeholder appears in ORDER BY
        for (int i = 0; i < lastOrderIdx; i++) {
            if (tokens.get(i).kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                return xmlBody;
            }
        }
        for (int i = lastOrderIdx; i < tokens.size(); i++) {
            SqlLexer.Kind k = tokens.get(i).kind;
            if (k == SqlLexer.Kind.PLACEHOLDER_HASH || k == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                return xmlBody;
            }
        }
        String stripped = xmlBody.substring(0, orderOffset).trim();
        return stripped.isEmpty() ? xmlBody : stripped;
    }

    private static boolean isAtTopLevelXmlOutsideCdataAndComment(@NotNull String xml, int targetOffset) {
        return checkXmlContextAt(xml, targetOffset, false);
    }

    private static boolean isAtTopLevelXmlOutsideTagAndComment(@NotNull String xml, int targetOffset) {
        return checkXmlContextAt(xml, targetOffset, true);
    }

    private static boolean checkXmlContextAt(@NotNull String xml, int targetOffset, boolean allowInsideCdata) {
        int n = Math.min(targetOffset, xml.length());
        int depth = 0;
        int i = 0;
        while (i < n) {
            if (xml.startsWith("<![CDATA[", i)) {
                int end = xml.indexOf("]]>", i + 9);
                if (end < 0 || end + 3 > targetOffset) {
                    return allowInsideCdata && depth == 0 && targetOffset >= i + 9 && (end < 0 || targetOffset <= end);
                }
                i = end + 3;
            } else if (xml.startsWith("<!--", i)) {
                int end = xml.indexOf("-->", i + 4);
                if (end < 0 || end + 3 > targetOffset) {
                    return false;
                }
                i = end + 3;
            } else if (xml.charAt(i) == '<') {
                int end = findXmlTagEnd(xml, i);
                if (end < 0 || end >= targetOffset) {
                    return false;
                }
                String tagContent = xml.substring(i + 1, end).trim();
                if (tagContent.startsWith("/")) {
                    depth--;
                    if (depth < 0) return false;
                } else if (!tagContent.startsWith("!") && !tagContent.startsWith("?") && !tagContent.endsWith("/")) {
                    depth++;
                }
                i = end + 1;
            } else {
                i++;
            }
        }
        return depth == 0;
    }

    private static boolean hasXmlElementTagOrCdataAfter(@NotNull String xml, int fromOffset) {
        int n = xml.length();
        int i = Math.max(0, fromOffset);
        while (i < n) {
            if (xml.startsWith("<!--", i)) {
                int end = xml.indexOf("-->", i + 4);
                if (end < 0) return true;
                i = end + 3;
            } else if (xml.charAt(i) == '<' || xml.startsWith("]]>", i)) {
                return true;
            } else {
                i++;
            }
        }
        return false;
    }

    private static int findXmlTagEnd(@NotNull String xml, int openIdx) {
        int n = xml.length();
        char quote = 0;
        for (int i = openIdx + 1; i < n; i++) {
            char c = xml.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsXmlMarkup(@NotNull String text) {
        return text.contains("<") || text.contains("]]>");
    }

    @NotNull
    private static String stripXmlTagsPreservingSpaces(@NotNull String xml) {
        StringBuilder sb = new StringBuilder(xml.length());
        int n = xml.length();
        int i = 0;
        while (i < n) {
            if (xml.startsWith("<![CDATA[", i)) {
                int end = xml.indexOf("]]>", i + 9);
                if (end < 0) {
                    appendSpaces(sb, 9);
                    sb.append(xml, i + 9, n);
                    break;
                }
                appendSpaces(sb, 9);
                sb.append(xml, i + 9, end);
                appendSpaces(sb, 3);
                i = end + 3;
            } else if (xml.startsWith("<!--", i)) {
                int end = xml.indexOf("-->", i + 4);
                if (end < 0) {
                    appendSpaces(sb, n - i);
                    break;
                }
                appendSpaces(sb, (end + 3) - i);
                i = end + 3;
            } else if (xml.charAt(i) == '<') {
                int end = findXmlTagEnd(xml, i);
                if (end < 0) {
                    sb.append(xml.charAt(i++));
                } else {
                    appendSpaces(sb, (end + 1) - i);
                    i = end + 1;
                }
            } else if (xml.charAt(i) == '&') {
                // Replace standard & numeric XML entities with same-length SQL-safe equivalents so offsets remain exact
                // and entity semicolons (&lt;, &gt;, &amp;, &quot;, &apos;, &#39;, &#x27;) are never mistaken for SQL ';'.
                if (xml.startsWith("&lt;", i)) {
                    sb.append(" <  ");
                    i += 4;
                } else if (xml.startsWith("&gt;", i)) {
                    sb.append(" >  ");
                    i += 4;
                } else if (xml.startsWith("&amp;", i)) {
                    sb.append(" &   ");
                    i += 5;
                } else if (xml.startsWith("&quot;", i)) {
                    sb.append(" \"    ");
                    i += 6;
                } else if (xml.startsWith("&apos;", i)) {
                    sb.append(" '    ");
                    i += 6;
                } else if (i + 3 < n && xml.charAt(i + 1) == '#') {
                    int semi = findNumericCharRefEnd(xml, i);
                    if (semi > i) {
                        int len = semi - i + 1;
                        char decoded = decodeNumericCharRef(xml.substring(i + 2, semi));
                        if (decoded == '\'' || decoded == '"' || decoded == '<' || decoded == '>' || decoded == '&') {
                            sb.append(' ').append(decoded);
                            appendSpaces(sb, len - 2);
                        } else {
                            appendSpaces(sb, len);
                        }
                        i = semi + 1;
                    } else {
                        sb.append(xml.charAt(i++));
                    }
                } else {
                    sb.append(xml.charAt(i++));
                }
            } else {
                sb.append(xml.charAt(i++));
            }
        }
        return sb.toString();
    }

    private static int findNumericCharRefEnd(@NotNull String xml, int ampIdx) {
        int n = xml.length();
        int j = ampIdx + 2;
        if (j >= n) return -1;
        boolean hex = xml.charAt(j) == 'x' || xml.charAt(j) == 'X';
        if (hex) j++;
        int digitsStart = j;
        while (j < n && j - ampIdx <= 10) {
            char c = xml.charAt(j);
            if (c == ';') {
                return j > digitsStart ? j : -1;
            }
            boolean ok = hex
                    ? ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))
                    : (c >= '0' && c <= '9');
            if (!ok) return -1;
            j++;
        }
        return -1;
    }

    private static char decodeNumericCharRef(@NotNull String body) {
        try {
            int code = (body.startsWith("x") || body.startsWith("X"))
                    ? Integer.parseInt(body.substring(1), 16)
                    : Integer.parseInt(body, 10);
            if (code >= 0 && code <= 0xFFFF) return (char) code;
        } catch (NumberFormatException ignored) {}
        return 0;
    }

    private static void appendSpaces(@NotNull StringBuilder sb, int count) {
        for (int k = 0; k < count; k++) sb.append(' ');
    }

    @NotNull
    private static CountResult wrap(@NotNull String body,
                                    boolean strippedOrderBy,
                                    boolean complexQuery,
                                    @NotNull List<String> notes) {
        String wrapped = "SELECT COUNT(1) FROM (\n" + body + "\n) tmp_count_";
        return new CountResult(wrapped, Strategy.WRAPPED_COUNT, strippedOrderBy, complexQuery, notes);
    }

    @NotNull
    private static CountResult wrapWithOptionalCte(@Nullable String ctePrefix,
                                                   @NotNull String mainBody,
                                                   boolean strippedOrderBy,
                                                   boolean complexQuery,
                                                   @NotNull List<String> notes) {
        String wrapped = "SELECT COUNT(1) FROM (\n" + mainBody + "\n) tmp_count_";
        if (ctePrefix != null && !ctePrefix.isEmpty()) {
            wrapped = ctePrefix + "\n" + wrapped;
        }
        return new CountResult(wrapped, Strategy.WRAPPED_COUNT, strippedOrderBy, complexQuery, notes);
    }
}
