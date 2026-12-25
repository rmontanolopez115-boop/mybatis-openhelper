package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

/**
 * Intention action that safely generates a MyBatis mapper XML file for an interface when none exists.
 */
public final class GenerateMapperXmlIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis mapper XML";

    @Override
    public @NotNull String getFamilyName() {
        return TEXT;
    }

    @Override
    public @NotNull String getText() {
        return TEXT;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (!MapperCoverage.canCreateMapperXml(cls)) return false;
        // Avoid duplicating the identical quick fix when MissingMapperStatementInspection highlights the class/method name.
        if (CreateMapperStatementIntention.isMissingStatementInspectionEnabled(project, element)) {
            if (element == cls.getNameIdentifier() && MapperCoverage.isMissingMapperXml(cls)) {
                return false;
            }
            PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
            if (method != null && element == method.getNameIdentifier() && MapperCoverage.isMissingStatement(method)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls != null) {
            MapperCoverage.createMapperXml(cls, editor != null);
        }
    }
}
