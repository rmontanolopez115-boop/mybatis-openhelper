package org.mybatis.openhelper.codegen;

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
import org.mybatis.openhelper.navigation.MapperXmlSupport;

/**
 * XML intention that reverse-generates a {@code <resultMap>} and Java model class
 * from an existing MyBatis {@code <select>} statement with safe diff preview.
 */
public final class GenerateResultMapAndModelFromSelectIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis resultMap and Java model from SQL";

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
        XmlTag select = enclosingSelect(element);
        if (select == null) return false;
        return SqlReverseGenerator.canPlanFromSelect(select);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        XmlTag select = enclosingSelect(element);
        if (select == null) return;
        GenerationPlan plan = SqlReverseGenerator.planResultMapAndModelFromSelect(select, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }

    @Nullable
    static XmlTag enclosingSelect(@NotNull PsiElement element) {
        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        while (tag != null) {
            if (!MapperXmlSupport.isMapperTag(tag)) return null;
            if ("select".equals(tag.getName()) && MapperXmlSupport.isMapper(tag.getParentTag())) {
                return tag;
            }
            tag = tag.getParentTag();
        }
        return null;
    }
}
