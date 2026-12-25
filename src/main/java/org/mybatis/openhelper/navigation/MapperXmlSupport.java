package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.PsiType;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Narrow public bridge exposing read-only mapper PSI helpers to sibling packages
 * without widening internal implementation classes.
 */
public final class MapperXmlSupport {
    private MapperXmlSupport() {}

    public static boolean isMapper(@Nullable XmlTag tag) {
        return MapperStatements.isMapper(tag);
    }

    public static boolean isMapperTag(@Nullable XmlTag tag) {
        return MapperStatements.isMapperTag(tag);
    }

    public static boolean isStatement(@Nullable XmlTag tag) {
        return tag != null && MapperStatements.isStatement(tag);
    }

    @NotNull
    public static List<XmlTag> statementTargets(@NotNull PsiMethod method) {
        List<XmlAttributeValue> attrValues = MapperIndex.targets(method);
        List<XmlTag> tags = new java.util.ArrayList<>(attrValues.size());
        for (XmlAttributeValue v : attrValues) {
            XmlTag t = XmlIdReferences.tagOf(v);
            if (t != null) tags.add(t);
        }
        return tags;
    }

    @NotNull
    public static Set<PsiMethod> statementMethods(@NotNull XmlAttributeValue idValue) {
        return MapperStatements.methods(idValue);
    }

    @Nullable
    public static XmlTag mapperRoot(@Nullable XmlTag tag, boolean requireNamespace) {
        return XmlIdReferences.mapperRoot(tag, requireNamespace);
    }

    public static boolean isInsideResultMap(@Nullable XmlTag tag) {
        return tag != null && XmlIdReferences.isInsideResultMap(tag);
    }

    @NotNull
    public static List<XmlAttributeValue> resolveIdTargets(@Nullable XmlTag contextTag,
                                                           @Nullable String kind,
                                                           @Nullable String raw) {
        return XmlIdReferences.resolveIdTargets(contextTag, kind, raw);
    }

    @Nullable
    public static XmlTag resolveUniqueResultMapTag(@Nullable XmlTag contextTag, @Nullable String raw) {
        return XmlIdReferences.resolveUniqueResultMapTag(contextTag, raw);
    }

    @NotNull
    public static List<XmlTag> allMapperRoots(@NotNull Project project) {
        return MapperIndex.allMapperRoots(project);
    }

    @NotNull
    public static Map<String, List<XmlAttributeValue>> definitions(@NotNull Project project, @NotNull String kind) {
        return MapperIndex.definitions(project, kind);
    }

    @Nullable
    public static PsiType containerType(@Nullable XmlTag container) {
        return ResultMapModel.containerType(container, new HashSet<>());
    }

    @Nullable
    public static PsiClass resolveUniqueClass(@NotNull Project project, @Nullable String raw, boolean allowAliases) {
        return TypeAliases.resolveUniqueClass(project, raw, allowAliases);
    }

    @Nullable
    public static PsiClass resolveUniqueClass(@NotNull com.intellij.psi.PsiElement context,
                                              @Nullable String raw,
                                              boolean allowAliases) {
        return TypeAliases.resolveUniqueClass(context.getProject(), context, raw, allowAliases);
    }

    @Nullable
    public static String typedPrefix(@NotNull XmlAttributeValue attrValue, int offset) {
        return XmlIdCompletion.typedPrefix(attrValue, offset);
    }

    @Nullable
    public static TextRange trimmedRange(@NotNull TextRange valueRange, @NotNull String inner) {
        return XmlIdReferences.trimmedRange(valueRange, inner);
    }

    @Nullable
    public static XmlTag tagOf(@NotNull XmlAttributeValue value) {
        return XmlIdReferences.tagOf(value);
    }

    public static boolean isMappableInterface(@Nullable PsiClass cls) {
        return MapperCoverage.isMappableInterface(cls);
    }

    public static boolean isMappableMethod(@Nullable PsiMethod method) {
        return MapperCoverage.isMappableMethod(method);
    }

    public static boolean hasSqlAnnotation(@Nullable PsiMethod method) {
        return MapperCoverage.hasSqlAnnotation(method);
    }

    public static boolean isOverloadedInMapper(@NotNull PsiClass owner, @NotNull PsiMethod method) {
        return MapperCoverage.isOverloadedInMapper(owner, method);
    }

    @Nullable
    public static XmlTag uniqueMapperRoot(@NotNull PsiClass owner) {
        return MapperCoverage.uniqueMapperRoot(owner);
    }

    @NotNull
    public static List<XmlTag> mapperRoots(@NotNull Project project, @NotNull String namespace) {
        return MapperIndex.mapperRoots(project, namespace);
    }

    public static boolean containsStatement(@NotNull Project project, @NotNull String namespace, @NotNull String id) {
        return MapperIndex.contains(project, namespace, id);
    }

    @Nullable
    public static PsiClass findMapper(@NotNull Project project, @NotNull String namespace) {
        return MapperStatements.findMapper(project, namespace);
    }

    @NotNull
    public static Set<PsiMethod> visibleMethods(@NotNull PsiClass mapper, @NotNull String name) {
        return MapperStatements.visibleMethods(mapper, name);
    }

    public static boolean isCheckableBean(@Nullable PsiType type) {
        return ResultMapModel.isCheckableBean(type);
    }

    @Nullable
    public static PsiType resolveResultPropertyType(@Nullable PsiType containerType, @Nullable String propertyName) {
        if (containerType == null || propertyName == null || propertyName.isBlank()) return null;
        return ResultMapModel.resolvePathType(containerType, propertyName.trim());
    }

    /**
     * Checks whether a {@code ${...}} placeholder (e.g. {@code ${ew.customSqlSegment}}) references
     * a verified MyBatis-Plus {@code Wrapper} SQL segment parameter on the mapped Java method.
     */
    public static boolean isMyBatisPlusWrapperSegment(@Nullable XmlTag statementTag, @Nullable String placeholderText) {
        if (statementTag == null || placeholderText == null) return false;
        String trimmed = placeholderText.trim();
        if (!trimmed.startsWith("${") || !trimmed.endsWith("}")) return false;
        String expr = trimmed.substring(2, trimmed.length() - 1).trim();
        int dot = expr.indexOf('.');
        if (dot <= 0 || dot >= expr.length() - 1) return false;
        String root = expr.substring(0, dot).trim();
        String prop = expr.substring(dot + 1).trim();
        if (!("customSqlSegment".equals(prop) || "sqlSegment".equals(prop)
                || "sqlSelect".equals(prop) || "sqlSet".equals(prop)
                || "sqlComment".equals(prop) || "sqlFirst".equals(prop))) {
            return false;
        }
        ParameterModel model = ParameterModel.at(statementTag);
        if (model == null) return false;
        ParameterModel.Binding binding = model.roots.get(root);
        return binding != null && org.mybatis.openhelper.spring.SpringMapperModel.isMyBatisPlusWrapperType(binding.type);
    }

    /**
     * Safely formats a single newly inserted or replaced XML tag without reformatting sibling tags
     * in the enclosing mapper XML file. Preserves consecutive spaces inside SQL quotes, comments,
     * placeholders, and CDATA; abandons formatting if the tag cannot be safely formatted.
     */
    @NotNull
    public static XmlTag safeReformatXmlTag(@NotNull Project project, @NotNull XmlTag tag) {
        return MyBatisXmlFormatter.safeReformatXmlTag(project, tag);
    }
}
