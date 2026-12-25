package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;

import java.util.*;

public final class XmlIdReferences extends PsiReferenceContributor {
    enum TypeAttrMode {
        MAPPER_TYPE_OR_ALIAS,
        CONFIG_CLASS,
        CONFIG_PACKAGE,
        MAPPER_NAMESPACE
    }

    private static final Set<String> RESULT_MAP_HOLDERS = Set.of("association", "collection", "case");
    private static final Set<String> RESULT_ITEM_TAGS = Set.of("id", "result", "arg", "idArg");

    static final class XmlIdReference extends PsiPolyVariantReferenceBase<XmlAttributeValue> {
        private final String kind;
        private final String rawValue;

        XmlIdReference(XmlAttributeValue element, TextRange range, String kind, String rawValue) {
            super(element, range, true);
            this.kind = kind;
            this.rawValue = rawValue;
        }

        @Override
        public ResolveResult @NotNull [] multiResolve(boolean incompleteCode) {
            XmlTag tag = tagOf(myElement);
            if (tag == null) return ResolveResult.EMPTY_ARRAY;
            List<XmlAttributeValue> targets = resolveIdTargets(tag, kind, rawValue);
            if (targets.isEmpty()) return ResolveResult.EMPTY_ARRAY;
            ResolveResult[] results = new ResolveResult[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                results[i] = new PsiElementResolveResult(targets.get(i));
            }
            return results;
        }

        @Override
        public PsiElement handleElementRename(@NotNull String newElementName) throws IncorrectOperationException {
            int dot = rawValue.lastIndexOf('.');
            String replacement = dot >= 0 ? rawValue.substring(0, dot + 1) + newElementName : newElementName;
            return ElementManipulators.handleContentChange(myElement, getRangeInElement(), replacement);
        }
    }

    static final class TypeReference extends PsiPolyVariantReferenceBase<XmlAttributeValue> {
        private final String rawValue;
        private final boolean allowAliases;

        TypeReference(XmlAttributeValue element, TextRange range, String rawValue, boolean allowAliases) {
            super(element, range, true);
            this.rawValue = rawValue;
            this.allowAliases = allowAliases;
        }

        @Override
        public ResolveResult @NotNull [] multiResolve(boolean incompleteCode) {
            List<PsiClass> classes = TypeAliases.resolveClasses(myElement.getProject(), myElement, rawValue, allowAliases);
            if (classes.isEmpty()) return ResolveResult.EMPTY_ARRAY;
            ResolveResult[] results = new ResolveResult[classes.size()];
            for (int i = 0; i < classes.size(); i++) {
                results[i] = new PsiElementResolveResult(classes.get(i));
            }
            return results;
        }

        @Override
        public PsiElement handleElementRename(@NotNull String newElementName) throws IncorrectOperationException {
            // Preserve explicit aliases; for FQN update only the simple class segment.
            int dot = rawValue.lastIndexOf('.');
            if (dot < 0) {
                if (allowAliases && TypeAliases.userAliases(myElement.getProject(), myElement).containsKey(rawValue)) {
                    return myElement;
                }
                return super.handleElementRename(newElementName);
            }
            return ElementManipulators.handleContentChange(myElement, getRangeInElement(),
                    rawValue.substring(0, dot + 1) + newElementName);
        }

        @Override
        public PsiElement bindToElement(@NotNull PsiElement element) throws IncorrectOperationException {
            if (element instanceof PsiClass) {
                if (allowAliases && TypeAliases.userAliases(myElement.getProject(), myElement).containsKey(rawValue)) {
                    return myElement;
                }
                String fqn = ((PsiClass) element).getQualifiedName();
                if (fqn != null) {
                    return ElementManipulators.handleContentChange(myElement, getRangeInElement(), fqn);
                }
            }
            return myElement;
        }
    }

    static final class PackageReference extends PsiReferenceBase<XmlAttributeValue> {
        private final String pkgName;

        PackageReference(XmlAttributeValue element, TextRange range, String pkgName) {
            super(element, range, true);
            this.pkgName = pkgName;
        }

        @Override
        public PsiElement resolve() {
            return JavaPsiFacade.getInstance(myElement.getProject()).findPackage(pkgName);
        }
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class), new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                if (!(element instanceof XmlAttributeValue)) return PsiReference.EMPTY_ARRAY;
                XmlAttributeValue value = (XmlAttributeValue) element;
                if (value.getContainingFile().getFileType() != XmlFileType.INSTANCE
                        || !value.getManager().isInProject(value)) return PsiReference.EMPTY_ARRAY;
                if (!(value.getParent() instanceof XmlAttribute)) return PsiReference.EMPTY_ARRAY;
                XmlAttribute attribute = (XmlAttribute) value.getParent();
                if (!attribute.getNamespace().isEmpty()) return PsiReference.EMPTY_ARRAY;

                TextRange valueRange = ElementManipulators.getValueTextRange(value);
                if (valueRange.isEmpty()) return PsiReference.EMPTY_ARRAY;
                String inner = valueRange.substring(value.getText());

                String kind = idRefKind(attribute);
                if (kind != null) {
                    return buildIdReferences(value, attribute, valueRange, inner, kind);
                }

                if (XmlIdRenameProcessor.parseDeclaration(value) != null) {
                    TextRange trimmed = trimmedRange(valueRange, inner);
                    if (trimmed != null) {
                        return new PsiReference[]{PsiReferenceBase.createSelfReference(value, trimmed, value)};
                    }
                }

                TypeAttrMode typeMode = typeAttrMode(attribute);
                if (typeMode != null) {
                    TextRange trimmedRange = trimmedRange(valueRange, inner);
                    if (trimmedRange == null) return PsiReference.EMPTY_ARRAY;
                    String raw = trimmedRange.substring(value.getText());
                    if (raw.contains("${") || raw.contains("#{")) return PsiReference.EMPTY_ARRAY;
                    if (typeMode == TypeAttrMode.CONFIG_PACKAGE) {
                        return new PsiReference[]{new PackageReference(value, trimmedRange, raw)};
                    }
                    boolean allowAliases = typeMode == TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                    return new PsiReference[]{new TypeReference(value, trimmedRange, raw, allowAliases)};
                }
                return PsiReference.EMPTY_ARRAY;
            }
        });
    }

    private static PsiReference[] buildIdReferences(XmlAttributeValue value, XmlAttribute attribute,
                                                    TextRange valueRange, String inner, String kind) {
        boolean allowComma = "resultMap".equals(attribute.getName()) && "select".equals(attribute.getParent().getName());
        if (!allowComma) {
            TextRange trimmed = trimmedRange(valueRange, inner);
            if (trimmed == null) return PsiReference.EMPTY_ARRAY;
            String raw = trimmed.substring(value.getText());
            if (raw.contains("${") || raw.contains("#{")) return PsiReference.EMPTY_ARRAY;
            return new PsiReference[]{new XmlIdReference(value, trimmed, kind, raw)};
        }

        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            if (i == inner.length() || inner.charAt(i) == ',') {
                int s = start;
                int e = i;
                while (s < e && Character.isWhitespace(inner.charAt(s))) s++;
                while (e > s && Character.isWhitespace(inner.charAt(e - 1))) e--;
                if (e > s) {
                    String token = inner.substring(s, e);
                    if (!token.contains("${") && !token.contains("#{")) {
                        refs.add(new XmlIdReference(value,
                                TextRange.from(valueRange.getStartOffset() + s, e - s), kind, token));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }

    static TextRange trimmedRange(TextRange valueRange, String inner) {
        int s = 0;
        int e = inner.length();
        while (s < e && Character.isWhitespace(inner.charAt(s))) s++;
        while (e > s && Character.isWhitespace(inner.charAt(e - 1))) e--;
        return e > s ? TextRange.from(valueRange.getStartOffset() + s, e - s) : null;
    }

    static XmlTag tagOf(XmlAttributeValue value) {
        if (!(value.getParent() instanceof XmlAttribute)) return null;
        return ((XmlAttribute) value.getParent()).getParent();
    }

    static XmlTag mapperRoot(XmlTag tag, boolean requireNamespace) {
        if (!MapperStatements.isMapperTag(tag)) return null;
        XmlTag current = tag;
        while (current.getParentTag() != null) {
            current = current.getParentTag();
        }
        if (requireNamespace) {
            String ns = current.getAttributeValue("namespace");
            if (ns == null || ns.isBlank()) return null;
        }
        return current;
    }

    static XmlTag configRoot(XmlTag tag) {
        XmlTag current = tag;
        while (current != null) {
            if (!current.getNamespace().isEmpty()) return null;
            XmlTag parent = current.getParentTag();
            if (parent == null) {
                return "configuration".equals(current.getName()) ? current : null;
            }
            current = parent;
        }
        return null;
    }

    static boolean isInsideResultMap(XmlTag tag) {
        if (!MapperStatements.isMapperTag(tag)) return false;
        XmlTag current = tag.getParentTag();
        while (current != null) {
            if ("resultMap".equals(current.getName()) && MapperStatements.isMapper(current.getParentTag())) {
                return true;
            }
            current = current.getParentTag();
        }
        return false;
    }

    static String idRefKind(XmlAttribute attribute) {
        if (attribute == null || !attribute.getNamespace().isEmpty()) return null;
        XmlTag tag = attribute.getParent();
        if (tag == null || mapperRoot(tag, true) == null) return null;
        String attr = attribute.getName();
        String tagName = tag.getName();
        if ("refid".equals(attr) && "include".equals(tagName)) return "sql";
        if ("extends".equals(attr) && "resultMap".equals(tagName) && MapperStatements.isMapper(tag.getParentTag())) {
            return "resultMap";
        }
        if ("resultMap".equals(attr)) {
            if ("select".equals(tagName) && MapperStatements.isMapper(tag.getParentTag())) return "resultMap";
            if (RESULT_MAP_HOLDERS.contains(tagName) && isInsideResultMap(tag)) return "resultMap";
        }
        return null;
    }

    static List<XmlAttributeValue> resolveIdTargets(XmlTag contextTag, String kind, String raw) {
        if (contextTag == null || kind == null || raw == null || raw.isBlank()
                || raw.contains("${") || raw.contains("#{")) {
            return Collections.emptyList();
        }
        XmlTag mapper = mapperRoot(contextTag, true);
        if (mapper == null) return Collections.emptyList();
        String namespace = mapper.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank()) return Collections.emptyList();
        String trimmed = raw.trim();
        String key = trimmed.contains(".") ? trimmed : namespace + "." + trimmed;
        List<XmlAttributeValue> all = MapperIndex.definitions(contextTag.getProject(), kind)
                .getOrDefault(key, Collections.emptyList());
        if (all.size() <= 1 || ModuleManager.getInstance(contextTag.getProject()).getModules().length <= 1) {
            return all;
        }
        Module module = ModuleUtilCore.findModuleForPsiElement(contextTag);
        if (module == null || module.isDisposed()) return all;
        GlobalSearchScope scope = GlobalSearchScope.moduleWithDependenciesScope(module);
        List<XmlAttributeValue> scoped = new ArrayList<>();
        for (XmlAttributeValue v : all) {
            PsiFile f = v.getContainingFile();
            VirtualFile vf = f != null ? f.getVirtualFile() : null;
            if (vf != null && scope.contains(vf)) {
                scoped.add(v);
            }
        }
        return scoped.isEmpty() ? all : scoped;
    }

    static XmlTag resolveUniqueResultMapTag(XmlTag contextTag, String raw) {
        List<XmlAttributeValue> targets = resolveIdTargets(contextTag, "resultMap", raw);
        if (targets.size() != 1) return null;
        XmlTag target = tagOf(targets.get(0));
        return target != null && "resultMap".equals(target.getName()) ? target : null;
    }

    static TypeAttrMode typeAttrMode(XmlAttribute attribute) {
        if (attribute == null || !attribute.getNamespace().isEmpty()) return null;
        XmlTag tag = attribute.getParent();
        if (tag == null) return null;
        String attr = attribute.getName();
        String tagName = tag.getName();

        if (MapperStatements.isMapper(tag) && "namespace".equals(attr)) {
            return TypeAttrMode.MAPPER_NAMESPACE;
        }

        if (mapperRoot(tag, false) != null) {
            XmlTag parent = tag.getParentTag();
            if (MapperStatements.isMapper(parent)) {
                if ("select".equals(tagName) && ("resultType".equals(attr) || "parameterType".equals(attr))) {
                    return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                }
                if (("insert".equals(tagName) || "update".equals(tagName) || "delete".equals(tagName))
                        && "parameterType".equals(attr)) {
                    return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                }
                if (("resultMap".equals(tagName) || "parameterMap".equals(tagName)) && "type".equals(attr)) {
                    return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                }
            }
            if ("selectKey".equals(tagName) && "resultType".equals(attr)) {
                return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
            }
            if (isInsideResultMap(tag)) {
                if ("association".equals(tagName) && "javaType".equals(attr)) return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                if ("collection".equals(tagName) && ("javaType".equals(attr) || "ofType".equals(attr))) {
                    return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                }
                if ("discriminator".equals(tagName) && "javaType".equals(attr)) return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                if ("case".equals(tagName) && "resultType".equals(attr)) return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                if (RESULT_ITEM_TAGS.contains(tagName) && ("javaType".equals(attr) || "typeHandler".equals(attr))) {
                    return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
                }
            }
            if ("parameter".equals(tagName) && parent != null && "parameterMap".equals(parent.getName())
                    && ("javaType".equals(attr) || "typeHandler".equals(attr))) {
                return TypeAttrMode.MAPPER_TYPE_OR_ALIAS;
            }
            return null;
        }

        if (tag.getNamespace().isEmpty() && configRoot(tag) != null) {
            XmlTag parent = tag.getParentTag();
            if (parent != null && parent.getNamespace().isEmpty() && configRoot(parent) == parent.getParentTag()) {
                if ("typeAliases".equals(parent.getName())) {
                    if ("typeAlias".equals(tagName) && "type".equals(attr)) return TypeAttrMode.CONFIG_CLASS;
                    if ("package".equals(tagName) && "name".equals(attr)) return TypeAttrMode.CONFIG_PACKAGE;
                }
                if ("typeHandlers".equals(parent.getName())) {
                    if ("typeHandler".equals(tagName) && ("handler".equals(attr) || "javaType".equals(attr))) {
                        return TypeAttrMode.CONFIG_CLASS;
                    }
                    if ("package".equals(tagName) && "name".equals(attr)) return TypeAttrMode.CONFIG_PACKAGE;
                }
            }
        }
        return null;
    }
}
