package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

/**
 * Intention action for generating a standalone JUnit Mapper test class (or safely appending
 * a missing single-method test) with mandatory diff preview and zero live DB credentials.
 */
public final class GenerateMapperTestIntention extends PsiElementBaseIntentionAction {
    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return "Generate standalone MyBatis Mapper test";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        return StandaloneMapperTestGenerator.resolveTarget(element) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        StandaloneMapperTestGenerator.ResolvedTarget target = StandaloneMapperTestGenerator.resolveTarget(element);
        if (target == null) return;
        GenerationPlan plan = StandaloneMapperTestGenerator.planForMapper(
                target.mapperInterface, target.singleMethod, null, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
