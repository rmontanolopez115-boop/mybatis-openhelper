package org.mybatis.openhelper.sql;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlText;
import com.intellij.psi.xml.XmlToken;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;

import java.util.*;

/**
 * Provides navigation references from:
 * <ul>
 *   <li>SQL table and column identifiers inside MyBatis XML statements to local DDL declarations</li>
 *   <li>{@code <resultMap>} {@code column} attributes to local DDL column declarations</li>
 * </ul>
 */
public final class SqlSchemaReferences extends PsiReferenceContributor {
    static final class SchemaReference extends PsiPolyVariantReferenceBase<PsiElement> {
        private final List<LocalSchemaModel.SchemaNavigationElement> targets;

        SchemaReference(@NotNull PsiElement element, @NotNull TextRange rangeInElement,
                        @NotNull List<LocalSchemaModel.SchemaNavigationElement> targets) {
            super(element, rangeInElement, true);
            this.targets = targets;
        }

        @Override
        public ResolveResult @NotNull [] multiResolve(boolean incompleteCode) {
            if (targets.isEmpty()) return ResolveResult.EMPTY_ARRAY;
            ResolveResult[] results = new ResolveResult[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                results[i] = new PsiElementResolveResult(targets.get(i));
            }
            return results;
        }
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        // 1. <resultMap> column="..." references to local DDL columns
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class), new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                Project project = element.getProject();
                if (DumbService.isDumb(project) || !(element instanceof XmlAttributeValue)) return PsiReference.EMPTY_ARRAY;
                XmlAttributeValue attrValue = (XmlAttributeValue) element;
                if (attrValue.getContainingFile().getFileType() != XmlFileType.INSTANCE
                        || !attrValue.getManager().isInProject(attrValue)) return PsiReference.EMPTY_ARRAY;
                if (!(attrValue.getParent() instanceof XmlAttribute)) return PsiReference.EMPTY_ARRAY;
                XmlAttribute attr = (XmlAttribute) attrValue.getParent();
                if (!ResultColumnModel.isResultColumnAttribute(attr)) return PsiReference.EMPTY_ARRAY;

                List<ResultColumnModel.ColumnOccurrence> occurrences = ResultColumnModel.parseColumnOccurrences(attrValue);
                if (occurrences.isEmpty()) return PsiReference.EMPTY_ARRAY;

                ResultColumnModel.ColumnContextInfo info = ResultColumnModel.resolveColumnContext(attr.getParent(), false);
                if (info.candidates.isEmpty()) return PsiReference.EMPTY_ARRAY;

                List<PsiReference> refs = new ArrayList<>();
                for (ResultColumnModel.ColumnOccurrence occ : occurrences) {
                    ResultColumnModel.ColumnCandidate matched = info.match(occ.columnName);
                    if (matched != null && !matched.ambiguous && matched.ddlLocation != null) {
                        LocalSchemaModel.SchemaNavigationElement nav = new LocalSchemaModel.SchemaNavigationElement(
                                project, matched.effectiveDdlColumnName(), matched.ddlLocation);
                        refs.add(new SchemaReference(attrValue, occ.rangeInAttrValue, Collections.singletonList(nav)));
                    }
                }
                return refs.toArray(PsiReference.EMPTY_ARRAY);
            }
        });

        // 2. SQL XmlText token table & column references to local DDL declarations
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlToken.class), new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                Project project = element.getProject();
                if (DumbService.isDumb(project) || !(element instanceof XmlToken)) return PsiReference.EMPTY_ARRAY;
                if (!(element.getParent() instanceof XmlText)) return PsiReference.EMPTY_ARRAY;
                XmlToken xmlToken = (XmlToken) element;
                XmlText xmlText = (XmlText) element.getParent();
                if (xmlText.getContainingFile().getFileType() != XmlFileType.INSTANCE
                        || !xmlText.getManager().isInProject(xmlText)) return PsiReference.EMPTY_ARRAY;

                XmlTag root = SqlSchemaCompletion.findEnclosingSqlRoot(xmlText);
                if (root == null) return PsiReference.EMPTY_ARRAY;

                LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchemaForTag(root);
                if (schema.isEmpty()) return PsiReference.EMPTY_ARRAY;

                SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyzeTag(root);
                SqlScopeResolver resolver = new SqlScopeResolver(analysis, schema);
                TextRange tokenRange = xmlToken.getTextRange();
                List<PsiReference> refs = new ArrayList<>();
                Set<TextRange> usedRanges = new HashSet<>();

                // Scope-aware table and column references across all query scopes (root, CTEs, derived tables, subqueries)
                for (SqlAnalyzer.QueryScope scope : analysis.allScopes) {
                    for (SqlAnalyzer.RelationBinding binding : scope.relations) {
                        if (binding.kind != SqlAnalyzer.RelationKind.BASE_TABLE || binding.tableRef == null) continue;
                        SqlAnalyzer.TableRef tr = binding.tableRef;
                        if (tr.fromInclude || tr.dynamicName || tr.directFileRange == null) continue;
                        if (!tokenRange.contains(tr.directFileRange)) continue;
                        LocalSchemaModel.LocalSchema.RelationResolution relRes =
                                schema.resolveRelation(tr.qualifiedOrSimpleName());
                        if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.NOT_FOUND
                                || relRes.allLocations.isEmpty()) continue;
                        TextRange rel = tr.directFileRange.shiftLeft(tokenRange.getStartOffset());
                        if (!usedRanges.add(rel)) continue;
                        String targetName = relRes.table != null ? relRes.table.name
                                : (relRes.view != null ? relRes.view.name : tr.tableName);
                        List<LocalSchemaModel.SchemaNavigationElement> navs = new ArrayList<>();
                        for (LocalSchemaModel.Location loc : relRes.allLocations) {
                            navs.add(new LocalSchemaModel.SchemaNavigationElement(project, targetName, loc));
                        }
                        refs.add(new SchemaReference(xmlToken, rel, navs));
                    }

                    for (SqlAnalyzer.ColumnRef cr : scope.columnRefs) {
                        if (cr.fromInclude || cr.directFileRange == null) continue;
                        if (!tokenRange.contains(cr.directFileRange)) continue;
                        TextRange rel = cr.directFileRange.shiftLeft(tokenRange.getStartOffset());
                        if (!usedRanges.add(rel)) continue;

                        List<LocalSchemaModel.SchemaNavigationElement> targets =
                                resolveScopedColumnTargets(project, root, scope, cr, resolver, schema);
                        if (!targets.isEmpty()) {
                            refs.add(new SchemaReference(xmlToken, rel, targets));
                        }
                    }
                }

                // INSERT target column references
                if (analysis.insertInfo != null) {
                    SqlAnalyzer.TableRef targetTableRef = analysis.insertInfo.targetTable;
                    LocalSchemaModel.LocalSchema.RelationResolution targetRel = targetTableRef.dynamicName
                            ? LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND
                            : schema.resolveRelation(targetTableRef.qualifiedOrSimpleName());
                    if (targetRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                            && targetRel.table != null && !targetRel.table.duplicateDefinition) {
                        LocalSchemaModel.SchemaTable targetTable = targetRel.table;
                        for (SqlAnalyzer.ColumnRef cr : analysis.insertInfo.targetColumns) {
                            if (cr.fromInclude || cr.directFileRange == null) continue;
                            if (!tokenRange.contains(cr.directFileRange)) continue;
                            TextRange rel = cr.directFileRange.shiftLeft(tokenRange.getStartOffset());
                            if (!usedRanges.add(rel)) continue;
                            LocalSchemaModel.SchemaColumn col = targetTable.findColumn(cr.columnName);
                            if (col != null && col.location != null) {
                                refs.add(new SchemaReference(xmlToken, rel, Collections.singletonList(
                                        new LocalSchemaModel.SchemaNavigationElement(project, col.name, col.location))));
                            }
                        }
                    } else if (targetRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW
                            && targetRel.view != null) {
                        SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(targetRel.view);
                        if (viewOut.analyzable) {
                            for (SqlAnalyzer.ColumnRef cr : analysis.insertInfo.targetColumns) {
                                if (cr.fromInclude || cr.directFileRange == null) continue;
                                if (!tokenRange.contains(cr.directFileRange)) continue;
                                TextRange rel = cr.directFileRange.shiftLeft(tokenRange.getStartOffset());
                                if (!usedRanges.add(rel)) continue;
                                String norm = LocalSchemaModel.normalizeIdentifier(cr.columnName);
                                SqlScopeResolver.ResolvedColumn col = viewOut.columnsByName.get(norm);
                                if (col != null && !col.ambiguous && !viewOut.duplicateColumnNames.contains(norm)
                                        && col.sourceColumn != null && col.sourceColumn.location != null) {
                                    refs.add(new SchemaReference(xmlToken, rel, Collections.singletonList(
                                            new LocalSchemaModel.SchemaNavigationElement(
                                                    project, col.sourceColumn.name, col.sourceColumn.location))));
                                }
                            }
                        }
                    }
                }

                return refs.toArray(PsiReference.EMPTY_ARRAY);
            }
        });
    }

    @NotNull
    private static List<LocalSchemaModel.SchemaNavigationElement> resolveScopedColumnTargets(
            @NotNull Project project, @NotNull XmlTag root,
            @NotNull SqlAnalyzer.QueryScope scope, @NotNull SqlAnalyzer.ColumnRef cr,
            @NotNull SqlScopeResolver resolver, @NotNull LocalSchemaModel.LocalSchema schema) {
        SqlScopeResolver.ColumnResolution res = resolver.resolveColumn(scope, cr.qualifier, cr.columnName, cr.context);
        if (res.status == SqlScopeResolver.ColumnResolution.Status.RESOLVED_UNIQUE
                && res.column != null && res.column.sourceColumn != null
                && res.column.sourceColumn.location != null) {
            return Collections.singletonList(new LocalSchemaModel.SchemaNavigationElement(
                    project, res.column.sourceColumn.name, res.column.sourceColumn.location));
        }
        if (res.status == SqlScopeResolver.ColumnResolution.Status.RESOLVED_AMBIGUOUS
                && cr.qualifier == null && res.candidateDdlColumns.size() > 1) {
            List<LocalSchemaModel.SchemaNavigationElement> out = new ArrayList<>(res.candidateDdlColumns.size());
            for (LocalSchemaModel.SchemaColumn col : res.candidateDdlColumns) {
                if (col.location != null) {
                    out.add(new LocalSchemaModel.SchemaNavigationElement(project, col.name, col.location));
                }
            }
            return out;
        }
        // Standalone <sql> fragment with no visible FROM relations: allow direct table/view.col navigation
        if (res.status == SqlScopeResolver.ColumnResolution.Status.UNVERIFIABLE
                && cr.qualifier != null && "sql".equals(root.getName())
                && !resolver.hasAnyVisibleRelation(scope)) {
            LocalSchemaModel.LocalSchema.RelationResolution relRes = schema.resolveRelation(cr.qualifier);
            if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                    && relRes.table != null && !relRes.table.duplicateDefinition) {
                LocalSchemaModel.SchemaColumn col = relRes.table.findColumn(cr.columnName);
                if (col != null && col.location != null) {
                    return Collections.singletonList(
                            new LocalSchemaModel.SchemaNavigationElement(project, col.name, col.location));
                }
            } else if (relRes.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW
                    && relRes.view != null) {
                SqlScopeResolver.ViewOutput viewOut = resolver.resolveViewOutput(relRes.view);
                String norm = LocalSchemaModel.normalizeIdentifier(cr.columnName);
                SqlScopeResolver.ResolvedColumn col = viewOut.analyzable ? viewOut.columnsByName.get(norm) : null;
                if (col != null && !col.ambiguous && !viewOut.duplicateColumnNames.contains(norm)
                        && col.sourceColumn != null && col.sourceColumn.location != null) {
                    return Collections.singletonList(new LocalSchemaModel.SchemaNavigationElement(
                            project, col.sourceColumn.name, col.sourceColumn.location));
                }
            }
        }
        return Collections.emptyList();
    }
}
