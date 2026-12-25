package org.mybatis.openhelper.db;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

import java.util.Locale;

/**
 * Registered intention on local {@code .sql}/{@code .ddl} files to generate or incrementally merge
 * MyBatis CRUD artifacts (Entity, Mapper interface, Mapper XML) from the {@code CREATE TABLE} at caret
 * via mandatory diff preview.
 */
public final class GenerateCrudFromDdlIntention extends PsiElementBaseIntentionAction implements IntentionAction {
    public static final String TEXT = "Generate / merge MyBatis CRUD from DDL table";

    public GenerateCrudFromDdlIntention() {
        setText(TEXT);
    }

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public @org.jetbrains.annotations.Nullable PsiElement getElementToMakeWritable(@NotNull PsiFile currentFile) {
        return currentFile;
    }

    static boolean isDdlFile(@NotNull PsiFile file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        return name.endsWith(".sql") || name.endsWith(".ddl");
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project) || editor == null) return false;
        PsiFile file = element.getContainingFile();
        if (file == null || !isDdlFile(file)) return false;
        return CrudCodeGenerator.findDdlTableNameAtOffset(file, editor.getCaretModel().getOffset()) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        if (DumbService.isDumb(project) || editor == null) return;
        PsiFile file = element.getContainingFile();
        if (file == null || !isDdlFile(file)) return;
        GenerationPlan plan = CrudCodeGenerator.planFromDdlAtOffset(file, editor.getCaretModel().getOffset());
        SafeChangeApplier.previewAndApply(project, plan);
    }
}
