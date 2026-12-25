package org.mybatis.openhelper.sql;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Independent SQL analyzer operating on {@link DynamicSqlExpander.ExpandedSql}.
 * Extracts statement kind, hierarchical {@link QueryScope} trees (non-recursive CTEs,
 * derived tables, correlated/non-correlated subqueries, set-operation branches, and
 * {@code INSERT ... SELECT}), table references/aliases, column references, SELECT projections,
 * INSERT column/value structures, dangerous SQL hazards, and post-expansion syntax issues.
 */
public final class SqlAnalyzer {
    private static final int MAX_SCOPE_DEPTH = 16;
    private static final int MAX_CTE_COUNT = 32;

    private static final Key<CachedValue<AnalysisResult>> TAG_ANALYSIS_CACHE_KEY =
            Key.create("mybatis.openhelper.sqlAnalysisResult");

    public enum StatementKind {
        SELECT, INSERT, UPDATE, DELETE, UNKNOWN
    }

    public enum ScopeKind {
        TOP_LEVEL,
        CTE,
        DERIVED_TABLE,
        SUBQUERY_EXPR,
        SET_BRANCH,
        INSERT_SELECT
    }

    public enum RelationKind {
        BASE_TABLE,
        CTE_REF,
        DERIVED_TABLE,
        DYNAMIC_TABLE,
        SYSTEM_TABLE,
        OPAQUE
    }

    public enum ColumnContext {
        SELECT_PROJECTION,
        WHERE_CLAUSE,
        SET_TARGET,
        INSERT_TARGET,
        JOIN_ON,
        GROUP_ORDER,
        OTHER
    }

    public static final class TableRef {
        public final @Nullable String schemaName;
        public final String tableName;
        public final @Nullable String alias;
        public final int tokenStart;
        public final int tokenEnd;
        public final @Nullable TextRange directFileRange;
        public final boolean fromInclude;
        public final boolean dynamicName;

        public TableRef(@Nullable String schemaName, @NotNull String tableName, @Nullable String alias,
                        int tokenStart, int tokenEnd, @Nullable TextRange directFileRange,
                        boolean fromInclude, boolean dynamicName) {
            this.schemaName = schemaName;
            this.tableName = tableName;
            this.alias = alias;
            this.tokenStart = tokenStart;
            this.tokenEnd = tokenEnd;
            this.directFileRange = directFileRange;
            this.fromInclude = fromInclude;
            this.dynamicName = dynamicName;
        }

        public String qualifiedOrSimpleName() {
            return schemaName != null && !schemaName.isEmpty() ? schemaName + "." + tableName : tableName;
        }

        public String effectiveQualifier() {
            return alias != null && !alias.isEmpty() ? alias : tableName;
        }
    }

    public static final class ColumnRef {
        public final @Nullable String qualifier;
        public final String columnName;
        public final int tokenStart;
        public final int tokenEnd;
        public final @Nullable TextRange directFileRange;
        public final boolean fromInclude;
        public final ColumnContext context;

        public ColumnRef(@Nullable String qualifier, @NotNull String columnName,
                         int tokenStart, int tokenEnd, @Nullable TextRange directFileRange,
                         boolean fromInclude, @NotNull ColumnContext context) {
            this.qualifier = qualifier;
            this.columnName = columnName;
            this.tokenStart = tokenStart;
            this.tokenEnd = tokenEnd;
            this.directFileRange = directFileRange;
            this.fromInclude = fromInclude;
            this.context = context;
        }
    }

    public static final class SelectProjection {
        public final @Nullable String qualifier;
        public final @Nullable String columnName;
        public final @Nullable String alias;
        public final boolean wildcard;
        public final boolean complexExpression;
        public final @Nullable QueryScope scalarSubquery;
        public final boolean fromDynamicBranch;
        public final int startOffset;
        public final int endOffset;

        public SelectProjection(@Nullable String qualifier, @Nullable String columnName,
                                @Nullable String alias, boolean wildcard) {
            this(qualifier, columnName, alias, wildcard,
                    !wildcard && columnName == null, null, false, -1, -1);
        }

        public SelectProjection(@Nullable String qualifier, @Nullable String columnName,
                                @Nullable String alias, boolean wildcard,
                                boolean complexExpression, @Nullable QueryScope scalarSubquery,
                                boolean fromDynamicBranch, int startOffset, int endOffset) {
            this.qualifier = qualifier;
            this.columnName = columnName;
            this.alias = alias;
            this.wildcard = wildcard;
            this.complexExpression = complexExpression;
            this.scalarSubquery = scalarSubquery;
            this.fromDynamicBranch = fromDynamicBranch;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
        }

        @Nullable
        public String exposedColumnName() {
            if (wildcard) return null;
            return alias != null && !alias.isEmpty() ? alias : columnName;
        }
    }

    public static final class CteDefinition {
        public final String name;
        public final String normalizedName;
        public final List<String> explicitColumns;
        public final @Nullable QueryScope bodyScope;
        public final boolean recursive;
        public final boolean opaque;
        public final int nameStart;
        public final int nameEnd;
        public final @Nullable TextRange directFileRange;

        public CteDefinition(@NotNull String name, @NotNull List<String> explicitColumns,
                             @Nullable QueryScope bodyScope, boolean recursive, boolean opaque,
                             int nameStart, int nameEnd, @Nullable TextRange directFileRange) {
            this.name = name;
            this.normalizedName = LocalSchemaModel.normalizeIdentifier(name);
            this.explicitColumns = Collections.unmodifiableList(new ArrayList<>(explicitColumns));
            this.bodyScope = bodyScope;
            this.recursive = recursive;
            this.opaque = opaque;
            this.nameStart = nameStart;
            this.nameEnd = nameEnd;
            this.directFileRange = directFileRange;
        }
    }

    public static final class RelationBinding {
        public final RelationKind kind;
        public final String displayName;
        public final @Nullable String alias;
        public final @Nullable String effectiveQualifier;
        public final @Nullable String displayQualifier;
        public final @Nullable TableRef tableRef;
        public final @Nullable CteDefinition cteDef;
        public final @Nullable QueryScope derivedScope;
        public final List<String> explicitColumns;
        public final boolean fromDynamicBranch;
        public final boolean opaque;

        public RelationBinding(@NotNull RelationKind kind, @NotNull String displayName,
                               @Nullable String alias, @Nullable String displayQualifier,
                               @Nullable TableRef tableRef, @Nullable CteDefinition cteDef,
                               @Nullable QueryScope derivedScope, @NotNull List<String> explicitColumns,
                               boolean fromDynamicBranch, boolean opaque) {
            this.kind = kind;
            this.displayName = displayName;
            this.alias = alias;
            this.displayQualifier = displayQualifier;
            this.effectiveQualifier = displayQualifier != null && !displayQualifier.isEmpty()
                    ? LocalSchemaModel.normalizeIdentifier(displayQualifier) : null;
            this.tableRef = tableRef;
            this.cteDef = cteDef;
            this.derivedScope = derivedScope;
            this.explicitColumns = Collections.unmodifiableList(new ArrayList<>(explicitColumns));
            this.fromDynamicBranch = fromDynamicBranch;
            this.opaque = opaque;
        }
    }

    public static final class QueryScope {
        public final ScopeKind kind;
        public final StatementKind statementKind;
        public final @Nullable QueryScope parent;
        public final boolean inheritsOuterTables;
        public final int startOffset;
        public final int endOffset;
        public final int startTokenIdx;
        public final int endTokenIdx;
        public final List<CteDefinition> declaredCtes;
        public final Map<String, CteDefinition> visibleCtes;
        public final List<RelationBinding> relations;
        public final Map<String, RelationBinding> relationsByQualifier;
        public final Set<String> duplicateQualifiers;
        public final List<SelectProjection> selectProjections;
        public final Set<String> selectAliases;
        public final List<ColumnRef> columnRefs;
        public final List<QueryScope> childScopes;
        public final List<QueryScope> setBranchScopes;
        public final boolean hasDynamicWith;
        public final boolean hasDynamicProjection;
        public final boolean hasDynamicFrom;
        public final boolean hasSetOperation;
        public final boolean hasDynamicSetOp;
        public final boolean hasNaturalJoin;
        public final boolean hasOpaqueConstruct;

        QueryScope(@NotNull ScopeKind kind, @NotNull StatementKind statementKind,
                   @Nullable QueryScope parent, boolean inheritsOuterTables,
                   int startOffset, int endOffset, int startTokenIdx, int endTokenIdx,
                   @NotNull List<CteDefinition> declaredCtes,
                   @NotNull Map<String, CteDefinition> visibleCtes,
                   @NotNull List<RelationBinding> relations,
                   @NotNull Map<String, RelationBinding> relationsByQualifier,
                   @NotNull Set<String> duplicateQualifiers,
                   @NotNull List<SelectProjection> selectProjections,
                   @NotNull Set<String> selectAliases,
                   @NotNull List<ColumnRef> columnRefs,
                   @NotNull List<QueryScope> childScopes,
                   @NotNull List<QueryScope> setBranchScopes,
                   boolean hasDynamicWith, boolean hasDynamicProjection, boolean hasDynamicFrom,
                   boolean hasSetOperation, boolean hasDynamicSetOp,
                   boolean hasNaturalJoin, boolean hasOpaqueConstruct) {
            this.kind = kind;
            this.statementKind = statementKind;
            this.parent = parent;
            this.inheritsOuterTables = inheritsOuterTables;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
            this.startTokenIdx = startTokenIdx;
            this.endTokenIdx = endTokenIdx;
            this.declaredCtes = Collections.unmodifiableList(declaredCtes);
            this.visibleCtes = Collections.unmodifiableMap(visibleCtes);
            this.relations = Collections.unmodifiableList(relations);
            this.relationsByQualifier = Collections.unmodifiableMap(relationsByQualifier);
            this.duplicateQualifiers = Collections.unmodifiableSet(duplicateQualifiers);
            this.selectProjections = Collections.unmodifiableList(selectProjections);
            this.selectAliases = Collections.unmodifiableSet(selectAliases);
            this.columnRefs = Collections.unmodifiableList(columnRefs);
            this.childScopes = Collections.unmodifiableList(childScopes);
            this.setBranchScopes = Collections.unmodifiableList(setBranchScopes);
            this.hasDynamicWith = hasDynamicWith;
            this.hasDynamicProjection = hasDynamicProjection;
            this.hasDynamicFrom = hasDynamicFrom;
            this.hasSetOperation = hasSetOperation;
            this.hasDynamicSetOp = hasDynamicSetOp;
            this.hasNaturalJoin = hasNaturalJoin;
            this.hasOpaqueConstruct = hasOpaqueConstruct;
        }

        public boolean containsOffset(int offset) {
            return startOffset <= offset && offset <= endOffset;
        }

        @NotNull
        public QueryScope findInnermostScopeAt(int offset) {
            for (QueryScope child : childScopes) {
                if (child.containsOffset(offset)) {
                    return child.findInnermostScopeAt(offset);
                }
            }
            return this;
        }
    }

    public static final class InsertInfo {
        public final TableRef targetTable;
        public final List<ColumnRef> targetColumns;
        public final List<Integer> valueTupleCounts;
        public final boolean hasExplicitColumnList;
        public final boolean hasValuesClause;
        public final boolean staticallyCountable;

        public InsertInfo(@NotNull TableRef targetTable, @NotNull List<ColumnRef> targetColumns,
                          @NotNull List<Integer> valueTupleCounts, boolean hasExplicitColumnList,
                          boolean hasValuesClause, boolean staticallyCountable) {
            this.targetTable = targetTable;
            this.targetColumns = Collections.unmodifiableList(targetColumns);
            this.valueTupleCounts = Collections.unmodifiableList(valueTupleCounts);
            this.hasExplicitColumnList = hasExplicitColumnList;
            this.hasValuesClause = hasValuesClause;
            this.staticallyCountable = staticallyCountable;
        }
    }

    public static final class DollarRisk {
        public final String placeholderText;
        public final int tokenStart;
        public final int tokenEnd;
        public final @Nullable TextRange directFileRange;
        public final boolean fromInclude;
        public final boolean inValueOrConditionContext;

        public DollarRisk(@NotNull String placeholderText, int tokenStart, int tokenEnd,
                          @Nullable TextRange directFileRange, boolean fromInclude,
                          boolean inValueOrConditionContext) {
            this.placeholderText = placeholderText;
            this.tokenStart = tokenStart;
            this.tokenEnd = tokenEnd;
            this.directFileRange = directFileRange;
            this.fromInclude = fromInclude;
            this.inValueOrConditionContext = inValueOrConditionContext;
        }
    }

    public static final class SyntaxIssue {
        public final String message;
        public final int tokenStart;
        public final int tokenEnd;
        public final @Nullable TextRange directFileRange;

        public SyntaxIssue(@NotNull String message, int tokenStart, int tokenEnd, @Nullable TextRange directFileRange) {
            this.message = message;
            this.tokenStart = tokenStart;
            this.tokenEnd = tokenEnd;
            this.directFileRange = directFileRange;
        }
    }

    public static final class AnalysisResult {
        public final DynamicSqlExpander.ExpandedSql expanded;
        public final StatementKind statementKind;
        public final Set<String> cteNames;
        public final Set<String> derivedAliases;
        public final List<TableRef> tableRefs;
        public final Map<String, TableRef> tablesByQualifier;
        public final List<ColumnRef> columnRefs;
        public final List<SelectProjection> selectProjections;
        public final Set<String> selectAliases;
        public final @Nullable InsertInfo insertInfo;
        public final boolean hasWhereClause;
        public final boolean hasTautologyWhere;
        public final boolean hasSelectStar;
        public final boolean hasSubquery;
        public final boolean hasDynamicProjection;
        public final boolean hasUnclosedLexical;
        public final List<DollarRisk> dollarRisks;
        public final List<SyntaxIssue> syntaxIssues;
        public final QueryScope rootScope;
        public final List<QueryScope> allScopes;

        AnalysisResult(DynamicSqlExpander.ExpandedSql expanded, StatementKind statementKind,
                       Set<String> cteNames, Set<String> derivedAliases,
                       List<TableRef> tableRefs, Map<String, TableRef> tablesByQualifier,
                       List<ColumnRef> columnRefs, List<SelectProjection> selectProjections,
                       Set<String> selectAliases, @Nullable InsertInfo insertInfo,
                       boolean hasWhereClause, boolean hasTautologyWhere, boolean hasSelectStar,
                       boolean hasSubquery, boolean hasDynamicProjection, boolean hasUnclosedLexical,
                       List<DollarRisk> dollarRisks, List<SyntaxIssue> syntaxIssues,
                       @NotNull QueryScope rootScope, @NotNull List<QueryScope> allScopes) {
            this.expanded = expanded;
            this.statementKind = statementKind;
            this.cteNames = Collections.unmodifiableSet(cteNames);
            this.derivedAliases = Collections.unmodifiableSet(derivedAliases);
            this.tableRefs = Collections.unmodifiableList(tableRefs);
            this.tablesByQualifier = Collections.unmodifiableMap(tablesByQualifier);
            this.columnRefs = Collections.unmodifiableList(columnRefs);
            this.selectProjections = Collections.unmodifiableList(selectProjections);
            this.selectAliases = Collections.unmodifiableSet(selectAliases);
            this.insertInfo = insertInfo;
            this.hasWhereClause = hasWhereClause;
            this.hasTautologyWhere = hasTautologyWhere;
            this.hasSelectStar = hasSelectStar;
            this.hasSubquery = hasSubquery;
            this.hasDynamicProjection = hasDynamicProjection;
            this.hasUnclosedLexical = hasUnclosedLexical;
            this.dollarRisks = Collections.unmodifiableList(dollarRisks);
            this.syntaxIssues = Collections.unmodifiableList(syntaxIssues);
            this.rootScope = rootScope;
            this.allScopes = Collections.unmodifiableList(allScopes);
        }

        @NotNull
        public QueryScope scopeAt(int expandedOffset) {
            return rootScope.findInnermostScopeAt(expandedOffset);
        }
    }

    private static final Set<String> NON_ALIAS_KEYWORDS = Set.of(
            "WHERE", "SET", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "OUTER", "NATURAL",
            "ON", "USING", "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET", "FETCH", "UNION",
            "INTERSECT", "EXCEPT", "MINUS", "VALUES", "SELECT", "FROM", "INTO", "FOR", "LOCK", "WINDOW",
            "RETURNING", "DUPLICATE", "CONFLICT", "AND", "OR", "WHEN", "THEN", "ELSE", "END",
            "LATERAL", "APPLY", "PIVOT", "UNPIVOT", "STRAIGHT_JOIN"
    );

    private static final Set<String> IMPLICIT_ALIAS_BLOCKING_PREV_KEYWORDS = Set.of(
            "SELECT", "DISTINCT", "ALL", "AND", "OR", "NOT", "IS", "IN", "LIKE", "ILIKE",
            "RLIKE", "REGEXP", "BETWEEN", "CASE", "WHEN", "THEN", "ELSE", "FROM", "CAST",
            "COLLATE", "ESCAPE", "OVER", "FILTER", "WITHIN", "AS", "BY", "HAVING", "WHERE",
            "ON", "JOIN", "TOP", "PERCENT", "BINARY", "INTERVAL", "EXISTS", "ANY", "SOME",
            "DIV", "MOD", "XOR", "GLOB", "MATCH"
    );

    private static final Set<String> SQL_KEYWORDS = Set.of(
            "SELECT", "DISTINCT", "ALL", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL",
            "TRUE", "FALSE", "AS", "ON", "USING", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER",
            "CROSS", "NATURAL", "GROUP", "BY", "HAVING", "ORDER", "ASC", "DESC", "NULLS", "FIRST",
            "LAST", "LIMIT", "OFFSET", "FETCH", "NEXT", "ROWS", "ROW", "ONLY", "UNION", "INTERSECT",
            "EXCEPT", "MINUS", "INSERT", "INTO", "VALUES", "VALUE", "UPDATE", "SET", "DELETE", "CREATE",
            "ALTER", "DROP", "TABLE", "INDEX", "VIEW", "WITH", "RECURSIVE", "CASE", "WHEN", "THEN",
            "ELSE", "END", "LIKE", "ILIKE", "RLIKE", "REGEXP", "BETWEEN", "EXISTS", "ANY", "SOME",
            "OVER", "PARTITION", "RANGE", "GROUPS", "TIES", "EXCLUDE", "UNBOUNDED", "PRECEDING",
            "FOLLOWING", "CURRENT", "CAST", "CONVERT", "INTERVAL", "DAY", "MONTH", "YEAR", "HOUR",
            "MINUTE", "SECOND", "IGNORE", "DUPLICATE", "KEY", "CONFLICT", "DO", "NOTHING",
            "RETURNING", "FOR", "SHARE", "NOWAIT", "SKIP", "LOCKED", "TOP", "PERCENT", "ROWNUM",
            "SYSDATE", "CURRENT_TIMESTAMP", "CURRENT_DATE", "CURRENT_TIME", "DUAL", "ESCAPE",
            "COLLATE", "BINARY", "SOUNDS", "DIV", "MOD", "XOR", "ISNULL", "NOTNULL", "GLOB",
            "MATCH", "UNKNOWN", "DEFAULT", "PRIMARY", "FOREIGN", "REFERENCES", "CHECK", "UNIQUE",
            "CONSTRAINT", "IF", "LATERAL", "APPLY", "PIVOT", "UNPIVOT", "MATERIALIZED", "FILTER",
            "WITHIN", "RESPECT", "STRAIGHT_JOIN", "SQL_CALC_FOUND_ROWS", "BOTH", "LEADING",
            "TRAILING"
    );

    private static final Set<String> CLAUSE_BOUNDARY_KEYWORDS = Set.of(
            "FROM", "WHERE", "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET", "FETCH", "UNION",
            "INTERSECT", "EXCEPT", "MINUS", "SET", "VALUES", "INTO", "RETURNING", "FOR"
    );

    private static final Set<String> SYSTEM_TABLES = Set.of("dual", "sysibm.sysdummy1");

    private SqlAnalyzer() {}

    /**
     * Expands and analyzes a MyBatis statement or {@code <sql>} tag with PSI-invalidated caching
     * for physical tags so completion, references, inspections, and {@link ResultColumnModel}
     * do not re-parse the same statement repeatedly within a single editor pass.
     */
    @NotNull
    public static AnalysisResult analyzeTag(@NotNull XmlTag statementOrSqlTag) {
        if (!statementOrSqlTag.isPhysical()) {
            return analyze(DynamicSqlExpander.expand(statementOrSqlTag));
        }
        Project project = statementOrSqlTag.getProject();
        return CachedValuesManager.getManager(project).getCachedValue(statementOrSqlTag, TAG_ANALYSIS_CACHE_KEY, () -> {
            AnalysisResult res = analyze(DynamicSqlExpander.expand(statementOrSqlTag));
            return CachedValueProvider.Result.create(
                    res,
                    PsiModificationTracker.MODIFICATION_COUNT,
                    VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                    ProjectRootModificationTracker.getInstance(project)
            );
        }, false);
    }

    @NotNull
    public static AnalysisResult analyze(@NotNull DynamicSqlExpander.ExpandedSql expanded) {
        SqlLexer.LexResult lex = SqlLexer.lex(expanded.sql);
        List<SqlLexer.Token> tokens = lex.significantTokens;

        List<DollarRisk> dollarRisks = new ArrayList<>();
        List<SyntaxIssue> syntaxIssues = new ArrayList<>();
        detectSyntaxIssues(tokens, expanded, syntaxIssues);
        detectDollarRisks(tokens, expanded, dollarRisks);

        List<QueryScope> allScopes = new ArrayList<>();
        ScopeParserState state = new ScopeParserState(tokens, expanded, allScopes);
        QueryScope rootScope = state.parseScope(
                0, tokens.size(),
                0, expanded.sql.length(),
                null, ScopeKind.TOP_LEVEL, false, Collections.emptyMap(), 0);

        // Build backwards-compatible top-level summary fields from rootScope
        Set<String> cteNames = new LinkedHashSet<>();
        for (CteDefinition cte : rootScope.declaredCtes) {
            cteNames.add(cte.normalizedName);
        }
        Set<String> derivedAliases = new LinkedHashSet<>();
        List<TableRef> topTableRefs = new ArrayList<>();
        Map<String, TableRef> topTablesByQualifier = new LinkedHashMap<>();

        for (RelationBinding b : rootScope.relations) {
            if (b.kind == RelationKind.DERIVED_TABLE && b.effectiveQualifier != null) {
                derivedAliases.add(b.effectiveQualifier);
            } else if (b.kind == RelationKind.CTE_REF && b.effectiveQualifier != null) {
                cteNames.add(b.effectiveQualifier);
            } else if ((b.kind == RelationKind.BASE_TABLE || b.kind == RelationKind.DYNAMIC_TABLE
                    || b.kind == RelationKind.SYSTEM_TABLE) && b.tableRef != null) {
                topTableRefs.add(b.tableRef);
                if (b.tableRef.alias != null && !b.tableRef.alias.isEmpty()) {
                    topTablesByQualifier.putIfAbsent(LocalSchemaModel.normalizeIdentifier(b.tableRef.alias), b.tableRef);
                }
                if (!b.tableRef.dynamicName) {
                    topTablesByQualifier.putIfAbsent(LocalSchemaModel.normalizeIdentifier(b.tableRef.tableName), b.tableRef);
                }
            }
        }

        // Legacy columnRefs on AnalysisResult: top-level column refs excluding derived/CTE qualifiers
        List<ColumnRef> legacyColumnRefs = new ArrayList<>();
        for (ColumnRef cr : rootScope.columnRefs) {
            if (cr.qualifier != null) {
                String q = LocalSchemaModel.normalizeIdentifier(cr.qualifier);
                if (derivedAliases.contains(q) || cteNames.contains(q)) continue;
            }
            legacyColumnRefs.add(cr);
        }

        StatementKind kind = rootScope.statementKind;
        int mainStart = findMainStartAfterWith(tokens, 0, tokens.size());

        InsertInfo insertInfo = null;
        if (kind == StatementKind.INSERT) {
            insertInfo = parseInsertInfo(tokens, mainStart, expanded, topTableRefs);
        }

        boolean hasWhereClause = false;
        boolean hasTautologyWhere = false;
        int whereIdx = findTopLevelKeyword(tokens, mainStart, tokens.size(), "WHERE");
        if (whereIdx >= 0) {
            hasWhereClause = true;
            hasTautologyWhere = isTautologyWhere(tokens, whereIdx);
        }

        boolean hasSelectStar = false;
        for (SelectProjection p : rootScope.selectProjections) {
            if (p.wildcard) {
                hasSelectStar = true;
                break;
            }
        }

        boolean hasSubquery = allScopes.size() > 1;
        boolean hasDynamicProjection = rootScope.hasDynamicProjection;

        return new AnalysisResult(
                expanded, kind, cteNames, derivedAliases, topTableRefs, topTablesByQualifier,
                legacyColumnRefs, rootScope.selectProjections, rootScope.selectAliases, insertInfo,
                hasWhereClause, hasTautologyWhere, hasSelectStar, hasSubquery,
                hasDynamicProjection, lex.hasUnclosedLiteralOrComment,
                dollarRisks, syntaxIssues, rootScope, allScopes
        );
    }

    public static boolean isSystemTable(@Nullable String name) {
        if (name == null) return false;
        String lower = LocalSchemaModel.normalizeIdentifier(name);
        return SYSTEM_TABLES.contains(lower)
                || lower.startsWith("information_schema.")
                || lower.startsWith("pg_catalog.")
                || lower.startsWith("sys.");
    }

    private static final class ScopeParserState {
        final List<SqlLexer.Token> tokens;
        final DynamicSqlExpander.ExpandedSql expanded;
        final List<QueryScope> allScopes;

        ScopeParserState(@NotNull List<SqlLexer.Token> tokens,
                         @NotNull DynamicSqlExpander.ExpandedSql expanded,
                         @NotNull List<QueryScope> allScopes) {
            this.tokens = tokens;
            this.expanded = expanded;
            this.allScopes = allScopes;
        }

        QueryScope parseScope(int rawStart, int rawEnd, int startOffset, int endOffset,
                              @Nullable QueryScope parent, @NotNull ScopeKind kind,
                              boolean inheritsOuterTables,
                              @NotNull Map<String, CteDefinition> outerCtes,
                              int depth) {
            if (depth > MAX_SCOPE_DEPTH || rawStart >= rawEnd) {
                QueryScope leaf = new QueryScope(kind, StatementKind.UNKNOWN, parent, inheritsOuterTables,
                        startOffset, endOffset, rawStart, rawEnd,
                        Collections.emptyList(), outerCtes, Collections.emptyList(), Collections.emptyMap(),
                        Collections.emptySet(), Collections.emptyList(), Collections.emptySet(),
                        Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                        false, false, false, false, false, false, depth > MAX_SCOPE_DEPTH);
                allScopes.add(leaf);
                return leaf;
            }

            // Unwrap redundant enclosing parens like ((SELECT ...))
            int start = rawStart;
            int end = rawEnd;
            int unwrapGuard = 0;
            while (unwrapGuard < 8 && start + 1 < end && tokens.get(start).isPunct("(")) {
                int match = findMatchingParen(tokens, start, end);
                if (match == end - 1) {
                    start++;
                    end--;
                    unwrapGuard++;
                } else {
                    break;
                }
            }

            List<CteDefinition> declaredCtes = new ArrayList<>();
            Map<String, CteDefinition> visibleCtes = new LinkedHashMap<>(outerCtes);
            List<QueryScope> childScopes = new ArrayList<>();
            boolean hasDynamicWith = false;
            boolean hasOpaqueConstruct = false;

            int mainStart = start;
            if (mainStart < end && tokens.get(mainStart).isKeyword("WITH")) {
                WithParseResult wr = parseWithClause(mainStart, end, visibleCtes, depth);
                declaredCtes.addAll(wr.declaredCtes);
                visibleCtes.putAll(wr.visibleAfterWith);
                for (CteDefinition cte : wr.declaredCtes) {
                    if (cte.bodyScope != null) {
                        childScopes.add(cte.bodyScope);
                    }
                }
                hasDynamicWith = wr.hasDynamicWith;
                if (wr.hasOpaque) hasOpaqueConstruct = true;
                mainStart = wr.nextTokenIdx;
            }

            // Check top-level set operations (UNION / INTERSECT / EXCEPT / MINUS)
            SetOperationSplit setSplit = splitSetOperationBranches(mainStart, end);
            if (setSplit.branches.size() > 1) {
                StatementKind stKind = detectStatementKind(mainStart, end);
                boolean hasDynamicSetOp = setSplit.hasDynamicSetOp;

                // Trim top-level trailing ORDER BY / LIMIT / OFFSET / FETCH / FOR from the last branch
                // so it belongs to the compound set operation scope rather than the last branch alone.
                List<int[]> effectiveBranches = new ArrayList<>(setSplit.branches);
                int[] lastRange = effectiveBranches.get(effectiveBranches.size() - 1);
                int compoundTailIdx = findTopLevelCompoundTailStart(lastRange[0], lastRange[1]);
                if (compoundTailIdx >= 0) {
                    effectiveBranches.set(effectiveBranches.size() - 1, new int[]{lastRange[0], compoundTailIdx});
                }

                if (!hasDynamicSetOp) {
                    List<int[]> branchOffsets = new ArrayList<>(effectiveBranches.size());
                    for (int[] br : effectiveBranches) {
                        if (br[1] > br[0]) {
                            int bs = tokens.get(br[0]).start;
                            int be = tokens.get(br[1] - 1).end;
                            branchOffsets.add(new int[]{bs, be});
                            if (expanded.isInsideDynamicBranch(bs, be)) {
                                hasDynamicSetOp = true;
                                break;
                            }
                        }
                    }
                    if (!hasDynamicSetOp && !branchOffsets.isEmpty()) {
                        int firstStart = branchOffsets.get(0)[0];
                        int lastEnd = branchOffsets.get(branchOffsets.size() - 1)[1];
                        if (hasDynamicBranchOutsideChildRanges(firstStart, lastEnd, branchOffsets)) {
                            hasDynamicSetOp = true;
                        }
                    }
                }

                List<ColumnRef> compoundColumnRefs = new ArrayList<>();
                List<PendingSubquery> compoundSubqueries = new ArrayList<>();
                if (compoundTailIdx >= 0 && compoundTailIdx < lastRange[1]) {
                    boolean tailOpaque = extractColumnsAndFindSubqueries(
                            compoundTailIdx, lastRange[1], stKind,
                            Collections.emptyMap(), Collections.emptySet(), Collections.emptySet(),
                            compoundColumnRefs, compoundSubqueries);
                    if (tailOpaque) hasOpaqueConstruct = true;
                }

                List<QueryScope> branchChildren = new ArrayList<>(childScopes);
                List<QueryScope> setBranchScopes = new ArrayList<>(effectiveBranches.size());
                QueryScope container = new QueryScope(
                        kind, stKind, parent, inheritsOuterTables,
                        startOffset, endOffset, rawStart, rawEnd,
                        declaredCtes, visibleCtes,
                        Collections.emptyList(), Collections.emptyMap(), Collections.emptySet(),
                        Collections.emptyList(), Collections.emptySet(), compoundColumnRefs,
                        branchChildren, setBranchScopes,
                        hasDynamicWith, false, false, true, hasDynamicSetOp, false, hasOpaqueConstruct);
                for (int i = 0; i < effectiveBranches.size(); i++) {
                    int[] r = effectiveBranches.get(i);
                    int bStartOffset = (i == 0 && declaredCtes.isEmpty())
                            ? startOffset
                            : (r[0] < end ? tokens.get(r[0]).start : startOffset);
                    int bEndOffset;
                    if (i == effectiveBranches.size() - 1) {
                        bEndOffset = compoundTailIdx >= 0 ? tokens.get(compoundTailIdx).start : endOffset;
                    } else {
                        bEndOffset = r[1] > r[0] ? tokens.get(r[1] - 1).end : bStartOffset;
                    }
                    QueryScope branch = parseScope(r[0], r[1], bStartOffset, bEndOffset,
                            container, ScopeKind.SET_BRANCH, inheritsOuterTables, visibleCtes, depth + 1);
                    branchChildren.add(branch);
                    setBranchScopes.add(branch);
                }
                for (PendingSubquery ps : compoundSubqueries) {
                    int subStartOff = tokens.get(ps.openParenIdx).end;
                    int subEndOff = tokens.get(ps.closeParenIdx).start;
                    QueryScope subScope = parseScope(
                            ps.openParenIdx + 1, ps.closeParenIdx,
                            subStartOff, subEndOff,
                            container, ScopeKind.SUBQUERY_EXPR, true, visibleCtes, depth + 1);
                    branchChildren.add(subScope);
                }
                allScopes.add(container);
                return container;
            }

            StatementKind stKind = detectStatementKind(mainStart, end);

            // Handle INSERT INTO target [(cols)] [WITH ...] SELECT ...
            int insertSelectStart = -1;
            if (stKind == StatementKind.INSERT) {
                insertSelectStart = findInsertSelectStart(mainStart, end);
            }
            int bodyEnd = insertSelectStart >= 0 ? insertSelectStart : end;

            // Parse relations in FROM / JOIN / UPDATE / INSERT
            List<RelationBinding> relations = new ArrayList<>();
            Map<String, RelationBinding> relationsByQualifier = new LinkedHashMap<>();
            Set<String> duplicateQualifiers = new LinkedHashSet<>();
            Map<Integer, Integer> skipParenRanges = new HashMap<>(); // openIdx -> closeIdx
            Set<Integer> nonColumnTokenStarts = new HashSet<>();
            boolean hasDynamicFrom = false;
            boolean hasNaturalJoin = false;

            RelationScanResult relScan = parseRelations(
                    mainStart, bodyEnd, stKind, visibleCtes, depth,
                    relations, relationsByQualifier, duplicateQualifiers,
                    skipParenRanges, nonColumnTokenStarts);
            if (relScan.hasDynamicFrom) hasDynamicFrom = true;
            if (relScan.hasNaturalJoin) hasNaturalJoin = true;
            if (relScan.hasOpaque) hasOpaqueConstruct = true;

            // Parse SELECT projections (scalar subqueries are linked after scope creation so parent is set)
            List<SelectProjection> selectProjections = new ArrayList<>();
            Set<String> selectAliases = new LinkedHashSet<>();
            boolean hasDynamicProjection = false;
            List<PendingScalarSubquery> pendingScalarSubqueries = new ArrayList<>();

            if (stKind == StatementKind.SELECT) {
                SelectParseResult spr = parseSelectProjectionsInRange(
                        mainStart, bodyEnd, skipParenRanges, pendingScalarSubqueries);
                selectProjections.addAll(spr.projections);
                selectAliases.addAll(spr.aliases);
                hasDynamicProjection = spr.hasDynamicProjection;
                if (spr.hasOpaque) hasOpaqueConstruct = true;
            }

            // Collect direct ColumnRefs and nested SUBQUERY_EXPR child scopes
            List<ColumnRef> directColumnRefs = new ArrayList<>();
            List<PendingSubquery> pendingSubqueries = new ArrayList<>();
            boolean columnScanOpaque = extractColumnsAndFindSubqueries(
                    mainStart, bodyEnd, stKind, skipParenRanges, nonColumnTokenStarts,
                    selectAliases, directColumnRefs, pendingSubqueries);
            if (columnScanOpaque) hasOpaqueConstruct = true;

            List<QueryScope> mutableChildren = new ArrayList<>(childScopes);
            for (RelationBinding b : relations) {
                if (b.derivedScope != null) {
                    mutableChildren.add(b.derivedScope);
                }
            }

            QueryScope scope = new QueryScope(
                    kind, stKind, parent, inheritsOuterTables,
                    startOffset, endOffset, rawStart, rawEnd,
                    declaredCtes, visibleCtes,
                    relations, relationsByQualifier, duplicateQualifiers,
                    selectProjections, selectAliases, directColumnRefs,
                    mutableChildren, Collections.emptyList(),
                    hasDynamicWith, hasDynamicProjection, hasDynamicFrom,
                    false, false, hasNaturalJoin, hasOpaqueConstruct);

            for (PendingScalarSubquery pss : pendingScalarSubqueries) {
                int subStartOff = tokens.get(pss.openParenIdx).end;
                int subEndOff = tokens.get(pss.closeParenIdx).start;
                QueryScope scalarScope = parseScope(
                        pss.openParenIdx + 1, pss.closeParenIdx,
                        subStartOff, subEndOff,
                        scope, ScopeKind.SUBQUERY_EXPR, true, visibleCtes, depth + 1);
                mutableChildren.add(scalarScope);
                SelectProjection oldP = selectProjections.get(pss.projectionIdx);
                selectProjections.set(pss.projectionIdx, new SelectProjection(
                        null, null, oldP.alias, false, false, scalarScope,
                        oldP.fromDynamicBranch, oldP.startOffset, oldP.endOffset));
            }

            for (PendingSubquery ps : pendingSubqueries) {
                int subStartOff = tokens.get(ps.openParenIdx).end;
                int subEndOff = tokens.get(ps.closeParenIdx).start;
                QueryScope subScope = parseScope(
                        ps.openParenIdx + 1, ps.closeParenIdx,
                        subStartOff, subEndOff,
                        scope, ScopeKind.SUBQUERY_EXPR, true, visibleCtes, depth + 1);
                mutableChildren.add(subScope);
            }

            // Parse INSERT ... SELECT source query as an independent scope
            if (insertSelectStart >= 0 && insertSelectStart < end) {
                int selStartOff = tokens.get(insertSelectStart).start;
                QueryScope insSelScope = parseScope(
                        insertSelectStart, end,
                        selStartOff, endOffset,
                        scope, ScopeKind.INSERT_SELECT, false, visibleCtes, depth + 1);
                mutableChildren.add(insSelScope);
            }

            allScopes.add(scope);
            return scope;
        }

        private static final class PendingScalarSubquery {
            final int projectionIdx;
            final int openParenIdx;
            final int closeParenIdx;

            PendingScalarSubquery(int projectionIdx, int openParenIdx, int closeParenIdx) {
                this.projectionIdx = projectionIdx;
                this.openParenIdx = openParenIdx;
                this.closeParenIdx = closeParenIdx;
            }
        }

        private StatementKind detectStatementKind(int mainStart, int end) {
            if (mainStart >= end) return StatementKind.UNKNOWN;
            SqlLexer.Token first = tokens.get(mainStart);
            if (first.isKeyword("SELECT")) return StatementKind.SELECT;
            if (first.isKeyword("INSERT") || first.isKeyword("REPLACE")) return StatementKind.INSERT;
            if (first.isKeyword("UPDATE")) return StatementKind.UPDATE;
            if (first.isKeyword("DELETE")) return StatementKind.DELETE;
            return StatementKind.UNKNOWN;
        }

        private static final class WithParseResult {
            final List<CteDefinition> declaredCtes = new ArrayList<>();
            final Map<String, CteDefinition> visibleAfterWith = new LinkedHashMap<>();
            int nextTokenIdx;
            boolean hasDynamicWith;
            boolean hasOpaque;
        }

        private WithParseResult parseWithClause(int withIdx, int end,
                                                Map<String, CteDefinition> outerCtes, int depth) {
            WithParseResult res = new WithParseResult();
            int i = withIdx + 1;
            boolean recursiveBlock = false;
            if (i < end && tokens.get(i).isKeyword("RECURSIVE")) {
                recursiveBlock = true;
                i++;
            }

            // Collect raw CTE specs first so recursive/duplicate checks know all CTE names in this WITH block
            List<RawCteSpec> specs = new ArrayList<>();
            Set<String> seenNames = new HashSet<>();
            Set<String> duplicateNames = new HashSet<>();

            while (i < end && specs.size() < MAX_CTE_COUNT) {
                if (!tokens.get(i).isIdent()) break;
                SqlLexer.Token nameTok = tokens.get(i);
                String normName = LocalSchemaModel.normalizeIdentifier(nameTok.unquoted);
                if (!seenNames.add(normName)) {
                    duplicateNames.add(normName);
                }
                i++;

                List<String> explicitCols = new ArrayList<>();
                boolean badExplicitCols = false;
                if (i < end && tokens.get(i).isPunct("(")) {
                    int close = findMatchingParen(tokens, i, end);
                    if (close < 0) {
                        res.hasOpaque = true;
                        res.nextTokenIdx = end;
                        return res;
                    }
                    badExplicitCols = !parseIdentifierList(i + 1, close, explicitCols);
                    i = close + 1;
                }

                if (i < end && tokens.get(i).isKeyword("AS")) {
                    i++;
                    if (i < end && tokens.get(i).isKeyword("NOT")) i++;
                    if (i < end && tokens.get(i).isKeyword("MATERIALIZED")) i++;
                }

                if (i >= end || !tokens.get(i).isPunct("(")) {
                    res.hasOpaque = true;
                    break;
                }
                int bodyOpen = i;
                int bodyClose = findMatchingParen(tokens, bodyOpen, end);
                if (bodyClose < 0) {
                    res.hasOpaque = true;
                    res.nextTokenIdx = end;
                    return res;
                }
                specs.add(new RawCteSpec(nameTok, normName, explicitCols, badExplicitCols, bodyOpen, bodyClose));
                i = bodyClose + 1;
                if (i < end && tokens.get(i).isPunct(",")) {
                    i++;
                    continue;
                }
                break;
            }
            if (specs.size() >= MAX_CTE_COUNT && i < end && tokens.get(i).isPunct(",")) {
                res.hasOpaque = true;
            }

            res.nextTokenIdx = i;
            int withEndOffset = i < end ? tokens.get(i).start : expanded.sql.length();
            List<int[]> cteBodyOffsets = new ArrayList<>(specs.size());
            for (RawCteSpec spec : specs) {
                cteBodyOffsets.add(new int[]{tokens.get(spec.bodyOpen).end, tokens.get(spec.bodyClose).start});
            }
            res.hasDynamicWith = hasDynamicBranchOutsideChildRanges(
                    tokens.get(withIdx).start, withEndOffset, cteBodyOffsets);

            Map<String, CteDefinition> rollingVisible = new LinkedHashMap<>(outerCtes);
            if (recursiveBlock) {
                // Pre-register opaque stubs for all CTEs in a WITH RECURSIVE block so self/mutual refs don't report unknown table
                for (RawCteSpec spec : specs) {
                    CteDefinition stub = new CteDefinition(
                            spec.nameTok.unquoted, spec.explicitCols, null, true, true,
                            spec.nameTok.start, spec.nameTok.end,
                            expanded.mapToDirectFileRange(spec.nameTok.start, spec.nameTok.end));
                    rollingVisible.put(spec.normName, stub);
                }
            }

            Set<String> allDeclaredNames = new HashSet<>(seenNames);
            Set<String> declaredSoFar = new HashSet<>();

            for (RawCteSpec spec : specs) {
                boolean selfOrForwardRef = containsCteReference(
                        spec.bodyOpen + 1, spec.bodyClose, spec.normName, allDeclaredNames, declaredSoFar);
                boolean isRecursive = recursiveBlock || selfOrForwardRef;
                boolean isOpaque = isRecursive || res.hasDynamicWith || spec.badExplicitCols
                        || duplicateNames.contains(spec.normName)
                        || !startsWithSelectOrWith(spec.bodyOpen + 1, spec.bodyClose);

                Map<String, CteDefinition> bodyCtes = new LinkedHashMap<>(rollingVisible);
                if (isRecursive && !bodyCtes.containsKey(spec.normName)) {
                    bodyCtes.put(spec.normName, new CteDefinition(
                            spec.nameTok.unquoted, spec.explicitCols, null, true, true,
                            spec.nameTok.start, spec.nameTok.end,
                            expanded.mapToDirectFileRange(spec.nameTok.start, spec.nameTok.end)));
                }

                QueryScope bodyScope = parseScope(
                        spec.bodyOpen + 1, spec.bodyClose,
                        tokens.get(spec.bodyOpen).end, tokens.get(spec.bodyClose).start,
                        null, ScopeKind.CTE, false, bodyCtes, depth + 1);

                CteDefinition def = new CteDefinition(
                        spec.nameTok.unquoted, spec.explicitCols, bodyScope, isRecursive, isOpaque,
                        spec.nameTok.start, spec.nameTok.end,
                        expanded.mapToDirectFileRange(spec.nameTok.start, spec.nameTok.end));
                res.declaredCtes.add(def);
                rollingVisible.put(spec.normName, def);
                res.visibleAfterWith.put(spec.normName, def);
                declaredSoFar.add(spec.normName);
            }

            return res;
        }

        private static final class RawCteSpec {
            final SqlLexer.Token nameTok;
            final String normName;
            final List<String> explicitCols;
            final boolean badExplicitCols;
            final int bodyOpen;
            final int bodyClose;

            RawCteSpec(SqlLexer.Token nameTok, String normName, List<String> explicitCols,
                       boolean badExplicitCols, int bodyOpen, int bodyClose) {
                this.nameTok = nameTok;
                this.normName = normName;
                this.explicitCols = explicitCols;
                this.badExplicitCols = badExplicitCols;
                this.bodyOpen = bodyOpen;
                this.bodyClose = bodyClose;
            }
        }

        private boolean containsCteReference(int from, int to, String selfNorm,
                                             Set<String> allInWith, Set<String> declaredSoFar) {
            for (int i = from; i < to - 1; i++) {
                SqlLexer.Token tok = tokens.get(i);
                if (tok.isKeyword("FROM") || tok.isKeyword("JOIN")) {
                    SqlLexer.Token next = tokens.get(i + 1);
                    if (next.isIdent()) {
                        // Skip schema.table
                        if (i + 2 < to && tokens.get(i + 2).isPunct(".")) continue;
                        String norm = LocalSchemaModel.normalizeIdentifier(next.unquoted);
                        if (norm.equals(selfNorm)) return true;
                        if (allInWith.contains(norm) && !declaredSoFar.contains(norm)) return true;
                    }
                }
            }
            return false;
        }

        private boolean parseIdentifierList(int from, int to, List<String> out) {
            int i = from;
            while (i < to) {
                SqlLexer.Token t = tokens.get(i);
                if (!t.isIdent()) return false;
                out.add(t.unquoted);
                i++;
                if (i < to) {
                    if (!tokens.get(i).isPunct(",")) return false;
                    i++;
                }
            }
            return !out.isEmpty();
        }

        private boolean startsWithSelectOrWith(int from, int to) {
            int i = from;
            while (i < to && tokens.get(i).isPunct("(")) i++;
            return i < to && (tokens.get(i).isKeyword("SELECT") || tokens.get(i).isKeyword("WITH"));
        }

        private static final class SetOperationSplit {
            final List<int[]> branches;
            final boolean hasDynamicSetOp;

            SetOperationSplit(List<int[]> branches, boolean hasDynamicSetOp) {
                this.branches = branches;
                this.hasDynamicSetOp = hasDynamicSetOp;
            }
        }

        private SetOperationSplit splitSetOperationBranches(int from, int to) {
            List<int[]> ranges = new ArrayList<>();
            boolean hasDynamicSetOp = false;
            int depth = 0;
            int branchStart = from;
            for (int i = from; i < to; i++) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isPunct("(")) depth++;
                else if (t.isPunct(")") && depth > 0) depth--;
                else if (depth == 0 && (t.isKeyword("UNION") || t.isKeyword("INTERSECT")
                        || t.isKeyword("EXCEPT") || t.isKeyword("MINUS"))) {
                    if (i > branchStart) {
                        ranges.add(new int[]{branchStart, i});
                    }
                    int next = i + 1;
                    if (next < to && (tokens.get(next).isKeyword("ALL") || tokens.get(next).isKeyword("DISTINCT"))) {
                        next++;
                    }
                    int opEnd = tokens.get(next - 1).end;
                    if (expanded.hasDynamicBranchOverlapping(t.start, opEnd)) {
                        hasDynamicSetOp = true;
                    }
                    branchStart = next;
                    i = next - 1;
                }
            }
            if (to > branchStart) {
                ranges.add(new int[]{branchStart, to});
            }
            return new SetOperationSplit(ranges, hasDynamicSetOp);
        }

        private int findTopLevelCompoundTailStart(int from, int to) {
            int depth = 0;
            for (int i = from; i < to; i++) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isPunct("(")) depth++;
                else if (t.isPunct(")") && depth > 0) depth--;
                else if (depth == 0) {
                    if ((t.isKeyword("ORDER") && i + 1 < to && tokens.get(i + 1).isKeyword("BY"))
                            || t.isKeyword("LIMIT")
                            || t.isKeyword("OFFSET")
                            || t.isKeyword("FETCH")
                            || (t.isKeyword("FOR") && i + 1 < to
                            && (tokens.get(i + 1).isKeyword("UPDATE")
                            || tokens.get(i + 1).isKeyword("SHARE")
                            || tokens.get(i + 1).isKeyword("NO")
                            || tokens.get(i + 1).isKeyword("KEY")))) {
                        return i;
                    }
                }
            }
            return -1;
        }

        private int findInsertSelectStart(int from, int to) {
            int depth = 0;
            for (int i = from + 1; i < to; i++) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isPunct("(")) depth++;
                else if (t.isPunct(")") && depth > 0) depth--;
                else if (depth == 0) {
                    if (t.isKeyword("VALUES") || t.isKeyword("VALUE")) return -1;
                    if (t.isKeyword("SELECT") || t.isKeyword("WITH")) return i;
                }
            }
            return -1;
        }

        private static final class RelationScanResult {
            boolean hasDynamicFrom;
            boolean hasNaturalJoin;
            boolean hasOpaque;
        }

        private RelationScanResult parseRelations(int mainStart, int end, StatementKind stKind,
                                                  Map<String, CteDefinition> visibleCtes, int depth,
                                                  List<RelationBinding> relations,
                                                  Map<String, RelationBinding> relationsByQualifier,
                                                  Set<String> duplicateQualifiers,
                                                  Map<Integer, Integer> skipParenRanges,
                                                  Set<Integer> nonColumnTokenStarts) {
            RelationScanResult res = new RelationScanResult();
            int depthParen = 0;
            int fromClauseStartOffset = -1;
            int fromClauseEndOffset = -1;

            for (int i = mainStart; i < end; i++) {
                SqlLexer.Token tok = tokens.get(i);
                if (tok.isPunct("(")) {
                    depthParen++;
                    continue;
                }
                if (tok.isPunct(")")) {
                    if (depthParen > 0) depthParen--;
                    continue;
                }
                if (depthParen > 0) continue;

                // Detect NATURAL JOIN
                if (tok.isKeyword("NATURAL")) {
                    res.hasNaturalJoin = true;
                    continue;
                }

                // Detect CROSS APPLY / OUTER APPLY
                if (tok.isKeyword("APPLY")) {
                    res.hasOpaque = true;
                    int cursor = i + 1;
                    if (cursor < end && tokens.get(cursor).isPunct("(")) {
                        int close = findMatchingParen(tokens, cursor, end);
                        if (close > cursor) {
                            skipParenRanges.put(cursor, close);
                            cursor = close + 1;
                            AliasResult ar = consumeOptionalAlias(cursor, end, skipParenRanges, nonColumnTokenStarts);
                            addRelation(new RelationBinding(RelationKind.OPAQUE, "APPLY", ar.alias, ar.alias,
                                    null, null, null, ar.explicitCols, false, true),
                                    relations, relationsByQualifier, duplicateQualifiers);
                            i = ar.nextIdx - 1;
                        }
                    }
                    continue;
                }

                // FROM <table_list>
                if (tok.isKeyword("FROM")) {
                    if (fromClauseStartOffset < 0) fromClauseStartOffset = tok.start;
                    int nextClause = findNextPostFromClauseStart(i + 1, end);
                    fromClauseEndOffset = nextClause < end ? tokens.get(nextClause).start : expanded.sql.length();

                    int cursor = i + 1;
                    while (cursor < end) {
                        int next = parseTableSource(cursor, end, visibleCtes, depth, true,
                                relations, relationsByQualifier, duplicateQualifiers,
                                skipParenRanges, nonColumnTokenStarts, res);
                        if (next == cursor) break;
                        cursor = next;
                        if (cursor < end && tokens.get(cursor).isPunct(",")) {
                            cursor++;
                            continue;
                        }
                        break;
                    }
                    i = cursor - 1;
                    continue;
                }

                // JOIN <table_source>
                if (tok.isKeyword("JOIN") || tok.isKeyword("STRAIGHT_JOIN")) {
                    if (fromClauseStartOffset < 0) {
                        fromClauseStartOffset = tok.start;
                        int nextClause = findNextPostFromClauseStart(i + 1, end);
                        fromClauseEndOffset = nextClause < end ? tokens.get(nextClause).start : expanded.sql.length();
                    }
                    int cursor = i + 1;
                    int next = parseTableSource(cursor, end, visibleCtes, depth, true,
                            relations, relationsByQualifier, duplicateQualifiers,
                            skipParenRanges, nonColumnTokenStarts, res);
                    if (next > cursor) i = next - 1;
                    continue;
                }

                // UPDATE [modifiers] <table_source> [, <table_source>]
                if (tok.isKeyword("UPDATE") && i == mainStart) {
                    int cursor = i + 1;
                    while (cursor < end && (tokens.get(cursor).isKeyword("LOW_PRIORITY")
                            || tokens.get(cursor).isKeyword("IGNORE") || tokens.get(cursor).isKeyword("ONLY"))) {
                        cursor++;
                    }
                    while (cursor < end) {
                        int next = parseTableSource(cursor, end, visibleCtes, depth, false,
                                relations, relationsByQualifier, duplicateQualifiers,
                                skipParenRanges, nonColumnTokenStarts, res);
                        if (next == cursor) break;
                        cursor = next;
                        if (cursor < end && tokens.get(cursor).isPunct(",")) {
                            cursor++;
                            continue;
                        }
                        break;
                    }
                    i = cursor - 1;
                    continue;
                }

                // INSERT / REPLACE [modifiers] [INTO] <table_source>
                if ((tok.isKeyword("INSERT") || tok.isKeyword("REPLACE")) && i == mainStart) {
                    int cursor = i + 1;
                    while (cursor < end && (tokens.get(cursor).isKeyword("LOW_PRIORITY")
                            || tokens.get(cursor).isKeyword("DELAYED") || tokens.get(cursor).isKeyword("HIGH_PRIORITY")
                            || tokens.get(cursor).isKeyword("IGNORE") || tokens.get(cursor).isKeyword("OR")
                            || tokens.get(cursor).isKeyword("REPLACE") || tokens.get(cursor).isKeyword("INTO"))) {
                        cursor++;
                    }
                    int next = parseTableSource(cursor, end, visibleCtes, depth, false,
                            relations, relationsByQualifier, duplicateQualifiers,
                            skipParenRanges, nonColumnTokenStarts, res);
                    if (next > cursor) i = next - 1;
                }
            }

            if (fromClauseStartOffset >= 0 && fromClauseEndOffset > fromClauseStartOffset) {
                List<int[]> childParenOffsets = new ArrayList<>();
                for (Map.Entry<Integer, Integer> entry : skipParenRanges.entrySet()) {
                    childParenOffsets.add(new int[]{tokens.get(entry.getKey()).end, tokens.get(entry.getValue()).start});
                }
                if (hasDynamicBranchOutsideChildRanges(fromClauseStartOffset, fromClauseEndOffset, childParenOffsets)) {
                    res.hasDynamicFrom = true;
                }
            }
            return res;
        }

        private boolean hasDynamicBranchOutsideChildRanges(int startOffset, int endOffset,
                                                           List<int[]> excludedChildRanges) {
            if (startOffset > endOffset) return false;
            for (DynamicSqlExpander.DynamicBranchSpan span : expanded.dynamicBranches) {
                boolean overlaps;
                if (span.expandedStart == span.expandedEnd) {
                    overlaps = startOffset <= span.expandedStart && span.expandedStart < endOffset;
                } else {
                    overlaps = span.expandedEnd > startOffset && span.expandedStart < endOffset;
                }
                if (!overlaps) continue;
                boolean insideChild = false;
                for (int[] child : excludedChildRanges) {
                    if (child[0] <= span.expandedStart && span.expandedEnd <= child[1]) {
                        insideChild = true;
                        break;
                    }
                }
                if (!insideChild) return true;
            }
            return false;
        }

        private int findNextPostFromClauseStart(int from, int end) {
            int depth = 0;
            for (int i = from; i < end; i++) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isPunct("(")) depth++;
                else if (t.isPunct(")") && depth > 0) depth--;
                else if (depth == 0 && (t.isKeyword("WHERE") || t.isKeyword("GROUP") || t.isKeyword("HAVING")
                        || t.isKeyword("ORDER") || t.isKeyword("LIMIT") || t.isKeyword("OFFSET")
                        || t.isKeyword("FETCH") || t.isKeyword("UNION") || t.isKeyword("INTERSECT")
                        || t.isKeyword("EXCEPT") || t.isKeyword("MINUS") || t.isKeyword("FOR") || t.isKeyword("SET")
                        || t.isKeyword("RETURNING") || t.isPunct(";"))) {
                    return i;
                }
            }
            return end;
        }

        private int parseTableSource(int idx, int end, Map<String, CteDefinition> visibleCtes, int depth,
                                     boolean allowTableFunction,
                                     List<RelationBinding> relations,
                                     Map<String, RelationBinding> relationsByQualifier,
                                     Set<String> duplicateQualifiers,
                                     Map<Integer, Integer> skipParenRanges,
                                     Set<Integer> nonColumnTokenStarts,
                                     RelationScanResult scanRes) {
            if (idx >= end) return idx;
            int cursor = idx;
            boolean lateral = false;
            if (tokens.get(cursor).isKeyword("LATERAL")) {
                lateral = true;
                scanRes.hasOpaque = true;
                cursor++;
                if (cursor >= end) return idx;
            }

            SqlLexer.Token first = tokens.get(cursor);

            // 1. Parenthesized derived table or parenthesized join/values
            if (first.isPunct("(")) {
                int close = findMatchingParen(tokens, cursor, end);
                if (close < 0) {
                    scanRes.hasOpaque = true;
                    return end;
                }
                skipParenRanges.put(cursor, close);
                boolean fromDyn = expanded.isInsideDynamicBranch(first.start, tokens.get(close).end);
                AliasResult ar = consumeOptionalAlias(close + 1, end, skipParenRanges, nonColumnTokenStarts);

                if (!lateral && startsWithSelectOrWith(cursor + 1, close)) {
                    QueryScope derivedScope = parseScope(
                            cursor + 1, close,
                            first.end, tokens.get(close).start,
                            null, ScopeKind.DERIVED_TABLE, false, visibleCtes, depth + 1);
                    String dispName = ar.alias != null ? ar.alias : "(subquery)";
                    addRelation(new RelationBinding(
                            RelationKind.DERIVED_TABLE, dispName, ar.alias, ar.alias,
                            null, null, derivedScope, ar.explicitCols, fromDyn, ar.badExplicitCols),
                            relations, relationsByQualifier, duplicateQualifiers);
                } else {
                    scanRes.hasOpaque = true;
                    String dispName = ar.alias != null ? ar.alias : "(opaque)";
                    addRelation(new RelationBinding(
                            RelationKind.OPAQUE, dispName, ar.alias, ar.alias,
                            null, null, null, ar.explicitCols, fromDyn, true),
                            relations, relationsByQualifier, duplicateQualifiers);
                }
                return consumePivotIfPresent(ar.nextIdx, end, skipParenRanges, nonColumnTokenStarts, scanRes);
            }

            // 2. Dynamic table name: FROM ${tableName}
            if (first.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                boolean fromDyn = expanded.isInsideDynamicBranch(first.start, first.end);
                AliasResult ar = consumeOptionalAlias(cursor + 1, end, skipParenRanges, nonColumnTokenStarts);
                DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(first.start, first.end);
                TableRef ref = new TableRef(null, first.text, ar.alias, first.start, first.end,
                        expanded.mapToDirectFileRange(first.start, first.end),
                        span != null && span.fromInclude, true);
                addRelation(new RelationBinding(
                        RelationKind.DYNAMIC_TABLE, first.text, ar.alias, ar.alias,
                        ref, null, null, ar.explicitCols, fromDyn, true),
                        relations, relationsByQualifier, duplicateQualifiers);
                return ar.nextIdx;
            }

            if (!first.isIdent() || (first.kind == SqlLexer.Kind.WORD && NON_ALIAS_KEYWORDS.contains(first.upper()))) {
                return idx;
            }

            // 3. Identifier or schema.identifier
            String schemaName = null;
            SqlLexer.Token tableTok = first;
            int next = cursor + 1;
            if (next + 1 < end && tokens.get(next).isPunct(".") && tokens.get(next + 1).isIdent()) {
                schemaName = first.unquoted;
                nonColumnTokenStarts.add(first.start);
                tableTok = tokens.get(next + 1);
                next += 2;
            }
            nonColumnTokenStarts.add(tableTok.start);

            // 3a. Table-valued function: func(...) / schema.func(...) / TABLE(...) (FROM/JOIN only, never INSERT col list)
            if (allowTableFunction && next < end && tokens.get(next).isPunct("(")) {
                int close = findMatchingParen(tokens, next, end);
                if (close < 0) {
                    scanRes.hasOpaque = true;
                    return end;
                }
                skipParenRanges.put(next, close);
                scanRes.hasOpaque = true;
                boolean fromDyn = expanded.isInsideDynamicBranch(first.start, tokens.get(close).end);
                AliasResult ar = consumeOptionalAlias(close + 1, end, skipParenRanges, nonColumnTokenStarts);
                String dispName = ar.alias != null ? ar.alias : tableTok.unquoted;
                addRelation(new RelationBinding(
                        RelationKind.OPAQUE, dispName, ar.alias, ar.alias != null ? ar.alias : tableTok.unquoted,
                        null, null, null, ar.explicitCols, fromDyn, true),
                        relations, relationsByQualifier, duplicateQualifiers);
                return ar.nextIdx;
            }

            // 3b. Optional alias
            boolean fromDyn = expanded.isInsideDynamicBranch(first.start, tableTok.end);
            AliasResult ar = consumeOptionalAlias(next, end, skipParenRanges, nonColumnTokenStarts);
            String normTable = LocalSchemaModel.normalizeIdentifier(tableTok.unquoted);
            String dispQual = ar.alias != null && !ar.alias.isEmpty() ? ar.alias : tableTok.unquoted;

            DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(tableTok.start, tableTok.end);
            TextRange fileRange = expanded.mapToDirectFileRange(tableTok.start, tableTok.end);
            TableRef ref = new TableRef(schemaName, tableTok.unquoted, ar.alias,
                    tableTok.start, tableTok.end, fileRange,
                    span != null && span.fromInclude, false);

            // CTE reference (only when unqualified)
            if (schemaName == null && visibleCtes.containsKey(normTable)) {
                CteDefinition cte = visibleCtes.get(normTable);
                addRelation(new RelationBinding(
                        RelationKind.CTE_REF, cte.name, ar.alias, dispQual,
                        ref, cte, null, ar.explicitCols, fromDyn, cte.opaque || cte.recursive),
                        relations, relationsByQualifier, duplicateQualifiers);
                return consumePivotIfPresent(ar.nextIdx, end, skipParenRanges, nonColumnTokenStarts, scanRes);
            }

            if (isSystemTable(ref.qualifiedOrSimpleName())) {
                addRelation(new RelationBinding(
                        RelationKind.SYSTEM_TABLE, ref.qualifiedOrSimpleName(), ar.alias, dispQual,
                        ref, null, null, ar.explicitCols, fromDyn, true),
                        relations, relationsByQualifier, duplicateQualifiers);
                return consumePivotIfPresent(ar.nextIdx, end, skipParenRanges, nonColumnTokenStarts, scanRes);
            }

            addRelation(new RelationBinding(
                    RelationKind.BASE_TABLE, ref.qualifiedOrSimpleName(), ar.alias, dispQual,
                    ref, null, null, ar.explicitCols, fromDyn, lateral),
                    relations, relationsByQualifier, duplicateQualifiers);
            return consumePivotIfPresent(ar.nextIdx, end, skipParenRanges, nonColumnTokenStarts, scanRes);
        }

        private int consumePivotIfPresent(int idx, int end, Map<Integer, Integer> skipParenRanges,
                                          Set<Integer> nonColumnTokenStarts, RelationScanResult scanRes) {
            int cursor = idx;
            while (cursor < end && (tokens.get(cursor).isKeyword("PIVOT") || tokens.get(cursor).isKeyword("UNPIVOT"))) {
                scanRes.hasOpaque = true;
                cursor++;
                if (cursor < end && tokens.get(cursor).isPunct("(")) {
                    int close = findMatchingParen(tokens, cursor, end);
                    if (close < 0) return end;
                    skipParenRanges.put(cursor, close);
                    cursor = close + 1;
                    AliasResult ar = consumeOptionalAlias(cursor, end, skipParenRanges, nonColumnTokenStarts);
                    cursor = ar.nextIdx;
                }
            }
            return cursor;
        }

        private static final class AliasResult {
            final @Nullable String alias;
            final List<String> explicitCols;
            final boolean badExplicitCols;
            final int nextIdx;

            AliasResult(@Nullable String alias, List<String> explicitCols, boolean badExplicitCols, int nextIdx) {
                this.alias = alias;
                this.explicitCols = explicitCols;
                this.badExplicitCols = badExplicitCols;
                this.nextIdx = nextIdx;
            }
        }

        private AliasResult consumeOptionalAlias(int idx, int end, Map<Integer, Integer> skipParenRanges,
                                                 Set<Integer> nonColumnTokenStarts) {
            if (idx >= end) return new AliasResult(null, Collections.emptyList(), false, idx);
            String alias = null;
            int cursor = idx;
            if (tokens.get(cursor).isKeyword("AS") && cursor + 1 < end && tokens.get(cursor + 1).isIdent()) {
                alias = tokens.get(cursor + 1).unquoted;
                nonColumnTokenStarts.add(tokens.get(cursor + 1).start);
                cursor += 2;
            } else if (isCandidateAlias(tokens.get(cursor))) {
                alias = tokens.get(cursor).unquoted;
                nonColumnTokenStarts.add(tokens.get(cursor).start);
                cursor++;
            }

            List<String> explicitCols = new ArrayList<>();
            boolean badCols = false;
            // Optional PG-style derived column alias list: AS sub(c1, c2)
            // Guard: do NOT consume INSERT INTO target (col1, col2) here! Only consume when preceded by explicit alias
            // AND not followed by VALUES/SELECT!
            if (alias != null && cursor < end && tokens.get(cursor).isPunct("(")) {
                int close = findMatchingParen(tokens, cursor, end);
                if (close > cursor) {
                    boolean looksLikeInsertCols = close + 1 < end
                            && (tokens.get(close + 1).isKeyword("VALUES")
                            || tokens.get(close + 1).isKeyword("VALUE")
                            || tokens.get(close + 1).isKeyword("SELECT"));
                    if (!looksLikeInsertCols && !startsWithSelectOrWith(cursor + 1, close)) {
                        badCols = !parseIdentifierList(cursor + 1, close, explicitCols);
                        skipParenRanges.put(cursor, close);
                        cursor = close + 1;
                    }
                }
            }

            return new AliasResult(alias, explicitCols, badCols, cursor);
        }

        private void addRelation(RelationBinding binding,
                                 List<RelationBinding> relations,
                                 Map<String, RelationBinding> relationsByQualifier,
                                 Set<String> duplicateQualifiers) {
            relations.add(binding);
            if (binding.effectiveQualifier != null) {
                if (relationsByQualifier.containsKey(binding.effectiveQualifier)) {
                    duplicateQualifiers.add(binding.effectiveQualifier);
                } else {
                    relationsByQualifier.put(binding.effectiveQualifier, binding);
                }
            }
        }

        private static final class SelectParseResult {
            final List<SelectProjection> projections = new ArrayList<>();
            final Set<String> aliases = new LinkedHashSet<>();
            boolean hasDynamicProjection;
            boolean hasOpaque;
        }

        private SelectParseResult parseSelectProjectionsInRange(int selectIdx, int end,
                                                                Map<Integer, Integer> skipParenRanges,
                                                                List<PendingScalarSubquery> pendingScalarSubqueries) {
            SelectParseResult result = new SelectParseResult();
            int i = selectIdx + 1;
            // Skip SELECT modifiers: DISTINCT [ON (...)], ALL, STRAIGHT_JOIN, SQL_CALC_FOUND_ROWS, TOP N / TOP (N) [PERCENT]
            while (i < end) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isKeyword("DISTINCT")) {
                    i++;
                    if (i < end && tokens.get(i).isKeyword("ON") && i + 1 < end && tokens.get(i + 1).isPunct("(")) {
                        int close = findMatchingParen(tokens, i + 1, end);
                        if (close > i + 1) {
                            i = close + 1;
                        }
                    }
                } else if (t.isKeyword("ALL") || t.isKeyword("STRAIGHT_JOIN") || t.isKeyword("SQL_CALC_FOUND_ROWS")) {
                    i++;
                } else if (t.isKeyword("TOP")) {
                    i++;
                    if (i < end && tokens.get(i).isPunct("(")) {
                        int close = findMatchingParen(tokens, i, end);
                        i = close > i ? close + 1 : i + 1;
                    } else if (i < end) {
                        i++;
                    }
                    if (i < end && tokens.get(i).isKeyword("PERCENT")) i++;
                } else {
                    break;
                }
            }

            int fromIdx = findTopLevelKeyword(tokens, i, end, "FROM");
            int projEndIdx = fromIdx >= 0 ? fromIdx : end;
            int projStartOffset = i < end ? tokens.get(i).start : tokens.get(selectIdx).end;
            int projEndOffset = projEndIdx < end ? tokens.get(projEndIdx).start
                    : (end > selectIdx ? tokens.get(end - 1).end : expanded.sql.length());

            int parenDepth = 0;
            int itemStart = i;
            for (int k = i; k <= projEndIdx; k++) {
                if (k < projEndIdx) {
                    SqlLexer.Token t = tokens.get(k);
                    if (t.isPunct("(")) parenDepth++;
                    else if (t.isPunct(")") && parenDepth > 0) parenDepth--;
                    else if (parenDepth == 0 && (t.isKeyword("UNION") || t.isKeyword("INTERSECT")
                            || t.isKeyword("EXCEPT") || t.isKeyword("MINUS") || t.isKeyword("WHERE") || t.isPunct(";"))) {
                        analyzeProjectionItem(itemStart, k, skipParenRanges, pendingScalarSubqueries, result);
                        break;
                    }
                }
                if (k == projEndIdx || (parenDepth == 0 && tokens.get(k).isPunct(","))) {
                    if (k > itemStart) {
                        analyzeProjectionItem(itemStart, k, skipParenRanges, pendingScalarSubqueries, result);
                    }
                    itemStart = k + 1;
                }
            }
            List<int[]> scalarOffsets = new ArrayList<>(pendingScalarSubqueries.size());
            for (PendingScalarSubquery pss : pendingScalarSubqueries) {
                scalarOffsets.add(new int[]{tokens.get(pss.openParenIdx).end, tokens.get(pss.closeParenIdx).start});
            }
            if (hasDynamicBranchOutsideChildRanges(projStartOffset, projEndOffset, scalarOffsets)) {
                result.hasDynamicProjection = true;
            }
            return result;
        }

        private void analyzeProjectionItem(int from, int to,
                                           Map<Integer, Integer> skipParenRanges,
                                           List<PendingScalarSubquery> pendingScalarSubqueries,
                                           SelectParseResult out) {
            if (from >= to) return;
            int startOff = tokens.get(from).start;
            int endOff = tokens.get(to - 1).end;
            // Check whether this item is a scalar subquery so inner WHERE <if> doesn't mark outer projection dynamic
            List<int[]> itemExcluded = Collections.emptyList();
            for (int i = from; i < to; i++) {
                if (tokens.get(i).kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                    out.hasDynamicProjection = true;
                    return;
                }
            }

            // Single wildcard: *
            if (to - from == 1 && tokens.get(from).isOperator("*")) {
                boolean fromDyn = expanded.hasDynamicBranchOverlapping(startOff, endOff);
                if (fromDyn) out.hasDynamicProjection = true;
                out.projections.add(new SelectProjection(null, null, null, true, false, null, fromDyn, startOff, endOff));
                return;
            }
            // Qualified wildcard: t.*
            if (to - from == 3 && tokens.get(from).isIdent() && tokens.get(from + 1).isPunct(".")
                    && tokens.get(from + 2).isOperator("*")) {
                boolean fromDyn = expanded.hasDynamicBranchOverlapping(startOff, endOff);
                if (fromDyn) out.hasDynamicProjection = true;
                out.projections.add(new SelectProjection(
                        tokens.get(from).unquoted, null, null, true, false, null, fromDyn, startOff, endOff));
                return;
            }

            // Check trailing alias: ... AS alias OR ... alias
            String alias = null;
            int exprEnd = to;
            if (to - from >= 3 && tokens.get(to - 2).isKeyword("AS") && tokens.get(to - 1).isIdent()) {
                alias = tokens.get(to - 1).unquoted;
                exprEnd = to - 2;
            } else if (to - from >= 2 && tokens.get(to - 1).isIdent()
                    && canPrecedeImplicitProjectionAlias(tokens.get(to - 2))
                    && isCandidateAlias(tokens.get(to - 1))
                    && !SQL_KEYWORDS.contains(tokens.get(to - 1).upper())) {
                alias = tokens.get(to - 1).unquoted;
                exprEnd = to - 1;
            }

            if (alias != null) {
                out.aliases.add(LocalSchemaModel.normalizeIdentifier(alias));
            }

            // Single parenthesized scalar subquery: (SELECT ...) [AS alias]
            if (exprEnd - from >= 3 && tokens.get(from).isPunct("(")
                    && findMatchingParen(tokens, from, exprEnd) == exprEnd - 1
                    && startsWithSelectOrWith(from + 1, exprEnd - 1)) {
                int close = exprEnd - 1;
                skipParenRanges.put(from, close);
                itemExcluded = Collections.singletonList(new int[]{tokens.get(from).end, tokens.get(close).start});
                boolean fromDyn = hasDynamicBranchOutsideChildRanges(startOff, endOff, itemExcluded);
                if (fromDyn) out.hasDynamicProjection = true;
                int projIdx = out.projections.size();
                pendingScalarSubqueries.add(new PendingScalarSubquery(projIdx, from, close));
                out.projections.add(new SelectProjection(
                        null, null, alias, false, false, null, fromDyn, startOff, endOff));
                return;
            }

            boolean fromDyn = expanded.hasDynamicBranchOverlapping(startOff, endOff);
            if (fromDyn) {
                out.hasDynamicProjection = true;
            }

            // Simple column: col
            if (exprEnd - from == 1 && tokens.get(from).isIdent()
                    && (tokens.get(from).kind == SqlLexer.Kind.QUOTED_IDENT
                    || !SQL_KEYWORDS.contains(tokens.get(from).upper()))) {
                out.projections.add(new SelectProjection(
                        null, tokens.get(from).unquoted, alias, false, false, null, fromDyn, startOff, endOff));
                return;
            }
            // Qualified column: qual.col
            if (exprEnd - from == 3 && tokens.get(from).isIdent()
                    && tokens.get(from + 1).isPunct(".") && tokens.get(from + 2).isIdent()
                    && (tokens.get(from + 2).kind == SqlLexer.Kind.QUOTED_IDENT
                    || !SQL_KEYWORDS.contains(tokens.get(from + 2).upper()))) {
                out.projections.add(new SelectProjection(
                        tokens.get(from).unquoted, tokens.get(from + 2).unquoted, alias,
                        false, false, null, fromDyn, startOff, endOff));
                return;
            }
            // 3-part qualified column: schema.table.col
            if (exprEnd - from == 5 && tokens.get(from).isIdent()
                    && tokens.get(from + 1).isPunct(".") && tokens.get(from + 2).isIdent()
                    && tokens.get(from + 3).isPunct(".") && tokens.get(from + 4).isIdent()
                    && (tokens.get(from + 4).kind == SqlLexer.Kind.QUOTED_IDENT
                    || !SQL_KEYWORDS.contains(tokens.get(from + 4).upper()))) {
                out.projections.add(new SelectProjection(
                        tokens.get(from + 2).unquoted, tokens.get(from + 4).unquoted, alias,
                        false, false, null, fromDyn, startOff, endOff));
                return;
            }

            // Complex expression (aggregate, arithmetic, CASE, literal, etc.)
            out.projections.add(new SelectProjection(
                    null, null, alias, false, true, null, fromDyn, startOff, endOff));
        }

        private boolean canPrecedeImplicitProjectionAlias(SqlLexer.Token prev) {
            if (prev.isPunct(".") || prev.isPunct("(") || prev.isPunct(",")) return false;
            if (prev.kind == SqlLexer.Kind.OPERATOR) return false;
            if (prev.kind == SqlLexer.Kind.WORD && IMPLICIT_ALIAS_BLOCKING_PREV_KEYWORDS.contains(prev.upper())) {
                return false;
            }
            return true;
        }

        private static final class PendingSubquery {
            final int openParenIdx;
            final int closeParenIdx;

            PendingSubquery(int openParenIdx, int closeParenIdx) {
                this.openParenIdx = openParenIdx;
                this.closeParenIdx = closeParenIdx;
            }
        }

        private boolean extractColumnsAndFindSubqueries(int mainStart, int end, StatementKind kind,
                                                        Map<Integer, Integer> skipParenRanges,
                                                        Set<Integer> nonColumnTokenStarts,
                                                        Set<String> selectAliases,
                                                        List<ColumnRef> outCols,
                                                        List<PendingSubquery> outSubqueries) {
            boolean opaque = false;
            ColumnContext currentCtx = kind == StatementKind.UNKNOWN ? ColumnContext.SELECT_PROJECTION : ColumnContext.OTHER;
            int parenDepth = 0;
            boolean inFromTableList = false;

            for (int i = mainStart; i < end; i++) {
                SqlLexer.Token tok = tokens.get(i);

                if (tok.isPunct("(")) {
                    // Already parsed as derived table, scalar projection subquery, table function, or column alias list
                    Integer skipClose = skipParenRanges.get(i);
                    if (skipClose != null) {
                        i = skipClose;
                        continue;
                    }
                    // Skip INSERT column list here because InsertInfo already collects INSERT_TARGET columns.
                    if (kind == StatementKind.INSERT && parenDepth == 0 && currentCtx == ColumnContext.OTHER) {
                        int close = findMatchingParen(tokens, i, end);
                        if (close > i) {
                            i = close;
                            continue;
                        }
                    }
                    // Detect nested subquery expression: (SELECT ...) / (WITH ...)
                    if (startsWithSelectOrWith(i + 1, end)) {
                        int close = findMatchingParen(tokens, i, end);
                        if (close < 0) {
                            opaque = true;
                            break;
                        }
                        outSubqueries.add(new PendingSubquery(i, close));
                        i = close;
                        continue;
                    }
                    parenDepth++;
                    continue;
                }
                if (tok.isPunct(")")) {
                    if (parenDepth > 0) parenDepth--;
                    continue;
                }

                if (parenDepth == 0 && tok.kind == SqlLexer.Kind.WORD) {
                    String up = tok.upper();
                    if ("SELECT".equals(up)) {
                        currentCtx = ColumnContext.SELECT_PROJECTION;
                        inFromTableList = false;
                        continue;
                    }
                    if ("FROM".equals(up)) {
                        currentCtx = ColumnContext.OTHER;
                        inFromTableList = true;
                        continue;
                    }
                    if ("JOIN".equals(up) || "STRAIGHT_JOIN".equals(up)) {
                        inFromTableList = true;
                        continue;
                    }
                    if ("ON".equals(up) || "USING".equals(up)) {
                        currentCtx = ColumnContext.JOIN_ON;
                        inFromTableList = false;
                        continue;
                    }
                    if ("WHERE".equals(up)) {
                        currentCtx = ColumnContext.WHERE_CLAUSE;
                        inFromTableList = false;
                        continue;
                    }
                    if ("SET".equals(up)) {
                        currentCtx = ColumnContext.SET_TARGET;
                        inFromTableList = false;
                        continue;
                    }
                    if ("GROUP".equals(up) || "ORDER".equals(up) || "HAVING".equals(up)) {
                        currentCtx = ColumnContext.GROUP_ORDER;
                        inFromTableList = false;
                        continue;
                    }
                    if ("LIMIT".equals(up) || "OFFSET".equals(up) || "VALUES".equals(up) || "VALUE".equals(up)
                            || "FETCH".equals(up) || "FOR".equals(up)) {
                        currentCtx = ColumnContext.OTHER;
                        inFromTableList = false;
                        continue;
                    }
                }

                if (inFromTableList && parenDepth == 0) continue;

                // 3-part qualified column: schema.table.col
                if (tok.isIdent() && i + 4 < end
                        && tokens.get(i + 1).isPunct(".") && tokens.get(i + 2).isIdent()
                        && tokens.get(i + 3).isPunct(".") && tokens.get(i + 4).isIdent()) {
                    SqlLexer.Token tableTok = tokens.get(i + 2);
                    SqlLexer.Token colTok = tokens.get(i + 4);
                    if (colTok.kind == SqlLexer.Kind.WORD && SQL_KEYWORDS.contains(colTok.upper())) {
                        // Incomplete typing like "schema.table. FROM ..." -> do not swallow the clause keyword
                        i += 3;
                        continue;
                    }
                    if (!nonColumnTokenStarts.contains(colTok.start)
                            && !(i + 5 < end && tokens.get(i + 5).isPunct("("))) {
                        DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(colTok.start, colTok.end);
                        outCols.add(new ColumnRef(tableTok.unquoted, colTok.unquoted, colTok.start, colTok.end,
                                expanded.mapToDirectFileRange(colTok.start, colTok.end),
                                span != null && span.fromInclude, currentCtx));
                    }
                    i += 4;
                    continue;
                }

                // 2-part qualified column: qual.col
                if (tok.isIdent() && i + 2 < end && tokens.get(i + 1).isPunct(".") && tokens.get(i + 2).isIdent()) {
                    SqlLexer.Token colTok = tokens.get(i + 2);
                    if (colTok.kind == SqlLexer.Kind.WORD && SQL_KEYWORDS.contains(colTok.upper())) {
                        // Incomplete typing like "e. FROM ..." -> do not treat keyword as column or swallow it
                        i += 1;
                        continue;
                    }
                    if (nonColumnTokenStarts.contains(colTok.start)) {
                        i += 2;
                        continue;
                    }
                    // Skip method/function call like pkg.func(...)
                    if (i + 3 < end && tokens.get(i + 3).isPunct("(")) {
                        i += 2;
                        continue;
                    }
                    DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(colTok.start, colTok.end);
                    outCols.add(new ColumnRef(tok.unquoted, colTok.unquoted, colTok.start, colTok.end,
                            expanded.mapToDirectFileRange(colTok.start, colTok.end),
                            span != null && span.fromInclude, currentCtx));
                    i += 2;
                    continue;
                }

                // Unqualified column in column-bearing clauses
                if (tok.isIdent() && !nonColumnTokenStarts.contains(tok.start)) {
                    if (currentCtx == ColumnContext.OTHER) continue;
                    if (tok.kind == SqlLexer.Kind.WORD && SQL_KEYWORDS.contains(tok.upper())) continue;
                    // Skip function names: func(...)
                    if (i + 1 < end && tokens.get(i + 1).isPunct("(")) continue;
                    // Skip qualifier part of qual.*
                    if (i + 1 < end && tokens.get(i + 1).isPunct(".")) continue;
                    // Skip right side of dot
                    if (i > mainStart && tokens.get(i - 1).isPunct(".")) continue;
                    // Skip explicit alias right after AS
                    if (i > mainStart && tokens.get(i - 1).isKeyword("AS")) continue;
                    // Skip implicit SELECT projection alias at depth 0
                    if (currentCtx == ColumnContext.SELECT_PROJECTION && parenDepth == 0 && i > mainStart
                            && isImplicitProjectionAliasPosition(tokens, i)) {
                        continue;
                    }

                    DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(tok.start, tok.end);
                    outCols.add(new ColumnRef(null, tok.unquoted, tok.start, tok.end,
                            expanded.mapToDirectFileRange(tok.start, tok.end),
                            span != null && span.fromInclude, currentCtx));
                }
            }
            return opaque;
        }
    }

    private static int findMainStartAfterWith(List<SqlLexer.Token> tokens, int from, int end) {
        if (from >= end || !tokens.get(from).isKeyword("WITH")) return from;
        int i = from + 1;
        if (i < end && tokens.get(i).isKeyword("RECURSIVE")) i++;
        while (i < end) {
            if (!tokens.get(i).isIdent()) break;
            i++;
            if (i < end && tokens.get(i).isPunct("(")) {
                int close = findMatchingParen(tokens, i, end);
                if (close < 0) return end;
                i = close + 1;
            }
            if (i < end && tokens.get(i).isKeyword("AS")) {
                i++;
                if (i < end && tokens.get(i).isKeyword("NOT")) i++;
                if (i < end && tokens.get(i).isKeyword("MATERIALIZED")) i++;
            }
            if (i < end && tokens.get(i).isPunct("(")) {
                int close = findMatchingParen(tokens, i, end);
                if (close < 0) return end;
                i = close + 1;
            }
            if (i < end && tokens.get(i).isPunct(",")) {
                i++;
                continue;
            }
            break;
        }
        return i;
    }

    private static boolean isCandidateAlias(SqlLexer.Token tok) {
        if (!tok.isIdent()) return false;
        if (tok.kind == SqlLexer.Kind.QUOTED_IDENT) return true;
        return !NON_ALIAS_KEYWORDS.contains(tok.upper());
    }

    @Nullable
    private static InsertInfo parseInsertInfo(List<SqlLexer.Token> tokens, int start,
                                              DynamicSqlExpander.ExpandedSql expanded,
                                              List<TableRef> tableRefs) {
        if (tableRefs.isEmpty()) return null;
        TableRef target = tableRefs.get(0);
        int n = tokens.size();

        int i = start + 1;
        while (i < n && tokens.get(i).end <= target.tokenEnd) i++;
        if (i < n && tokens.get(i).isKeyword("AS") && i + 1 < n) i += 2;

        List<ColumnRef> targetCols = new ArrayList<>();
        boolean hasExplicitCols = false;
        if (i < n && tokens.get(i).isPunct("(")) {
            int close = findMatchingParen(tokens, i, n);
            if (close > i) {
                if (i + 1 < close && !tokens.get(i + 1).isKeyword("SELECT")) {
                    hasExplicitCols = true;
                    for (int k = i + 1; k < close; k++) {
                        SqlLexer.Token t = tokens.get(k);
                        if (t.isIdent()) {
                            DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(t.start, t.end);
                            targetCols.add(new ColumnRef(null, t.unquoted, t.start, t.end,
                                    expanded.mapToDirectFileRange(t.start, t.end),
                                    span != null && span.fromInclude, ColumnContext.INSERT_TARGET));
                        }
                    }
                }
                i = close + 1;
            }
        }

        int valuesIdx = -1;
        for (int k = i; k < n; k++) {
            if (tokens.get(k).isKeyword("VALUES") || tokens.get(k).isKeyword("VALUE")) {
                valuesIdx = k;
                break;
            }
            if (tokens.get(k).isKeyword("SELECT")) break;
        }

        List<Integer> tupleCounts = new ArrayList<>();
        boolean hasValues = valuesIdx >= 0;
        boolean countable = hasValues && !expanded.hasDynamicTags && !expanded.hasUnresolvedInclude
                && !expanded.hasAmbiguousInclude;

        if (hasValues) {
            int cursor = valuesIdx + 1;
            while (cursor < n && tokens.get(cursor).isPunct("(")) {
                int close = findMatchingParen(tokens, cursor, n);
                if (close < 0) {
                    countable = false;
                    break;
                }
                int exprCount = countTopLevelExpressions(tokens, cursor + 1, close);
                tupleCounts.add(exprCount);
                cursor = close + 1;
                if (cursor < n && tokens.get(cursor).isPunct(",")) {
                    cursor++;
                    continue;
                }
                break;
            }
        }

        return new InsertInfo(target, targetCols, tupleCounts, hasExplicitCols, hasValues, countable);
    }

    private static int countTopLevelExpressions(List<SqlLexer.Token> tokens, int from, int to) {
        if (from >= to) return 0;
        int count = 1;
        int depth = 0;
        for (int i = from; i < to; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isPunct(",")) count++;
        }
        return count;
    }

    private static boolean isImplicitProjectionAliasPosition(List<SqlLexer.Token> tokens, int idx) {
        SqlLexer.Token prev = tokens.get(idx - 1);
        if (prev.kind == SqlLexer.Kind.WORD && IMPLICIT_ALIAS_BLOCKING_PREV_KEYWORDS.contains(prev.upper())) {
            return false;
        }
        if (idx >= 2 && tokens.get(idx - 2).isKeyword("TOP")) {
            return false;
        }
        if (idx >= 3 && prev.isKeyword("PERCENT") && tokens.get(idx - 3).isKeyword("TOP")) {
            return false;
        }
        return prev.isIdent() || prev.isPunct(")") || prev.kind == SqlLexer.Kind.NUMBER
                || prev.kind == SqlLexer.Kind.STRING || prev.kind == SqlLexer.Kind.PLACEHOLDER_HASH;
    }

    private static int findTopLevelKeyword(List<SqlLexer.Token> tokens, int from, int to, String keyword) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isKeyword(keyword)) return i;
        }
        return -1;
    }

    private static boolean isTautologyWhere(List<SqlLexer.Token> tokens, int whereIdx) {
        int n = tokens.size();
        int end = n;
        int depth = 0;
        for (int i = whereIdx + 1; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && (t.isKeyword("GROUP") || t.isKeyword("ORDER") || t.isKeyword("HAVING")
                    || t.isKeyword("LIMIT") || t.isKeyword("OFFSET") || t.isKeyword("FETCH")
                    || t.isKeyword("UNION") || t.isKeyword("INTERSECT") || t.isKeyword("EXCEPT")
                    || t.isKeyword("MINUS") || t.isKeyword("RETURNING") || t.isPunct(";"))) {
                end = i;
                break;
            }
        }
        if (whereIdx + 1 >= end) return false;

        List<List<SqlLexer.Token>> orBranches = splitTopLevelOr(tokens, whereIdx + 1, end);
        for (List<SqlLexer.Token> branch : orBranches) {
            if (isAlwaysTruePredicate(branch)) {
                return true;
            }
        }
        return false;
    }

    private static List<List<SqlLexer.Token>> splitTopLevelOr(List<SqlLexer.Token> tokens, int from, int to) {
        List<List<SqlLexer.Token>> out = new ArrayList<>();
        int depth = 0;
        int start = from;
        for (int i = from; i < to; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isKeyword("OR")) {
                if (i > start) out.add(tokens.subList(start, i));
                start = i + 1;
            }
        }
        if (to > start) out.add(tokens.subList(start, to));
        return out;
    }

    private static boolean isAlwaysTruePredicate(List<SqlLexer.Token> expr) {
        int s = 0;
        int e = expr.size();
        while (s < e && expr.get(s).isPunct("(") && expr.get(e - 1).isPunct(")")
                && findMatchingParen(expr, s, e) == e - 1) {
            s++;
            e--;
        }
        int len = e - s;
        if (len == 1 && expr.get(s).isKeyword("TRUE")) return true;
        if (len == 3 && expr.get(s + 1).isOperator("=")) {
            SqlLexer.Token left = expr.get(s);
            SqlLexer.Token right = expr.get(s + 2);
            if (left.kind == SqlLexer.Kind.NUMBER && right.kind == SqlLexer.Kind.NUMBER
                    && left.text.equals(right.text)) {
                return true;
            }
            if (left.kind == SqlLexer.Kind.STRING && right.kind == SqlLexer.Kind.STRING
                    && left.unquoted.equals(right.unquoted)) {
                return true;
            }
        }
        return false;
    }

    private static void detectDollarRisks(List<SqlLexer.Token> tokens,
                                          DynamicSqlExpander.ExpandedSql expanded,
                                          List<DollarRisk> out) {
        ColumnContext ctx = ColumnContext.OTHER;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token tok = tokens.get(i);
            if (tok.isPunct("(")) depth++;
            else if (tok.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && tok.kind == SqlLexer.Kind.WORD) {
                String up = tok.upper();
                if ("WHERE".equals(up)) ctx = ColumnContext.WHERE_CLAUSE;
                else if ("SET".equals(up)) ctx = ColumnContext.SET_TARGET;
                else if ("VALUES".equals(up) || "VALUE".equals(up)) ctx = ColumnContext.INSERT_TARGET;
                else if ("ORDER".equals(up) || "GROUP".equals(up)) ctx = ColumnContext.GROUP_ORDER;
                else if ("FROM".equals(up) || "JOIN".equals(up)) ctx = ColumnContext.OTHER;
            }

            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                DynamicSqlExpander.SourceSpan span = expanded.findSourceSpan(tok.start, tok.end);
                boolean highRiskCtx = ctx == ColumnContext.WHERE_CLAUSE
                        || ctx == ColumnContext.SET_TARGET
                        || ctx == ColumnContext.INSERT_TARGET
                        || (i > 0 && isComparisonOrValueOperator(tokens.get(i - 1)));
                out.add(new DollarRisk(tok.text, tok.start, tok.end,
                        expanded.mapToDirectFileRange(tok.start, tok.end),
                        span != null && span.fromInclude, highRiskCtx));
            }
        }
    }

    private static boolean isComparisonOrValueOperator(SqlLexer.Token tok) {
        return tok.isOperator("=") || tok.isOperator("!=") || tok.isOperator("<>")
                || tok.isOperator("<") || tok.isOperator(">") || tok.isOperator("<=")
                || tok.isOperator(">=") || tok.isKeyword("LIKE") || tok.isKeyword("IN");
    }

    private static void detectSyntaxIssues(List<SqlLexer.Token> tokens,
                                           DynamicSqlExpander.ExpandedSql expanded,
                                           List<SyntaxIssue> out) {
        int n = tokens.size();
        for (int i = 0; i < n; i++) {
            SqlLexer.Token cur = tokens.get(i);
            SqlLexer.Token next = i + 1 < n ? tokens.get(i + 1) : null;

            if (cur.isPunct(",") && next != null) {
                if (next.isPunct(")") || (next.kind == SqlLexer.Kind.WORD
                        && CLAUSE_BOUNDARY_KEYWORDS.contains(next.upper()))) {
                    out.add(new SyntaxIssue("Trailing comma before '" + next.text + "' in expanded SQL",
                            cur.start, cur.end, expanded.mapToDirectFileRange(cur.start, cur.end)));
                }
            }

            if (cur.isKeyword("WHERE")) {
                if (next == null || next.isPunct(";") || next.isKeyword("ORDER") || next.isKeyword("GROUP")
                        || next.isKeyword("HAVING") || next.isKeyword("LIMIT") || next.isKeyword("OFFSET")
                        || next.isKeyword("UNION") || next.isKeyword("INTERSECT") || next.isKeyword("EXCEPT")
                        || next.isKeyword("MINUS")) {
                    out.add(new SyntaxIssue("Empty WHERE clause in expanded SQL",
                            cur.start, cur.end, expanded.mapToDirectFileRange(cur.start, cur.end)));
                } else if (next.isKeyword("AND") || next.isKeyword("OR")) {
                    out.add(new SyntaxIssue("Leading '" + next.text + "' directly after WHERE (consider using <where> or <trim>)",
                            next.start, next.end, expanded.mapToDirectFileRange(next.start, next.end)));
                }
            }

            if (cur.isKeyword("SET") && next != null && (next.isKeyword("WHERE") || next.isPunct(";"))) {
                out.add(new SyntaxIssue("Empty SET clause before '" + next.text + "' in expanded SQL",
                        cur.start, cur.end, expanded.mapToDirectFileRange(cur.start, cur.end)));
            }

            if ((cur.isKeyword("AND") || cur.isKeyword("OR")) && next != null
                    && (next.isKeyword("AND") || next.isKeyword("OR"))) {
                out.add(new SyntaxIssue("Consecutive logical operators '" + cur.text + " " + next.text + "' in expanded SQL",
                        next.start, next.end, expanded.mapToDirectFileRange(next.start, next.end)));
            }
        }
    }

    private static int findMatchingParen(List<SqlLexer.Token> tokens, int openIdx, int limit) {
        int depth = 0;
        for (int i = openIdx; i < limit; i++) {
            if (tokens.get(i).isPunct("(")) depth++;
            else if (tokens.get(i).isPunct(")")) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }
}
