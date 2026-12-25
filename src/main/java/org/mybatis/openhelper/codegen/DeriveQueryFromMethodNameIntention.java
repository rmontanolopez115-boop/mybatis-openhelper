package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Java intention that derives MyBatis SQL, parameter list, and return type from a mapper method name,
 * previewing all diffs safely before applying any edits.
 */
public final class DeriveQueryFromMethodNameIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Derive MyBatis SQL and signature from method name";

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return TEXT;
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public @Nullable PsiElement getElementToMakeWritable(@NotNull PsiFile currentFile) {
        return currentFile;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        return MethodNameQueryDeriver.canDerive(method);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        if (method == null) return;
        GenerationPlan plan = MethodNameQueryDeriver.planForExistingMethod(method);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
