package org.mybatis.openhelper.sql;

import com.intellij.codeInspection.LocalInspectionTool;
import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.XmlElementVisitor;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.db.DatabaseConsistencyChecker;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import com.intellij.psi.PsiType;

import java.util.*;

/**
 * Independent static SQL analysis, dynamic SQL check, dangerous SQL detection,
 * and local-schema consistency inspection for MyBatis mapper XML files.
 */
public final class MyBatisSqlInspection extends LocalInspectionTool {
    public static final String SHORT_NAME = "MyBatisSqlAnalysis";

    @Override
    public @NotNull String getShortName() {
        return SHORT_NAME;
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        Project project = holder.getProject();
        if (DumbService.isDumb(project)) return PsiElementVisitor.EMPTY_VISITOR;
        if (holder.getFile().getFileType() != XmlFileType.INSTANCE) return PsiElementVisitor.EMPTY_VISITOR;
        if (!(holder.getFile() instanceof XmlFile)) return PsiElementVisitor.EMPTY_VISITOR;
        XmlFile xmlFile = (XmlFile) holder.getFile();
        XmlDocument doc = xmlFile.getDocument();
        XmlTag root = doc == null ? null : doc.getRootTag();
        if (!MapperXmlSupport.isMapper(root) || PsiTreeUtil.hasErrorElements(root)) {
            return PsiElementVisitor.EMPTY_VISITOR;
        }

        return new XmlElementVisitor() {
            @Override
            public void visitXmlTag(XmlTag tag) {
                if (!MapperXmlSupport.isMapperTag(tag)) return;
                if (MapperXmlSupport.isMapper(tag.getParentTag())
                        && (MapperXmlSupport.isStatement(tag) || "sql".equals(tag.getName()))) {
                    inspectStatementOrFragment(tag, holder);
                }
            }

            @Override
            public void visitXmlAttributeValue(XmlAttributeValue value) {
                if (!(value.getParent() instanceof XmlAttribute)) return;
                XmlAttribute attr = (XmlAttribute) value.getParent();
                if (!ResultColumnModel.isResultColumnAttribute(attr)) return;
                inspectResultMapColumn(value, attr, holder);
            }
        };
    }

    private static void inspectStatementOrFragment(@NotNull XmlTag tag, @NotNull ProblemsHolder holder) {
        boolean isSqlFragment = "sql".equals(tag.getName());
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyzeTag(tag);
        DynamicSqlExpander.ExpandedSql expanded = analysis.expanded;

        // 1. Dynamic SQL structural diagnostics
        for (DynamicSqlExpander.Diagnostic d : expanded.diagnostics) {
            if (d.element.getContainingFile() != tag.getContainingFile()) continue;
            registerProblem(holder, d.element, d.rangeInFile, d.message, ProblemHighlightType.WARNING);
        }

        // 2. Unclosed lexical tokens (quotes, comments, placeholders)
        if (analysis.hasUnclosedLexical) {
            registerProblem(holder, tag, tagNameRange(tag),
                    "Unclosed SQL string literal, comment, or MyBatis placeholder in expanded SQL",
                    ProblemHighlightType.WARNING);
            return;
        }

        // 3. Post-expansion SQL syntax issues
        for (SqlAnalyzer.SyntaxIssue issue : analysis.syntaxIssues) {
            registerAtFileRangeOrTag(holder, tag, issue.directFileRange, issue.message, ProblemHighlightType.WARNING);
        }

        // 4. Statement tag vs SQL verb mismatch (top-level statements only)
        if (!isSqlFragment && analysis.statementKind != SqlAnalyzer.StatementKind.UNKNOWN
                && !expanded.hasUnresolvedInclude) {
            checkStatementVerbMatch(tag, analysis.statementKind, holder);
        }

        // 5. Dangerous SQL checks (top-level statements only)
        if (!isSqlFragment) {
            checkDangerousSql(tag, expanded, analysis, holder);
        }

        // 6. ${...} SQL injection risk warnings
        for (SqlAnalyzer.DollarRisk risk : analysis.dollarRisks) {
            if (risk.fromInclude) continue;
            if (MapperXmlSupport.isMyBatisPlusWrapperSegment(tag, risk.placeholderText)) continue;
            if (risk.inValueOrConditionContext) {
                registerAtFileRangeOrTag(holder, tag, risk.directFileRange,
                        "Potential SQL injection risk: '" + risk.placeholderText
                                + "' interpolates raw text; prefer '#{...}'",
                        ProblemHighlightType.WARNING);
            } else {
                registerAtFileRangeOrTag(holder, tag, risk.directFileRange,
                        "Raw SQL interpolation '" + risk.placeholderText
                                + "' requires strict allowlist validation",
                        ProblemHighlightType.WEAK_WARNING);
            }
        }

        // 7. Static local-schema consistency checks (only when local DDL schema is present)
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchemaForTag(tag);
        if (!schema.isEmpty() && !expanded.hasUnresolvedInclude && !expanded.hasAmbiguousInclude) {
            checkSchemaConsistency(tag, isSqlFragment, expanded, analysis, schema, holder);
        }
    }

    private static void checkStatementVerbMatch(@NotNull XmlTag tag, @NotNull SqlAnalyzer.StatementKind kind,
                                                @NotNull ProblemsHolder holder) {
        String tagName = tag.getName();
        boolean match = ("select".equals(tagName) && kind == SqlAnalyzer.StatementKind.SELECT)
                || ("insert".equals(tagName) && kind == SqlAnalyzer.StatementKind.INSERT)
                || ("update".equals(tagName) && kind == SqlAnalyzer.StatementKind.UPDATE)
                || ("delete".equals(tagName) && kind == SqlAnalyzer.StatementKind.DELETE);
        if (!match) {
            registerProblem(holder, tag, tagNameRange(tag),
                    "SQL statement starts with " + kind.name() + " inside <" + tagName + "> tag",
                    ProblemHighlightType.WARNING);
        }
    }

    private static void checkDangerousSql(@NotNull XmlTag tag, @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                          @NotNull SqlAnalyzer.AnalysisResult analysis,
                                          @NotNull ProblemsHolder holder) {
        boolean isUpdateOrDelete = analysis.statementKind == SqlAnalyzer.StatementKind.UPDATE
                || analysis.statementKind == SqlAnalyzer.StatementKind.DELETE;
        if (!isUpdateOrDelete) return;

        String verb = analysis.statementKind.name();
        if (!analysis.hasWhereClause && !expanded.hasUnresolvedInclude) {
            if (expanded.hasDynamicWhereTag && expanded.dynamicWhereTag != null) {
                registerProblem(holder, expanded.dynamicWhereTag, tagNameRange(expanded.dynamicWhereTag),
                        "Dynamic WHERE in " + verb + " is empty and will affect all rows",
                        ProblemHighlightType.WARNING);
            } else {
                registerProblem(holder, tag, tagNameRange(tag),
                        "Dangerous " + verb + " without WHERE clause affects all rows",
                        ProblemHighlightType.GENERIC_ERROR_OR_WARNING);
            }
        } else if (expanded.dynamicWhereMayBeEmpty && expanded.dynamicWhereTag != null
                && expanded.dynamicWhereTag.getContainingFile() == tag.getContainingFile()) {
            registerProblem(holder, expanded.dynamicWhereTag, tagNameRange(expanded.dynamicWhereTag),
                    "Dynamic WHERE in " + verb + " may become empty at runtime and affect all rows",
                    ProblemHighlightType.WARNING);
        } else if (analysis.hasTautologyWhere) {
            registerProblem(holder, tag, tagNameRange(tag),
                    "Dangerous tautological WHERE clause in " + verb + " may affect all rows",
                    ProblemHighlightType.WARNING);
        }

        if (analysis.statementKind == SqlAnalyzer.StatementKind.UPDATE
                && expanded.dynamicSetMayBeEmpty && expanded.dynamicSetTag != null
                && expanded.dynamicSetTag.getContainingFile() == tag.getContainingFile()) {
            registerProblem(holder, expanded.dynamicSetTag, tagNameRange(expanded.dynamicSetTag),
                    "Dynamic SET clause in UPDATE may become empty at runtime",
                    ProblemHighlightType.WEAK_WARNING);
        }
    }

    private static void checkSchemaConsistency(@NotNull XmlTag tag, boolean isSqlFragment,
                                               @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                               @NotNull SqlAnalyzer.AnalysisResult analysis,
                                               @NotNull LocalSchemaModel.LocalSchema schema,
                                               @NotNull ProblemsHolder holder) {
        SqlScopeResolver resolver = new SqlScopeResolver(analysis, schema);
        Set<TextRange> reportedTableRanges = new HashSet<>();
        Set<TextRange> reportedColRanges = new HashSet<>();

        for (SqlAnalyzer.QueryScope scope : analysis.allScopes) {
            // Check base table existence in every scope (CTEs, derived tables, subqueries, top-level)
            for (SqlAnalyzer.RelationBinding binding : scope.relations) {
                if (binding.kind != SqlAnalyzer.RelationKind.BASE_TABLE || binding.tableRef == null) continue;
                SqlAnalyzer.TableRef tr = binding.tableRef;
                if (tr.dynamicName || tr.fromInclude || SqlAnalyzer.isSystemTable(tr.qualifiedOrSimpleName())) {
                    continue;
                }
                if (schema.resolveRelation(tr.qualifiedOrSimpleName()).kind
                        == LocalSchemaModel.LocalSchema.RelationResolution.Kind.NOT_FOUND) {
                    if (tr.directFileRange == null || reportedTableRanges.add(tr.directFileRange)) {
                        registerAtFileRangeOrTag(holder, tag, tr.directFileRange,
                                "Table '" + tr.qualifiedOrSimpleName() + "' not found in local schema",
                                ProblemHighlightType.WARNING);
                    }
                }
            }

            // Check verifiable set-operation (UNION/INTERSECT/EXCEPT/MINUS) branch column count mismatch
            if (scope.hasSetOperation && !scope.hasDynamicWith && !scope.hasDynamicSetOp
                    && !scope.hasOpaqueConstruct && scope.setBranchScopes.size() >= 2) {
                checkSetOperationArity(tag, expanded, scope, resolver, holder);
            }

            // Check qualified & unqualified column references within THIS scope
            for (SqlAnalyzer.ColumnRef cr : scope.columnRefs) {
                if (cr.fromInclude) continue;
                if (isSqlFragment && cr.qualifier == null && !resolver.hasAnyVisibleRelation(scope)) {
                    continue;
                }
                SqlScopeResolver.ColumnResolution res = resolver.resolveColumn(
                        scope, cr.qualifier, cr.columnName, cr.context);
                if (res.status == SqlScopeResolver.ColumnResolution.Status.NOT_FOUND_VERIFIABLE
                        && res.diagnosticTargetDesc != null) {
                    if (cr.directFileRange == null || reportedColRanges.add(cr.directFileRange)) {
                        registerAtFileRangeOrTag(holder, tag, cr.directFileRange,
                                "Column '" + cr.columnName + "' not found in " + res.diagnosticTargetDesc,
                                ProblemHighlightType.WARNING);
                    }
                }
            }
        }

        // Check INSERT target columns, VALUES count mismatch, INSERT...SELECT count mismatch, missing NOT NULL columns, and useGeneratedKeys consistency
        if (!isSqlFragment && analysis.insertInfo != null) {
            checkInsertConsistency(tag, expanded, analysis, analysis.insertInfo, resolver, schema, holder);
            LocalSchemaModel.LocalSchema.RelationResolution insertRel = analysis.insertInfo.targetTable.dynamicName
                    ? LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND
                    : schema.resolveRelation(analysis.insertInfo.targetTable.qualifiedOrSimpleName());
            if (insertRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE) {
                for (DatabaseConsistencyChecker.ConsistencyIssue gkIssue :
                        DatabaseConsistencyChecker.checkInsertGeneratedKeys(tag, analysis.insertInfo, schema)) {
                    registerProblem(holder, tag, tagNameRange(tag), gkIssue.message, gkIssue.severity);
                }
            }
        }
    }

    private static void checkSetOperationArity(@NotNull XmlTag tag,
                                               @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                               @NotNull SqlAnalyzer.QueryScope setScope,
                                               @NotNull SqlScopeResolver resolver,
                                               @NotNull ProblemsHolder holder) {
        List<SqlScopeResolver.ScopeOutput> branchOuts = new ArrayList<>(setScope.setBranchScopes.size());
        for (SqlAnalyzer.QueryScope branch : setScope.setBranchScopes) {
            SqlScopeResolver.ScopeOutput bOut = resolver.resolveScopeOutput(branch);
            if (!bOut.positionalAnalyzable || bOut.positionalColumns.isEmpty()) {
                return; // Fail closed when any branch is dynamic, opaque, or not statically countable
            }
            branchOuts.add(bOut);
        }
        int expected = branchOuts.get(0).positionalColumns.size();
        for (int i = 1; i < branchOuts.size(); i++) {
            int actual = branchOuts.get(i).positionalColumns.size();
            if (actual != expected) {
                SqlAnalyzer.QueryScope mismatchBranch = setScope.setBranchScopes.get(i);
                TextRange branchRange = expanded.mapToDirectFileRange(
                        mismatchBranch.startOffset, Math.min(mismatchBranch.endOffset, mismatchBranch.startOffset + 6));
                registerAtFileRangeOrTag(holder, tag, branchRange,
                        "Set operation branch column count mismatch (expected " + expected
                                + " column(s), found " + actual + ")",
                        ProblemHighlightType.WARNING);
                return;
            }
        }
    }

    private static void checkInsertConsistency(@NotNull XmlTag tag,
                                               @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                               @NotNull SqlAnalyzer.AnalysisResult analysis,
                                               @NotNull SqlAnalyzer.InsertInfo insertInfo,
                                               @NotNull SqlScopeResolver resolver,
                                               @NotNull LocalSchemaModel.LocalSchema schema,
                                               @NotNull ProblemsHolder holder) {
        LocalSchemaModel.LocalSchema.RelationResolution targetRel = insertInfo.targetTable.dynamicName
                ? LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND
                : schema.resolveRelation(insertInfo.targetTable.qualifiedOrSimpleName());
        LocalSchemaModel.SchemaTable targetTable =
                targetRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                        ? targetRel.table : null;

        Set<String> insertedCols = new HashSet<>();
        if (targetTable != null && !targetTable.duplicateDefinition) {
            for (SqlAnalyzer.ColumnRef col : insertInfo.targetColumns) {
                insertedCols.add(LocalSchemaModel.normalizeIdentifier(col.columnName));
                if (!col.fromInclude && targetTable.findColumn(col.columnName) == null) {
                    registerAtFileRangeOrTag(holder, tag, col.directFileRange,
                            "Column '" + col.columnName + "' not found in table '" + targetTable.name + "'",
                            ProblemHighlightType.WARNING);
                }
            }
        } else if (targetRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW
                && targetRel.view != null) {
            SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(targetRel.view);
            if (viewOut.analyzable) {
                for (SqlAnalyzer.ColumnRef col : insertInfo.targetColumns) {
                    String norm = LocalSchemaModel.normalizeIdentifier(col.columnName);
                    if (!col.fromInclude && !viewOut.columnsByName.containsKey(norm)) {
                        registerAtFileRangeOrTag(holder, tag, col.directFileRange,
                                "Column '" + col.columnName + "' not found in view '" + targetRel.view.name + "'",
                                ProblemHighlightType.WARNING);
                    }
                }
            }
        }

        // Check column count vs VALUES (...) count when statically countable
        if (insertInfo.staticallyCountable && insertInfo.hasExplicitColumnList) {
            int colCount = insertInfo.targetColumns.size();
            for (int valCount : insertInfo.valueTupleCounts) {
                if (valCount != colCount) {
                    registerProblem(holder, tag, tagNameRange(tag),
                            "INSERT column count (" + colCount + ") does not match VALUES expression count (" + valCount + ")",
                            ProblemHighlightType.WARNING);
                    break;
                }
            }
        }

        // Check column count vs INSERT ... SELECT projection count when statically countable
        if (insertInfo.hasExplicitColumnList && !insertInfo.hasValuesClause
                && !expanded.hasDynamicTags && !expanded.hasUnresolvedInclude && !expanded.hasAmbiguousInclude) {
            int colCount = insertInfo.targetColumns.size();
            for (SqlAnalyzer.QueryScope child : analysis.rootScope.childScopes) {
                if (child.kind == SqlAnalyzer.ScopeKind.INSERT_SELECT) {
                    SqlScopeResolver.ScopeOutput selOut = resolver.resolveScopeOutput(child);
                    if (selOut.positionalAnalyzable && !selOut.positionalColumns.isEmpty()
                            && selOut.positionalColumns.size() != colCount) {
                        registerProblem(holder, tag, tagNameRange(tag),
                                "INSERT column count (" + colCount
                                        + ") does not match SELECT projection count (" + selOut.positionalColumns.size() + ")",
                                ProblemHighlightType.WARNING);
                    }
                    break;
                }
            }
        }

        // Check missing NOT NULL columns without default/auto-increment
        if (targetTable != null && !targetTable.duplicateDefinition && insertInfo.hasExplicitColumnList
                && !expanded.hasDynamicTags && !expanded.hasUnresolvedInclude) {
            List<String> missingRequired = new ArrayList<>();
            for (LocalSchemaModel.SchemaColumn col : targetTable.allColumns()) {
                if (col.isRequiredForInsert() && !insertedCols.contains(col.normalizedName)) {
                    missingRequired.add(col.name);
                }
            }
            if (!missingRequired.isEmpty()) {
                registerProblem(holder, tag, tagNameRange(tag),
                        "INSERT into '" + targetTable.name + "' omits NOT NULL column(s) without default: "
                                + String.join(", ", missingRequired),
                        ProblemHighlightType.WEAK_WARNING);
            }
        }
    }

    private static void inspectResultMapColumn(@NotNull XmlAttributeValue value, @NotNull XmlAttribute attr,
                                               @NotNull ProblemsHolder holder) {
        List<ResultColumnModel.ColumnOccurrence> occurrences = ResultColumnModel.parseColumnOccurrences(value);
        if (occurrences.isEmpty()) return;

        ResultColumnModel.ColumnContextInfo ctx = ResultColumnModel.resolveColumnContext(attr.getParent(), false);
        if (!ctx.verifiable || ctx.candidates.isEmpty()) return;

        for (ResultColumnModel.ColumnOccurrence occ : occurrences) {
            ResultColumnModel.ColumnCandidate matched = ctx.match(occ.columnName);
            if (matched == null) {
                holder.registerProblem(value,
                        "Unknown MyBatis resultMap column '" + occ.columnName
                                + "' (not found in " + ctx.sourceDescription + ")",
                        ProblemHighlightType.WEAK_WARNING,
                        occ.rangeInAttrValue);
            } else if (!matched.ambiguous && occurrences.size() == 1) {
                checkResultMapColumnTypeAndKey(value, attr, occ, matched, holder);
            }
        }
    }

    private static void checkResultMapColumnTypeAndKey(@NotNull XmlAttributeValue value,
                                                       @NotNull XmlAttribute attr,
                                                       @NotNull ResultColumnModel.ColumnOccurrence occ,
                                                       @NotNull ResultColumnModel.ColumnCandidate matched,
                                                       @NotNull ProblemsHolder holder) {
        XmlTag tag = attr.getParent();
        if (tag == null || (!"id".equals(tag.getName()) && !"result".equals(tag.getName()))) return;
        if (matched.ambiguous || matched.tableName.isEmpty() || matched.sourceColumnName.isEmpty()) return;
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchemaForTag(tag);
        LocalSchemaModel.LocalSchema.RelationResolution stRel = schema.resolveRelation(matched.tableName);
        if (stRel.kind != LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                || stRel.table == null || stRel.table.duplicateDefinition) return;
        LocalSchemaModel.SchemaTable st = stRel.table;
        LocalSchemaModel.SchemaColumn sc = st.findColumn(matched.sourceColumnName);
        if (sc == null) return;

        // Check <id> pointing to a non-PK column (when table has defined PKs)
        if ("id".equals(tag.getName())) {
            boolean tableHasPk = false;
            for (LocalSchemaModel.SchemaColumn c : st.allColumns()) {
                if (c.primaryKey) {
                    tableHasPk = true;
                    break;
                }
            }
            if (tableHasPk && !sc.primaryKey) {
                holder.registerProblem(value,
                        "<id> column '" + sc.name + "' is not a PRIMARY KEY in table '" + st.name + "'",
                        ProblemHighlightType.WEAK_WARNING,
                        occ.rangeInAttrValue);
            }
        }

        // Check property Java type vs DB column SQL type when uniquely resolved
        String propName = tag.getAttributeValue("property");
        if (propName == null || propName.isBlank() || propName.contains(".")
                || propName.contains("${") || propName.contains("#{")) {
            return;
        }
        // Skip explicit custom typeHandler since custom handler controls conversion
        if (tag.getAttributeValue("typeHandler") != null) return;

        PsiType containerType = MapperXmlSupport.containerType(tag.getParentTag());
        if (containerType == null) return;
        PsiType propValueType = MapperXmlSupport.resolveResultPropertyType(containerType, propName.trim());
        if (propValueType == null) return;

        DatabaseMetadataModel.ColumnMetadata colMeta = DatabaseMetadataModel.ColumnMetadata.fromSchemaColumn(sc);
        DatabaseConsistencyChecker.ConsistencyIssue typeIssue = DatabaseConsistencyChecker.checkTypeCompatibility(
                propValueType, colMeta, value, propName.trim());
        if (typeIssue != null) {
            holder.registerProblem(value, typeIssue.message, typeIssue.severity, occ.rangeInAttrValue);
        }
    }

    private static void registerAtFileRangeOrTag(@NotNull ProblemsHolder holder, @NotNull XmlTag fallbackTag,
                                                 @Nullable TextRange fileRange, @NotNull String message,
                                                 @NotNull ProblemHighlightType highlightType) {
        if (fileRange != null && fallbackTag.getTextRange().contains(fileRange)) {
            PsiElement leaf = fallbackTag.getContainingFile().findElementAt(fileRange.getStartOffset());
            XmlText xmlText = PsiTreeUtil.getParentOfType(leaf, XmlText.class, false);
            if (xmlText != null && xmlText.getTextRange().contains(fileRange)) {
                TextRange rel = fileRange.shiftLeft(xmlText.getTextRange().getStartOffset());
                holder.registerProblem(xmlText, message, highlightType, rel);
                return;
            }
            TextRange relToTag = fileRange.shiftLeft(fallbackTag.getTextRange().getStartOffset());
            holder.registerProblem(fallbackTag, message, highlightType, relToTag);
            return;
        }
        registerProblem(holder, fallbackTag, tagNameRange(fallbackTag), message, highlightType);
    }

    private static void registerProblem(@NotNull ProblemsHolder holder, @NotNull PsiElement element,
                                        @Nullable TextRange fileRange, @NotNull String message,
                                        @NotNull ProblemHighlightType highlightType) {
        if (fileRange != null && element.getTextRange().contains(fileRange)) {
            TextRange rel = fileRange.shiftLeft(element.getTextRange().getStartOffset());
            holder.registerProblem(element, message, highlightType, rel);
        } else {
            holder.registerProblem(element, message, highlightType);
        }
    }

    @NotNull
    private static TextRange tagNameRange(@NotNull XmlTag tag) {
        TextRange full = tag.getTextRange();
        int len = Math.min(full.getLength(), tag.getName().length() + 1);
        return TextRange.from(full.getStartOffset(), Math.max(1, len));
    }
}
