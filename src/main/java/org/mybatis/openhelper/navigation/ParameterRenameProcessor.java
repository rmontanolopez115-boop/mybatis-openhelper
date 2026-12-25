package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.lang.xml.XMLLanguage;
import com.intellij.psi.search.PsiSearchScopeUtil;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;
import com.intellij.refactoring.listeners.RefactoringElementListener;
import com.intellij.refactoring.rename.RenamePsiElementProcessor;
import com.intellij.usageView.UsageInfo;
import com.intellij.util.containers.MultiMap;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Statically safe rename for explicit {@code @Param} aliases and local XML aliases
 * ({@code foreach/@item}, {@code foreach/@index}, {@code bind/@name}).
 */
public final class ParameterRenameProcessor extends RenamePsiElementProcessor {
    static PsiMethod method(PsiElement element) {
        if (!(element instanceof PsiLiteralExpression) || DumbService.isDumb(element.getProject())) return null;
        PsiAnnotation a = PsiTreeUtil.getParentOfType(element, PsiAnnotation.class);
        if (a == null || !ParameterModel.PARAM.equals(a.getQualifiedName()) || a.findDeclaredAttributeValue("value") != element) return null;
        PsiParameter p = PsiTreeUtil.getParentOfType(a, PsiParameter.class);
        if (p == null || !(p.getDeclarationScope() instanceof PsiMethod)) return null;
        PsiMethod method = (PsiMethod) p.getDeclarationScope();
        ParameterModel model = ParameterModel.forMethod(method);
        return model != null && model.aliases.get(p) == element && !MapperIndex.targets(method).isEmpty() ? method : null;
    }

    static boolean isLocalAliasDeclaration(PsiElement element) {
        if (!(element instanceof XmlAttributeValue) || DumbService.isDumb(element.getProject())) return false;
        XmlAttributeValue value = (XmlAttributeValue) element;
        if (!(value.getParent() instanceof XmlAttribute)) return false;
        XmlAttribute attr = (XmlAttribute) value.getParent();
        if (!ParameterModel.isLocalAliasAttribute(attr)) return false;
        String name = attr.getValue();
        if (name == null || ParameterModel.reserved(name)) return false;
        ParameterModel.Scope scope = ParameterModel.scopeAt(value);
        return scope != null && !scope.models.isEmpty() && !scope.hasUntrustedCaller;
    }

    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        return method(element) != null || isLocalAliasDeclaration(element);
    }

    @Override
    public boolean isInplaceRenameSupported() {
        return false;
    }

    @Override
    public PsiElement getElementToSearchInStringsAndComments(@NotNull PsiElement element) {
        return null;
    }

    private static boolean allowedParam(PsiElement alias, String name) {
        PsiMethod method = method(alias);
        if (method == null || ParameterModel.reserved(name)) return false;
        ParameterModel model = ParameterModel.forMethod(method);
        return model != null && model.fullyNamed && !model.roots.containsKey(name)
                && ParameterEdits.safe(method, model, name) && !paramReferences(alias, null).isEmpty();
    }

    private static boolean allowedLocal(XmlAttributeValue declaration, String name) {
        return isLocalAliasDeclaration(declaration) && ParameterEdits.safeLocalAlias(declaration, name);
    }

    @Override
    public void findExistingNameConflicts(@NotNull PsiElement alias, @NotNull String name,
                                          @NotNull MultiMap<PsiElement, String> conflicts) {
        if (alias instanceof PsiLiteralExpression) {
            if (!allowedParam(alias, name)) {
                conflicts.putValue(alias, "Unsafe MyBatis alias rename: conflicting name or incomplete binding information");
            }
        } else if (alias instanceof XmlAttributeValue) {
            if (!allowedLocal((XmlAttributeValue) alias, name)) {
                conflicts.putValue(alias, "Unsafe MyBatis local alias rename: conflicting name, variable capture, or unsupported scope");
            }
        }
    }

    @Override
    public @NotNull Collection<PsiReference> findReferences(@NotNull PsiElement alias, @NotNull SearchScope scope, boolean comments) {
        if (alias instanceof PsiLiteralExpression) return paramReferences(alias, scope);
        if (alias instanceof XmlAttributeValue) return localReferences((XmlAttributeValue) alias, scope);
        return Collections.emptyList();
    }

    private static List<PsiReference> paramReferences(PsiElement alias, SearchScope scope) {
        List<PsiReference> refs = new ArrayList<>();
        PsiMethod method = method(alias);
        if (method == null) return refs;
        Set<XmlTag> sqlFragments = new LinkedHashSet<>();
        for (XmlAttributeValue id : MapperIndex.targets(method)) {
            XmlTag statement = PsiTreeUtil.getParentOfType(id, XmlTag.class);
            collectBindingReferences(statement, alias, scope, refs);
            SqlIncludeSupport.collectTransitiveStaticSqlFragments(statement, sqlFragments);
        }
        for (XmlTag sql : sqlFragments) {
            collectBindingReferences(sql, alias, scope, refs);
        }
        return refs;
    }

    private static List<PsiReference> localReferences(XmlAttributeValue declaration, SearchScope scope) {
        List<PsiReference> refs = new ArrayList<>();
        XmlTag top = ParameterModel.enclosingStatementOrSql(declaration);
        if (top == null) return refs;
        ParameterModel.Scope declScope = ParameterModel.scopeAt(declaration);
        Map<String, ParameterModel.IncludeProp> baseProps = (declScope != null && !declScope.models.isEmpty())
                ? declScope.models.get(0).includeProperties
                : Collections.emptyMap();
        Set<XmlTag> containers = new LinkedHashSet<>();
        containers.add(top);
        SqlIncludeSupport.collectTransitiveStaticSqlFragments(top, containers, baseProps);
        if (SqlIncludeSupport.isTopLevelSql(top)) {
            SqlIncludeSupport.FragmentCallAnalysis callers = SqlIncludeSupport.analyzeFragmentCallers(top);
            for (XmlTag stmt : callers.callerStatements) {
                containers.add(stmt);
                SqlIncludeSupport.collectTransitiveStaticSqlFragments(stmt, containers);
            }
        }
        for (XmlTag container : containers) {
            collectBindingReferences(container, declaration, scope, refs);
        }
        return refs;
    }

    private static void collectBindingReferences(XmlTag statement, PsiElement target, SearchScope scope, List<PsiReference> refs) {
        if (statement == null) return;
        PsiTreeUtil.processElements(statement, e -> {
            if ((XmlSqlTextSupport.isSqlDataToken(e) || e instanceof XmlAttributeValue)
                    && (scope == null || PsiSearchScopeUtil.isInScope(scope, e))) {
                for (PsiReference ref : e.getReferences()) {
                    if (ref instanceof ParameterReferences.BindingReference && ref.resolve() == target) {
                        refs.add(ref);
                    }
                }
            }
            return true;
        });
    }

    @Override
    public void renameElement(@NotNull PsiElement alias, @NotNull String name, UsageInfo @NotNull [] usages,
                              @Nullable RefactoringElementListener listener) {
        if (alias instanceof PsiLiteralExpression) {
            renameParamAlias((PsiLiteralExpression) alias, name, usages, listener);
        } else if (alias instanceof XmlAttributeValue) {
            renameLocalAlias((XmlAttributeValue) alias, name, usages, listener);
        }
    }

    private static void renameParamAlias(PsiLiteralExpression alias, String name, UsageInfo[] usages,
                                         @Nullable RefactoringElementListener listener) {
        // Recheck after preview. Never apply an alias rename to a selected subset of its usages.
        if (!allowedParam(alias, name)) return;
        List<PsiReference> refs = paramReferences(alias, null);
        if (refs.isEmpty() || refs.size() != usages.length) return;
        String expected = String.valueOf(alias.getValue());
        List<Runnable> edits = collectEdits(refs, usages, expected, name);
        if (edits == null) return;
        CodeStyleManager.getInstance(alias.getProject()).performActionWithFormatterDisabled((Runnable) () -> edits.forEach(Runnable::run));
        PsiElement renamed = ElementManipulators.handleContentChange(alias, name);
        if (listener != null) listener.elementRenamed(renamed);
    }

    private static void renameLocalAlias(XmlAttributeValue declaration, String name, UsageInfo[] usages,
                                         @Nullable RefactoringElementListener listener) {
        if (!allowedLocal(declaration, name)) return;
        List<PsiReference> refs = localReferences(declaration, null);
        if (refs.size() != usages.length) return;
        String expected = declaration.getValue();
        List<Runnable> edits = collectEdits(refs, usages, expected, name);
        if (edits == null) return;
        CodeStyleManager.getInstance(declaration.getProject()).performActionWithFormatterDisabled((Runnable) () -> {
            edits.forEach(Runnable::run);
            PsiElement renamed = ElementManipulators.handleContentChange(declaration, name);
            if (listener != null) listener.elementRenamed(renamed);
        });
    }

    private static List<Runnable> collectEdits(List<PsiReference> refs, UsageInfo[] usages, String expected, String name) {
        Map<PsiElement, Set<TextRange>> selected = new HashMap<>();
        for (UsageInfo usage : usages) {
            PsiReference ref = usage.getReference();
            if (ref == null) return null;
            selected.computeIfAbsent(ref.getElement(), key -> new HashSet<>()).add(ref.getRangeInElement());
        }
        Map<PsiElement, List<TextRange>> edits = new LinkedHashMap<>();
        for (PsiReference ref : refs) {
            PsiElement element = ref.getElement();
            if (!selected.containsKey(element) || !selected.get(element).remove(ref.getRangeInElement())) return null;
            TextRange range = ref.getRangeInElement();
            if (!element.isWritable() || !range.substring(element.getText()).equals(expected)) return null;
            PsiElement host = element;
            if (element instanceof XmlToken) {
                host = XmlSqlTextSupport.enclosingXmlText(element);
                if (host == null) return null;
                range = range.shiftRight(element.getTextOffset() - host.getTextRange().getStartOffset());
            }
            edits.computeIfAbsent(host, ignored -> new ArrayList<>()).add(range);
        }

        // Parse every replacement before changing any PSI. Keep CDATA delimiters and entities verbatim.
        List<Runnable> actions = new ArrayList<>();
        for (Map.Entry<PsiElement, List<TextRange>> edit : edits.entrySet()) {
            PsiElement target = edit.getKey();
            List<TextRange> ranges = edit.getValue();
            ranges.sort(Comparator.comparingInt(TextRange::getStartOffset).reversed());
            if (target instanceof XmlText) {
                StringBuilder raw = new StringBuilder(target.getText());
                for (TextRange range : ranges) {
                    raw.replace(range.getStartOffset(), range.getEndOffset(), name);
                }
                XmlTag wrapper = XmlElementFactory.getInstance(target.getProject())
                        .createTagFromText("<t>" + raw + "</t>", XMLLanguage.INSTANCE);
                XmlText[] parsed = wrapper.getValue().getTextElements();
                if (parsed.length != 1 || !parsed[0].textMatches(raw)) return null;
                actions.add(() -> target.replace(parsed[0]));
            } else {
                for (TextRange range : ranges) {
                    actions.add(() -> ElementManipulators.handleContentChange(target, range, name));
                }
            }
        }
        return actions;
    }
}
