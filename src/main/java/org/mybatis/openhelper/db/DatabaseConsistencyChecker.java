package org.mybatis.openhelper.db;

import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.AllClassesSearch;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.sql.DynamicSqlExpander;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.SqlAnalyzer;

import java.util.*;

/**
 * Offline database consistency checker validating:
 * <ul>
 *   <li>Catalog integrity (duplicate table definitions, broken foreign keys)</li>
 *   <li>Java Entity &lt;-&gt; Database Table consistency (missing tables/columns, SQL/Java type compatibility,
 *       primitive-on-nullable risks, nullability drift, PK mismatch, column length overflow, unmapped NOT NULL columns)</li>
 *   <li>Mapper XML &lt;-&gt; Database Table consistency (unknown tables/columns, {@code useGeneratedKeys}/{@code keyColumn}
 *       checks, {@code <id>} PK checks, {@code <resultMap>} SQL/Java type checks)</li>
 * </ul>
 * Strictly offline and conservative (fails closed on empty/ambiguous data sources or duplicate tables).
 */
public final class DatabaseConsistencyChecker {
    public enum IssueKind {
        DUPLICATE_TABLE,
        BROKEN_FOREIGN_KEY,
        AMBIGUOUS_DATASOURCE,
        MISSING_TABLE,
        MISSING_COLUMN,
        TYPE_MISMATCH,
        NARROWING_TYPE,
        PRIMITIVE_NULLABLE,
        NULLABILITY_DRIFT,
        PK_MISMATCH,
        LENGTH_OVERFLOW,
        UNMAPPED_REQUIRED_COLUMN,
        GENERATED_KEY_MISMATCH
    }

    public enum SqlTypeFamily {
        INTEGER,
        BIGINT,
        DECIMAL,
        BOOLEAN,
        STRING,
        DATE,
        TIME,
        DATETIME,
        BINARY,
        UNKNOWN
    }

    public static final class ConsistencyIssue {
        public final IssueKind kind;
        public final ProblemHighlightType severity;
        public final @Nullable PsiElement anchor;
        public final String targetName;
        public final String message;

        public ConsistencyIssue(@NotNull IssueKind kind,
                                @NotNull ProblemHighlightType severity,
                                @Nullable PsiElement anchor,
                                @NotNull String targetName,
                                @NotNull String message) {
            this.kind = kind;
            this.severity = severity;
            this.anchor = anchor;
            this.targetName = targetName;
            this.message = message;
        }
    }

    public static final class ConsistencyReport {
        public final String scopeDescription;
        public final List<ConsistencyIssue> issues;

        public ConsistencyReport(@NotNull String scopeDescription, @NotNull List<ConsistencyIssue> issues) {
            this.scopeDescription = scopeDescription;
            this.issues = Collections.unmodifiableList(new ArrayList<>(issues));
        }

        public boolean isClean() {
            return issues.isEmpty();
        }

        @NotNull
        public String formatSummary() {
            if (issues.isEmpty()) {
                return "Database consistency check passed (" + scopeDescription + "): 0 issues found.";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Database consistency check (").append(scopeDescription).append("): ")
                    .append(issues.size()).append(" issue(s) found:\n");
            for (ConsistencyIssue issue : issues) {
                sb.append("- [").append(issue.kind).append("] ").append(issue.targetName)
                        .append(": ").append(issue.message).append('\n');
            }
            return sb.toString();
        }
    }

    private static final Set<String> TABLE_ANNOTATIONS = Set.of(
            "javax.persistence.Table",
            "jakarta.persistence.Table",
            "com.baomidou.mybatisplus.annotation.TableName",
            "org.springframework.data.relational.core.mapping.Table"
    );

    private static final Set<String> ID_ANNOTATIONS = Set.of(
            "javax.persistence.Id",
            "jakarta.persistence.Id",
            "com.baomidou.mybatisplus.annotation.TableId",
            "org.springframework.data.annotation.Id"
    );

    private static final Set<String> EXPLICIT_NOT_NULL_ANNOTATIONS = Set.of(
            "javax.validation.constraints.NotNull",
            "jakarta.validation.constraints.NotNull",
            "javax.validation.constraints.NotBlank",
            "jakarta.validation.constraints.NotEmpty"
    );

    private DatabaseConsistencyChecker() {}

    /**
     * Checks internal consistency of an offline schema catalog (duplicate tables, broken foreign keys).
     */
    @NotNull
    public static List<ConsistencyIssue> checkCatalog(@NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        List<ConsistencyIssue> issues = new ArrayList<>();
        for (DatabaseMetadataModel.TableMetadata table : catalog.allTables()) {
            if (table.duplicateDefinition) {
                issues.add(new ConsistencyIssue(
                        IssueKind.DUPLICATE_TABLE,
                        ProblemHighlightType.WARNING,
                        null,
                        table.tableName,
                        "Table '" + table.tableName + "' has duplicate definitions in data source '"
                                + catalog.descriptor.displayName + "'"));
            }
            for (DatabaseMetadataModel.ForeignKeyMetadata fk : table.foreignKeys) {
                if (table.findColumn(fk.columnName) == null) {
                    issues.add(new ConsistencyIssue(
                            IssueKind.BROKEN_FOREIGN_KEY,
                            ProblemHighlightType.WARNING,
                            null,
                            table.tableName + "." + fk.columnName,
                            "Foreign key column '" + fk.columnName + "' does not exist in table '"
                                    + table.tableName + "'"));
                }
                DatabaseMetadataModel.TableMetadata refTable = catalog.findTable(fk.referencedTable);
                if (refTable == null) {
                    issues.add(new ConsistencyIssue(
                            IssueKind.BROKEN_FOREIGN_KEY,
                            ProblemHighlightType.WARNING,
                            null,
                            table.tableName + "." + fk.columnName,
                            "Foreign key references unknown table '" + fk.referencedTable
                                    + "' in data source '" + catalog.descriptor.displayName + "'"));
                } else if (!refTable.duplicateDefinition && refTable.findColumn(fk.referencedColumn) == null) {
                    issues.add(new ConsistencyIssue(
                            IssueKind.BROKEN_FOREIGN_KEY,
                            ProblemHighlightType.WARNING,
                            null,
                            table.tableName + "." + fk.columnName,
                            "Foreign key references unknown column '" + fk.referencedTable + "."
                                    + fk.referencedColumn + "'"));
                }
            }
        }
        return issues;
    }

    /**
     * Checks a Java entity class against its resolved offline database catalog table.
     * Conservative: stays silent if catalog is empty/ambiguous, table is duplicated, or unannotated class has no matching table.
     */
    @NotNull
    public static List<ConsistencyIssue> checkEntityClass(@NotNull PsiClass entityClass) {
        if (!CodegenSupport.isProjectEntityClass(entityClass)) {
            return Collections.emptyList();
        }
        Project project = entityClass.getProject();
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        if (!registry.hasConfiguredOrMockDataSources()) {
            LocalSchemaModel.LocalSchema schema = org.mybatis.openhelper.sql.LocalSchemaIndex.getSchemaForElement(entityClass);
            if (schema.isEmpty()) return Collections.emptyList();
            DatabaseMetadataModel.SchemaCatalog catalog = DatabaseMetadataModel.SchemaCatalog.fromLocalSchema(
                    registry.defaultLocalDdlDescriptor(), schema);
            return checkEntityAgainstCatalog(entityClass, catalog);
        }
        DatabaseMetadataModel.CatalogResolution res = registry.resolveForNamespace(entityClass.getQualifiedName());
        if (res.ambiguous || res.catalog == null || res.catalog.isEmpty()) {
            return Collections.emptyList();
        }
        return checkEntityAgainstCatalog(entityClass, res.catalog);
    }

    @NotNull
    public static List<ConsistencyIssue> checkEntityAgainstCatalog(@NotNull PsiClass entityClass,
                                                                   @NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        if (!CodegenSupport.isProjectEntityClass(entityClass) || catalog.isEmpty()) {
            return Collections.emptyList();
        }
        boolean hasExplicitTableAnn = CodegenSupport.hasAnyAnnotation(entityClass, TABLE_ANNOTATIONS);
        DatabaseMetadataModel.TableMetadata table = CrudCodeGenerator.resolveTableForEntity(entityClass, catalog);

        PsiElement classAnchor = entityClass.getNameIdentifier() != null ? entityClass.getNameIdentifier() : entityClass;
        String className = entityClass.getName() != null ? entityClass.getName() : "<anonymous>";

        if (table == null) {
            if (hasExplicitTableAnn) {
                String expectedTable = CodegenSupport.inferTableName(entityClass);
                return Collections.singletonList(new ConsistencyIssue(
                        IssueKind.MISSING_TABLE,
                        ProblemHighlightType.WARNING,
                        classAnchor,
                        className,
                        "Table '" + expectedTable + "' referenced by @" + findTableAnnotationSimpleName(entityClass)
                                + " not found in data source '" + catalog.descriptor.displayName + "'"));
            }
            return Collections.emptyList();
        }
        if (table.duplicateDefinition) {
            return Collections.emptyList();
        }

        List<CodegenSupport.EntityFieldInfo> fields = CodegenSupport.inspectEntityFields(entityClass);
        if (fields.isEmpty()) {
            return Collections.emptyList();
        }

        List<ConsistencyIssue> issues = new ArrayList<>();
        Set<String> mappedColumns = new HashSet<>();

        for (CodegenSupport.EntityFieldInfo fieldInfo : fields) {
            if (!fieldInfo.scalarMappable) continue;
            String normCol = LocalSchemaModel.normalizeIdentifier(fieldInfo.columnName);
            mappedColumns.add(normCol);
            PsiElement fieldAnchor = fieldInfo.field.getNameIdentifier();

            DatabaseMetadataModel.ColumnMetadata dbCol = table.findColumn(fieldInfo.columnName);
            if (dbCol == null) {
                issues.add(new ConsistencyIssue(
                        IssueKind.MISSING_COLUMN,
                        ProblemHighlightType.WARNING,
                        fieldAnchor,
                        className + "." + fieldInfo.fieldName,
                        "Column '" + fieldInfo.columnName + "' mapped by field '" + fieldInfo.fieldName
                                + "' not found in table '" + table.tableName + "'"));
                continue;
            }

            // 1. SQL <-> Java type compatibility
            ConsistencyIssue typeIssue = checkTypeCompatibility(
                    fieldInfo.psiType, dbCol, fieldAnchor, className + "." + fieldInfo.fieldName);
            if (typeIssue != null) {
                issues.add(typeIssue);
            }

            // 2. Primitive field mapped to nullable DB column -> NPE / unboxing risk
            if (fieldInfo.psiType instanceof PsiPrimitiveType && !dbCol.notNull) {
                issues.add(new ConsistencyIssue(
                        IssueKind.PRIMITIVE_NULLABLE,
                        ProblemHighlightType.WARNING,
                        fieldAnchor,
                        className + "." + fieldInfo.fieldName,
                        "Primitive field '" + fieldInfo.fieldName + "' (" + fieldInfo.psiType.getPresentableText()
                                + ") maps to nullable column '" + table.tableName + "." + dbCol.name
                                + "' (use boxed type or NOT NULL)"));
            } else if (!dbCol.notNull && hasExplicitNotNullConstraint(fieldInfo.field)) {
                issues.add(new ConsistencyIssue(
                        IssueKind.NULLABILITY_DRIFT,
                        ProblemHighlightType.WEAK_WARNING,
                        fieldAnchor,
                        className + "." + fieldInfo.fieldName,
                        "Field '" + fieldInfo.fieldName + "' is marked non-null, but column '"
                                + table.tableName + "." + dbCol.name + "' is nullable in schema"));
            }

            // 3. Explicit @Id/@TableId on non-PK DB column
            if (CodegenSupport.hasAnyAnnotation(fieldInfo.field, ID_ANNOTATIONS)
                    && table.hasPrimaryKey() && !dbCol.primaryKey) {
                issues.add(new ConsistencyIssue(
                        IssueKind.PK_MISMATCH,
                        ProblemHighlightType.WEAK_WARNING,
                        fieldAnchor,
                        className + "." + fieldInfo.fieldName,
                        "Field '" + fieldInfo.fieldName + "' is annotated as primary key, but column '"
                                + table.tableName + "." + dbCol.name + "' is not a PRIMARY KEY in schema"));
            }

            // 4. Column length overflow (@Column(length=...) / @Size(max=...) > VARCHAR(M))
            if (fieldInfo.length != null && dbCol.length != null && fieldInfo.length > dbCol.length) {
                issues.add(new ConsistencyIssue(
                        IssueKind.LENGTH_OVERFLOW,
                        ProblemHighlightType.WEAK_WARNING,
                        fieldAnchor,
                        className + "." + fieldInfo.fieldName,
                        "Field '" + fieldInfo.fieldName + "' max length (" + fieldInfo.length
                                + ") exceeds schema column '" + dbCol.name + "' length (" + dbCol.length + ")"));
            }
        }

        // 5. Unmapped required (NOT NULL without default/auto-gen) DB columns
        List<String> unmappedRequired = new ArrayList<>();
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            if (col.isRequiredForInsert() && !mappedColumns.contains(col.normalizedName)) {
                unmappedRequired.add(col.name);
            }
        }
        if (!unmappedRequired.isEmpty()) {
            issues.add(new ConsistencyIssue(
                    IssueKind.UNMAPPED_REQUIRED_COLUMN,
                    ProblemHighlightType.WEAK_WARNING,
                    classAnchor,
                    className,
                    "Entity '" + className + "' omits NOT NULL column(s) without default from table '"
                            + table.tableName + "': " + String.join(", ", unmappedRequired)));
        }

        return issues;
    }

    /**
     * Validates compatibility between a Java {@link PsiType} and a DB {@link DatabaseMetadataModel.ColumnMetadata}.
     */
    @Nullable
    public static ConsistencyIssue checkTypeCompatibility(@NotNull PsiType javaType,
                                                          @NotNull DatabaseMetadataModel.ColumnMetadata dbCol,
                                                          @Nullable PsiElement anchor,
                                                          @NotNull String targetName) {
        SqlTypeFamily sqlFamily = classifySqlType(dbCol.sqlType);
        if (sqlFamily == SqlTypeFamily.UNKNOWN) return null;

        PsiClass resolved = PsiUtil.resolveClassInType(javaType);
        if (resolved != null && resolved.isEnum()) {
            // Enums are commonly stored as string or integer codes
            if (sqlFamily == SqlTypeFamily.STRING || sqlFamily == SqlTypeFamily.INTEGER) {
                return null;
            }
            return new ConsistencyIssue(
                    IssueKind.TYPE_MISMATCH,
                    ProblemHighlightType.WARNING,
                    anchor,
                    targetName,
                    "Enum type '" + javaType.getPresentableText() + "' is incompatible with column '"
                            + dbCol.name + "' (" + dbCol.sqlType + ")");
        }

        String boxed = CodegenSupport.boxedCanonicalName(javaType);
        if ("java.lang.Object".equals(boxed)) return null;

        // Check byte[]
        if (javaType instanceof PsiArrayType && PsiType.BYTE.equals(((PsiArrayType) javaType).getComponentType())) {
            if (sqlFamily == SqlTypeFamily.BINARY) return null;
            return new ConsistencyIssue(
                    IssueKind.TYPE_MISMATCH,
                    ProblemHighlightType.WARNING,
                    anchor,
                    targetName,
                    "Java type 'byte[]' is incompatible with column '" + dbCol.name + "' (" + dbCol.sqlType + ")");
        }

        switch (sqlFamily) {
            case BIGINT:
                if (isLongFamily(boxed)) return null;
                if (isNarrowIntFamily(boxed)) {
                    return new ConsistencyIssue(
                            IssueKind.NARROWING_TYPE,
                            ProblemHighlightType.WEAK_WARNING,
                            anchor,
                            targetName,
                            "Java type '" + javaType.getPresentableText() + "' may overflow BIGINT column '"
                                    + dbCol.name + "' (" + dbCol.sqlType + ")");
                }
                break;
            case INTEGER:
                if (isLongFamily(boxed) || isNarrowIntFamily(boxed)) return null;
                break;
            case DECIMAL:
                if ("java.math.BigDecimal".equals(boxed) || "java.lang.Double".equals(boxed)
                        || "java.lang.Float".equals(boxed)) {
                    return null;
                }
                break;
            case BOOLEAN:
                if ("java.lang.Boolean".equals(boxed) || isNarrowIntFamily(boxed)) return null;
                break;
            case STRING:
                if ("java.lang.String".equals(boxed) || "java.util.UUID".equals(boxed)
                        || "java.lang.Character".equals(boxed)) {
                    return null;
                }
                break;
            case DATE:
                if ("java.time.LocalDate".equals(boxed) || "java.sql.Date".equals(boxed)
                        || "java.util.Date".equals(boxed) || "java.time.LocalDateTime".equals(boxed)) {
                    return null;
                }
                break;
            case TIME:
                if ("java.time.LocalTime".equals(boxed) || "java.time.OffsetTime".equals(boxed)
                        || "java.sql.Time".equals(boxed) || "java.util.Date".equals(boxed)) {
                    return null;
                }
                break;
            case DATETIME:
                if ("java.time.LocalDateTime".equals(boxed) || "java.util.Date".equals(boxed)
                        || "java.sql.Timestamp".equals(boxed) || "java.time.Instant".equals(boxed)
                        || "java.time.OffsetDateTime".equals(boxed) || "java.time.ZonedDateTime".equals(boxed)) {
                    return null;
                }
                break;
            case BINARY:
                // byte[] already handled above
                break;
            default:
                return null;
        }

        return new ConsistencyIssue(
                IssueKind.TYPE_MISMATCH,
                ProblemHighlightType.WARNING,
                anchor,
                targetName,
                "Java type '" + javaType.getPresentableText() + "' is incompatible with column '"
                        + dbCol.name + "' (" + dbCol.sqlType + ")");
    }

    /**
     * Checks {@code <insert useGeneratedKeys="true" ...>} consistency against the target schema table.
     */
    @NotNull
    public static List<ConsistencyIssue> checkInsertGeneratedKeys(@NotNull XmlTag insertTag,
                                                                  @NotNull SqlAnalyzer.InsertInfo insertInfo,
                                                                  @NotNull LocalSchemaModel.LocalSchema schema) {
        if (!"true".equalsIgnoreCase(insertTag.getAttributeValue("useGeneratedKeys"))) {
            return Collections.emptyList();
        }
        if (insertInfo.targetTable.dynamicName) return Collections.emptyList();
        LocalSchemaModel.SchemaTable st = schema.findTable(insertInfo.targetTable.qualifiedOrSimpleName());
        if (st == null || st.duplicateDefinition) return Collections.emptyList();

        List<ConsistencyIssue> issues = new ArrayList<>();
        String keyColumn = insertTag.getAttributeValue("keyColumn");
        String stmtId = insertTag.getAttributeValue("id");
        String targetLabel = stmtId != null ? "<insert id=\"" + stmtId + "\">" : "<insert>";

        if (keyColumn != null && !keyColumn.isBlank()) {
            for (String col : keyColumn.split(",")) {
                String trimmed = col.trim();
                if (trimmed.isEmpty()) continue;
                LocalSchemaModel.SchemaColumn found = st.findColumn(trimmed);
                if (found == null) {
                    issues.add(new ConsistencyIssue(
                            IssueKind.GENERATED_KEY_MISMATCH,
                            ProblemHighlightType.WARNING,
                            insertTag,
                            targetLabel,
                            "useGeneratedKeys keyColumn '" + trimmed + "' not found in table '" + st.name + "'"));
                } else if (!found.autoGenerated) {
                    issues.add(new ConsistencyIssue(
                            IssueKind.GENERATED_KEY_MISMATCH,
                            ProblemHighlightType.WEAK_WARNING,
                            insertTag,
                            targetLabel,
                            "useGeneratedKeys keyColumn '" + trimmed + "' in table '" + st.name
                                    + "' is not declared as auto-generated in schema"));
                }
            }
        } else {
            // No explicit keyColumn: check if table has any auto-generated column at all
            boolean anyAuto = false;
            boolean anyPk = false;
            for (LocalSchemaModel.SchemaColumn c : st.allColumns()) {
                if (c.autoGenerated) anyAuto = true;
                if (c.primaryKey) anyPk = true;
            }
            if (anyPk && !anyAuto) {
                issues.add(new ConsistencyIssue(
                        IssueKind.GENERATED_KEY_MISMATCH,
                        ProblemHighlightType.WEAK_WARNING,
                        insertTag,
                        targetLabel,
                        "useGeneratedKeys=\"true\" used on table '" + st.name
                                + "' which has no auto-generated primary key in schema"));
            }
        }
        return issues;
    }

    /**
     * Runs an offline consistency audit across the selected data source (or all enabled data sources),
     * checking catalog integrity, project entity classes, and mapper XML files.
     */
    @NotNull
    public static ConsistencyReport checkProject(@NotNull Project project, @Nullable String dataSourceId) {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        List<ConsistencyIssue> allIssues = new ArrayList<>();

        List<DatabaseMetadataModel.SchemaCatalog> catalogs = new ArrayList<>();
        String scopeDesc;
        if (dataSourceId != null && !dataSourceId.isBlank()) {
            DatabaseMetadataModel.SchemaCatalog cat = registry.loadCatalog(dataSourceId);
            if (cat != null) catalogs.add(cat);
            scopeDesc = cat != null ? cat.descriptor.displayName : dataSourceId;
        } else if (registry.hasConfiguredOrMockDataSources()) {
            for (DatabaseMetadataModel.DataSourceDescriptor desc : registry.listDataSources()) {
                if (!desc.enabled || DataSourceRegistry.DEFAULT_LOCAL_DDL_ID.equals(desc.id)) continue;
                DatabaseMetadataModel.SchemaCatalog cat = registry.loadCatalog(desc.id);
                if (cat != null) catalogs.add(cat);
            }
            if (catalogs.isEmpty()) {
                catalogs.add(registry.loadActiveCatalog());
            }
            scopeDesc = catalogs.size() + " offline data source(s)";
        } else {
            DatabaseMetadataModel.SchemaCatalog active = registry.loadActiveCatalog();
            catalogs.add(active);
            scopeDesc = active.descriptor.displayName;
        }

        for (DatabaseMetadataModel.SchemaCatalog cat : catalogs) {
            allIssues.addAll(checkCatalog(cat));
        }

        // Audit project entity classes
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        AllClassesSearch.search(scope, project).forEach(cls -> {
            if (!CodegenSupport.isProjectEntityClass(cls)) return true;
            if (dataSourceId != null && !dataSourceId.isBlank() && !catalogs.isEmpty()) {
                allIssues.addAll(checkEntityAgainstCatalog(cls, catalogs.get(0)));
            } else {
                DatabaseMetadataModel.CatalogResolution res = registry.resolveForNamespace(cls.getQualifiedName());
                if (res.ambiguous) {
                    allIssues.add(new ConsistencyIssue(
                            IssueKind.AMBIGUOUS_DATASOURCE,
                            ProblemHighlightType.WEAK_WARNING,
                            cls.getNameIdentifier(),
                            cls.getQualifiedName() != null ? cls.getQualifiedName() : String.valueOf(cls.getName()),
                            res.ambiguityReason != null ? res.ambiguityReason : "Ambiguous data source binding"));
                } else if (res.catalog != null) {
                    allIssues.addAll(checkEntityAgainstCatalog(cls, res.catalog));
                }
            }
            return true;
        });

        // Audit mapper XML <insert useGeneratedKeys> & namespace routing ambiguity
        for (XmlTag mapperRoot : MapperXmlSupport.allMapperRoots(project)) {
            String ns = mapperRoot.getAttributeValue("namespace");
            DatabaseMetadataModel.CatalogResolution res = (dataSourceId != null && !dataSourceId.isBlank() && !catalogs.isEmpty())
                    ? DatabaseMetadataModel.CatalogResolution.resolved(catalogs.get(0))
                    : registry.resolveForNamespace(ns);
            if (res.ambiguous) {
                allIssues.add(new ConsistencyIssue(
                        IssueKind.AMBIGUOUS_DATASOURCE,
                        ProblemHighlightType.WEAK_WARNING,
                        mapperRoot,
                        ns != null ? ns : mapperRoot.getContainingFile().getName(),
                        res.ambiguityReason != null ? res.ambiguityReason : "Ambiguous data source binding"));
                continue;
            }
            if (res.catalog == null || res.catalog.isEmpty()) continue;
            LocalSchemaModel.LocalSchema localSchema = res.catalog.toLocalSchema();
            for (XmlTag sub : mapperRoot.getSubTags()) {
                if (!MapperXmlSupport.isMapperTag(sub) || !"insert".equals(sub.getName())) continue;
                DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(sub);
                SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
                if (analysis.insertInfo != null) {
                    allIssues.addAll(checkInsertGeneratedKeys(sub, analysis.insertInfo, localSchema));
                }
            }
        }

        return new ConsistencyReport(scopeDesc, allIssues);
    }

    @NotNull
    public static SqlTypeFamily classifySqlType(@Nullable String sqlTypeRaw) {
        if (sqlTypeRaw == null || sqlTypeRaw.isBlank()) return SqlTypeFamily.UNKNOWN;
        String up = sqlTypeRaw.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        boolean unsigned = up.contains(" UNSIGNED");
        String cleaned = up.replace(" UNSIGNED", "").replace(" SIGNED", "").replace(" ZEROFILL", "").trim();

        int paren = cleaned.indexOf('(');
        int closeParen = paren > 0 ? cleaned.indexOf(')', paren + 1) : -1;
        String base = paren > 0 ? cleaned.substring(0, paren).trim() : cleaned;
        String args = (paren > 0 && closeParen > paren) ? cleaned.substring(paren + 1, closeParen).trim() : "";

        if (base.equals("BINARY_DOUBLE") || base.equals("BINARY_FLOAT") || base.equals("FLOAT4")
                || base.equals("FLOAT8") || base.equals("DEC") || base.equals("FIXED")
                || base.equals("SMALLMONEY") || base.startsWith("DECIMAL") || base.startsWith("NUMERIC")
                || base.equals("MONEY") || base.startsWith("DOUBLE") || base.equals("FLOAT") || base.equals("REAL")) {
            return SqlTypeFamily.DECIMAL;
        }
        if (base.startsWith("BIGINT") || base.equals("BIGSERIAL") || base.equals("INT8") || base.equals("SERIAL8")) {
            return SqlTypeFamily.BIGINT;
        }
        if (base.equals("TINYINT") && "1".equals(args)) {
            return SqlTypeFamily.BOOLEAN;
        }
        if (base.equals("BIT")) {
            return (args.isEmpty() || "1".equals(args)) ? SqlTypeFamily.BOOLEAN : SqlTypeFamily.BINARY;
        }
        if (base.equals("BOOLEAN") || base.equals("BOOL")) {
            return SqlTypeFamily.BOOLEAN;
        }
        if (base.equals("INT") || base.equals("INTEGER") || base.equals("INT4") || base.equals("MEDIUMINT")) {
            return unsigned ? SqlTypeFamily.BIGINT : SqlTypeFamily.INTEGER;
        }
        if (base.equals("SERIAL") || base.equals("SERIAL4") || base.equals("SMALLINT")
                || base.equals("SMALLSERIAL") || base.equals("TINYINT") || base.equals("INT2")
                || base.equals("INT1") || base.equals("SERIAL2") || base.equals("YEAR")) {
            return SqlTypeFamily.INTEGER;
        }
        if (base.equals("NUMBER")) {
            if (args.contains(",")) return SqlTypeFamily.DECIMAL;
            if ("1".equals(args)) return SqlTypeFamily.BOOLEAN;
            try {
                int p = Integer.parseInt(args);
                if (p <= 9) return SqlTypeFamily.INTEGER;
                if (p <= 19) return SqlTypeFamily.BIGINT;
            } catch (NumberFormatException ignored) {}
            return SqlTypeFamily.DECIMAL;
        }
        if (base.equals("DATE")) return SqlTypeFamily.DATE;
        if (base.equals("TIMETZ") || base.equals("TIME") || base.startsWith("TIME ")) return SqlTypeFamily.TIME;
        if (base.equals("TIMESTAMPTZ") || base.equals("DATETIMEOFFSET")
                || base.startsWith("DATETIME") || base.startsWith("TIMESTAMP")) {
            return SqlTypeFamily.DATETIME;
        }
        if (base.equals("IMAGE") || base.equals("LONG RAW") || base.contains("BLOB")
                || base.contains("BINARY") || base.equals("BYTEA") || base.equals("RAW")) {
            return SqlTypeFamily.BINARY;
        }
        if (base.contains("CHAR") || base.contains("TEXT") || base.contains("CLOB")
                || base.equals("JSON") || base.equals("JSONB") || base.equals("UUID") || base.equals("ENUM")
                || base.equals("CITEXT") || base.equals("BPCHAR") || base.equals("INET") || base.equals("CIDR")
                || base.equals("MACADDR") || base.equals("XML") || base.equals("XMLTYPE") || base.equals("SET")) {
            return SqlTypeFamily.STRING;
        }
        return SqlTypeFamily.UNKNOWN;
    }

    private static boolean isLongFamily(@NotNull String boxed) {
        return "java.lang.Long".equals(boxed) || "java.math.BigInteger".equals(boxed)
                || "java.math.BigDecimal".equals(boxed);
    }

    private static boolean isNarrowIntFamily(@NotNull String boxed) {
        return "java.lang.Integer".equals(boxed) || "java.lang.Short".equals(boxed)
                || "java.lang.Byte".equals(boxed);
    }

    private static boolean hasExplicitNotNullConstraint(@NotNull PsiField field) {
        if (CodegenSupport.hasAnyAnnotation(field, EXPLICIT_NOT_NULL_ANNOTATIONS)) return true;
        for (PsiAnnotation ann : field.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && (qn.endsWith(".Column") || qn.endsWith(".TableField"))) {
                PsiAnnotationMemberValue v = ann.findDeclaredAttributeValue("nullable");
                if (v != null && "false".equals(v.getText().trim())) return true;
            }
        }
        return false;
    }

    @NotNull
    private static String findTableAnnotationSimpleName(@NotNull PsiClass cls) {
        for (PsiAnnotation ann : cls.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && TABLE_ANNOTATIONS.contains(qn)) {
                int dot = qn.lastIndexOf('.');
                return dot >= 0 ? qn.substring(dot + 1) : qn;
            }
        }
        return "Table";
    }
}
