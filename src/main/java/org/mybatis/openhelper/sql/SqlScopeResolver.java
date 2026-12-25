package org.mybatis.openhelper.sql;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Memoized scope-aware resolver for {@link SqlAnalyzer.QueryScope} trees against a
 * {@link LocalSchemaModel.LocalSchema}. Resolves visible relations with strict lexical
 * isolation (derived tables and CTEs do not inherit outer aliases; outer scopes never see
 * inner aliases; correlated expression subqueries inherit outer aliases with local shadowing),
 * maps column aliases and explicit CTE/derived column lists across layers, traces columns back
 * to their originating local DDL column when uniquely determinable, and fails closed on
 * duplicate column names, dynamic uncertain branches, recursive CTEs, and complex SQL.
 */
public final class SqlScopeResolver {
    public static final class ResolvedColumn {
        public final String exposedName;
        public final String normalizedName;
        public final boolean ambiguous;
        public final boolean expression;
        public final @Nullable String ownerLabel;
        public final @Nullable LocalSchemaModel.SchemaTable sourceTable;
        public final @Nullable LocalSchemaModel.SchemaColumn sourceColumn;

        public ResolvedColumn(@NotNull String exposedName, boolean ambiguous, boolean expression,
                              @Nullable String ownerLabel,
                              @Nullable LocalSchemaModel.SchemaTable sourceTable,
                              @Nullable LocalSchemaModel.SchemaColumn sourceColumn) {
            this.exposedName = exposedName;
            this.normalizedName = LocalSchemaModel.normalizeIdentifier(exposedName);
            this.ambiguous = ambiguous;
            this.expression = expression;
            this.ownerLabel = ownerLabel;
            this.sourceTable = ambiguous ? null : sourceTable;
            this.sourceColumn = ambiguous ? null : sourceColumn;
        }

        @NotNull
        public String presentableType(boolean includeSourceOrigin) {
            if (ambiguous) return "ambiguous column";
            if (sourceTable != null && sourceColumn != null) {
                String colType = sourceColumn.presentableType();
                if (includeSourceOrigin) {
                    String origin = sourceTable.name + "." + sourceColumn.name;
                    return colType.isEmpty() ? origin : origin + " • " + colType;
                }
                return colType;
            }
            if (expression) return "SQL expression";
            return ownerLabel != null && !ownerLabel.isEmpty() ? ownerLabel : "SQL projection";
        }
    }

    public static final class ResolvedRelationSchema {
        public final SqlAnalyzer.RelationBinding binding;
        public final boolean analyzable;
        public final List<ResolvedColumn> orderedColumns;
        public final Map<String, ResolvedColumn> columnsByName;
        public final Set<String> duplicateColumnNames;
        public final @Nullable LocalSchemaModel.SchemaTable baseTable;
        public final @Nullable LocalSchemaModel.SchemaView baseView;
        public final boolean hasUnresolvedProjection;

        ResolvedRelationSchema(@NotNull SqlAnalyzer.RelationBinding binding, boolean analyzable,
                               @NotNull List<ResolvedColumn> orderedColumns,
                               @NotNull Map<String, ResolvedColumn> columnsByName,
                               @NotNull Set<String> duplicateColumnNames,
                               @Nullable LocalSchemaModel.SchemaTable baseTable) {
            this(binding, analyzable, orderedColumns, columnsByName, duplicateColumnNames, baseTable, null, false);
        }

        ResolvedRelationSchema(@NotNull SqlAnalyzer.RelationBinding binding, boolean analyzable,
                               @NotNull List<ResolvedColumn> orderedColumns,
                               @NotNull Map<String, ResolvedColumn> columnsByName,
                               @NotNull Set<String> duplicateColumnNames,
                               @Nullable LocalSchemaModel.SchemaTable baseTable,
                               @Nullable LocalSchemaModel.SchemaView baseView) {
            this(binding, analyzable, orderedColumns, columnsByName, duplicateColumnNames, baseTable, baseView, false);
        }

        ResolvedRelationSchema(@NotNull SqlAnalyzer.RelationBinding binding, boolean analyzable,
                               @NotNull List<ResolvedColumn> orderedColumns,
                               @NotNull Map<String, ResolvedColumn> columnsByName,
                               @NotNull Set<String> duplicateColumnNames,
                               @Nullable LocalSchemaModel.SchemaTable baseTable,
                               @Nullable LocalSchemaModel.SchemaView baseView,
                               boolean hasUnresolvedProjection) {
            this.binding = binding;
            this.analyzable = analyzable;
            this.orderedColumns = Collections.unmodifiableList(orderedColumns);
            this.columnsByName = Collections.unmodifiableMap(columnsByName);
            this.duplicateColumnNames = Collections.unmodifiableSet(duplicateColumnNames);
            this.baseTable = baseTable;
            this.baseView = baseView;
            this.hasUnresolvedProjection = hasUnresolvedProjection;
        }
    }

    public static final class ViewOutput {
        public static final ViewOutput UNANALYZABLE = new ViewOutput(
                false, Collections.emptyList(), Collections.emptyMap(), Collections.emptySet());

        public final boolean analyzable;
        public final List<ResolvedColumn> orderedColumns;
        public final Map<String, ResolvedColumn> columnsByName;
        public final Set<String> duplicateColumnNames;

        ViewOutput(boolean analyzable,
                   @NotNull List<ResolvedColumn> orderedColumns,
                   @NotNull Map<String, ResolvedColumn> columnsByName,
                   @NotNull Set<String> duplicateColumnNames) {
            this.analyzable = analyzable;
            this.orderedColumns = Collections.unmodifiableList(orderedColumns);
            this.columnsByName = Collections.unmodifiableMap(columnsByName);
            this.duplicateColumnNames = Collections.unmodifiableSet(duplicateColumnNames);
        }
    }

    public static final class ScopeOutput {
        public final SqlAnalyzer.QueryScope scope;
        public final boolean analyzable;
        public final boolean positionalAnalyzable;
        public final List<ResolvedColumn> orderedColumns;
        public final List<ResolvedColumn> positionalColumns;
        public final Map<String, ResolvedColumn> columnsByName;
        public final Set<String> duplicateColumnNames;
        public final boolean hasUnresolvedProjection;

        ScopeOutput(@NotNull SqlAnalyzer.QueryScope scope, boolean analyzable,
                    @NotNull List<ResolvedColumn> orderedColumns,
                    @NotNull Map<String, ResolvedColumn> columnsByName,
                    @NotNull Set<String> duplicateColumnNames) {
            this(scope, analyzable, analyzable, false, orderedColumns, orderedColumns, columnsByName, duplicateColumnNames);
        }

        ScopeOutput(@NotNull SqlAnalyzer.QueryScope scope, boolean analyzable, boolean positionalAnalyzable,
                    @NotNull List<ResolvedColumn> orderedColumns,
                    @NotNull List<ResolvedColumn> positionalColumns,
                    @NotNull Map<String, ResolvedColumn> columnsByName,
                    @NotNull Set<String> duplicateColumnNames) {
            this(scope, analyzable, positionalAnalyzable, false, orderedColumns, positionalColumns,
                    columnsByName, duplicateColumnNames);
        }

        ScopeOutput(@NotNull SqlAnalyzer.QueryScope scope, boolean analyzable, boolean positionalAnalyzable,
                    boolean hasUnresolvedProjection,
                    @NotNull List<ResolvedColumn> orderedColumns,
                    @NotNull List<ResolvedColumn> positionalColumns,
                    @NotNull Map<String, ResolvedColumn> columnsByName,
                    @NotNull Set<String> duplicateColumnNames) {
            this.scope = scope;
            this.analyzable = analyzable;
            this.positionalAnalyzable = positionalAnalyzable;
            this.hasUnresolvedProjection = hasUnresolvedProjection;
            this.orderedColumns = Collections.unmodifiableList(orderedColumns);
            this.positionalColumns = Collections.unmodifiableList(positionalColumns);
            this.columnsByName = Collections.unmodifiableMap(columnsByName);
            this.duplicateColumnNames = Collections.unmodifiableSet(duplicateColumnNames);
        }
    }

    public static final class QualifierLookup {
        public enum Status {
            FOUND, AMBIGUOUS, NOT_FOUND
        }

        public final Status status;
        public final @Nullable SqlAnalyzer.QueryScope ownerScope;
        public final @Nullable SqlAnalyzer.RelationBinding binding;

        private QualifierLookup(@NotNull Status status, @Nullable SqlAnalyzer.QueryScope ownerScope,
                                @Nullable SqlAnalyzer.RelationBinding binding) {
            this.status = status;
            this.ownerScope = ownerScope;
            this.binding = binding;
        }

        static QualifierLookup found(@NotNull SqlAnalyzer.QueryScope ownerScope,
                                     @NotNull SqlAnalyzer.RelationBinding binding) {
            return new QualifierLookup(Status.FOUND, ownerScope, binding);
        }

        static final QualifierLookup AMBIGUOUS = new QualifierLookup(Status.AMBIGUOUS, null, null);
        static final QualifierLookup NOT_FOUND = new QualifierLookup(Status.NOT_FOUND, null, null);
    }

    public static final class ColumnResolution {
        public enum Status {
            RESOLVED_UNIQUE,
            RESOLVED_AMBIGUOUS,
            NOT_FOUND_VERIFIABLE,
            UNVERIFIABLE
        }

        public final Status status;
        public final @Nullable ResolvedColumn column;
        public final List<LocalSchemaModel.SchemaColumn> candidateDdlColumns;
        public final @Nullable String diagnosticTargetDesc;

        private ColumnResolution(@NotNull Status status, @Nullable ResolvedColumn column,
                                 @NotNull List<LocalSchemaModel.SchemaColumn> candidateDdlColumns,
                                 @Nullable String diagnosticTargetDesc) {
            this.status = status;
            this.column = column;
            this.candidateDdlColumns = Collections.unmodifiableList(candidateDdlColumns);
            this.diagnosticTargetDesc = diagnosticTargetDesc;
        }

        static ColumnResolution unique(@NotNull ResolvedColumn column) {
            List<LocalSchemaModel.SchemaColumn> ddl = column.sourceColumn != null
                    ? Collections.singletonList(column.sourceColumn) : Collections.emptyList();
            return new ColumnResolution(Status.RESOLVED_UNIQUE, column, ddl, null);
        }

        static ColumnResolution ambiguous(@NotNull List<LocalSchemaModel.SchemaColumn> candidates) {
            return new ColumnResolution(Status.RESOLVED_AMBIGUOUS, null, candidates, null);
        }

        static ColumnResolution notFound(@NotNull String targetDesc) {
            return new ColumnResolution(Status.NOT_FOUND_VERIFIABLE, null, Collections.emptyList(), targetDesc);
        }

        static final ColumnResolution UNVERIFIABLE = new ColumnResolution(
                Status.UNVERIFIABLE, null, Collections.emptyList(), null);
    }

    private static final int MAX_VIEW_DEPTH = 16;

    private final @Nullable SqlAnalyzer.AnalysisResult analysis;
    private final LocalSchemaModel.LocalSchema schema;
    private final Map<SqlAnalyzer.QueryScope, ScopeOutput> scopeOutputCache = new IdentityHashMap<>();
    private final Map<SqlAnalyzer.RelationBinding, ResolvedRelationSchema> relationCache = new IdentityHashMap<>();
    private final Set<SqlAnalyzer.QueryScope> visitingScopes = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<LocalSchemaModel.SchemaView, ViewOutput> viewOutputCache;
    private final Set<LocalSchemaModel.SchemaView> visitingViews;
    private final int viewDepth;

    public SqlScopeResolver(@NotNull SqlAnalyzer.AnalysisResult analysis,
                            @NotNull LocalSchemaModel.LocalSchema schema) {
        this(analysis, schema, new IdentityHashMap<>(),
                Collections.newSetFromMap(new IdentityHashMap<>()), 0);
    }

    private SqlScopeResolver(@Nullable SqlAnalyzer.AnalysisResult analysis,
                             @NotNull LocalSchemaModel.LocalSchema schema,
                             @NotNull Map<LocalSchemaModel.SchemaView, ViewOutput> viewOutputCache,
                             @NotNull Set<LocalSchemaModel.SchemaView> visitingViews,
                             int viewDepth) {
        this.analysis = analysis;
        this.schema = schema;
        this.viewOutputCache = viewOutputCache;
        this.visitingViews = visitingViews;
        this.viewDepth = viewDepth;
    }

    @NotNull
    public static ViewOutput resolveViewOutput(@NotNull LocalSchemaModel.SchemaView view,
                                               @NotNull LocalSchemaModel.LocalSchema schema) {
        return new SqlScopeResolver(null, schema, new IdentityHashMap<>(),
                Collections.newSetFromMap(new IdentityHashMap<>()), 0).resolveViewOutput(view);
    }

    @NotNull
    public ViewOutput resolveViewOutput(@NotNull LocalSchemaModel.SchemaView view) {
        if (view.duplicateDefinition || view.selectSql.isBlank()) {
            return ViewOutput.UNANALYZABLE;
        }
        ViewOutput cached = viewOutputCache.get(view);
        if (cached != null) return cached;
        if (viewDepth >= MAX_VIEW_DEPTH) {
            return ViewOutput.UNANALYZABLE;
        }
        if (!visitingViews.add(view)) {
            return ViewOutput.UNANALYZABLE;
        }
        try {
            SqlAnalyzer.AnalysisResult viewAnalysis = view.analyzeQuery();
            if (viewAnalysis.hasUnclosedLexical
                    || !viewAnalysis.syntaxIssues.isEmpty()
                    || !viewAnalysis.dollarRisks.isEmpty()
                    || viewAnalysis.statementKind != SqlAnalyzer.StatementKind.SELECT
                    || hasHashPlaceholder(view.selectSql)) {
                return ViewOutput.UNANALYZABLE;
            }
            SqlScopeResolver viewResolver = new SqlScopeResolver(
                    viewAnalysis, schema, viewOutputCache, visitingViews, viewDepth + 1);
            ScopeOutput rawOut = viewResolver.resolveScopeOutput(viewAnalysis.rootScope);

            ViewOutput result;
            if (view.explicitColumns.isEmpty()) {
                if (!rawOut.analyzable || rawOut.hasUnresolvedProjection || rawOut.orderedColumns.isEmpty()) {
                    return ViewOutput.UNANALYZABLE;
                }
                List<ResolvedColumn> ordered = new ArrayList<>(rawOut.orderedColumns.size());
                Map<String, ResolvedColumn> byName = new LinkedHashMap<>();
                Set<String> dupes = new LinkedHashSet<>(rawOut.duplicateColumnNames);
                for (ResolvedColumn src : rawOut.orderedColumns) {
                    boolean isDup = src.ambiguous || rawOut.duplicateColumnNames.contains(src.normalizedName);
                    ResolvedColumn col = isDup
                            ? new ResolvedColumn(src.exposedName, true, false, null, null, null)
                            : new ResolvedColumn(src.exposedName, false, src.expression,
                                    src.sourceTable != null ? src.ownerLabel : view.name,
                                    src.sourceTable, src.sourceColumn);
                    ordered.add(col);
                    addColumnToMap(col, byName, dupes);
                }
                result = new ViewOutput(true, ordered, byName, dupes);
            } else {
                List<ResolvedColumn> positional = rawOut.positionalColumns;
                if (!rawOut.positionalAnalyzable || rawOut.hasUnresolvedProjection
                        || positional.size() != view.explicitColumns.size()) {
                    return ViewOutput.UNANALYZABLE;
                }
                List<ResolvedColumn> ordered = new ArrayList<>(view.explicitColumns.size());
                Map<String, ResolvedColumn> byName = new LinkedHashMap<>();
                Set<String> dupes = new LinkedHashSet<>();
                for (int i = 0; i < view.explicitColumns.size(); i++) {
                    String colName = view.explicitColumns.get(i);
                    ResolvedColumn src = positional.get(i);
                    ResolvedColumn mapped = new ResolvedColumn(
                            colName, false, src.expression,
                            (!src.ambiguous && src.sourceTable != null) ? src.ownerLabel : view.name,
                            src.ambiguous ? null : src.sourceTable,
                            src.ambiguous ? null : src.sourceColumn);
                    ordered.add(mapped);
                    addColumnToMap(mapped, byName, dupes);
                }
                result = new ViewOutput(true, ordered, byName, dupes);
            }
            viewOutputCache.put(view, result);
            return result;
        } finally {
            visitingViews.remove(view);
        }
    }

    private static boolean hasHashPlaceholder(@NotNull String sql) {
        if (!sql.contains("#{")) return false;
        for (SqlLexer.Token tok : SqlLexer.lex(sql).significantTokens) {
            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_HASH) return true;
        }
        return false;
    }

    @NotNull
    public QualifierLookup resolveQualifierBinding(@NotNull SqlAnalyzer.QueryScope scope,
                                                   @NotNull String qualifier,
                                                   boolean allowOuterCorrelated) {
        String norm = LocalSchemaModel.normalizeIdentifier(qualifier);
        SqlAnalyzer.QueryScope cur = scope;
        while (cur != null) {
            if (cur.duplicateQualifiers.contains(norm)) {
                return QualifierLookup.AMBIGUOUS;
            }
            SqlAnalyzer.RelationBinding binding = cur.relationsByQualifier.get(norm);
            if (binding != null) {
                return QualifierLookup.found(cur, binding);
            }
            if (!allowOuterCorrelated || !cur.inheritsOuterTables) {
                break;
            }
            cur = cur.parent;
        }
        return QualifierLookup.NOT_FOUND;
    }

    public boolean hasAnyVisibleRelation(@NotNull SqlAnalyzer.QueryScope scope) {
        SqlAnalyzer.QueryScope cur = scope;
        while (cur != null) {
            if (!cur.relations.isEmpty()) return true;
            if (!cur.inheritsOuterTables) break;
            cur = cur.parent;
        }
        return false;
    }

    @NotNull
    public List<SqlAnalyzer.RelationBinding> collectVisibleRelations(@NotNull SqlAnalyzer.QueryScope scope) {
        List<SqlAnalyzer.RelationBinding> out = new ArrayList<>();
        Set<String> shadowedQualifiers = new HashSet<>();
        SqlAnalyzer.QueryScope cur = scope;
        while (cur != null) {
            for (SqlAnalyzer.RelationBinding b : cur.relations) {
                if (b.effectiveQualifier != null) {
                    if (cur.duplicateQualifiers.contains(b.effectiveQualifier)) {
                        shadowedQualifiers.add(b.effectiveQualifier);
                        continue;
                    }
                    if (!shadowedQualifiers.add(b.effectiveQualifier)) {
                        continue;
                    }
                }
                out.add(b);
            }
            if (!cur.inheritsOuterTables) break;
            cur = cur.parent;
        }
        return out;
    }

    @NotNull
    public ResolvedRelationSchema resolveRelation(@NotNull SqlAnalyzer.RelationBinding binding) {
        ResolvedRelationSchema cached = relationCache.get(binding);
        if (cached != null) return cached;

        ResolvedRelationSchema computed = computeRelationSchema(binding);
        relationCache.put(binding, computed);
        return computed;
    }

    @NotNull
    private ResolvedRelationSchema computeRelationSchema(@NotNull SqlAnalyzer.RelationBinding binding) {
        if (binding.opaque || binding.fromDynamicBranch) {
            return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet(), null);
        }

        if (binding.kind == SqlAnalyzer.RelationKind.BASE_TABLE && binding.tableRef != null) {
            LocalSchemaModel.LocalSchema.RelationResolution relRes =
                    schema.resolveRelation(binding.tableRef.qualifiedOrSimpleName());
            if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE && relRes.table != null) {
                LocalSchemaModel.SchemaTable st = relRes.table;
                if (st.duplicateDefinition) {
                    return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                            Collections.emptyMap(), Collections.emptySet(), st, null);
                }
                List<ResolvedColumn> ordered = new ArrayList<>();
                Map<String, ResolvedColumn> byName = new LinkedHashMap<>();
                for (LocalSchemaModel.SchemaColumn col : st.allColumns()) {
                    ResolvedColumn rc = new ResolvedColumn(col.name, false, false, st.name, st, col);
                    ordered.add(rc);
                    byName.put(rc.normalizedName, rc);
                }
                return new ResolvedRelationSchema(binding, true, ordered, byName, Collections.emptySet(), st, null);
            }
            if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW && relRes.view != null) {
                ViewOutput viewOut = resolveViewOutput(relRes.view);
                if (!viewOut.analyzable) {
                    return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                            Collections.emptyMap(), Collections.emptySet(), null, relRes.view);
                }
                if (binding.explicitColumns.isEmpty()) {
                    return new ResolvedRelationSchema(binding, true, viewOut.orderedColumns,
                            viewOut.columnsByName, viewOut.duplicateColumnNames, null, relRes.view);
                }
                if (analysis != null) {
                    ScopeOutput synthetic = new ScopeOutput(analysis.rootScope, true, true,
                            viewOut.orderedColumns, viewOut.orderedColumns,
                            viewOut.columnsByName, viewOut.duplicateColumnNames);
                    ResolvedRelationSchema renamed = applyExplicitColumnNames(
                            binding, synthetic, binding.explicitColumns, relRes.view.name);
                    return new ResolvedRelationSchema(binding, renamed.analyzable, renamed.orderedColumns,
                            renamed.columnsByName, renamed.duplicateColumnNames, null, relRes.view);
                }
            }
            return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet(), null, null);
        }

        if (binding.kind == SqlAnalyzer.RelationKind.DERIVED_TABLE && binding.derivedScope != null) {
            ScopeOutput out = resolveScopeOutput(binding.derivedScope);
            return applyExplicitColumnNames(binding, out, binding.explicitColumns,
                    binding.displayQualifier != null ? binding.displayQualifier : binding.displayName);
        }

        if (binding.kind == SqlAnalyzer.RelationKind.CTE_REF && binding.cteDef != null) {
            SqlAnalyzer.CteDefinition cte = binding.cteDef;
            if (cte.opaque || cte.recursive || cte.bodyScope == null) {
                return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                        Collections.emptyMap(), Collections.emptySet(), null);
            }
            ScopeOutput out = resolveScopeOutput(cte.bodyScope);
            List<String> renameCols = !binding.explicitColumns.isEmpty()
                    ? binding.explicitColumns : cte.explicitColumns;
            return applyExplicitColumnNames(binding, out, renameCols, cte.name);
        }

        return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                Collections.emptyMap(), Collections.emptySet(), null);
    }

    @NotNull
    private ResolvedRelationSchema applyExplicitColumnNames(@NotNull SqlAnalyzer.RelationBinding binding,
                                                            @NotNull ScopeOutput out,
                                                            @NotNull List<String> explicitCols,
                                                            @NotNull String ownerLabel) {
        if (explicitCols.isEmpty()) {
            return new ResolvedRelationSchema(binding, out.analyzable, out.orderedColumns,
                    out.columnsByName, out.duplicateColumnNames, null, null, out.hasUnresolvedProjection);
        }
        List<ResolvedColumn> sourcePositional = out.positionalColumns;
        if (!out.positionalAnalyzable || sourcePositional.size() != explicitCols.size()) {
            return new ResolvedRelationSchema(binding, false, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet(), null);
        }

        List<ResolvedColumn> renamedOrdered = new ArrayList<>(explicitCols.size());
        Map<String, ResolvedColumn> renamedByName = new LinkedHashMap<>();
        Set<String> dupes = new LinkedHashSet<>();

        for (int i = 0; i < explicitCols.size(); i++) {
            String newName = explicitCols.get(i);
            ResolvedColumn src = sourcePositional.get(i);
            ResolvedColumn mapped = new ResolvedColumn(
                    newName, false, src.expression, ownerLabel,
                    src.ambiguous ? null : src.sourceTable,
                    src.ambiguous ? null : src.sourceColumn);
            renamedOrdered.add(mapped);
            addColumnToMap(mapped, renamedByName, dupes);
        }
        return new ResolvedRelationSchema(binding, true, renamedOrdered, renamedByName, dupes,
                null, null, out.hasUnresolvedProjection);
    }

    @NotNull
    public ScopeOutput resolveScopeOutput(@NotNull SqlAnalyzer.QueryScope scope) {
        ScopeOutput cached = scopeOutputCache.get(scope);
        if (cached != null) return cached;

        if (!visitingScopes.add(scope)) {
            return new ScopeOutput(scope, false, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet());
        }
        try {
            ScopeOutput computed = computeScopeOutput(scope);
            scopeOutputCache.put(scope, computed);
            return computed;
        } finally {
            visitingScopes.remove(scope);
        }
    }

    @NotNull
    private ScopeOutput computeScopeOutput(@NotNull SqlAnalyzer.QueryScope scope) {
        if (scope.hasSetOperation) {
            return computeSetOperationOutput(scope);
        }
        if (scope.statementKind != SqlAnalyzer.StatementKind.SELECT
                || scope.hasDynamicProjection
                || scope.hasDynamicWith
                || scope.hasOpaqueConstruct
                || scope.selectProjections.isEmpty()) {
            return new ScopeOutput(scope, false, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet());
        }

        boolean analyzable = !scope.hasDynamicFrom && scope.duplicateQualifiers.isEmpty();
        boolean positionalAnalyzable = analyzable;
        boolean unresolvedProjection = false;

        // Check whether all referenced relations in THIS scope are analyzable (closed-world)
        for (SqlAnalyzer.RelationBinding b : scope.relations) {
            if (b.opaque || b.fromDynamicBranch
                    || b.kind == SqlAnalyzer.RelationKind.DYNAMIC_TABLE
                    || b.kind == SqlAnalyzer.RelationKind.SYSTEM_TABLE
                    || b.kind == SqlAnalyzer.RelationKind.OPAQUE) {
                analyzable = false;
                positionalAnalyzable = false;
                continue;
            }
            ResolvedRelationSchema rel = resolveRelation(b);
            if (rel.hasUnresolvedProjection) {
                unresolvedProjection = true;
            }
            if (!rel.analyzable) {
                analyzable = false;
                positionalAnalyzable = false;
            }
        }

        List<ResolvedColumn> ordered = new ArrayList<>();
        List<ResolvedColumn> positional = new ArrayList<>();
        Map<String, ResolvedColumn> byName = new LinkedHashMap<>();
        Set<String> dupes = new LinkedHashSet<>();

        for (SqlAnalyzer.SelectProjection proj : scope.selectProjections) {
            if (proj.fromDynamicBranch) {
                analyzable = false;
                positionalAnalyzable = false;
                continue;
            }

            if (proj.wildcard) {
                if (scope.hasNaturalJoin || scope.hasDynamicFrom) {
                    analyzable = false;
                    positionalAnalyzable = false;
                    continue;
                }
                if (proj.qualifier != null) {
                    QualifierLookup ql = resolveQualifierBinding(scope, proj.qualifier, false);
                    if (ql.status != QualifierLookup.Status.FOUND || ql.binding == null) {
                        analyzable = false;
                        positionalAnalyzable = false;
                        continue;
                    }
                    ResolvedRelationSchema rel = resolveRelation(ql.binding);
                    if (!rel.analyzable) {
                        analyzable = false;
                        positionalAnalyzable = false;
                        continue;
                    }
                    for (ResolvedColumn rc : rel.orderedColumns) {
                        boolean isDup = rc.ambiguous || rel.duplicateColumnNames.contains(rc.normalizedName);
                        ResolvedColumn propagated = isDup
                                ? new ResolvedColumn(rc.exposedName, true, false, null, null, null)
                                : rc;
                        ordered.add(propagated);
                        positional.add(propagated);
                        addColumnToMap(propagated, byName, dupes);
                    }
                } else {
                    if (scope.relations.isEmpty()) {
                        analyzable = false;
                        positionalAnalyzable = false;
                        continue;
                    }
                    for (SqlAnalyzer.RelationBinding b : scope.relations) {
                        ResolvedRelationSchema rel = resolveRelation(b);
                        if (!rel.analyzable) {
                            analyzable = false;
                            positionalAnalyzable = false;
                            continue;
                        }
                        for (ResolvedColumn rc : rel.orderedColumns) {
                            boolean isDup = rc.ambiguous || rel.duplicateColumnNames.contains(rc.normalizedName);
                            ResolvedColumn propagated = isDup
                                    ? new ResolvedColumn(rc.exposedName, true, false, null, null, null)
                                    : rc;
                            ordered.add(propagated);
                            positional.add(propagated);
                            addColumnToMap(propagated, byName, dupes);
                        }
                    }
                }
                continue;
            }

            if (proj.scalarSubquery != null) {
                ScopeOutput subOut = resolveScopeOutput(proj.scalarSubquery);
                if (subOut.hasUnresolvedProjection) {
                    unresolvedProjection = true;
                }
                String exposed = proj.alias;
                ResolvedColumn innerUnique = (subOut.positionalAnalyzable && subOut.positionalColumns.size() == 1)
                        ? subOut.positionalColumns.get(0) : null;
                if (exposed == null || exposed.isBlank()) {
                    analyzable = false;
                    ResolvedColumn anon = (innerUnique != null && !innerUnique.ambiguous && !innerUnique.expression
                            && innerUnique.sourceTable != null && innerUnique.sourceColumn != null)
                            ? new ResolvedColumn("", false, false, innerUnique.ownerLabel,
                                    innerUnique.sourceTable, innerUnique.sourceColumn)
                            : new ResolvedColumn("", false, true, null, null, null);
                    positional.add(anon);
                    continue;
                }
                ResolvedColumn rc;
                if (innerUnique != null && !innerUnique.ambiguous && !innerUnique.expression
                        && innerUnique.sourceTable != null && innerUnique.sourceColumn != null) {
                    rc = new ResolvedColumn(exposed, false, false, innerUnique.ownerLabel,
                            innerUnique.sourceTable, innerUnique.sourceColumn);
                } else {
                    rc = new ResolvedColumn(exposed, false, true, null, null, null);
                }
                ordered.add(rc);
                positional.add(rc);
                addColumnToMap(rc, byName, dupes);
                continue;
            }

            if (proj.complexExpression) {
                String exposed = proj.alias;
                if (exposed == null || exposed.isBlank()) {
                    analyzable = false;
                    positional.add(new ResolvedColumn("", false, true, null, null, null));
                    continue;
                }
                ResolvedColumn rc = new ResolvedColumn(exposed, false, true, null, null, null);
                ordered.add(rc);
                positional.add(rc);
                addColumnToMap(rc, byName, dupes);
                continue;
            }

            // Simple column projection: col [AS alias] or qual.col [AS alias]
            String exposed = proj.exposedColumnName();
            if (exposed == null || exposed.isBlank() || proj.columnName == null) {
                analyzable = false;
                positionalAnalyzable = false;
                continue;
            }
            ColumnResolution colRes = resolveColumn(scope, proj.qualifier, proj.columnName,
                    SqlAnalyzer.ColumnContext.SELECT_PROJECTION);
            ResolvedColumn rc;
            if (colRes.status == ColumnResolution.Status.RESOLVED_UNIQUE && colRes.column != null) {
                ResolvedColumn src = colRes.column;
                rc = new ResolvedColumn(exposed, false, src.expression, src.ownerLabel,
                        src.sourceTable, src.sourceColumn);
            } else if (colRes.status == ColumnResolution.Status.RESOLVED_AMBIGUOUS) {
                // Ambiguous source column (e.g. unqualified id across 2 tables, or duplicate column in derived table)
                rc = new ResolvedColumn(exposed, true, false, null, null, null);
            } else {
                // Definitive or unknown missing source column: keep the previous permissive
                // projection behavior for ordinary SELECT analysis, but flag the scope so
                // view definitions never treat this output as statically proven.
                unresolvedProjection = true;
                rc = new ResolvedColumn(exposed, false, false, null, null, null);
            }
            ordered.add(rc);
            positional.add(rc);
            addColumnToMap(rc, byName, dupes);
        }

        return new ScopeOutput(scope, analyzable, positionalAnalyzable, unresolvedProjection,
                ordered, positional, byName, dupes);
    }

    /**
     * Resolves compound {@code UNION} / {@code INTERSECT} / {@code EXCEPT} / {@code MINUS} output columns
     * conservatively:
     * <ul>
     *   <li>Every branch must be statically positionally analyzable and have the exact same column count.</li>
     *   <li>Dynamic set-operation operators/branches, opaque constructs, or arity mismatches fail closed.</li>
     *   <li>Exposed column names come from the first branch (standard SQL semantics); unnamed branch-1
     *       expressions fail closed unless an outer CTE/derived table supplies an explicit column list.</li>
     *   <li>DDL lineage is preserved ONLY when EVERY branch traces position {@code i} to the exact same
     *       non-ambiguous DDL table and column; otherwise lineage is cleared while keeping the exposed name.</li>
     *   <li>Duplicate or ambiguous branch-1 output names remain marked ambiguous and shielded from false guesses.</li>
     * </ul>
     */
    @NotNull
    private ScopeOutput computeSetOperationOutput(@NotNull SqlAnalyzer.QueryScope scope) {
        if (scope.statementKind != SqlAnalyzer.StatementKind.SELECT
                || scope.hasDynamicWith
                || scope.hasDynamicSetOp
                || scope.hasOpaqueConstruct
                || scope.setBranchScopes.size() < 2) {
            return new ScopeOutput(scope, false, false, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptySet());
        }

        List<ScopeOutput> branchOutputs = new ArrayList<>(scope.setBranchScopes.size());
        int expectedArity = -1;
        boolean anyUnresolvedProjection = false;
        for (SqlAnalyzer.QueryScope branch : scope.setBranchScopes) {
            ScopeOutput bOut = resolveScopeOutput(branch);
            if (!bOut.positionalAnalyzable || bOut.positionalColumns.isEmpty()) {
                return new ScopeOutput(scope, false, false, Collections.emptyList(), Collections.emptyList(),
                        Collections.emptyMap(), Collections.emptySet());
            }
            if (expectedArity < 0) {
                expectedArity = bOut.positionalColumns.size();
            } else if (bOut.positionalColumns.size() != expectedArity) {
                return new ScopeOutput(scope, false, false, Collections.emptyList(), Collections.emptyList(),
                        Collections.emptyMap(), Collections.emptySet());
            }
            if (bOut.hasUnresolvedProjection) anyUnresolvedProjection = true;
            branchOutputs.add(bOut);
        }

        ScopeOutput firstOut = branchOutputs.get(0);
        boolean namedAnalyzable = firstOut.analyzable
                && firstOut.orderedColumns.size() == expectedArity;

        List<ResolvedColumn> positional = new ArrayList<>(expectedArity);
        List<ResolvedColumn> ordered = namedAnalyzable ? new ArrayList<>(expectedArity) : Collections.emptyList();
        Map<String, ResolvedColumn> byName = namedAnalyzable ? new LinkedHashMap<>() : Collections.emptyMap();
        Set<String> dupes = namedAnalyzable ? new LinkedHashSet<>() : Collections.emptySet();

        for (int i = 0; i < expectedArity; i++) {
            ResolvedColumn firstCol = firstOut.positionalColumns.get(i);
            boolean unanimousOrigin = !firstCol.ambiguous && !firstCol.expression
                    && firstCol.sourceTable != null && firstCol.sourceColumn != null;
            boolean anyExpression = firstCol.expression;

            for (int b = 1; b < branchOutputs.size(); b++) {
                ResolvedColumn other = branchOutputs.get(b).positionalColumns.get(i);
                if (other.expression) anyExpression = true;
                if (unanimousOrigin) {
                    boolean same = !other.ambiguous && !other.expression
                            && other.sourceTable != null && other.sourceColumn != null
                            && firstCol.sourceTable.normalizedName.equals(other.sourceTable.normalizedName)
                            && firstCol.sourceColumn.normalizedName.equals(other.sourceColumn.normalizedName);
                    if (!same) {
                        unanimousOrigin = false;
                    }
                }
            }

            ResolvedColumn combined;
            if (firstCol.ambiguous) {
                combined = new ResolvedColumn(firstCol.exposedName, true, false, null, null, null);
            } else if (unanimousOrigin) {
                combined = new ResolvedColumn(firstCol.exposedName, false, false,
                        firstCol.ownerLabel, firstCol.sourceTable, firstCol.sourceColumn);
            } else {
                combined = new ResolvedColumn(firstCol.exposedName, false, anyExpression,
                        "set operation", null, null);
            }
            positional.add(combined);

            if (namedAnalyzable) {
                boolean dupInFirst = firstOut.duplicateColumnNames.contains(combined.normalizedName);
                ResolvedColumn named = dupInFirst
                        ? new ResolvedColumn(combined.exposedName, true, false, null, null, null)
                        : combined;
                ordered.add(combined);
                addColumnToMap(named, byName, dupes);
            }
        }

        return new ScopeOutput(scope, namedAnalyzable, true, anyUnresolvedProjection,
                ordered, positional, byName, dupes);
    }

    @NotNull
    public ColumnResolution resolveColumn(@NotNull SqlAnalyzer.QueryScope scope,
                                          @Nullable String qualifier,
                                          @NotNull String columnName,
                                          @NotNull SqlAnalyzer.ColumnContext context) {
        String normCol = LocalSchemaModel.normalizeIdentifier(columnName);

        // 1. Qualified column: qual.col
        if (qualifier != null && !qualifier.isEmpty()) {
            QualifierLookup ql = resolveQualifierBinding(scope, qualifier, true);
            if (ql.status == QualifierLookup.Status.AMBIGUOUS) {
                return ColumnResolution.ambiguous(Collections.emptyList());
            }
            if (ql.status == QualifierLookup.Status.NOT_FOUND || ql.binding == null) {
                return ColumnResolution.UNVERIFIABLE;
            }
            SqlAnalyzer.RelationBinding binding = ql.binding;
            if (binding.opaque || binding.fromDynamicBranch) {
                return ColumnResolution.UNVERIFIABLE;
            }
            ResolvedRelationSchema rel = resolveRelation(binding);
            ResolvedColumn matched = rel.columnsByName.get(normCol);
            if (matched != null) {
                if (matched.ambiguous || rel.duplicateColumnNames.contains(normCol)) {
                    return ColumnResolution.ambiguous(Collections.emptyList());
                }
                return ColumnResolution.unique(matched);
            }
            if (rel.analyzable) {
                return ColumnResolution.notFound(describeSingleRelation(binding, rel));
            }
            return ColumnResolution.UNVERIFIABLE;
        }

        // 2a. Unqualified column in trailing ORDER BY of a compound set operation (UNION/INTERSECT/EXCEPT/MINUS)
        if (scope.hasSetOperation && context == SqlAnalyzer.ColumnContext.GROUP_ORDER) {
            ScopeOutput out = resolveScopeOutput(scope);
            if (!out.analyzable) {
                return ColumnResolution.UNVERIFIABLE;
            }
            ResolvedColumn matched = out.columnsByName.get(normCol);
            if (matched != null) {
                if (matched.ambiguous || out.duplicateColumnNames.contains(normCol)) {
                    return ColumnResolution.ambiguous(Collections.emptyList());
                }
                return ColumnResolution.unique(matched);
            }
            return ColumnResolution.notFound("set operation output");
        }

        // 2b. Unqualified column in GROUP BY / ORDER BY / HAVING may reference a SELECT alias of this scope
        if (context == SqlAnalyzer.ColumnContext.GROUP_ORDER && scope.selectAliases.contains(normCol)) {
            ScopeOutput out = resolveScopeOutput(scope);
            ResolvedColumn aliasCol = out.columnsByName.get(normCol);
            if (aliasCol != null) {
                if (aliasCol.ambiguous || out.duplicateColumnNames.contains(normCol)) {
                    return ColumnResolution.ambiguous(Collections.emptyList());
                }
                return ColumnResolution.unique(aliasCol);
            }
            return ColumnResolution.UNVERIFIABLE;
        }

        // 3. Unqualified column lookup across current scope (and outer scopes if correlated)
        boolean anyOpaqueInChain = false;
        boolean checkedAnyRelation = false;
        List<String> checkedTableNames = new ArrayList<>();
        List<String> checkedRelationDescs = new ArrayList<>();
        boolean allCheckedAreBaseTables = true;

        SqlAnalyzer.QueryScope cur = scope;
        while (cur != null) {
            if (!cur.relations.isEmpty()) {
                boolean curScopeOpaque = cur.hasDynamicFrom || cur.hasDynamicWith
                        || cur.hasOpaqueConstruct || !cur.duplicateQualifiers.isEmpty();
                List<ResolvedColumn> matches = new ArrayList<>();
                List<LocalSchemaModel.SchemaColumn> ddlCandidates = new ArrayList<>();
                Set<LocalSchemaModel.Location> seenDdlLocs = new HashSet<>();

                for (SqlAnalyzer.RelationBinding b : cur.relations) {
                    if (b.opaque || b.fromDynamicBranch
                            || b.kind == SqlAnalyzer.RelationKind.DYNAMIC_TABLE
                            || b.kind == SqlAnalyzer.RelationKind.SYSTEM_TABLE
                            || b.kind == SqlAnalyzer.RelationKind.OPAQUE) {
                        curScopeOpaque = true;
                        continue;
                    }
                    ResolvedRelationSchema rel = resolveRelation(b);
                    if (!rel.analyzable) {
                        curScopeOpaque = true;
                    } else {
                        checkedAnyRelation = true;
                        if (b.kind == SqlAnalyzer.RelationKind.BASE_TABLE && rel.baseTable != null) {
                            if (!checkedTableNames.contains(rel.baseTable.name)) {
                                checkedTableNames.add(rel.baseTable.name);
                            }
                            if (!checkedRelationDescs.contains(rel.baseTable.name)) {
                                checkedRelationDescs.add(rel.baseTable.name);
                            }
                        } else {
                            allCheckedAreBaseTables = false;
                            String d = describeSingleRelation(b, rel);
                            if (!checkedRelationDescs.contains(d)) {
                                checkedRelationDescs.add(d);
                            }
                        }
                    }

                    ResolvedColumn c = rel.columnsByName.get(normCol);
                    if (c != null) {
                        matches.add(c);
                        if (!c.ambiguous && c.sourceColumn != null && c.sourceColumn.location != null) {
                            if (seenDdlLocs.add(c.sourceColumn.location)) {
                                ddlCandidates.add(c.sourceColumn);
                            }
                        }
                    }
                }

                if (matches.size() == 1) {
                    ResolvedColumn only = matches.get(0);
                    if (only.ambiguous) {
                        return ColumnResolution.ambiguous(Collections.emptyList());
                    }
                    return ColumnResolution.unique(only);
                }
                if (matches.size() > 1) {
                    return ColumnResolution.ambiguous(ddlCandidates);
                }
                if (curScopeOpaque) {
                    anyOpaqueInChain = true;
                }
            }

            if (!cur.inheritsOuterTables) {
                break;
            }
            cur = cur.parent;
        }

        if (!anyOpaqueInChain && checkedAnyRelation) {
            if (allCheckedAreBaseTables && !checkedTableNames.isEmpty()) {
                return ColumnResolution.notFound("table(s): " + String.join(", ", checkedTableNames));
            }
            if (checkedRelationDescs.size() == 1) {
                return ColumnResolution.notFound(checkedRelationDescs.get(0));
            }
            return ColumnResolution.notFound("scope (" + String.join(", ", checkedRelationDescs) + ")");
        }
        return ColumnResolution.UNVERIFIABLE;
    }

    private static void addColumnToMap(@NotNull ResolvedColumn col,
                                       @NotNull Map<String, ResolvedColumn> map,
                                       @NotNull Set<String> dupes) {
        String key = col.normalizedName;
        if (map.containsKey(key) || col.ambiguous) {
            if (map.containsKey(key)) {
                dupes.add(key);
            }
            map.put(key, new ResolvedColumn(col.exposedName, true, false, null, null, null));
        } else {
            map.put(key, col);
        }
    }

    @NotNull
    private static String describeSingleRelation(@NotNull SqlAnalyzer.RelationBinding binding,
                                                 @NotNull ResolvedRelationSchema rel) {
        if (binding.kind == SqlAnalyzer.RelationKind.BASE_TABLE) {
            if (rel.baseTable != null) {
                return "table '" + rel.baseTable.name + "'";
            }
            if (rel.baseView != null) {
                return "view '" + rel.baseView.name + "'";
            }
        }
        if (binding.kind == SqlAnalyzer.RelationKind.CTE_REF && binding.cteDef != null) {
            return "CTE '" + binding.cteDef.name + "'";
        }
        if (binding.kind == SqlAnalyzer.RelationKind.DERIVED_TABLE) {
            String name = binding.displayQualifier != null && !binding.displayQualifier.isEmpty()
                    ? binding.displayQualifier : binding.displayName;
            return "derived table '" + name + "'";
        }
        return "'" + binding.displayName + "'";
    }
}
