package org.mybatis.openhelper.db;

import com.intellij.lang.xml.XMLLanguage;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.SqlLexer;

import java.util.*;

/**
 * PSI-semantic incremental merger for MyBatis CRUD artifacts (Entity Java, Mapper Java, Mapper XML).
 * <p>
 * Safety guarantees:
 * <ul>
 *   <li>All merges run on in-memory PSI copies (zero mutations during preview).</li>
 *   <li>Fails closed on PSI syntax errors, namespace/FQN mismatch, or duplicate mapper XML files.</li>
 *   <li>Never deletes user custom fields, custom Java methods, custom XML statements/resultMaps/fragments,
 *       or hand-customized CRUD SQL statements.</li>
 *   <li>Reports removed schema columns and skipped customized statements explicitly in preview warnings.</li>
 * </ul>
 */
public final class IncrementalCrudMerger {
    private static final Set<String> MANAGED_STATEMENT_IDS = Set.of(
            "selectByPrimaryKey", "selectAll", "insert", "insertSelective",
            "updateByPrimaryKey", "updateByPrimaryKeySelective", "deleteByPrimaryKey"
    );

    private static final Set<String> CUSTOM_SQL_INDICATORS = Set.of(
            "JOIN", "UNION", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "FETCH", "FOR",
            "DISTINCT", "IGNORE", "RETURNING", "CONFLICT", "DUPLICATE", "INTERSECT", "EXCEPT"
    );

    public static final class MergeStep {
        public final @Nullable GenerationPlan.FileChange change;
        public final List<String> warnings;
        public final @Nullable String refusalReason;

        private MergeStep(@Nullable GenerationPlan.FileChange change,
                          @NotNull List<String> warnings,
                          @Nullable String refusalReason) {
            this.change = change;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.refusalReason = refusalReason;
        }

        static MergeStep ok(@Nullable GenerationPlan.FileChange change, @NotNull List<String> warnings) {
            return new MergeStep(change, warnings, null);
        }

        static MergeStep refused(@NotNull String reason) {
            return new MergeStep(null, Collections.emptyList(), reason);
        }
    }

    private IncrementalCrudMerger() {}

    /**
     * Incrementally merges table metadata into an existing Java Entity file while preserving custom
     * fields, methods, constructors, annotations, and imports.
     */
    @NotNull
    public static MergeStep mergeEntityJava(@NotNull PsiJavaFile existingFile,
                                            @NotNull String expectedEntityFqn,
                                            @NotNull DatabaseMetadataModel.TableMetadata table,
                                            boolean useJpaAnnotations) {
        if (PsiTreeUtil.hasErrorElements(existingFile)) {
            return MergeStep.refused("Refusing to merge entity with syntax errors: " + existingFile.getName());
        }
        if (CrudCodeGenerator.hasUncommittedDocument(existingFile.getProject(), existingFile)) {
            return MergeStep.refused("Refusing to merge entity with uncommitted editor changes: " + existingFile.getName());
        }
        VirtualFile vf = existingFile.getVirtualFile();
        if (vf == null) {
            return MergeStep.refused("Cannot resolve VirtualFile for entity: " + existingFile.getName());
        }

        Project project = existingFile.getProject();
        String before = existingFile.getText();
        PsiJavaFile copyFile = (PsiJavaFile) existingFile.copy();
        PsiClass copyClass = CodegenSupport.findMatchingClass(copyFile, expectedEntityFqn);
        if (copyClass == null || copyClass.isInterface() || copyClass.isEnum() || copyClass.isAnnotationType()) {
            return MergeStep.refused("Expected concrete entity class '" + expectedEntityFqn + "' in " + existingFile.getName());
        }

        List<String> warnings = new ArrayList<>();
        Set<String> requiredImports = new LinkedHashSet<>();

        // Index existing managed fields by normalized DB column name and by field name,
        // plus ALL declared fields (including @Transient / static / final) to prevent duplicate-field collisions.
        Map<String, PsiField> existingByColumn = new LinkedHashMap<>();
        Map<String, PsiField> existingByName = new LinkedHashMap<>();
        Map<String, PsiField> allDeclaredByName = new LinkedHashMap<>();
        for (PsiField f : copyClass.getFields()) {
            allDeclaredByName.put(f.getName(), f);
        }
        for (CodegenSupport.EntityFieldInfo info : CodegenSupport.inspectEntityFields(copyClass)) {
            existingByColumn.put(LocalSchemaModel.normalizeIdentifier(info.columnName), info.field);
            existingByName.put(info.fieldName, info.field);
        }

        PsiElementFactory factory = JavaPsiFacade.getInstance(project).getElementFactory();
        boolean modified = false;

        // 1. Warn on declared fields whose columns no longer exist in table (NEVER delete user fields!)
        for (Map.Entry<String, PsiField> entry : existingByColumn.entrySet()) {
            String colNorm = entry.getKey();
            PsiField field = entry.getValue();
            if (field.getContainingClass() != copyClass) continue;
            if (!CodegenSupport.isScalarMappableType(field.getType())) continue;
            if (table.findColumn(colNorm) == null) {
                warnings.add("Column '" + colNorm + "' no longer exists in table '" + table.tableName
                        + "'; preserved existing field '" + field.getName() + "' in " + copyClass.getName()
                        + " for manual review.");
            }
        }

        // 2. Add missing columns and safely update type-drifted scalar fields
        PsiField lastField = findLastField(copyClass);
        List<PsiElement> touchedJavaElements = new ArrayList<>();
        for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
            String propName = CrudCodeGenerator.columnToPropertyName(col.name);
            CodegenSupport.JavaTypeSpec targetType = CrudCodeGenerator.resolveJavaType(col.sqlType);

            PsiField existing = existingByColumn.get(col.normalizedName);
            if (existing == null) existing = existingByName.get(propName);

            if (existing == null) {
                PsiField collidingField = allDeclaredByName.get(propName);
                if (collidingField != null) {
                    warnings.add("Column '" + col.name + "' maps to property '" + propName
                            + "', which collides with an existing non-column field (static/transient/@Transient) in "
                            + copyClass.getName() + "; skipped to avoid duplicate field conflict.");
                    continue;
                }
                String typeRef = resolveTypeRefForFile(copyFile, copyClass, targetType, requiredImports);
                if (useJpaAnnotations) {
                    addImportIfNoCollision(copyFile, copyClass, "javax.persistence.Column", "Column", requiredImports);
                    if (col.primaryKey) {
                        addImportIfNoCollision(copyFile, copyClass, "javax.persistence.Id", "Id", requiredImports);
                    }
                }
                PsiField newField = factory.createFieldFromText(
                        CrudCodeGenerator.renderFieldDeclaration(col, useJpaAnnotations, typeRef).trim(), copyClass);
                if (lastField != null) {
                    lastField = (PsiField) copyClass.addAfter(newField, lastField);
                } else {
                    PsiMethod[] methods = copyClass.getMethods();
                    if (methods.length > 0) {
                        lastField = (PsiField) copyClass.addBefore(newField, methods[0]);
                    } else {
                        lastField = (PsiField) copyClass.add(newField);
                    }
                }
                allDeclaredByName.put(propName, lastField);
                touchedJavaElements.add(lastField);
                // Add getter/setter if not already present
                String cap = CrudCodeGenerator.capitalize(propName);
                if (findZeroArgMethod(copyClass, "get" + cap) == null
                        && findZeroArgMethod(copyClass, "is" + cap) == null) {
                    touchedJavaElements.add(copyClass.add(
                            factory.createMethodFromText(CrudCodeGenerator.renderGetterMethod(col, typeRef).trim(), copyClass)));
                }
                if (findSingleArgMethod(copyClass, "set" + cap) == null) {
                    touchedJavaElements.add(copyClass.add(
                            factory.createMethodFromText(CrudCodeGenerator.renderSetterMethod(col, typeRef).trim(), copyClass)));
                }
                modified = true;
            } else {
                // Check if type drifted (or primitive mapped to nullable column) — never mutate inherited superclass fields,
                // enums, custom domain classes, final fields, initialized fields, or downgrade to Object on unknown SQL types.
                String currentBoxed = CodegenSupport.boxedCanonicalName(existing.getType());
                boolean primitiveOnNullable = existing.getType() instanceof PsiPrimitiveType && !col.notNull;
                boolean typeDrifted = !isEquivalentJavaType(currentBoxed, targetType.fqn);
                if (typeDrifted || primitiveOnNullable) {
                    if (existing.getContainingClass() != copyClass) {
                        String superName = existing.getContainingClass() != null
                                ? existing.getContainingClass().getName() : "superclass";
                        warnings.add("Column '" + col.name + "' maps to inherited field '" + existing.getName()
                                + "' declared in " + superName + "; preserved for manual update.");
                    } else if ("java.lang.Object".equals(targetType.fqn)) {
                        warnings.add("Column '" + col.name + "' has unmapped SQL type '" + col.sqlType
                                + "'; preserved existing field '" + existing.getName() + "' type.");
                    } else if (existing.hasModifierProperty(PsiModifier.FINAL)) {
                        warnings.add("Column '" + col.name + "' type changed to " + targetType.simpleName
                                + ", but field '" + existing.getName() + "' is final; preserved for manual update.");
                    } else if (isEnumOrCustomDomainType(existing.getType())) {
                        warnings.add("Column '" + col.name + "' maps to " + targetType.simpleName
                                + ", but field '" + existing.getName() + "' uses custom/enum type '"
                                + existing.getType().getPresentableText() + "'; preserved for manual review.");
                    } else if (existing.getInitializer() != null) {
                        warnings.add("Column '" + col.name + "' type changed to " + targetType.simpleName
                                + ", but field '" + existing.getName()
                                + "' has a custom initializer; preserved for manual update.");
                    } else {
                        String typeRef = resolveTypeRefForFile(copyFile, copyClass, targetType, requiredImports);
                        PsiTypeElement newTypeEl = factory.createTypeElementFromText(typeRef, copyClass);
                        PsiTypeElement origTypeEl = existing.getTypeElement();
                        if (origTypeEl != null) {
                            origTypeEl.replace(newTypeEl);
                            updateAccessorTypesIfStandard(copyClass, existing.getName(), typeRef, factory, warnings);
                            modified = true;
                            warnings.add("Updated type of field '" + existing.getName() + "' to "
                                    + typeRef + " to match column '" + col.name + "' (" + col.sqlType + ").");
                        }
                    }
                }
            }
        }

        if (!modified) {
            return MergeStep.ok(null, warnings);
        }

        List<PsiElement> addedImports = CodegenSupport.addMissingImportsCollecting(project, copyFile, requiredImports);
        CodeStyleManager codeStyle = CodeStyleManager.getInstance(project);
        for (PsiElement imp : addedImports) {
            if (imp.isValid()) codeStyle.reformat(imp);
        }
        for (PsiElement elem : touchedJavaElements) {
            if (elem.isValid()) codeStyle.reformat(elem);
        }
        String after = copyFile.getText();
        if (before.equals(after)) {
            return MergeStep.ok(null, warnings);
        }
        return MergeStep.ok(
                GenerationPlan.FileChange.modifyFile(vf, before, after,
                        "Incrementally merge entity " + copyClass.getName() + " with table " + table.tableName),
                warnings);
    }

    /**
     * Incrementally merges standard CRUD methods into an existing Java Mapper interface while
     * preserving 100% of custom methods, annotations, superinterfaces, and imports.
     */
    @NotNull
    public static MergeStep mergeMapperJava(@NotNull PsiJavaFile existingFile,
                                            @NotNull String expectedMapperFqn,
                                            @NotNull String entityFqn,
                                            @NotNull String entitySimpleName,
                                            @NotNull DatabaseMetadataModel.TableMetadata table,
                                            boolean useParamAnnotation) {
        return mergeMapperJava(existingFile, expectedMapperFqn, entityFqn, entitySimpleName,
                table, useParamAnnotation, Collections.emptyMap());
    }

    @NotNull
    public static MergeStep mergeMapperJava(@NotNull PsiJavaFile existingFile,
                                            @NotNull String expectedMapperFqn,
                                            @NotNull String entityFqn,
                                            @NotNull String entitySimpleName,
                                            @NotNull DatabaseMetadataModel.TableMetadata table,
                                            boolean useParamAnnotation,
                                            @Nullable Map<String, String> propOverrides) {
        if (PsiTreeUtil.hasErrorElements(existingFile)) {
            return MergeStep.refused("Refusing to merge mapper interface with syntax errors: " + existingFile.getName());
        }
        if (CrudCodeGenerator.hasUncommittedDocument(existingFile.getProject(), existingFile)) {
            return MergeStep.refused("Refusing to merge mapper interface with uncommitted editor changes: " + existingFile.getName());
        }
        VirtualFile vf = existingFile.getVirtualFile();
        if (vf == null) {
            return MergeStep.refused("Cannot resolve VirtualFile for mapper: " + existingFile.getName());
        }

        Project project = existingFile.getProject();
        String before = existingFile.getText();
        PsiJavaFile copyFile = (PsiJavaFile) existingFile.copy();
        PsiClass copyClass = CodegenSupport.findMatchingClass(copyFile, expectedMapperFqn);
        if (copyClass == null || !copyClass.isInterface()) {
            return MergeStep.refused("Expected mapper interface '" + expectedMapperFqn + "' in " + existingFile.getName());
        }

        List<String> warnings = new ArrayList<>();
        Set<String> requiredImports = new LinkedHashSet<>();
        String entityTypeRef = entitySimpleName;
        if (entityFqn.contains(".")) {
            String entityPkg = entityFqn.substring(0, entityFqn.lastIndexOf('.'));
            if (!entityPkg.equals(copyFile.getPackageName())) {
                boolean ok = addImportIfNoCollision(copyFile, copyClass, entityFqn, entitySimpleName, requiredImports);
                entityTypeRef = ok ? entitySimpleName : entityFqn;
            }
        }
        boolean listOk = addImportIfNoCollision(copyFile, copyClass, "java.util.List", "List", requiredImports);
        String listTypeRef = listOk ? "List" : "java.util.List";
        String paramAnnRef = "@Param";
        if (table.hasCompositePrimaryKey() && useParamAnnotation) {
            boolean paramOk = addImportIfNoCollision(copyFile, copyClass, CodegenSupport.PARAM_ANNOTATION, "Param", requiredImports);
            paramAnnRef = paramOk ? "@Param" : "@" + CodegenSupport.PARAM_ANNOTATION;
        }
        Map<String, String> pkTypeRefs = new HashMap<>();
        for (DatabaseMetadataModel.ColumnMetadata pk : table.primaryKeyColumns) {
            CodegenSupport.JavaTypeSpec spec = CrudCodeGenerator.resolveJavaType(pk.sqlType);
            pkTypeRefs.put(pk.normalizedName, resolveTypeRefForFile(copyFile, copyClass, spec, requiredImports));
        }

        LinkedHashMap<String, String> desired = CrudCodeGenerator.standardMapperMethods(
                entityTypeRef, listTypeRef, paramAnnRef, table, useParamAnnotation, propOverrides, pkTypeRefs);
        PsiElementFactory factory = JavaPsiFacade.getInstance(project).getElementFactory();
        boolean modified = false;
        List<PsiElement> touchedMethods = new ArrayList<>();

        for (Map.Entry<String, String> entry : desired.entrySet()) {
            String methodName = entry.getKey();
            String decl = entry.getValue();
            PsiMethod[] existing = copyClass.findMethodsByName(methodName, false);
            if (existing.length == 0) {
                touchedMethods.add(copyClass.add(factory.createMethodFromText(decl, copyClass)));
                modified = true;
            } else if (existing.length > 1) {
                warnings.add("Skipped overloaded mapper method '" + methodName
                        + "' — review manually for schema changes.");
            } else if ("selectByPrimaryKey".equals(methodName) || "deleteByPrimaryKey".equals(methodName)) {
                PsiMethod cur = existing[0];
                if (cur.getBody() != null) {
                    warnings.add("Preserved default/implemented mapper method '" + methodName + "' without modification.");
                    continue;
                }
                if (hasMyBatisSqlAnnotation(cur)) {
                    warnings.add("Preserved annotated mapper method '" + methodName + "' without modification.");
                    continue;
                }
                if (!pkParametersMatch(cur, table, useParamAnnotation, propOverrides)) {
                    PsiMethod replacement = factory.createMethodFromText(decl, copyClass);
                    // Replace only the parameter list so custom JavaDoc, annotations (@ResultMap/@Options),
                    // and custom return types (e.g. Optional<Entity>) are preserved safely.
                    cur.getParameterList().replace(replacement.getParameterList());
                    touchedMethods.add(cur);
                    modified = true;
                    warnings.add("Updated primary-key parameters of mapper method '" + methodName
                            + "' to match table '" + table.tableName + "'.");
                }
            }
        }

        // Non-destructively warn when existing managed PK methods are no longer applicable to the table
        for (String managed : MANAGED_STATEMENT_IDS) {
            if (!desired.containsKey(managed) && copyClass.findMethodsByName(managed, false).length > 0) {
                warnings.add("Preserved existing mapper method '" + managed
                        + "' even though table '" + table.tableName + "' no longer supports it; review manually.");
            }
        }

        if (!modified) {
            return MergeStep.ok(null, warnings);
        }

        List<PsiElement> addedImports = CodegenSupport.addMissingImportsCollecting(project, copyFile, requiredImports);
        CodeStyleManager codeStyle = CodeStyleManager.getInstance(project);
        for (PsiElement imp : addedImports) {
            if (imp.isValid()) codeStyle.reformat(imp);
        }
        for (PsiElement m : touchedMethods) {
            if (m.isValid()) codeStyle.reformat(m);
        }
        String after = copyFile.getText();
        if (before.equals(after)) {
            return MergeStep.ok(null, warnings);
        }
        return MergeStep.ok(
                GenerationPlan.FileChange.modifyFile(vf, before, after,
                        "Incrementally merge mapper interface " + copyClass.getName() + " (preserving custom methods)"),
                warnings);
    }

    /**
     * Incrementally merges table metadata into an existing Mapper XML file while preserving
     * custom statements, custom resultMaps, custom sql fragments, nested associations/collections,
     * and hand-customized standard statements.
     */
    @NotNull
    public static MergeStep mergeMapperXml(@NotNull XmlFile existingXml,
                                           @NotNull String expectedMapperFqn,
                                           @NotNull String entityFqn,
                                           @NotNull DatabaseMetadataModel.TableMetadata table,
                                           @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                           boolean useParamAnnotation) {
        return mergeMapperXml(existingXml, expectedMapperFqn, entityFqn, table, dialect,
                useParamAnnotation, Collections.emptyMap());
    }

    @NotNull
    public static MergeStep mergeMapperXml(@NotNull XmlFile existingXml,
                                           @NotNull String expectedMapperFqn,
                                           @NotNull String entityFqn,
                                           @NotNull DatabaseMetadataModel.TableMetadata table,
                                           @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                           boolean useParamAnnotation,
                                           @Nullable Map<String, String> propOverrides) {
        if (PsiTreeUtil.hasErrorElements(existingXml)) {
            return MergeStep.refused("Refusing to merge mapper XML with syntax errors: " + existingXml.getName());
        }
        if (CrudCodeGenerator.hasUncommittedDocument(existingXml.getProject(), existingXml)) {
            return MergeStep.refused("Refusing to merge mapper XML with uncommitted editor changes: " + existingXml.getName());
        }
        XmlTag origRoot = existingXml.getRootTag();
        if (!isMyBatisMapperTag(origRoot)) {
            return MergeStep.refused("Target XML is not a valid MyBatis <mapper>: " + existingXml.getName()
                    + " (root=" + (origRoot != null ? origRoot.getName() + ", ns=" + origRoot.getNamespace() : "null") + ")");
        }
        String ns = origRoot.getAttributeValue("namespace");
        if (ns == null || !expectedMapperFqn.equals(ns.trim())) {
            return MergeStep.refused("Mapper XML namespace '" + ns + "' does not match '" + expectedMapperFqn + "'");
        }
        Project project = existingXml.getProject();
        if (MapperXmlSupport.mapperRoots(project, expectedMapperFqn).size() > 1) {
            return MergeStep.refused("Multiple mapper XML files share namespace '" + expectedMapperFqn
                    + "'; refusing ambiguous incremental XML merge");
        }
        VirtualFile vf = existingXml.getVirtualFile();
        if (vf == null) {
            return MergeStep.refused("Cannot resolve VirtualFile for XML: " + existingXml.getName());
        }

        String before = existingXml.getText();
        XmlFile copyFile = (XmlFile) existingXml.copy();
        XmlTag copyRoot = copyFile.getRootTag();
        if (copyRoot == null) {
            return MergeStep.refused("Unable to copy mapper XML root");
        }

        List<String> warnings = new ArrayList<>();
        XmlElementFactory xmlFactory = XmlElementFactory.getInstance(project);
        boolean modified = false;
        List<XmlTag> touchedXmlTags = new ArrayList<>();

        // 1. Merge or insert BaseResultMap (fail closed on duplicate BaseResultMap definitions)
        List<XmlTag> existingResultMaps = findAllTopLevelTagsByTagAndId(copyRoot, "resultMap", CrudCodeGenerator.BASE_RESULT_MAP_ID);
        if (existingResultMaps.size() > 1) {
            return MergeStep.refused("Duplicate <resultMap id=\"" + CrudCodeGenerator.BASE_RESULT_MAP_ID
                    + "\"> definitions in " + existingXml.getName() + "; refusing ambiguous XML merge");
        }
        XmlTag existingResultMap = existingResultMaps.size() == 1 ? existingResultMaps.get(0) : null;
        if (existingResultMap == null) {
            XmlTag rmTag = xmlFactory.createTagFromText(
                    CrudCodeGenerator.renderBaseResultMap(entityFqn, table, propOverrides), XMLLanguage.INSTANCE);
            XmlTag[] subs = copyRoot.getSubTags();
            PsiElement added = subs.length > 0
                    ? copyRoot.addBefore(rmTag, subs[0])
                    : copyRoot.addSubTag(rmTag, false);
            if (added instanceof XmlTag) touchedXmlTags.add((XmlTag) added);
            modified = true;
        } else {
            String mergedRmText = buildMergedBaseResultMapXml(existingResultMap, entityFqn, table, propOverrides, warnings);
            if (!normalizeXmlWhitespace(existingResultMap.getText()).equals(normalizeXmlWhitespace(mergedRmText))) {
                XmlTag replacement = xmlFactory.createTagFromText(mergedRmText, XMLLanguage.INSTANCE);
                PsiElement replaced = existingResultMap.replace(replacement);
                if (replaced instanceof XmlTag) touchedXmlTags.add((XmlTag) replaced);
                modified = true;
            }
        }

        // 2. Merge or insert Base_Column_List (fail closed on duplicate Base_Column_List definitions)
        List<XmlTag> existingColLists = findAllTopLevelTagsByTagAndId(copyRoot, "sql", CrudCodeGenerator.BASE_COLUMN_LIST_ID);
        if (existingColLists.size() > 1) {
            return MergeStep.refused("Duplicate <sql id=\"" + CrudCodeGenerator.BASE_COLUMN_LIST_ID
                    + "\"> definitions in " + existingXml.getName() + "; refusing ambiguous XML merge");
        }
        XmlTag existingColList = existingColLists.size() == 1 ? existingColLists.get(0) : null;
        String desiredColListText = CrudCodeGenerator.renderBaseColumnList(table, dialect);
        if (existingColList == null) {
            XmlTag colListTag = xmlFactory.createTagFromText(desiredColListText, XMLLanguage.INSTANCE);
            XmlTag baseRmAfter = findUniqueTopLevelTag(copyRoot, "resultMap", CrudCodeGenerator.BASE_RESULT_MAP_ID);
            PsiElement added = baseRmAfter != null
                    ? copyRoot.addAfter(colListTag, baseRmAfter)
                    : copyRoot.addSubTag(colListTag, false);
            if (added instanceof XmlTag) touchedXmlTags.add((XmlTag) added);
            modified = true;
        } else if (isStandardColumnList(existingColList)) {
            if (!normalizeXmlWhitespace(existingColList.getText()).equals(normalizeXmlWhitespace(desiredColListText))) {
                PsiElement replaced = existingColList.replace(
                        xmlFactory.createTagFromText(desiredColListText, XMLLanguage.INSTANCE));
                if (replaced instanceof XmlTag) touchedXmlTags.add((XmlTag) replaced);
                modified = true;
            }
        } else {
            warnings.add("Preserved customized <sql id=\"" + CrudCodeGenerator.BASE_COLUMN_LIST_ID
                    + "\"> fragment — review manually for schema changes.");
        }

        // 3. Merge or insert managed CRUD statements (protecting hand-customized SQL!)
        LinkedHashMap<String, String> desiredStmts = CrudCodeGenerator.standardXmlStatements(
                table, dialect, useParamAnnotation, propOverrides);
        for (Map.Entry<String, String> entry : desiredStmts.entrySet()) {
            String stmtId = entry.getKey();
            String desiredText = entry.getValue();
            List<XmlTag> matches = findAllTopLevelTagsById(copyRoot, stmtId);
            if (matches.isEmpty()) {
                XmlTag added = copyRoot.addSubTag(xmlFactory.createTagFromText(desiredText, XMLLanguage.INSTANCE), false);
                touchedXmlTags.add(added);
                modified = true;
            } else if (matches.size() > 1) {
                warnings.add("Skipped duplicate XML statement id '" + stmtId + "' (ambiguous).");
            } else {
                XmlTag existingStmt = matches.get(0);
                if (normalizeXmlWhitespace(existingStmt.getText()).equals(normalizeXmlWhitespace(desiredText))) continue;
                if (!isSafeToRegenerateManagedStatement(existingStmt, stmtId, table, propOverrides)) {
                    warnings.add("Preserved customized XML statement '" + stmtId
                            + "' — review manually for schema changes.");
                } else {
                    PsiElement replaced = existingStmt.replace(
                            xmlFactory.createTagFromText(desiredText, XMLLanguage.INSTANCE));
                    if (replaced instanceof XmlTag) touchedXmlTags.add((XmlTag) replaced);
                    modified = true;
                }
            }
        }

        // Non-destructively warn when existing managed XML statements no longer apply (e.g. PK removed)
        for (String managed : MANAGED_STATEMENT_IDS) {
            if (!desiredStmts.containsKey(managed) && !findAllTopLevelTagsById(copyRoot, managed).isEmpty()) {
                warnings.add("Preserved existing XML statement '" + managed
                        + "' even though table '" + table.tableName + "' no longer supports it; review manually.");
            }
        }

        if (!modified) {
            return MergeStep.ok(null, warnings);
        }

        // Format ONLY newly inserted or replaced XML tags — never reformat the whole existing file!
        for (XmlTag touched : touchedXmlTags) {
            if (touched.isValid()) {
                MapperXmlSupport.safeReformatXmlTag(project, touched);
            }
        }
        String after = copyFile.getText();
        if (before.equals(after)) {
            return MergeStep.ok(null, warnings);
        }
        return MergeStep.ok(
                GenerationPlan.FileChange.modifyFile(vf, before, after,
                        "Incrementally merge mapper XML " + existingXml.getName() + " (preserving custom mappings)"),
                warnings);
    }

    @NotNull
    private static String buildMergedBaseResultMapXml(@NotNull XmlTag existingRm,
                                                      @NotNull String entityFqn,
                                                      @NotNull DatabaseMetadataModel.TableMetadata table,
                                                      @Nullable Map<String, String> propOverrides,
                                                      @NotNull List<String> warnings) {
        String existingType = existingRm.getAttributeValue("type");
        String targetType = (existingType != null && !existingType.isBlank()) ? existingType : entityFqn;

        // Index existing <id>/<result> by normalized column name so extra attributes (jdbcType, typeHandler) are kept
        Map<String, XmlTag> existingColTags = new LinkedHashMap<>();
        List<XmlTag> preservedOtherChildren = new ArrayList<>();

        for (XmlTag child : existingRm.getSubTags()) {
            String tagName = child.getName();
            if ("id".equals(tagName) || "result".equals(tagName)) {
                String colAttr = child.getAttributeValue("column");
                if (colAttr != null && !colAttr.isBlank()) {
                    String norm = LocalSchemaModel.normalizeIdentifier(colAttr);
                    if (table.findColumn(norm) != null) {
                        existingColTags.putIfAbsent(norm, child);
                    } else {
                        warnings.add("Removed dropped column '" + colAttr + "' from <resultMap id=\""
                                + CrudCodeGenerator.BASE_RESULT_MAP_ID + "\">.");
                    }
                } else {
                    preservedOtherChildren.add(child);
                }
            } else {
                // Always preserve <constructor>, <association>, <collection>, <discriminator>
                preservedOtherChildren.add(child);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("    <resultMap id=\"").append(CrudCodeGenerator.BASE_RESULT_MAP_ID)
                .append("\" type=\"").append(CrudCodeGenerator.escapeXmlAttr(targetType)).append("\"");
        // Preserve any extra attributes on <resultMap> (e.g. autoMapping, extends)
        for (XmlAttribute attr : existingRm.getAttributes()) {
            String name = attr.getName();
            if (!"id".equals(name) && !"type".equals(name) && attr.getValue() != null) {
                sb.append(' ').append(name).append("=\"")
                        .append(CrudCodeGenerator.escapeXmlAttr(attr.getValue())).append("\"");
            }
        }
        sb.append(">\n");

        // Emit <constructor> first if preserved (MyBatis DTD order)
        for (XmlTag other : preservedOtherChildren) {
            if ("constructor".equals(other.getName())) {
                sb.append("        ").append(other.getText().trim()).append('\n');
            }
        }

        // Emit <id> for PK columns
        for (DatabaseMetadataModel.ColumnMetadata pk : table.primaryKeyColumns) {
            sb.append("        ").append(renderMergedMappingTag("id", pk, existingColTags.get(pk.normalizedName), propOverrides)).append('\n');
        }
        // Emit <result> for non-PK columns
        for (DatabaseMetadataModel.ColumnMetadata col : table.nonPrimaryKeyColumns()) {
            sb.append("        ").append(renderMergedMappingTag("result", col, existingColTags.get(col.normalizedName), propOverrides)).append('\n');
        }

        // Emit preserved <association>, <collection>, <discriminator> in DTD order
        for (String orderedTag : new String[]{"association", "collection", "discriminator"}) {
            for (XmlTag other : preservedOtherChildren) {
                if (orderedTag.equals(other.getName())) {
                    sb.append("        ").append(other.getText().trim()).append('\n');
                }
            }
        }
        sb.append("    </resultMap>");
        return sb.toString();
    }

    @NotNull
    private static String renderMergedMappingTag(@NotNull String tagName,
                                                 @NotNull DatabaseMetadataModel.ColumnMetadata col,
                                                 @Nullable XmlTag existing,
                                                 @Nullable Map<String, String> propOverrides) {
        String prop = CrudCodeGenerator.propertyNameForColumn(col, propOverrides);
        if (existing != null) {
            String existingProp = existing.getAttributeValue("property");
            if (existingProp != null && !existingProp.isBlank()) {
                prop = existingProp;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append('<').append(tagName)
                .append(" column=\"").append(CrudCodeGenerator.escapeXmlAttr(col.name))
                .append("\" property=\"").append(CrudCodeGenerator.escapeXmlAttr(prop)).append("\"");
        if (existing != null) {
            for (XmlAttribute attr : existing.getAttributes()) {
                String n = attr.getName();
                if (!"column".equals(n) && !"property".equals(n) && attr.getValue() != null) {
                    sb.append(' ').append(n).append("=\"")
                            .append(CrudCodeGenerator.escapeXmlAttr(attr.getValue())).append("\"");
                }
            }
        }
        sb.append("/>");
        return sb.toString();
    }

    /**
     * Determines via PSI/SQL structure whether an existing standard CRUD statement can be safely
     * regenerated without clobbering developer customizations (such as soft-delete predicates,
     * optimistic locking, custom JOINs, ORDER BY clauses, custom XML attributes, SQL functions,
     * custom dynamic tags, or SQL comments).
     */
    static boolean isSafeToRegenerateManagedStatement(@NotNull XmlTag tag,
                                                      @NotNull String stmtId,
                                                      @NotNull DatabaseMetadataModel.TableMetadata table) {
        return isSafeToRegenerateManagedStatement(tag, stmtId, table, null);
    }

    static boolean isSafeToRegenerateManagedStatement(@NotNull XmlTag tag,
                                                      @NotNull String stmtId,
                                                      @NotNull DatabaseMetadataModel.TableMetadata table,
                                                      @Nullable Map<String, String> propOverrides) {
        if (!MANAGED_STATEMENT_IDS.contains(stmtId)) return false;
        if (!hasOnlyStandardManagedAttributes(tag, stmtId)) return false;

        String raw = tag.getText();
        // If user added XML comments or SQL comments inside the statement, treat as customized
        if (raw.contains("<!--") || raw.contains("--") || raw.contains("/*")) return false;
        // If user used raw interpolation ${...}, treat as customized
        if (raw.contains("${")) return false;

        // Selective update has a stricter structural proof below (generated choose or old dynamic <set>).
        if ("updateByPrimaryKeySelective".equals(stmtId)) {
            if (raw.contains("<![CDATA[") || hasDescendantNamed(tag, "choose")
                    || hasDescendantNamed(tag, "when") || hasDescendantNamed(tag, "otherwise")) {
                return isValidGeneratedChooseSelectiveUpdate(tag, table, propOverrides);
            }
            return isValidGeneratedSetSelectiveUpdate(tag, table, propOverrides);
        }

        boolean sawBaseColInclude = false;
        // Check nested dynamic tags
        for (XmlTag sub : PsiTreeUtil.findChildrenOfType(tag, XmlTag.class)) {
            if (sub == tag) continue;
            String n = sub.getName();
            if ("bind".equals(n) || "choose".equals(n) || "when".equals(n) || "otherwise".equals(n)
                    || "foreach".equals(n) || "where".equals(n) || "selectKey".equals(n)) {
                return false;
            }
            if ("include".equals(n)) {
                String ref = sub.getAttributeValue("refid");
                if (!CrudCodeGenerator.BASE_COLUMN_LIST_ID.equals(ref)) return false;
                sawBaseColInclude = true;
            }
            if ("if".equals(n)) {
                if (!"insertSelective".equals(stmtId)) {
                    return false;
                }
                String test = sub.getAttributeValue("test");
                if (test == null || !isSimpleNullCheckTest(test)) {
                    return false;
                }
            }
        }

        // Extract upper-case SQL words from text content
        String upperSql = extractSqlBodyUpper(tag);
        for (String kw : CUSTOM_SQL_INDICATORS) {
            if (containsWord(upperSql, kw)) return false;
        }

        // For selectAll and selectByPrimaryKey: require standard SELECT <include refid="Base_Column_List"/> FROM ...
        if ("selectAll".equals(stmtId) || "selectByPrimaryKey".equals(stmtId)) {
            if (!sawBaseColInclude) return false;
            int selIdx = indexOfWord(upperSql, "SELECT");
            int fromIdx = indexOfWord(upperSql, "FROM");
            if (selIdx < 0 || fromIdx <= selIdx) return false;
            String betweenSelAndFrom = upperSql.substring(selIdx + 6, fromIdx).trim();
            if (!betweenSelAndFrom.isEmpty()) return false;
        }

        // For insert: INSERT INTO <table> (<cols>) VALUES (#{...}, ...) with nothing extra before INTO or after VALUES (...)
        if ("insert".equals(stmtId)) {
            int insIdx = indexOfWord(upperSql, "INSERT");
            int intoIdx = indexOfWord(upperSql, "INTO");
            if (insIdx < 0 || intoIdx <= insIdx || !upperSql.substring(insIdx + 6, intoIdx).trim().isEmpty()) {
                return false;
            }
            int valIdx = indexOfWord(upperSql, "VALUES");
            if (valIdx < 0) return false;
            int open = upperSql.indexOf('(', valIdx);
            int close = upperSql.indexOf(')', open + 1);
            if (open < 0 || close <= open) return false;
            String afterClose = upperSql.substring(close + 1).trim();
            if (!afterClose.isEmpty() && !";".equals(afterClose)) return false;
            String valInner = upperSql.substring(open + 1, close).trim();
            if (valInner.isEmpty()) return false;
            for (String item : valInner.split(",")) {
                if (!isPlainHashPlaceholder(item.trim())) {
                    return false;
                }
            }
        }

        // For insertSelective: require standard <trim> blocks containing only simple <if> column / #{prop} entries
        if ("insertSelective".equals(stmtId)) {
            XmlTag[] trims = tag.findSubTags("trim");
            if (trims.length != 2) return false;
            int insIdx = indexOfWord(upperSql, "INSERT");
            int intoIdx = indexOfWord(upperSql, "INTO");
            if (insIdx < 0 || intoIdx <= insIdx || !upperSql.substring(insIdx + 6, intoIdx).trim().isEmpty()) {
                return false;
            }
            // No non-whitespace SQL outside <if> inside each <trim>, and each <if> must be a simple column or #{prop}
            for (int ti = 0; ti < trims.length; ti++) {
                if (hasNonWhitespaceDirectText(trims[ti])) return false;
                for (XmlTag child : trims[ti].getSubTags()) {
                    if (!"if".equals(child.getName())) return false;
                    String body = child.getValue().getText().trim();
                    if (body.endsWith(",")) body = body.substring(0, body.length() - 1).trim();
                    if (ti == 0) {
                        if (!isSimpleColumnToken(body)) return false;
                    } else {
                        if (!isPlainHashPlaceholder(body)) return false;
                    }
                }
            }
        }

        // For updateByPrimaryKey: every SET assignment must be <col> = #{<prop>}
        Set<String> updatedSetCols = new HashSet<>();
        if ("updateByPrimaryKey".equals(stmtId)) {
            int setIdx = indexOfWord(upperSql, "SET");
            int whereIdx = indexOfWord(upperSql, "WHERE");
            if (setIdx < 0 || whereIdx <= setIdx) return false;
            String setPart = upperSql.substring(setIdx + 3, whereIdx).trim();
            if (setPart.isEmpty()) return false;
            for (String assign : setPart.split(",")) {
                String col = extractSimpleAssignmentColumn(assign);
                if (col == null) return false;
                updatedSetCols.add(col);
            }
        }

        // For selectAll: must not have a WHERE clause (e.g. soft-delete WHERE deleted = 0)
        if ("selectAll".equals(stmtId)) {
            return !containsWord(upperSql, "WHERE");
        }

        // For by-PK statements: WHERE clause must only contain simple equality predicates <col> = #{<prop>}
        if ("selectByPrimaryKey".equals(stmtId) || "deleteByPrimaryKey".equals(stmtId)
                || "updateByPrimaryKey".equals(stmtId)) {
            int whereIdx = indexOfWord(upperSql, "WHERE");
            if (whereIdx < 0) return false;
            String wherePart = upperSql.substring(whereIdx + 5).trim();
            if (wherePart.endsWith(";")) wherePart = wherePart.substring(0, wherePart.length() - 1).trim();
            if (containsWord(wherePart, "OR") || containsWord(wherePart, "LIKE")
                    || containsWord(wherePart, "IN") || containsWord(wherePart, "IS")
                    || wherePart.contains("!") || wherePart.contains("<") || wherePart.contains(">")) {
                return false;
            }
            String[] preds = wherePart.split("\\bAND\\b");
            for (String p : preds) {
                String col = extractSimpleAssignmentColumn(p);
                if (col == null) return false;
                // Protect optimistic locking / custom filters (e.g. WHERE id = #{id} AND version = #{version})
                if (!updatedSetCols.isEmpty() && updatedSetCols.contains(col) && table.findColumn(col) != null
                        && !table.findColumn(col).primaryKey) {
                    return false;
                }
            }
        }

        return true;
    }

    private static boolean hasDescendantNamed(@NotNull XmlTag tag, @NotNull String name) {
        for (XmlTag sub : PsiTreeUtil.findChildrenOfType(tag, XmlTag.class)) {
            if (sub != tag && name.equals(sub.getName())) return true;
        }
        return false;
    }

    private static final class SelectiveAssignment {
        final String column;
        final String property;

        SelectiveAssignment(String column, String property) {
            this.column = column;
            this.property = property;
        }
    }

    /**
     * Accepts ONLY the exact structure emitted by
     * {@link CrudCodeGenerator}'s updateByPrimaryKeySelective choose template:
     * UPDATE table / choose [when test="p1 != null or ..."] SET trim-if assignments WHERE pk = #{...}
     * [/when] [otherwise]SET c1 = c1 WHERE 1 = 0[/otherwise] / choose.
     * Any custom expression, extra tag/attribute/comment, altered fallback branch, unsafe empty-update
     * fallback, or mismatched test/property/column shape is rejected so the statement is preserved untouched.
     */
    private static boolean isValidGeneratedChooseSelectiveUpdate(@NotNull XmlTag tag,
                                                                 @NotNull DatabaseMetadataModel.TableMetadata table,
                                                                 @Nullable Map<String, String> propOverrides) {
        List<XmlTag> direct = Arrays.asList(tag.getSubTags());
        if (direct.size() != 1 || !"choose".equals(direct.get(0).getName())) return false;
        XmlTag choose = direct.get(0);
        String beforeChoose = directTextBefore(tag, choose);
        String afterChoose = directTextAfter(tag, choose);
        if (beforeChoose == null || afterChoose == null || !afterChoose.isBlank()) return false;
        if (!isUpdateTablePrefix(beforeChoose, table)) return false;

        if (choose.getAttributes().length != 0) return false;
        if (!isBlankDirectText(choose)) return false;
        List<XmlTag> branches = Arrays.asList(choose.getSubTags());
        if (branches.size() != 2) return false;
        XmlTag when = branches.get(0);
        XmlTag otherwise = branches.get(1);
        if (!"when".equals(when.getName()) || !"otherwise".equals(otherwise.getName())) return false;
        if (!directTextBefore(choose, when).isBlank()) return false;
        if (!directTextBetween(choose, when, otherwise).isBlank()
                || !directTextAfter(choose, otherwise).isBlank()) return false;

        if (!hasOnlyAttribute(when, "test")) return false;
        List<String> testProps = parseSimpleNullCheckList(when.getAttributeValue("test"));
        if (testProps == null || testProps.isEmpty()) return false;

        List<XmlTag> whenChildren = Arrays.asList(when.getSubTags());
        if (whenChildren.size() != 1 || !"trim".equals(whenChildren.get(0).getName())) return false;
        XmlTag trim = whenChildren.get(0);
        String beforeTrim = directTextBefore(when, trim);
        String afterTrim = directTextAfter(when, trim);
        if (beforeTrim == null || afterTrim == null) return false;
        if (!isSingleKeyword(beforeTrim, "SET")) return false;
        if (!hasOnlyAttribute(trim, "suffixOverrides")) return false;
        String suffixOverrides = trim.getAttributeValue("suffixOverrides");
        if (suffixOverrides == null || !",".equals(suffixOverrides.trim())) return false;
        if (hasNonWhitespaceDirectText(trim)) return false;

        List<XmlTag> ifs = Arrays.asList(trim.getSubTags());
        if (ifs.isEmpty() || ifs.size() != testProps.size()) return false;
        Set<String> assignmentColumns = new LinkedHashSet<>();
        Set<String> assignmentProps = new LinkedHashSet<>();
        String firstColumn = null;
        for (int i = 0; i < ifs.size(); i++) {
            XmlTag ifTag = ifs.get(i);
            if (!"if".equals(ifTag.getName())) return false;
            if (!hasOnlyAttribute(ifTag, "test")) return false;
            String testProp = parseSingleSimpleNullCheck(ifTag.getAttributeValue("test"));
            if (testProp == null || !testProp.equals(testProps.get(i))) return false;
            if (ifTag.getSubTags().length > 0) return false;
            SelectiveAssignment assign = parseSelectiveAssignment(ifTag.getValue().getText());
            if (assign == null || !assign.property.equals(testProp)) return false;
            if (!assignmentColumns.add(assign.column) || !assignmentProps.add(assign.property)) return false;
            DatabaseMetadataModel.ColumnMetadata assignCol = table.findColumn(assign.column);
            if (assignCol == null || assignCol.primaryKey) return false;
            if (!CrudCodeGenerator.propertyNameForColumn(assignCol, propOverrides).equals(assign.property)) return false;
            if (firstColumn == null) firstColumn = assign.column;
        }

        List<SelectiveAssignment> whereAssignments = parseSimpleWhereClause(afterTrim);
        if (!isValidPrimaryKeyWhere(whereAssignments, assignmentColumns, table, propOverrides)) return false;

        return isValidEmptyUpdateFallback(otherwise, firstColumn);
    }

    /**
     * Accepts the older generated dynamic {@code <set>} form only when every nested tag is a simple
     * {@code <if test="p != null">col = #{p},</if>} whose property matches the test, followed by a simple
     * equality WHERE predicate that is disjoint from the assigned columns.
     */
    private static boolean isValidGeneratedSetSelectiveUpdate(@NotNull XmlTag tag,
                                                              @NotNull DatabaseMetadataModel.TableMetadata table,
                                                              @Nullable Map<String, String> propOverrides) {
        List<XmlTag> direct = Arrays.asList(tag.getSubTags());
        if (direct.size() != 1 || !"set".equals(direct.get(0).getName())) return false;
        XmlTag set = direct.get(0);
        String beforeSet = directTextBefore(tag, set);
        String afterSet = directTextAfter(tag, set);
        if (beforeSet == null || afterSet == null) return false;
        if (!isUpdateTablePrefix(beforeSet, table)) return false;
        if (set.getAttributes().length != 0) return false;
        if (hasNonWhitespaceDirectText(set)) return false;

        List<XmlTag> ifs = Arrays.asList(set.getSubTags());
        if (ifs.isEmpty()) return false;
        Set<String> assignmentColumns = new LinkedHashSet<>();
        Set<String> assignmentProps = new LinkedHashSet<>();
        for (XmlTag ifTag : ifs) {
            if (!"if".equals(ifTag.getName())) return false;
            if (!hasOnlyAttribute(ifTag, "test")) return false;
            String testProp = parseSingleSimpleNullCheck(ifTag.getAttributeValue("test"));
            if (testProp == null) return false;
            if (ifTag.getSubTags().length > 0) return false;
            SelectiveAssignment assign = parseSelectiveAssignment(ifTag.getValue().getText());
            if (assign == null || !assign.property.equals(testProp)) return false;
            if (!assignmentColumns.add(assign.column) || !assignmentProps.add(assign.property)) return false;
            DatabaseMetadataModel.ColumnMetadata assignCol = table.findColumn(assign.column);
            if (assignCol == null || assignCol.primaryKey) return false;
            if (!CrudCodeGenerator.propertyNameForColumn(assignCol, propOverrides).equals(assign.property)) return false;
        }

        List<SelectiveAssignment> whereAssignments = parseSimpleWhereClause(afterSet);
        return isValidPrimaryKeyWhere(whereAssignments, assignmentColumns, table, propOverrides);
    }

    private static boolean isValidPrimaryKeyWhere(@Nullable List<SelectiveAssignment> whereAssignments,
                                                  @NotNull Set<String> assignmentColumns,
                                                  @NotNull DatabaseMetadataModel.TableMetadata table,
                                                  @Nullable Map<String, String> propOverrides) {
        if (whereAssignments == null || whereAssignments.isEmpty()
                || whereAssignments.size() != table.primaryKeyColumns.size()) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        for (SelectiveAssignment where : whereAssignments) {
            if (!seen.add(where.column)) return false;
            if (assignmentColumns.contains(where.column)) return false;
            DatabaseMetadataModel.ColumnMetadata pk = table.findColumn(where.column);
            if (pk == null || !pk.primaryKey) return false;
            if (!CrudCodeGenerator.propertyNameForColumn(pk, propOverrides).equals(where.property)) return false;
        }
        return seen.size() == table.primaryKeyColumns.size();
    }

    private static boolean isValidEmptyUpdateFallback(@NotNull XmlTag otherwise, @Nullable String expectedFirstColumn) {
        if (otherwise.getAttributes().length != 0) return false;
        if (otherwise.getSubTags().length > 0) return false;
        if (expectedFirstColumn == null) return false;
        String text = otherwise.getValue().getText();
        if (text.contains("<![CDATA[") || text.contains("<!--")) return false;
        SqlLexer.LexResult lex = SqlLexer.lex(text);
        if (lex.hasUnclosedLiteralOrComment) return false;
        List<SqlLexer.Token> toks = lex.significantTokens;
        if (toks.size() != 8) return false;
        if (!toks.get(0).isKeyword("SET")) return false;
        if (!isColumnToken(toks.get(1))) return false;
        if (!toks.get(2).isOperator("=")) return false;
        if (!isColumnToken(toks.get(3))) return false;
        if (!toks.get(4).isKeyword("WHERE")) return false;
        if (toks.get(5).kind != SqlLexer.Kind.NUMBER || !"1".equals(toks.get(5).text)) return false;
        if (!toks.get(6).isOperator("=")) return false;
        if (toks.get(7).kind != SqlLexer.Kind.NUMBER || !"0".equals(toks.get(7).text)) return false;
        SqlLexer.Token firstTok = toks.get(1);
        SqlLexer.Token secondTok = toks.get(3);
        String firstRaw = firstTok.kind == SqlLexer.Kind.QUOTED_IDENT ? firstTok.unquoted : firstTok.text;
        String secondRaw = secondTok.kind == SqlLexer.Kind.QUOTED_IDENT ? secondTok.unquoted : secondTok.text;
        String lhs = LocalSchemaModel.normalizeIdentifier(firstRaw);
        String rhs = LocalSchemaModel.normalizeIdentifier(secondRaw);
        return lhs.equals(rhs) && lhs.equals(expectedFirstColumn);
    }

    private static boolean isUpdateTablePrefix(@NotNull String text,
                                               @NotNull DatabaseMetadataModel.TableMetadata table) {
        if (text.contains("<![CDATA[") || text.contains("<!--")) return false;
        SqlLexer.LexResult lex = SqlLexer.lex(text);
        if (lex.hasUnclosedLiteralOrComment) return false;
        List<SqlLexer.Token> toks = lex.significantTokens;
        if (toks.size() < 2 || !toks.get(0).isKeyword("UPDATE")) return false;
        List<String> segments = new ArrayList<>();
        boolean expectIdent = true;
        for (int i = 1; i < toks.size(); i++) {
            SqlLexer.Token t = toks.get(i);
            if (expectIdent) {
                if (!isColumnToken(t)) return false;
                String raw = t.kind == SqlLexer.Kind.QUOTED_IDENT ? t.unquoted : t.text;
                String norm = LocalSchemaModel.normalizeIdentifier(raw);
                if (norm.isEmpty()) return false;
                segments.add(norm);
                expectIdent = false;
            } else {
                if (!t.isPunct(".")) return false;
                expectIdent = true;
            }
        }
        if (expectIdent || segments.isEmpty() || segments.size() > 2) return false;
        String expectedTable = LocalSchemaModel.normalizeIdentifier(table.tableName);
        if (!segments.get(segments.size() - 1).equals(expectedTable)) return false;
        if (segments.size() == 2 && table.schemaName != null && !table.schemaName.isBlank()) {
            String expectedSchema = LocalSchemaModel.normalizeIdentifier(table.schemaName);
            if (!segments.get(0).equals(expectedSchema)) return false;
        }
        return true;
    }

    private static boolean isSingleKeyword(@NotNull String text, @NotNull String keyword) {
        if (text.contains("<![CDATA[") || text.contains("<!--")) return false;
        SqlLexer.LexResult lex = SqlLexer.lex(text);
        if (lex.hasUnclosedLiteralOrComment) return false;
        List<SqlLexer.Token> toks = lex.significantTokens;
        return toks.size() == 1 && toks.get(0).isKeyword(keyword);
    }

    private static boolean isColumnToken(@NotNull SqlLexer.Token tok) {
        return tok.kind == SqlLexer.Kind.WORD || tok.kind == SqlLexer.Kind.QUOTED_IDENT;
    }

    @Nullable
    private static SelectiveAssignment parseSelectiveAssignment(@NotNull String body) {
        String trimmed = body.trim();
        if (trimmed.endsWith(",")) trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        if (trimmed.contains("<![CDATA[") || trimmed.contains("<!--")) return null;
        SqlLexer.LexResult lex = SqlLexer.lex(trimmed);
        if (lex.hasUnclosedLiteralOrComment) return null;
        List<SqlLexer.Token> toks = lex.significantTokens;
        if (toks.size() != 3) return null;
        if (!isColumnToken(toks.get(0)) || !toks.get(1).isOperator("=")) return null;
        if (toks.get(2).kind != SqlLexer.Kind.PLACEHOLDER_HASH) return null;
        String prop = toks.get(2).unquoted;
        if (!isSimplePropertyName(prop)) return null;
        SqlLexer.Token colTok = toks.get(0);
        String rawCol = colTok.kind == SqlLexer.Kind.QUOTED_IDENT ? colTok.unquoted : colTok.text;
        return new SelectiveAssignment(LocalSchemaModel.normalizeIdentifier(rawCol), prop);
    }

    @Nullable
    private static List<SelectiveAssignment> parseSimpleWhereClause(@NotNull String text) {
        if (text.contains("<![CDATA[") || text.contains("<!--")) return null;
        SqlLexer.LexResult lex = SqlLexer.lex(text);
        if (lex.hasUnclosedLiteralOrComment) return null;
        List<SqlLexer.Token> toks = lex.significantTokens;
        if (toks.size() < 4 || !toks.get(0).isKeyword("WHERE")) return null;
        List<SelectiveAssignment> preds = new ArrayList<>();
        int i = 1;
        while (i < toks.size()) {
            if (i + 2 >= toks.size()) return null;
            SqlLexer.Token colTok = toks.get(i);
            SqlLexer.Token eqTok = toks.get(i + 1);
            SqlLexer.Token phTok = toks.get(i + 2);
            if (!isColumnToken(colTok) || !eqTok.isOperator("=")) return null;
            if (phTok.kind != SqlLexer.Kind.PLACEHOLDER_HASH || !isSimplePropertyName(phTok.unquoted)) return null;
            String rawCol = colTok.kind == SqlLexer.Kind.QUOTED_IDENT ? colTok.unquoted : colTok.text;
            preds.add(new SelectiveAssignment(LocalSchemaModel.normalizeIdentifier(rawCol), phTok.unquoted));
            i += 3;
            if (i == toks.size()) break;
            if (!toks.get(i).isKeyword("AND")) return null;
            i++;
        }
        return preds.isEmpty() ? null : preds;
    }

    @Nullable
    private static List<String> parseSimpleNullCheckList(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split("\\s+or\\s+");
        List<String> props = new ArrayList<>();
        for (String part : parts) {
            String prop = parseSingleSimpleNullCheck(part);
            if (prop == null) return null;
            props.add(prop);
        }
        return props;
    }

    @Nullable
    private static String parseSingleSimpleNullCheck(@Nullable String raw) {
        if (raw == null) return null;
        String test = raw.trim();
        int neq = test.indexOf("!=");
        if (neq <= 0 || test.indexOf("!=", neq + 2) >= 0) return null;
        String lhs = test.substring(0, neq).trim();
        String rhs = test.substring(neq + 2).trim();
        if (!"null".equals(rhs) || !isSimplePropertyName(lhs)) return null;
        return lhs;
    }

    private static boolean isSimplePropertyName(@Nullable String prop) {
        if (prop == null || prop.isEmpty()) return false;
        if (!Character.isJavaIdentifierStart(prop.charAt(0))) return false;
        for (int i = 1; i < prop.length(); i++) {
            if (!Character.isJavaIdentifierPart(prop.charAt(i))) return false;
        }
        return true;
    }

    private static boolean hasOnlyAttribute(@NotNull XmlTag tag, @NotNull String name) {
        XmlAttribute[] attrs = tag.getAttributes();
        return attrs.length == 1 && name.equals(attrs[0].getName())
                && attrs[0].getValue() != null && !attrs[0].getValue().isBlank();
    }

    private static boolean isBlankDirectText(@NotNull XmlTag tag) {
        for (PsiElement child = tag.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof com.intellij.psi.xml.XmlText && !child.getText().isBlank()) return false;
        }
        return true;
    }

    @Nullable
    private static String directTextBefore(@NotNull XmlTag parent, @NotNull PsiElement target) {
        StringBuilder sb = new StringBuilder();
        boolean found = false;
        for (PsiElement child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child == target) {
                found = true;
                break;
            }
            if (child instanceof XmlTag) return null;
            if (child instanceof com.intellij.psi.xml.XmlText) sb.append(child.getText());
        }
        return found ? sb.toString() : null;
    }

    @Nullable
    private static String directTextAfter(@NotNull XmlTag parent, @NotNull PsiElement target) {
        StringBuilder sb = new StringBuilder();
        boolean found = false;
        for (PsiElement child = target.getNextSibling(); child != null; child = child.getNextSibling()) {
            if (child instanceof XmlTag) return null;
            if (child instanceof com.intellij.psi.xml.XmlText) sb.append(child.getText());
            found = true;
        }
        return found ? sb.toString() : "";
    }

    @NotNull
    private static String directTextBetween(@NotNull XmlTag parent, @NotNull PsiElement first, @NotNull PsiElement second) {
        StringBuilder sb = new StringBuilder();
        boolean started = false;
        for (PsiElement child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child == first) {
                started = true;
                continue;
            }
            if (child == second) break;
            if (started && child instanceof com.intellij.psi.xml.XmlText) sb.append(child.getText());
            if (started && child instanceof XmlTag) return "nonblank";
        }
        return sb.toString();
    }

    private static boolean hasOnlyStandardManagedAttributes(@NotNull XmlTag tag, @NotNull String stmtId) {
        for (XmlAttribute attr : tag.getAttributes()) {
            String name = attr.getName();
            String val = attr.getValue();
            if ("id".equals(name)) continue;
            if (("selectAll".equals(stmtId) || "selectByPrimaryKey".equals(stmtId)) && "resultMap".equals(name)) {
                if (!CrudCodeGenerator.BASE_RESULT_MAP_ID.equals(val)) return false;
                continue;
            }
            if (("insert".equals(stmtId) || "insertSelective".equals(stmtId))
                    && ("useGeneratedKeys".equals(name) || "keyProperty".equals(name) || "keyColumn".equals(name))) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean hasNonWhitespaceDirectText(@NotNull XmlTag tag) {
        for (PsiElement child = tag.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof com.intellij.psi.xml.XmlText && !child.getText().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPlainHashPlaceholder(@NotNull String token) {
        if (!token.startsWith("#{") || !token.endsWith("}")) return false;
        String inner = token.substring(2, token.length() - 1).trim();
        if (inner.isEmpty() || inner.contains(",") || inner.contains("{") || inner.contains("}")) return false;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (!(Character.isJavaIdentifierPart(c) || c == '.')) return false;
        }
        return true;
    }

    private static boolean isSimpleColumnToken(@NotNull String token) {
        String stripped = LocalSchemaModel.stripQuotes(token.trim());
        if (stripped.isEmpty()) return false;
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (c == '(' || c == ')' || c == '\'' || c == ',' || c == ';' || c == '=' || Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private static String extractSimpleAssignmentColumn(@NotNull String expr) {
        String trimmed = expr.trim();
        int eq = trimmed.indexOf('=');
        if (eq <= 0 || trimmed.indexOf('=', eq + 1) >= 0) return null;
        String lhs = trimmed.substring(0, eq).trim();
        String rhs = trimmed.substring(eq + 1).trim();
        if (!isSimpleColumnToken(lhs) || !isPlainHashPlaceholder(rhs)) return null;
        return LocalSchemaModel.normalizeIdentifier(lhs);
    }

    private static boolean isStandardColumnList(@NotNull XmlTag sqlTag) {
        if (sqlTag.getSubTags().length > 0) return false;
        String text = sqlTag.getValue().getText();
        if (text.contains("<!--") || text.contains("--") || text.contains("/*")
                || text.contains("(") || text.contains("${") || text.contains("#{")) {
            return false;
        }
        return !containsWord(text.toUpperCase(Locale.ROOT), "AS");
    }

    @NotNull
    private static String extractSqlBodyUpper(@NotNull XmlTag tag) {
        StringBuilder sb = new StringBuilder();
        collectText(tag, sb);
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    private static void collectText(@NotNull PsiElement el, @NotNull StringBuilder out) {
        for (PsiElement child = el.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof com.intellij.psi.xml.XmlText) {
                out.append(' ').append(child.getText());
            } else if (child instanceof XmlTag) {
                collectText(child, out);
            }
        }
    }

    private static boolean containsWord(@NotNull String upperText, @NotNull String word) {
        return indexOfWord(upperText, word) >= 0;
    }

    private static int indexOfWord(@NotNull String upperText, @NotNull String word) {
        int from = 0;
        int len = word.length();
        int total = upperText.length();
        while ((from = upperText.indexOf(word, from)) >= 0) {
            boolean startOk = from == 0 || !Character.isJavaIdentifierPart(upperText.charAt(from - 1));
            boolean endOk = (from + len >= total) || !Character.isJavaIdentifierPart(upperText.charAt(from + len));
            if (startOk && endOk) return from;
            from += len;
        }
        return -1;
    }

    static boolean isMyBatisMapperTag(@Nullable XmlTag tag) {
        return MapperXmlSupport.isMapper(tag);
    }

    static boolean isUnprefixedMyBatisTag(@NotNull XmlTag tag) {
        return MapperXmlSupport.isMapperTag(tag);
    }

    @Nullable
    private static XmlTag findUniqueTopLevelTag(@NotNull XmlTag root, @NotNull String tagName, @NotNull String id) {
        List<XmlTag> matches = new ArrayList<>();
        for (XmlTag sub : root.getSubTags()) {
            if (!isUnprefixedMyBatisTag(sub)) continue;
            if (tagName.equals(sub.getName()) && id.equals(sub.getAttributeValue("id"))) {
                matches.add(sub);
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    @NotNull
    private static List<XmlTag> findAllTopLevelTagsById(@NotNull XmlTag root, @NotNull String id) {
        List<XmlTag> matches = new ArrayList<>();
        for (XmlTag sub : root.getSubTags()) {
            if (!isUnprefixedMyBatisTag(sub)) continue;
            if (id.equals(sub.getAttributeValue("id"))) {
                matches.add(sub);
            }
        }
        return matches;
    }

    @NotNull
    private static List<XmlTag> findAllTopLevelTagsByTagAndId(@NotNull XmlTag root,
                                                              @NotNull String tagName,
                                                              @NotNull String id) {
        List<XmlTag> matches = new ArrayList<>();
        for (XmlTag sub : root.getSubTags()) {
            if (!isUnprefixedMyBatisTag(sub)) continue;
            if (tagName.equals(sub.getName()) && id.equals(sub.getAttributeValue("id"))) {
                matches.add(sub);
            }
        }
        return matches;
    }

    private static boolean isSimpleNullCheckTest(@NotNull String test) {
        String trimmed = test.trim();
        return trimmed.matches("[A-Za-z_$][A-Za-z0-9_$]*\\s*!=\\s*null");
    }

    private static boolean isEnumOrCustomDomainType(@NotNull PsiType type) {
        if (type instanceof PsiPrimitiveType) return false;
        if (type instanceof PsiArrayType) {
            return !PsiType.BYTE.equals(((PsiArrayType) type).getComponentType());
        }
        PsiClass resolved = com.intellij.psi.util.PsiUtil.resolveClassInType(type);
        if (resolved != null && resolved.isEnum()) return true;
        return !CodegenSupport.isScalarMappableType(type);
    }

    private static void updateAccessorTypesIfStandard(@NotNull PsiClass cls,
                                                      @NotNull String fieldName,
                                                      @NotNull String newSimpleType,
                                                      @NotNull PsiElementFactory factory,
                                                      @NotNull List<String> warnings) {
        String cap = CrudCodeGenerator.capitalize(fieldName);
        PsiMethod getter = findZeroArgMethod(cls, "get" + cap);
        if (getter == null) getter = findZeroArgMethod(cls, "is" + cap);
        if (getter != null && getter.getReturnTypeElement() != null) {
            if (isTrivialGetter(getter, fieldName)) {
                getter.getReturnTypeElement().replace(factory.createTypeElementFromText(newSimpleType, cls));
            } else {
                warnings.add("Preserved customized getter '" + getter.getName() + "()' signature; update manually for new type " + newSimpleType + ".");
            }
        }
        PsiMethod setter = findSingleArgMethod(cls, "set" + cap);
        if (setter != null) {
            PsiParameter[] params = setter.getParameterList().getParameters();
            if (params.length == 1 && params[0].getTypeElement() != null) {
                if (isTrivialSetter(setter, fieldName)) {
                    params[0].getTypeElement().replace(factory.createTypeElementFromText(newSimpleType, cls));
                } else {
                    warnings.add("Preserved customized setter '" + setter.getName() + "(...)' signature; update manually for new type " + newSimpleType + ".");
                }
            }
        }
    }

    private static boolean isTrivialGetter(@NotNull PsiMethod method, @NotNull String fieldName) {
        PsiCodeBlock body = method.getBody();
        if (body == null) return false;
        PsiStatement[] stmts = body.getStatements();
        if (stmts.length != 1 || !(stmts[0] instanceof PsiReturnStatement)) return false;
        PsiExpression ret = ((PsiReturnStatement) stmts[0]).getReturnValue();
        if (ret == null) return false;
        String text = ret.getText().trim();
        return text.equals(fieldName) || text.equals("this." + fieldName);
    }

    private static boolean isTrivialSetter(@NotNull PsiMethod method, @NotNull String fieldName) {
        PsiCodeBlock body = method.getBody();
        if (body == null) return false;
        PsiStatement[] stmts = body.getStatements();
        if (stmts.length != 1 || !(stmts[0] instanceof PsiExpressionStatement)) return false;
        PsiExpression expr = ((PsiExpressionStatement) stmts[0]).getExpression();
        if (!(expr instanceof PsiAssignmentExpression)) return false;
        String lhs = ((PsiAssignmentExpression) expr).getLExpression().getText().trim();
        return lhs.equals(fieldName) || lhs.equals("this." + fieldName);
    }

    @Nullable
    private static PsiField findLastField(@NotNull PsiClass cls) {
        PsiField[] fields = cls.getFields();
        return fields.length > 0 ? fields[fields.length - 1] : null;
    }

    @Nullable
    private static PsiMethod findZeroArgMethod(@NotNull PsiClass cls, @NotNull String name) {
        for (PsiMethod m : cls.findMethodsByName(name, false)) {
            if (m.getParameterList().getParametersCount() == 0) return m;
        }
        return null;
    }

    @Nullable
    private static PsiMethod findSingleArgMethod(@NotNull PsiClass cls, @NotNull String name) {
        for (PsiMethod m : cls.findMethodsByName(name, false)) {
            if (m.getParameterList().getParametersCount() == 1) return m;
        }
        return null;
    }

    private static boolean hasMyBatisSqlAnnotation(@NotNull PsiMethod method) {
        for (PsiAnnotation ann : method.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && qn.startsWith("org.apache.ibatis.annotations.")
                    && (qn.endsWith("Select") || qn.endsWith("Insert") || qn.endsWith("Update")
                    || qn.endsWith("Delete") || qn.endsWith("Provider"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean pkParametersMatch(@NotNull PsiMethod method,
                                             @NotNull DatabaseMetadataModel.TableMetadata table,
                                             boolean useParamAnnotation,
                                             @Nullable Map<String, String> propOverrides) {
        PsiParameter[] params = method.getParameterList().getParameters();
        if (params.length != table.primaryKeyColumns.size()) return false;
        boolean composite = table.hasCompositePrimaryKey();
        for (int i = 0; i < params.length; i++) {
            DatabaseMetadataModel.ColumnMetadata pk = table.primaryKeyColumns.get(i);
            CodegenSupport.JavaTypeSpec expected = CrudCodeGenerator.resolveJavaType(pk.sqlType);
            String actualBoxed = CodegenSupport.boxedCanonicalName(params[i].getType());
            if (!isEquivalentJavaType(actualBoxed, expected.fqn)) return false;

            String expectedProp = CrudCodeGenerator.propertyNameForColumn(pk, propOverrides);
            String actualParamAlias = extractParamAlias(params[i]);
            if (composite && useParamAnnotation) {
                if (!expectedProp.equals(actualParamAlias)) return false;
            } else if (!composite && actualParamAlias != null && !expectedProp.equals(actualParamAlias)) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private static String extractParamAlias(@NotNull PsiParameter parameter) {
        PsiAnnotation ann = parameter.getAnnotation(CodegenSupport.PARAM_ANNOTATION);
        if (ann == null) return null;
        PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue("value");
        if (val == null) return null;
        Object evaluated = JavaPsiFacade.getInstance(parameter.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(val);
        if (evaluated instanceof String && !((String) evaluated).isBlank()) {
            return ((String) evaluated).trim();
        }
        return null;
    }

    private static boolean addImportIfNoCollision(@NotNull PsiJavaFile file,
                                                  @NotNull PsiClass cls,
                                                  @NotNull String fqn,
                                                  @NotNull String simpleName,
                                                  @NotNull Set<String> requiredImports) {
        if (simpleName.equals(cls.getName())) {
            String clsFqn = cls.getQualifiedName();
            if (!fqn.equals(clsFqn)) return false;
        }
        PsiImportList importList = file.getImportList();
        if (importList != null) {
            for (PsiImportStatement stmt : importList.getImportStatements()) {
                String existingFqn = stmt.getQualifiedName();
                if (existingFqn == null || existingFqn.equals(fqn)) continue;
                int dot = existingFqn.lastIndexOf('.');
                String existingSimple = dot >= 0 ? existingFqn.substring(dot + 1) : existingFqn;
                if (simpleName.equals(existingSimple)) {
                    return false;
                }
            }
        }
        for (String pending : requiredImports) {
            if (pending.equals(fqn)) return true;
            int dot = pending.lastIndexOf('.');
            String pendingSimple = dot >= 0 ? pending.substring(dot + 1) : pending;
            if (simpleName.equals(pendingSimple)) {
                return false;
            }
        }
        requiredImports.add(fqn);
        return true;
    }

    @NotNull
    private static String resolveTypeRefForFile(@NotNull PsiJavaFile file,
                                                @NotNull PsiClass cls,
                                                @NotNull CodegenSupport.JavaTypeSpec spec,
                                                @NotNull Set<String> requiredImports) {
        if (!spec.needsImport) {
            if (spec.fqn.startsWith("java.lang.") && hasSimpleNameCollision(file, cls, spec.fqn, spec.simpleName, requiredImports)) {
                return spec.fqn;
            }
            return spec.simpleName;
        }
        boolean ok = addImportIfNoCollision(file, cls, spec.fqn, spec.simpleName, requiredImports);
        return ok ? spec.simpleName : spec.fqn;
    }

    private static boolean hasSimpleNameCollision(@NotNull PsiJavaFile file,
                                                  @NotNull PsiClass cls,
                                                  @NotNull String fqn,
                                                  @NotNull String simpleName,
                                                  @NotNull Set<String> requiredImports) {
        if (simpleName.equals(cls.getName()) && !fqn.equals(cls.getQualifiedName())) return true;
        PsiImportList importList = file.getImportList();
        if (importList != null) {
            for (PsiImportStatement stmt : importList.getImportStatements()) {
                String existingFqn = stmt.getQualifiedName();
                if (existingFqn == null || existingFqn.equals(fqn)) continue;
                int dot = existingFqn.lastIndexOf('.');
                String existingSimple = dot >= 0 ? existingFqn.substring(dot + 1) : existingFqn;
                if (simpleName.equals(existingSimple)) return true;
            }
        }
        for (String pending : requiredImports) {
            if (pending.equals(fqn)) continue;
            int dot = pending.lastIndexOf('.');
            String pendingSimple = dot >= 0 ? pending.substring(dot + 1) : pending;
            if (simpleName.equals(pendingSimple)) return true;
        }
        return false;
    }

    private static boolean isEquivalentJavaType(@NotNull String currentBoxed, @NotNull String targetFqn) {
        if (currentBoxed.equals(targetFqn)) return true;
        // Treat simple name equality as equivalent ONLY when currentBoxed has no package qualifier
        // (unresolved import in a minimal fixture), so distinct packages like java.sql.Date vs com.acme.Date never conflate.
        if (!currentBoxed.contains(".")) {
            String tgtSimple = targetFqn.contains(".") ? targetFqn.substring(targetFqn.lastIndexOf('.') + 1) : targetFqn;
            return currentBoxed.equals(tgtSimple);
        }
        return false;
    }

    @NotNull
    private static String normalizeXmlWhitespace(@NotNull String xml) {
        return xml.replaceAll("\\s+", " ").trim();
    }
}
