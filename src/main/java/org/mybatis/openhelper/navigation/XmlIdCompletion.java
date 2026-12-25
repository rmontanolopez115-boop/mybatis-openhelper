package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiShortNamesCache;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;

import java.util.*;

public final class XmlIdCompletion extends CompletionContributor {
    private static final int MAX_CLASS_SUGGESTIONS = 200;

    @Override
    public void fillCompletionVariants(@NotNull CompletionParameters parameters, @NotNull CompletionResultSet result) {
        if (parameters.getCompletionType() != CompletionType.BASIC) return;
        Project project = parameters.getOriginalFile().getProject();
        if (DumbService.isDumb(project)) return;

        XmlAttributeValue attrValue = PsiTreeUtil.getParentOfType(parameters.getPosition(), XmlAttributeValue.class, false);
        if (attrValue == null || !(attrValue.getParent() instanceof XmlAttribute)) return;
        XmlAttribute attribute = (XmlAttribute) attrValue.getParent();
        if (!attribute.getNamespace().isEmpty()) return;

        String typed = typedPrefix(attrValue, parameters.getOffset());
        if (typed == null) return;

        String kind = XmlIdReferences.idRefKind(attribute);
        if (kind != null) {
            completeXmlIds(project, attribute, kind, typed, result);
            return;
        }

        XmlIdReferences.TypeAttrMode typeMode = XmlIdReferences.typeAttrMode(attribute);
        if (typeMode != null) {
            completeTypes(project, attribute, typeMode, typed, result);
        }
    }

    static String typedPrefix(XmlAttributeValue attrValue, int offset) {
        TextRange valueRange = ElementManipulators.getValueTextRange(attrValue);
        int offsetInAttr = offset - attrValue.getTextRange().getStartOffset();
        if (offsetInAttr < valueRange.getStartOffset() || offsetInAttr > attrValue.getTextLength()) {
            return null;
        }
        return attrValue.getText().substring(valueRange.getStartOffset(), offsetInAttr);
    }

    private static void completeXmlIds(Project project, XmlAttribute attribute, String kind,
                                       String typed, CompletionResultSet result) {
        XmlTag tag = attribute.getParent();
        XmlTag mapper = XmlIdReferences.mapperRoot(tag, true);
        if (mapper == null) return;
        String currentNs = mapper.getAttributeValue("namespace");
        if (currentNs == null || currentNs.isBlank()) return;

        String prefix = typed;
        if ("resultMap".equals(attribute.getName()) && "select".equals(tag.getName())) {
            int comma = typed.lastIndexOf(',');
            if (comma >= 0) prefix = typed.substring(comma + 1);
            int i = 0;
            while (i < prefix.length() && Character.isWhitespace(prefix.charAt(i))) i++;
            prefix = prefix.substring(i);
        } else {
            int i = 0;
            while (i < prefix.length() && Character.isWhitespace(prefix.charAt(i))) i++;
            prefix = prefix.substring(i);
        }

        String selfQualified = null;
        if ("extends".equals(attribute.getName()) && "resultMap".equals(tag.getName())) {
            String selfId = tag.getAttributeValue("id");
            if (selfId != null && !selfId.isBlank()) {
                selfQualified = currentNs + "." + selfId;
            }
        }

        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        Map<String, List<XmlAttributeValue>> defs = MapperIndex.definitions(project, kind);
        String nsPrefix = currentNs + ".";
        Set<String> seen = new HashSet<>();

        for (Map.Entry<String, List<XmlAttributeValue>> entry : defs.entrySet()) {
            ProgressManager.checkCanceled();
            String qualified = entry.getKey();
            if (qualified.equals(selfQualified)) continue;
            boolean sameNamespace = qualified.startsWith(nsPrefix)
                    && qualified.indexOf('.', nsPrefix.length()) < 0;
            boolean ambiguous = entry.getValue().size() > 1;
            if (sameNamespace) {
                String local = qualified.substring(nsPrefix.length());
                if (seen.add(local)) {
                    LookupElementBuilder item = LookupElementBuilder.create(local)
                            .withTypeText(ambiguous ? kind + " (ambiguous)" : kind, true);
                    filtered.addElement(PrioritizedLookupElement.withPriority(item, 20.0));
                }
                if (prefix.contains(".") && seen.add(qualified)) {
                    LookupElementBuilder item = LookupElementBuilder.create(qualified)
                            .withTypeText(ambiguous ? kind + " (ambiguous)" : kind, true);
                    filtered.addElement(PrioritizedLookupElement.withPriority(item, 10.0));
                }
            } else if (seen.add(qualified)) {
                LookupElementBuilder item = LookupElementBuilder.create(qualified)
                        .withTypeText(ambiguous ? kind + " (ambiguous)" : kind, true);
                filtered.addElement(PrioritizedLookupElement.withPriority(item, 5.0));
            }
        }
    }

    private static void completeTypes(Project project, XmlAttribute context, XmlIdReferences.TypeAttrMode mode,
                                      String typed, CompletionResultSet result) {
        String prefix = typed.stripLeading();
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);

        if (mode == XmlIdReferences.TypeAttrMode.CONFIG_PACKAGE) {
            completePackages(facade, projectScope, prefix, filtered);
            return;
        }

        Set<String> added = new HashSet<>();
        if (mode == XmlIdReferences.TypeAttrMode.MAPPER_TYPE_OR_ALIAS) {
            Map<String, TypeAliases.Entry> aliases = TypeAliases.userAliases(project, context);
            // 1. User-defined type aliases
            for (TypeAliases.Entry entry : aliases.values()) {
                ProgressManager.checkCanceled();
                if (entry.targets.isEmpty() || !added.add(entry.displayName)) continue;
                String targetText;
                if (entry.targets.size() == 1) {
                    String qn = entry.targets.iterator().next().getQualifiedName();
                    targetText = qn != null ? qn : "typeAlias";
                } else {
                    targetText = "ambiguous (" + entry.targets.size() + " types)";
                }
                LookupElement item = LookupElementBuilder.create(entry.displayName)
                        .withTypeText(targetText, true);
                filtered.addElement(PrioritizedLookupElement.withPriority(item, 30.0));
            }
            // 2. Built-in MyBatis aliases (only when not shadowed by user alias)
            for (Map.Entry<String, String> entry : TypeAliases.BUILTIN.entrySet()) {
                if (aliases.containsKey(entry.getKey())) continue;
                if (!added.add(entry.getKey())) continue;
                LookupElement item = LookupElementBuilder.create(entry.getKey())
                        .withTypeText(entry.getValue(), true);
                filtered.addElement(PrioritizedLookupElement.withPriority(item, 10.0));
            }
        }

        boolean interfacesOnly = mode == XmlIdReferences.TypeAttrMode.MAPPER_NAMESPACE;
        completeClasses(project, facade, projectScope, prefix, interfacesOnly, added, filtered);
    }

    private static void completePackages(JavaPsiFacade facade, GlobalSearchScope scope,
                                         String prefix, CompletionResultSet filtered) {
        int lastDot = prefix.lastIndexOf('.');
        String parentName = lastDot >= 0 ? prefix.substring(0, lastDot) : "";
        PsiPackage parent = facade.findPackage(parentName);
        if (parent == null) return;
        for (PsiPackage sub : parent.getSubPackages(scope)) {
            ProgressManager.checkCanceled();
            String qn = sub.getQualifiedName();
            if (!qn.isEmpty()) {
                filtered.addElement(LookupElementBuilder.create(qn).withTypeText("package", true));
            }
        }
    }

    private static void completeClasses(Project project, JavaPsiFacade facade, GlobalSearchScope projectScope,
                                        String prefix, boolean interfacesOnly,
                                        Set<String> added, CompletionResultSet filtered) {
        int lastDot = prefix.lastIndexOf('.');
        if (lastDot >= 0) {
            String ownerPrefix = prefix.substring(0, lastDot);
            PsiPackage pkg = facade.findPackage(ownerPrefix);
            if (pkg != null) {
                for (PsiClass cls : pkg.getClasses(GlobalSearchScope.allScope(project))) {
                    ProgressManager.checkCanceled();
                    if (interfacesOnly && !cls.isInterface()) continue;
                    String fqn = cls.getQualifiedName();
                    if (fqn != null && added.add(fqn)) {
                        filtered.addElement(classLookup(cls, fqn, 15.0));
                    }
                }
                for (PsiPackage sub : pkg.getSubPackages(projectScope)) {
                    ProgressManager.checkCanceled();
                    String qn = sub.getQualifiedName();
                    if (!qn.isEmpty() && added.add(qn)) {
                        filtered.addElement(LookupElementBuilder.create(qn).withTypeText("package", true));
                    }
                }
            }
            PsiClass outer = facade.findClass(ownerPrefix, GlobalSearchScope.allScope(project));
            if (outer != null) {
                for (PsiClass inner : outer.getInnerClasses()) {
                    if (interfacesOnly && !inner.isInterface()) continue;
                    String fqn = inner.getQualifiedName();
                    if (fqn != null && added.add(fqn)) {
                        filtered.addElement(classLookup(inner, fqn, 15.0));
                    }
                }
            }
            return;
        }

        // Prefix without dot: suggest top-level project packages and matching project classes
        PsiPackage rootPkg = facade.findPackage("");
        if (rootPkg != null) {
            for (PsiPackage sub : rootPkg.getSubPackages(projectScope)) {
                ProgressManager.checkCanceled();
                String qn = sub.getQualifiedName();
                if (!qn.isEmpty() && added.add(qn)) {
                    filtered.addElement(LookupElementBuilder.create(qn).withTypeText("package", true));
                }
            }
        }
        PsiShortNamesCache cache = PsiShortNamesCache.getInstance(project);
        PrefixMatcher matcher = filtered.getPrefixMatcher();
        int count = 0;
        for (String shortName : cache.getAllClassNames()) {
            ProgressManager.checkCanceled();
            if (!prefix.isEmpty() && !matcher.prefixMatches(shortName)) continue;
            PsiClass[] classes = cache.getClassesByName(shortName, projectScope);
            for (PsiClass cls : classes) {
                if (interfacesOnly && !cls.isInterface()) continue;
                String fqn = cls.getQualifiedName();
                if (fqn == null || !added.add(fqn)) continue;
                filtered.addElement(classLookup(cls, fqn, 12.0));
                if (++count >= MAX_CLASS_SUGGESTIONS) return;
            }
        }
    }

    private static LookupElement classLookup(PsiClass cls, String fqn, double priority) {
        String shortName = cls.getName() != null ? cls.getName() : fqn;
        int lastDot = fqn.lastIndexOf('.');
        String pkg = lastDot > 0 ? fqn.substring(0, lastDot) : "";
        LookupElementBuilder builder = LookupElementBuilder.create(cls, fqn)
                .withLookupString(shortName)
                .withPresentableText(fqn)
                .withTypeText(pkg.isEmpty() ? "class" : pkg, true);
        return PrioritizedLookupElement.withPriority(builder, priority);
    }
}
