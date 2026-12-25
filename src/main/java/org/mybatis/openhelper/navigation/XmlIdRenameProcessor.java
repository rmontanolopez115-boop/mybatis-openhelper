package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiSearchScopeUtil;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.search.searches.AnnotatedElementsSearch;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.refactoring.listeners.RefactoringElementListener;
import com.intellij.refactoring.rename.RenamePsiElementProcessor;
import com.intellij.usageView.UsageInfo;
import com.intellij.util.IncorrectOperationException;
import com.intellij.util.containers.MultiMap;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Safe rename refactoring for top-level MyBatis XML {@code <resultMap id="...">}
 * and {@code <sql id="...">} definitions across same-namespace, cross-namespace,
 * comma-separated {@code select/@resultMap}, nested {@code association}/{@code collection}/{@code case},
 * {@code extends}, {@code <include refid>}, and Java {@code @ResultMap} string literals.
 *
 * <p>Fails closed on duplicate definitions, destination name collisions, invalid IDs,
 * dynamic {@code ${...}} references in the same namespace, or non-writable files.</p>
 */
public final class XmlIdRenameProcessor extends RenamePsiElementProcessor {
    private static final String RESULT_MAP_ANNOTATION = "org.apache.ibatis.annotations.ResultMap";
    private static final String VALID_XML_ID = "[a-zA-Z0-9_$-]+";

    static final class IdDecl {
        final XmlAttributeValue value;
        final XmlTag tag;
        final String kind;
        final String namespace;
        final String id;

        IdDecl(XmlAttributeValue value, XmlTag tag, String kind, String namespace, String id) {
            this.value = value;
            this.tag = tag;
            this.kind = kind;
            this.namespace = namespace;
            this.id = id;
        }
    }

    @Nullable
    static IdDecl parseDeclaration(@Nullable PsiElement element) {
        if (!(element instanceof XmlAttributeValue) || DumbService.isDumb(element.getProject())) return null;
        XmlAttributeValue value = (XmlAttributeValue) element;
        if (!value.getManager().isInProject(value)) return null;
        if (!(value.getParent() instanceof XmlAttribute)) return null;
        XmlAttribute attr = (XmlAttribute) value.getParent();
        if (!"id".equals(attr.getName()) || !attr.getNamespace().isEmpty()) return null;
        XmlTag tag = attr.getParent();
        if (!MapperStatements.isMapperTag(tag)) return null;
        String kind = tag.getName();
        if (!"resultMap".equals(kind) && !"sql".equals(kind)) return null;
        XmlTag mapper = tag.getParentTag();
        if (!MapperStatements.isMapper(mapper) || PsiTreeUtil.hasErrorElements(mapper)) return null;
        String ns = mapper.getAttributeValue("namespace");
        if (ns == null || ns.isBlank() || ns.contains("${") || ns.contains("#{")) return null;
        String id = value.getValue();
        if (id == null || id.isBlank() || !id.trim().equals(id)
                || id.contains(".") || id.contains(",") || id.contains("${") || id.contains("#{")) {
            return null;
        }
        return new IdDecl(value, tag, kind, ns.trim(), id);
    }

    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        return parseDeclaration(element) != null;
    }

    @Override
    public boolean isInplaceRenameSupported() {
        return false;
    }

    @Override
    public PsiElement getElementToSearchInStringsAndComments(@NotNull PsiElement element) {
        return null;
    }

    @Override
    public void findExistingNameConflicts(@NotNull PsiElement element, @NotNull String newName,
                                          @NotNull MultiMap<PsiElement, String> conflicts) {
        IdDecl decl = parseDeclaration(element);
        if (decl == null) return;
        if (newName.equals(decl.id)) return;

        if (!newName.matches(VALID_XML_ID)) {
            conflicts.putValue(element, "Invalid MyBatis XML id '" + newName + "'");
            return;
        }

        Project project = element.getProject();
        Map<String, List<XmlAttributeValue>> defs = MapperIndex.definitions(project, decl.kind);
        List<XmlAttributeValue> currentDefs = defs.getOrDefault(decl.namespace + "." + decl.id, Collections.emptyList());
        if (currentDefs.size() != 1) {
            conflicts.putValue(element, "Ambiguous MyBatis <" + decl.kind + " id=\"" + decl.id
                    + "\">: duplicate definitions exist in namespace '" + decl.namespace + "'");
            return;
        }
        if (!defs.getOrDefault(decl.namespace + "." + newName, Collections.emptyList()).isEmpty()) {
            conflicts.putValue(element, "MyBatis namespace '" + decl.namespace + "' already defines <"
                    + decl.kind + " id=\"" + newName + "\">");
            return;
        }
        if (!decl.value.isWritable()) {
            conflicts.putValue(element, "Cannot rename non-writable MyBatis XML element");
            return;
        }
        if (hasDynamicRefsInNamespace(project, decl.namespace, decl.kind)) {
            conflicts.putValue(element, "Unsafe rename: dynamic ${...} references exist for <"
                    + decl.kind + "> in namespace '" + decl.namespace + "'");
            return;
        }
        for (PsiReference ref : collectAllXmlReferences(decl, null)) {
            if (!ref.getElement().isWritable()) {
                conflicts.putValue(ref.getElement(), "Reference file is not writable");
            }
        }
        if ("resultMap".equals(decl.kind)) {
            for (PsiLiteralExpression lit : findJavaResultMapLiterals(decl)) {
                if (!lit.isWritable()) {
                    conflicts.putValue(lit, "Java @ResultMap file is not writable");
                }
            }
        }
    }

    @Override
    public @NotNull Collection<PsiReference> findReferences(@NotNull PsiElement element,
                                                            @NotNull SearchScope searchScope,
                                                            boolean searchInCommentsAndStrings) {
        IdDecl decl = parseDeclaration(element);
        if (decl == null) return Collections.emptyList();
        return collectAllXmlReferences(decl, searchScope);
    }

    @Override
    public void renameElement(@NotNull PsiElement element, @NotNull String newName,
                              UsageInfo @NotNull [] usages, @Nullable RefactoringElementListener listener)
            throws IncorrectOperationException {
        IdDecl decl = parseDeclaration(element);
        if (decl == null) return;
        if (!newName.matches(VALID_XML_ID)) {
            throw new IncorrectOperationException("Invalid MyBatis XML id: " + newName);
        }

        // Collect Java @ResultMap string literals BEFORE mutating the XML declaration.
        List<PsiLiteralExpression> javaLiterals = "resultMap".equals(decl.kind)
                ? findJavaResultMapLiterals(decl)
                : Collections.emptyList();

        // Group XML references by XmlAttributeValue and sort descending by range offset
        // so comma-separated attributes update cleanly without offset drift.
        Map<XmlAttributeValue, List<XmlIdReferences.XmlIdReference>> byAttr = new LinkedHashMap<>();
        for (UsageInfo usage : usages) {
            PsiReference ref = usage.getReference();
            if (ref instanceof XmlIdReferences.XmlIdReference) {
                XmlAttributeValue attrVal = ((XmlIdReferences.XmlIdReference) ref).getElement();
                byAttr.computeIfAbsent(attrVal, k -> new ArrayList<>()).add((XmlIdReferences.XmlIdReference) ref);
            }
        }

        for (List<XmlIdReferences.XmlIdReference> refs : byAttr.values()) {
            refs.sort((a, b) -> Integer.compare(b.getRangeInElement().getStartOffset(),
                    a.getRangeInElement().getStartOffset()));
            for (XmlIdReferences.XmlIdReference ref : refs) {
                if (ref.getElement().isValid()) {
                    ref.handleElementRename(newName);
                }
            }
        }

        // Update matching Java @ResultMap literals
        if (!javaLiterals.isEmpty()) {
            PsiElementFactory factory = JavaPsiFacade.getInstance(decl.value.getProject()).getElementFactory();
            String qualifiedOld = decl.namespace + "." + decl.id;
            for (PsiLiteralExpression lit : javaLiterals) {
                if (!lit.isValid()) continue;
                Object val = lit.getValue();
                if (!(val instanceof String)) continue;
                String s = ((String) val).trim();
                String replacement;
                if (qualifiedOld.equals(s)) {
                    replacement = decl.namespace + "." + newName;
                } else if (decl.id.equals(s)) {
                    replacement = newName;
                } else {
                    continue;
                }
                lit.replace(factory.createExpressionFromText("\"" + replacement + "\"", lit));
            }
        }

        // Finally update the XML declaration id attribute value itself
        PsiElement renamed = ElementManipulators.handleContentChange(decl.value, newName);
        if (listener != null) {
            listener.elementRenamed(renamed != null ? renamed : decl.value);
        }
    }

    @NotNull
    private static List<PsiReference> collectAllXmlReferences(@NotNull IdDecl decl, @Nullable SearchScope scope) {
        List<PsiReference> result = new ArrayList<>();
        Project project = decl.value.getProject();
        for (XmlTag mapper : MapperIndex.allMapperRoots(project)) {
            com.intellij.openapi.progress.ProgressManager.checkCanceled();
            if (!mapper.isValid()) continue;
            for (XmlAttribute attr : PsiTreeUtil.findChildrenOfType(mapper, XmlAttribute.class)) {
                String refKind = XmlIdReferences.idRefKind(attr);
                if (!decl.kind.equals(refKind)) continue;
                XmlAttributeValue attrVal = attr.getValueElement();
                if (attrVal == null) continue;
                if (scope != null && !PsiSearchScopeUtil.isInScope(scope, attrVal)) continue;
                for (PsiReference ref : attrVal.getReferences()) {
                    if (!(ref instanceof XmlIdReferences.XmlIdReference)) continue;
                    if (ref.resolve() == decl.value) {
                        result.add(ref);
                    }
                }
            }
        }
        return result;
    }

    private static boolean hasDynamicRefsInNamespace(@NotNull Project project,
                                                     @NotNull String namespace,
                                                     @NotNull String kind) {
        for (XmlTag mapper : MapperIndex.mapperRoots(project, namespace)) {
            if (!mapper.isValid()) continue;
            for (XmlAttribute attr : PsiTreeUtil.findChildrenOfType(mapper, XmlAttribute.class)) {
                if (!kind.equals(XmlIdReferences.idRefKind(attr))) continue;
                String val = attr.getValue();
                if (val != null && (val.contains("${") || val.contains("#{"))) {
                    return true;
                }
            }
        }
        return false;
    }

    @NotNull
    private static List<PsiLiteralExpression> findJavaResultMapLiterals(@NotNull IdDecl decl) {
        Project project = decl.value.getProject();
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        PsiClass annClass = facade.findClass(RESULT_MAP_ANNOTATION, GlobalSearchScope.allScope(project));
        if (annClass == null || !annClass.isAnnotationType()) return Collections.emptyList();

        List<PsiLiteralExpression> out = new ArrayList<>();
        String qualifiedOld = decl.namespace + "." + decl.id;
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);

        AnnotatedElementsSearch.searchPsiMethods(annClass, projectScope).forEach(method -> {
            PsiAnnotation ann = method.getAnnotation(RESULT_MAP_ANNOTATION);
            if (ann == null) return true;
            PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue("value");
            if (val == null) return true;
            PsiAnnotationMemberValue[] items = val instanceof PsiArrayInitializerMemberValue
                    ? ((PsiArrayInitializerMemberValue) val).getInitializers()
                    : new PsiAnnotationMemberValue[]{val};
            PsiClass owner = method.getContainingClass();
            String ownerFqn = owner != null ? owner.getQualifiedName() : null;
            for (PsiAnnotationMemberValue item : items) {
                if (!(item instanceof PsiLiteralExpression)) continue;
                PsiLiteralExpression lit = (PsiLiteralExpression) item;
                Object raw = lit.getValue();
                if (!(raw instanceof String)) continue;
                String s = ((String) raw).trim();
                if (qualifiedOld.equals(s)) {
                    out.add(lit);
                } else if (decl.id.equals(s) && decl.namespace.equals(ownerFqn)) {
                    out.add(lit);
                }
            }
            return true;
        });
        return out;
    }
}
