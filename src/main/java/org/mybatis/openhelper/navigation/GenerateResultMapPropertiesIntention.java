package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;

import java.util.*;

/**
 * Inserts missing direct Java bean properties into a {@code <resultMap>},
 * {@code <association>}, {@code <collection>}, or {@code <case>} tag in MyBatis DTD order.
 */
public final class GenerateResultMapPropertiesIntention extends PsiElementBaseIntentionAction {
    static final String TEXT = "Insert missing MyBatis resultMap properties";

    @Override
    public @NotNull String getFamilyName() {
        return TEXT;
    }

    @Override
    public @NotNull String getText() {
        return TEXT;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        XmlTag container = targetContainer(element);
        if (container == null) return false;
        return !missingProperties(container).isEmpty();
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        XmlTag container = targetContainer(element);
        if (container == null) return;
        List<ResultMapModel.PropertyInfo> missing = missingProperties(container);
        if (missing.isEmpty()) return;

        boolean hasId = hasExistingIdTag(container);
        List<XmlTag> idTags = new ArrayList<>();
        List<XmlTag> resultTags = new ArrayList<>();
        List<XmlTag> assocTags = new ArrayList<>();
        List<XmlTag> collTags = new ArrayList<>();

        for (ResultMapModel.PropertyInfo prop : missing) {
            if (isCollectionLike(prop.type)) {
                XmlTag tag = container.createChildTag("collection", container.getNamespace(), null, false);
                tag.setAttribute("property", prop.name);
                String ofType = resolveElementFqn(prop.type);
                if (ofType != null) tag.setAttribute("ofType", ofType);
                collTags.add(tag);
            } else if (ResultMapModel.isCheckableBean(prop.type)) {
                XmlTag tag = container.createChildTag("association", container.getNamespace(), null, false);
                tag.setAttribute("property", prop.name);
                PsiClass cls = PsiUtil.resolveClassInType(prop.type);
                if (cls != null && cls.getQualifiedName() != null) {
                    tag.setAttribute("javaType", cls.getQualifiedName());
                }
                assocTags.add(tag);
            } else if (!hasId && isIdProperty(prop)) {
                XmlTag tag = container.createChildTag("id", container.getNamespace(), null, false);
                tag.setAttribute("property", prop.name);
                tag.setAttribute("column", resolveColumnName(prop));
                idTags.add(tag);
                hasId = true;
            } else {
                XmlTag tag = container.createChildTag("result", container.getNamespace(), null, false);
                tag.setAttribute("property", prop.name);
                tag.setAttribute("column", resolveColumnName(prop));
                resultTags.add(tag);
            }
        }

        List<XmlTag> ordered = new ArrayList<>(missing.size());
        ordered.addAll(idTags);
        ordered.addAll(resultTags);
        ordered.addAll(assocTags);
        ordered.addAll(collTags);

        for (XmlTag tag : ordered) {
            insertInDtdOrder(container, tag);
        }
        CodeStyleManager.getInstance(project).reformat(container);
    }

    private static XmlTag targetContainer(PsiElement element) {
        if (element == null || !element.getManager().isInProject(element)) return null;
        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        while (tag != null) {
            if (ResultMapModel.isContainerTag(tag)) {
                return tag;
            }
            tag = tag.getParentTag();
        }
        return null;
    }

    private static List<ResultMapModel.PropertyInfo> missingProperties(XmlTag container) {
        if (PsiTreeUtil.hasErrorElements(container)) return Collections.emptyList();
        // Do not insert inline mappings into association/collection/case that delegate to another resultMap.
        if (!"resultMap".equals(container.getName())) {
            String delegated = container.getAttributeValue("resultMap");
            if (delegated != null && !delegated.isBlank()) return Collections.emptyList();
        }

        PsiType targetType = ResultMapModel.containerType(container, new HashSet<>());
        if (targetType == null || !ResultMapModel.isCheckableBean(targetType)) return Collections.emptyList();

        Set<String> mapped = new HashSet<>();
        if (!collectMappedProperties(container, mapped, new HashSet<>())) {
            // Unresolved or ambiguous extends parent: fail closed to avoid duplicates.
            return Collections.emptyList();
        }

        Map<String, ResultMapModel.PropertyInfo> all = ResultMapModel.propertiesOf(targetType, false);
        List<ResultMapModel.PropertyInfo> missing = new ArrayList<>();
        for (ResultMapModel.PropertyInfo prop : all.values()) {
            if (prop.target instanceof PsiField && isNonPersistentField((PsiField) prop.target)) {
                continue;
            }
            if (!mapped.contains(prop.name)) {
                missing.add(prop);
            }
        }
        return missing;
    }

    private static boolean isNonPersistentField(PsiField field) {
        if (field.hasModifierProperty(PsiModifier.TRANSIENT)) return true;
        if (org.mybatis.openhelper.codegen.CodegenSupport.isNonExistentTableField(field)) return true;
        return field.getAnnotation("javax.persistence.Transient") != null
                || field.getAnnotation("jakarta.persistence.Transient") != null;
    }

    private static boolean isIdProperty(ResultMapModel.PropertyInfo prop) {
        if ("id".equals(prop.name)) return true;
        if (prop.target instanceof PsiField) {
            PsiField f = (PsiField) prop.target;
            return f.getAnnotation("com.baomidou.mybatisplus.annotation.TableId") != null
                    || f.getAnnotation("javax.persistence.Id") != null
                    || f.getAnnotation("jakarta.persistence.Id") != null;
        }
        return false;
    }

    private static String resolveColumnName(ResultMapModel.PropertyInfo prop) {
        if (prop.target instanceof PsiField) {
            String annotated = org.mybatis.openhelper.codegen.CodegenSupport.extractColumnName((PsiField) prop.target);
            if (annotated != null && !annotated.isBlank()) return annotated;
        }
        return camelToSnake(prop.name);
    }

    private static boolean collectMappedProperties(XmlTag container, Set<String> mapped, Set<XmlTag> visited) {
        if (!visited.add(container)) return false;
        for (XmlTag sub : container.getSubTags()) {
            if (!MapperStatements.isMapperTag(sub)) continue;
            String name = sub.getName();
            if ("id".equals(name) || "result".equals(name) || "association".equals(name) || "collection".equals(name)) {
                String prop = sub.getAttributeValue("property");
                if (prop != null && !prop.isBlank()) {
                    String trimmed = prop.trim();
                    mapped.add(trimmed);
                    int dot = trimmed.indexOf('.');
                    if (dot > 0) mapped.add(trimmed.substring(0, dot));
                }
            } else if ("constructor".equals(name)) {
                for (XmlTag arg : sub.getSubTags()) {
                    if (!MapperStatements.isMapperTag(arg)) continue;
                    if ("idArg".equals(arg.getName()) || "arg".equals(arg.getName())) {
                        String argName = arg.getAttributeValue("name");
                        if (argName != null && !argName.isBlank()) mapped.add(argName.trim());
                    }
                }
            }
        }
        if ("resultMap".equals(container.getName())) {
            String ext = container.getAttributeValue("extends");
            if (ext != null && !ext.isBlank()) {
                XmlTag parent = XmlIdReferences.resolveUniqueResultMapTag(container, ext);
                if (parent == null) return false;
                return collectMappedProperties(parent, mapped, visited);
            }
        } else if ("case".equals(container.getName())) {
            XmlTag discriminator = container.getParentTag();
            if (MapperStatements.isMapperTag(discriminator) && "discriminator".equals(discriminator.getName())) {
                XmlTag owner = discriminator.getParentTag();
                if (owner != null && ResultMapModel.isContainerTag(owner)) {
                    return collectMappedProperties(owner, mapped, visited);
                }
            }
        }
        return true;
    }

    private static boolean hasExistingIdTag(XmlTag container) {
        Set<XmlTag> visited = new HashSet<>();
        XmlTag cur = container;
        while (cur != null && visited.add(cur)) {
            for (XmlTag sub : cur.getSubTags()) {
                if (MapperStatements.isMapperTag(sub) && "id".equals(sub.getName())) return true;
            }
            if ("resultMap".equals(cur.getName())) {
                String ext = cur.getAttributeValue("extends");
                if (ext != null && !ext.isBlank()) {
                    cur = XmlIdReferences.resolveUniqueResultMapTag(cur, ext);
                    continue;
                }
            } else if ("case".equals(cur.getName())) {
                XmlTag discriminator = cur.getParentTag();
                if (MapperStatements.isMapperTag(discriminator) && "discriminator".equals(discriminator.getName())) {
                    cur = discriminator.getParentTag();
                    continue;
                }
            }
            break;
        }
        return false;
    }

    private static boolean isCollectionLike(PsiType type) {
        if (type == null) return false;
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            if (PsiType.BYTE.equals(comp)) return false;
            PsiClass cls = PsiUtil.resolveClassInType(comp);
            return cls == null || !"java.lang.Byte".equals(cls.getQualifiedName());
        }
        return InheritanceUtil.isInheritor(type, "java.lang.Iterable");
    }

    private static String resolveElementFqn(PsiType type) {
        PsiType elem = null;
        if (type instanceof PsiArrayType) {
            elem = ((PsiArrayType) type).getComponentType();
        } else if (InheritanceUtil.isInheritor(type, "java.lang.Iterable")) {
            elem = PsiUtil.substituteTypeParameter(type, "java.lang.Iterable", 0, false);
        }
        if (elem == null) return null;
        PsiClass cls = PsiUtil.resolveClassInType(elem);
        return cls != null ? cls.getQualifiedName() : null;
    }

    private static void insertInDtdOrder(XmlTag container, XmlTag newTag) {
        XmlTag[] existing = container.getSubTags();
        if (existing.length == 0) {
            container.addSubTag(newTag, false);
            return;
        }
        int newRank = dtdRank(newTag.getName());
        for (XmlTag sub : existing) {
            if (dtdRank(sub.getName()) > newRank) {
                container.addBefore(newTag, sub);
                return;
            }
        }
        container.addSubTag(newTag, false);
    }

    private static int dtdRank(String tagName) {
        switch (tagName) {
            case "constructor": return 0;
            case "id": return 1;
            case "result": return 2;
            case "association": return 3;
            case "collection": return 4;
            case "discriminator": return 5;
            default: return 6;
        }
    }

    static String camelToSnake(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                boolean prevLowerOrDigit = i > 0
                        && (Character.isLowerCase(name.charAt(i - 1)) || Character.isDigit(name.charAt(i - 1)));
                boolean nextLower = i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1));
                if (i > 0 && name.charAt(i - 1) != '_'
                        && (prevLowerOrDigit || (Character.isUpperCase(name.charAt(i - 1)) && nextLower))) {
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
