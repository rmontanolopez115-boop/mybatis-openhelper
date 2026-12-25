package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Java intention that generates a flat LEFT JOIN query ({@code <association>} / {@code <collection>}
 * with {@code columnPrefix}) for a mapper interface with safe diff preview.
 */
public final class GenerateJoinQueryIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis JOIN query (association/collection)";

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
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null || !cls.isInterface()) return false;
        return JoinQueryGenerator.canPlanJoin(cls, JoinQueryGenerator.JoinMode.FLAT);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return;
        GenerationPlan plan = JoinQueryGenerator.planJoinQuery(cls, JoinQueryGenerator.JoinMode.FLAT, null, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
