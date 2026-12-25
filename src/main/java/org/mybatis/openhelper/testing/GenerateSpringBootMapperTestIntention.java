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
 * Optional intention action for generating a Spring Boot {@code @MybatisTest} Mapper slice test
 * (or safely appending a single missing test method), shown only when required Spring Boot MyBatis
 * test dependencies are confirmed available in the mapper's module.
 */
public final class GenerateSpringBootMapperTestIntention extends PsiElementBaseIntentionAction {
    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return "Generate Spring Boot @MybatisTest Mapper test";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        StandaloneMapperTestGenerator.ResolvedTarget target = StandaloneMapperTestGenerator.resolveTarget(element);
        return target != null
                && StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(target.mapperInterface);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        StandaloneMapperTestGenerator.ResolvedTarget target = StandaloneMapperTestGenerator.resolveTarget(element);
        if (target == null) return;
        GenerationPlan plan = StandaloneMapperTestGenerator.planForMapper(
                target.mapperInterface,
                target.singleMethod,
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST,
                null,
                null);
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
