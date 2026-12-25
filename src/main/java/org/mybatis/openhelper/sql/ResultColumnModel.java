package org.mybatis.openhelper.sql;

import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.*;

/**
 * Resolves available SQL/DDL columns for MyBatis {@code <resultMap>} {@code column} attributes
 * from linked {@code <select resultMap="...">} statements and/or local DDL schemas.
 */
public final class ResultColumnModel {
    private static final Set<String> COLUMN_OWNER_TAGS = Set.of(
            "id", "result", "arg", "idArg", "discriminator", "association", "collection"
    );

    private static final Set<String> TABLE_ANNOTATIONS = Set.of(
            "javax.persistence.Table",
            "jakarta.persistence.Table",
            "com.baomidou.mybatisplus.annotation.TableName",
            "org.springframework.data.relational.core.mapping.Table"
    );

    public static final class ColumnCandidate {
        public final String columnName;
        public final String normalizedName;
        public final String tableName;
        public final String sourceColumnName;
        public final String typeText;
        public final @Nullable LocalSchemaModel.Location ddlLocation;
        public final boolean ambiguous;

        public ColumnCandidate(@NotNull String columnName, @Nullable String tableName,
                               @Nullable String typeText, @Nullable LocalSchemaModel.Location ddlLocation) {
            this(columnName, tableName, columnName, typeText, ddlLocation, false);
        }

        public ColumnCandidate(@NotNull String columnName, @Nullable String tableName,
                               @Nullable String sourceColumnName, @Nullable String typeText,
                               @Nullable LocalSchemaModel.Location ddlLocation, boolean ambiguous) {
            this.columnName = columnName;
            this.normalizedName = LocalSchemaModel.normalizeIdentifier(columnName);
            this.tableName = ambiguous || tableName == null ? "" : tableName;
            this.sourceColumnName = ambiguous || sourceColumnName == null ? "" : sourceColumnName;
            this.typeText = typeText != null ? typeText : "";
            this.ddlLocation = ambiguous ? null : ddlLocation;
            this.ambiguous = ambiguous;
        }

        @NotNull
        public String effectiveDdlColumnName() {
            return !sourceColumnName.isEmpty() ? sourceColumnName : columnName;
        }
    }

    public static final class ColumnContextInfo {
        public final boolean verifiable;
        public final String sourceDescription;
        public final Map<String, ColumnCandidate> candidates;
        public final String columnPrefix;

        public ColumnContextInfo(boolean verifiable, @NotNull String sourceDescription,
                                 @NotNull Map<String, ColumnCandidate> candidates, @NotNull String columnPrefix) {
            this.verifiable = verifiable;
            this.sourceDescription = sourceDescription;
            this.candidates = Collections.unmodifiableMap(candidates);
            this.columnPrefix = columnPrefix;
        }

        @Nullable
        public ColumnCandidate match(@NotNull String rawAttrColumn) {
            String effective = columnPrefix.isEmpty() ? rawAttrColumn : columnPrefix + rawAttrColumn;
            ColumnCandidate direct = candidates.get(LocalSchemaModel.normalizeIdentifier(effective));
            if (direct != null) return direct;
            if (!columnPrefix.isEmpty()) {
                return candidates.get(LocalSchemaModel.normalizeIdentifier(rawAttrColumn));
            }
            return null;
        }
    }

    public static final class ColumnOccurrence {
        public final String columnName;
        public final TextRange rangeInAttrValue;

        public ColumnOccurrence(@NotNull String columnName, @NotNull TextRange rangeInAttrValue) {
            this.columnName = columnName;
            this.rangeInAttrValue = rangeInAttrValue;
        }
    }

    private ResultColumnModel() {}

    public static boolean isResultColumnAttribute(@Nullable XmlAttribute attribute) {
        if (attribute == null || !"column".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) {
            return false;
        }
        XmlTag tag = attribute.getParent();
        if (!MapperXmlSupport.isMapperTag(tag) || !COLUMN_OWNER_TAGS.contains(tag.getName())) {
            return false;
        }
        return MapperXmlSupport.mapperRoot(tag, false) != null && MapperXmlSupport.isInsideResultMap(tag);
    }

    /**
     * Parses simple {@code column="user_name"} and composite {@code column="{id=user_id,org=org_id}"} values.
     */
    @NotNull
    public static List<ColumnOccurrence> parseColumnOccurrences(@NotNull XmlAttributeValue value) {
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return Collections.emptyList();
        String inner = valueRange.substring(value.getText());
        String trimmed = inner.trim();
        if (trimmed.isEmpty() || trimmed.contains("${") || trimmed.contains("#{")) {
            return Collections.emptyList();
        }

        int base = valueRange.getStartOffset();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            List<ColumnOccurrence> out = new ArrayList<>();
            int open = inner.indexOf('{');
            int close = inner.lastIndexOf('}');
            int segStart = open + 1;
            for (int i = open + 1; i <= close; i++) {
                if (i == close || inner.charAt(i) == ',') {
                    int eq = inner.indexOf('=', segStart);
                    if (eq > segStart && eq < i) {
                        int s = eq + 1;
                        int e = i;
                        while (s < e && Character.isWhitespace(inner.charAt(s))) s++;
                        while (e > s && Character.isWhitespace(inner.charAt(e - 1))) e--;
                        if (e > s) {
                            out.add(new ColumnOccurrence(inner.substring(s, e), TextRange.from(base + s, e - s)));
                        }
                    }
                    segStart = i + 1;
                }
            }
            return out;
        }

        TextRange tr = MapperXmlSupport.trimmedRange(valueRange, inner);
        if (tr == null) return Collections.emptyList();
        return Collections.singletonList(new ColumnOccurrence(tr.substring(value.getText()), tr));
    }

    @NotNull
    public static String collectColumnPrefix(@NotNull XmlTag tag) {
        Deque<String> prefixes = new ArrayDeque<>();
        XmlTag cur = tag.getParentTag();
        while (MapperXmlSupport.isMapperTag(cur)) {
            if ("association".equals(cur.getName()) || "collection".equals(cur.getName())) {
                String p = cur.getAttributeValue("columnPrefix");
                if (p != null && !p.isEmpty()) {
                    prefixes.push(p);
                }
            } else if ("resultMap".equals(cur.getName())) {
                break;
            }
            cur = cur.getParentTag();
        }
        StringBuilder sb = new StringBuilder();
        while (!prefixes.isEmpty()) sb.append(prefixes.pop());
        return sb.toString();
    }

    @NotNull
    public static ColumnContextInfo resolveColumnContext(@NotNull XmlTag columnOwnerTag, boolean forCompletion) {
        Project project = columnOwnerTag.getProject();
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchemaForTag(columnOwnerTag);
        String columnPrefix = collectColumnPrefix(columnOwnerTag);
        XmlTag enclosingResultMap = findEnclosingResultMap(columnOwnerTag);
        if (enclosingResultMap == null) {
            return new ColumnContextInfo(false, "", Collections.emptyMap(), columnPrefix);
        }

        // Strategy 1: Linked <select resultMap="..."> statements referencing this resultMap
        List<XmlTag> linkedSelects = findLinkedSelectStatements(enclosingResultMap);
        if (!linkedSelects.isEmpty()) {
            Map<String, ColumnCandidate> fromSelects = new LinkedHashMap<>();
            boolean allSelectsVerifiable = true;
            for (XmlTag select : linkedSelects) {
                ProgressManager.checkCanceled();
                SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyzeTag(select);
                DynamicSqlExpander.ExpandedSql expanded = analysis.expanded;
                if (expanded.hasUnresolvedInclude || expanded.hasAmbiguousInclude) {
                    allSelectsVerifiable = false;
                    continue;
                }
                if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT
                        || analysis.hasDynamicProjection
                        || analysis.hasUnclosedLexical) {
                    allSelectsVerifiable = false;
                    continue;
                }

                boolean selectResolvable = collectSelectColumns(analysis, schema, fromSelects);
                if (!selectResolvable) {
                    allSelectsVerifiable = false;
                }
            }
            if (!fromSelects.isEmpty()) {
                return new ColumnContextInfo(allSelectsVerifiable, "linked <select> statement",
                        fromSelects, columnPrefix);
            }
            if (!allSelectsVerifiable && !forCompletion) {
                // Linked <select> exists but has dynamic/recursive/unverifiable projection: fail closed for validation.
                return new ColumnContextInfo(false, "linked <select> statement", Collections.emptyMap(), columnPrefix);
            }
        }

        // Strategy 2: Infer local schema table or view from enclosing container's Java type
        if (!schema.isEmpty()) {
            XmlTag container = findOwningContainerTag(columnOwnerTag);
            LocalSchemaModel.LocalSchema.RelationResolution inferredRel = inferRelationFromContainer(container, schema);
            if (inferredRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.AMBIGUOUS_CONFLICT) {
                return new ColumnContextInfo(false, "", Collections.emptyMap(), columnPrefix);
            }
            if (inferredRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE
                    && inferredRel.table != null) {
                LocalSchemaModel.SchemaTable inferredTable = inferredRel.table;
                Map<String, ColumnCandidate> cols = new LinkedHashMap<>();
                for (LocalSchemaModel.SchemaColumn col : inferredTable.allColumns()) {
                    cols.put(col.normalizedName, new ColumnCandidate(
                            col.name, inferredTable.name, col.presentableType(), col.location));
                }
                boolean verifiable = !inferredTable.duplicateDefinition && columnPrefix.isEmpty();
                return new ColumnContextInfo(verifiable, "table '" + inferredTable.name + "'", cols, columnPrefix);
            }
            if (inferredRel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW
                    && inferredRel.view != null) {
                LocalSchemaModel.SchemaView inferredView = inferredRel.view;
                SqlScopeResolver.ViewOutput viewOut = SqlScopeResolver.resolveViewOutput(inferredView, schema);
                if (viewOut.analyzable && !viewOut.columnsByName.isEmpty()) {
                    Map<String, ColumnCandidate> cols = new LinkedHashMap<>();
                    for (SqlScopeResolver.ResolvedColumn col : viewOut.columnsByName.values()) {
                        boolean isDup = col.ambiguous || viewOut.duplicateColumnNames.contains(col.normalizedName);
                        cols.put(col.normalizedName, toColumnCandidate(col, isDup));
                    }
                    boolean verifiable = columnPrefix.isEmpty();
                    return new ColumnContextInfo(verifiable, "view '" + inferredView.name + "'", cols, columnPrefix);
                }
                return new ColumnContextInfo(false, "view '" + inferredView.name + "'",
                        Collections.emptyMap(), columnPrefix);
            }

            // Strategy 3 (completion only): offer columns from all local schema tables and analyzable views
            if (forCompletion) {
                Map<String, ColumnCandidate> allCols = new LinkedHashMap<>();
                for (LocalSchemaModel.SchemaTable table : schema.allTables()) {
                    if (schema.resolveRelation(table.name).kind
                            == LocalSchemaModel.LocalSchema.RelationResolution.Kind.AMBIGUOUS_CONFLICT) {
                        continue;
                    }
                    for (LocalSchemaModel.SchemaColumn col : table.allColumns()) {
                        String key = col.normalizedName;
                        allCols.putIfAbsent(key, new ColumnCandidate(
                                col.name, table.name, col.presentableType(), col.location));
                    }
                }
                for (LocalSchemaModel.SchemaView view : schema.allViews()) {
                    if (schema.resolveRelation(view.name).kind
                            != LocalSchemaModel.LocalSchema.RelationResolution.Kind.VIEW) {
                        continue;
                    }
                    SqlScopeResolver.ViewOutput viewOut = SqlScopeResolver.resolveViewOutput(view, schema);
                    if (!viewOut.analyzable) continue;
                    for (SqlScopeResolver.ResolvedColumn col : viewOut.columnsByName.values()) {
                        if (col.ambiguous || viewOut.duplicateColumnNames.contains(col.normalizedName)) continue;
                        allCols.putIfAbsent(col.normalizedName, toColumnCandidate(col, false));
                    }
                }
                return new ColumnContextInfo(false, "local schema", allCols, columnPrefix);
            }
        }

        return new ColumnContextInfo(false, "", Collections.emptyMap(), columnPrefix);
    }

    private static boolean collectSelectColumns(@NotNull SqlAnalyzer.AnalysisResult analysis,
                                                @NotNull LocalSchemaModel.LocalSchema schema,
                                                @NotNull Map<String, ColumnCandidate> out) {
        SqlScopeResolver resolver = new SqlScopeResolver(analysis, schema);
        SqlScopeResolver.ScopeOutput scopeOut = resolver.resolveScopeOutput(analysis.rootScope);
        if (scopeOut.columnsByName.isEmpty()) {
            return false;
        }

        for (SqlScopeResolver.ResolvedColumn col : scopeOut.columnsByName.values()) {
            boolean isDup = col.ambiguous || scopeOut.duplicateColumnNames.contains(col.normalizedName);
            ColumnCandidate nextCand = toColumnCandidate(col, isDup);

            ColumnCandidate existing = out.get(col.normalizedName);
            if (existing == null) {
                out.put(col.normalizedName, nextCand);
            } else {
                // Multiple linked <select> statements expose the same column name:
                // keep DDL lineage only when both trace to the exact same table & column.
                boolean sameOrigin = !existing.ambiguous && !nextCand.ambiguous
                        && !existing.tableName.isEmpty()
                        && existing.tableName.equalsIgnoreCase(nextCand.tableName)
                        && existing.sourceColumnName.equalsIgnoreCase(nextCand.sourceColumnName);
                if (!sameOrigin) {
                    boolean bothAmbiguous = existing.ambiguous || nextCand.ambiguous;
                    out.put(col.normalizedName, new ColumnCandidate(
                            existing.columnName, "", "",
                            bothAmbiguous ? "ambiguous column" : "SQL projection",
                            null, bothAmbiguous));
                }
            }
        }
        // Offer first-branch labels for completion. Conflicting source columns across
        // branches are insufficient evidence for a missing-column warning.
        if (analysis.rootScope != null && analysis.rootScope.hasSetOperation
                && scopeOut.columnsByName.values().stream().anyMatch(c -> c.sourceColumn == null)) {
            return false;
        }
        return scopeOut.analyzable;
    }

    @NotNull
    private static ColumnCandidate toColumnCandidate(@NotNull SqlScopeResolver.ResolvedColumn col, boolean isDup) {
        String srcTable = !isDup && col.sourceTable != null ? col.sourceTable.name : "";
        String srcCol = !isDup && col.sourceColumn != null ? col.sourceColumn.name : "";
        String typeText;
        if (isDup) {
            typeText = "ambiguous column";
        } else if (col.sourceColumn != null) {
            typeText = col.sourceColumn.presentableType();
        } else if (col.expression) {
            typeText = "SQL expression";
        } else {
            typeText = "SQL projection";
        }
        LocalSchemaModel.Location ddlLoc = !isDup && col.sourceColumn != null ? col.sourceColumn.location : null;
        return new ColumnCandidate(col.exposedName, srcTable, srcCol, typeText, ddlLoc, isDup);
    }

    @Nullable
    public static LocalSchemaModel.SchemaTable inferTableFromContainer(@Nullable XmlTag container,
                                                                       @NotNull LocalSchemaModel.LocalSchema schema) {
        LocalSchemaModel.LocalSchema.RelationResolution rel = inferRelationFromContainer(container, schema);
        return rel.kind == LocalSchemaModel.LocalSchema.RelationResolution.Kind.TABLE ? rel.table : null;
    }

    @NotNull
    private static LocalSchemaModel.LocalSchema.RelationResolution inferRelationFromContainer(
            @Nullable XmlTag container, @NotNull LocalSchemaModel.LocalSchema schema) {
        if (container == null || schema.isEmpty()) {
            return LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND;
        }
        PsiType type = MapperXmlSupport.containerType(container);
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls == null) {
            return LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND;
        }

        // 1. Explicit @Table / @TableName annotation
        String annotatedTable = extractAnnotatedTableName(cls);
        if (annotatedTable != null && !annotatedTable.isBlank()) {
            return schema.resolveRelation(annotatedTable);
        }

        // 2. Exact snake_case match on simple class name, configured MyBatis-Plus table-prefix, or unique common prefix/plural match
        String simpleName = cls.getName();
        if (simpleName == null || simpleName.isBlank()) {
            return LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND;
        }
        String snake = toSnakeCase(simpleName);
        for (String prefix : org.mybatis.openhelper.spring.SpringMapperModel.tablePrefixesForEntity(cls)) {
            LocalSchemaModel.LocalSchema.RelationResolution prefixedByConfig = schema.resolveRelation(prefix + snake);
            if (prefixedByConfig.kind != LocalSchemaModel.LocalSchema.RelationResolution.Kind.NOT_FOUND) {
                return prefixedByConfig;
            }
        }
        LocalSchemaModel.LocalSchema.RelationResolution exact = schema.resolveRelation(snake);
        if (exact.kind != LocalSchemaModel.LocalSchema.RelationResolution.Kind.NOT_FOUND) {
            return exact;
        }

        List<LocalSchemaModel.LocalSchema.RelationResolution> candidates = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (String nameCand : Arrays.asList("t_" + snake, snake + "s", simpleName.toLowerCase(Locale.ROOT))) {
            LocalSchemaModel.LocalSchema.RelationResolution res = schema.resolveRelation(nameCand);
            if (res.kind != LocalSchemaModel.LocalSchema.RelationResolution.Kind.NOT_FOUND) {
                if (seenKeys.add(LocalSchemaModel.normalizeIdentifier(nameCand))) {
                    candidates.add(res);
                }
            }
        }

        return candidates.size() == 1 ? candidates.get(0) : LocalSchemaModel.LocalSchema.RelationResolution.NOT_FOUND;
    }

    @Nullable
    private static String extractAnnotatedTableName(@NotNull PsiClass cls) {
        for (PsiAnnotation ann : cls.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || !TABLE_ANNOTATIONS.contains(qn)) continue;
            String name = readStringAttr(ann, "name");
            if (name != null && !name.isBlank()) return name.trim();
            String value = readStringAttr(ann, "value");
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    @Nullable
    private static String readStringAttr(@NotNull PsiAnnotation ann, @NotNull String attrName) {
        PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue(attrName);
        if (val instanceof PsiLiteralExpression) {
            Object literal = ((PsiLiteralExpression) val).getValue();
            if (literal instanceof String) return (String) literal;
        }
        return null;
    }

    @NotNull
    private static List<XmlTag> findLinkedSelectStatements(@NotNull XmlTag resultMapTag) {
        XmlTag mapper = MapperXmlSupport.mapperRoot(resultMapTag, true);
        String id = resultMapTag.getAttributeValue("id");
        if (mapper == null || id == null || id.isBlank()) return Collections.emptyList();
        String ns = mapper.getAttributeValue("namespace");
        if (ns == null || ns.isBlank()) return Collections.emptyList();
        String qualifiedTarget = ns.trim() + "." + id.trim();

        // Also include child resultMaps that extend this resultMap.
        Set<String> targetKeys = new LinkedHashSet<>();
        targetKeys.add(qualifiedTarget);
        Project project = resultMapTag.getProject();
        List<XmlTag> allMappers = MapperXmlSupport.allMapperRoots(project);

        // Collect direct child resultMaps extending this one (one level + transitive)
        boolean changed = true;
        while (changed) {
            changed = false;
            for (XmlTag m : allMappers) {
                ProgressManager.checkCanceled();
                String mNs = m.getAttributeValue("namespace");
                if (mNs == null || mNs.isBlank()) continue;
                for (XmlTag sub : m.getSubTags()) {
                    if (!MapperXmlSupport.isMapperTag(sub) || !"resultMap".equals(sub.getName())) continue;
                    String ext = sub.getAttributeValue("extends");
                    String subId = sub.getAttributeValue("id");
                    if (ext == null || ext.isBlank() || subId == null || subId.isBlank()) continue;
                    String extKey = ext.contains(".") ? ext.trim() : mNs.trim() + "." + ext.trim();
                    if (targetKeys.contains(extKey)) {
                        if (targetKeys.add(mNs.trim() + "." + subId.trim())) {
                            changed = true;
                        }
                    }
                }
            }
        }

        List<XmlTag> selects = new ArrayList<>();
        for (XmlTag m : allMappers) {
            String mNs = m.getAttributeValue("namespace");
            if (mNs == null || mNs.isBlank()) continue;
            for (XmlTag sub : m.getSubTags()) {
                if (!MapperXmlSupport.isMapperTag(sub) || !"select".equals(sub.getName())) continue;
                String rmAttr = sub.getAttributeValue("resultMap");
                if (rmAttr == null || rmAttr.isBlank()) continue;
                for (String token : rmAttr.split(",")) {
                    String t = token.trim();
                    if (t.isEmpty()) continue;
                    String refKey = t.contains(".") ? t : mNs.trim() + "." + t;
                    if (targetKeys.contains(refKey)) {
                        selects.add(sub);
                        break;
                    }
                }
            }
        }
        return selects;
    }

    @Nullable
    private static XmlTag findEnclosingResultMap(@NotNull XmlTag tag) {
        XmlTag cur = tag;
        while (cur != null) {
            if (!MapperXmlSupport.isMapperTag(cur)) return null;
            if ("resultMap".equals(cur.getName()) && MapperXmlSupport.isMapper(cur.getParentTag())) {
                return cur;
            }
            cur = cur.getParentTag();
        }
        return null;
    }

    @Nullable
    private static XmlTag findOwningContainerTag(@NotNull XmlTag columnOwnerTag) {
        XmlTag parent = columnOwnerTag.getParentTag();
        if (parent == null) return null;
        if ("constructor".equals(parent.getName()) || "discriminator".equals(parent.getName())) {
            return parent.getParentTag();
        }
        return parent;
    }

    @NotNull
    public static String toSnakeCase(@NotNull String camel) {
        StringBuilder sb = new StringBuilder(camel.length() + 4);
        for (int i = 0; i < camel.length(); i++) {
            char c = camel.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && (Character.isLowerCase(camel.charAt(i - 1))
                        || (i + 1 < camel.length() && Character.isLowerCase(camel.charAt(i + 1))))) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
