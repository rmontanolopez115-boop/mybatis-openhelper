package org.mybatis.openhelper.codegen;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaIndex;
import org.mybatis.openhelper.sql.LocalSchemaModel;

import java.util.*;

/**
 * Generates MyBatis JOIN queries in two modes:
 * <ul>
 *   <li>{@link JoinMode#FLAT}: {@code LEFT JOIN} with column prefixes, nested {@code <association>} / {@code <collection>}
 *       in {@code <resultMap>}, {@code <select>}, and mapper method.</li>
 *   <li>{@link JoinMode#JSON_AGGREGATION}: dialect-aware SQL JSON aggregation ({@code JSON_ARRAYAGG}/{@code JSON_OBJECT}
 *       or PostgreSQL {@code json_agg}/{@code json_build_object}) with {@code GROUP BY}, typed JSON view DTO (if needed),
 *       {@code <resultMap>}, {@code <select>}, and mapper method.</li>
 * </ul>
 * Join keys are inferred strictly from local DDL {@code FOREIGN KEY} constraints or unique FK naming conventions;
 * ambiguous or unresolvable join keys fail closed.
 */
public final class JoinQueryGenerator {
    public enum JoinMode {
        FLAT,
        JSON_AGGREGATION
    }

    public enum RelationKind {
        ASSOCIATION, // 1:1 or N:1 (parent has field Child child)
        COLLECTION   // 1:N (parent has field List<Child> children)
    }

    public static final class JoinRelationship {
        public final PsiClass parentEntity;
        public final PsiClass childEntity;
        public final PsiField relationField;
        public final RelationKind kind;
        public final String parentTable;
        public final String childTable;
        public final String parentJoinColumn;
        public final String childJoinColumn;
        public final List<ColumnMapping> parentColumns;
        public final List<ColumnMapping> childColumns;

        JoinRelationship(PsiClass parentEntity, PsiClass childEntity, PsiField relationField,
                         RelationKind kind, String parentTable, String childTable,
                         String parentJoinColumn, String childJoinColumn,
                         List<ColumnMapping> parentColumns, List<ColumnMapping> childColumns) {
            this.parentEntity = parentEntity;
            this.childEntity = childEntity;
            this.relationField = relationField;
            this.kind = kind;
            this.parentTable = parentTable;
            this.childTable = childTable;
            this.parentJoinColumn = parentJoinColumn;
            this.childJoinColumn = childJoinColumn;
            this.parentColumns = parentColumns;
            this.childColumns = childColumns;
        }
    }

    public static final class ColumnMapping {
        public final String propertyName;
        public final String columnName;
        public final String javaTypeSimple;
        public final @Nullable String importFqn;
        public final boolean primaryKey;

        ColumnMapping(String propertyName, String columnName, String javaTypeSimple,
                      @Nullable String importFqn, boolean primaryKey) {
            this.propertyName = propertyName;
            this.columnName = columnName;
            this.javaTypeSimple = javaTypeSimple;
            this.importFqn = importFqn;
            this.primaryKey = primaryKey;
        }
    }

    private JoinQueryGenerator() {}

    public static boolean canGenerate(@Nullable PsiClass mapperInterface) {
        if (mapperInterface == null) return false;
        return !discoverRelationships(mapperInterface).isEmpty()
                && MapperXmlSupport.uniqueMapperRoot(mapperInterface) != null;
    }

    public static boolean canPlanJoin(@Nullable PsiClass mapperInterface, @NotNull JoinMode mode) {
        if (mapperInterface == null || !MapperXmlSupport.isMappableInterface(mapperInterface)
                || CodegenSupport.hasPsiErrors(mapperInterface)) {
            return false;
        }
        XmlTag mapperRoot = MapperXmlSupport.uniqueMapperRoot(mapperInterface);
        String namespace = mapperInterface.getQualifiedName();
        if (mapperRoot == null || namespace == null || CodegenSupport.hasPsiErrors(mapperRoot)) {
            return false;
        }
        List<JoinRelationship> rels = discoverRelationships(mapperInterface);
        if (rels.size() != 1) return false;
        JoinRelationship rel = rels.get(0);
        String parentSimple = rel.parentEntity.getName();
        if (parentSimple == null) return false;
        String relCap = CodegenSupport.toPascalCase(rel.relationField.getName());
        Project project = mapperInterface.getProject();

        if (mode == JoinMode.FLAT) {
            String methodName = "select" + parentSimple + "With" + relCap;
            String rmId = Character.toLowerCase(parentSimple.charAt(0)) + parentSimple.substring(1)
                    + "With" + relCap + "ResultMap";
            return mapperInterface.findMethodsByName(methodName, true).length == 0
                    && !MapperXmlSupport.containsStatement(project, namespace, methodName)
                    && !CodegenSupport.xmlHasElementId(mapperRoot, methodName)
                    && !CodegenSupport.xmlHasElementId(mapperRoot, rmId);
        }

        String methodName = "select" + parentSimple + "With" + relCap + "Json";
        String dtoSimple = parentSimple + "With" + relCap + "JsonView";
        String rmId = Character.toLowerCase(dtoSimple.charAt(0)) + dtoSimple.substring(1) + "ResultMap";
        PsiDirectory dir = mapperInterface.getContainingFile().getContainingDirectory();
        if (dir == null) return false;
        String dtoFile = dtoSimple + ".java";
        return mapperInterface.findMethodsByName(methodName, true).length == 0
                && !MapperXmlSupport.containsStatement(project, namespace, methodName)
                && !CodegenSupport.xmlHasElementId(mapperRoot, methodName)
                && !CodegenSupport.xmlHasElementId(mapperRoot, rmId)
                && dir.findFile(dtoFile) == null
                && dir.getVirtualFile().findChild(dtoFile) == null;
    }

    /**
     * Discovers all unambiguously joinable association/collection fields on a mapper's target entity.
     */
    @NotNull
    public static List<JoinRelationship> discoverRelationships(@NotNull PsiClass mapperInterface) {
        if (!MapperXmlSupport.isMappableInterface(mapperInterface) || CodegenSupport.hasPsiErrors(mapperInterface)) {
            return Collections.emptyList();
        }
        PsiClass parentEntity = CodegenSupport.resolveTargetEntityForMapper(mapperInterface);
        if (parentEntity == null || CodegenSupport.hasPsiErrors(parentEntity)) {
            return Collections.emptyList();
        }
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(mapperInterface.getProject());
        LocalSchemaModel.SchemaTable parentSchemaTable = CodegenSupport.resolveTableForEntity(parentEntity, schema);
        String parentTable = parentSchemaTable != null ? parentSchemaTable.name : CodegenSupport.inferTableName(parentEntity);
        List<ColumnMapping> parentCols = buildColumnMappings(parentEntity, parentSchemaTable);
        if (parentCols.isEmpty()) return Collections.emptyList();

        List<JoinRelationship> out = new ArrayList<>();
        for (CodegenSupport.EntityFieldInfo fi : CodegenSupport.inspectEntityFields(parentEntity)) {
            if (fi.scalarMappable) continue;
            RelationKind kind;
            PsiClass childEntity;
            if (InheritanceUtil.isInheritor(fi.psiType, "java.lang.Iterable")) {
                kind = RelationKind.COLLECTION;
                PsiType elem = PsiUtil.substituteTypeParameter(fi.psiType, "java.lang.Iterable", 0, false);
                childEntity = PsiUtil.resolveClassInType(elem);
            } else {
                kind = RelationKind.ASSOCIATION;
                childEntity = PsiUtil.resolveClassInType(fi.psiType);
            }
            if (!CodegenSupport.isProjectEntityClass(childEntity)) continue;
            if (childEntity.equals(parentEntity)) continue;

            LocalSchemaModel.SchemaTable childSchemaTable = CodegenSupport.resolveTableForEntity(childEntity, schema);
            String childTable = childSchemaTable != null ? childSchemaTable.name : CodegenSupport.inferTableName(childEntity);
            List<ColumnMapping> childCols = buildColumnMappings(childEntity, childSchemaTable);
            if (childCols.isEmpty()) continue;

            String[] joinPair = resolveUniqueJoinKey(
                    kind, parentEntity, childEntity,
                    parentTable, childTable,
                    parentSchemaTable, childSchemaTable,
                    parentCols, childCols);
            if (joinPair == null) continue;

            out.add(new JoinRelationship(parentEntity, childEntity, fi.field, kind,
                    parentTable, childTable, joinPair[0], joinPair[1], parentCols, childCols));
        }
        return out;
    }

    /**
     * Plans a JOIN query (flat association/collection or JSON aggregation) for a mapper interface.
     * If {@code relationFieldName} is null, selects the sole joinable relationship (failing closed if multiple exist).
     */
    @NotNull
    public static GenerationPlan planJoinQuery(@NotNull PsiClass mapperInterface,
                                               @NotNull JoinMode mode,
                                               @Nullable String relationFieldName,
                                               @Nullable MyBatisSettingsState.PaginationDialect dialectOverride) {
        String title = mode == JoinMode.JSON_AGGREGATION
                ? "Generate MyBatis JSON aggregation JOIN query"
                : "Generate MyBatis JOIN query";

        if (!MapperXmlSupport.isMappableInterface(mapperInterface) || CodegenSupport.hasPsiErrors(mapperInterface)) {
            return GenerationPlan.refused(title, "Target mapper interface is invalid or ambiguous");
        }
        XmlTag mapperRoot = MapperXmlSupport.uniqueMapperRoot(mapperInterface);
        if (mapperRoot == null || CodegenSupport.hasPsiErrors(mapperRoot)) {
            return GenerationPlan.refused(title, "Mapper requires a single valid XML file");
        }
        String namespace = mapperInterface.getQualifiedName();
        if (namespace == null) {
            return GenerationPlan.refused(title, "Mapper interface has no qualified name");
        }

        List<JoinRelationship> all = discoverRelationships(mapperInterface);
        if (all.isEmpty()) {
            return GenerationPlan.refused(title,
                    "No unambiguously joinable association/collection relationship found (check entity fields and FK columns)");
        }

        JoinRelationship rel = null;
        if (relationFieldName != null && !relationFieldName.isBlank()) {
            for (JoinRelationship r : all) {
                if (relationFieldName.equals(r.relationField.getName())) {
                    rel = r;
                    break;
                }
            }
            if (rel == null) {
                return GenerationPlan.refused(title,
                        "Relationship field '" + relationFieldName + "' could not be resolved with an unambiguous join key");
            }
        } else if (all.size() == 1) {
            rel = all.get(0);
        } else {
            return GenerationPlan.refused(title,
                    "Multiple joinable relationships exist on " + all.get(0).parentEntity.getName()
                            + "; specify target relation field explicitly");
        }

        return mode == JoinMode.FLAT
                ? buildFlatJoinPlan(title, mapperInterface, mapperRoot, namespace, rel)
                : buildJsonJoinPlan(title, mapperInterface, mapperRoot, namespace, rel, dialectOverride);
    }

    @NotNull
    private static GenerationPlan buildFlatJoinPlan(@NotNull String title,
                                                    @NotNull PsiClass mapperInterface,
                                                    @NotNull XmlTag mapperRoot,
                                                    @NotNull String namespace,
                                                    @NotNull JoinRelationship rel) {
        Project project = mapperInterface.getProject();
        String relCap = CodegenSupport.toPascalCase(rel.relationField.getName());
        String parentSimple = rel.parentEntity.getName();
        String parentFqn = rel.parentEntity.getQualifiedName();
        String childFqn = rel.childEntity.getQualifiedName();
        if (parentSimple == null || parentFqn == null || childFqn == null) {
            return GenerationPlan.refused(title, "Entity classes must have qualified names");
        }

        String methodName = "select" + parentSimple + "With" + relCap;
        String resultMapId = Character.toLowerCase(parentSimple.charAt(0)) + parentSimple.substring(1)
                + "With" + relCap + "ResultMap";

        if (mapperInterface.findMethodsByName(methodName, true).length > 0
                || MapperXmlSupport.containsStatement(project, namespace, methodName)
                || CodegenSupport.xmlHasElementId(mapperRoot, methodName)) {
            return GenerationPlan.refused(title, "Method or statement '" + methodName + "' already exists");
        }
        if (CodegenSupport.xmlHasElementId(mapperRoot, resultMapId)) {
            return GenerationPlan.refused(title, "XML <resultMap id=\"" + resultMapId + "\"> already exists");
        }

        VirtualFile javaVf = mapperInterface.getContainingFile().getVirtualFile();
        VirtualFile xmlVf = mapperRoot.getContainingFile().getVirtualFile();
        if (javaVf == null || xmlVf == null) {
            return GenerationPlan.refused(title, "Mapper Java/XML files must be backed by VirtualFiles");
        }

        String pAlias = "p";
        String cAlias = "c";
        String childPrefix = CodegenSupport.toSnakeCase(rel.relationField.getName()) + "_";

        // Build SELECT column list with collision-free prefixes for child columns
        StringBuilder selectCols = new StringBuilder();
        for (int i = 0; i < rel.parentColumns.size(); i++) {
            if (i > 0) selectCols.append(", ");
            selectCols.append(pAlias).append('.').append(rel.parentColumns.get(i).columnName);
        }
        for (ColumnMapping cc : rel.childColumns) {
            selectCols.append(", ").append(cAlias).append('.').append(cc.columnName)
                    .append(" AS ").append(childPrefix).append(cc.columnName);
        }

        // Build <resultMap> with <association> or <collection> using columnPrefix
        StringBuilder rm = new StringBuilder();
        rm.append("<resultMap id=\"").append(resultMapId).append("\" type=\"").append(parentFqn).append("\">\n");
        appendColumnMappings(rm, "    ", rel.parentColumns);
        if (rel.kind == RelationKind.ASSOCIATION) {
            rm.append("    <association property=\"").append(rel.relationField.getName())
                    .append("\" javaType=\"").append(childFqn)
                    .append("\" columnPrefix=\"").append(childPrefix).append("\">\n");
            appendColumnMappings(rm, "        ", rel.childColumns);
            rm.append("    </association>\n");
        } else {
            rm.append("    <collection property=\"").append(rel.relationField.getName())
                    .append("\" ofType=\"").append(childFqn)
                    .append("\" columnPrefix=\"").append(childPrefix).append("\">\n");
            appendColumnMappings(rm, "        ", rel.childColumns);
            rm.append("    </collection>\n");
        }
        rm.append("</resultMap>");

        String selectXml = "<select id=\"" + methodName + "\" resultMap=\"" + resultMapId + "\">\n"
                + "SELECT " + selectCols + "\n"
                + "FROM " + rel.parentTable + " " + pAlias + "\n"
                + "LEFT JOIN " + rel.childTable + " " + cAlias + " ON "
                + cAlias + "." + rel.childJoinColumn + " = " + pAlias + "." + rel.parentJoinColumn + "\n"
                + "</select>";

        Set<String> imports = new LinkedHashSet<>();
        imports.add("java.util.List");
        imports.add(parentFqn);
        String methodDecl = "List<" + parentSimple + "> " + methodName + "();";

        String beforeJava = mapperInterface.getContainingFile().getText();
        String afterJava = CodegenSupport.previewJavaAddMethods(
                mapperInterface, Collections.singletonList(methodDecl), imports);
        String beforeXml = mapperRoot.getContainingFile().getText();
        String afterXml = CodegenSupport.previewXmlAppendTags(mapperRoot, Arrays.asList(rm.toString(), selectXml));

        if (afterJava == null || afterXml == null) {
            return GenerationPlan.refused(title, "Failed to compute diff preview");
        }

        List<GenerationPlan.FileChange> changes = Arrays.asList(
                GenerationPlan.FileChange.modifyFile(javaVf, beforeJava, afterJava,
                        "Add JOIN method " + methodName + "()"),
                GenerationPlan.FileChange.modifyFile(xmlVf, beforeXml, afterXml,
                        "Add <resultMap id=\"" + resultMapId + "\"> and LEFT JOIN <select>")
        );
        return GenerationPlan.ready(
                title,
                "Generate flat LEFT JOIN (" + rel.kind.name().toLowerCase(Locale.ROOT) + ") between '"
                        + rel.parentTable + "' and '" + rel.childTable + "'",
                changes, Collections.emptyList());
    }

    @NotNull
    private static GenerationPlan buildJsonJoinPlan(@NotNull String title,
                                                    @NotNull PsiClass mapperInterface,
                                                    @NotNull XmlTag mapperRoot,
                                                    @NotNull String namespace,
                                                    @NotNull JoinRelationship rel,
                                                    @Nullable MyBatisSettingsState.PaginationDialect dialectOverride) {
        Project project = mapperInterface.getProject();
        MyBatisSettingsState.PaginationDialect dialect = dialectOverride != null
                ? dialectOverride
                : MyBatisSettingsState.getInstance().paginationDialect;
        if (dialect == null) dialect = MyBatisSettingsState.PaginationDialect.MYSQL;

        String relCap = CodegenSupport.toPascalCase(rel.relationField.getName());
        String parentSimple = rel.parentEntity.getName();
        if (parentSimple == null) {
            return GenerationPlan.refused(title, "Parent entity has no class name");
        }

        String methodName = "select" + parentSimple + "With" + relCap + "Json";
        String dtoSimple = parentSimple + "With" + relCap + "JsonView";
        String resultMapId = Character.toLowerCase(dtoSimple.charAt(0)) + dtoSimple.substring(1) + "ResultMap";

        if (mapperInterface.findMethodsByName(methodName, true).length > 0
                || MapperXmlSupport.containsStatement(project, namespace, methodName)
                || CodegenSupport.xmlHasElementId(mapperRoot, methodName)) {
            return GenerationPlan.refused(title, "Method or statement '" + methodName + "' already exists");
        }
        if (CodegenSupport.xmlHasElementId(mapperRoot, resultMapId)) {
            return GenerationPlan.refused(title, "XML <resultMap id=\"" + resultMapId + "\"> already exists");
        }

        PsiDirectory targetDir = mapperInterface.getContainingFile().getContainingDirectory();
        String pkg = mapperInterface.getContainingFile() instanceof PsiJavaFile
                ? ((PsiJavaFile) mapperInterface.getContainingFile()).getPackageName() : "";
        if (targetDir == null) {
            return GenerationPlan.refused(title, "Cannot resolve directory for JSON view DTO");
        }
        String dtoFileName = dtoSimple + ".java";
        if (targetDir.findFile(dtoFileName) != null || targetDir.getVirtualFile().findChild(dtoFileName) != null) {
            return GenerationPlan.refused(title, "Refusing to overwrite existing DTO file: " + dtoFileName);
        }

        VirtualFile javaVf = mapperInterface.getContainingFile().getVirtualFile();
        VirtualFile xmlVf = mapperRoot.getContainingFile().getVirtualFile();
        if (javaVf == null || xmlVf == null) {
            return GenerationPlan.refused(title, "Mapper Java/XML files must be backed by VirtualFiles");
        }

        String pAlias = "p";
        String cAlias = "c";
        String jsonProp = rel.relationField.getName() + "Json";
        String jsonCol = CodegenSupport.toSnakeCase(rel.relationField.getName()) + "_json";
        String dtoFqn = pkg.isEmpty() ? dtoSimple : pkg + "." + dtoSimple;

        // Build dialect-aware JSON aggregation expression
        String jsonExpr = buildJsonAggExpression(rel, cAlias, dialect);

        StringBuilder selectCols = new StringBuilder();
        StringBuilder groupByCols = new StringBuilder();
        for (int i = 0; i < rel.parentColumns.size(); i++) {
            if (i > 0) {
                selectCols.append(", ");
                groupByCols.append(", ");
            }
            String qualified = pAlias + "." + rel.parentColumns.get(i).columnName;
            selectCols.append(qualified);
            groupByCols.append(qualified);
        }
        selectCols.append(",\n    ").append(jsonExpr).append(" AS ").append(jsonCol);

        StringBuilder selectXml = new StringBuilder();
        selectXml.append("<select id=\"").append(methodName).append("\" resultMap=\"").append(resultMapId).append("\">\n");
        selectXml.append("SELECT ").append(selectCols).append('\n');
        selectXml.append("FROM ").append(rel.parentTable).append(' ').append(pAlias).append('\n');
        selectXml.append("LEFT JOIN ").append(rel.childTable).append(' ').append(cAlias)
                .append(" ON ").append(cAlias).append('.').append(rel.childJoinColumn)
                .append(" = ").append(pAlias).append('.').append(rel.parentJoinColumn).append('\n');
        if (rel.kind == RelationKind.COLLECTION) {
            selectXml.append("GROUP BY ").append(groupByCols).append('\n');
        }
        selectXml.append("</select>");

        StringBuilder rm = new StringBuilder();
        rm.append("<resultMap id=\"").append(resultMapId).append("\" type=\"").append(dtoFqn).append("\">\n");
        appendColumnMappings(rm, "    ", rel.parentColumns);
        rm.append("    <result property=\"").append(jsonProp).append("\" column=\"").append(jsonCol).append("\"/>\n");
        rm.append("</resultMap>");

        String dtoSource = renderJsonViewDto(pkg, dtoSimple, rel.parentColumns, jsonProp);

        Set<String> imports = new LinkedHashSet<>();
        imports.add("java.util.List");
        if (!pkg.isEmpty()) imports.add(dtoFqn);
        String methodDecl = "List<" + dtoSimple + "> " + methodName + "();";

        String beforeJava = mapperInterface.getContainingFile().getText();
        String afterJava = CodegenSupport.previewJavaAddMethods(
                mapperInterface, Collections.singletonList(methodDecl), imports);
        String beforeXml = mapperRoot.getContainingFile().getText();
        String afterXml = CodegenSupport.previewXmlAppendTags(mapperRoot, Arrays.asList(rm.toString(), selectXml.toString()));

        if (afterJava == null || afterXml == null) {
            return GenerationPlan.refused(title, "Failed to compute diff preview");
        }

        List<GenerationPlan.FileChange> changes = Arrays.asList(
                GenerationPlan.FileChange.createFile(targetDir, dtoFileName, dtoSource,
                        "Create JSON view DTO " + dtoSimple),
                GenerationPlan.FileChange.modifyFile(javaVf, beforeJava, afterJava,
                        "Add JSON aggregation JOIN method " + methodName + "()"),
                GenerationPlan.FileChange.modifyFile(xmlVf, beforeXml, afterXml,
                        "Add <resultMap id=\"" + resultMapId + "\"> and JSON aggregation <select>")
        );
        return GenerationPlan.ready(
                title,
                "Generate " + dialect.name() + " JSON aggregation JOIN between '"
                        + rel.parentTable + "' and '" + rel.childTable + "'",
                changes, Collections.emptyList());
    }

    @NotNull
    private static String buildJsonAggExpression(@NotNull JoinRelationship rel,
                                                 @NotNull String cAlias,
                                                 @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        String childPkCol = rel.childJoinColumn;
        for (ColumnMapping cc : rel.childColumns) {
            if (cc.primaryKey) {
                childPkCol = cc.columnName;
                break;
            }
        }

        if (dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL) {
            StringBuilder obj = new StringBuilder("json_build_object(");
            for (int i = 0; i < rel.childColumns.size(); i++) {
                if (i > 0) obj.append(", ");
                ColumnMapping cc = rel.childColumns.get(i);
                obj.append('\'').append(cc.propertyName).append("', ").append(cAlias).append('.').append(cc.columnName);
            }
            obj.append(')');
            if (rel.kind == RelationKind.COLLECTION) {
                return "COALESCE(json_agg(" + obj + ") FILTER (WHERE " + cAlias + "." + childPkCol + " IS NOT NULL), '[]'::json)";
            }
            return "CASE WHEN " + cAlias + "." + childPkCol + " IS NULL THEN NULL ELSE " + obj + " END";
        }

        if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE
                || dialect == MyBatisSettingsState.PaginationDialect.SQL_STANDARD) {
            StringBuilder obj = new StringBuilder("JSON_OBJECT(");
            for (int i = 0; i < rel.childColumns.size(); i++) {
                if (i > 0) obj.append(", ");
                ColumnMapping cc = rel.childColumns.get(i);
                obj.append('\'').append(cc.propertyName).append("' VALUE ").append(cAlias).append('.').append(cc.columnName);
            }
            obj.append(')');
            if (rel.kind == RelationKind.COLLECTION) {
                return "JSON_ARRAYAGG(" + obj + ")";
            }
            return obj.toString();
        }

        // MYSQL default
        StringBuilder obj = new StringBuilder("JSON_OBJECT(");
        for (int i = 0; i < rel.childColumns.size(); i++) {
            if (i > 0) obj.append(", ");
            ColumnMapping cc = rel.childColumns.get(i);
            obj.append('\'').append(cc.propertyName).append("', ").append(cAlias).append('.').append(cc.columnName);
        }
        obj.append(')');
        if (rel.kind == RelationKind.COLLECTION) {
            return "JSON_ARRAYAGG(" + obj + ")";
        }
        return "CASE WHEN " + cAlias + "." + childPkCol + " IS NULL THEN NULL ELSE " + obj + " END";
    }

    @NotNull
    private static String renderJsonViewDto(@NotNull String pkg,
                                            @NotNull String simpleName,
                                            @NotNull List<ColumnMapping> parentCols,
                                            @NotNull String jsonProp) {
        StringBuilder sb = new StringBuilder();
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        Set<String> imports = new TreeSet<>();
        for (ColumnMapping cm : parentCols) {
            if (cm.importFqn != null) imports.add(cm.importFqn);
        }
        if (!imports.isEmpty()) {
            for (String imp : imports) sb.append("import ").append(imp).append(";\n");
            sb.append('\n');
        }
        sb.append("public class ").append(simpleName).append(" {\n");
        for (ColumnMapping cm : parentCols) {
            sb.append("    private ").append(cm.javaTypeSimple).append(' ').append(cm.propertyName).append(";\n");
        }
        sb.append("    private String ").append(jsonProp).append(";\n");

        for (ColumnMapping cm : parentCols) {
            String cap = Character.toUpperCase(cm.propertyName.charAt(0)) + cm.propertyName.substring(1);
            sb.append("\n    public ").append(cm.javaTypeSimple).append(" get").append(cap).append("() {\n")
                    .append("        return ").append(cm.propertyName).append(";\n    }\n");
            sb.append("\n    public void set").append(cap).append("(").append(cm.javaTypeSimple)
                    .append(' ').append(cm.propertyName).append(") {\n")
                    .append("        this.").append(cm.propertyName).append(" = ").append(cm.propertyName).append(";\n    }\n");
        }
        String jsonCap = Character.toUpperCase(jsonProp.charAt(0)) + jsonProp.substring(1);
        sb.append("\n    public String get").append(jsonCap).append("() {\n")
                .append("        return ").append(jsonProp).append(";\n    }\n");
        sb.append("\n    public void set").append(jsonCap).append("(String ").append(jsonProp).append(") {\n")
                .append("        this.").append(jsonProp).append(" = ").append(jsonProp).append(";\n    }\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static void appendColumnMappings(@NotNull StringBuilder rm,
                                             @NotNull String indent,
                                             @NotNull List<ColumnMapping> cols) {
        for (ColumnMapping cm : cols) {
            if (cm.primaryKey) {
                rm.append(indent).append("<id property=\"").append(cm.propertyName)
                        .append("\" column=\"").append(cm.columnName).append("\"/>\n");
            }
        }
        for (ColumnMapping cm : cols) {
            if (!cm.primaryKey) {
                rm.append(indent).append("<result property=\"").append(cm.propertyName)
                        .append("\" column=\"").append(cm.columnName).append("\"/>\n");
            }
        }
    }

    /**
     * Resolves {@code [parentJoinColumn, childJoinColumn]} strictly from explicit DDL foreign keys
     * or unique FK naming conventions. Returns null if unresolved or ambiguous.
     */
    @Nullable
    private static String[] resolveUniqueJoinKey(@NotNull RelationKind kind,
                                                 @NotNull PsiClass parentEntity,
                                                 @NotNull PsiClass childEntity,
                                                 @NotNull String parentTable,
                                                 @NotNull String childTable,
                                                 @Nullable LocalSchemaModel.SchemaTable parentSchema,
                                                 @Nullable LocalSchemaModel.SchemaTable childSchema,
                                                 @NotNull List<ColumnMapping> parentCols,
                                                 @NotNull List<ColumnMapping> childCols) {
        String normParent = LocalSchemaModel.normalizeIdentifier(parentTable);
        String normChild = LocalSchemaModel.normalizeIdentifier(childTable);

        // 1. Explicit DDL FOREIGN KEY constraints (highest confidence)
        List<String[]> fkMatches = new ArrayList<>();
        if (childSchema != null && !childSchema.duplicateDefinition) {
            for (LocalSchemaModel.ForeignKey fk : childSchema.foreignKeys) {
                if (fk.normalizedReferencedTable.equals(normParent)) {
                    fkMatches.add(new String[]{fk.referencedColumn, fk.columnName});
                }
            }
        }
        if (parentSchema != null && !parentSchema.duplicateDefinition) {
            for (LocalSchemaModel.ForeignKey fk : parentSchema.foreignKeys) {
                if (fk.normalizedReferencedTable.equals(normChild)) {
                    fkMatches.add(new String[]{fk.columnName, fk.referencedColumn});
                }
            }
        }
        if (fkMatches.size() == 1) return fkMatches.get(0);
        if (fkMatches.size() > 1) return null; // ambiguous multiple FKs between same tables

        // 2. Unique naming convention fallback:
        //    For COLLECTION (1:N): child has <parent>_id -> parent PK
        //    For ASSOCIATION (N:1): parent has <child>_id -> child PK
        if (kind == RelationKind.COLLECTION) {
            String parentPk = findUniquePkColumn(parentCols);
            if (parentPk == null) return null;
            Set<String> expectedFkNames = candidateFkColumnNames(parentEntity, parentTable);
            List<String> matches = findMatchingColumns(childCols, childSchema, expectedFkNames);
            if (matches.size() == 1) {
                return new String[]{parentPk, matches.get(0)};
            }
        } else {
            String childPk = findUniquePkColumn(childCols);
            if (childPk == null) return null;
            Set<String> expectedFkNames = candidateFkColumnNames(childEntity, childTable);
            List<String> matches = findMatchingColumns(parentCols, parentSchema, expectedFkNames);
            if (matches.size() == 1) {
                return new String[]{matches.get(0), childPk};
            }
        }
        return null;
    }

    @NotNull
    private static Set<String> candidateFkColumnNames(@NotNull PsiClass targetEntity, @NotNull String targetTable) {
        Set<String> names = new LinkedHashSet<>();
        String simple = targetEntity.getName();
        if (simple != null) {
            names.add(LocalSchemaModel.normalizeIdentifier(CodegenSupport.toSnakeCase(simple) + "_id"));
        }
        String normTable = LocalSchemaModel.normalizeIdentifier(targetTable);
        names.add(normTable + "_id");
        if (normTable.endsWith("s") && normTable.length() > 1) {
            names.add(normTable.substring(0, normTable.length() - 1) + "_id");
        }
        if (normTable.startsWith("t_") && normTable.length() > 2) {
            String unprefixed = normTable.substring(2);
            names.add(unprefixed + "_id");
            if (unprefixed.endsWith("s") && unprefixed.length() > 1) {
                names.add(unprefixed.substring(0, unprefixed.length() - 1) + "_id");
            }
        }
        return names;
    }

    @NotNull
    private static List<String> findMatchingColumns(@NotNull List<ColumnMapping> cols,
                                                    @Nullable LocalSchemaModel.SchemaTable schemaTable,
                                                    @NotNull Set<String> expectedNormNames) {
        List<String> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ColumnMapping cm : cols) {
            String norm = LocalSchemaModel.normalizeIdentifier(cm.columnName);
            if (expectedNormNames.contains(norm) && seen.add(norm)) {
                found.add(cm.columnName);
            }
        }
        if (schemaTable != null && !schemaTable.duplicateDefinition) {
            for (LocalSchemaModel.SchemaColumn sc : schemaTable.allColumns()) {
                if (expectedNormNames.contains(sc.normalizedName) && seen.add(sc.normalizedName)) {
                    found.add(sc.name);
                }
            }
        }
        return found;
    }

    @Nullable
    private static String findUniquePkColumn(@NotNull List<ColumnMapping> cols) {
        String pk = null;
        for (ColumnMapping cm : cols) {
            if (cm.primaryKey) {
                if (pk != null) return null; // composite PK -> fail closed
                pk = cm.columnName;
            }
        }
        return pk;
    }

    @NotNull
    private static List<ColumnMapping> buildColumnMappings(@NotNull PsiClass entity,
                                                           @Nullable LocalSchemaModel.SchemaTable schemaTable) {
        List<ColumnMapping> out = new ArrayList<>();
        for (CodegenSupport.EntityFieldInfo fi : CodegenSupport.inspectEntityFields(entity)) {
            if (!fi.scalarMappable) continue;
            String colName = fi.columnName;
            boolean pk = fi.primaryKey;
            if (schemaTable != null) {
                LocalSchemaModel.SchemaColumn sc = schemaTable.findColumn(colName);
                if (sc != null) {
                    colName = sc.name;
                    pk = pk || sc.primaryKey;
                }
            }
            String boxedCanonical = CodegenSupport.boxedCanonicalName(fi.psiType);
            String simple = boxedCanonical.contains(".")
                    ? boxedCanonical.substring(boxedCanonical.lastIndexOf('.') + 1)
                    : fi.psiType.getPresentableText();
            String imp = (!boxedCanonical.startsWith("java.lang.") && boxedCanonical.contains("."))
                    ? boxedCanonical : null;
            out.add(new ColumnMapping(fi.fieldName, colName, simple, imp, pk));
        }
        return out;
    }
}
