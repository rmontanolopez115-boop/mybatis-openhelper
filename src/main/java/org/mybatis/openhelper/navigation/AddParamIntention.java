package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.JavaCodeStyleManager;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

import java.util.*;

public final class AddParamIntention extends PsiElementBaseIntentionAction {
    @Override
    public @NotNull String getFamilyName() {
        return "Add MyBatis @Param annotations";
    }

    @Override
    public @NotNull String getText() {
        return getFamilyName();
    }

    private static List<PsiParameter> missing(PsiElement element) {
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class);
        if (method == null || method.getContainingClass() == null || !method.getContainingClass().isInterface()
                || method.getBody() != null || DumbService.isDumb(element.getProject())) return Collections.emptyList();
        ParameterModel model = ParameterModel.forMethod(method);
        // A single argument can be the root object itself, even with special parameters present.
        if (model == null || model.parameters.size() < 2 || model.fullyNamed) return Collections.emptyList();
        PsiClass param = JavaPsiFacade.getInstance(element.getProject()).findClass(ParameterModel.PARAM, method.getResolveScope());
        if (param == null || !param.isAnnotationType()) return Collections.emptyList();
        List<PsiParameter> missing = new ArrayList<>();
        Set<String> keys = new HashSet<>(model.roots.keySet());
        Set<String> addedNames = new HashSet<>();
        for (PsiParameter p : model.parameters) {
            if (model.aliases.containsKey(p) || p.getAnnotation(ParameterModel.PARAM) != null) continue;
            if (p.getModifierList() == null || ParameterModel.reserved(p.getName()) || !keys.add(p.getName()))
                return Collections.emptyList();
            addedNames.add(p.getName());
            missing.add(p);
        }
        return !missing.isEmpty() && ParameterEdits.safeForAddParam(method, model, addedNames)
                ? missing : Collections.emptyList();
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        return !missing(element).isEmpty();
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiElementFactory factory = JavaPsiFacade.getElementFactory(project);
        for (PsiParameter p : missing(element)) {
            PsiAnnotation a = factory.createAnnotationFromText("@" + ParameterModel.PARAM + "(\"" + p.getName() + "\")", p);
            PsiModifierList list = p.getModifierList();
            JavaCodeStyleManager.getInstance(project).shortenClassReferences(list.addBefore(a, list.getFirstChild()));
        }
    }
}
