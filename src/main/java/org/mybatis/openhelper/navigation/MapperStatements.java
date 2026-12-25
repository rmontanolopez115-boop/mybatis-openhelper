package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.MethodSignatureUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlDoctype;
import com.intellij.psi.xml.XmlDocument;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlProlog;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

final class MapperStatements {
    private static final String OFFICIAL_MAPPER_PUBLIC_ID = "-//mybatis.org//DTD Mapper 3.0//EN";
    private static final String OFFICIAL_MAPPER_DTD_HTTP = "http://mybatis.org/dtd/mybatis-3-mapper.dtd";
    private static final String OFFICIAL_MAPPER_DTD_HTTPS = "https://mybatis.org/dtd/mybatis-3-mapper.dtd";

    private MapperStatements() {}

    static boolean isMapper(@Nullable XmlTag tag) {
        return expectedMapperNamespace(tag) != null;
    }

    static boolean isMapperTag(@Nullable XmlTag tag) {
        if (tag == null || !tag.isValid()) return false;
        XmlTag cur = tag;
        XmlTag root = null;
        while (cur != null) {
            if (!cur.getNamespacePrefix().isEmpty() || cur.getName().indexOf(':') >= 0) return false;
            if (cur.getAttribute("xmlns") != null) return false;
            XmlTag parent = cur.getParentTag();
            if (parent == null) {
                root = cur;
            }
            cur = parent;
        }
        String expectedNs = expectedMapperNamespace(root);
        if (expectedNs == null) return false;
        cur = tag;
        while (cur != null) {
            if (!expectedNs.equals(cur.getNamespace())) return false;
            cur = cur.getParentTag();
        }
        return true;
    }

    @Nullable
    private static String expectedMapperNamespace(@Nullable XmlTag root) {
        if (root == null || !root.isValid()) return null;
        if (root.getParentTag() != null || !"mapper".equals(root.getName())) return null;
        if (!root.getNamespacePrefix().isEmpty() || root.getName().indexOf(':') >= 0) return null;
        if (root.getAttribute("xmlns") != null) return null;

        PsiFile file = root.getContainingFile();
        if (!(file instanceof XmlFile)) return null;
        XmlDocument document = ((XmlFile) file).getDocument();
        if (document == null || document.getRootTag() != root) return null;

        XmlProlog prolog = document.getProlog();
        XmlDoctype doctype = prolog != null ? prolog.getDoctype() : null;
        String rootNs = root.getNamespace();
        if (doctype == null) {
            return rootNs.isEmpty() ? "" : null;
        }
        if (!isOfficialMapperDoctype(doctype)) return null;
        String dtdUri = doctype.getDtdUri();
        if (dtdUri == null) return null;
        if (!dtdUri.equals(rootNs) && !rootNs.isEmpty()) return null;
        return rootNs;
    }

    private static boolean isOfficialMapperDoctype(@NotNull XmlDoctype doctype) {
        if (PsiTreeUtil.hasErrorElements(doctype)) return false;
        if (doctype.getMarkupDecl() != null) return false;
        PsiElement nameEl = doctype.getNameElement();
        if (nameEl == null || !"mapper".equals(nameEl.getText())) return false;
        String publicId = doctype.getPublicId();
        if (!OFFICIAL_MAPPER_PUBLIC_ID.equals(publicId)) return false;
        String dtdUri = doctype.getDtdUri();
        return OFFICIAL_MAPPER_DTD_HTTP.equals(dtdUri) || OFFICIAL_MAPPER_DTD_HTTPS.equals(dtdUri);
    }

    static boolean isStatementId(@Nullable XmlAttributeValue value) {
        if (value == null || !value.isValid()) return false;
        PsiFile file = value.getContainingFile();
        if (file == null || file.getFileType() != XmlFileType.INSTANCE || !value.getManager().isInProject(value)) {
            return false;
        }
        if (!(value.getParent() instanceof XmlAttribute)) return false;
        XmlAttribute attribute = (XmlAttribute) value.getParent();
        if (!"id".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) return false;
        XmlTag statement = attribute.getParent();
        if (statement == null || !isStatement(statement)) return false;
        XmlTag mapper = statement.getParentTag();
        if (!isMapper(mapper)) return false;
        String namespace = mapper.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank() || namespace.contains("${") || namespace.contains("#{")) {
            return false;
        }
        String id = value.getValue();
        return id != null && !id.isEmpty() && !id.contains("${") && !id.contains("#{")
                && !ElementManipulators.getValueTextRange(value).isEmpty();
    }

    static PsiClass owner(XmlAttributeValue value) {
        if (value == null || !value.isValid()) return null;
        if (!(value.getParent() instanceof XmlAttribute)) return null;
        XmlAttribute attribute = (XmlAttribute) value.getParent();
        if (!"id".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) return null;
        XmlTag statement = attribute.getParent();
        if (statement == null || !isStatement(statement)) return null;
        XmlTag mapper = statement.getParentTag();
        if (!isMapper(mapper)) return null;
        String namespace = mapper.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank() || namespace.contains("${") || namespace.contains("#{")) {
            return null;
        }
        return findMapper(value, namespace.trim());
    }

    static Set<PsiMethod> methods(XmlAttributeValue value) {
        if (value == null || !value.isValid()) return Collections.emptySet();
        String id = value.getValue();
        if (id == null || id.isEmpty()) return Collections.emptySet();
        PsiClass owner = owner(value);
        return owner == null ? Collections.emptySet() : visibleMethods(owner, id);
    }

    @Nullable
    static PsiMethod uniqueMethod(@Nullable XmlAttributeValue value) {
        if (!isStatementId(value)) return null;
        String id = value.getValue();
        if (id == null || id.isEmpty()) return null;
        Set<PsiMethod> candidates = methods(value);
        if (candidates.size() != 1) return null;
        PsiMethod method = candidates.iterator().next();
        if (!method.isValid() || !method.getManager().isInProject(method) || !id.equals(method.getName())) {
            return null;
        }
        return method;
    }

    static PsiClass findMapper(Project project, String namespace) {
        if (namespace == null || namespace.isBlank()) return null;
        PsiClass[] types = JavaPsiFacade.getInstance(project)
                .findClasses(namespace.trim(), GlobalSearchScope.projectScope(project));
        return types.length == 1 && types[0].isValid() && types[0].isInterface() ? types[0] : null;
    }

    /**
     * Module-aware mapper lookup: resolves inside the context element's module-with-dependencies scope
     * first (isolating duplicate FQNs across independent modules while preserving cross-module dependencies),
     * falling back to unique project-wide lookup when the XML lives in a sibling/resource-only module.
     */
    @Nullable
    static PsiClass findMapper(@Nullable PsiElement context, String namespace) {
        if (context == null || !context.isValid() || namespace == null || namespace.isBlank()) return null;
        String trimmed = namespace.trim();
        Project project = context.getProject();
        Module module = ModuleUtilCore.findModuleForPsiElement(context);
        if (module != null && !module.isDisposed()) {
            PsiClass[] inModule = JavaPsiFacade.getInstance(project)
                    .findClasses(trimmed, GlobalSearchScope.moduleWithDependenciesScope(module));
            if (inModule.length == 1 && inModule[0].isValid() && inModule[0].isInterface()) {
                return inModule[0];
            }
            if (inModule.length > 1) {
                return null;
            }
        }
        return findMapper(project, trimmed);
    }

    // Resolve in the child interface so an override hides only its matching signature.
    static Set<PsiMethod> visibleMethods(PsiClass mapper, String name) {
        Set<PsiMethod> methods = new LinkedHashSet<>();
        for (PsiMethod method : mapper.findMethodsByName(name, true)) {
            PsiClass declaring = method.getContainingClass();
            if (declaring == null || !declaring.isInterface()) continue;
            if (method.hasModifierProperty(PsiModifier.STATIC) || method.hasModifierProperty(PsiModifier.PRIVATE)) continue;
            methods.add(method);
        }
        // Two unrelated parents can contribute the same signature. Keep both as ambiguous.
        Set<PsiMethod> visible = new LinkedHashSet<>(methods);
        for (PsiMethod derived : methods) {
            visible.removeIf(candidate -> MethodSignatureUtil.isSuperMethod(candidate, derived));
        }
        return visible;
    }

    static boolean isStatement(@Nullable XmlTag tag) {
        if (!isMapperTag(tag)) return false;
        String name = tag.getName();
        return "select".equals(name) || "insert".equals(name) || "update".equals(name) || "delete".equals(name);
    }
}
