package org.mybatis.openhelper.db;

import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.jps.model.java.JavaResourceRootType;
import org.jetbrains.jps.model.java.JavaSourceRootType;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;

import java.util.*;

/**
 * Generates MyBatis CRUD artifacts (Java Entity, Mapper interface, Mapper XML) from offline
 * {@link DatabaseMetadataModel.TableMetadata} and delegates to {@link IncrementalCrudMerger}
 * when target artifacts already exist. Always returns an immutable {@link GenerationPlan} for diff preview.
 */
public final class CrudCodeGenerator {
    public static final String PLAN_TITLE_GENERATE = "Generate MyBatis CRUD from Schema";
    public static final String PLAN_TITLE_MERGE = "Incremental Merge MyBatis CRUD with Schema";
    public static final String BASE_RESULT_MAP_ID = "BaseResultMap";
    public static final String BASE_COLUMN_LIST_ID = "Base_Column_List";

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null"
    );

    private static final Set<String> SQL_RESERVED_IDENTIFIERS = Set.of(
            "order", "group", "select", "from", "where", "table", "index", "desc", "asc", "key",
            "values", "default", "check", "primary", "foreign", "union", "intersect", "except",
            "join", "limit", "offset", "set", "update", "delete", "insert", "create", "drop",
            "alter", "grant", "distinct", "having", "into", "case", "when", "then", "else",
            "end", "between", "exists", "like", "not", "and", "or", "null", "true", "false"
    );

    public static final class ResolvedTargets {
        public final String entitySimpleName;
        public final String entityFqn;
        public final String mapperSimpleName;
        public final String mapperFqn;
        public final String xmlFileName;
        public final PsiDirectory javaSourceRoot;
        public final PsiDirectory xmlResourceRoot;
        public final List<String> entitySubDirs;
        public final List<String> mapperSubDirs;
        public final List<String> xmlSubDirs;
        public final @Nullable PsiJavaFile existingEntityFile;
        public final @Nullable PsiJavaFile existingMapperFile;
        public final @Nullable XmlFile existingXmlFile;

        ResolvedTargets(String entitySimpleName, String entityFqn,
                        String mapperSimpleName, String mapperFqn, String xmlFileName,
                        PsiDirectory javaSourceRoot, PsiDirectory xmlResourceRoot,
                        List<String> entitySubDirs, List<String> mapperSubDirs, List<String> xmlSubDirs,
                        @Nullable PsiJavaFile existingEntityFile,
                        @Nullable PsiJavaFile existingMapperFile,
                        @Nullable XmlFile existingXmlFile) {
            this.entitySimpleName = entitySimpleName;
            this.entityFqn = entityFqn;
            this.mapperSimpleName = mapperSimpleName;
            this.mapperFqn = mapperFqn;
            this.xmlFileName = xmlFileName;
            this.javaSourceRoot = javaSourceRoot;
            this.xmlResourceRoot = xmlResourceRoot;
            this.entitySubDirs = entitySubDirs;
            this.mapperSubDirs = mapperSubDirs;
            this.xmlSubDirs = xmlSubDirs;
            this.existingEntityFile = existingEntityFile;
            this.existingMapperFile = existingMapperFile;
            this.existingXmlFile = existingXmlFile;
        }
    }

    private CrudCodeGenerator() {}

    /**
     * Plans CRUD generation or incremental safe merge for a single table from the given catalog.
     */
    @NotNull
    public static GenerationPlan planCrudForTable(@NotNull Project project,
                                                  @NotNull DatabaseMetadataModel.SchemaCatalog catalog,
                                                  @NotNull String tableName,
                                                  @NotNull CrudGenerationConfig config) {
        return planCrudForTables(project, catalog, Collections.singletonList(tableName), config);
    }

    /**
     * Plans batch CRUD generation or incremental safe merge for one or more tables in a single atomic plan.
     */
    @NotNull
    public static GenerationPlan planCrudForTables(@NotNull Project project,
                                                   @NotNull DatabaseMetadataModel.SchemaCatalog catalog,
                                                   @NotNull List<String> tableNames,
                                                   @NotNull CrudGenerationConfig config) {
        if (tableNames.isEmpty()) {
            return GenerationPlan.refused(PLAN_TITLE_GENERATE, "No tables selected for CRUD generation");
        }
        if (tableNames.size() > 1 && (config.entityNameOverride != null || config.mapperNameOverride != null)) {
            return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                    "Name overrides cannot be used when generating CRUD for multiple tables");
        }
        String cfgError = validateConfig(config);
        if (cfgError != null) {
            return GenerationPlan.refused(PLAN_TITLE_GENERATE, cfgError);
        }

        List<GenerationPlan.FileChange> allChanges = new ArrayList<>();
        List<String> allWarnings = new ArrayList<>();
        Set<String> plannedPaths = new HashSet<>();
        Set<String> claimedEntityFqns = new HashSet<>();
        Set<String> claimedMapperFqns = new HashSet<>();
        Set<String> claimedXmlKeys = new HashSet<>();
        boolean anyMerge = false;
        boolean anyCreate = false;

        for (String rawName : tableNames) {
            DatabaseMetadataModel.TableMetadata table = catalog.findTable(rawName);
            if (table == null) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Table '" + rawName + "' not found in data source '" + catalog.descriptor.displayName + "'");
            }
            if (table.duplicateDefinition) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Table '" + table.tableName + "' has duplicate definitions in data source '"
                                + catalog.descriptor.displayName + "'; resolve ambiguity before generating CRUD");
            }
            if (table.hasDuplicateColumns) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Table '" + table.tableName + "' has duplicate column definitions in data source '"
                                + catalog.descriptor.displayName + "'; resolve ambiguity before generating CRUD");
            }
            if (table.columns.isEmpty()) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Table '" + table.tableName + "' has no columns");
            }

            TargetResolution targetRes = resolveTargetsSafe(project, table, config);
            if (targetRes.error != null || targetRes.targets == null) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        targetRes.error != null ? targetRes.error
                                : "Could not resolve a writable Java source root for table '" + table.tableName + "'");
            }
            ResolvedTargets targets = targetRes.targets;

            Map<String, String> propOverrides = collectCustomPropertyOverrides(
                    targets.existingEntityFile, targets.entityFqn, targets.existingXmlFile, table);
            String propCollision = detectPropertyCollisions(table, propOverrides);
            if (propCollision != null) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE, propCollision);
            }

            if (!claimedEntityFqns.add(targets.entityFqn)) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Multiple tables map to the same entity class '" + targets.entityFqn + "'");
            }
            if (!claimedMapperFqns.add(targets.mapperFqn)) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Multiple tables map to the same mapper interface '" + targets.mapperFqn + "'");
            }
            String xmlKey = targets.xmlResourceRoot.getVirtualFile().getPath() + "/"
                    + String.join("/", targets.xmlSubDirs) + "/" + targets.xmlFileName;
            if (!claimedXmlKeys.add(xmlKey)) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Multiple tables map to the same mapper XML '" + targets.xmlFileName + "'");
            }

            if (hasUncommittedDocument(project, targets.existingEntityFile)
                    || hasUncommittedDocument(project, targets.existingMapperFile)
                    || hasUncommittedDocument(project, targets.existingXmlFile)) {
                return GenerationPlan.refused(PLAN_TITLE_MERGE,
                        "Existing target CRUD file for table '" + table.tableName
                                + "' has uncommitted editor changes; commit before generating or merging");
            }

            if (!config.allowIncrementalMerge
                    && (targets.existingEntityFile != null || targets.existingMapperFile != null || targets.existingXmlFile != null)) {
                return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                        "Target CRUD file(s) already exist for table '" + table.tableName
                                + "' and incremental merge is disabled");
            }

            List<String> tableWarnings = new ArrayList<>();
            if (!table.hasPrimaryKey()) {
                tableWarnings.add("Table '" + table.tableName
                        + "' has no primary key; skipping by-PK select/update/delete statements.");
            } else if (table.nonPrimaryKeyColumns().isEmpty()) {
                tableWarnings.add("Table '" + table.tableName
                        + "' has only primary key columns; skipping updateByPrimaryKey statements.");
            }

            boolean useParamAnn = CodegenSupport.hasParamAnnotationOnClasspath(project);
            boolean useMapperAnn = config.generateMapperAnnotation && hasClassOnClasspath(project, "org.apache.ibatis.annotations.Mapper");
            boolean useJpaAnn = config.generateJpaAnnotations && hasClassOnClasspath(project, "javax.persistence.Table");
            MyBatisSettingsState.PaginationDialect dialect = config.dialect != null
                    ? config.dialect : catalog.descriptor.dialect;

            // 1. Entity
            if (targets.existingEntityFile != null) {
                anyMerge = true;
                IncrementalCrudMerger.MergeStep entityStep = IncrementalCrudMerger.mergeEntityJava(
                        targets.existingEntityFile, targets.entityFqn, table, useJpaAnn);
                if (entityStep.refusalReason != null) {
                    return GenerationPlan.refused(PLAN_TITLE_MERGE, entityStep.refusalReason);
                }
                tableWarnings.addAll(entityStep.warnings);
                if (entityStep.change != null) {
                    if (!plannedPaths.add(entityStep.change.displayPath)) {
                        return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                                "Duplicate target path in batch generation: " + entityStep.change.displayPath);
                    }
                    allChanges.add(entityStep.change);
                }
            } else {
                anyCreate = true;
                String entitySrc = renderEntityClass(config.entityPackage, targets.entitySimpleName, table, useJpaAnn);
                GenerationPlan.FileChange fc = GenerationPlan.FileChange.createFile(
                        targets.javaSourceRoot, targets.entitySubDirs, targets.entitySimpleName + ".java",
                        entitySrc, "Create entity " + targets.entitySimpleName + " for table " + table.tableName);
                if (!plannedPaths.add(fc.displayPath)) {
                    return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                            "Duplicate target path in batch generation: " + fc.displayPath);
                }
                allChanges.add(fc);
            }

            // 2. Mapper interface
            if (targets.existingMapperFile != null) {
                anyMerge = true;
                IncrementalCrudMerger.MergeStep mapperStep = IncrementalCrudMerger.mergeMapperJava(
                        targets.existingMapperFile, targets.mapperFqn, targets.entityFqn,
                        targets.entitySimpleName, table, useParamAnn, propOverrides);
                if (mapperStep.refusalReason != null) {
                    return GenerationPlan.refused(PLAN_TITLE_MERGE, mapperStep.refusalReason);
                }
                tableWarnings.addAll(mapperStep.warnings);
                if (mapperStep.change != null) {
                    if (!plannedPaths.add(mapperStep.change.displayPath)) {
                        return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                                "Duplicate target path in batch generation: " + mapperStep.change.displayPath);
                    }
                    allChanges.add(mapperStep.change);
                }
            } else {
                anyCreate = true;
                String mapperSrc = renderMapperInterface(
                        config.mapperPackage, targets.mapperSimpleName,
                        targets.entityFqn, targets.entitySimpleName,
                        table, useMapperAnn, useParamAnn, propOverrides);
                GenerationPlan.FileChange fc = GenerationPlan.FileChange.createFile(
                        targets.javaSourceRoot, targets.mapperSubDirs, targets.mapperSimpleName + ".java",
                        mapperSrc, "Create mapper " + targets.mapperSimpleName + " for table " + table.tableName);
                if (!plannedPaths.add(fc.displayPath)) {
                    return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                            "Duplicate target path in batch generation: " + fc.displayPath);
                }
                allChanges.add(fc);
            }

            // 3. Mapper XML
            if (targets.existingXmlFile != null) {
                anyMerge = true;
                IncrementalCrudMerger.MergeStep xmlStep = IncrementalCrudMerger.mergeMapperXml(
                        targets.existingXmlFile, targets.mapperFqn, targets.entityFqn,
                        table, dialect, useParamAnn, propOverrides);
                if (xmlStep.refusalReason != null) {
                    return GenerationPlan.refused(PLAN_TITLE_MERGE, xmlStep.refusalReason);
                }
                tableWarnings.addAll(xmlStep.warnings);
                if (xmlStep.change != null) {
                    if (!plannedPaths.add(xmlStep.change.displayPath)) {
                        return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                                "Duplicate target path in batch generation: " + xmlStep.change.displayPath);
                    }
                    allChanges.add(xmlStep.change);
                }
            } else {
                anyCreate = true;
                String xmlSrc = renderMapperXml(targets.mapperFqn, targets.entityFqn, table, dialect, useParamAnn, propOverrides);
                GenerationPlan.FileChange fc = GenerationPlan.FileChange.createFile(
                        targets.xmlResourceRoot, targets.xmlSubDirs, targets.xmlFileName,
                        xmlSrc, "Create mapper XML " + targets.xmlFileName + " for table " + table.tableName);
                if (!plannedPaths.add(fc.displayPath)) {
                    return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                            "Duplicate target path in batch generation: " + fc.displayPath);
                }
                allChanges.add(fc);
            }

            allWarnings.addAll(tableWarnings);
        }

        String title = anyMerge && !anyCreate ? PLAN_TITLE_MERGE : PLAN_TITLE_GENERATE;
        if (allChanges.isEmpty()) {
            return GenerationPlan.refused(title,
                    "Already up to date with schema for table(s): " + String.join(", ", tableNames));
        }

        String summary = (anyMerge ? "Merge/generate" : "Generate")
                + " MyBatis CRUD from '" + catalog.descriptor.displayName
                + "' for table(s): " + String.join(", ", tableNames);
        return GenerationPlan.ready(title, summary, allChanges, allWarnings);
    }

    /**
     * Plans an incremental CRUD merge starting from an existing entity class, resolving its offline data source
     * and table automatically.
     */
    @NotNull
    public static GenerationPlan planMergeForExistingEntity(@NotNull PsiClass entityClass) {
        Project project = entityClass.getProject();
        if (!CodegenSupport.isProjectEntityClass(entityClass)) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "Selected class is not a concrete project entity");
        }
        String fqn = entityClass.getQualifiedName();
        DatabaseMetadataModel.CatalogResolution res = DataSourceRegistry.getInstance(project).resolveForNamespace(fqn);
        if (res.ambiguous) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE,
                    res.ambiguityReason != null ? res.ambiguityReason : "Ambiguous data source binding");
        }
        if (res.catalog == null || res.catalog.isEmpty()) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "No offline schema metadata available");
        }

        DatabaseMetadataModel.TableMetadata table = resolveTableForEntity(entityClass, res.catalog);
        if (table == null) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE,
                    "No unique table found in '" + res.catalog.descriptor.displayName
                            + "' matching entity " + entityClass.getName());
        }

        PsiFile file = entityClass.getContainingFile();
        String entityPkg = file instanceof PsiJavaFile ? ((PsiJavaFile) file).getPackageName() : "";
        PsiClass existingMapper = findUniqueMapperForEntity(project, entityClass);
        String mapperPkg = existingMapper != null && existingMapper.getContainingFile() instanceof PsiJavaFile
                ? ((PsiJavaFile) existingMapper.getContainingFile()).getPackageName()
                : inferMapperPackage(entityPkg);
        String mapperName = existingMapper != null ? existingMapper.getName() : entityClass.getName() + "Mapper";

        PsiDirectory srcRoot = resolveJavaSourceRoot(project, entityClass);
        PsiDirectory resRoot = resolveXmlResourceRoot(project, existingMapper != null ? existingMapper : entityClass, srcRoot);
        CrudGenerationConfig cfg = CrudGenerationConfig.builder(entityPkg, mapperPkg)
                .entityNameOverride(entityClass.getName())
                .mapperNameOverride(mapperName)
                .javaSourceRoot(srcRoot)
                .xmlResourceRoot(resRoot)
                .allowIncrementalMerge(true)
                .build();
        return planCrudForTable(project, res.catalog, table.tableName, cfg);
    }

    /**
     * Plans an incremental CRUD merge starting from an existing mapper interface.
     */
    @NotNull
    public static GenerationPlan planMergeForExistingMapper(@NotNull PsiClass mapperInterface) {
        Project project = mapperInterface.getProject();
        if (!MapperXmlSupport.isMappableInterface(mapperInterface)) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "Selected interface is not a valid MyBatis mapper");
        }
        String mapperFqn = mapperInterface.getQualifiedName();
        DatabaseMetadataModel.CatalogResolution res = DataSourceRegistry.getInstance(project).resolveForNamespace(mapperFqn);
        if (res.ambiguous) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE,
                    res.ambiguityReason != null ? res.ambiguityReason : "Ambiguous data source binding");
        }
        if (res.catalog == null || res.catalog.isEmpty()) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "No offline schema metadata available");
        }

        PsiClass entity = CodegenSupport.resolveTargetEntityForMapper(mapperInterface);
        DatabaseMetadataModel.TableMetadata table = entity != null
                ? resolveTableForEntity(entity, res.catalog)
                : inferTableFromMapperName(mapperInterface.getName(), res.catalog);
        if (table == null) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE,
                    "Cannot uniquely match a schema table for mapper " + mapperInterface.getName());
        }

        String mapperPkg = mapperInterface.getContainingFile() instanceof PsiJavaFile
                ? ((PsiJavaFile) mapperInterface.getContainingFile()).getPackageName() : "";
        String entityPkg = entity != null && entity.getContainingFile() instanceof PsiJavaFile
                ? ((PsiJavaFile) entity.getContainingFile()).getPackageName()
                : inferEntityPackage(mapperPkg);
        String entityName = entity != null ? entity.getName() : deriveEntityName(table.tableName, null);

        PsiDirectory srcRoot = resolveJavaSourceRoot(project, mapperInterface);
        PsiDirectory resRoot = resolveXmlResourceRoot(project, mapperInterface, srcRoot);
        CrudGenerationConfig cfg = CrudGenerationConfig.builder(entityPkg, mapperPkg)
                .entityNameOverride(entityName)
                .mapperNameOverride(mapperInterface.getName())
                .javaSourceRoot(srcRoot)
                .xmlResourceRoot(resRoot)
                .allowIncrementalMerge(true)
                .build();
        return planCrudForTable(project, res.catalog, table.tableName, cfg);
    }

    /**
     * Plans an incremental CRUD merge starting from an existing mapper XML file.
     */
    @NotNull
    public static GenerationPlan planMergeForExistingXml(@NotNull XmlFile mapperXml) {
        XmlTag root = mapperXml.getRootTag();
        if (!IncrementalCrudMerger.isMyBatisMapperTag(root)) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "File is not a valid MyBatis mapper XML");
        }
        String ns = root.getAttributeValue("namespace");
        if (ns == null || ns.isBlank()) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE, "Mapper XML is missing a namespace attribute");
        }
        PsiClass mapper = MapperXmlSupport.resolveUniqueClass(mapperXml.getProject(), ns.trim(), false);
        if (mapper == null || !mapper.isInterface()) {
            return GenerationPlan.refused(PLAN_TITLE_MERGE,
                    "Cannot resolve unique Java mapper interface for namespace '" + ns + "'");
        }
        return planMergeForExistingMapper(mapper);
    }

    /**
     * Extracts the table name defined at or surrounding {@code offset} in a {@code .sql}/{@code .ddl} file.
     */
    @Nullable
    public static String findDdlTableNameAtOffset(@NotNull PsiFile ddlFile, int offset) {
        VirtualFile vf = ddlFile.getVirtualFile();
        if (vf == null) return null;
        String text = ddlFile.getText();
        LocalSchemaModel.LocalSchema parsed = LocalSchemaModel.parseSingleDdl(vf, text);
        if (parsed.isEmpty()) return null;

        List<LocalSchemaModel.SchemaTable> tables = new ArrayList<>(parsed.allTables());
        tables.sort(Comparator.comparingInt(t -> t.location != null ? t.location.range.getStartOffset() : Integer.MAX_VALUE));
        String upper = text.toUpperCase(Locale.ROOT);
        int prevEnd = 0;
        for (int i = 0; i < tables.size(); i++) {
            LocalSchemaModel.SchemaTable t = tables.get(i);
            if (t.location == null) continue;
            int nameStart = t.location.range.getStartOffset();
            int nameEnd = t.location.range.getEndOffset();
            int stmtStart = upper.lastIndexOf("CREATE", nameStart);
            if (stmtStart < prevEnd) stmtStart = nameStart;
            int nextLimit = text.length();
            if (i + 1 < tables.size() && tables.get(i + 1).location != null) {
                int nextName = tables.get(i + 1).location.range.getStartOffset();
                int nextCreate = upper.lastIndexOf("CREATE", nextName);
                if (nextCreate > nameEnd) nextLimit = nextCreate;
            }
            int stmtEnd = findDdlStatementEnd(text, nameEnd, nextLimit);
            prevEnd = stmtEnd;
            if (offset >= stmtStart && offset <= stmtEnd) {
                return t.name;
            }
        }
        return tables.size() == 1 ? tables.get(0).name : null;
    }

    private static int findDdlStatementEnd(@NotNull String text, int from, int limit) {
        int end = Math.min(limit, text.length());
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inBacktick = false;
        for (int i = Math.max(0, from); i < end; i++) {
            char c = text.charAt(i);
            if (inSingle) {
                if (c == '\'' && i + 1 < end && text.charAt(i + 1) == '\'') { i++; continue; }
                if (c == '\'') inSingle = false;
                continue;
            }
            if (inDouble) {
                if (c == '"') inDouble = false;
                continue;
            }
            if (inBacktick) {
                if (c == '`') inBacktick = false;
                continue;
            }
            if (c == '\'') inSingle = true;
            else if (c == '"') inDouble = true;
            else if (c == '`') inBacktick = true;
            else if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            else if (c == ';' && depth == 0) return i + 1;
        }
        return end;
    }

    /**
     * Plans CRUD generation or incremental merge from a {@code .sql}/{@code .ddl} file at caret.
     */
    @NotNull
    public static GenerationPlan planFromDdlAtOffset(@NotNull PsiFile ddlFile, int offset) {
        Project project = ddlFile.getProject();
        if (hasUncommittedDocument(project, ddlFile)) {
            return GenerationPlan.refused(PLAN_TITLE_GENERATE,
                    "DDL file '" + ddlFile.getName() + "' has uncommitted editor changes; commit before generating CRUD");
        }
        String tableName = findDdlTableNameAtOffset(ddlFile, offset);
        if (tableName == null) {
            return GenerationPlan.refused(PLAN_TITLE_GENERATE, "No CREATE TABLE definition found at caret");
        }
        VirtualFile vf = ddlFile.getVirtualFile();
        String safeFileLabel = safeDataSourceLabel(ddlFile.getName());
        DatabaseMetadataModel.DataSourceDescriptor desc = new DatabaseMetadataModel.DataSourceDescriptor(
                "local-ddl-file",
                safeFileLabel,
                DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                MyBatisSettingsState.getInstance().paginationDialect,
                null, Collections.emptyList(), Collections.emptyList(), true
        );
        LocalSchemaModel.LocalSchema singleFileSchema = LocalSchemaModel.parseSingleDdl(vf, ddlFile.getText());
        DatabaseMetadataModel.SchemaCatalog catalog = DatabaseMetadataModel.SchemaCatalog.fromLocalSchema(desc, singleFileSchema);

        String basePkg = inferDefaultBasePackage(project, ddlFile);
        String entityPkg = basePkg.isEmpty() ? "entity" : basePkg + ".entity";
        String mapperPkg = basePkg.isEmpty() ? "mapper" : basePkg + ".mapper";
        PsiDirectory srcRoot = resolveJavaSourceRoot(project, ddlFile);
        PsiDirectory resRoot = resolveXmlResourceRoot(project, ddlFile, srcRoot);
        CrudGenerationConfig cfg = CrudGenerationConfig.builder(entityPkg, mapperPkg)
                .javaSourceRoot(srcRoot)
                .xmlResourceRoot(resRoot)
                .allowIncrementalMerge(true)
                .build();
        return planCrudForTable(project, catalog, tableName, cfg);
    }

    // ---- Rendering helpers (also reused by IncrementalCrudMerger) ----

    /**
     * Resolves an offline database column SQL type to a Java type specification, supporting
     * dialect-specific types ({@code UNSIGNED} integers, {@code TIMESTAMPTZ}/{@code TIMESTAMP WITH TIME ZONE},
     * {@code TIMETZ}, {@code BINARY_FLOAT}/{@code BINARY_DOUBLE}, {@code FLOAT4}/{@code FLOAT8},
     * {@code BIT(n)}, {@code DEC}/{@code FIXED}, {@code YEAR}, {@code CITEXT}/{@code INET}/{@code XML}, etc.).
     */
    @NotNull
    public static CodegenSupport.JavaTypeSpec resolveJavaType(@Nullable String sqlTypeRaw) {
        if (sqlTypeRaw == null || sqlTypeRaw.isBlank()) {
            return new CodegenSupport.JavaTypeSpec("java.lang.Object", "Object", false);
        }
        String up = sqlTypeRaw.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        boolean unsigned = up.contains(" UNSIGNED");
        String cleaned = up.replace(" UNSIGNED", "").replace(" SIGNED", "").replace(" ZEROFILL", "").trim();

        int paren = cleaned.indexOf('(');
        int closeParen = paren > 0 ? cleaned.indexOf(')', paren + 1) : -1;
        String base = paren > 0 ? cleaned.substring(0, paren).trim() : cleaned;
        String args = (paren > 0 && closeParen > paren) ? cleaned.substring(paren + 1, closeParen).trim() : "";
        String afterParen = (closeParen > 0 && closeParen + 1 < cleaned.length())
                ? cleaned.substring(closeParen + 1).trim() : "";
        String baseWithTail = afterParen.isEmpty() ? base : (base + " " + afterParen);

        if (base.equals("BINARY_DOUBLE") || base.equals("FLOAT8") || base.equals("DOUBLE PRECISION")
                || base.startsWith("DOUBLE")) {
            return new CodegenSupport.JavaTypeSpec("java.lang.Double", "Double", false);
        }
        if (base.equals("BINARY_FLOAT") || base.equals("FLOAT4") || base.equals("FLOAT") || base.equals("REAL")) {
            return new CodegenSupport.JavaTypeSpec("java.lang.Float", "Float", false);
        }
        if (base.equals("TIMESTAMPTZ") || base.equals("DATETIMEOFFSET")
                || (base.startsWith("TIMESTAMP") && baseWithTail.contains("WITH TIME ZONE"))) {
            return new CodegenSupport.JavaTypeSpec("java.time.OffsetDateTime", "OffsetDateTime", true);
        }
        if (base.equals("TIMETZ")
                || (base.equals("TIME") && baseWithTail.contains("WITH TIME ZONE"))) {
            return new CodegenSupport.JavaTypeSpec("java.time.OffsetTime", "OffsetTime", true);
        }
        if (base.equals("BIGINT") || base.equals("BIGSERIAL") || base.equals("INT8") || base.equals("SERIAL8")) {
            if (unsigned) {
                return new CodegenSupport.JavaTypeSpec("java.math.BigInteger", "BigInteger", true);
            }
            return new CodegenSupport.JavaTypeSpec("java.lang.Long", "Long", false);
        }
        if (base.equals("TINYINT") && "1".equals(args)) {
            return new CodegenSupport.JavaTypeSpec("java.lang.Boolean", "Boolean", false);
        }
        if (base.equals("INT") || base.equals("INTEGER") || base.equals("INT4")
                || base.equals("MEDIUMINT")) {
            if (unsigned) {
                return new CodegenSupport.JavaTypeSpec("java.lang.Long", "Long", false);
            }
            return new CodegenSupport.JavaTypeSpec("java.lang.Integer", "Integer", false);
        }
        if (base.equals("SMALLINT") || base.equals("TINYINT") || base.equals("INT2") || base.equals("INT1")
                || base.equals("YEAR") || base.equals("SERIAL") || base.equals("SERIAL4")
                || base.equals("SMALLSERIAL") || base.equals("SERIAL2")) {
            return new CodegenSupport.JavaTypeSpec("java.lang.Integer", "Integer", false);
        }
        if (base.equals("DEC") || base.equals("FIXED") || base.equals("SMALLMONEY")
                || base.startsWith("DECIMAL") || base.startsWith("NUMERIC") || base.equals("MONEY")) {
            return new CodegenSupport.JavaTypeSpec("java.math.BigDecimal", "BigDecimal", true);
        }
        if (base.equals("BIT")) {
            if (args.isEmpty() || "1".equals(args)) {
                return new CodegenSupport.JavaTypeSpec("java.lang.Boolean", "Boolean", false);
            }
            return new CodegenSupport.JavaTypeSpec("byte[]", "byte[]", false);
        }
        if (base.equals("IMAGE") || base.equals("LONG RAW") || base.equals("BYTEA")
                || base.contains("BLOB") || base.contains("BINARY") || base.equals("RAW")) {
            return new CodegenSupport.JavaTypeSpec("byte[]", "byte[]", false);
        }
        if (base.equals("CITEXT") || base.equals("BPCHAR") || base.equals("INET") || base.equals("CIDR")
                || base.equals("MACADDR") || base.equals("XML") || base.equals("XMLTYPE") || base.equals("SET")) {
            return new CodegenSupport.JavaTypeSpec("java.lang.String", "String", false);
        }
        return CodegenSupport.sqlTypeToJavaType(cleaned);
    }

    @NotNull
    public static String quoteSqlIdentifierIfReserved(@NotNull String identifier,
                                                      @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        String stripped = LocalSchemaModel.stripQuotes(identifier.trim());
        String norm = stripped.toLowerCase(Locale.ROOT);
        if (!SQL_RESERVED_IDENTIFIERS.contains(norm) && isPlainSqlIdentifier(stripped)) {
            return stripped;
        }
        if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL) {
            return "`" + stripped.replace("`", "``") + "`";
        }
        return "\"" + stripped.replace("\"", "\"\"") + "\"";
    }

    private static boolean isPlainSqlIdentifier(@NotNull String ident) {
        if (ident.isEmpty()) return false;
        char first = ident.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || first == '_')) {
            return false;
        }
        for (int i = 1; i < ident.length(); i++) {
            char c = ident.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_')) {
                return false;
            }
        }
        return true;
    }

    @NotNull
    public static String columnToPropertyName(@NotNull String columnName) {
        String stripped = LocalSchemaModel.stripQuotes(columnName.trim());
        StringBuilder sanitized = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (Character.isJavaIdentifierPart(c) && c != '$') {
                sanitized.append(c);
            } else {
                sanitized.append('_');
            }
        }
        String camel = CodegenSupport.toCamelCase(sanitized.toString());
        if (camel.isEmpty()) {
            camel = "value";
        }
        if (!Character.isJavaIdentifierStart(camel.charAt(0))) {
            camel = "col" + camel;
        }
        if (JAVA_KEYWORDS.contains(camel)) {
            return camel + "Value";
        }
        return camel;
    }

    @NotNull
    static String propertyNameForColumn(@NotNull DatabaseMetadataModel.ColumnMetadata col,
                                        @Nullable Map<String, String> propOverrides) {
        if (propOverrides != null) {
            String custom = propOverrides.get(col.normalizedName);
            if (custom != null && !custom.isBlank() && isValidJavaIdentifier(custom)) {
                return custom;
            }
        }
        return columnToPropertyName(col.name);
    }

    @NotNull
    public static String deriveEntityName(@NotNull String tableName, @Nullable String tablePrefix) {
        String name = LocalSchemaModel.stripQuotes(tableName.trim());
        if (tablePrefix != null && !tablePrefix.isBlank()
                && name.toLowerCase(Locale.ROOT).startsWith(tablePrefix.toLowerCase(Locale.ROOT))
                && name.length() > tablePrefix.length()) {
            name = name.substring(tablePrefix.length());
        }
        return CodegenSupport.toPascalCase(name);
    }

    @NotNull
    public static String renderEntityClass(@NotNull String entityPackage,
                                           @NotNull String className,
                                           @NotNull DatabaseMetadataModel.TableMetadata table,
                                           boolean useJpaAnnotations) {
        Set<String> imports = new TreeSet<>();
        Map<String, String> simpleToFqn = new HashMap<>();
        simpleToFqn.put(className, entityPackage.isEmpty() ? className : entityPackage + "." + className);
        if (useJpaAnnotations) {
            registerImportIfNoCollision("javax.persistence.Table", "Table", imports, simpleToFqn);
            registerImportIfNoCollision("javax.persistence.Column", "Column", imports, simpleToFqn);
            if (table.hasPrimaryKey()) {
                registerImportIfNoCollision("javax.persistence.Id", "Id", imports, simpleToFqn);
            }
        }
        Map<String, String> colTypeRefs = new HashMap<>();
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            CodegenSupport.JavaTypeSpec spec = resolveJavaType(col.sqlType);
            String typeRef = resolveRenderedTypeRef(spec, imports, simpleToFqn);
            colTypeRefs.put(col.normalizedName, typeRef);
        }

        StringBuilder sb = new StringBuilder();
        if (!entityPackage.isEmpty()) {
            sb.append("package ").append(entityPackage).append(";\n\n");
        }
        for (String imp : imports) {
            sb.append("import ").append(imp).append(";\n");
        }
        if (!imports.isEmpty()) sb.append('\n');

        if (table.comment != null && !table.comment.isBlank()) {
            sb.append("/**\n * ").append(sanitizeJavadoc(table.comment)).append("\n */\n");
        }
        if (useJpaAnnotations) {
            String tableAnn = "javax.persistence.Table".equals(simpleToFqn.get("Table")) ? "@Table" : "@javax.persistence.Table";
            sb.append(tableAnn).append("(name = \"").append(escapeJavaString(table.tableName)).append("\")\n");
        }
        sb.append("public class ").append(className).append(" {\n");

        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String typeRef = colTypeRefs.get(col.normalizedName);
            sb.append(renderFieldDeclaration(col, useJpaAnnotations, typeRef, simpleToFqn));
        }

        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String typeRef = colTypeRefs.get(col.normalizedName);
            sb.append('\n').append(renderGetterMethod(col, typeRef));
            sb.append('\n').append(renderSetterMethod(col, typeRef));
        }
        sb.append("}\n");
        return sb.toString();
    }

    @NotNull
    static String renderFieldDeclaration(@NotNull DatabaseMetadataModel.ColumnMetadata col, boolean useJpaAnnotations) {
        CodegenSupport.JavaTypeSpec spec = resolveJavaType(col.sqlType);
        return renderFieldDeclaration(col, useJpaAnnotations, spec.simpleName, Collections.emptyMap());
    }

    @NotNull
    static String renderFieldDeclaration(@NotNull DatabaseMetadataModel.ColumnMetadata col,
                                         boolean useJpaAnnotations,
                                         @NotNull String typeRef) {
        return renderFieldDeclaration(col, useJpaAnnotations, typeRef, Collections.emptyMap());
    }

    @NotNull
    private static String renderFieldDeclaration(@NotNull DatabaseMetadataModel.ColumnMetadata col,
                                                 boolean useJpaAnnotations,
                                                 @NotNull String typeRef,
                                                 @NotNull Map<String, String> simpleToFqn) {
        String prop = columnToPropertyName(col.name);
        StringBuilder sb = new StringBuilder();
        if (col.comment != null && !col.comment.isBlank()) {
            sb.append("    /** ").append(sanitizeJavadoc(col.comment)).append(" */\n");
        }
        if (useJpaAnnotations) {
            String idAnn = (!simpleToFqn.containsKey("Id") || "javax.persistence.Id".equals(simpleToFqn.get("Id")))
                    ? "@Id" : "@javax.persistence.Id";
            String colAnn = (!simpleToFqn.containsKey("Column") || "javax.persistence.Column".equals(simpleToFqn.get("Column")))
                    ? "@Column" : "@javax.persistence.Column";
            if (col.primaryKey) sb.append("    ").append(idAnn).append('\n');
            sb.append("    ").append(colAnn).append("(name = \"").append(escapeJavaString(col.name)).append("\"");
            if (col.notNull) sb.append(", nullable = false");
            if (col.length != null && col.length > 0) sb.append(", length = ").append(col.length);
            if (col.precision != null && col.precision > 0) sb.append(", precision = ").append(col.precision);
            if (col.scale != null && col.scale >= 0 && col.precision != null) sb.append(", scale = ").append(col.scale);
            sb.append(")\n");
        }
        sb.append("    private ").append(typeRef).append(' ').append(prop).append(";\n");
        return sb.toString();
    }

    @NotNull
    static String renderGetterMethod(@NotNull DatabaseMetadataModel.ColumnMetadata col) {
        return renderGetterMethod(col, resolveJavaType(col.sqlType).simpleName);
    }

    @NotNull
    static String renderGetterMethod(@NotNull DatabaseMetadataModel.ColumnMetadata col, @NotNull String typeRef) {
        String prop = columnToPropertyName(col.name);
        String cap = capitalize(prop);
        return "    public " + typeRef + " get" + cap + "() {\n"
                + "        return this." + prop + ";\n"
                + "    }\n";
    }

    @NotNull
    static String renderSetterMethod(@NotNull DatabaseMetadataModel.ColumnMetadata col) {
        return renderSetterMethod(col, resolveJavaType(col.sqlType).simpleName);
    }

    @NotNull
    static String renderSetterMethod(@NotNull DatabaseMetadataModel.ColumnMetadata col, @NotNull String typeRef) {
        String prop = columnToPropertyName(col.name);
        String cap = capitalize(prop);
        return "    public void set" + cap + "(" + typeRef + " " + prop + ") {\n"
                + "        this." + prop + " = " + prop + ";\n"
                + "    }\n";
    }

    @NotNull
    public static String renderMapperInterface(@NotNull String mapperPackage,
                                               @NotNull String mapperName,
                                               @NotNull String entityFqn,
                                               @NotNull String entitySimpleName,
                                               @NotNull DatabaseMetadataModel.TableMetadata table,
                                               boolean useMapperAnnotation,
                                               boolean useParamAnnotation) {
        return renderMapperInterface(mapperPackage, mapperName, entityFqn, entitySimpleName,
                table, useMapperAnnotation, useParamAnnotation, Collections.emptyMap());
    }

    @NotNull
    public static String renderMapperInterface(@NotNull String mapperPackage,
                                               @NotNull String mapperName,
                                               @NotNull String entityFqn,
                                               @NotNull String entitySimpleName,
                                               @NotNull DatabaseMetadataModel.TableMetadata table,
                                               boolean useMapperAnnotation,
                                               boolean useParamAnnotation,
                                               @Nullable Map<String, String> propOverrides) {
        Set<String> imports = new TreeSet<>();
        Map<String, String> simpleToFqn = new HashMap<>();
        simpleToFqn.put(mapperName, mapperPackage.isEmpty() ? mapperName : mapperPackage + "." + mapperName);
        boolean listImported = registerImportIfNoCollision("java.util.List", "List", imports, simpleToFqn);
        String listTypeRef = listImported ? "List" : "java.util.List";
        boolean mapperAnnImported = useMapperAnnotation
                && registerImportIfNoCollision("org.apache.ibatis.annotations.Mapper", "Mapper", imports, simpleToFqn);

        String entityTypeRef = entitySimpleName;
        if (entityFqn.contains(".")) {
            String entityPkg = entityFqn.substring(0, entityFqn.lastIndexOf('.'));
            if (!entityPkg.equals(mapperPackage)) {
                boolean entityImported = registerImportIfNoCollision(entityFqn, entitySimpleName, imports, simpleToFqn);
                entityTypeRef = entityImported ? entitySimpleName : entityFqn;
            } else {
                simpleToFqn.putIfAbsent(entitySimpleName, entityFqn);
            }
        }
        String paramAnnRef = "@Param";
        if (table.hasCompositePrimaryKey() && useParamAnnotation) {
            boolean paramImported = registerImportIfNoCollision(CodegenSupport.PARAM_ANNOTATION, "Param", imports, simpleToFqn);
            paramAnnRef = paramImported ? "@Param" : "@" + CodegenSupport.PARAM_ANNOTATION;
        }
        Map<String, String> pkTypeRefs = new HashMap<>();
        for (DatabaseMetadataModel.ColumnMetadata pk : table.primaryKeyColumns) {
            CodegenSupport.JavaTypeSpec spec = resolveJavaType(pk.sqlType);
            pkTypeRefs.put(pk.normalizedName, resolveRenderedTypeRef(spec, imports, simpleToFqn));
        }

        StringBuilder sb = new StringBuilder();
        if (!mapperPackage.isEmpty()) {
            sb.append("package ").append(mapperPackage).append(";\n\n");
        }
        for (String imp : imports) {
            sb.append("import ").append(imp).append(";\n");
        }
        if (!imports.isEmpty()) sb.append('\n');
        if (useMapperAnnotation) {
            sb.append(mapperAnnImported ? "@Mapper\n" : "@org.apache.ibatis.annotations.Mapper\n");
        }
        sb.append("public interface ").append(mapperName).append(" {\n");
        for (Map.Entry<String, String> entry : standardMapperMethods(
                entityTypeRef, listTypeRef, paramAnnRef, table, useParamAnnotation, propOverrides, pkTypeRefs).entrySet()) {
            sb.append("    ").append(entry.getValue()).append("\n\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    private static boolean registerImportIfNoCollision(@NotNull String fqn,
                                                       @NotNull String simpleName,
                                                       @NotNull Set<String> imports,
                                                       @NotNull Map<String, String> simpleToFqn) {
        String existing = simpleToFqn.get(simpleName);
        if (existing != null) {
            return existing.equals(fqn);
        }
        simpleToFqn.put(simpleName, fqn);
        imports.add(fqn);
        return true;
    }

    @NotNull
    private static String resolveRenderedTypeRef(@NotNull CodegenSupport.JavaTypeSpec spec,
                                                 @NotNull Set<String> imports,
                                                 @NotNull Map<String, String> simpleToFqn) {
        if (!spec.needsImport) {
            if (spec.fqn.startsWith("java.lang.") && simpleToFqn.containsKey(spec.simpleName)
                    && !spec.fqn.equals(simpleToFqn.get(spec.simpleName))) {
                return spec.fqn;
            }
            return spec.simpleName;
        }
        boolean imported = registerImportIfNoCollision(spec.fqn, spec.simpleName, imports, simpleToFqn);
        return imported ? spec.simpleName : spec.fqn;
    }

    @NotNull
    static LinkedHashMap<String, String> standardMapperMethods(@NotNull String entitySimpleName,
                                                               @NotNull DatabaseMetadataModel.TableMetadata table,
                                                               boolean useParamAnnotation) {
        return standardMapperMethods(entitySimpleName, "List", "@Param", table, useParamAnnotation,
                Collections.emptyMap(), Collections.emptyMap());
    }

    @NotNull
    static LinkedHashMap<String, String> standardMapperMethods(@NotNull String entityTypeRef,
                                                               @NotNull String listTypeRef,
                                                               @NotNull String paramAnnRef,
                                                               @NotNull DatabaseMetadataModel.TableMetadata table,
                                                               boolean useParamAnnotation,
                                                               @Nullable Map<String, String> propOverrides,
                                                               @Nullable Map<String, String> pkTypeRefs) {
        LinkedHashMap<String, String> methods = new LinkedHashMap<>();
        String pkParams = formatPkMethodParams(table, useParamAnnotation, paramAnnRef, propOverrides, pkTypeRefs);
        if (table.hasPrimaryKey()) {
            methods.put("selectByPrimaryKey", entityTypeRef + " selectByPrimaryKey(" + pkParams + ");");
        }
        methods.put("selectAll", listTypeRef + "<" + entityTypeRef + "> selectAll();");
        methods.put("insert", "int insert(" + entityTypeRef + " record);");
        methods.put("insertSelective", "int insertSelective(" + entityTypeRef + " record);");
        if (table.hasPrimaryKey() && !table.nonPrimaryKeyColumns().isEmpty()) {
            methods.put("updateByPrimaryKey", "int updateByPrimaryKey(" + entityTypeRef + " record);");
            methods.put("updateByPrimaryKeySelective", "int updateByPrimaryKeySelective(" + entityTypeRef + " record);");
        }
        if (table.hasPrimaryKey()) {
            methods.put("deleteByPrimaryKey", "int deleteByPrimaryKey(" + pkParams + ");");
        }
        return methods;
    }

    @NotNull
    static String formatPkMethodParams(@NotNull DatabaseMetadataModel.TableMetadata table, boolean useParamAnnotation) {
        return formatPkMethodParams(table, useParamAnnotation, "@Param", Collections.emptyMap(), Collections.emptyMap());
    }

    @NotNull
    static String formatPkMethodParams(@NotNull DatabaseMetadataModel.TableMetadata table,
                                       boolean useParamAnnotation,
                                       @NotNull String paramAnnRef,
                                       @Nullable Map<String, String> propOverrides,
                                       @Nullable Map<String, String> pkTypeRefs) {
        StringBuilder sb = new StringBuilder();
        boolean composite = table.hasCompositePrimaryKey();
        for (int i = 0; i < table.primaryKeyColumns.size(); i++) {
            DatabaseMetadataModel.ColumnMetadata pk = table.primaryKeyColumns.get(i);
            String typeRef = pkTypeRefs != null && pkTypeRefs.containsKey(pk.normalizedName)
                    ? pkTypeRefs.get(pk.normalizedName)
                    : resolveJavaType(pk.sqlType).simpleName;
            String prop = propertyNameForColumn(pk, propOverrides);
            if (i > 0) sb.append(", ");
            if (composite && useParamAnnotation) {
                sb.append(paramAnnRef).append("(\"").append(escapeJavaString(prop)).append("\") ");
            }
            sb.append(typeRef).append(' ').append(prop);
        }
        return sb.toString();
    }

    @NotNull
    public static String renderMapperXml(@NotNull String mapperFqn,
                                         @NotNull String entityFqn,
                                         @NotNull DatabaseMetadataModel.TableMetadata table,
                                         @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                         boolean useParamAnnotation) {
        return renderMapperXml(mapperFqn, entityFqn, table, dialect, useParamAnnotation, Collections.emptyMap());
    }

    @NotNull
    public static String renderMapperXml(@NotNull String mapperFqn,
                                         @NotNull String entityFqn,
                                         @NotNull DatabaseMetadataModel.TableMetadata table,
                                         @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                         boolean useParamAnnotation,
                                         @Nullable Map<String, String> propOverrides) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\"\n");
        sb.append("        \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n");
        sb.append("<mapper namespace=\"").append(escapeXmlAttr(mapperFqn)).append("\">\n");
        sb.append(renderBaseResultMap(entityFqn, table, propOverrides)).append("\n\n");
        sb.append(renderBaseColumnList(table, dialect)).append("\n\n");

        for (Map.Entry<String, String> stmt : standardXmlStatements(table, dialect, useParamAnnotation, propOverrides).entrySet()) {
            sb.append(stmt.getValue()).append("\n\n");
        }
        sb.append("</mapper>\n");
        return sb.toString();
    }

    @NotNull
    static String renderBaseResultMap(@NotNull String entityFqn,
                                      @NotNull DatabaseMetadataModel.TableMetadata table) {
        return renderBaseResultMap(entityFqn, table, Collections.emptyMap());
    }

    @NotNull
    static String renderBaseResultMap(@NotNull String entityFqn,
                                      @NotNull DatabaseMetadataModel.TableMetadata table,
                                      @Nullable Map<String, String> propOverrides) {
        StringBuilder sb = new StringBuilder();
        sb.append("    <resultMap id=\"").append(BASE_RESULT_MAP_ID)
                .append("\" type=\"").append(escapeXmlAttr(entityFqn)).append("\">\n");
        for (DatabaseMetadataModel.ColumnMetadata col : table.primaryKeyColumns) {
            sb.append("        <id column=\"").append(escapeXmlAttr(col.name))
                    .append("\" property=\"").append(escapeXmlAttr(propertyNameForColumn(col, propOverrides))).append("\"/>\n");
        }
        for (DatabaseMetadataModel.ColumnMetadata col : table.nonPrimaryKeyColumns()) {
            sb.append("        <result column=\"").append(escapeXmlAttr(col.name))
                    .append("\" property=\"").append(escapeXmlAttr(propertyNameForColumn(col, propOverrides))).append("\"/>\n");
        }
        sb.append("    </resultMap>");
        return sb.toString();
    }

    @NotNull
    static String renderBaseColumnList(@NotNull DatabaseMetadataModel.TableMetadata table) {
        return renderBaseColumnList(table, MyBatisSettingsState.PaginationDialect.MYSQL);
    }

    @NotNull
    static String renderBaseColumnList(@NotNull DatabaseMetadataModel.TableMetadata table,
                                       @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        StringBuilder cols = new StringBuilder();
        int i = 0;
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            if (i++ > 0) cols.append(", ");
            cols.append(quoteSqlIdentifierIfReserved(col.name, dialect));
        }
        return "    <sql id=\"" + BASE_COLUMN_LIST_ID + "\">\n        " + cols + "\n    </sql>";
    }

    @NotNull
    static LinkedHashMap<String, String> standardXmlStatements(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                               @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                               boolean useParamAnnotation) {
        return standardXmlStatements(table, dialect, useParamAnnotation, Collections.emptyMap());
    }

    @NotNull
    static LinkedHashMap<String, String> standardXmlStatements(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                               @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                               boolean useParamAnnotation,
                                                               @Nullable Map<String, String> propOverrides) {
        LinkedHashMap<String, String> stmts = new LinkedHashMap<>();
        String tableRef = quoteSqlIdentifierIfReserved(table.tableName, dialect);

        if (table.hasPrimaryKey()) {
            stmts.put("selectByPrimaryKey",
                    "    <select id=\"selectByPrimaryKey\" resultMap=\"" + BASE_RESULT_MAP_ID + "\">\n"
                            + "        SELECT\n"
                            + "        <include refid=\"" + BASE_COLUMN_LIST_ID + "\"/>\n"
                            + "        FROM " + tableRef + "\n"
                            + "        WHERE " + buildPkWhereClause(table, dialect, true, useParamAnnotation, propOverrides) + "\n"
                            + "    </select>");
        }

        stmts.put("selectAll",
                "    <select id=\"selectAll\" resultMap=\"" + BASE_RESULT_MAP_ID + "\">\n"
                        + "        SELECT\n"
                        + "        <include refid=\"" + BASE_COLUMN_LIST_ID + "\"/>\n"
                        + "        FROM " + tableRef + "\n"
                        + "    </select>");

        stmts.put("insert", renderInsertStatement(table, dialect, false, propOverrides));
        stmts.put("insertSelective", renderInsertSelectiveStatement(table, dialect, propOverrides));

        if (table.hasPrimaryKey() && !table.nonPrimaryKeyColumns().isEmpty()) {
            stmts.put("updateByPrimaryKey", renderUpdateByPrimaryKeyStatement(table, dialect, propOverrides));
            stmts.put("updateByPrimaryKeySelective", renderUpdateByPrimaryKeySelectiveStatement(table, dialect, propOverrides));
        }

        if (table.hasPrimaryKey()) {
            stmts.put("deleteByPrimaryKey",
                    "    <delete id=\"deleteByPrimaryKey\">\n"
                            + "        DELETE FROM " + tableRef + "\n"
                            + "        WHERE " + buildPkWhereClause(table, dialect, true, useParamAnnotation, propOverrides) + "\n"
                            + "    </delete>");
        }
        return stmts;
    }

    @NotNull
    private static String renderInsertStatement(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                boolean includeAutoGenPk,
                                                @Nullable Map<String, String> propOverrides) {
        DatabaseMetadataModel.ColumnMetadata autoPk = table.singleAutoGeneratedKey();
        List<DatabaseMetadataModel.ColumnMetadata> insertCols = new ArrayList<>();
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            if (!includeAutoGenPk && autoPk != null && col.normalizedName.equals(autoPk.normalizedName)) {
                continue;
            }
            insertCols.add(col);
        }
        if (insertCols.isEmpty()) {
            insertCols.addAll(table.allColumns());
        }

        StringBuilder colNames = new StringBuilder();
        StringBuilder colValues = new StringBuilder();
        for (int i = 0; i < insertCols.size(); i++) {
            DatabaseMetadataModel.ColumnMetadata col = insertCols.get(i);
            if (i > 0) {
                colNames.append(", ");
                colValues.append(", ");
            }
            colNames.append(quoteSqlIdentifierIfReserved(col.name, dialect));
            colValues.append("#{").append(propertyNameForColumn(col, propOverrides)).append("}");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("    <insert id=\"insert\"");
        if (autoPk != null) {
            sb.append(" useGeneratedKeys=\"true\" keyProperty=\"")
                    .append(escapeXmlAttr(propertyNameForColumn(autoPk, propOverrides)))
                    .append("\" keyColumn=\"").append(escapeXmlAttr(autoPk.name)).append("\"");
        }
        sb.append(">\n");
        sb.append("        INSERT INTO ").append(quoteSqlIdentifierIfReserved(table.tableName, dialect))
                .append(" (").append(colNames).append(")\n");
        sb.append("        VALUES (").append(colValues).append(")\n");
        sb.append("    </insert>");
        return sb.toString();
    }

    @NotNull
    private static String renderInsertSelectiveStatement(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                         @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                         @Nullable Map<String, String> propOverrides) {
        DatabaseMetadataModel.ColumnMetadata autoPk = table.singleAutoGeneratedKey();
        StringBuilder sb = new StringBuilder();
        sb.append("    <insert id=\"insertSelective\"");
        if (autoPk != null) {
            sb.append(" useGeneratedKeys=\"true\" keyProperty=\"")
                    .append(escapeXmlAttr(propertyNameForColumn(autoPk, propOverrides)))
                    .append("\" keyColumn=\"").append(escapeXmlAttr(autoPk.name)).append("\"");
        }
        sb.append(">\n");
        sb.append("        INSERT INTO ").append(quoteSqlIdentifierIfReserved(table.tableName, dialect)).append("\n");
        sb.append("        <trim prefix=\"(\" suffix=\")\" suffixOverrides=\",\">\n");
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String prop = propertyNameForColumn(col, propOverrides);
            sb.append("            <if test=\"").append(prop).append(" != null\">")
                    .append(quoteSqlIdentifierIfReserved(col.name, dialect)).append(",</if>\n");
        }
        sb.append("        </trim>\n");
        sb.append("        <trim prefix=\"VALUES (\" suffix=\")\" suffixOverrides=\",\">\n");
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String prop = propertyNameForColumn(col, propOverrides);
            sb.append("            <if test=\"").append(prop).append(" != null\">#{")
                    .append(prop).append("},</if>\n");
        }
        sb.append("        </trim>\n");
        sb.append("    </insert>");
        return sb.toString();
    }

    @NotNull
    private static String renderUpdateByPrimaryKeyStatement(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                            @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                            @Nullable Map<String, String> propOverrides) {
        StringBuilder sb = new StringBuilder();
        sb.append("    <update id=\"updateByPrimaryKey\">\n");
        sb.append("        UPDATE ").append(quoteSqlIdentifierIfReserved(table.tableName, dialect)).append("\n");
        sb.append("        SET ");
        List<DatabaseMetadataModel.ColumnMetadata> nonPk = table.nonPrimaryKeyColumns();
        for (int i = 0; i < nonPk.size(); i++) {
            DatabaseMetadataModel.ColumnMetadata col = nonPk.get(i);
            if (i > 0) sb.append(",\n            ");
            sb.append(quoteSqlIdentifierIfReserved(col.name, dialect))
                    .append(" = #{").append(propertyNameForColumn(col, propOverrides)).append("}");
        }
        sb.append("\n        WHERE ").append(buildPkWhereClause(table, dialect, false, true, propOverrides)).append("\n");
        sb.append("    </update>");
        return sb.toString();
    }

    @NotNull
    private static String renderUpdateByPrimaryKeySelectiveStatement(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                                     @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                                                     @Nullable Map<String, String> propOverrides) {
        StringBuilder sb = new StringBuilder();
        sb.append("    <update id=\"updateByPrimaryKeySelective\">\n");
        sb.append("        UPDATE ").append(quoteSqlIdentifierIfReserved(table.tableName, dialect)).append("\n");
        List<DatabaseMetadataModel.ColumnMetadata> columns = table.nonPrimaryKeyColumns();
        java.util.StringJoiner anyValue = new java.util.StringJoiner(" or ");
        for (DatabaseMetadataModel.ColumnMetadata col : columns) {
            anyValue.add(propertyNameForColumn(col, propOverrides) + " != null");
        }
        // An all-null patch must generate valid SQL and affect zero rows.
        String fallback = quoteSqlIdentifierIfReserved(columns.get(0).name, dialect);
        sb.append("        <choose>\n");
        sb.append("            <when test=\"").append(anyValue).append("\">\n");
        sb.append("                SET\n                <trim suffixOverrides=\",\">\n");
        for (DatabaseMetadataModel.ColumnMetadata col : columns) {
            String prop = propertyNameForColumn(col, propOverrides);
            sb.append("                    <if test=\"").append(prop).append(" != null\">")
                    .append(quoteSqlIdentifierIfReserved(col.name, dialect))
                    .append(" = #{").append(prop).append("},</if>\n");
        }
        sb.append("                </trim>\n");
        sb.append("                WHERE ").append(buildPkWhereClause(table, dialect, false, true, propOverrides)).append("\n");
        sb.append("            </when>\n");
        sb.append("            <otherwise>SET ").append(fallback).append(" = ").append(fallback)
                .append(" WHERE 1 = 0</otherwise>\n");
        sb.append("        </choose>\n");
        sb.append("    </update>");
        return sb.toString();
    }

    @NotNull
    private static String buildPkWhereClause(@NotNull DatabaseMetadataModel.TableMetadata table,
                                             @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                             boolean forDirectPkParams,
                                             boolean useParamAnnotation,
                                             @Nullable Map<String, String> propOverrides) {
        StringBuilder sb = new StringBuilder();
        boolean positionalFallback = forDirectPkParams && table.hasCompositePrimaryKey() && !useParamAnnotation;
        for (int i = 0; i < table.primaryKeyColumns.size(); i++) {
            DatabaseMetadataModel.ColumnMetadata pk = table.primaryKeyColumns.get(i);
            if (i > 0) sb.append(" AND ");
            String key = positionalFallback ? ("param" + (i + 1)) : propertyNameForColumn(pk, propOverrides);
            sb.append(quoteSqlIdentifierIfReserved(pk.name, dialect)).append(" = #{").append(key).append("}");
        }
        return sb.toString();
    }

    // ---- Target resolution & helpers ----

    private static final class TargetResolution {
        final @Nullable ResolvedTargets targets;
        final @Nullable String error;

        TargetResolution(@Nullable ResolvedTargets targets, @Nullable String error) {
            this.targets = targets;
            this.error = error;
        }
    }

    @Nullable
    private static String validateConfig(@NotNull CrudGenerationConfig config) {
        if (!isValidJavaPackage(config.entityPackage)) {
            return "Invalid entity package name: '" + config.entityPackage + "'";
        }
        if (!isValidJavaPackage(config.mapperPackage)) {
            return "Invalid mapper package name: '" + config.mapperPackage + "'";
        }
        if (config.entityNameOverride != null && !isValidJavaClassName(config.entityNameOverride)) {
            return "Invalid entity class name override: '" + config.entityNameOverride + "'";
        }
        if (config.mapperNameOverride != null && !isValidJavaClassName(config.mapperNameOverride)) {
            return "Invalid mapper interface name override: '" + config.mapperNameOverride + "'";
        }
        if (config.xmlRelativeDir != null) {
            String norm = config.xmlRelativeDir.replace('\\', '/').trim();
            for (String seg : norm.split("/")) {
                if ("..".equals(seg) || ".".equals(seg)) {
                    return "Invalid XML relative directory (path traversal rejected): '" + config.xmlRelativeDir + "'";
                }
            }
        }
        return null;
    }

    private static boolean isValidJavaPackage(@NotNull String pkg) {
        if (pkg.isEmpty()) return true;
        if (pkg.startsWith(".") || pkg.endsWith(".")) return false;
        for (String seg : pkg.split("\\.")) {
            if (!isValidJavaIdentifier(seg)) return false;
        }
        return true;
    }

    private static boolean isValidJavaClassName(@NotNull String name) {
        return isValidJavaIdentifier(name);
    }

    private static boolean isValidJavaIdentifier(@NotNull String ident) {
        if (ident.isEmpty() || JAVA_KEYWORDS.contains(ident)) return false;
        if (!Character.isJavaIdentifierStart(ident.charAt(0))) return false;
        for (int i = 1; i < ident.length(); i++) {
            if (!Character.isJavaIdentifierPart(ident.charAt(i))) return false;
        }
        return true;
    }

    static boolean hasUncommittedDocument(@NotNull Project project, @Nullable PsiFile file) {
        if (file == null) return false;
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return false;
        com.intellij.openapi.editor.Document doc =
                com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getCachedDocument(vf);
        return doc != null && PsiDocumentManager.getInstance(project).isUncommited(doc);
    }

    @NotNull
    private static TargetResolution resolveTargetsSafe(@NotNull Project project,
                                                       @NotNull DatabaseMetadataModel.TableMetadata table,
                                                       @NotNull CrudGenerationConfig config) {
        String entitySimple = config.entityNameOverride != null
                ? config.entityNameOverride
                : deriveEntityName(table.tableName, config.tablePrefix);
        if (!isValidJavaClassName(entitySimple)) {
            return new TargetResolution(null,
                    "Derived entity name '" + entitySimple + "' for table '" + table.tableName + "' is not a valid Java identifier");
        }
        String entityFqn = config.entityPackage.isEmpty() ? entitySimple : config.entityPackage + "." + entitySimple;
        String mapperSimple = config.mapperNameOverride != null
                ? config.mapperNameOverride
                : entitySimple + "Mapper";
        if (!isValidJavaClassName(mapperSimple)) {
            return new TargetResolution(null,
                    "Derived mapper name '" + mapperSimple + "' for table '" + table.tableName + "' is not a valid Java identifier");
        }
        String mapperFqn = config.mapperPackage.isEmpty() ? mapperSimple : config.mapperPackage + "." + mapperSimple;
        String xmlFileName = mapperSimple + ".xml";

        PsiDirectory javaRoot = config.javaSourceRoot != null
                ? config.javaSourceRoot
                : resolveJavaSourceRoot(project, null);
        if (javaRoot == null) {
            return new TargetResolution(null,
                    "Could not resolve a writable Java source root for table '" + table.tableName + "'");
        }

        PsiDirectory xmlRoot = config.xmlResourceRoot != null
                ? config.xmlResourceRoot
                : resolveXmlResourceRoot(project, null, javaRoot);
        if (xmlRoot == null) xmlRoot = javaRoot;

        List<String> entitySubDirs = packageSegments(config.entityPackage);
        List<String> mapperSubDirs = packageSegments(config.mapperPackage);
        List<String> xmlSubDirs = config.xmlRelativeDir != null
                ? pathSegments(config.xmlRelativeDir)
                : mapperSubDirs;

        // Fail closed on duplicate Java classes sharing the same FQN
        PsiClass[] entityClasses = JavaPsiFacade.getInstance(project)
                .findClasses(entityFqn, GlobalSearchScope.projectScope(project));
        if (entityClasses.length > 1) {
            return new TargetResolution(null,
                    "Multiple Java classes share FQN '" + entityFqn + "'; refusing ambiguous CRUD generation/merge");
        }
        PsiClass[] mapperClasses = JavaPsiFacade.getInstance(project)
                .findClasses(mapperFqn, GlobalSearchScope.projectScope(project));
        if (mapperClasses.length > 1) {
            return new TargetResolution(null,
                    "Multiple Java interfaces share FQN '" + mapperFqn + "'; refusing ambiguous CRUD generation/merge");
        }

        // Fail closed on duplicate Mapper XML files sharing the same namespace
        List<XmlTag> indexedRoots = MapperXmlSupport.mapperRoots(project, mapperFqn);
        if (indexedRoots.size() > 1) {
            return new TargetResolution(null,
                    "Multiple mapper XML files share namespace '" + mapperFqn + "'; refusing ambiguous CRUD generation/merge");
        }

        // Locate existing files or detect directory/wrong-file-kind conflicts at target paths
        PsiJavaFile existingEntity = null;
        if (entityClasses.length == 1 && entityClasses[0].getContainingFile() instanceof PsiJavaFile) {
            existingEntity = (PsiJavaFile) entityClasses[0].getContainingFile();
        } else {
            String conflict = checkPathConflict(javaRoot, entitySubDirs, entitySimple + ".java", PsiJavaFile.class);
            if (conflict != null) return new TargetResolution(null, conflict);
            PsiFile atPath = findFileAt(javaRoot, entitySubDirs, entitySimple + ".java");
            if (atPath instanceof PsiJavaFile) existingEntity = (PsiJavaFile) atPath;
        }

        PsiJavaFile existingMapper = null;
        if (mapperClasses.length == 1 && mapperClasses[0].getContainingFile() instanceof PsiJavaFile) {
            existingMapper = (PsiJavaFile) mapperClasses[0].getContainingFile();
        } else {
            String conflict = checkPathConflict(javaRoot, mapperSubDirs, mapperSimple + ".java", PsiJavaFile.class);
            if (conflict != null) return new TargetResolution(null, conflict);
            PsiFile atPath = findFileAt(javaRoot, mapperSubDirs, mapperSimple + ".java");
            if (atPath instanceof PsiJavaFile) existingMapper = (PsiJavaFile) atPath;
        }

        XmlFile existingXml = null;
        if (indexedRoots.size() == 1 && indexedRoots.get(0).getContainingFile() instanceof XmlFile) {
            existingXml = (XmlFile) indexedRoots.get(0).getContainingFile();
        } else {
            String conflict = checkPathConflict(xmlRoot, xmlSubDirs, xmlFileName, XmlFile.class);
            if (conflict != null) return new TargetResolution(null, conflict);
            PsiFile atPath = findFileAt(xmlRoot, xmlSubDirs, xmlFileName);
            if (atPath instanceof XmlFile) existingXml = (XmlFile) atPath;
        }

        return new TargetResolution(new ResolvedTargets(
                entitySimple, entityFqn, mapperSimple, mapperFqn, xmlFileName,
                javaRoot, xmlRoot, entitySubDirs, mapperSubDirs, xmlSubDirs,
                existingEntity, existingMapper, existingXml), null);
    }

    @Nullable
    private static String checkPathConflict(@NotNull PsiDirectory baseDir,
                                            @NotNull List<String> subDirs,
                                            @NotNull String fileName,
                                            @NotNull Class<? extends PsiFile> expectedType) {
        PsiDirectory cur = baseDir;
        for (String seg : subDirs) {
            if (cur == null) return null;
            if (cur.findFile(seg) != null) {
                return "Path conflict: file '" + seg + "' blocks target directory creation";
            }
            cur = cur.findSubdirectory(seg);
        }
        if (cur == null) return null;
        if (cur.findSubdirectory(fileName) != null) {
            return "Path conflict: directory '" + fileName + "' already exists at target file path";
        }
        PsiFile existing = cur.findFile(fileName);
        if (existing != null && !expectedType.isInstance(existing)) {
            return "Path conflict: existing file '" + fileName + "' is not a valid "
                    + expectedType.getSimpleName();
        }
        return null;
    }

    @Nullable
    private static PsiFile findFileAt(@NotNull PsiDirectory baseDir,
                                      @NotNull List<String> subDirs,
                                      @NotNull String fileName) {
        PsiDirectory cur = baseDir;
        for (String seg : subDirs) {
            if (cur == null) return null;
            cur = cur.findSubdirectory(seg);
        }
        return cur != null ? cur.findFile(fileName) : null;
    }

    @Nullable
    public static PsiDirectory resolveJavaSourceRoot(@NotNull Project project, @Nullable PsiElement context) {
        PsiManager psiManager = PsiManager.getInstance(project);
        if (context != null) {
            Module module = ModuleUtilCore.findModuleForPsiElement(context);
            if (module != null) {
                PsiDirectory dir = firstRootOfType(psiManager, module, JavaSourceRootType.SOURCE);
                if (dir != null) return dir;
            }
        }
        for (Module m : ModuleManager.getInstance(project).getModules()) {
            PsiDirectory dir = firstRootOfType(psiManager, m, JavaSourceRootType.SOURCE);
            if (dir != null) return dir;
        }
        if (context != null && context.getContainingFile() != null) {
            return context.getContainingFile().getContainingDirectory();
        }
        return null;
    }

    @Nullable
    public static PsiDirectory resolveXmlResourceRoot(@NotNull Project project,
                                                      @Nullable PsiElement context,
                                                      @Nullable PsiDirectory fallback) {
        PsiManager psiManager = PsiManager.getInstance(project);
        if (context != null) {
            Module module = ModuleUtilCore.findModuleForPsiElement(context);
            if (module != null) {
                PsiDirectory dir = firstRootOfType(psiManager, module, JavaResourceRootType.RESOURCE);
                if (dir != null) return dir;
            }
        }
        for (Module m : ModuleManager.getInstance(project).getModules()) {
            PsiDirectory dir = firstRootOfType(psiManager, m, JavaResourceRootType.RESOURCE);
            if (dir != null) return dir;
        }
        return fallback;
    }

    @Nullable
    private static PsiDirectory firstRootOfType(@NotNull PsiManager psiManager,
                                                @NotNull Module module,
                                                @NotNull org.jetbrains.jps.model.module.JpsModuleSourceRootType<?> type) {
        List<VirtualFile> roots = ModuleRootManager.getInstance(module).getSourceRoots(type);
        for (VirtualFile vf : roots) {
            if (vf != null && vf.isValid()) {
                PsiDirectory dir = psiManager.findDirectory(vf);
                if (dir != null) return dir;
            }
        }
        return null;
    }

    @Nullable
    static DatabaseMetadataModel.TableMetadata resolveTableForEntity(@NotNull PsiClass entityClass,
                                                                     @NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        String annotatedOrSnake = CodegenSupport.inferTableName(entityClass);
        DatabaseMetadataModel.TableMetadata exact = catalog.findTable(annotatedOrSnake);
        if (exact != null) return exact;

        String simple = entityClass.getName();
        if (simple == null) return null;
        String snake = CodegenSupport.toSnakeCase(simple);
        List<DatabaseMetadataModel.TableMetadata> cands = new ArrayList<>();
        for (String name : List.of("t_" + snake, "tbl_" + snake, snake + "s")) {
            DatabaseMetadataModel.TableMetadata t = catalog.findTable(name);
            if (t != null && !cands.contains(t)) cands.add(t);
        }
        return cands.size() == 1 ? cands.get(0) : null;
    }

    @Nullable
    private static DatabaseMetadataModel.TableMetadata inferTableFromMapperName(@Nullable String mapperName,
                                                                                @NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        if (mapperName == null) return null;
        String base = mapperName;
        for (String suffix : new String[]{"Mapper", "Dao", "Repository"}) {
            if (base.endsWith(suffix) && base.length() > suffix.length()) {
                base = base.substring(0, base.length() - suffix.length());
                break;
            }
        }
        String snake = CodegenSupport.toSnakeCase(base);
        DatabaseMetadataModel.TableMetadata exact = catalog.findTable(snake);
        if (exact != null) return exact;
        List<DatabaseMetadataModel.TableMetadata> cands = new ArrayList<>();
        for (String name : List.of("t_" + snake, "tbl_" + snake, snake + "s")) {
            DatabaseMetadataModel.TableMetadata t = catalog.findTable(name);
            if (t != null && !cands.contains(t)) cands.add(t);
        }
        return cands.size() == 1 ? cands.get(0) : null;
    }

    @Nullable
    private static PsiClass findUniqueMapperForEntity(@NotNull Project project, @NotNull PsiClass entityClass) {
        String simple = entityClass.getName();
        if (simple == null) return null;
        PsiFile f = entityClass.getContainingFile();
        String pkg = f instanceof PsiJavaFile ? ((PsiJavaFile) f).getPackageName() : "";
        String parent = pkg.contains(".") ? pkg.substring(0, pkg.lastIndexOf('.')) : pkg;

        List<String> pkgs = new ArrayList<>();
        if (!pkg.isEmpty()) pkgs.add(pkg);
        if (!parent.isEmpty()) {
            pkgs.add(parent + ".mapper");
            pkgs.add(parent + ".dao");
            if (!parent.equals(pkg)) pkgs.add(parent);
        } else {
            pkgs.add("mapper");
        }

        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        Set<PsiClass> found = new LinkedHashSet<>();
        for (String p : pkgs) {
            for (String suffix : new String[]{"Mapper", "Dao"}) {
                String fqn = p.isEmpty() ? (simple + suffix) : (p + "." + simple + suffix);
                for (PsiClass c : facade.findClasses(fqn, scope)) {
                    if (c.isInterface()) found.add(c);
                }
            }
        }
        return found.size() == 1 ? found.iterator().next() : null;
    }

    @NotNull
    private static String inferMapperPackage(@NotNull String entityPkg) {
        if (entityPkg.endsWith(".entity") || entityPkg.endsWith(".model") || entityPkg.endsWith(".domain")) {
            return entityPkg.substring(0, entityPkg.lastIndexOf('.')) + ".mapper";
        }
        return entityPkg.isEmpty() ? "mapper" : entityPkg;
    }

    @NotNull
    private static String inferEntityPackage(@NotNull String mapperPkg) {
        if (mapperPkg.endsWith(".mapper") || mapperPkg.endsWith(".dao")) {
            return mapperPkg.substring(0, mapperPkg.lastIndexOf('.')) + ".entity";
        }
        return mapperPkg.isEmpty() ? "entity" : mapperPkg;
    }

    @NotNull
    private static String inferDefaultBasePackage(@NotNull Project project, @NotNull PsiFile contextFile) {
        for (XmlTag mapper : MapperXmlSupport.allMapperRoots(project)) {
            String ns = mapper.getAttributeValue("namespace");
            if (ns != null && ns.contains(".")) {
                String pkg = ns.substring(0, ns.lastIndexOf('.'));
                if (pkg.endsWith(".mapper") || pkg.endsWith(".dao")) {
                    return pkg.substring(0, pkg.lastIndexOf('.'));
                }
                return pkg;
            }
        }
        return "demo";
    }

    @NotNull
    static Map<String, String> collectCustomPropertyOverrides(@Nullable PsiJavaFile existingEntityFile,
                                                              @NotNull String expectedEntityFqn,
                                                              @Nullable XmlFile existingXmlFile,
                                                              @NotNull DatabaseMetadataModel.TableMetadata table) {
        Map<String, String> overrides = new LinkedHashMap<>();
        if (existingEntityFile != null && !com.intellij.psi.util.PsiTreeUtil.hasErrorElements(existingEntityFile)) {
            PsiClass cls = CodegenSupport.findMatchingClass(existingEntityFile, expectedEntityFqn);
            if (cls != null && !cls.isInterface() && !cls.isEnum() && !cls.isAnnotationType()) {
                for (CodegenSupport.EntityFieldInfo info : CodegenSupport.inspectEntityFields(cls)) {
                    String colNorm = LocalSchemaModel.normalizeIdentifier(info.columnName);
                    if (table.findColumn(colNorm) != null && isValidJavaIdentifier(info.fieldName)) {
                        overrides.putIfAbsent(colNorm, info.fieldName);
                    }
                }
            }
        }
        if (existingXmlFile != null && !com.intellij.psi.util.PsiTreeUtil.hasErrorElements(existingXmlFile)) {
            XmlTag root = existingXmlFile.getRootTag();
            if (IncrementalCrudMerger.isMyBatisMapperTag(root)) {
                XmlTag baseRm = null;
                int count = 0;
                for (XmlTag sub : root.getSubTags()) {
                    if (IncrementalCrudMerger.isUnprefixedMyBatisTag(sub)
                            && "resultMap".equals(sub.getName())
                            && BASE_RESULT_MAP_ID.equals(sub.getAttributeValue("id"))) {
                        baseRm = sub;
                        count++;
                    }
                }
                if (count == 1 && baseRm != null) {
                    for (XmlTag child : baseRm.getSubTags()) {
                        String tn = child.getName();
                        if (!"id".equals(tn) && !"result".equals(tn)) continue;
                        String col = child.getAttributeValue("column");
                        String prop = child.getAttributeValue("property");
                        if (col != null && !col.isBlank() && prop != null && !prop.isBlank()) {
                            String colNorm = LocalSchemaModel.normalizeIdentifier(col);
                            String trimmedProp = prop.trim();
                            if (table.findColumn(colNorm) != null && isValidJavaIdentifier(trimmedProp)) {
                                overrides.putIfAbsent(colNorm, trimmedProp);
                            }
                        }
                    }
                }
            }
        }
        return overrides;
    }

    @Nullable
    private static String detectPropertyCollisions(@NotNull DatabaseMetadataModel.TableMetadata table,
                                                   @Nullable Map<String, String> propOverrides) {
        Map<String, String> propToCol = new HashMap<>();
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String prop = propertyNameForColumn(col, propOverrides);
            String existing = propToCol.put(prop, col.name);
            if (existing != null) {
                return "Columns '" + existing + "' and '" + col.name + "' in table '" + table.tableName
                        + "' map to the same Java property '" + prop + "'";
            }
        }
        return null;
    }

    @NotNull
    private static String safeDataSourceLabel(@NotNull String fileName) {
        try {
            DatabaseMetadataModel.DataSourceDescriptor.validateOfflineSafety(
                    "local-ddl-file", fileName, null, Collections.emptyList(), Collections.emptyList());
            return fileName;
        } catch (IllegalArgumentException ignored) {
            return "Local DDL file";
        }
    }

    @NotNull
    static String escapeJavaString(@NotNull String raw) {
        return raw.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    @NotNull
    static String escapeXmlAttr(@NotNull String raw) {
        return raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static boolean hasClassOnClasspath(@NotNull Project project, @NotNull String fqn) {
        return JavaPsiFacade.getInstance(project).findClass(fqn, GlobalSearchScope.allScope(project)) != null;
    }

    @NotNull
    private static List<String> packageSegments(@NotNull String pkg) {
        if (pkg.isBlank()) return Collections.emptyList();
        return Arrays.asList(pkg.split("\\."));
    }

    @NotNull
    private static List<String> pathSegments(@NotNull String rel) {
        String norm = rel.replace('\\', '/').trim();
        while (norm.startsWith("/")) norm = norm.substring(1);
        while (norm.endsWith("/")) norm = norm.substring(0, norm.length() - 1);
        if (norm.isEmpty()) return Collections.emptyList();
        return Arrays.asList(norm.split("/"));
    }

    @NotNull
    static String capitalize(@NotNull String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    @NotNull
    private static String sanitizeJavadoc(@NotNull String comment) {
        return comment.replace("*/", "* /").replace("\r\n", " ").replace('\n', ' ').trim();
    }
}
