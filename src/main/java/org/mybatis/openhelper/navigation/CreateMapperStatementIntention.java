package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.HighlightDisplayKey;
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.profile.codeInspection.InspectionProjectProfileManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

/**
 * Intention action that safely inserts a missing XML statement stub into a unique writable mapper XML file.
 */
public final class CreateMapperStatementIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Create MyBatis XML statement";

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
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        if (!MapperCoverage.canCreateStatement(method)) return false;
        // Avoid duplicating the identical quick fix when MissingMapperStatementInspection highlights the method name.
        if (element == method.getNameIdentifier() && isMissingStatementInspectionEnabled(project, element)) {
            return false;
        }
        return true;
    }

    static boolean isMissingStatementInspectionEnabled(@NotNull Project project, @NotNull PsiElement element) {
        HighlightDisplayKey key = HighlightDisplayKey.find(MissingMapperStatementInspection.SHORT_NAME);
        if (key == null) return false;
        return InspectionProjectProfileManager.getInstance(project)
                .getCurrentProfile()
                .isToolEnabled(key, element);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        if (method != null) {
            MapperCoverage.createStatement(method);
        }
    }
}
