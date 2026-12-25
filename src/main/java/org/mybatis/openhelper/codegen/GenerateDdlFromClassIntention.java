package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

/**
 * Java intention that generates a dialect-aware SQL {@code CREATE TABLE} DDL file from a Java entity class
 * with safe diff preview (refusing to overwrite existing DDL files).
 */
public final class GenerateDdlFromClassIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate SQL DDL from Java class";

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
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return false;
        return ClassToDdlGenerator.canCreateDdlFile(cls);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return;
        GenerationPlan plan = ClassToDdlGenerator.planCreateDdlFile(cls, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
