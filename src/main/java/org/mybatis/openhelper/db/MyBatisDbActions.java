package org.mybatis.openhelper.db;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

/**
 * Registered IDE actions for offline database-metadata CRUD generation, incremental merge,
 * and offline database consistency checks.
 */
public final class MyBatisDbActions {
    public static final Key<DatabaseConsistencyChecker.ConsistencyReport> LAST_CONSISTENCY_REPORT_KEY =
            Key.create("mybatis.openhelper.lastConsistencyReport");

    private MyBatisDbActions() {}

    @Nullable
    public static DatabaseConsistencyChecker.ConsistencyReport getLastConsistencyReport(@NotNull Project project) {
        return project.getUserData(LAST_CONSISTENCY_REPORT_KEY);
    }

    @Nullable
    private static PsiElement elementAtCaret(@NotNull AnActionEvent e) {
        PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        if (file == null) return null;
        if (editor == null) return file;
        int offset = editor.getCaretModel().getOffset();
        PsiElement el = file.findElementAt(offset);
        if (el == null && offset > 0) el = file.findElementAt(offset - 1);
        return el;
    }

    public static final class GenerateCrudFromSchemaAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || file == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            if (GenerateCrudFromDdlIntention.isDdlFile(file) && editor != null) {
                boolean hasTable = CrudCodeGenerator.findDdlTableNameAtOffset(
                        file, editor.getCaretModel().getOffset()) != null;
                e.getPresentation().setEnabledAndVisible(hasTable);
                return;
            }
            PsiElement el = elementAtCaret(e);
            e.getPresentation().setEnabledAndVisible(el != null && MergeCrudWithSchemaIntention.canMergeForElement(el));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || file == null || DumbService.isDumb(project)) return;

            if (GenerateCrudFromDdlIntention.isDdlFile(file) && editor != null) {
                GenerationPlan plan = CrudCodeGenerator.planFromDdlAtOffset(file, editor.getCaretModel().getOffset());
                SafeChangeApplier.previewAndApply(project, plan);
                return;
            }
            PsiElement el = elementAtCaret(e);
            if (el != null) {
                GenerationPlan plan = MergeCrudWithSchemaIntention.buildPlanForElement(el);
                if (plan != null) {
                    SafeChangeApplier.previewAndApply(project, plan);
                }
            }
        }
    }

    public static final class CheckDatabaseConsistencyAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            e.getPresentation().setEnabledAndVisible(project != null && !DumbService.isDumb(project));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            DatabaseConsistencyChecker.ConsistencyReport report =
                    DatabaseConsistencyChecker.checkProject(project, null);
            project.putUserData(LAST_CONSISTENCY_REPORT_KEY, report);
            if (!ApplicationManager.getApplication().isHeadlessEnvironment()
                    && !ApplicationManager.getApplication().isUnitTestMode()) {
                if (report.isClean()) {
                    Messages.showInfoMessage(project, report.formatSummary(), "MyBatis Database Consistency Check");
                } else {
                    Messages.showWarningDialog(project, report.formatSummary(), "MyBatis Database Consistency Check");
                }
            }
        }
    }
}
