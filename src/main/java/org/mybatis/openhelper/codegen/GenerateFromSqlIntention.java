package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;

import java.util.Locale;

/**
 * SQL file intention that reverse-generates a MyBatis mapper method, XML statement,
 * {@code <resultMap>}, and Java model class from the SQL statement at caret/selection
 * with safe diff preview.
 */
public final class GenerateFromSqlIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Generate MyBatis mapper method, XML, resultMap and model from SQL";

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
        PsiFile file = element.getContainingFile();
        if (!isSqlFile(file)) return false;
        String sql = SqlReverseGenerator.extractSqlAtCaretOrSelection(file, editor);
        if (sql == null) return false;
        PsiClass targetMapper = SqlReverseGenerator.findUniqueTargetMapper(project, sql);
        if (targetMapper == null) return false;
        return SqlReverseGenerator.canPlanFromSql(project, sql, targetMapper);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        PsiFile file = element.getContainingFile();
        if (!isSqlFile(file)) return;
        String sql = SqlReverseGenerator.extractSqlAtCaretOrSelection(file, editor);
        if (sql == null) return;
        PsiClass targetMapper = SqlReverseGenerator.findUniqueTargetMapper(project, sql);
        if (targetMapper == null) return;
        GenerationPlan plan = SqlReverseGenerator.planFromSql(project, sql, targetMapper, null, null);
        SafeChangeApplier.previewAndApply(project, plan);
    }

    static boolean isSqlFile(@org.jetbrains.annotations.Nullable PsiFile file) {
        if (file == null) return false;
        VirtualFile vf = file.getVirtualFile();
        String name = vf != null ? vf.getName() : file.getName();
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".sql") || lower.endsWith(".ddl");
    }
}
