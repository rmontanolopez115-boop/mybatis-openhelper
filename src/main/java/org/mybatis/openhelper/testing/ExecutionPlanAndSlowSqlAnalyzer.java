package org.mybatis.openhelper.testing;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.db.DataSourceRegistry;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.DynamicSqlExpander;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.SqlAnalyzer;
import org.mybatis.openhelper.sql.SqlLexer;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline execution plan preview generator, pasted EXPLAIN output parser/diagnoser (MySQL tabular,
 * MySQL FORMAT=JSON, PostgreSQL text), and static slow-SQL & index-usage analyzer backed by local DDL
 * and offline metadata snapshots. Strictly read-only: never executes EXPLAIN or SQL against a live DB.
 */
public final class ExecutionPlanAndSlowSqlAnalyzer {
    public static final long LARGE_OFFSET_THRESHOLD = 10_000L;
    public static final long HIGH_PLAN_ROWS_THRESHOLD = 10_000L;
    public static final double HIGH_PG_COST_THRESHOLD = 10_000.0;

    public enum Severity {
        WARNING,
        WEAK_WARNING,
        INFO
    }

    public enum RuleCode {
        LEADING_WILDCARD_LIKE,
        FUNCTION_ON_FILTER_COLUMN,
        SELECT_STAR,
        UNBOUNDED_SELECT,
        LARGE_OFFSET_PAGINATION,
        IMPLICIT_TYPE_CONVERSION,
        COMPOSITE_INDEX_LEFTMOST_PREFIX,
        UNINDEXED_WHERE_PREDICATE,
        OR_WITH_UNINDEXED_BRANCH,
        UNINDEXED_JOIN_KEY,
        NEGATION_ON_INDEXED_COLUMN,
        ORDER_BY_UNINDEXED,
        // Parsed EXPLAIN plan rules
        PLAN_FULL_TABLE_SCAN,
        PLAN_FULL_INDEX_SCAN,
        PLAN_USING_FILESORT,
        PLAN_USING_TEMPORARY,
        PLAN_USING_JOIN_BUFFER,
        PLAN_NO_INDEX_CHOSEN,
        PLAN_HIGH_ESTIMATED_ROWS,
        PLAN_HIGH_COST,
        PLAN_DISK_SPILL,
        PLAN_CARDINALITY_SKEW,
        PLAN_HIGH_FILTER_DISCARD,
        PLAN_CARTESIAN_JOIN
    }

    public static final class DiagnosticFinding {
        public final RuleCode code;
        public final Severity severity;
        public final String message;
        public final String recommendation;
        public final @Nullable TextRange directFileRange;

        public DiagnosticFinding(@NotNull RuleCode code,
                                 @NotNull Severity severity,
                                 @NotNull String message,
                                 @NotNull String recommendation,
                                 @Nullable TextRange directFileRange) {
            this.code = code;
            this.severity = severity;
            this.message = message;
            this.recommendation = recommendation;
            this.directFileRange = directFileRange;
        }
    }

    public static final class ExplainPreview {
        public final boolean allowed;
        public final MyBatisSettingsState.PaginationDialect dialect;
        public final @Nullable String explainSql;
        public final @Nullable String refusalReason;

        private ExplainPreview(boolean allowed, @NotNull MyBatisSettingsState.PaginationDialect dialect,
                               @Nullable String explainSql, @Nullable String refusalReason) {
            this.allowed = allowed;
            this.dialect = dialect;
            this.explainSql = explainSql;
            this.refusalReason = refusalReason;
        }

        public static ExplainPreview allowed(@NotNull MyBatisSettingsState.PaginationDialect dialect,
                                             @NotNull String explainSql) {
            return new ExplainPreview(true, dialect, explainSql, null);
        }

        public static ExplainPreview refused(@NotNull MyBatisSettingsState.PaginationDialect dialect,
                                             @NotNull String reason) {
            return new ExplainPreview(false, dialect, null, reason);
        }
    }

    public static final class SlowSqlReport {
        public final String sql;
        public final SqlAnalyzer.StatementKind statementKind;
        public final ExplainPreview explainPreview;
        public final List<DiagnosticFinding> findings;
        public final @Nullable String dataSourceName;
        public final boolean executedAgainstDatabase;

        public SlowSqlReport(@NotNull String sql,
                             @NotNull SqlAnalyzer.StatementKind statementKind,
                             @NotNull ExplainPreview explainPreview,
                             @NotNull List<DiagnosticFinding> findings,
                             @Nullable String dataSourceName) {
            this.sql = sql;
            this.statementKind = statementKind;
            this.explainPreview = explainPreview;
            this.findings = Collections.unmodifiableList(new ArrayList<>(findings));
            this.dataSourceName = dataSourceName;
            this.executedAgainstDatabase = false;
        }

        public boolean isClean() {
            return findings.isEmpty();
        }

        @NotNull
        public String formatSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append("MyBatis Offline Execution Plan & Slow SQL Diagnosis\n");
            sb.append("Mode: OFFLINE STATIC ANALYSIS & PREVIEW ONLY (never executed against a live DB)\n");
            if (dataSourceName != null) {
                sb.append("Offline Schema Source: ").append(dataSourceName).append('\n');
            }
            sb.append("\nRead-Only EXPLAIN Preview (").append(explainPreview.dialect).append("):\n");
            if (explainPreview.allowed && explainPreview.explainSql != null) {
                sb.append(explainPreview.explainSql).append('\n');
            } else {
                sb.append("[Blocked] ").append(explainPreview.refusalReason).append('\n');
            }
            sb.append("\nStatic Performance Findings (").append(findings.size()).append("):\n");
            if (findings.isEmpty()) {
                sb.append("- No static slow-SQL hazards detected.\n");
            } else {
                for (DiagnosticFinding f : findings) {
                    sb.append("- [").append(f.severity).append("] (").append(f.code).append(") ")
                            .append(f.message).append("\n  Suggestion: ").append(f.recommendation).append('\n');
                }
            }
            return sb.toString().trim();
        }
    }

    public enum ExplainFormat {
        MYSQL_TABLE,
        MYSQL_VERTICAL,
        MYSQL_JSON,
        MYSQL_TREE,
        POSTGRESQL_TEXT,
        POSTGRESQL_JSON,
        POSTGRESQL_YAML,
        ORACLE_XPLAN,
        SQLITE_QUERY_PLAN,
        UNKNOWN
    }

    public static final class PlanNode {
        public final String operation;
        public final @Nullable String tableName;
        public final @Nullable String accessType;
        public final @Nullable String chosenKey;
        public final @Nullable String possibleKeys;
        public final @Nullable Long estimatedRows;
        public final @Nullable Double estimatedCost;
        public final @Nullable String extra;
        public final @Nullable Long actualRows;
        public final @Nullable Long loops;
        public final @Nullable Double filteredPercent;
        public final @Nullable Long rowsRemovedByFilter;
        public final boolean diskSpill;

        public PlanNode(@NotNull String operation,
                        @Nullable String tableName,
                        @Nullable String accessType,
                        @Nullable String chosenKey,
                        @Nullable String possibleKeys,
                        @Nullable Long estimatedRows,
                        @Nullable Double estimatedCost,
                        @Nullable String extra) {
            this(operation, tableName, accessType, chosenKey, possibleKeys, estimatedRows, estimatedCost, extra,
                    null, null, null, null, false);
        }

        public PlanNode(@NotNull String operation,
                        @Nullable String tableName,
                        @Nullable String accessType,
                        @Nullable String chosenKey,
                        @Nullable String possibleKeys,
                        @Nullable Long estimatedRows,
                        @Nullable Double estimatedCost,
                        @Nullable String extra,
                        @Nullable Long actualRows,
                        @Nullable Long loops,
                        @Nullable Double filteredPercent,
                        @Nullable Long rowsRemovedByFilter,
                        boolean diskSpill) {
            this.operation = operation;
            this.tableName = tableName;
            this.accessType = accessType;
            this.chosenKey = chosenKey;
            this.possibleKeys = possibleKeys;
            this.estimatedRows = estimatedRows;
            this.estimatedCost = estimatedCost;
            this.extra = extra;
            this.actualRows = actualRows;
            this.loops = loops;
            this.filteredPercent = filteredPercent;
            this.rowsRemovedByFilter = rowsRemovedByFilter;
            this.diskSpill = diskSpill;
        }
    }

    public static final class ParsedExplainReport {
        public final ExplainFormat format;
        public final List<PlanNode> nodes;
        public final List<DiagnosticFinding> findings;
        public final List<String> errors;

        public ParsedExplainReport(@NotNull ExplainFormat format,
                                   @NotNull List<PlanNode> nodes,
                                   @NotNull List<DiagnosticFinding> findings,
                                   @NotNull List<String> errors) {
            this.format = format;
            this.nodes = Collections.unmodifiableList(new ArrayList<>(nodes));
            this.findings = Collections.unmodifiableList(new ArrayList<>(findings));
            this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
        }

        public boolean isParsed() {
            return format != ExplainFormat.UNKNOWN && !nodes.isEmpty() && errors.isEmpty();
        }

        @NotNull
        public String formatSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append("Offline EXPLAIN Plan Diagnosis (Format: ").append(format).append(")\n");
            if (!errors.isEmpty()) {
                for (String err : errors) sb.append("Error: ").append(err).append('\n');
            }
            if (!nodes.isEmpty()) {
                sb.append("\nParsed Plan Nodes (").append(nodes.size()).append("):\n");
                for (PlanNode n : nodes) {
                    sb.append("- ").append(n.operation);
                    if (n.tableName != null) sb.append(" on ").append(n.tableName);
                    if (n.accessType != null) sb.append(" [type=").append(n.accessType).append(']');
                    if (n.chosenKey != null) sb.append(" [key=").append(n.chosenKey).append(']');
                    if (n.estimatedRows != null) sb.append(" [rows=").append(n.estimatedRows).append(']');
                    if (n.actualRows != null) sb.append(" [actual_rows=").append(n.actualRows).append(']');
                    if (n.estimatedCost != null) sb.append(" [cost=").append(n.estimatedCost).append(']');
                    if (n.filteredPercent != null) sb.append(" [filtered=").append(n.filteredPercent).append("%]");
                    if (n.rowsRemovedByFilter != null) sb.append(" [removed_by_filter=").append(n.rowsRemovedByFilter).append(']');
                    if (n.diskSpill) sb.append(" [disk_spill]");
                    if (n.extra != null && !n.extra.isBlank()) sb.append(" [extra=").append(n.extra).append(']');
                    sb.append('\n');
                }
            }
            sb.append("\nDiagnostics (").append(findings.size()).append("):\n");
            if (findings.isEmpty()) {
                sb.append("- No execution plan bottlenecks detected.\n");
            } else {
                for (DiagnosticFinding f : findings) {
                    sb.append("- [").append(f.severity).append("] (").append(f.code).append(") ")
                            .append(f.message).append("\n  Suggestion: ").append(f.recommendation).append('\n');
                }
            }
            return sb.toString().trim();
        }
    }

    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "COUNT", "SUM", "AVG", "MIN", "MAX", "GROUP_CONCAT", "STRING_AGG"
    );

    private static final Set<String> SQL_KEYWORDS_NOT_FUNCTIONS = Set.of(
            "IN", "NOT", "EXISTS", "AND", "OR", "WHERE", "ON", "VALUES", "SELECT", "FROM",
            "CASE", "WHEN", "THEN", "ELSE", "END", "AS", "IS", "NULL", "BETWEEN", "LIKE", "ILIKE",
            "HAVING", "GROUP", "ORDER", "BY", "SET", "LIMIT", "OFFSET", "UNION", "DISTINCT"
    );

    private static final Set<String> NON_COLUMN_FUNC_ARG_KEYWORDS = Set.of(
            "INTERVAL", "DAY", "DAYS", "HOUR", "HOURS", "MINUTE", "MINUTES", "SECOND", "SECONDS",
            "MONTH", "MONTHS", "YEAR", "YEARS", "WEEK", "WEEKS", "MICROSECOND", "QUARTER",
            "TRUE", "FALSE", "CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP",
            "LOCALTIME", "LOCALTIMESTAMP", "SYSDATE", "SYSTIMESTAMP", "DUAL", "UNKNOWN",
            "CHAR", "VARCHAR", "SIGNED", "UNSIGNED", "DECIMAL", "NUMERIC", "INTEGER", "INT",
            "BIGINT", "DATE", "DATETIME", "TIMESTAMP", "JSON", "TEXT", "BOOLEAN"
    );

    private static final Pattern PG_NODE_PATTERN = Pattern.compile(
            "(Parallel\\s+Seq\\s+Scan|Parallel\\s+Index\\s+Only\\s+Scan|Parallel\\s+Index\\s+Scan|Parallel\\s+Hash\\s+Join|"
                    + "Parallel\\s+Hash|Seq\\s+Scan|Index\\s+Only\\s+Scan|Index\\s+Scan\\s+Backward|Index\\s+Scan|"
                    + "Bitmap\\s+Heap\\s+Scan|Bitmap\\s+Index\\s+Scan|Subquery\\s+Scan|CTE\\s+Scan|Foreign\\s+Scan|"
                    + "Nested\\s+Loop|Hash\\s+Join|Merge\\s+Join|Incremental\\s+Sort|Gather\\s+Merge|Gather|"
                    + "Sort|GroupAggregate|HashAggregate|Aggregate|Hash|Materialize|Limit)"
                    + "(?:\\s+using\\s+(\\S+))?"
                    + "(?:\\s+on\\s+(\\S+))?"
                    + ".*?\\(cost=([0-9.]+)\\.\\.([0-9.]+)\\s+rows=(\\d+)\\s+width=(\\d+)\\)"
                    + "(?:\\s*\\((?:actual\\s+time=[0-9.]+\\.\\.[0-9.]+\\s+rows=(\\d+)\\s+loops=(\\d+)|never\\s+executed)\\))?");
    private static final Pattern PG_ROWS_REMOVED_PATTERN = Pattern.compile(
            "Rows\\s+Removed\\s+by\\s+(?:Join\\s+Filter|Filter|Index\\s+Recheck):\\s*(\\d+)");
    private static final Pattern PG_DISK_SORT_PATTERN = Pattern.compile("Sort\\s+Method:.*\\bDisk:");
    private static final Pattern PG_HASH_BATCHES_PATTERN = Pattern.compile("Batches:\\s*(\\d+)");
    private static final Pattern MYSQL_VERTICAL_HEADER = Pattern.compile("\\*{5,}\\s*\\d+\\.\\s*row\\s*\\*{5,}");
    private static final Pattern MYSQL_TREE_LINE = Pattern.compile(
            "^\\s*->\\s*(.+?)\\s+\\((?:cost=(?:[0-9.eE+-]+\\.\\.)?([0-9.eE+-]+)\\s+)?rows=([0-9.eE+-]+)\\)"
                    + "(?:\\s*\\(actual\\s+(?:time=[0-9.eE+-]+\\.\\.[0-9.eE+-]+\\s+)?rows=([0-9.eE+-]+)\\s+loops=(\\d+)\\))?.*$");
    private static final Pattern MYSQL_TREE_NEVER_EXEC = Pattern.compile("^\\s*->\\s*(.+?)\\s+\\(never executed\\).*$");
    private static final Pattern MYSQL_TREE_ON_TABLE = Pattern.compile(
            "(?i)\\bon\\s+([`\"A-Za-z0-9_.$<>]+)(?:\\s+using\\s+([`\"A-Za-z0-9_.$]+))?");
    private static final Pattern SQLITE_TREE_LINE = Pattern.compile("^\\s*[|`][-\\s]*--\\s*(.+)$");
    private static final Pattern SQLITE_LEGACY_LINE = Pattern.compile("^\\s*\\d+\\|\\d+\\|\\d+\\|(.+)$");
    private static final Pattern SQLITE_SCAN_SEARCH = Pattern.compile(
            "(?i)^(SCAN|SEARCH)\\s+(?:TABLE\\s+)?([`\"A-Za-z0-9_.$<>]+)(?:\\s+AS\\s+\\S+)?(.*)$");
    private static final Pattern SQLITE_USING_INDEX = Pattern.compile(
            "(?i)\\bUSING\\s+(?:(COVERING)\\s+)?INDEX\\s+([`\"A-Za-z0-9_.$]+)");

    private ExecutionPlanAndSlowSqlAnalyzer() {}

    /**
     * Generates a strictly read-only {@code EXPLAIN} command preview for single {@code SELECT} statements.
     * Refuses DML/DDL/multi-statement SQL and never executes anything against a database.
     */
    @NotNull
    public static ExplainPreview buildReadOnlyExplainPreview(@NotNull String rawSql,
                                                             @Nullable MyBatisSettingsState.PaginationDialect dialect) {
        MyBatisSettingsState.PaginationDialect d = dialect != null
                ? dialect : MyBatisSettingsState.PaginationDialect.MYSQL;
        String trimmed = rawSql.trim();
        if (trimmed.isEmpty()) {
            return ExplainPreview.refused(d, "SQL text is empty.");
        }
        String withoutTrailingSemi = trimmed.endsWith(";")
                ? trimmed.substring(0, trimmed.length() - 1).trim() : trimmed;
        boolean multi = MyBatisLogConverter.hasMultipleStatements(trimmed);
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(
                DynamicSqlExpander.ExpandedSql.fromRawSql(withoutTrailingSemi));

        if (!MyBatisLogConverter.isReadOnlySelect(withoutTrailingSemi, analysis, multi)) {
            return ExplainPreview.refused(d,
                    "Read-only guard: EXPLAIN preview is restricted to single read-only SELECT statements (got "
                            + (multi ? "MULTI_STATEMENT" : analysis.statementKind) + ").");
        }

        switch (d) {
            case MYSQL:
                return ExplainPreview.allowed(d, "EXPLAIN FORMAT=JSON " + withoutTrailingSemi + ";");
            case POSTGRESQL:
                return ExplainPreview.allowed(d, "EXPLAIN (FORMAT JSON, COSTS TRUE) " + withoutTrailingSemi + ";");
            case ORACLE:
                return ExplainPreview.allowed(d, "EXPLAIN PLAN FOR " + withoutTrailingSemi + ";");
            case SQL_STANDARD:
            default:
                return ExplainPreview.allowed(d, "EXPLAIN " + withoutTrailingSemi + ";");
        }
    }

    /**
     * Performs static slow-SQL and index-usage diagnosis on a MyBatis XML statement tag.
     */
    @NotNull
    public static SlowSqlReport diagnoseStatement(@NotNull XmlTag statementTag) {
        DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(statementTag);
        XmlTag parent = statementTag.getParentTag();
        String namespace = parent != null ? parent.getAttributeValue("namespace") : null;
        return diagnoseExpanded(statementTag.getProject(), expanded, namespace);
    }

    /**
     * Performs static slow-SQL and index-usage diagnosis on a standalone SQL string using project offline schema.
     */
    @NotNull
    public static SlowSqlReport diagnoseSql(@NotNull Project project,
                                            @NotNull String rawSql,
                                            @Nullable String namespace) {
        return diagnoseExpanded(project, DynamicSqlExpander.ExpandedSql.fromRawSql(rawSql), namespace);
    }

    @NotNull
    public static SlowSqlReport diagnoseExpanded(@NotNull Project project,
                                                 @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                                 @Nullable String namespace) {
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
        DatabaseMetadataModel.CatalogResolution res = DataSourceRegistry.getInstance(project)
                .resolveForNamespace(namespace);
        DatabaseMetadataModel.SchemaCatalog catalog = (!res.ambiguous && res.catalog != null && !res.catalog.isEmpty())
                ? res.catalog : null;

        MyBatisSettingsState.PaginationDialect dialect = catalog != null
                ? catalog.descriptor.dialect
                : MyBatisSettingsState.getInstance().paginationDialect;
        ExplainPreview explain = buildReadOnlyExplainPreview(expanded.formatPreview(), dialect);

        List<DiagnosticFinding> findings = new ArrayList<>();
        SqlLexer.LexResult lex = SqlLexer.lex(expanded.sql);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        if (!tokens.isEmpty() && !analysis.hasUnclosedLexical) {
            checkSelectStar(tokens, expanded, analysis, findings);
            checkUnboundedSelect(tokens, expanded, analysis, findings);
            checkLeadingWildcardLike(tokens, expanded, findings);
            checkLargeOffsetPagination(tokens, expanded, findings);
            checkFunctionOnFilterColumn(tokens, expanded, findings);
            if (catalog != null) {
                checkSchemaIndexUsage(tokens, expanded, analysis, catalog, findings);
            }
        }

        String dsName = catalog != null ? catalog.descriptor.displayName : null;
        return new SlowSqlReport(expanded.formatPreview(), analysis.statementKind, explain, findings, dsName);
    }

    private static void checkSelectStar(List<SqlLexer.Token> tokens,
                                        DynamicSqlExpander.ExpandedSql expanded,
                                        SqlAnalyzer.AnalysisResult analysis,
                                        List<DiagnosticFinding> findings) {
        if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT || !analysis.hasSelectStar) return;
        // Locate top-level '*' in SELECT projection list (outside parentheses, so COUNT(*) is never matched)
        int fromIdx = findTopLevelKeyword(tokens, 0, "FROM");
        int limit = fromIdx >= 0 ? fromIdx : tokens.size();
        int depth = 0;
        for (int i = 0; i < limit; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isOperator("*") && i > 0) {
                SqlLexer.Token prev = tokens.get(i - 1);
                if (!prev.isKeyword("SELECT") && !prev.isKeyword("DISTINCT")
                        && !prev.isPunct(",") && !prev.isPunct(".")) {
                    continue;
                }
                findings.add(new DiagnosticFinding(
                        RuleCode.SELECT_STAR,
                        Severity.WEAK_WARNING,
                        "Avoid 'SELECT *' in MyBatis queries",
                        "List explicit columns to reduce I/O, avoid breakage on schema evolution, and enable covering indexes.",
                        expanded.mapToDirectFileRange(t.start, t.end)
                ));
                return;
            }
        }
    }

    private static void checkUnboundedSelect(List<SqlLexer.Token> tokens,
                                             DynamicSqlExpander.ExpandedSql expanded,
                                             SqlAnalyzer.AnalysisResult analysis,
                                             List<DiagnosticFinding> findings) {
        if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT) return;
        if (analysis.hasWhereClause || expanded.hasDynamicWhereTag || expanded.hasUnresolvedInclude) return;
        if (analysis.tableRefs.isEmpty()) return;
        boolean hasRealTable = false;
        for (SqlAnalyzer.TableRef tr : analysis.tableRefs) {
            if (!SqlAnalyzer.isSystemTable(tr.qualifiedOrSimpleName())) {
                hasRealTable = true;
                break;
            }
        }
        if (!hasRealTable) return;
        if (hasRowBoundKeyword(tokens)) return;
        if (isAggregateOnlySelect(tokens)) return;

        SqlLexer.Token first = tokens.get(0);
        findings.add(new DiagnosticFinding(
                RuleCode.UNBOUNDED_SELECT,
                Severity.WEAK_WARNING,
                "Unbounded SELECT without WHERE or LIMIT/FETCH clause may trigger a full table scan",
                "Add a selective WHERE predicate or explicit pagination bound (LIMIT / FETCH FIRST).",
                expanded.mapToDirectFileRange(first.start, first.end)
        ));
    }

    private static void checkLeadingWildcardLike(List<SqlLexer.Token> tokens,
                                                 DynamicSqlExpander.ExpandedSql expanded,
                                                 List<DiagnosticFinding> findings) {
        int n = tokens.size();
        for (int i = 0; i + 1 < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (!t.isKeyword("LIKE") && !t.isKeyword("ILIKE")) continue;
            SqlLexer.Token next = tokens.get(i + 1);
            if (next.kind == SqlLexer.Kind.STRING && next.unquoted.startsWith("%")) {
                findings.add(new DiagnosticFinding(
                        RuleCode.LEADING_WILDCARD_LIKE,
                        Severity.WARNING,
                        "Leading wildcard in LIKE pattern ('" + next.unquoted + "') prevents standard B-tree index lookup",
                        "Use a prefix match ('value%') when possible, or a full-text / trigram index.",
                        expanded.mapToDirectFileRange(next.start, next.end)
                ));
            } else if (next.isKeyword("CONCAT") && i + 3 < n && tokens.get(i + 2).isPunct("(")
                    && tokens.get(i + 3).kind == SqlLexer.Kind.STRING
                    && tokens.get(i + 3).unquoted.startsWith("%")) {
                SqlLexer.Token lit = tokens.get(i + 3);
                findings.add(new DiagnosticFinding(
                        RuleCode.LEADING_WILDCARD_LIKE,
                        Severity.WARNING,
                        "Leading wildcard in LIKE CONCAT('" + lit.unquoted + "', ...) prevents B-tree index lookup",
                        "Avoid leading '%' wildcard or use a dedicated full-text / trigram index.",
                        expanded.mapToDirectFileRange(lit.start, lit.end)
                ));
            }
        }
    }

    private static void checkLargeOffsetPagination(List<SqlLexer.Token> tokens,
                                                   DynamicSqlExpander.ExpandedSql expanded,
                                                   List<DiagnosticFinding> findings) {
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            // OFFSET <num>
            if (t.isKeyword("OFFSET") && i + 1 < n && tokens.get(i + 1).kind == SqlLexer.Kind.NUMBER) {
                Long off = parseLongOrNull(tokens.get(i + 1).text);
                if (off != null && off >= LARGE_OFFSET_THRESHOLD) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.LARGE_OFFSET_PAGINATION,
                            Severity.WARNING,
                            "Deep pagination with large OFFSET (" + off + ") scans and discards many rows",
                            "Use keyset (seek) pagination (e.g. WHERE id > #{lastId} ORDER BY id LIMIT N) or deferred join.",
                            expanded.mapToDirectFileRange(t.start, tokens.get(i + 1).end)
                    ));
                    return;
                }
            }
            // MySQL LIMIT <offset>, <count>
            if (t.isKeyword("LIMIT") && i + 3 < n
                    && tokens.get(i + 1).kind == SqlLexer.Kind.NUMBER
                    && tokens.get(i + 2).isPunct(",")
                    && tokens.get(i + 3).kind == SqlLexer.Kind.NUMBER) {
                Long off = parseLongOrNull(tokens.get(i + 1).text);
                if (off != null && off >= LARGE_OFFSET_THRESHOLD) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.LARGE_OFFSET_PAGINATION,
                            Severity.WARNING,
                            "Deep pagination with large MySQL LIMIT offset (" + off + ") scans and discards many rows",
                            "Prefer keyset (seek) pagination or deferred primary-key join for deep pages.",
                            expanded.mapToDirectFileRange(t.start, tokens.get(i + 1).end)
                    ));
                    return;
                }
            }
        }
    }

    private static void checkFunctionOnFilterColumn(List<SqlLexer.Token> tokens,
                                                    DynamicSqlExpander.ExpandedSql expanded,
                                                    List<DiagnosticFinding> findings) {
        int n = tokens.size();
        boolean inFilter = false;
        int depth = 0;
        for (int i = 0; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) {
                depth++;
                continue;
            }
            if (t.isPunct(")")) {
                if (depth > 0) depth--;
                continue;
            }
            if (depth == 0 && t.kind == SqlLexer.Kind.WORD) {
                String up = t.upper();
                if ("WHERE".equals(up) || "ON".equals(up)) {
                    inFilter = true;
                    continue;
                }
                if ("GROUP".equals(up) || "ORDER".equals(up) || "HAVING".equals(up)
                        || "LIMIT".equals(up) || "OFFSET".equals(up) || "SET".equals(up)
                        || "VALUES".equals(up) || "UNION".equals(up)) {
                    inFilter = false;
                    continue;
                }
            }
            if (!inFilter) continue;

            // Detect FUNC(col) or FUNC(alias.col) compared with operator
            if (t.kind == SqlLexer.Kind.WORD && i + 2 < n && tokens.get(i + 1).isPunct("(")) {
                String fnUp = t.upper();
                if (SQL_KEYWORDS_NOT_FUNCTIONS.contains(fnUp) || AGGREGATE_FUNCTIONS.contains(fnUp)) {
                    continue;
                }
                int close = findMatchingParen(tokens, i + 1);
                if (close > i + 2) {
                    String argCol = extractColumnFromFuncArgs(tokens, i + 2, close);
                    boolean followedByComparison = close + 1 < n && isComparisonOrLike(tokens.get(close + 1));
                    if (argCol != null && followedByComparison) {
                        findings.add(new DiagnosticFinding(
                                RuleCode.FUNCTION_ON_FILTER_COLUMN,
                                Severity.WARNING,
                                "Function '" + t.text + "(" + argCol + ")' in filter predicate disables normal index lookup",
                                "Rewrite as a sargable range predicate on '" + argCol + "' or define a functional/expression index.",
                                expanded.mapToDirectFileRange(t.start, tokens.get(close).end)
                        ));
                    }
                }
            }
        }
    }

    private static void checkSchemaIndexUsage(List<SqlLexer.Token> tokens,
                                              DynamicSqlExpander.ExpandedSql expanded,
                                              SqlAnalyzer.AnalysisResult analysis,
                                              DatabaseMetadataModel.SchemaCatalog catalog,
                                              List<DiagnosticFinding> findings) {
        int whereIdx = findTopLevelKeyword(tokens, 0, "WHERE");
        int whereEnd = whereIdx >= 0 ? findClauseEnd(tokens, whereIdx + 1) : -1;

        // Collect resolved tables by qualifier
        Map<String, DatabaseMetadataModel.TableMetadata> tableByQual = new LinkedHashMap<>();
        List<DatabaseMetadataModel.TableMetadata> resolvedTables = new ArrayList<>();
        for (SqlAnalyzer.TableRef tr : analysis.tableRefs) {
            if (tr.dynamicName || SqlAnalyzer.isSystemTable(tr.qualifiedOrSimpleName())) continue;
            DatabaseMetadataModel.TableMetadata tm = catalog.findTable(tr.qualifiedOrSimpleName());
            if (tm == null || tm.duplicateDefinition) continue;
            resolvedTables.add(tm);
            tableByQual.put(LocalSchemaModel.normalizeIdentifier(tr.effectiveQualifier()), tm);
            tableByQual.putIfAbsent(tm.normalizedName, tm);
        }
        if (resolvedTables.isEmpty()) return;

        // 1. Analyze WHERE predicates per table (skipping nested SELECT subquery interiors)
        Set<DatabaseMetadataModel.TableMetadata> pkEqTables = new LinkedHashSet<>();
        if (whereIdx >= 0 && whereEnd > whereIdx) {
            Map<DatabaseMetadataModel.TableMetadata, Set<String>> whereColsByTable = new LinkedHashMap<>();
            Map<DatabaseMetadataModel.TableMetadata, SqlLexer.Token> firstWhereTokenByTable = new LinkedHashMap<>();
            boolean hasTopLevelOr = false;
            boolean hasDollarInWhere = false;
            int depth = 0;
            int subqueryStartDepth = -1;

            for (int i = whereIdx + 1; i < whereEnd; i++) {
                SqlLexer.Token tok = tokens.get(i);
                if (tok.isPunct("(")) {
                    depth++;
                    if (subqueryStartDepth < 0 && i + 1 < whereEnd
                            && (tokens.get(i + 1).isKeyword("SELECT") || tokens.get(i + 1).isKeyword("WITH"))) {
                        subqueryStartDepth = depth;
                    }
                    continue;
                }
                if (tok.isPunct(")")) {
                    if (depth == subqueryStartDepth) {
                        subqueryStartDepth = -1;
                    }
                    if (depth > 0) depth--;
                    continue;
                }
                if (subqueryStartDepth >= 0) continue;
                if (tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                    hasDollarInWhere = true;
                    continue;
                }
                if (depth == 0 && tok.isKeyword("OR")) {
                    hasTopLevelOr = true;
                }

                // Match [qual.]col <op> <rhs>
                ColumnMatch cm = matchColumnAt(tokens, i, whereEnd, tableByQual, resolvedTables);
                if (cm == null) continue;
                whereColsByTable.computeIfAbsent(cm.table, k -> new LinkedHashSet<>()).add(cm.column.normalizedName);
                firstWhereTokenByTable.putIfAbsent(cm.table, cm.colToken);

                int nextIdx = cm.nextIndex;
                if (nextIdx < whereEnd) {
                    SqlLexer.Token op = tokens.get(nextIdx);
                    if (depth == 0 && op.isOperator("=")
                            && cm.table.primaryKeyColumns.size() == 1
                            && cm.table.primaryKeyColumns.get(0).normalizedName.equals(cm.column.normalizedName)) {
                        pkEqTables.add(cm.table);
                    }
                    // Check implicit type conversion against literal
                    if ((op.isOperator("=") || op.isOperator("!=") || op.isOperator("<>")
                            || op.isOperator("<") || op.isOperator("<=") || op.isOperator(">") || op.isOperator(">="))
                            && nextIdx + 1 < whereEnd) {
                        SqlLexer.Token rhs = tokens.get(nextIdx + 1);
                        checkImplicitTypeConversion(cm.table, cm.column, rhs, expanded, findings);
                    }
                    // Check negation predicate (!=, <>, NOT IN) on indexed column
                    boolean isNegation = op.isOperator("!=") || op.isOperator("<>")
                            || (op.isKeyword("NOT") && nextIdx + 1 < whereEnd && tokens.get(nextIdx + 1).isKeyword("IN"));
                    if (isNegation && isLeadingIndexedColumn(cm.table, cm.column.normalizedName)) {
                        findings.add(new DiagnosticFinding(
                                RuleCode.NEGATION_ON_INDEXED_COLUMN,
                                Severity.WEAK_WARNING,
                                "Negation predicate ('" + (op.isKeyword("NOT") ? "NOT IN" : op.text)
                                        + "') on indexed column '" + cm.table.tableName + "." + cm.column.name
                                        + "' often degrades to a full scan",
                                "Consider rewriting with positive range/IN predicates or NOT EXISTS if selectivity is low.",
                                expanded.mapToDirectFileRange(cm.colToken.start, op.end)
                        ));
                    }
                }
                i = cm.nextIndex - 1;
            }
            if (hasTopLevelOr) {
                pkEqTables.clear();
            }

            // Evaluate index coverage & composite leftmost-prefix per table referenced in WHERE
            // Fail closed when unresolved <include> or raw ${...} interpolation could supply indexed predicates
            if (!expanded.hasUnresolvedInclude && !hasDollarInWhere) {
                for (Map.Entry<DatabaseMetadataModel.TableMetadata, Set<String>> e : whereColsByTable.entrySet()) {
                    DatabaseMetadataModel.TableMetadata table = e.getKey();
                    Set<String> filteredCols = e.getValue();
                    if (!hasAnyKeyOrIndex(table)) continue;

                    boolean hasLeadingHit = false;
                    for (String col : filteredCols) {
                        if (isLeadingIndexedColumn(table, col)) {
                            hasLeadingHit = true;
                            break;
                        }
                    }

                    SqlLexer.Token anchor = firstWhereTokenByTable.get(table);
                    TextRange range = anchor != null ? expanded.mapToDirectFileRange(anchor.start, anchor.end) : null;

                    if (!hasLeadingHit) {
                        DatabaseMetadataModel.IndexMetadata violatedComposite = findViolatedCompositeIndex(table, filteredCols);
                        if (violatedComposite != null) {
                            findings.add(new DiagnosticFinding(
                                    RuleCode.COMPOSITE_INDEX_LEFTMOST_PREFIX,
                                    Severity.WARNING,
                                    "WHERE filter on '" + table.tableName + "' (" + String.join(", ", filteredCols)
                                            + ") skips leading column '" + violatedComposite.columns.get(0)
                                            + "' of composite index '" + violatedComposite.name + "' ("
                                            + String.join(", ", violatedComposite.columns) + ")",
                                    "Include leading column '" + violatedComposite.columns.get(0)
                                            + "' in WHERE or add an index starting with '" + filteredCols.iterator().next() + "'.",
                                    range
                            ));
                        } else {
                            findings.add(new DiagnosticFinding(
                                    RuleCode.UNINDEXED_WHERE_PREDICATE,
                                    Severity.WEAK_WARNING,
                                    "WHERE predicate on table '" + table.tableName + "' filters only non-indexed column(s): "
                                            + String.join(", ", filteredCols),
                                    "Add an appropriate index on '" + table.tableName + "("
                                            + String.join(", ", filteredCols) + ")' if this query runs on large tables.",
                                    range
                            ));
                        }
                    } else if (hasTopLevelOr) {
                        List<String> unindexedInOr = new ArrayList<>();
                        for (String col : filteredCols) {
                            if (!isLeadingIndexedColumn(table, col)) {
                                unindexedInOr.add(col);
                            }
                        }
                        if (!unindexedInOr.isEmpty()) {
                            findings.add(new DiagnosticFinding(
                                    RuleCode.OR_WITH_UNINDEXED_BRANCH,
                                    Severity.WEAK_WARNING,
                                    "OR condition on '" + table.tableName + "' references unindexed column(s): "
                                            + String.join(", ", unindexedInOr),
                                    "Index the OR branch column(s) or rewrite using UNION ALL of indexed queries.",
                                    range
                            ));
                        }
                    }
                }
            }
        }

        // 2. Check JOIN ON columns
        checkUnindexedJoinKeys(tokens, expanded, tableByQual, resolvedTables, findings);

        // 3. Check ORDER BY columns (skip when table is already pinned to <=1 row by single-column PK equality)
        checkOrderByIndex(tokens, expanded, tableByQual, resolvedTables, pkEqTables, findings);
    }

    private static void checkImplicitTypeConversion(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                    @NotNull DatabaseMetadataModel.ColumnMetadata col,
                                                    @NotNull SqlLexer.Token rhs,
                                                    @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                                    @NotNull List<DiagnosticFinding> findings) {
        String typeUp = col.sqlType.toUpperCase(Locale.ROOT);
        boolean isNumericCol = typeUp.startsWith("INT") || typeUp.startsWith("BIGINT") || typeUp.startsWith("SMALLINT")
                || typeUp.startsWith("TINYINT") || typeUp.startsWith("MEDIUMINT") || typeUp.startsWith("DECIMAL")
                || typeUp.startsWith("NUMERIC") || typeUp.startsWith("NUMBER") || typeUp.startsWith("SERIAL")
                || typeUp.startsWith("BIGSERIAL");
        boolean isCharCol = typeUp.contains("CHAR") || typeUp.contains("TEXT") || typeUp.contains("CLOB");

        if (isCharCol && rhs.kind == SqlLexer.Kind.NUMBER) {
            findings.add(new DiagnosticFinding(
                    RuleCode.IMPLICIT_TYPE_CONVERSION,
                    Severity.WARNING,
                    "Implicit type conversion: string column '" + table.tableName + "." + col.name + "' ("
                            + col.sqlType + ") compared with numeric literal " + rhs.text,
                    "Pass a quoted string value ('" + rhs.text + "') to avoid implicit cast and preserve index usage.",
                    expanded.mapToDirectFileRange(rhs.start, rhs.end)
            ));
        } else if (isNumericCol && rhs.kind == SqlLexer.Kind.STRING) {
            findings.add(new DiagnosticFinding(
                    RuleCode.IMPLICIT_TYPE_CONVERSION,
                    Severity.WEAK_WARNING,
                    "Potential implicit type conversion: numeric column '" + table.tableName + "." + col.name + "' ("
                            + col.sqlType + ") compared with string literal " + rhs.text,
                    "Use a numeric literal or numeric JDBC parameter matching " + col.sqlType + ".",
                    expanded.mapToDirectFileRange(rhs.start, rhs.end)
            ));
        }
    }

    private static void checkUnindexedJoinKeys(List<SqlLexer.Token> tokens,
                                               DynamicSqlExpander.ExpandedSql expanded,
                                               Map<String, DatabaseMetadataModel.TableMetadata> tableByQual,
                                               List<DatabaseMetadataModel.TableMetadata> resolvedTables,
                                               List<DiagnosticFinding> findings) {
        int n = tokens.size();
        int depth = 0;
        Set<String> reported = new HashSet<>();
        for (int i = 0; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) { depth++; continue; }
            if (t.isPunct(")")) { if (depth > 0) depth--; continue; }
            if (depth == 0 && t.isKeyword("ON")) {
                int end = findClauseEnd(tokens, i + 1);
                for (int k = i + 1; k < end; k++) {
                    ColumnMatch cm = matchColumnAt(tokens, k, end, tableByQual, resolvedTables);
                    if (cm == null) continue;
                    if (hasAnyKeyOrIndex(cm.table) && !isLeadingIndexedColumn(cm.table, cm.column.normalizedName)) {
                        String key = cm.table.normalizedName + "." + cm.column.normalizedName;
                        if (reported.add(key)) {
                            findings.add(new DiagnosticFinding(
                                    RuleCode.UNINDEXED_JOIN_KEY,
                                    Severity.WARNING,
                                    "JOIN key '" + cm.table.tableName + "." + cm.column.name
                                            + "' has no leading index or primary key",
                                    "Add an index on '" + cm.table.tableName + "(" + cm.column.name
                                            + ")' to avoid nested-loop full scans.",
                                    expanded.mapToDirectFileRange(cm.colToken.start, cm.colToken.end)
                            ));
                        }
                    }
                    k = cm.nextIndex - 1;
                }
            }
        }
    }

    private static void checkOrderByIndex(List<SqlLexer.Token> tokens,
                                          DynamicSqlExpander.ExpandedSql expanded,
                                          Map<String, DatabaseMetadataModel.TableMetadata> tableByQual,
                                          List<DatabaseMetadataModel.TableMetadata> resolvedTables,
                                          Set<DatabaseMetadataModel.TableMetadata> pkEqTables,
                                          List<DiagnosticFinding> findings) {
        int orderIdx = findTopLevelKeyword(tokens, 0, "ORDER");
        if (orderIdx < 0 || orderIdx + 2 >= tokens.size() || !tokens.get(orderIdx + 1).isKeyword("BY")) return;
        int end = findClauseEnd(tokens, orderIdx + 2);
        ColumnMatch firstSort = matchColumnAt(tokens, orderIdx + 2, end, tableByQual, resolvedTables);
        if (firstSort == null || !hasAnyKeyOrIndex(firstSort.table)) return;
        if (pkEqTables.contains(firstSort.table)) return;

        // If column is covered as any column of PK or index (leading or second in composite), stay quiet to reduce noise
        if (!isColumnInAnyIndex(firstSort.table, firstSort.column.normalizedName)) {
            findings.add(new DiagnosticFinding(
                    RuleCode.ORDER_BY_UNINDEXED,
                    Severity.WEAK_WARNING,
                    "ORDER BY column '" + firstSort.table.tableName + "." + firstSort.column.name
                            + "' is not covered by any declared index (potential filesort)",
                    "Consider an index covering the WHERE filter and ORDER BY column '" + firstSort.column.name + "'.",
                    expanded.mapToDirectFileRange(firstSort.colToken.start, firstSort.colToken.end)
            ));
        }
    }

    /**
     * Parses pasted execution plans offline across multiple real-world formats:
     * MySQL tabular, MySQL {@code \G} vertical, MySQL {@code FORMAT=JSON}, MySQL 8 {@code FORMAT=TREE} /
     * {@code EXPLAIN ANALYZE}, PostgreSQL text / {@code EXPLAIN ANALYZE}, PostgreSQL {@code EXPLAIN (FORMAT JSON)},
     * and Oracle {@code DBMS_XPLAN.DISPLAY}, without ever touching a real database.
     */
    @NotNull
    public static ParsedExplainReport parseAndDiagnoseExplain(@Nullable String rawExplainText) {
        if (rawExplainText == null || rawExplainText.isBlank()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("EXPLAIN output is empty."));
        }
        String trimmed = rawExplainText.trim();
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            if (trimmed.contains("\"Node Type\"") || trimmed.contains("\"Plan\"")) {
                return parsePostgresJsonExplain(trimmed);
            }
            if (trimmed.startsWith("{")) {
                return parseMysqlJsonExplain(trimmed);
            }
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("Unrecognized JSON EXPLAIN output (expected MySQL FORMAT=JSON or PostgreSQL EXPLAIN FORMAT JSON)."));
        }
        if (MYSQL_VERTICAL_HEADER.matcher(trimmed).find()) {
            ParsedExplainReport vertical = parseMysqlVerticalExplain(trimmed);
            if (!vertical.nodes.isEmpty() || !vertical.errors.isEmpty()) {
                return vertical;
            }
        }
        if (trimmed.contains("Node Type:") && !trimmed.contains("\"Node Type\"")) {
            ParsedExplainReport pgYaml = parsePostgresYamlExplain(trimmed);
            if (!pgYaml.nodes.isEmpty()) {
                return pgYaml;
            }
        }
        if (PG_NODE_PATTERN.matcher(trimmed).find()) {
            return parsePostgresTextExplain(trimmed);
        }
        ParsedExplainReport mysqlTree = parseMysqlTreeExplain(trimmed);
        if (!mysqlTree.nodes.isEmpty()) {
            return mysqlTree;
        }
        ParsedExplainReport oracleXplan = parseOracleXplanExplain(trimmed);
        if (!oracleXplan.nodes.isEmpty()) {
            return oracleXplan;
        }
        ParsedExplainReport sqlitePlan = parseSqliteQueryPlan(trimmed);
        if (!sqlitePlan.nodes.isEmpty()) {
            return sqlitePlan;
        }
        ParsedExplainReport mysqlTable = parseMysqlTabularExplain(trimmed);
        if (!mysqlTable.nodes.isEmpty()) {
            return mysqlTable;
        }
        return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList("Unrecognized EXPLAIN format. Supported offline formats: "
                        + "MySQL tabular / \\G / FORMAT=JSON / FORMAT=TREE / ANALYZE, "
                        + "PostgreSQL text / ANALYZE / FORMAT JSON / FORMAT YAML, Oracle DBMS_XPLAN, "
                        + "and SQLite EXPLAIN QUERY PLAN."));
    }

    private static ParsedExplainReport parseMysqlTabularExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<String> headers = null;
        boolean pipeDelimited = false;
        List<PlanNode> nodes = new ArrayList<>();

        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("+---") || t.startsWith("---")) continue;
            if (headers == null) {
                List<String> cols = splitTabularRow(t);
                List<String> lowerCols = new ArrayList<>();
                for (String c : cols) lowerCols.add(c.toLowerCase(Locale.ROOT));
                if (lowerCols.contains("select_type") && lowerCols.contains("table") && lowerCols.contains("type")) {
                    headers = lowerCols;
                    pipeDelimited = t.startsWith("|");
                }
                continue;
            }
            if (pipeDelimited && !t.startsWith("|")) continue;
            List<String> vals = splitTabularRow(t);
            if (vals.size() < 3) continue;

            String selectType = valueByHeader(headers, vals, "select_type");
            String table = emptyAsNull(valueByHeader(headers, vals, "table"));
            String accessType = emptyAsNull(valueByHeader(headers, vals, "type"));
            String possibleKeys = emptyAsNull(valueByHeader(headers, vals, "possible_keys"));
            String key = emptyAsNull(valueByHeader(headers, vals, "key"));
            Long rows = parseLongOrNull(valueByHeader(headers, vals, "rows"));
            Double filtered = parseDoubleOrNull(valueByHeader(headers, vals, "filtered"));
            String extra = emptyAsNull(valueByHeader(headers, vals, "extra"));

            nodes.add(new PlanNode(
                    selectType != null && !selectType.isBlank() ? selectType : "SELECT",
                    table, accessType, key, possibleKeys, rows, null, extra,
                    null, null, filtered, null, false));
        }

        List<DiagnosticFinding> findings = diagnosePlanNodes(nodes);
        return new ParsedExplainReport(
                nodes.isEmpty() ? ExplainFormat.UNKNOWN : ExplainFormat.MYSQL_TABLE,
                nodes, findings, Collections.emptyList());
    }

    private static ParsedExplainReport parseMysqlVerticalExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<PlanNode> nodes = new ArrayList<>();
        Map<String, String> current = null;

        for (String line : lines) {
            String t = line.trim();
            if (MYSQL_VERTICAL_HEADER.matcher(t).find()) {
                if (current != null && !current.isEmpty()) {
                    PlanNode node = buildMysqlRowNode(current);
                    if (node != null) nodes.add(node);
                }
                current = new LinkedHashMap<>();
                continue;
            }
            if (current == null || t.isEmpty()) continue;
            int colon = t.indexOf(':');
            if (colon <= 0) continue;
            String k = t.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String v = t.substring(colon + 1).trim();
            current.put(k, v);
        }
        if (current != null && !current.isEmpty()) {
            PlanNode node = buildMysqlRowNode(current);
            if (node != null) nodes.add(node);
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("No MySQL \\G vertical EXPLAIN rows found."));
        }
        return new ParsedExplainReport(ExplainFormat.MYSQL_VERTICAL, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    @Nullable
    private static PlanNode buildMysqlRowNode(@NotNull Map<String, String> fields) {
        if (!fields.containsKey("select_type") && !fields.containsKey("table") && !fields.containsKey("type")) {
            return null;
        }
        String selectType = emptyAsNull(fields.get("select_type"));
        String table = emptyAsNull(fields.get("table"));
        String accessType = emptyAsNull(fields.get("type"));
        String possibleKeys = emptyAsNull(fields.get("possible_keys"));
        String key = emptyAsNull(fields.get("key"));
        Long rows = parseLongOrNull(fields.get("rows"));
        Double filtered = parseDoubleOrNull(fields.get("filtered"));
        String extra = emptyAsNull(fields.get("extra"));
        return new PlanNode(
                selectType != null ? selectType : "SELECT",
                table, accessType, key, possibleKeys, rows, null, extra,
                null, null, filtered, null, false);
    }

    private static ParsedExplainReport parseMysqlTreeExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<PlanNode> nodes = new ArrayList<>();
        for (String line : lines) {
            Matcher m = MYSQL_TREE_LINE.matcher(line);
            String desc = null;
            Double cost = null;
            Long estRows = null;
            Long actualRows = null;
            Long loops = null;
            if (m.matches()) {
                desc = m.group(1).trim();
                cost = parseDoubleOrNull(m.group(2));
                estRows = parseApproxLongOrNull(m.group(3));
                Long actSingle = parseApproxLongOrNull(m.group(4));
                loops = parseLongOrNull(m.group(5));
                if (actSingle != null) {
                    actualRows = actSingle * (loops != null && loops > 0 ? loops : 1L);
                }
            } else {
                Matcher never = MYSQL_TREE_NEVER_EXEC.matcher(line);
                if (never.matches()) {
                    desc = never.group(1).trim();
                }
            }
            if (desc == null || desc.isEmpty()) continue;

            String lower = desc.toLowerCase(Locale.ROOT);
            String op = desc;
            int colon = desc.indexOf(':');
            if (colon > 0) {
                op = desc.substring(0, colon).trim();
            } else {
                int onIdx = lower.indexOf(" on ");
                if (onIdx > 0) op = desc.substring(0, onIdx).trim();
            }

            String table = null;
            String key = null;
            Matcher tblMatcher = MYSQL_TREE_ON_TABLE.matcher(desc);
            if (tblMatcher.find()) {
                table = stripQuotes(tblMatcher.group(1));
                key = stripQuotes(tblMatcher.group(2));
            }

            String accessType = null;
            StringBuilder extra = new StringBuilder();
            if (lower.startsWith("table scan on") && !"<temporary>".equalsIgnoreCase(table)) {
                accessType = "ALL";
            } else if (lower.startsWith("index scan on") || lower.startsWith("covering index scan on")) {
                accessType = "index";
            } else if (lower.contains("index lookup") || lower.contains("index range scan")) {
                accessType = "ref";
            }
            if (lower.startsWith("sort")) {
                extra.append("Using filesort");
            }
            if (lower.contains("temporary") || lower.startsWith("materialize")) {
                if (extra.length() > 0) extra.append("; ");
                extra.append("Using temporary");
            }
            if (lower.contains("block nested loop") || lower.contains("join buffer")) {
                if (extra.length() > 0) extra.append("; ");
                extra.append("Using join buffer");
            }

            nodes.add(new PlanNode(
                    op, table, accessType, key, null, estRows, cost,
                    extra.length() > 0 ? extra.toString() : null,
                    actualRows, loops, null, null, false));
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
        }
        return new ParsedExplainReport(ExplainFormat.MYSQL_TREE, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static ParsedExplainReport parseMysqlJsonExplain(@NotNull String json) {
        String strictError = strictJsonError(json);
        if (strictError != null) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("Malformed MySQL EXPLAIN JSON: " + strictError));
        }
        List<PlanNode> nodes = new ArrayList<>();
        // Lightweight scan for each "table": { ... } object block in MySQL EXPLAIN FORMAT=JSON
        int searchFrom = 0;
        while (searchFrom < json.length()) {
            int idx = json.indexOf("\"table_name\"", searchFrom);
            if (idx < 0) break;
            int objStart = findEnclosingObjectStart(json, idx);
            if (objStart < 0) break;
            int objEnd = findMatchingBrace(json, objStart);
            if (objEnd < 0) {
                return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                        Collections.singletonList("Malformed MySQL EXPLAIN JSON: unbalanced braces."));
            }
            String block = json.substring(objStart, objEnd + 1);
            Map<String, String> fields = extractTopLevelJsonFields(block);
            String tableName = fields.get("table_name");
            String accessType = fields.get("access_type");
            String key = fields.get("key");
            String possibleKeys = normalizeJsonStringArray(fields.get("possible_keys"));
            Long rows = parseLongOrNull(fields.get("rows_examined_per_scan"));
            if (rows == null) rows = parseLongOrNull(fields.get("rows_produced_per_join"));
            Double filtered = parseDoubleOrNull(fields.get("filtered"));
            StringBuilder extra = new StringBuilder();
            if ("true".equalsIgnoreCase(fields.get("using_filesort"))) {
                extra.append("Using filesort");
            }
            if ("true".equalsIgnoreCase(fields.get("using_temporary_table"))) {
                if (extra.length() > 0) extra.append("; ");
                extra.append("Using temporary");
            }
            if ("true".equalsIgnoreCase(fields.get("using_join_buffer"))) {
                if (extra.length() > 0) extra.append("; ");
                extra.append("Using join buffer");
            }
            nodes.add(new PlanNode("table_scan", tableName, accessType, key, possibleKeys, rows, null,
                    extra.length() > 0 ? extra.toString() : null,
                    null, null, filtered, null, false));
            searchFrom = objEnd + 1;
        }
        // Also detect outer ordering_operation / grouping_operation filesort/temp flags in JSON
        if (json.contains("\"using_filesort\"") && json.matches("(?s).*\"using_filesort\"\\s*:\\s*true.*")) {
            boolean already = nodes.stream().anyMatch(n -> n.extra != null && n.extra.contains("Using filesort"));
            if (!already) {
                nodes.add(new PlanNode("ordering_operation", null, null, null, null, null, null, "Using filesort"));
            }
        }
        if (json.contains("\"using_temporary_table\"") && json.matches("(?s).*\"using_temporary_table\"\\s*:\\s*true.*")) {
            boolean already = nodes.stream().anyMatch(n -> n.extra != null && n.extra.contains("Using temporary"));
            if (!already) {
                nodes.add(new PlanNode("grouping_operation", null, null, null, null, null, null, "Using temporary"));
            }
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("No MySQL EXPLAIN JSON table nodes found."));
        }
        return new ParsedExplainReport(ExplainFormat.MYSQL_JSON, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static ParsedExplainReport parsePostgresJsonExplain(@NotNull String json) {
        String strictError = strictJsonError(json);
        if (strictError != null) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("Malformed PostgreSQL EXPLAIN JSON: " + strictError));
        }
        List<PlanNode> nodes = new ArrayList<>();
        int searchFrom = 0;
        while (searchFrom < json.length()) {
            int idx = json.indexOf("\"Node Type\"", searchFrom);
            if (idx < 0) break;
            int objStart = findEnclosingObjectStart(json, idx);
            if (objStart < 0) break;
            int objEnd = findMatchingBrace(json, objStart);
            if (objEnd < 0) {
                return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                        Collections.singletonList("Malformed PostgreSQL EXPLAIN JSON: unbalanced braces."));
            }
            String block = json.substring(objStart, objEnd + 1);
            Map<String, String> fields = extractTopLevelJsonFields(block);
            String op = fields.get("Node Type");
            if (op != null && !op.isBlank()) {
                String table = fields.get("Relation Name");
                String key = fields.get("Index Name");
                Double totalCost = parseDoubleOrNull(fields.get("Total Cost"));
                Long estRows = parseLongOrNull(fields.get("Plan Rows"));
                Long actSingle = parseLongOrNull(fields.get("Actual Rows"));
                Long loops = parseLongOrNull(fields.get("Actual Loops"));
                Long actualRows = actSingle != null ? actSingle * (loops != null && loops > 0 ? loops : 1L) : null;
                Long rowsRemoved = readPgRowsRemoved(fields);
                String sortSpaceType = fields.get("Sort Space Type");
                String sortMethod = fields.get("Sort Method");
                boolean diskSpill = "Disk".equalsIgnoreCase(sortSpaceType)
                        || (sortMethod != null && sortMethod.toLowerCase(Locale.ROOT).contains("disk:"));
                Long hashBatches = parseLongOrNull(fields.get("Hash Batches"));
                if (hashBatches != null && hashBatches > 1L) diskSpill = true;

                String accessType = isPgSeqScan(op) ? "ALL" : (isPgIndexScan(op) ? "ref" : null);
                String extra = ("Sort".equalsIgnoreCase(op) || "Incremental Sort".equalsIgnoreCase(op))
                        ? "Using filesort" : null;
                nodes.add(new PlanNode(op, table, accessType, key, null, estRows, totalCost, extra,
                        actualRows, loops, null, rowsRemoved, diskSpill));
            }
            searchFrom = idx + "\"Node Type\"".length();
        }
        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList("No PostgreSQL EXPLAIN JSON plan nodes found."));
        }
        return new ParsedExplainReport(ExplainFormat.POSTGRESQL_JSON, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static ParsedExplainReport parsePostgresTextExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<PlanNode> nodes = new ArrayList<>();
        for (String line : lines) {
            Matcher m = PG_NODE_PATTERN.matcher(line);
            if (m.find()) {
                String op = m.group(1).replaceAll("\\s+", " ").trim();
                String idxName = m.group(2);
                String tableName = m.group(3);
                Double totalCost = parseDoubleOrNull(m.group(5));
                Long rows = parseLongOrNull(m.group(6));
                Long actSingle = parseLongOrNull(m.group(8));
                Long loops = parseLongOrNull(m.group(9));
                Long actualRows = actSingle != null ? actSingle * (loops != null && loops > 0 ? loops : 1L) : null;
                String accessType = isPgSeqScan(op) ? "ALL" : (isPgIndexScan(op) ? "ref" : null);
                String extra = ("Sort".equalsIgnoreCase(op) || "Incremental Sort".equalsIgnoreCase(op))
                        ? "Using filesort" : null;
                nodes.add(new PlanNode(op, tableName, accessType, idxName, null, rows, totalCost, extra,
                        actualRows, loops, null, null, false));
                continue;
            }
            if (!nodes.isEmpty()) {
                int lastIdx = nodes.size() - 1;
                PlanNode prev = nodes.get(lastIdx);
                Matcher removedMatcher = PG_ROWS_REMOVED_PATTERN.matcher(line);
                if (removedMatcher.find()) {
                    Long removed = parseLongOrNull(removedMatcher.group(1));
                    if (removed != null) {
                        nodes.set(lastIdx, new PlanNode(
                                prev.operation, prev.tableName, prev.accessType, prev.chosenKey, prev.possibleKeys,
                                prev.estimatedRows, prev.estimatedCost, prev.extra, prev.actualRows, prev.loops,
                                prev.filteredPercent, addRowsRemoved(prev.rowsRemovedByFilter, removed), prev.diskSpill));
                    }
                    continue;
                }
                boolean spill = PG_DISK_SORT_PATTERN.matcher(line).find();
                if (!spill) {
                    Matcher batchMatcher = PG_HASH_BATCHES_PATTERN.matcher(line);
                    if (batchMatcher.find()) {
                        Long batches = parseLongOrNull(batchMatcher.group(1));
                        if (batches != null && batches > 1L) spill = true;
                    }
                }
                if (spill && !prev.diskSpill) {
                    nodes.set(lastIdx, new PlanNode(
                            prev.operation, prev.tableName, prev.accessType, prev.chosenKey, prev.possibleKeys,
                            prev.estimatedRows, prev.estimatedCost, prev.extra, prev.actualRows, prev.loops,
                            prev.filteredPercent, prev.rowsRemovedByFilter, true));
                }
            }
        }
        return new ParsedExplainReport(ExplainFormat.POSTGRESQL_TEXT, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static ParsedExplainReport parseOracleXplanExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<String> headers = null;
        List<PlanNode> nodes = new ArrayList<>();

        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("---") || t.startsWith("+---")) continue;
            if (!t.startsWith("|")) continue;
            List<String> cols = splitTabularRow(t);
            if (headers == null) {
                List<String> lower = new ArrayList<>();
                for (String c : cols) lower.add(c.toLowerCase(Locale.ROOT));
                boolean hasId = lower.contains("id");
                boolean hasOp = lower.contains("operation");
                boolean hasNameOrCost = lower.contains("name")
                        || lower.stream().anyMatch(h -> h.startsWith("cost"));
                if (hasId && hasOp && hasNameOrCost) {
                    headers = lower;
                }
                continue;
            }
            if (cols.size() < 2) continue;
            String opRaw = valueByHeader(headers, cols, "operation");
            if (opRaw == null || opRaw.isBlank()) continue;
            String op = opRaw.replaceAll("\\s+", " ").trim();
            String up = op.toUpperCase(Locale.ROOT);
            String name = emptyAsNull(valueByHeader(headers, cols, "name"));
            Long rows = parseScaledLongOrNull(valueByHeader(headers, cols, "rows"));
            if (rows == null) rows = parseScaledLongOrNull(valueByHeader(headers, cols, "e-rows"));
            Long actualRows = parseScaledLongOrNull(valueByHeader(headers, cols, "a-rows"));
            Double cost = parseOracleCostOrNull(valueByHeaderPrefix(headers, cols, "cost"));
            String tempSpc = emptyAsNull(valueByHeader(headers, cols, "tempspc"));
            boolean diskSpill = tempSpc != null;

            String accessType = null;
            String table = null;
            String key = null;
            StringBuilder extra = new StringBuilder();
            if (up.contains("TABLE ACCESS FULL")) {
                if (!"DUAL".equalsIgnoreCase(name)) {
                    accessType = "ALL";
                }
                table = name;
            } else if (up.contains("INDEX FULL SCAN") || up.contains("INDEX FAST FULL SCAN")) {
                accessType = "index";
                key = name;
            } else if (up.contains("INDEX UNIQUE SCAN") || up.contains("INDEX RANGE SCAN")
                    || up.contains("INDEX SKIP SCAN")) {
                accessType = "ref";
                key = name;
            } else if (up.contains("TABLE ACCESS")) {
                accessType = "ref";
                table = name;
            } else {
                table = name;
            }
            if (up.startsWith("SORT ")) {
                extra.append("Using filesort");
            }
            if (up.contains("TEMP TABLE")) {
                if (extra.length() > 0) extra.append("; ");
                extra.append("Using temporary");
            }
            // Skip repeating high-row warning on top-level SELECT STATEMENT wrapper if table children exist
            if ("SELECT STATEMENT".equals(up)) {
                nodes.add(new PlanNode(op, null, null, null, null, null, cost, null));
            } else {
                nodes.add(new PlanNode(op, table, accessType, key, null, rows, cost,
                        extra.length() > 0 ? extra.toString() : null,
                        actualRows, null, null, null, diskSpill));
            }
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
        }
        return new ParsedExplainReport(ExplainFormat.ORACLE_XPLAN, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static ParsedExplainReport parsePostgresYamlExplain(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<PlanNode> nodes = new ArrayList<>();
        Map<String, String> current = null;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (trimmed.startsWith("- ")) {
                trimmed = trimmed.substring(2).trim();
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) continue;
            String key = trimmed.substring(0, colon).trim();
            String val = stripYamlQuotes(trimmed.substring(colon + 1).trim());
            if ("Node Type".equals(key)) {
                if (current != null && current.containsKey("Node Type")) {
                    nodes.add(buildPgYamlNode(current));
                }
                current = new LinkedHashMap<>();
                current.put(key, val);
            } else if (current != null && !val.isEmpty()) {
                current.put(key, val);
            }
        }
        if (current != null && current.containsKey("Node Type")) {
            nodes.add(buildPgYamlNode(current));
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
        }
        return new ParsedExplainReport(ExplainFormat.POSTGRESQL_YAML, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    @NotNull
    private static PlanNode buildPgYamlNode(@NotNull Map<String, String> fields) {
        String op = fields.getOrDefault("Node Type", "Plan");
        String table = emptyAsNull(fields.get("Relation Name"));
        String key = emptyAsNull(fields.get("Index Name"));
        Double totalCost = parseDoubleOrNull(fields.get("Total Cost"));
        Long estRows = parseApproxLongOrNull(fields.get("Plan Rows"));
        Long actSingle = parseApproxLongOrNull(fields.get("Actual Rows"));
        Long loops = parseLongOrNull(fields.get("Actual Loops"));
        Long actualRows = actSingle != null ? actSingle * (loops != null && loops > 0 ? loops : 1L) : null;
        Long rowsRemoved = readPgRowsRemoved(fields);
        String sortMethod = fields.get("Sort Method");
        boolean diskSpill = "Disk".equalsIgnoreCase(fields.get("Sort Space Type"))
                || (sortMethod != null && sortMethod.toLowerCase(Locale.ROOT).contains("disk:"));
        Long hashBatches = parseLongOrNull(fields.get("Hash Batches"));
        if (hashBatches != null && hashBatches > 1L) diskSpill = true;

        String accessType = isPgSeqScan(op) ? "ALL" : (isPgIndexScan(op) ? "ref" : null);
        String extra = ("Sort".equalsIgnoreCase(op) || "Incremental Sort".equalsIgnoreCase(op))
                ? "Using filesort" : null;
        return new PlanNode(op, table, accessType, key, null, estRows, totalCost, extra,
                actualRows, loops, null, rowsRemoved, diskSpill);
    }

    @NotNull
    private static String stripYamlQuotes(@NotNull String raw) {
        String s = raw.trim();
        if (s.startsWith("\"") || s.startsWith("'")) {
            char q = s.charAt(0);
            StringBuilder sb = new StringBuilder();
            boolean closed = false;
            int i = 1;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (q == '"' && c == '\\' && i < s.length()) {
                    char esc = s.charAt(i++);
                    if (esc == '"' || esc == '\\') sb.append(esc);
                    else sb.append('\\').append(esc);
                } else if (q == '\'' && c == '\'' && i < s.length() && s.charAt(i) == '\'') {
                    sb.append('\'');
                    i++;
                } else if (c == q) {
                    closed = true;
                    break;
                } else {
                    sb.append(c);
                }
            }
            if (closed) return sb.toString();
            return s;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c == '#' || c == '!') && (i == 0 || Character.isWhitespace(s.charAt(i - 1)))) {
                return s.substring(0, i).trim();
            }
        }
        return s;
    }

    private static Long readPgRowsRemoved(@NotNull Map<String, String> fields) {
        Long result = null;
        for (String key : new String[]{
                "Rows Removed by Filter", "Rows Removed by Join Filter", "Rows Removed by Index Recheck"}) {
            Long removed = parseApproxLongOrNull(fields.get(key));
            if (removed != null) result = addRowsRemoved(result, removed);
        }
        return result;
    }

    @Nullable
    private static Long addRowsRemoved(@Nullable Long current, @NotNull Long extra) {
        if (extra <= 0) return current;
        if (current == null) return extra;
        long sum = current + extra;
        return sum < current ? Long.MAX_VALUE : sum;
    }

    @Nullable
    private static String normalizeJsonStringArray(@Nullable String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (!s.startsWith("[")) return s;
        if (!s.endsWith("]")) return null;
        List<String> items = new ArrayList<>();
        int i = 1;
        int end = s.length() - 1;
        while (i < end) {
            while (i < end && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ',')) i++;
            if (i >= end) break;
            if (s.charAt(i) == '"') {
                int strEnd = findJsonStringEnd(s, i);
                if (strEnd < 0 || strEnd > end) return null;
                items.add(s.substring(i + 1, strEnd));
                i = strEnd + 1;
            } else {
                int start = i;
                while (i < end && s.charAt(i) != ',') i++;
                String token = s.substring(start, i).trim();
                if (!token.isEmpty()) items.add(token);
            }
        }
        return items.isEmpty() ? null : String.join(", ", items);
    }

    private static ParsedExplainReport parseSqliteQueryPlan(@NotNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<PlanNode> nodes = new ArrayList<>();

        for (String line : lines) {
            String detail = null;
            Matcher treeM = SQLITE_TREE_LINE.matcher(line);
            if (treeM.matches()) {
                detail = treeM.group(1).trim();
            } else {
                Matcher legM = SQLITE_LEGACY_LINE.matcher(line);
                if (legM.matches()) {
                    detail = legM.group(1).trim();
                }
            }
            if (detail == null || detail.isEmpty()) continue;

            String up = detail.toUpperCase(Locale.ROOT);
            Matcher ss = SQLITE_SCAN_SEARCH.matcher(detail);
            if (ss.matches()) {
                String verb = ss.group(1).toUpperCase(Locale.ROOT);
                String table = stripQuotes(ss.group(2));
                String rest = ss.group(3) != null ? ss.group(3) : "";
                String restUp = rest.toUpperCase(Locale.ROOT);
                Matcher idxM = SQLITE_USING_INDEX.matcher(rest);
                String key = idxM.find() ? stripQuotes(idxM.group(2)) : null;
                boolean isSpecialTarget = table != null && (table.equalsIgnoreCase("CONSTANT")
                        || table.equalsIgnoreCase("SUBQUERY") || table.equalsIgnoreCase("DUAL"));

                String accessType;
                if ("SCAN".equals(verb)) {
                    if (isSpecialTarget) {
                        accessType = null;
                    } else if (key != null || restUp.contains("USING COVERING INDEX") || restUp.contains("USING INDEX")) {
                        accessType = "index";
                    } else {
                        accessType = "ALL";
                    }
                } else {
                    accessType = "ref";
                }
                nodes.add(new PlanNode(verb, table, accessType, key, null, null, null, null));
                continue;
            }

            if (up.startsWith("USE TEMP B-TREE FOR")) {
                String extra = up.contains("ORDER BY") ? "Using filesort" : "Using temporary";
                nodes.add(new PlanNode(detail, null, null, null, null, null, null, extra));
            } else if (up.contains("USING TEMP B-TREE")) {
                String extra = up.contains("ORDER BY") ? "Using filesort" : "Using temporary";
                nodes.add(new PlanNode(detail, null, null, null, null, null, null, extra));
            } else if (up.startsWith("MATERIALIZE ") || up.startsWith("COMPOUND ")) {
                nodes.add(new PlanNode(detail, null, null, null, null, null, null,
                        up.startsWith("MATERIALIZE ") ? "Using temporary" : null));
            }
        }

        if (nodes.isEmpty()) {
            return new ParsedExplainReport(ExplainFormat.UNKNOWN, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList());
        }
        return new ParsedExplainReport(ExplainFormat.SQLITE_QUERY_PLAN, nodes, diagnosePlanNodes(nodes), Collections.emptyList());
    }

    private static boolean isPgSeqScan(@NotNull String op) {
        return "Seq Scan".equalsIgnoreCase(op) || "Parallel Seq Scan".equalsIgnoreCase(op);
    }

    private static boolean isPgIndexScan(@NotNull String op) {
        return "Index Scan".equalsIgnoreCase(op)
                || "Index Scan Backward".equalsIgnoreCase(op)
                || "Index Only Scan".equalsIgnoreCase(op)
                || "Parallel Index Scan".equalsIgnoreCase(op)
                || "Parallel Index Only Scan".equalsIgnoreCase(op);
    }

    private static List<DiagnosticFinding> diagnosePlanNodes(@NotNull List<PlanNode> nodes) {
        List<DiagnosticFinding> findings = new ArrayList<>();
        for (PlanNode n : nodes) {
            String target = n.tableName != null ? " on table '" + n.tableName + "'" : "";
            if ("ALL".equalsIgnoreCase(n.accessType) || isPgSeqScan(n.operation)) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_FULL_TABLE_SCAN,
                        Severity.WARNING,
                        "Full table scan detected" + target + (n.estimatedRows != null ? " (est. rows=" + n.estimatedRows + ")" : ""),
                        "Add or align an index matching the WHERE / JOIN predicates.",
                        null
                ));
            } else if ("index".equalsIgnoreCase(n.accessType)) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_FULL_INDEX_SCAN,
                        Severity.WEAK_WARNING,
                        "Full index scan (type=index) detected" + target,
                        "Narrow predicates or adjust composite index column order so lookup uses ref/range.",
                        null
                ));
            }
            if (n.operation.toUpperCase(Locale.ROOT).contains("CARTESIAN")) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_CARTESIAN_JOIN,
                        Severity.WARNING,
                        "Cartesian join (" + n.operation + ") detected" + target,
                        "Verify JOIN predicates are not missing or overly broad.",
                        null
                ));
            }
            if (n.chosenKey == null && n.possibleKeys != null && !"NULL".equalsIgnoreCase(n.possibleKeys)) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_NO_INDEX_CHOSEN,
                        Severity.WARNING,
                        "Optimizer chose no index (key=NULL)" + target + " despite possible_keys=" + n.possibleKeys,
                        "Check for implicit type conversion, low selectivity, stale table statistics, or functions on columns.",
                        null
                ));
            }
            if (n.extra != null) {
                String lowerExtra = n.extra.toLowerCase(Locale.ROOT);
                if (lowerExtra.contains("using filesort")) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.PLAN_USING_FILESORT,
                            Severity.WARNING,
                            "External/filesort operation detected" + target,
                            "Align an index with the WHERE + ORDER BY columns to eliminate filesort.",
                            null
                    ));
                }
                if (lowerExtra.contains("using temporary")) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.PLAN_USING_TEMPORARY,
                            Severity.WARNING,
                            "Temporary table creation detected" + target,
                            "Align GROUP BY / DISTINCT / ORDER BY columns with an existing index.",
                            null
                    ));
                }
                if (lowerExtra.contains("join buffer")) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.PLAN_USING_JOIN_BUFFER,
                            Severity.WARNING,
                            "Block nested-loop / join buffer detected" + target,
                            "Add an index on the inner table's JOIN key column.",
                            null
                    ));
                }
            }
            if (n.diskSpill) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_DISK_SPILL,
                        Severity.WARNING,
                        "Operator '" + n.operation + "' spilled to disk" + target,
                        "Add a covering/ordered index to avoid disk sort/hash spill, or reduce intermediate row volume.",
                        null
                ));
            }
            if (n.rowsRemovedByFilter != null && n.rowsRemovedByFilter >= HIGH_PLAN_ROWS_THRESHOLD) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_HIGH_FILTER_DISCARD,
                        Severity.WARNING,
                        "High row discard after scan (" + n.rowsRemovedByFilter + " rows removed by filter)" + target,
                        "Push filter columns into a composite index so non-matching rows are pruned before table fetch.",
                        null
                ));
            } else if (n.filteredPercent != null && n.filteredPercent <= 10.0
                    && n.estimatedRows != null && n.estimatedRows >= HIGH_PLAN_ROWS_THRESHOLD) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_HIGH_FILTER_DISCARD,
                        Severity.WEAK_WARNING,
                        "Low filter selectivity (filtered=" + n.filteredPercent + "% on " + n.estimatedRows + " rows)" + target,
                        "Add or reorder composite index columns to narrow scanned rows earlier.",
                        null
                ));
            }
            if (n.estimatedRows != null && n.actualRows != null) {
                long est = Math.max(1L, n.estimatedRows);
                long act = n.actualRows;
                long maxVal = Math.max(est, act);
                if (maxVal >= 1000L && (act >= est * 10L || (act > 0 && est >= act * 10L) || (act == 0 && est >= 1000L))) {
                    findings.add(new DiagnosticFinding(
                            RuleCode.PLAN_CARDINALITY_SKEW,
                            Severity.WARNING,
                            "Optimizer cardinality skew on '" + n.operation + "'" + target
                                    + " (estimated=" + n.estimatedRows + ", actual=" + n.actualRows + ")",
                            "Refresh table statistics (ANALYZE TABLE / VACUUM ANALYZE) or review correlated column histograms.",
                            null
                    ));
                }
            }
            if (n.estimatedRows != null && n.estimatedRows >= HIGH_PLAN_ROWS_THRESHOLD) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_HIGH_ESTIMATED_ROWS,
                        Severity.WEAK_WARNING,
                        "High estimated row scan (" + n.estimatedRows + " rows)" + target,
                        "Verify filter selectivity, pagination bounds, and composite indexes.",
                        null
                ));
            }
            if (n.estimatedCost != null && n.estimatedCost >= HIGH_PG_COST_THRESHOLD) {
                findings.add(new DiagnosticFinding(
                        RuleCode.PLAN_HIGH_COST,
                        Severity.WEAK_WARNING,
                        "High estimated query plan cost (" + n.estimatedCost + ")" + target,
                        "Inspect scan/join operators and add selective indexes.",
                        null
                ));
            }
        }
        return findings;
    }

    private static final class ColumnMatch {
        final DatabaseMetadataModel.TableMetadata table;
        final DatabaseMetadataModel.ColumnMetadata column;
        final SqlLexer.Token colToken;
        final int nextIndex;

        ColumnMatch(DatabaseMetadataModel.TableMetadata table, DatabaseMetadataModel.ColumnMetadata column,
                    SqlLexer.Token colToken, int nextIndex) {
            this.table = table;
            this.column = column;
            this.colToken = colToken;
            this.nextIndex = nextIndex;
        }
    }

    @Nullable
    private static ColumnMatch matchColumnAt(List<SqlLexer.Token> tokens, int idx, int limit,
                                             Map<String, DatabaseMetadataModel.TableMetadata> tableByQual,
                                             List<DatabaseMetadataModel.TableMetadata> resolvedTables) {
        if (idx >= limit) return null;
        SqlLexer.Token t = tokens.get(idx);
        if (!t.isIdent()) return null;
        if (t.kind == SqlLexer.Kind.WORD && SQL_KEYWORDS_NOT_FUNCTIONS.contains(t.upper())) return null;

        // Qualified: qual.col
        if (idx + 2 < limit && tokens.get(idx + 1).isPunct(".") && tokens.get(idx + 2).isIdent()) {
            DatabaseMetadataModel.TableMetadata tm = tableByQual.get(LocalSchemaModel.normalizeIdentifier(t.unquoted));
            if (tm != null) {
                SqlLexer.Token colTok = tokens.get(idx + 2);
                DatabaseMetadataModel.ColumnMetadata cm = tm.findColumn(colTok.unquoted);
                if (cm != null) {
                    return new ColumnMatch(tm, cm, colTok, idx + 3);
                }
            }
            return null;
        }

        // Unqualified: skip if immediately preceded by '.' or followed by '(' (function call)
        if (idx > 0 && tokens.get(idx - 1).isPunct(".")) return null;
        if (idx + 1 < limit && tokens.get(idx + 1).isPunct("(")) return null;

        DatabaseMetadataModel.TableMetadata matchedTable = null;
        DatabaseMetadataModel.ColumnMetadata matchedCol = null;
        for (DatabaseMetadataModel.TableMetadata tm : resolvedTables) {
            DatabaseMetadataModel.ColumnMetadata cm = tm.findColumn(t.unquoted);
            if (cm != null) {
                if (matchedTable != null) return null; // ambiguous across tables
                matchedTable = tm;
                matchedCol = cm;
            }
        }
        return matchedTable != null ? new ColumnMatch(matchedTable, matchedCol, t, idx + 1) : null;
    }

    private static boolean hasAnyKeyOrIndex(@NotNull DatabaseMetadataModel.TableMetadata table) {
        return !table.primaryKeyColumns.isEmpty() || !table.indexes.isEmpty();
    }

    private static boolean isLeadingIndexedColumn(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                  @NotNull String normalizedCol) {
        if (!table.primaryKeyColumns.isEmpty()
                && table.primaryKeyColumns.get(0).normalizedName.equals(normalizedCol)) {
            return true;
        }
        for (DatabaseMetadataModel.IndexMetadata idx : table.indexes) {
            if (!idx.columns.isEmpty()
                    && LocalSchemaModel.normalizeIdentifier(idx.columns.get(0)).equals(normalizedCol)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isColumnInAnyIndex(@NotNull DatabaseMetadataModel.TableMetadata table,
                                              @NotNull String normalizedCol) {
        for (DatabaseMetadataModel.ColumnMetadata pk : table.primaryKeyColumns) {
            if (pk.normalizedName.equals(normalizedCol)) return true;
        }
        for (DatabaseMetadataModel.IndexMetadata idx : table.indexes) {
            for (String c : idx.columns) {
                if (LocalSchemaModel.normalizeIdentifier(c).equals(normalizedCol)) return true;
            }
        }
        return false;
    }

    @Nullable
    private static DatabaseMetadataModel.IndexMetadata findViolatedCompositeIndex(
            @NotNull DatabaseMetadataModel.TableMetadata table,
            @NotNull Set<String> filteredCols) {
        if (table.primaryKeyColumns.size() > 1) {
            String firstPk = table.primaryKeyColumns.get(0).normalizedName;
            if (!filteredCols.contains(firstPk)) {
                for (int i = 1; i < table.primaryKeyColumns.size(); i++) {
                    if (filteredCols.contains(table.primaryKeyColumns.get(i).normalizedName)) {
                        List<String> pkNames = new ArrayList<>();
                        for (DatabaseMetadataModel.ColumnMetadata c : table.primaryKeyColumns) pkNames.add(c.name);
                        return new DatabaseMetadataModel.IndexMetadata("PRIMARY", pkNames, true);
                    }
                }
            }
        }
        for (DatabaseMetadataModel.IndexMetadata idx : table.indexes) {
            if (idx.columns.size() < 2) continue;
            String lead = LocalSchemaModel.normalizeIdentifier(idx.columns.get(0));
            if (filteredCols.contains(lead)) continue;
            for (int i = 1; i < idx.columns.size(); i++) {
                if (filteredCols.contains(LocalSchemaModel.normalizeIdentifier(idx.columns.get(i)))) {
                    return idx;
                }
            }
        }
        return null;
    }

    @Nullable
    private static String extractColumnFromFuncArgs(List<SqlLexer.Token> tokens, int from, int to) {
        for (int i = from; i < to; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isIdent() && !(t.kind == SqlLexer.Kind.WORD
                    && (SQL_KEYWORDS_NOT_FUNCTIONS.contains(t.upper())
                    || NON_COLUMN_FUNC_ARG_KEYWORDS.contains(t.upper())))) {
                if (i + 2 < to && tokens.get(i + 1).isPunct(".") && tokens.get(i + 2).isIdent()) {
                    return t.unquoted + "." + tokens.get(i + 2).unquoted;
                }
                if (i + 1 < to && tokens.get(i + 1).isPunct("(")) continue;
                return t.unquoted;
            }
        }
        return null;
    }

    private static boolean isComparisonOrLike(SqlLexer.Token tok) {
        return tok.isOperator("=") || tok.isOperator("!=") || tok.isOperator("<>")
                || tok.isOperator("<") || tok.isOperator("<=") || tok.isOperator(">") || tok.isOperator(">=")
                || tok.isKeyword("LIKE") || tok.isKeyword("ILIKE") || tok.isKeyword("IN") || tok.isKeyword("BETWEEN");
    }

    private static boolean hasRowBoundKeyword(List<SqlLexer.Token> tokens) {
        for (SqlLexer.Token t : tokens) {
            if (t.isKeyword("LIMIT") || t.isKeyword("FETCH") || t.isKeyword("ROWNUM") || t.isKeyword("TOP")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAggregateOnlySelect(List<SqlLexer.Token> tokens) {
        int selectIdx = findTopLevelKeyword(tokens, 0, "SELECT");
        int fromIdx = findTopLevelKeyword(tokens, Math.max(0, selectIdx + 1), "FROM");
        if (selectIdx < 0 || fromIdx <= selectIdx + 1) return false;
        int depth = 0;
        boolean foundAgg = false;
        for (int i = selectIdx + 1; i < fromIdx; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) { depth++; continue; }
            if (t.isPunct(")")) { if (depth > 0) depth--; continue; }
            if (depth > 0) continue;
            if (t.kind == SqlLexer.Kind.WORD && AGGREGATE_FUNCTIONS.contains(t.upper())
                    && i + 1 < fromIdx && tokens.get(i + 1).isPunct("(")) {
                foundAgg = true;
                continue;
            }
            if (t.isKeyword("AS") || t.isPunct(",") || t.isKeyword("DISTINCT")) continue;
            if (i > selectIdx + 1 && tokens.get(i - 1).isKeyword("AS")) continue;
            // Non-aggregate projection token found
            if (t.isIdent() || t.isOperator("*")) {
                if (i > selectIdx + 1 && tokens.get(i - 1).isPunct(")")) continue; // un-AS'd alias after agg()
                return false;
            }
        }
        return foundAgg;
    }

    private static int findTopLevelKeyword(List<SqlLexer.Token> tokens, int from, String kw) {
        int depth = 0;
        for (int i = from; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isKeyword(kw)) return i;
        }
        return -1;
    }

    private static int findClauseEnd(List<SqlLexer.Token> tokens, int from) {
        int depth = 0;
        for (int i = from; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && (t.isKeyword("WHERE") || t.isKeyword("GROUP") || t.isKeyword("ORDER")
                    || t.isKeyword("HAVING") || t.isKeyword("LIMIT") || t.isKeyword("OFFSET")
                    || t.isKeyword("FETCH") || t.isKeyword("UNION") || t.isKeyword("JOIN")
                    || t.isKeyword("LEFT") || t.isKeyword("RIGHT") || t.isKeyword("INNER")
                    || t.isPunct(";"))) {
                return i;
            }
        }
        return tokens.size();
    }

    private static int findMatchingParen(List<SqlLexer.Token> tokens, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < tokens.size(); i++) {
            if (tokens.get(i).isPunct("(")) depth++;
            else if (tokens.get(i).isPunct(")")) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static List<String> splitTabularRow(@NotNull String line) {
        List<String> out = new ArrayList<>();
        if (line.startsWith("|")) {
            String inner = line.substring(1);
            if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
            for (String part : inner.split("\\|", -1)) {
                out.add(part.trim());
            }
        } else if (line.contains("\t")) {
            for (String part : line.split("\t", -1)) {
                out.add(part.trim());
            }
        } else {
            for (String part : line.split("\\s{2,}")) {
                out.add(part.trim());
            }
        }
        return out;
    }

    @Nullable
    private static String valueByHeader(List<String> headers, List<String> vals, String name) {
        int idx = headers.indexOf(name);
        if (idx < 0 || idx >= vals.size()) return null;
        return vals.get(idx);
    }

    @Nullable
    private static String emptyAsNull(@Nullable String s) {
        if (s == null || s.isBlank() || "NULL".equalsIgnoreCase(s.trim())) return null;
        return s.trim();
    }

    @Nullable
    private static String valueByHeaderPrefix(List<String> headers, List<String> vals, String prefix) {
        for (int i = 0; i < headers.size() && i < vals.size(); i++) {
            if (headers.get(i).startsWith(prefix)) return vals.get(i);
        }
        return null;
    }

    @Nullable
    private static String stripQuotes(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if ((s.startsWith("`") && s.endsWith("`")) || (s.startsWith("\"") && s.endsWith("\""))) {
            return s.length() >= 2 ? s.substring(1, s.length() - 1) : s;
        }
        return s;
    }

    @Nullable
    private static String strictJsonError(@NotNull String s) {
        try {
            new JsonSyntaxParser(s).parseDocument();
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private static final class JsonSyntaxParser {
        private static final int MAX_JSON_DEPTH = 256;
        final String s;
        int i = 0;

        JsonSyntaxParser(String s) {
            this.s = s;
        }

        void parseDocument() {
            skipWs();
            if (i >= s.length()) throw error("empty JSON document");
            parseValue(0);
            skipWs();
            if (i != s.length()) throw error("unexpected trailing content at offset " + i);
        }

        private void parseValue(int depth) {
            if (depth > MAX_JSON_DEPTH) throw error("JSON nesting depth exceeds safe limit (" + MAX_JSON_DEPTH + ")");
            skipWs();
            if (i >= s.length()) throw error("unexpected end of JSON input");
            char c = s.charAt(i);
            if (c == '{') parseObject(depth + 1);
            else if (c == '[') parseArray(depth + 1);
            else if (c == '"') parseString();
            else if (c == 't') expectLiteral("true");
            else if (c == 'f') expectLiteral("false");
            else if (c == 'n') expectLiteral("null");
            else if (c == '-' || (c >= '0' && c <= '9')) parseNumber();
            else throw error("unexpected character '" + c + "' at offset " + i);
        }

        private void parseObject(int depth) {
            i++; // '{'
            skipWs();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return;
            }
            while (true) {
                skipWs();
                if (i >= s.length()) throw error("unterminated JSON object");
                if (s.charAt(i) != '"') throw error("expected quoted key at offset " + i);
                parseString();
                skipWs();
                if (i >= s.length() || s.charAt(i) != ':') throw error("expected ':' at offset " + i);
                i++;
                parseValue(depth);
                skipWs();
                if (i >= s.length()) throw error("unterminated JSON object");
                char c = s.charAt(i);
                if (c == ',') {
                    i++;
                    skipWs();
                    if (i < s.length() && s.charAt(i) == '}') throw error("trailing comma in JSON object at offset " + i);
                    continue;
                }
                if (c == '}') {
                    i++;
                    return;
                }
                throw error("expected ',' or '}' at offset " + i);
            }
        }

        private void parseArray(int depth) {
            i++; // '['
            skipWs();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return;
            }
            while (true) {
                skipWs();
                if (i >= s.length()) throw error("unterminated JSON array");
                if (s.charAt(i) == ']') throw error("trailing comma in JSON array at offset " + i);
                parseValue(depth);
                skipWs();
                if (i >= s.length()) throw error("unterminated JSON array");
                char c = s.charAt(i);
                if (c == ',') {
                    i++;
                    continue;
                }
                if (c == ']') {
                    i++;
                    return;
                }
                throw error("expected ',' or ']' at offset " + i);
            }
        }

        private void parseString() {
            i++; // opening '"'
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return;
                if (c == '\\') {
                    if (i >= s.length()) throw error("unterminated escape sequence in JSON string");
                    char esc = s.charAt(i++);
                    if (esc == '"' || esc == '\\' || esc == '/' || esc == 'b' || esc == 'f'
                            || esc == 'n' || esc == 'r' || esc == 't') {
                        continue;
                    }
                    if (esc == 'u') {
                        if (i + 4 > s.length()) throw error("incomplete unicode escape in JSON string");
                        for (int k = 0; k < 4; k++) {
                            if (Character.digit(s.charAt(i + k), 16) < 0) {
                                throw error("invalid unicode escape in JSON string");
                            }
                        }
                        i += 4;
                        continue;
                    }
                    throw error("invalid JSON escape '\\" + esc + "'");
                }
                if (c < 0x20) throw error("unescaped control character in JSON string at offset " + (i - 1));
            }
            throw error("unterminated JSON string");
        }

        private void parseNumber() {
            if (s.charAt(i) == '-') i++;
            if (i >= s.length()) throw error("incomplete JSON number");
            if (s.charAt(i) == '0') {
                i++;
                if (i < s.length() && Character.isDigit(s.charAt(i))) {
                    throw error("leading zero in JSON number at offset " + i);
                }
            } else if (s.charAt(i) >= '1' && s.charAt(i) <= '9') {
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            } else {
                throw error("invalid JSON number at offset " + i);
            }
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                int fracStart = i;
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                if (i == fracStart) throw error("missing fraction digits in JSON number");
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int expStart = i;
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                if (i == expStart) throw error("missing exponent digits in JSON number");
            }
        }

        private void expectLiteral(String literal) {
            if (!s.startsWith(literal, i)) throw error("invalid JSON literal at offset " + i);
            i += literal.length();
        }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message);
        }
    }

    private static boolean hasBalancedJsonDelimiters(@NotNull String s) {
        Deque<Character> stack = new ArrayDeque<>();
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\' && i + 1 < s.length()) { i++; continue; }
                if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{' || c == '[') stack.push(c);
                else if (c == '}') {
                    if (stack.isEmpty() || stack.pop() != '{') return false;
                } else if (c == ']') {
                    if (stack.isEmpty() || stack.pop() != '[') return false;
                }
            }
        }
        return !inStr && stack.isEmpty();
    }

    private static int findEnclosingObjectStart(@NotNull String s, int pos) {
        int depth = 0;
        boolean inStr = false;
        for (int i = pos - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inStr = !inStr;
                continue;
            }
            if (inStr) continue;
            if (c == '}') depth++;
            else if (c == '{') {
                if (depth == 0) return i;
                depth--;
            }
        }
        return -1;
    }

    @NotNull
    private static Map<String, String> extractTopLevelJsonFields(@NotNull String objBlock) {
        Map<String, String> out = new LinkedHashMap<>();
        int n = objBlock.length();
        int i = 0;
        while (i < n && objBlock.charAt(i) != '{') i++;
        if (i >= n) return out;
        i++; // skip outer '{'

        while (i < n) {
            while (i < n && (Character.isWhitespace(objBlock.charAt(i)) || objBlock.charAt(i) == ',')) i++;
            if (i >= n || objBlock.charAt(i) == '}') break;
            if (objBlock.charAt(i) != '"') { i++; continue; }
            int keyEnd = findJsonStringEnd(objBlock, i);
            if (keyEnd < 0) break;
            String key = objBlock.substring(i + 1, keyEnd);
            i = keyEnd + 1;
            while (i < n && Character.isWhitespace(objBlock.charAt(i))) i++;
            if (i >= n || objBlock.charAt(i) != ':') continue;
            i++; // skip ':'
            while (i < n && Character.isWhitespace(objBlock.charAt(i))) i++;
            if (i >= n) break;

            char vc = objBlock.charAt(i);
            if (vc == '"') {
                int valEnd = findJsonStringEnd(objBlock, i);
                if (valEnd < 0) break;
                out.put(key, objBlock.substring(i + 1, valEnd));
                i = valEnd + 1;
            } else if (vc == '{') {
                int end = findMatchingBrace(objBlock, i);
                if (end < 0) break;
                i = end + 1;
            } else if (vc == '[') {
                int end = findMatchingBracket(objBlock, i);
                if (end < 0) break;
                out.put(key, objBlock.substring(i, end + 1));
                i = end + 1;
            } else {
                int start = i;
                while (i < n && objBlock.charAt(i) != ',' && objBlock.charAt(i) != '}'
                        && !Character.isWhitespace(objBlock.charAt(i))) {
                    i++;
                }
                String rawVal = objBlock.substring(start, i).trim();
                if (!"null".equalsIgnoreCase(rawVal)) {
                    out.put(key, rawVal);
                }
            }
        }
        return out;
    }

    private static int findJsonStringEnd(@NotNull String s, int openQuoteIdx) {
        for (int i = openQuoteIdx + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) { i++; continue; }
            if (c == '"') return i;
        }
        return -1;
    }

    private static int findMatchingBracket(@NotNull String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\' && i + 1 < s.length()) { i++; continue; }
                if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '[') depth++;
                else if (c == ']') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    @Nullable
    private static Long parseScaledLongOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        long mult = 1L;
        if (s.endsWith("K")) { mult = 1_000L; s = s.substring(0, s.length() - 1).trim(); }
        else if (s.endsWith("M")) { mult = 1_000_000L; s = s.substring(0, s.length() - 1).trim(); }
        else if (s.endsWith("G")) { mult = 1_000_000_000L; s = s.substring(0, s.length() - 1).trim(); }
        try {
            if (s.contains(".")) {
                return Math.round(Double.parseDouble(s) * mult);
            }
            return Long.parseLong(s) * mult;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Nullable
    private static Double parseOracleCostOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren > 0) s = s.substring(0, paren).trim();
        Long scaled = parseScaledLongOrNull(s);
        return scaled != null ? scaled.doubleValue() : parseDoubleOrNull(s);
    }

    private static int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\' && i + 1 < s.length()) { i++; continue; }
                if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    @Nullable
    private static Long parseApproxLongOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            try {
                return Math.round(Double.parseDouble(s));
            } catch (NumberFormatException ignored2) {
                return null;
            }
        }
    }

    @Nullable
    private static Long parseLongOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Nullable
    private static Double parseDoubleOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
