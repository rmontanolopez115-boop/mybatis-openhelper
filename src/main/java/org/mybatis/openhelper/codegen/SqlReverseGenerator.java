package org.mybatis.openhelper.codegen;

import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.sql.DynamicSqlExpander;
import org.mybatis.openhelper.sql.LocalSchemaIndex;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.SqlAnalyzer;
import org.mybatis.openhelper.sql.SqlLexer;

import java.util.*;

/**
 * Reverse-generates MyBatis mapper methods, XML statements, {@code <resultMap>} definitions,
 * and Java model classes from SQL statements using local DDL schema inference.
 * Always produces a dry-run {@link GenerationPlan} and never blindly overwrites existing files or IDs.
 */
public final class SqlReverseGenerator {
    public static final class ProjectedField {
        public final String columnName;
        public final String propertyName;
        public final CodegenSupport.JavaTypeSpec javaType;
        public final boolean primaryKey;
        public final @Nullable String comment;

        public ProjectedField(@NotNull String columnName, @NotNull String propertyName,
                              @NotNull CodegenSupport.JavaTypeSpec javaType,
                              boolean primaryKey, @Nullable String comment) {
            this.columnName = columnName;
            this.propertyName = propertyName;
            this.javaType = javaType;
            this.primaryKey = primaryKey;
            this.comment = comment;
        }
    }

    public static final class InferredParam {
        public final String name;
        public final CodegenSupport.JavaTypeSpec javaType;
        public final boolean guessedType;

        public InferredParam(@NotNull String name, @NotNull CodegenSupport.JavaTypeSpec javaType, boolean guessedType) {
            this.name = name;
            this.javaType = javaType;
            this.guessedType = guessedType;
        }
    }

    private static final class RewrittenSql {
        final String mybatisSql;
        final List<InferredParam> params;

        RewrittenSql(String mybatisSql, List<InferredParam> params) {
            this.mybatisSql = mybatisSql;
            this.params = params;
        }
    }

    private SqlReverseGenerator() {}

    /**
     * Extracts the selected SQL text or the single top-level SQL statement enclosing the editor caret.
     */
    @Nullable
    public static String extractSqlAtCaretOrSelection(@NotNull PsiFile file, @Nullable Editor editor) {
        String fullText = file.getText();
        if (fullText == null || fullText.isBlank()) return null;
        if (editor != null && editor.getSelectionModel().hasSelection()) {
            String sel = editor.getSelectionModel().getSelectedText();
            if (sel != null && !sel.isBlank()) return sel.trim();
        }
        int caret = editor != null ? editor.getCaretModel().getOffset() : 0;
        List<int[]> ranges = splitStatementRanges(fullText);
        for (int[] r : ranges) {
            if (caret >= r[0] && caret <= r[1]) {
                String stmt = fullText.substring(r[0], r[1]).trim();
                if (!stmt.isEmpty()) return stmt;
            }
        }
        if (ranges.size() == 1) {
            String stmt = fullText.substring(ranges.get(0)[0], ranges.get(0)[1]).trim();
            return stmt.isEmpty() ? null : stmt;
        }
        return null;
    }

    /**
     * Attempts to find a unique target mapper interface in the project matching the SQL's primary table
     * (or the sole mapper interface in the project when unambiguous). Returns null if ambiguous or none found.
     */
    @Nullable
    public static PsiClass findUniqueTargetMapper(@NotNull Project project, @NotNull String rawSql) {
        SqlAnalyzer.AnalysisResult analysis = analyzeRawSql(rawSql);
        if (analysis == null) return null;

        List<XmlTag> allRoots = MapperXmlSupport.allMapperRoots(project);
        Map<String, PsiClass> mappersByNs = new LinkedHashMap<>();
        for (XmlTag root : allRoots) {
            String ns = root.getAttributeValue("namespace");
            if (ns == null || ns.isBlank()) continue;
            if (MapperXmlSupport.mapperRoots(project, ns.trim()).size() != 1) continue;
            PsiClass cls = MapperXmlSupport.findMapper(project, ns.trim());
            if (cls != null && MapperXmlSupport.isMappableInterface(cls)) {
                mappersByNs.put(ns.trim(), cls);
            }
        }
        if (mappersByNs.isEmpty()) return null;
        if (mappersByNs.size() == 1) return mappersByNs.values().iterator().next();

        if (!analysis.tableRefs.isEmpty()) {
            String primaryTable = analysis.tableRefs.get(0).tableName;
            String expectedEntity = CodegenSupport.toPascalCase(primaryTable);
            String singularEntity = expectedEntity.endsWith("s") && expectedEntity.length() > 1
                    ? expectedEntity.substring(0, expectedEntity.length() - 1) : expectedEntity;

            List<PsiClass> matched = new ArrayList<>();
            for (PsiClass mapper : mappersByNs.values()) {
                String mName = mapper.getName();
                if (mName == null) continue;
                if (mName.equalsIgnoreCase(expectedEntity + "Mapper")
                        || mName.equalsIgnoreCase(singularEntity + "Mapper")
                        || mName.equalsIgnoreCase(expectedEntity + "Dao")
                        || mName.equalsIgnoreCase(singularEntity + "Dao")) {
                    matched.add(mapper);
                    continue;
                }
                PsiClass entity = CodegenSupport.resolveTargetEntityForMapper(mapper);
                if (entity != null) {
                    String entityTable = CodegenSupport.inferTableName(entity);
                    if (LocalSchemaModel.normalizeIdentifier(entityTable)
                            .equals(LocalSchemaModel.normalizeIdentifier(primaryTable))) {
                        matched.add(mapper);
                    }
                }
            }
            if (matched.size() == 1) return matched.get(0);
        }
        return null;
    }

    public static boolean canPlanFromSql(@NotNull Project project,
                                         @Nullable String rawSql,
                                         @Nullable PsiClass targetMapper) {
        if (rawSql == null || targetMapper == null) return false;
        String trimmed = stripTrailingSemicolon(rawSql.trim());
        if (trimmed.isEmpty() || containsMultipleStatements(trimmed)) return false;
        if (!MapperXmlSupport.isMappableInterface(targetMapper) || CodegenSupport.hasPsiErrors(targetMapper)) {
            return false;
        }
        XmlTag mapperRoot = MapperXmlSupport.uniqueMapperRoot(targetMapper);
        String namespace = targetMapper.getQualifiedName();
        if (mapperRoot == null || namespace == null || CodegenSupport.hasPsiErrors(mapperRoot)) return false;

        SqlAnalyzer.AnalysisResult analysis = analyzeRawSql(trimmed);
        if (analysis == null || analysis.hasUnclosedLexical
                || analysis.statementKind == SqlAnalyzer.StatementKind.UNKNOWN
                || analysis.hasDynamicProjection) {
            return false;
        }
        String methodName = defaultMethodName(analysis);
        if (!isValidJavaIdentifier(methodName)
                || targetMapper.findMethodsByName(methodName, true).length > 0
                || MapperXmlSupport.containsStatement(project, namespace, methodName)
                || CodegenSupport.xmlHasElementId(mapperRoot, methodName)) {
            return false;
        }
        if (analysis.statementKind == SqlAnalyzer.StatementKind.SELECT) {
            LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(project);
            ProjectionExtraction proj = extractProjections(trimmed, analysis, schema);
            if (proj.refusalReason != null) return false;
            if (!proj.singleScalarCount) {
                PsiDirectory dir = targetMapper.getContainingFile().getContainingDirectory();
                if (dir == null) return false;
                String modelSimple = defaultModelName(methodName, analysis);
                String modelFile = modelSimple + ".java";
                String rmId = Character.toLowerCase(modelSimple.charAt(0)) + modelSimple.substring(1) + "ResultMap";
                if (!isValidJavaIdentifier(modelSimple)
                        || dir.findFile(modelFile) != null
                        || dir.getVirtualFile().findChild(modelFile) != null
                        || CodegenSupport.xmlHasElementId(mapperRoot, rmId)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean canPlanFromSelect(@Nullable XmlTag selectTag) {
        if (!MapperXmlSupport.isMapperTag(selectTag) || !"select".equals(selectTag.getName())) {
            return false;
        }
        XmlTag mapperRoot = selectTag.getParentTag();
        if (!MapperXmlSupport.isMapper(mapperRoot) || CodegenSupport.hasPsiErrors(mapperRoot)) return false;
        String existingRm = selectTag.getAttributeValue("resultMap");
        if (existingRm != null && !existingRm.isBlank()) return false;
        String selectId = selectTag.getAttributeValue("id");
        String namespace = mapperRoot.getAttributeValue("namespace");
        if (selectId == null || selectId.isBlank() || namespace == null || namespace.isBlank()) return false;

        Project project = selectTag.getProject();
        PsiClass mapperClass = MapperXmlSupport.findMapper(project, namespace.trim());
        if (mapperClass == null || !(mapperClass.getContainingFile() instanceof PsiJavaFile)) return false;
        PsiDirectory dir = mapperClass.getContainingFile().getContainingDirectory();
        if (dir == null) return false;
        String modelSimple = CodegenSupport.toPascalCase(selectId) + "Result";
        String modelFile = modelSimple + ".java";
        String rmId = selectId + "ResultMap";
        if (!isValidJavaIdentifier(modelSimple)
                || dir.findFile(modelFile) != null
                || dir.getVirtualFile().findChild(modelFile) != null
                || CodegenSupport.xmlHasElementId(mapperRoot, rmId)) {
            return false;
        }
        DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(selectTag);
        if (expanded.hasUnresolvedInclude || expanded.hasAmbiguousInclude) return false;
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
        if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT || analysis.hasDynamicProjection
                || analysis.hasUnclosedLexical) {
            return false;
        }
        ProjectionExtraction proj = extractProjections(expanded.sql, analysis, LocalSchemaIndex.getSchema(project));
        return proj.refusalReason == null && !proj.singleScalarCount && !proj.fields.isEmpty();
    }

    /**
     * Plans reverse generation from a SQL statement into a target mapper interface + mapper XML,
     * plus a new Java model class and {@code <resultMap>} for projection SELECT queries.
     */
    @NotNull
    public static GenerationPlan planFromSql(@NotNull Project project,
                                             @NotNull String rawSql,
                                             @NotNull PsiClass targetMapper,
                                             @Nullable String methodNameOverride,
                                             @Nullable String modelClassNameOverride) {
        String title = "Generate MyBatis code from SQL";
        String trimmed = stripTrailingSemicolon(rawSql.trim());
        if (trimmed.isEmpty()) {
            return GenerationPlan.refused(title, "SQL statement is empty");
        }
        if (containsMultipleStatements(trimmed)) {
            return GenerationPlan.refused(title, "Select a single SQL statement (multiple statements are not supported)");
        }
        if (!MapperXmlSupport.isMappableInterface(targetMapper) || CodegenSupport.hasPsiErrors(targetMapper)) {
            return GenerationPlan.refused(title, "Target mapper interface is invalid or ambiguous");
        }
        XmlTag mapperRoot = MapperXmlSupport.uniqueMapperRoot(targetMapper);
        if (mapperRoot == null || CodegenSupport.hasPsiErrors(mapperRoot)) {
            return GenerationPlan.refused(title, "Target mapper requires a single valid mapper XML file");
        }
        String namespace = targetMapper.getQualifiedName();
        if (namespace == null) {
            return GenerationPlan.refused(title, "Target mapper has no qualified name");
        }

        SqlAnalyzer.AnalysisResult analysis = analyzeRawSql(trimmed);
        if (analysis == null || analysis.hasUnclosedLexical) {
            return GenerationPlan.refused(title, "SQL has unclosed quotes, comments, or placeholders");
        }
        if (analysis.statementKind == SqlAnalyzer.StatementKind.UNKNOWN) {
            return GenerationPlan.refused(title, "Only SELECT, INSERT, UPDATE, and DELETE statements are supported");
        }
        if (analysis.hasDynamicProjection) {
            return GenerationPlan.refused(title, "Dynamic ${...} projections cannot be reverse-engineered safely");
        }

        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(project);
        String methodName = (methodNameOverride != null && !methodNameOverride.isBlank())
                ? methodNameOverride.trim()
                : defaultMethodName(analysis);
        if (!isValidJavaIdentifier(methodName)) {
            return GenerationPlan.refused(title, "Invalid generated method name: '" + methodName + "'");
        }
        if (targetMapper.findMethodsByName(methodName, true).length > 0
                || MapperXmlSupport.containsStatement(project, namespace, methodName)
                || CodegenSupport.xmlHasElementId(mapperRoot, methodName)) {
            return GenerationPlan.refused(title, "Method or statement '" + methodName + "' already exists");
        }

        RewrittenSql rewritten = rewritePlaceholdersAndInferParams(trimmed, analysis, schema);
        List<String> warnings = new ArrayList<>();
        for (InferredParam p : rewritten.params) {
            if (p.guessedType) {
                warnings.add("Parameter '" + p.name + "' defaulted to Object (column type not found in local DDL)");
            }
        }

        VirtualFile javaVf = targetMapper.getContainingFile().getVirtualFile();
        VirtualFile xmlVf = mapperRoot.getContainingFile().getVirtualFile();
        if (javaVf == null || xmlVf == null) {
            return GenerationPlan.refused(title, "Mapper Java/XML files must be backed by VirtualFiles");
        }

        List<GenerationPlan.FileChange> changes = new ArrayList<>();
        List<String> xmlTagsToAdd = new ArrayList<>();
        Set<String> mapperImports = new LinkedHashSet<>();

        for (InferredParam p : rewritten.params) {
            if (p.javaType.needsImport) mapperImports.add(p.javaType.fqn);
        }
        boolean useParamAnn = rewritten.params.size() > 1 && CodegenSupport.hasParamAnnotationOnClasspath(project);
        if (useParamAnn) mapperImports.add(CodegenSupport.PARAM_ANNOTATION);

        String javaReturnType;
        if (analysis.statementKind == SqlAnalyzer.StatementKind.SELECT) {
            ProjectionExtraction proj = extractProjections(trimmed, analysis, schema);
            if (proj.refusalReason != null) {
                return GenerationPlan.refused(title, proj.refusalReason);
            }
            warnings.addAll(proj.warnings);

            if (proj.singleScalarCount) {
                javaReturnType = "long";
                xmlTagsToAdd.add("<select id=\"" + methodName + "\" resultType=\"java.lang.Long\">\n"
                        + CodegenSupport.escapeXml(rewritten.mybatisSql) + "\n</select>");
            } else {
                PsiDirectory modelDir = targetMapper.getContainingFile().getContainingDirectory();
                String modelPkg = targetMapper.getContainingFile() instanceof PsiJavaFile
                        ? ((PsiJavaFile) targetMapper.getContainingFile()).getPackageName() : "";
                if (modelDir == null) {
                    return GenerationPlan.refused(title, "Cannot resolve directory for generated Java model");
                }
                String modelSimple = (modelClassNameOverride != null && !modelClassNameOverride.isBlank())
                        ? modelClassNameOverride.trim()
                        : defaultModelName(methodName, analysis);
                if (!isValidJavaIdentifier(modelSimple)) {
                    return GenerationPlan.refused(title, "Invalid generated model class name: '" + modelSimple + "'");
                }
                String modelFileName = modelSimple + ".java";
                if (modelDir.findFile(modelFileName) != null
                        || modelDir.getVirtualFile().findChild(modelFileName) != null) {
                    return GenerationPlan.refused(title, "Refusing to overwrite existing model file: " + modelFileName);
                }

                String resultMapId = Character.toLowerCase(modelSimple.charAt(0)) + modelSimple.substring(1) + "ResultMap";
                if (CodegenSupport.xmlHasElementId(mapperRoot, resultMapId)) {
                    return GenerationPlan.refused(title, "XML <resultMap id=\"" + resultMapId + "\"> already exists");
                }

                String modelFqn = modelPkg.isEmpty() ? modelSimple : modelPkg + "." + modelSimple;
                String modelSource = renderJavaModelClass(modelPkg, modelSimple, proj.fields);
                changes.add(GenerationPlan.FileChange.createFile(
                        modelDir, modelFileName, modelSource, "Create Java model " + modelSimple));

                xmlTagsToAdd.add(renderResultMapXml(resultMapId, modelFqn, proj.fields));
                xmlTagsToAdd.add("<select id=\"" + methodName + "\" resultMap=\"" + resultMapId + "\">\n"
                        + CodegenSupport.escapeXml(rewritten.mybatisSql) + "\n</select>");

                javaReturnType = "List<" + modelSimple + ">";
                mapperImports.add("java.util.List");
                if (!modelPkg.isEmpty()) mapperImports.add(modelFqn);
            }
        } else {
            javaReturnType = "int";
            String tag = analysis.statementKind.name().toLowerCase(Locale.ROOT);
            xmlTagsToAdd.add("<" + tag + " id=\"" + methodName + "\">\n"
                    + CodegenSupport.escapeXml(rewritten.mybatisSql) + "\n</" + tag + ">");
        }

        String methodDecl = buildMapperMethodDeclaration(javaReturnType, methodName, rewritten.params, useParamAnn);
        String beforeJava = targetMapper.getContainingFile().getText();
        String afterJava = CodegenSupport.previewJavaAddMethods(
                targetMapper, Collections.singletonList(methodDecl), mapperImports);
        String beforeXml = mapperRoot.getContainingFile().getText();
        String afterXml = CodegenSupport.previewXmlAppendTags(mapperRoot, xmlTagsToAdd);

        if (afterJava == null || afterXml == null) {
            return GenerationPlan.refused(title, "Failed to build Java/XML diff preview");
        }

        changes.add(GenerationPlan.FileChange.modifyFile(javaVf, beforeJava, afterJava,
                "Add mapper method " + methodName + "(...)"));
        changes.add(GenerationPlan.FileChange.modifyFile(xmlVf, beforeXml, afterXml,
                "Add XML statement" + (xmlTagsToAdd.size() > 1 ? " and <resultMap>" : "")));

        return GenerationPlan.ready(
                title,
                "Reverse-generate " + analysis.statementKind + " mapping '" + methodName + "' into " + targetMapper.getName(),
                changes, warnings);
    }

    /**
     * Plans generating a Java model class and {@code <resultMap>} directly from an existing XML {@code <select>} tag,
     * wiring {@code resultMap="..."} on the {@code <select>} safely without overwriting existing files or maps.
     */
    @NotNull
    public static GenerationPlan planResultMapAndModelFromSelect(@NotNull XmlTag selectTag,
                                                                 @Nullable String modelClassNameOverride) {
        String title = "Generate MyBatis resultMap and Java model from <select>";
        if (!MapperXmlSupport.isMapperTag(selectTag) || !"select".equals(selectTag.getName())) {
            return GenerationPlan.refused(title, "Caret must be inside a MyBatis <select> tag");
        }
        XmlTag mapperRoot = selectTag.getParentTag();
        if (!MapperXmlSupport.isMapper(mapperRoot) || CodegenSupport.hasPsiErrors(mapperRoot)) {
            return GenerationPlan.refused(title, "Enclosing XML is not a valid MyBatis <mapper>");
        }
        String existingResultMap = selectTag.getAttributeValue("resultMap");
        if (existingResultMap != null && !existingResultMap.isBlank()) {
            return GenerationPlan.refused(title, "<select> already specifies resultMap=\"" + existingResultMap + "\"");
        }
        String selectId = selectTag.getAttributeValue("id");
        if (selectId == null || selectId.isBlank()) {
            return GenerationPlan.refused(title, "<select> has no id attribute");
        }
        String namespace = mapperRoot.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank()) {
            return GenerationPlan.refused(title, "Mapper has no namespace");
        }
        Project project = selectTag.getProject();
        PsiClass mapperClass = MapperXmlSupport.findMapper(project, namespace.trim());
        if (mapperClass == null || !(mapperClass.getContainingFile() instanceof PsiJavaFile)) {
            return GenerationPlan.refused(title, "Cannot resolve unique mapper interface for namespace " + namespace);
        }

        DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(selectTag);
        if (expanded.hasUnresolvedInclude || expanded.hasAmbiguousInclude) {
            return GenerationPlan.refused(title, "Cannot infer resultMap safely with unresolved or ambiguous <include>");
        }
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
        if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT || analysis.hasDynamicProjection
                || analysis.hasUnclosedLexical) {
            return GenerationPlan.refused(title, "SQL is not a statically analyzable SELECT projection");
        }

        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(project);
        ProjectionExtraction proj = extractProjections(expanded.sql, analysis, schema);
        if (proj.refusalReason != null) {
            return GenerationPlan.refused(title, proj.refusalReason);
        }
        if (proj.singleScalarCount || proj.fields.isEmpty()) {
            return GenerationPlan.refused(title, "Scalar/empty SELECT projection does not need a resultMap and model");
        }

        PsiDirectory modelDir = mapperClass.getContainingFile().getContainingDirectory();
        String modelPkg = ((PsiJavaFile) mapperClass.getContainingFile()).getPackageName();
        if (modelDir == null) {
            return GenerationPlan.refused(title, "Cannot locate target directory for generated Java model");
        }
        String modelSimple = (modelClassNameOverride != null && !modelClassNameOverride.isBlank())
                ? modelClassNameOverride.trim()
                : CodegenSupport.toPascalCase(selectId) + "Result";
        if (!isValidJavaIdentifier(modelSimple)) {
            return GenerationPlan.refused(title, "Invalid model class name: '" + modelSimple + "'");
        }
        String modelFileName = modelSimple + ".java";
        if (modelDir.findFile(modelFileName) != null || modelDir.getVirtualFile().findChild(modelFileName) != null) {
            return GenerationPlan.refused(title, "Refusing to overwrite existing model file: " + modelFileName);
        }

        String resultMapId = selectId + "ResultMap";
        if (CodegenSupport.xmlHasElementId(mapperRoot, resultMapId)) {
            return GenerationPlan.refused(title, "XML <resultMap id=\"" + resultMapId + "\"> already exists");
        }

        VirtualFile xmlVf = mapperRoot.getContainingFile().getVirtualFile();
        if (xmlVf == null) {
            return GenerationPlan.refused(title, "Mapper XML is not backed by a VirtualFile");
        }

        String modelFqn = modelPkg.isEmpty() ? modelSimple : modelPkg + "." + modelSimple;
        String modelSource = renderJavaModelClass(modelPkg, modelSimple, proj.fields);
        String resultMapXml = renderResultMapXml(resultMapId, modelFqn, proj.fields);

        String beforeXml = mapperRoot.getContainingFile().getText();
        String afterXml = CodegenSupport.previewXmlInsertBeforeAndUpdate(
                selectTag, Collections.singletonList(resultMapXml), resultMapId, true);
        if (afterXml == null) {
            return GenerationPlan.refused(title, "Failed to compute XML diff preview");
        }

        List<GenerationPlan.FileChange> changes = Arrays.asList(
                GenerationPlan.FileChange.createFile(modelDir, modelFileName, modelSource,
                        "Create Java model " + modelSimple),
                GenerationPlan.FileChange.modifyFile(xmlVf, beforeXml, afterXml,
                        "Insert <resultMap id=\"" + resultMapId + "\"> and wire <select id=\"" + selectId + "\">")
        );
        return GenerationPlan.ready(
                title,
                "Generate " + modelSimple + " and <resultMap id=\"" + resultMapId + "\"> from <select id=\"" + selectId + "\">",
                changes, proj.warnings);
    }

    private static final class ProjectionExtraction {
        final List<ProjectedField> fields;
        final List<String> warnings;
        final boolean singleScalarCount;
        final @Nullable String refusalReason;

        ProjectionExtraction(List<ProjectedField> fields, List<String> warnings,
                             boolean singleScalarCount, @Nullable String refusalReason) {
            this.fields = fields;
            this.warnings = warnings;
            this.singleScalarCount = singleScalarCount;
            this.refusalReason = refusalReason;
        }
    }

    @NotNull
    private static ProjectionExtraction extractProjections(@NotNull String sql,
                                                           @NotNull SqlAnalyzer.AnalysisResult analysis,
                                                           @NotNull LocalSchemaModel.LocalSchema schema) {
        List<ProjectedField> fields = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> usedPropNames = new HashSet<>();

        // Check for pure single COUNT(...) scalar query
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        if (isPureCountQuery(tokens)) {
            return new ProjectionExtraction(Collections.emptyList(), warnings, true, null);
        }

        // Resolve referenced DDL tables
        List<LocalSchemaModel.SchemaTable> resolvedTables = new ArrayList<>();
        for (SqlAnalyzer.TableRef tr : analysis.tableRefs) {
            if (tr.dynamicName || SqlAnalyzer.isSystemTable(tr.qualifiedOrSimpleName())) continue;
            LocalSchemaModel.SchemaTable st = schema.findTable(tr.qualifiedOrSimpleName());
            if (st != null && !st.duplicateDefinition) {
                resolvedTables.add(st);
            }
        }
        String primaryTableNorm = !analysis.tableRefs.isEmpty()
                ? LocalSchemaModel.normalizeIdentifier(analysis.tableRefs.get(0).tableName) : null;

        // Parse SELECT item token slices so we can also inspect aggregate functions (COUNT/SUM/AVG/MAX/MIN)
        List<List<SqlLexer.Token>> rawItems = extractSelectItemTokens(tokens);
        if (rawItems.isEmpty()) {
            return new ProjectionExtraction(Collections.emptyList(), warnings, false,
                    "SELECT statement has no extractable projection items");
        }

        for (List<SqlLexer.Token> item : rawItems) {
            if (item.isEmpty()) continue;
            // Wildcard * or qual.*
            if (item.size() == 1 && item.get(0).isOperator("*")) {
                if (resolvedTables.isEmpty() || resolvedTables.size() != analysis.tableRefs.size()) {
                    return new ProjectionExtraction(Collections.emptyList(), warnings, false,
                            "Cannot expand SELECT * without unique local DDL definition for all referenced tables");
                }
                for (LocalSchemaModel.SchemaTable st : resolvedTables) {
                    boolean isPrimary = st.normalizedName.equals(primaryTableNorm);
                    for (LocalSchemaModel.SchemaColumn col : st.allColumns()) {
                        addProjectedField(fields, usedPropNames, col.name,
                                CodegenSupport.sqlTypeToJavaType(col.typeName),
                                isPrimary && col.primaryKey, col.comment);
                    }
                }
                continue;
            }
            if (item.size() == 3 && item.get(0).isIdent() && item.get(1).isPunct(".") && item.get(2).isOperator("*")) {
                String qual = item.get(0).unquoted;
                SqlAnalyzer.TableRef tr = analysis.tablesByQualifier.get(LocalSchemaModel.normalizeIdentifier(qual));
                LocalSchemaModel.SchemaTable st = tr != null ? schema.findTable(tr.qualifiedOrSimpleName()) : null;
                if (st == null || st.duplicateDefinition) {
                    return new ProjectionExtraction(Collections.emptyList(), warnings, false,
                            "Cannot expand " + qual + ".* without unique local DDL table definition");
                }
                boolean isPrimary = st.normalizedName.equals(primaryTableNorm);
                for (LocalSchemaModel.SchemaColumn col : st.allColumns()) {
                    addProjectedField(fields, usedPropNames, col.name,
                            CodegenSupport.sqlTypeToJavaType(col.typeName),
                            isPrimary && col.primaryKey, col.comment);
                }
                continue;
            }

            // Detect optional trailing alias
            String alias = null;
            int exprEnd = item.size();
            if (item.size() >= 3 && item.get(item.size() - 2).isKeyword("AS") && item.get(item.size() - 1).isIdent()) {
                alias = item.get(item.size() - 1).unquoted;
                exprEnd = item.size() - 2;
            } else if (item.size() >= 2 && item.get(item.size() - 1).isIdent()
                    && !item.get(item.size() - 2).isPunct(".")
                    && !item.get(item.size() - 2).isOperator("+")
                    && !item.get(item.size() - 2).isOperator("-")
                    && !item.get(item.size() - 2).isOperator("*")
                    && !item.get(item.size() - 2).isOperator("/")) {
                String maybeAlias = item.get(item.size() - 1).unquoted;
                if (!item.get(item.size() - 1).isKeyword("END")) {
                    alias = maybeAlias;
                    exprEnd = item.size() - 1;
                }
            }

            // Simple column: col or qual.col
            if (exprEnd == 1 && item.get(0).isIdent()) {
                String colName = item.get(0).unquoted;
                LocalSchemaModel.SchemaColumn sc = findColumnInTables(resolvedTables, colName);
                String exposed = alias != null ? alias : colName;
                CodegenSupport.JavaTypeSpec jts = sc != null
                        ? CodegenSupport.sqlTypeToJavaType(sc.typeName)
                        : new CodegenSupport.JavaTypeSpec("java.lang.Object", "Object", false);
                if (sc == null) {
                    warnings.add("Column '" + exposed + "' defaulted to Object (not found in local DDL)");
                }
                addProjectedField(fields, usedPropNames, exposed, jts, sc != null && sc.primaryKey,
                        sc != null ? sc.comment : null);
            } else if (exprEnd == 3 && item.get(0).isIdent() && item.get(1).isPunct(".") && item.get(2).isIdent()) {
                String qual = item.get(0).unquoted;
                String colName = item.get(2).unquoted;
                SqlAnalyzer.TableRef tr = analysis.tablesByQualifier.get(LocalSchemaModel.normalizeIdentifier(qual));
                LocalSchemaModel.SchemaTable st = tr != null ? schema.findTable(tr.qualifiedOrSimpleName()) : null;
                LocalSchemaModel.SchemaColumn sc = st != null ? st.findColumn(colName) : null;
                boolean isPrimary = st != null && st.normalizedName.equals(primaryTableNorm);
                String exposed = alias != null ? alias : colName;
                CodegenSupport.JavaTypeSpec jts = sc != null
                        ? CodegenSupport.sqlTypeToJavaType(sc.typeName)
                        : new CodegenSupport.JavaTypeSpec("java.lang.Object", "Object", false);
                if (sc == null) {
                    warnings.add("Column '" + exposed + "' defaulted to Object (not found in local DDL)");
                }
                addProjectedField(fields, usedPropNames, exposed, jts,
                        isPrimary && sc != null && sc.primaryKey, sc != null ? sc.comment : null);
            } else {
                // Function / expression projection: require alias so column mapping is deterministic
                if (alias == null || alias.isBlank()) {
                    return new ProjectionExtraction(Collections.emptyList(), warnings, false,
                            "Expression projection without an explicit alias cannot be mapped unambiguously");
                }
                CodegenSupport.JavaTypeSpec fnType = inferExpressionType(item.subList(0, exprEnd), analysis, schema, resolvedTables);
                if ("java.lang.Object".equals(fnType.fqn)) {
                    warnings.add("Expression column '" + alias + "' defaulted to Object");
                }
                addProjectedField(fields, usedPropNames, alias, fnType, false, null);
            }
        }

        if (fields.isEmpty()) {
            return new ProjectionExtraction(Collections.emptyList(), warnings, false,
                    "No mappable columns extracted from SELECT statement");
        }
        return new ProjectionExtraction(fields, warnings, false, null);
    }

    private static void addProjectedField(@NotNull List<ProjectedField> fields,
                                          @NotNull Set<String> usedPropNames,
                                          @NotNull String columnName,
                                          @NotNull CodegenSupport.JavaTypeSpec javaType,
                                          boolean primaryKey,
                                          @Nullable String comment) {
        String baseProp = CodegenSupport.toCamelCase(columnName);
        String prop = baseProp;
        int n = 2;
        while (!usedPropNames.add(prop)) {
            prop = baseProp + (n++);
        }
        fields.add(new ProjectedField(columnName, prop, javaType, primaryKey, comment));
    }

    @NotNull
    private static CodegenSupport.JavaTypeSpec inferExpressionType(@NotNull List<SqlLexer.Token> expr,
                                                                   @NotNull SqlAnalyzer.AnalysisResult analysis,
                                                                   @NotNull LocalSchemaModel.LocalSchema schema,
                                                                   @NotNull List<LocalSchemaModel.SchemaTable> tables) {
        if (expr.size() >= 3 && expr.get(0).isIdent() && expr.get(1).isPunct("(")) {
            String fn = expr.get(0).upper();
            if ("COUNT".equals(fn)) {
                return new CodegenSupport.JavaTypeSpec("java.lang.Long", "Long", false);
            }
            if ("SUM".equals(fn) || "AVG".equals(fn)) {
                return new CodegenSupport.JavaTypeSpec("java.math.BigDecimal", "BigDecimal", true);
            }
            if ("CONCAT".equals(fn) || "GROUP_CONCAT".equals(fn) || "LOWER".equals(fn) || "UPPER".equals(fn)
                    || "TRIM".equals(fn) || "SUBSTRING".equals(fn) || "JSON_ARRAYAGG".equals(fn)
                    || "JSON_OBJECT".equals(fn) || "JSON_AGG".equals(fn)) {
                return new CodegenSupport.JavaTypeSpec("java.lang.String", "String", false);
            }
            if (("MAX".equals(fn) || "MIN".equals(fn) || "COALESCE".equals(fn)) && expr.size() >= 4) {
                if (expr.get(2).isIdent() && expr.get(3).isPunct(".") && expr.size() >= 5 && expr.get(4).isIdent()) {
                    SqlAnalyzer.TableRef tr = analysis.tablesByQualifier.get(
                            LocalSchemaModel.normalizeIdentifier(expr.get(2).unquoted));
                    LocalSchemaModel.SchemaTable st = tr != null ? schema.findTable(tr.qualifiedOrSimpleName()) : null;
                    LocalSchemaModel.SchemaColumn sc = st != null ? st.findColumn(expr.get(4).unquoted) : null;
                    if (sc != null) return CodegenSupport.sqlTypeToJavaType(sc.typeName);
                } else if (expr.get(2).isIdent()) {
                    LocalSchemaModel.SchemaColumn sc = findColumnInTables(tables, expr.get(2).unquoted);
                    if (sc != null) return CodegenSupport.sqlTypeToJavaType(sc.typeName);
                }
            }
        }
        return new CodegenSupport.JavaTypeSpec("java.lang.Object", "Object", false);
    }

    @NotNull
    private static RewrittenSql rewritePlaceholdersAndInferParams(@NotNull String rawSql,
                                                                  @NotNull SqlAnalyzer.AnalysisResult analysis,
                                                                  @NotNull LocalSchemaModel.LocalSchema schema) {
        SqlLexer.LexResult lex = SqlLexer.lex(rawSql);
        List<SqlLexer.Token> tokens = lex.significantTokens;

        List<LocalSchemaModel.SchemaTable> resolvedTables = new ArrayList<>();
        for (SqlAnalyzer.TableRef tr : analysis.tableRefs) {
            if (tr.dynamicName) continue;
            LocalSchemaModel.SchemaTable st = schema.findTable(tr.qualifiedOrSimpleName());
            if (st != null && !st.duplicateDefinition) resolvedTables.add(st);
        }

        // Collect INSERT target column names in order so INSERT INTO t (c1, c2) VALUES (?, ?) infers names/types!
        List<String> insertColNames = new ArrayList<>();
        if (analysis.insertInfo != null) {
            for (SqlAnalyzer.ColumnRef cr : analysis.insertInfo.targetColumns) {
                insertColNames.add(cr.columnName);
            }
        }

        Map<String, InferredParam> paramMap = new LinkedHashMap<>();
        StringBuilder out = new StringBuilder();
        int lastCopied = 0;
        int positionalCounter = 0;
        int insertValIdx = 0;
        boolean afterValues = false;

        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isKeyword("VALUES") || t.isKeyword("VALUE")) {
                afterValues = true;
            }

            // 1. Existing MyBatis #{param}
            if (t.kind == SqlLexer.Kind.PLACEHOLDER_HASH) {
                String pName = extractPlaceholderRoot(t.unquoted);
                if (pName != null && !paramMap.containsKey(pName)) {
                    CodegenSupport.JavaTypeSpec type = inferParamTypeAt(tokens, i, insertColNames, afterValues ? insertValIdx : -1,
                            analysis, schema, resolvedTables);
                    paramMap.put(pName, new InferredParam(pName, type, "java.lang.Object".equals(type.fqn)));
                }
                if (afterValues) insertValIdx++;
                continue;
            }

            // 2. Named :param placeholder (colon operator followed immediately by WORD)
            if (t.isOperator(":") && i + 1 < tokens.size() && tokens.get(i + 1).kind == SqlLexer.Kind.WORD
                    && tokens.get(i + 1).start == t.end) {
                SqlLexer.Token nameTok = tokens.get(i + 1);
                String pName = nameTok.unquoted;
                out.append(rawSql, lastCopied, t.start).append("#{").append(pName).append('}');
                lastCopied = nameTok.end;

                if (!paramMap.containsKey(pName)) {
                    CodegenSupport.JavaTypeSpec type = inferParamTypeAt(tokens, i, insertColNames, afterValues ? insertValIdx : -1,
                            analysis, schema, resolvedTables);
                    paramMap.put(pName, new InferredParam(pName, type, "java.lang.Object".equals(type.fqn)));
                }
                if (afterValues) insertValIdx++;
                i++; // skip name token
                continue;
            }

            // 3. Positional JDBC '?' placeholder
            if (t.isOperator("?")) {
                positionalCounter++;
                String inferredCol = inferColumnNameBeforePlaceholder(tokens, i, insertColNames, afterValues ? insertValIdx : -1);
                String baseName = inferredCol != null ? CodegenSupport.toCamelCase(inferredCol) : ("param" + positionalCounter);
                String pName = uniqueParamName(baseName, paramMap.keySet());

                out.append(rawSql, lastCopied, t.start).append("#{").append(pName).append('}');
                lastCopied = t.end;

                CodegenSupport.JavaTypeSpec type = inferParamTypeAt(tokens, i, insertColNames, afterValues ? insertValIdx : -1,
                        analysis, schema, resolvedTables);
                paramMap.put(pName, new InferredParam(pName, type, "java.lang.Object".equals(type.fqn)));
                if (afterValues) insertValIdx++;
            }
        }
        out.append(rawSql, lastCopied, rawSql.length());
        return new RewrittenSql(out.toString(), new ArrayList<>(paramMap.values()));
    }

    @Nullable
    private static String extractPlaceholderRoot(@NotNull String inner) {
        int comma = inner.indexOf(',');
        String expr = (comma >= 0 ? inner.substring(0, comma) : inner).trim();
        int dot = expr.indexOf('.');
        String root = dot >= 0 ? expr.substring(0, dot).trim() : expr;
        return isValidJavaIdentifier(root) ? root : null;
    }

    @Nullable
    private static String inferColumnNameBeforePlaceholder(@NotNull List<SqlLexer.Token> tokens,
                                                           int placeholderIdx,
                                                           @NotNull List<String> insertColNames,
                                                           int insertValIdx) {
        if (insertValIdx >= 0 && insertValIdx < insertColNames.size()) {
            return insertColNames.get(insertValIdx);
        }
        // Look back for: col (= | != | <> | < | <= | > | >= | LIKE) <placeholder>
        if (placeholderIdx >= 2) {
            SqlLexer.Token op = tokens.get(placeholderIdx - 1);
            if (op.kind == SqlLexer.Kind.OPERATOR || op.isKeyword("LIKE") || op.isKeyword("ILIKE")) {
                SqlLexer.Token col = tokens.get(placeholderIdx - 2);
                if (col.isIdent()) return col.unquoted;
            }
            // col BETWEEN ? AND ?
            if (op.isKeyword("BETWEEN") && tokens.get(placeholderIdx - 2).isIdent()) {
                return tokens.get(placeholderIdx - 2).unquoted + "_start";
            }
            if (op.isKeyword("AND") && placeholderIdx >= 5 && tokens.get(placeholderIdx - 3).isKeyword("BETWEEN")
                    && tokens.get(placeholderIdx - 4).isIdent()) {
                return tokens.get(placeholderIdx - 4).unquoted + "_end";
            }
        }
        return null;
    }

    @NotNull
    private static CodegenSupport.JavaTypeSpec inferParamTypeAt(@NotNull List<SqlLexer.Token> tokens,
                                                                int placeholderIdx,
                                                                @NotNull List<String> insertColNames,
                                                                int insertValIdx,
                                                                @NotNull SqlAnalyzer.AnalysisResult analysis,
                                                                @NotNull LocalSchemaModel.LocalSchema schema,
                                                                @NotNull List<LocalSchemaModel.SchemaTable> tables) {
        if (insertValIdx >= 0 && insertValIdx < insertColNames.size() && !tables.isEmpty()) {
            LocalSchemaModel.SchemaColumn sc = tables.get(0).findColumn(insertColNames.get(insertValIdx));
            if (sc != null) return CodegenSupport.sqlTypeToJavaType(sc.typeName);
        }

        // Look back for [qual.]col <op> <placeholder>
        int colIdx = -1;
        if (placeholderIdx >= 2) {
            SqlLexer.Token op = tokens.get(placeholderIdx - 1);
            if (op.kind == SqlLexer.Kind.OPERATOR || op.isKeyword("LIKE") || op.isKeyword("ILIKE")
                    || op.isKeyword("BETWEEN")) {
                colIdx = placeholderIdx - 2;
            } else if (op.isKeyword("AND") && placeholderIdx >= 5 && tokens.get(placeholderIdx - 3).isKeyword("BETWEEN")) {
                colIdx = placeholderIdx - 4;
            }
        }
        if (colIdx >= 0 && tokens.get(colIdx).isIdent()) {
            String colName = tokens.get(colIdx).unquoted;
            if (colIdx >= 2 && tokens.get(colIdx - 1).isPunct(".") && tokens.get(colIdx - 2).isIdent()) {
                String qual = tokens.get(colIdx - 2).unquoted;
                SqlAnalyzer.TableRef tr = analysis.tablesByQualifier.get(LocalSchemaModel.normalizeIdentifier(qual));
                LocalSchemaModel.SchemaTable st = tr != null ? schema.findTable(tr.qualifiedOrSimpleName()) : null;
                LocalSchemaModel.SchemaColumn sc = st != null ? st.findColumn(colName) : null;
                if (sc != null) return CodegenSupport.sqlTypeToJavaType(sc.typeName);
            } else {
                LocalSchemaModel.SchemaColumn sc = findColumnInTables(tables, colName);
                if (sc != null) return CodegenSupport.sqlTypeToJavaType(sc.typeName);
            }
        }
        return new CodegenSupport.JavaTypeSpec("java.lang.Object", "Object", false);
    }

    @NotNull
    private static String renderJavaModelClass(@NotNull String pkg,
                                               @NotNull String simpleName,
                                               @NotNull List<ProjectedField> fields) {
        StringBuilder sb = new StringBuilder();
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        Set<String> imports = new TreeSet<>();
        for (ProjectedField f : fields) {
            if (f.javaType.needsImport) imports.add(f.javaType.fqn);
        }
        if (!imports.isEmpty()) {
            for (String imp : imports) {
                sb.append("import ").append(imp).append(";\n");
            }
            sb.append('\n');
        }

        sb.append("public class ").append(simpleName).append(" {\n");
        for (ProjectedField f : fields) {
            if (f.comment != null && !f.comment.isBlank()) {
                sb.append("    /** ").append(f.comment).append(" */\n");
            }
            sb.append("    private ").append(f.javaType.simpleName).append(' ').append(f.propertyName).append(";\n");
        }
        for (ProjectedField f : fields) {
            String cap = Character.toUpperCase(f.propertyName.charAt(0)) + f.propertyName.substring(1);
            sb.append("\n    public ").append(f.javaType.simpleName).append(" get").append(cap).append("() {\n")
                    .append("        return ").append(f.propertyName).append(";\n")
                    .append("    }\n");
            sb.append("\n    public void set").append(cap).append("(")
                    .append(f.javaType.simpleName).append(' ').append(f.propertyName).append(") {\n")
                    .append("        this.").append(f.propertyName).append(" = ").append(f.propertyName).append(";\n")
                    .append("    }\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    @NotNull
    private static String renderResultMapXml(@NotNull String resultMapId,
                                             @NotNull String modelFqn,
                                             @NotNull List<ProjectedField> fields) {
        StringBuilder sb = new StringBuilder();
        sb.append("<resultMap id=\"").append(resultMapId).append("\" type=\"").append(modelFqn).append("\">\n");
        for (ProjectedField f : fields) {
            if (f.primaryKey) {
                sb.append("    <id property=\"").append(f.propertyName)
                        .append("\" column=\"").append(f.columnName).append("\"/>\n");
            }
        }
        for (ProjectedField f : fields) {
            if (!f.primaryKey) {
                sb.append("    <result property=\"").append(f.propertyName)
                        .append("\" column=\"").append(f.columnName).append("\"/>\n");
            }
        }
        sb.append("</resultMap>");
        return sb.toString();
    }

    private static String buildMapperMethodDeclaration(@NotNull String returnType,
                                                       @NotNull String methodName,
                                                       @NotNull List<InferredParam> params,
                                                       boolean useParamAnn) {
        StringBuilder sb = new StringBuilder();
        sb.append(returnType).append(' ').append(methodName).append('(');
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            InferredParam p = params.get(i);
            if (useParamAnn) {
                sb.append("@Param(\"").append(p.name).append("\") ");
            }
            sb.append(p.javaType.simpleName).append(' ').append(p.name);
        }
        sb.append(");");
        return sb.toString();
    }

    @Nullable
    private static SqlAnalyzer.AnalysisResult analyzeRawSql(@NotNull String rawSql) {
        return SqlAnalyzer.analyze(DynamicSqlExpander.ExpandedSql.fromRawSql(rawSql));
    }

    private static boolean isPureCountQuery(@NotNull List<SqlLexer.Token> tokens) {
        int i = 0;
        if (i < tokens.size() && tokens.get(i).isKeyword("SELECT")) i++;
        else return false;
        int fromIdx = -1;
        int depth = 0;
        for (int k = i; k < tokens.size(); k++) {
            if (tokens.get(k).isPunct("(")) depth++;
            else if (tokens.get(k).isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && tokens.get(k).isKeyword("FROM")) {
                fromIdx = k;
                break;
            } else if (depth == 0 && tokens.get(k).isPunct(",")) {
                return false;
            }
        }
        int end = fromIdx >= 0 ? fromIdx : tokens.size();
        return end - i >= 3 && tokens.get(i).isKeyword("COUNT") && tokens.get(i + 1).isPunct("(");
    }

    @NotNull
    private static List<List<SqlLexer.Token>> extractSelectItemTokens(@NotNull List<SqlLexer.Token> tokens) {
        int selectIdx = -1;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).isPunct("(")) depth++;
            else if (tokens.get(i).isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && tokens.get(i).isKeyword("SELECT")) {
                selectIdx = i;
                break;
            }
        }
        if (selectIdx < 0) return Collections.emptyList();
        int i = selectIdx + 1;
        while (i < tokens.size() && (tokens.get(i).isKeyword("DISTINCT") || tokens.get(i).isKeyword("ALL"))) i++;

        int fromIdx = tokens.size();
        depth = 0;
        for (int k = i; k < tokens.size(); k++) {
            SqlLexer.Token t = tokens.get(k);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && (t.isKeyword("FROM") || t.isKeyword("WHERE") || t.isKeyword("UNION") || t.isPunct(";"))) {
                fromIdx = k;
                break;
            }
        }

        List<List<SqlLexer.Token>> items = new ArrayList<>();
        int start = i;
        depth = 0;
        for (int k = i; k <= fromIdx; k++) {
            if (k < fromIdx) {
                if (tokens.get(k).isPunct("(")) depth++;
                else if (tokens.get(k).isPunct(")") && depth > 0) depth--;
            }
            if (k == fromIdx || (depth == 0 && tokens.get(k).isPunct(","))) {
                if (k > start) {
                    items.add(tokens.subList(start, k));
                }
                start = k + 1;
            }
        }
        return items;
    }

    @Nullable
    private static LocalSchemaModel.SchemaColumn findColumnInTables(@NotNull List<LocalSchemaModel.SchemaTable> tables,
                                                                    @NotNull String colName) {
        LocalSchemaModel.SchemaColumn found = null;
        for (LocalSchemaModel.SchemaTable t : tables) {
            LocalSchemaModel.SchemaColumn c = t.findColumn(colName);
            if (c != null) {
                if (found != null) return null; // ambiguous across multiple joined tables
                found = c;
            }
        }
        return found;
    }

    @NotNull
    private static String defaultMethodName(@NotNull SqlAnalyzer.AnalysisResult analysis) {
        String verb = analysis.statementKind.name().toLowerCase(Locale.ROOT);
        if (!analysis.tableRefs.isEmpty()) {
            String mainTable = CodegenSupport.toPascalCase(analysis.tableRefs.get(0).tableName);
            if (analysis.tableRefs.size() > 1) {
                String second = CodegenSupport.toPascalCase(analysis.tableRefs.get(1).tableName);
                return verb + mainTable + "With" + second;
            }
            return verb + mainTable;
        }
        return verb + "CustomQuery";
    }

    @NotNull
    private static String defaultModelName(@NotNull String methodName, @NotNull SqlAnalyzer.AnalysisResult analysis) {
        String stripped = methodName;
        for (String prefix : new String[]{"select", "find", "query", "list", "get"}) {
            if (stripped.startsWith(prefix) && stripped.length() > prefix.length()
                    && Character.isUpperCase(stripped.charAt(prefix.length()))) {
                stripped = stripped.substring(prefix.length());
                break;
            }
        }
        String base = CodegenSupport.toPascalCase(stripped);
        if (base.isEmpty() && !analysis.tableRefs.isEmpty()) {
            base = CodegenSupport.toPascalCase(analysis.tableRefs.get(0).tableName);
        }
        return base + "Dto";
    }

    private static String uniqueParamName(@NotNull String base, @NotNull Set<String> existing) {
        if (!existing.contains(base)) return base;
        int n = 2;
        while (existing.contains(base + n)) n++;
        return base + n;
    }

    @NotNull
    private static String stripTrailingSemicolon(@NotNull String sql) {
        String s = sql.trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private static boolean containsMultipleStatements(@NotNull String sql) {
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isPunct(";") && i < tokens.size() - 1) {
                return true;
            }
        }
        return false;
    }

    @NotNull
    private static List<int[]> splitStatementRanges(@NotNull String text) {
        List<int[]> ranges = new ArrayList<>();
        SqlLexer.LexResult lex = SqlLexer.lex(text);
        List<SqlLexer.Token> tokens = lex.significantTokens;
        if (tokens.isEmpty()) return ranges;
        int start = tokens.get(0).start;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlLexer.Token t = tokens.get(i);
            if (t.isPunct("(")) depth++;
            else if (t.isPunct(")") && depth > 0) depth--;
            else if (depth == 0 && t.isPunct(";")) {
                if (t.start > start) {
                    ranges.add(new int[]{start, t.start});
                }
                start = i + 1 < tokens.size() ? tokens.get(i + 1).start : text.length();
            }
        }
        if (start < text.length()) {
            int lastEnd = tokens.get(tokens.size() - 1).end;
            if (lastEnd > start) {
                ranges.add(new int[]{start, lastEnd});
            }
        }
        return ranges;
    }

    private static boolean isValidJavaIdentifier(@NotNull String name) {
        if (name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0))) return false;
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) return false;
        }
        return true;
    }
}
