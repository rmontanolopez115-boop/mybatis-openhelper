package org.mybatis.openhelper.sql;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlText;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.*;

/**
 * Local-schema-backed completion for:
 * <ul>
 *   <li>MyBatis SQL text (table names, qualified {@code alias.column}, unqualified columns)</li>
 *   <li>{@code <resultMap>} {@code column} attributes (linked {@code <select>} projections &amp; DDL tables)</li>
 * </ul>
 */
public final class SqlSchemaCompletion extends CompletionContributor {
    private static final Set<String> TABLE_INTRO_KEYWORDS = Set.of("FROM", "JOIN", "UPDATE", "INTO");

    private static final Set<String> COLUMN_INTRO_KEYWORDS = Set.of(
            "SELECT", "DISTINCT", "WHERE", "SET", "ON", "AND", "OR", "NOT", "BY", "HAVING",
            "WHEN", "THEN", "ELSE", "CASE", "IN", "LIKE", "BETWEEN", "IS"
    );

    @Override
    public void fillCompletionVariants(@NotNull CompletionParameters parameters, @NotNull CompletionResultSet result) {
        if (parameters.getCompletionType() != CompletionType.BASIC || parameters.getOffset() == 0) return;
        Project project = parameters.getOriginalFile().getProject();
        if (DumbService.isDumb(project)) return;

        // 1. <resultMap> column="..." attribute completion
        XmlAttributeValue attrValue = PsiTreeUtil.getParentOfType(parameters.getPosition(), XmlAttributeValue.class, false);
        if (attrValue != null && attrValue.getParent() instanceof XmlAttribute) {
            XmlAttribute attr = (XmlAttribute) attrValue.getParent();
            if (ResultColumnModel.isResultColumnAttribute(attr)) {
                completeResultMapColumn(attrValue, attr, parameters.getOffset(), result);
            }
            return;
        }

        // 2. SQL text completion inside mapper statement or <sql>
        PsiElement leaf = parameters.getOriginalFile().findElementAt(parameters.getOffset() - 1);
        XmlText xmlText = PsiTreeUtil.getParentOfType(leaf, XmlText.class);
        if (xmlText == null) return;
        XmlTag statementTag = findEnclosingSqlRoot(xmlText);
        if (statementTag == null) return;

        int relOffset = parameters.getOffset() - xmlText.getTextRange().getStartOffset();
        if (relOffset < 0 || relOffset > xmlText.getTextLength()) return;
        String beforeRaw = xmlText.getText().substring(0, relOffset);
        if (isInsidePlaceholderOrStringOrComment(beforeRaw)) return;

        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchemaForTag(statementTag);
        if (schema.isEmpty()) return;

        completeSqlText(statementTag, xmlText, relOffset, beforeRaw, schema, result);
    }

    private static void completeResultMapColumn(@NotNull XmlAttributeValue attrValue, @NotNull XmlAttribute attr,
                                                int caretOffset, @NotNull CompletionResultSet result) {
        String typed = MapperXmlSupport.typedPrefix(attrValue, caretOffset);
        if (typed == null || typed.contains("${") || typed.contains("#{")) return;

        // Handle composite mapping: column="{prop=col_pre"
        String prefix = typed.stripLeading();
        if (prefix.startsWith("{")) {
            int eq = prefix.lastIndexOf('=');
            int comma = prefix.lastIndexOf(',');
            if (eq < 0 || eq < comma) return; // cursor is on property side, not column side
            prefix = prefix.substring(eq + 1).stripLeading();
        }

        ResultColumnModel.ColumnContextInfo ctx = ResultColumnModel.resolveColumnContext(attr.getParent(), true);
        if (ctx.candidates.isEmpty()) return;

        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        String colPrefixLower = ctx.columnPrefix.toLowerCase(Locale.ROOT);
        Set<String> emitted = new HashSet<>();

        for (ResultColumnModel.ColumnCandidate cand : ctx.candidates.values()) {
            if (cand.ambiguous) continue;
            String insertName = cand.columnName;
            boolean matchedPrefix = !colPrefixLower.isEmpty()
                    && insertName.toLowerCase(Locale.ROOT).startsWith(colPrefixLower);
            if (matchedPrefix) {
                insertName = insertName.substring(ctx.columnPrefix.length());
            }
            if (insertName.isEmpty() || !emitted.add(insertName.toLowerCase(Locale.ROOT))) continue;
            String typeLabel = formatCandidateType(cand);
            LookupElementBuilder item = LookupElementBuilder.create(insertName);
            if (!typeLabel.isEmpty()) {
                item = item.withTypeText(typeLabel, true);
            }
            double priority = (ctx.verifiable ? 30.0 : 15.0) + (matchedPrefix ? 5.0 : 0.0);
            filtered.addElement(PrioritizedLookupElement.withPriority(item, priority));
        }
    }

    private static void completeSqlText(@NotNull XmlTag statementTag, @NotNull XmlText xmlText, int relOffset,
                                        @NotNull String beforeRaw, @NotNull LocalSchemaModel.LocalSchema schema,
                                        @NotNull CompletionResultSet result) {
        String cleanedBefore = stripCdataMarkers(beforeRaw);
        int idx = cleanedBefore.length();
        while (idx > 0 && isIdentChar(cleanedBefore.charAt(idx - 1))) idx--;
        String typedPrefix = cleanedBefore.substring(idx);
        String beforePrefix = cleanedBefore.substring(0, idx);

        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyzeTag(statementTag);
        int expandedCaret = findExpandedCaretOffset(analysis.expanded, xmlText, relOffset);
        SqlAnalyzer.QueryScope scope = expandedCaret >= 0
                ? analysis.scopeAt(expandedCaret)
                : analysis.rootScope;
        SqlScopeResolver resolver = new SqlScopeResolver(analysis, schema);

        // Case A: Qualified column completion: alias.prefix, cte.prefix, derived.prefix, or table.prefix
        String trimmedBefore = beforePrefix.stripTrailing();
        if (trimmedBefore.endsWith(".")) {
            String qualifier = extractTrailingIdentifier(trimmedBefore.substring(0, trimmedBefore.length() - 1));
            if (qualifier != null && !qualifier.isEmpty()) {
                SqlScopeResolver.QualifierLookup ql = resolver.resolveQualifierBinding(scope, qualifier, true);
                if (ql.status == SqlScopeResolver.QualifierLookup.Status.FOUND && ql.binding != null) {
                    SqlScopeResolver.ResolvedRelationSchema rel = resolver.resolveRelation(ql.binding);
                    boolean isDerivedOrCteOrView = ql.binding.kind == SqlAnalyzer.RelationKind.DERIVED_TABLE
                            || ql.binding.kind == SqlAnalyzer.RelationKind.CTE_REF
                            || rel.baseView != null;
                    emitResolvedColumns(rel.orderedColumns, rel.duplicateColumnNames, typedPrefix, result, 40.0, isDerivedOrCteOrView);
                } else if (ql.status == SqlScopeResolver.QualifierLookup.Status.NOT_FOUND
                        && "sql".equals(statementTag.getName())
                        && !resolver.hasAnyVisibleRelation(scope)) {
                    // Standalone <sql> fragment without FROM clause: allow direct table or view name qualification
                    LocalSchemaModel.LocalSchema.RelationResolution relRes = schema.resolveRelation(qualifier);
                    if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                            && relRes.table != null && !relRes.table.duplicateDefinition) {
                        emitTableColumns(relRes.table, typedPrefix, result, 40.0);
                    } else if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW
                            && relRes.view != null) {
                        SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(relRes.view);
                        if (viewOut.analyzable) {
                            emitResolvedColumns(viewOut.orderedColumns, viewOut.duplicateColumnNames,
                                    typedPrefix, result, 40.0, true);
                        }
                    }
                }
            }
            return;
        }

        // Determine SQL syntactic context from expanded prefix before caret
        String fullBefore = expandedCaret >= 0
                ? analysis.expanded.sql.substring(0, expandedCaret)
                : stripCdataMarkers(xmlText.getText().substring(0, relOffset));
        SqlLexer.LexResult lex = SqlLexer.lex(fullBefore);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int lastIdx = tokens.size() - 1;
        if (!typedPrefix.isEmpty() && lastIdx >= 0 && tokens.get(lastIdx).isIdent()
                && tokens.get(lastIdx).unquoted.equals(typedPrefix)) {
            lastIdx--;
        }
        if (lastIdx < 0) return;

        SqlLexer.Token prev = tokens.get(lastIdx);

        // Case B: Table / View / CTE name position (FROM, JOIN, UPDATE, INTO, or comma in FROM list)
        if (isTablePosition(tokens, lastIdx)) {
            CompletionResultSet filtered = result.withPrefixMatcher(typedPrefix);
            Set<String> emittedNames = new HashSet<>();
            boolean allowViews = !prev.isKeyword("INTO") && !prev.isKeyword("UPDATE")
                    && scope.statementKind != SqlAnalyzer.StatementKind.DELETE;
            for (SqlAnalyzer.CteDefinition cte : scope.visibleCtes.values()) {
                if (cte.recursive || cte.opaque) continue;
                if (!emittedNames.add(cte.normalizedName)) continue;
                LookupElementBuilder item = LookupElementBuilder.create(cte.name)
                        .withTypeText("CTE", true);
                filtered.addElement(PrioritizedLookupElement.withPriority(item, 38.0));
            }
            for (LocalSchemaModel.SchemaTable table : schema.allTables()) {
                if (!emittedNames.add(table.normalizedName)) continue;
                String info = table.allColumns().size() + " cols";
                if (table.schemaName != null && !table.schemaName.isEmpty()) {
                    info = table.schemaName + " (" + info + ")";
                }
                LookupElementBuilder item = LookupElementBuilder.create(table.name)
                        .withTypeText(info, true);
                filtered.addElement(PrioritizedLookupElement.withPriority(item, 35.0));
            }
            if (allowViews) {
                for (LocalSchemaModel.SchemaView view : schema.allViews()) {
                    if (!emittedNames.add(view.normalizedName)) continue;
                    SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(view);
                    String info = viewOut.analyzable ? ("view • " + viewOut.orderedColumns.size() + " cols") : "view";
                    if (view.schemaName != null && !view.schemaName.isEmpty()) {
                        info = view.schemaName + " (" + info + ")";
                    }
                    LookupElementBuilder item = LookupElementBuilder.create(view.name)
                            .withTypeText(info, true);
                    filtered.addElement(PrioritizedLookupElement.withPriority(item, 34.0));
                }
            }
            return;
        }

        // Case C: Unqualified column position within the active QueryScope
        if (isColumnPosition(tokens, lastIdx, prev)) {
            List<SqlAnalyzer.RelationBinding> visibleRelations = resolver.collectVisibleRelations(scope);
            CompletionResultSet filtered = result.withPrefixMatcher(typedPrefix);
            Set<String> seenCols = new HashSet<>();
            boolean emittedAny = false;

            // Offer non-ambiguous output columns in trailing ORDER BY of a compound set operation
            if (scope.hasSetOperation && isOrderOrGroupOrHavingPosition(tokens, lastIdx)) {
                SqlScopeResolver.ScopeOutput out = resolver.resolveScopeOutput(scope);
                if (out.analyzable) {
                    for (SqlScopeResolver.ResolvedColumn rc : out.orderedColumns) {
                        if (rc.ambiguous || out.duplicateColumnNames.contains(rc.normalizedName)) continue;
                        if (seenCols.add(rc.normalizedName)) {
                            LookupElementBuilder item = LookupElementBuilder.create(rc.exposedName)
                                    .withTypeText(rc.presentableType(true), true);
                            filtered.addElement(PrioritizedLookupElement.withPriority(item, 36.0));
                            emittedAny = true;
                        }
                    }
                }
                return;
            }

            // Offer non-ambiguous SELECT aliases in GROUP BY / ORDER BY / HAVING
            if (isOrderOrGroupOrHavingPosition(tokens, lastIdx) && !scope.selectAliases.isEmpty()) {
                SqlScopeResolver.ScopeOutput out = resolver.resolveScopeOutput(scope);
                for (String aliasNorm : scope.selectAliases) {
                    SqlScopeResolver.ResolvedColumn rc = out.columnsByName.get(aliasNorm);
                    if (rc != null && !rc.ambiguous && !out.duplicateColumnNames.contains(aliasNorm)) {
                        if (seenCols.add(rc.normalizedName)) {
                            LookupElementBuilder item = LookupElementBuilder.create(rc.exposedName)
                                    .withTypeText(rc.presentableType(true), true);
                            filtered.addElement(PrioritizedLookupElement.withPriority(item, 34.0));
                            emittedAny = true;
                        }
                    }
                }
            }

            for (SqlAnalyzer.RelationBinding b : visibleRelations) {
                if (b.opaque || b.fromDynamicBranch) continue;
                SqlScopeResolver.ResolvedRelationSchema rel = resolver.resolveRelation(b);
                boolean isDerivedOrCteOrView = b.kind == SqlAnalyzer.RelationKind.DERIVED_TABLE
                        || b.kind == SqlAnalyzer.RelationKind.CTE_REF
                        || rel.baseView != null;
                for (SqlScopeResolver.ResolvedColumn col : rel.orderedColumns) {
                    if (col.ambiguous || rel.duplicateColumnNames.contains(col.normalizedName)) continue;
                    if (!seenCols.add(col.normalizedName)) continue;
                    String typeInfo;
                    if (isDerivedOrCteOrView) {
                        typeInfo = col.presentableType(true);
                    } else if (rel.baseTable != null && col.sourceColumn != null) {
                        String ct = col.sourceColumn.presentableType();
                        typeInfo = rel.baseTable.name + (ct.isEmpty() ? "" : " • " + ct);
                    } else {
                        typeInfo = col.presentableType(false);
                    }
                    LookupElementBuilder item = LookupElementBuilder.create(col.exposedName)
                            .withTypeText(typeInfo, true);
                    filtered.addElement(PrioritizedLookupElement.withPriority(item, 30.0));
                    emittedAny = true;
                }
            }

            if (!emittedAny && visibleRelations.isEmpty()
                    && "sql".equals(statementTag.getName()) && !typedPrefix.isEmpty()) {
                // Reusable <sql> fragment without FROM: offer local schema columns when prefix is typed
                for (LocalSchemaModel.SchemaTable st : schema.allTables()) {
                    if (schema.resolveRelation(st.name).kind
                            == LocalSchemaModel.LocalSchema.RelationResolution.Kind.AMBIGUOUS_CONFLICT) {
                        continue;
                    }
                    for (LocalSchemaModel.SchemaColumn col : st.allColumns()) {
                        if (!seenCols.add(col.normalizedName)) continue;
                        String typeInfo = st.name + (col.presentableType().isEmpty() ? "" : " • " + col.presentableType());
                        LookupElementBuilder item = LookupElementBuilder.create(col.name)
                                .withTypeText(typeInfo, true);
                        filtered.addElement(PrioritizedLookupElement.withPriority(item, 15.0));
                    }
                }
                for (LocalSchemaModel.SchemaView view : schema.allViews()) {
                    if (schema.resolveRelation(view.name).kind
                            != LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW) {
                        continue;
                    }
                    SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(view);
                    if (!viewOut.analyzable) continue;
                    for (SqlScopeResolver.ResolvedColumn col : viewOut.orderedColumns) {
                        if (col.ambiguous || viewOut.duplicateColumnNames.contains(col.normalizedName)) continue;
                        if (!seenCols.add(col.normalizedName)) continue;
                        LookupElementBuilder item = LookupElementBuilder.create(col.exposedName)
                                .withTypeText(col.presentableType(true), true);
                        filtered.addElement(PrioritizedLookupElement.withPriority(item, 14.0));
                    }
                }
            }
        }
    }

    private static void emitResolvedColumns(@NotNull List<SqlScopeResolver.ResolvedColumn> columns,
                                            @NotNull Set<String> duplicateNames,
                                            @NotNull String prefix,
                                            @NotNull CompletionResultSet result,
                                            double priority,
                                            boolean includeSourceOrigin) {
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        Set<String> emitted = new HashSet<>();
        for (SqlScopeResolver.ResolvedColumn col : columns) {
            if (col.ambiguous || duplicateNames.contains(col.normalizedName)) continue;
            if (!emitted.add(col.normalizedName)) continue;
            String typeText = col.presentableType(includeSourceOrigin);
            LookupElementBuilder item = LookupElementBuilder.create(col.exposedName);
            if (!typeText.isEmpty()) {
                item = item.withTypeText(typeText, true);
            }
            filtered.addElement(PrioritizedLookupElement.withPriority(item, priority));
        }
    }

    private static void emitTableColumns(@NotNull LocalSchemaModel.SchemaTable table, @NotNull String prefix,
                                         @NotNull CompletionResultSet result, double priority) {
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        for (LocalSchemaModel.SchemaColumn col : table.allColumns()) {
            String typeText = col.presentableType();
            LookupElementBuilder item = LookupElementBuilder.create(col.name);
            if (!typeText.isEmpty()) {
                item = item.withTypeText(typeText, true);
            }
            filtered.addElement(PrioritizedLookupElement.withPriority(item, priority));
        }
    }

    private static boolean isOrderOrGroupOrHavingPosition(List<SqlLexer.Token> tokens, int lastIdx) {
        for (int i = lastIdx; i >= 0; i--) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isKeyword("ORDER") || t.isKeyword("GROUP") || t.isKeyword("HAVING")) return true;
            if (t.isKeyword("SELECT") || t.isKeyword("FROM") || t.isKeyword("WHERE") || t.isKeyword("SET")) {
                return false;
            }
        }
        return false;
    }

    private static int findExpandedCaretOffset(@NotNull DynamicSqlExpander.ExpandedSql expanded,
                                               @NotNull XmlText currentXmlText,
                                               int relOffset) {
        int fileCaret = currentXmlText.getTextRange().getStartOffset() + relOffset;
        for (DynamicSqlExpander.SourceSpan span : expanded.spans) {
            if (!span.fromInclude && !span.synthetic && span.sourceFileRange != null
                    && span.sourceFileRange.getStartOffset() <= fileCaret
                    && fileCaret <= span.sourceFileRange.getEndOffset()) {
                int spanLen = span.expandedEnd - span.expandedStart;
                int fileLen = span.sourceFileRange.getLength();
                int delta = fileCaret - span.sourceFileRange.getStartOffset();
                if (spanLen != fileLen) {
                    delta = Math.min(delta, spanLen);
                }
                return Math.min(expanded.sql.length(), span.expandedStart + delta);
            }
        }
        return -1;
    }

    private static boolean isTablePosition(List<SqlLexer.Token> tokens, int lastIdx) {
        SqlLexer.Token prev = tokens.get(lastIdx);
        if (prev.kind == SqlLexer.Kind.WORD && TABLE_INTRO_KEYWORDS.contains(prev.upper())) {
            return true;
        }
        // Comma directly in FROM table list: e.g. "SELECT * FROM users u, <caret>"
        if (prev.isPunct(",")) {
            for (int i = lastIdx - 1; i >= 0; i--) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isKeyword("FROM")) return true;
                if (t.isKeyword("SELECT") || t.isKeyword("WHERE") || t.isKeyword("SET")
                        || t.isKeyword("GROUP") || t.isKeyword("ORDER") || t.isKeyword("VALUES")) {
                    return false;
                }
            }
        }
        return false;
    }

    private static boolean isColumnPosition(List<SqlLexer.Token> tokens, int lastIdx, SqlLexer.Token prev) {
        if (prev.kind == SqlLexer.Kind.WORD && COLUMN_INTRO_KEYWORDS.contains(prev.upper())) {
            return true;
        }
        if (prev.kind == SqlLexer.Kind.OPERATOR) {
            return true;
        }
        if (prev.isPunct("(") || prev.isPunct(",")) {
            // Avoid VALUES (...) value list where parameters are expected instead of columns
            for (int i = lastIdx - 1; i >= 0; i--) {
                SqlLexer.Token t = tokens.get(i);
                if (t.isKeyword("VALUES") || t.isKeyword("VALUE")) return false;
                if (t.isKeyword("SELECT") || t.isKeyword("WHERE") || t.isKeyword("SET")
                        || t.isKeyword("INTO") || t.isKeyword("ON") || t.isKeyword("BY")
                        || t.isKeyword("HAVING")) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    static XmlTag findEnclosingSqlRoot(@NotNull PsiElement element) {
        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class);
        while (tag != null) {
            if (!MapperXmlSupport.isMapperTag(tag)) return null;
            if ((MapperXmlSupport.isStatement(tag) || "sql".equals(tag.getName()))
                    && MapperXmlSupport.isMapper(tag.getParentTag())) {
                return tag;
            }
            tag = tag.getParentTag();
        }
        return null;
    }

    private static boolean isInsidePlaceholderOrStringOrComment(@NotNull String before) {
        int n = before.length();
        boolean inSingleQuote = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        int placeholderDepth = 0;

        for (int i = 0; i < n; i++) {
            char c = before.charAt(i);
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && i + 1 < n && before.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (placeholderDepth > 0) {
                if (c == '{') placeholderDepth++;
                else if (c == '}') placeholderDepth--;
                continue;
            }
            if (inSingleQuote) {
                if (c == '\\' && i + 1 < n) {
                    i++;
                } else if (c == '\'') {
                    if (i + 1 < n && before.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (c == '-' && i + 1 < n && before.charAt(i + 1) == '-') {
                inLineComment = true;
                i++;
            } else if (c == '/' && i + 1 < n && before.charAt(i + 1) == '*') {
                inBlockComment = true;
                i++;
            } else if ((c == '#' || c == '$') && i + 1 < n && before.charAt(i + 1) == '{') {
                placeholderDepth = 1;
                i++;
            } else if (c == '\'') {
                inSingleQuote = true;
            }
        }
        return inSingleQuote || inLineComment || inBlockComment || placeholderDepth > 0;
    }

    private static String stripCdataMarkers(@NotNull String s) {
        return s.replace("<![CDATA[", " ").replace("]]>", " ");
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    @Nullable
    private static String extractTrailingIdentifier(@NotNull String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        if (end == 0) return null;
        char last = s.charAt(end - 1);
        if (last == '`' || last == '"' || last == ']') {
            char open = last == ']' ? '[' : last;
            int start = s.lastIndexOf(open, end - 2);
            return start >= 0 ? s.substring(start + 1, end - 1) : null;
        }
        int start = end;
        while (start > 0 && isIdentChar(s.charAt(start - 1))) start--;
        return start < end ? s.substring(start, end) : null;
    }

    private static String formatCandidateType(@NotNull ResultColumnModel.ColumnCandidate cand) {
        if (!cand.tableName.isEmpty()) {
            String origin = !cand.sourceColumnName.isEmpty()
                    && !cand.sourceColumnName.equalsIgnoreCase(cand.columnName)
                    ? cand.tableName + "." + cand.sourceColumnName
                    : cand.tableName;
            return !cand.typeText.isEmpty() ? origin + " • " + cand.typeText : origin;
        }
        return cand.typeText;
    }
}
