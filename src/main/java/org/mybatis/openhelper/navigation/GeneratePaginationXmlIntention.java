package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Generates companion MyBatis paginated and count queries from an XML {@code <select>} statement.
 */
public final class GeneratePaginationXmlIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis pagination query";

    @Override
    public @NotNull String getFamilyName() {
        return TEXT;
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
        XmlTag select = enclosingSelect(element);
        return PaginationGenerator.analyzeFromXmlTag(select) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        XmlTag select = enclosingSelect(element);
        PaginationGenerator.generate(PaginationGenerator.analyzeFromXmlTag(select));
    }

    static XmlTag enclosingSelect(PsiElement element) {
        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        while (tag != null) {
            if (!MapperStatements.isMapperTag(tag)) return null;
            if ("select".equals(tag.getName()) && MapperStatements.isMapper(tag.getParentTag())) {
                return tag;
            }
            tag = tag.getParentTag();
        }
        return null;
    }
}
