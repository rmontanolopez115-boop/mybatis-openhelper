package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiElement;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Intention action that runs offline execution plan preview generation and static slow-SQL diagnosis
 * on a MyBatis XML statement or Java mapper method. Never executes against a live database.
 */
public final class DiagnoseSqlPerformanceIntention extends PsiElementBaseIntentionAction {
    public static final Key<ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport> LAST_SLOW_SQL_REPORT_KEY =
            Key.create("mybatis.openhelper.lastSlowSqlReport");

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return "Diagnose MyBatis SQL execution plan and performance (offline)";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        return ParameterizedSqlTester.resolveStatementTag(element) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        XmlTag tag = ParameterizedSqlTester.resolveStatementTag(element);
        if (tag == null) return;
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report =
                ExecutionPlanAndSlowSqlAnalyzer.diagnoseStatement(tag);
        project.putUserData(LAST_SLOW_SQL_REPORT_KEY, report);

        XmlTag mapperRoot = tag.getParentTag();
        String ns = mapperRoot != null ? mapperRoot.getAttributeValue("namespace") : null;
        boolean shownInLab = MyBatisSqlLabToolWindowFactory.showSlowSqlReport(
                project, report.sql, ns, report);
        if (!shownInLab
                && !ApplicationManager.getApplication().isHeadlessEnvironment()
                && !ApplicationManager.getApplication().isUnitTestMode()) {
            Messages.showInfoMessage(project, report.formatSummary(),
                    "MyBatis Execution Plan & Slow SQL Diagnosis (Offline)");
        }
    }

    @Nullable
    public static ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport getLastReport(@NotNull Project project) {
        return project.getUserData(LAST_SLOW_SQL_REPORT_KEY);
    }
}
