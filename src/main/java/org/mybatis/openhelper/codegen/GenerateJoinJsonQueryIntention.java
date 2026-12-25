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
 * Java intention that generates a dialect-aware SQL JSON aggregation JOIN query,
 * typed JSON view DTO, {@code <resultMap>}, and mapper method with safe diff preview.
 */
public final class GenerateJoinJsonQueryIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis JSON aggregation JOIN query";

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
        return JoinQueryGenerator.canPlanJoin(cls, JoinQueryGenerator.JoinMode.JSON_AGGREGATION);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return;
        GenerationPlan plan = JoinQueryGenerator.planJoinQuery(cls, JoinQueryGenerator.JoinMode.JSON_AGGREGATION, null, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
