package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PropertyUtilBase;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.util.TypeConversionUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlTag;

import java.util.*;

final class ResultMapModel {
    private static final Set<String> PROPERTY_TAGS = Set.of("id", "result", "association", "collection");
    private static final Set<String> CONTAINER_TAGS = Set.of("resultMap", "association", "collection", "case");
    private static final String LOMBOK_DELEGATE = "lombok.experimental.Delegate";

    static final class PropertyInfo {
        final String name;
        final PsiElement target;
        final PsiType type;
        final boolean writable;

        PropertyInfo(String name, PsiElement target, PsiType type, boolean writable) {
            this.name = name;
            this.target = target;
            this.type = type;
            this.writable = writable;
        }
    }

    static final class Segment {
        final String name;
        final int offset;
        final int length;
        final PsiType ownerType;
        final boolean checkableOwner;
        final PropertyInfo resolved;

        Segment(String name, int offset, int length, PsiType ownerType,
                boolean checkableOwner, PropertyInfo resolved) {
            this.name = name;
            this.offset = offset;
            this.length = length;
            this.ownerType = ownerType;
            this.checkableOwner = checkableOwner;
            this.resolved = resolved;
        }
    }

    private ResultMapModel() {}

    static boolean isContainerTag(XmlTag tag) {
        if (!MapperStatements.isMapperTag(tag) || !CONTAINER_TAGS.contains(tag.getName())) {
            return false;
        }
        if ("resultMap".equals(tag.getName())) {
            return MapperStatements.isMapper(tag.getParentTag());
        }
        return XmlIdReferences.mapperRoot(tag, false) != null && XmlIdReferences.isInsideResultMap(tag);
    }

    static boolean isResultPropertyAttribute(XmlAttribute attribute) {
        if (attribute == null || !"property".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) {
            return false;
        }
        XmlTag tag = attribute.getParent();
        if (!MapperStatements.isMapperTag(tag) || !PROPERTY_TAGS.contains(tag.getName())) {
            return false;
        }
        XmlTag parent = tag.getParentTag();
        if (!MapperStatements.isMapperTag(parent) || !CONTAINER_TAGS.contains(parent.getName())) {
            return false;
        }
        return XmlIdReferences.mapperRoot(tag, false) != null && XmlIdReferences.isInsideResultMap(tag);
    }

    static PsiType ownerTypeForPropertyTag(XmlTag propertyTag) {
        if (propertyTag == null) return null;
        return containerType(propertyTag.getParentTag(), new HashSet<>());
    }

    static PsiType containerType(XmlTag container, Set<XmlTag> visited) {
        if (!MapperStatements.isMapperTag(container) || !visited.add(container)) return null;
        Project project = container.getProject();
        String name = container.getName();

        if ("resultMap".equals(name)) {
            if (!MapperStatements.isMapper(container.getParentTag())) return null;
            String typeAttr = container.getAttributeValue("type");
            if (typeAttr != null && !typeAttr.isBlank()) {
                return resolveClassType(container, typeAttr);
            }
            String extendsAttr = container.getAttributeValue("extends");
            if (extendsAttr != null && !extendsAttr.isBlank()) {
                XmlTag parentMap = XmlIdReferences.resolveUniqueResultMapTag(container, extendsAttr);
                return containerType(parentMap, visited);
            }
            return null;
        }

        if ("association".equals(name)) {
            String javaType = container.getAttributeValue("javaType");
            if (javaType != null && !javaType.isBlank()) {
                return resolveClassType(container, javaType);
            }
            String resultMap = container.getAttributeValue("resultMap");
            if (resultMap != null && !resultMap.isBlank()) {
                XmlTag targetMap = XmlIdReferences.resolveUniqueResultMapTag(container, resultMap);
                return containerType(targetMap, visited);
            }
            String prop = container.getAttributeValue("property");
            if (prop != null && !prop.isBlank()) {
                PsiType parentType = containerType(container.getParentTag(), visited);
                return resolvePathType(parentType, prop.trim());
            }
            return null;
        }

        if ("collection".equals(name)) {
            String ofType = container.getAttributeValue("ofType");
            if (ofType != null && !ofType.isBlank()) {
                return resolveClassType(container, ofType);
            }
            String resultMap = container.getAttributeValue("resultMap");
            if (resultMap != null && !resultMap.isBlank()) {
                XmlTag targetMap = XmlIdReferences.resolveUniqueResultMapTag(container, resultMap);
                return containerType(targetMap, visited);
            }
            String prop = container.getAttributeValue("property");
            if (prop != null && !prop.isBlank()) {
                PsiType parentType = containerType(container.getParentTag(), visited);
                PsiType propType = resolvePathType(parentType, prop.trim());
                return collectionElementType(propType);
            }
            return null;
        }

        if ("case".equals(name)) {
            XmlTag discriminator = container.getParentTag();
            if (!MapperStatements.isMapperTag(discriminator) || !"discriminator".equals(discriminator.getName())) {
                return null;
            }
            String resultType = container.getAttributeValue("resultType");
            if (resultType != null && !resultType.isBlank()) {
                return resolveClassType(container, resultType);
            }
            String resultMap = container.getAttributeValue("resultMap");
            if (resultMap != null && !resultMap.isBlank()) {
                XmlTag targetMap = XmlIdReferences.resolveUniqueResultMapTag(container, resultMap);
                return containerType(targetMap, visited);
            }
            return containerType(discriminator.getParentTag(), visited);
        }

        return null;
    }

    private static PsiType resolveClassType(XmlTag context, String raw) {
        Project project = context.getProject();
        PsiClass cls = TypeAliases.resolveUniqueClass(project, context, raw, true);
        return cls == null ? null : JavaPsiFacade.getElementFactory(project).createType(cls);
    }

    private static PsiType collectionElementType(PsiType propType) {
        if (propType == null) return null;
        if (propType instanceof PsiArrayType) {
            return ((PsiArrayType) propType).getComponentType();
        }
        if (InheritanceUtil.isInheritor(propType, "java.lang.Iterable")) {
            return PsiUtil.substituteTypeParameter(propType, "java.lang.Iterable", 0, false);
        }
        return null;
    }

    static PsiType resolvePathType(PsiType rootType, String path) {
        if (rootType == null || path == null || path.isBlank() || !path.matches(ParameterModel.PATH)) {
            return null;
        }
        List<Segment> segments = resolveSegments(rootType, path, true);
        if (segments.isEmpty()) return null;
        Segment last = segments.get(segments.size() - 1);
        return last.resolved == null ? null : last.resolved.type;
    }

    static List<Segment> resolveSegments(PsiType rootType, String path) {
        return resolveSegments(rootType, path, false);
    }

    static List<Segment> resolveSegments(PsiType rootType, String path, boolean allowLeafGetter) {
        if (rootType == null || path == null || path.isBlank() || !path.matches(ParameterModel.PATH)) {
            return Collections.emptyList();
        }
        String[] parts = path.split("[.]");
        List<Segment> result = new ArrayList<>(parts.length);
        PsiType current = rootType;
        int offset = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            boolean isLeaf = i == parts.length - 1;
            boolean checkable = isCheckableBean(current);
            Map<String, PropertyInfo> props = propertiesOf(current, !isLeaf || allowLeafGetter);
            PropertyInfo info = props.get(part);
            result.add(new Segment(part, offset, part.length(), current, checkable, info));
            if (info == null || info.type == null) {
                break;
            }
            current = info.type;
            offset += part.length() + 1;
        }
        return result;
    }

    static Map<String, PropertyInfo> propertiesOf(PsiType type, boolean includeGetters) {
        if (!(type instanceof PsiClassType)) return Collections.emptyMap();
        PsiClassType.ClassResolveResult resolved = ((PsiClassType) type).resolveGenerics();
        PsiClass cls = resolved.getElement();
        if (isExcludedClass(cls, type)) return Collections.emptyMap();

        PsiSubstitutor baseSubstitutor = resolved.getSubstitutor();
        Map<String, PropertyInfo> props = new LinkedHashMap<>();

        for (PsiField field : cls.getAllFields()) {
            if (field.hasModifierProperty(PsiModifier.STATIC)) continue;
            PsiSubstitutor sub = superSubstitutor(field.getContainingClass(), cls, baseSubstitutor);
            PsiType fieldType = sub.substitute(field.getType());
            props.putIfAbsent(field.getName(), new PropertyInfo(field.getName(), field, fieldType, true));
        }

        for (PsiMethod method : cls.getAllMethods()) {
            if (method.hasModifierProperty(PsiModifier.STATIC)) continue;
            if (PropertyUtilBase.isSimplePropertySetter(method)) {
                String name = PropertyUtilBase.getPropertyNameBySetter(method);
                PsiParameter[] params = method.getParameterList().getParameters();
                if (name != null && params.length == 1) {
                    PsiSubstitutor sub = superSubstitutor(method.getContainingClass(), cls, baseSubstitutor);
                    PsiType paramType = sub.substitute(params[0].getType());
                    props.putIfAbsent(name, new PropertyInfo(name, method, paramType, true));
                }
            }
        }

        if (includeGetters) {
            for (PsiMethod method : cls.getAllMethods()) {
                if (method.hasModifierProperty(PsiModifier.STATIC)) continue;
                if (PropertyUtilBase.isSimplePropertyGetter(method)) {
                    String name = PropertyUtilBase.getPropertyNameByGetter(method);
                    if (name != null && !"class".equals(name)) {
                        PsiSubstitutor sub = superSubstitutor(method.getContainingClass(), cls, baseSubstitutor);
                        PsiType retType = sub.substitute(method.getReturnType());
                        props.putIfAbsent(name, new PropertyInfo(name, method, retType, false));
                    }
                }
            }
        }

        return props;
    }

    static boolean isCheckableBean(PsiType type) {
        if (!(type instanceof PsiClassType)) return false;
        PsiClass cls = ((PsiClassType) type).resolve();
        if (isExcludedClass(cls, type)) return false;
        if (cls.isInterface() || cls.isAnnotationType() || cls.isEnum()) return false;
        return !hasUnresolvedHierarchy(cls, new HashSet<>()) && !hasLombokDelegate(cls);
    }

    private static boolean isExcludedClass(PsiClass cls, PsiType type) {
        if (cls == null || cls instanceof PsiTypeParameter) return true;
        String qn = cls.getQualifiedName();
        if (qn == null || qn.startsWith("java.") || qn.startsWith("javax.")) return true;
        return InheritanceUtil.isInheritor(type, "java.util.Map")
                || InheritanceUtil.isInheritor(type, "java.lang.Iterable");
    }

    private static boolean hasUnresolvedHierarchy(PsiClass cls, Set<PsiClass> visited) {
        if (!visited.add(cls)) return false;
        for (PsiClassType superType : cls.getExtendsListTypes()) {
            PsiClass resolved = superType.resolve();
            if (resolved == null) return true;
            if (hasUnresolvedHierarchy(resolved, visited)) return true;
        }
        return false;
    }

    private static boolean hasLombokDelegate(PsiClass cls) {
        for (PsiField field : cls.getAllFields()) {
            if (field.getAnnotation(LOMBOK_DELEGATE) != null) return true;
        }
        for (PsiMethod method : cls.getAllMethods()) {
            if (method.getAnnotation(LOMBOK_DELEGATE) != null) return true;
        }
        return false;
    }

    private static PsiSubstitutor superSubstitutor(PsiClass declaring, PsiClass derived, PsiSubstitutor derivedSub) {
        if (declaring == null || declaring.equals(derived)) return derivedSub;
        return TypeConversionUtil.getSuperClassSubstitutor(declaring, derived, derivedSub);
    }
}
