package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Generates a companion MyBatis-Plus {@code Page<T> *Page(Page<T>, ...)} method and XML statement
 * from an XML {@code <select>} when MyBatis-Plus {@code Page<T>} is confirmed available in the module.
 */
public final class GenerateMyBatisPlusPaginationXmlIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis-Plus Page<T> pagination query";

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
        XmlTag select = GeneratePaginationXmlIntention.enclosingSelect(element);
        return PaginationGenerator.analyzeFromXmlTag(select, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        XmlTag select = GeneratePaginationXmlIntention.enclosingSelect(element);
        PaginationGenerator.generate(
                PaginationGenerator.analyzeFromXmlTag(select, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));
    }
}
