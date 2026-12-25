package org.mybatis.openhelper.testing;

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
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.codegen.SqlReverseGenerator;

/**
 * Registered IDE actions for Phase 7 offline read-only tools:
 * MyBatis log-to-SQL conversion, parameterized SQL testing, execution plan &amp; slow SQL diagnosis,
 * pasted EXPLAIN output analysis, and standalone Mapper test generation.
 */
public final class MyBatisTestingActions {
    public static final Key<ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport> LAST_EXPLAIN_REPORT_KEY =
            Key.create("mybatis.openhelper.lastParsedExplainReport");

    private MyBatisTestingActions() {}

    @Nullable
    public static ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport getLastExplainReport(@NotNull Project project) {
        return project.getUserData(LAST_EXPLAIN_REPORT_KEY);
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

    private static boolean isHeadlessOrTest() {
        return ApplicationManager.getApplication().isHeadlessEnvironment()
                || ApplicationManager.getApplication().isUnitTestMode();
    }

    private static boolean isSqlFile(@NotNull PsiFile file) {
        String name = file.getName().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".sql") || name.endsWith(".ddl");
    }

    public static final class ConvertMyBatisLogAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabledAndVisible(e.getProject() != null);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null) return;
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);

            String input = null;
            if (editor != null && editor.getSelectionModel().hasSelection()) {
                input = editor.getSelectionModel().getSelectedText();
            } else if (file != null && file.getText().contains("Preparing:")) {
                input = file.getText();
            } else if (!isHeadlessOrTest()) {
                input = Messages.showMultilineInputDialog(
                        project,
                        "Paste MyBatis log lines (==> Preparing: / ==> Parameters:). Offline preview only — never executed:",
                        "Convert MyBatis Log to SQL",
                        "",
                        null,
                        null);
            }
            if (input == null) return;

            MyBatisLogConverter.ConversionResult result = MyBatisLogConverter.convert(input);
            project.putUserData(MyBatisLogConsoleFilterProvider.LAST_LOG_CONVERSION_KEY, result);
            project.putUserData(MyBatisLogConsoleFilterProvider.LAST_LOG_RAW_INPUT_KEY, input);
            boolean shownInLab = MyBatisSqlLabToolWindowFactory.showLogConversion(project, input, result);
            if (!shownInLab && !isHeadlessOrTest()) {
                Messages.showInfoMessage(project, result.formatAll(),
                        "MyBatis Log to SQL (Offline Read-Only Preview)");
            }
        }
    }

    public static final class TestParameterizedSqlAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            e.getPresentation().setEnabledAndVisible(ParameterizedSqlTester.resolveStatementTag(el) != null);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            XmlTag tag = ParameterizedSqlTester.resolveStatementTag(elementAtCaret(e));
            if (tag == null) return;
            TestParameterizedSqlIntention.runParameterizedPreview(project, tag);
        }
    }

    public static final class DiagnoseSqlPerformanceAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            if (project == null || file == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            boolean ok = ParameterizedSqlTester.resolveStatementTag(elementAtCaret(e)) != null
                    || isSqlFile(file);
            e.getPresentation().setEnabledAndVisible(ok);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || file == null || DumbService.isDumb(project)) return;

            ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report = null;
            String namespace = null;
            XmlTag tag = ParameterizedSqlTester.resolveStatementTag(elementAtCaret(e));
            if (tag != null) {
                report = ExecutionPlanAndSlowSqlAnalyzer.diagnoseStatement(tag);
                XmlTag mapperRoot = tag.getParentTag();
                namespace = mapperRoot != null ? mapperRoot.getAttributeValue("namespace") : null;
            } else if (isSqlFile(file)) {
                String sql = SqlReverseGenerator.extractSqlAtCaretOrSelection(file, editor);
                if (sql != null && !sql.isBlank()) {
                    report = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(project, sql, null);
                }
            }
            if (report == null) return;
            project.putUserData(DiagnoseSqlPerformanceIntention.LAST_SLOW_SQL_REPORT_KEY, report);
            boolean shownInLab = MyBatisSqlLabToolWindowFactory.showSlowSqlReport(
                    project, report.sql, namespace, report);
            if (!shownInLab && !isHeadlessOrTest()) {
                Messages.showInfoMessage(project, report.formatSummary(),
                        "MyBatis Execution Plan & Slow SQL Diagnosis (Offline)");
            }
        }
    }

    public static final class AnalyzeExplainOutputAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabledAndVisible(e.getProject() != null);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null) return;
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);

            String input = null;
            if (editor != null && editor.getSelectionModel().hasSelection()) {
                input = editor.getSelectionModel().getSelectedText();
            } else if (file != null && !file.getText().isBlank() && isHeadlessOrTest()) {
                input = file.getText();
            } else if (!isHeadlessOrTest()) {
                input = Messages.showMultilineInputDialog(
                        project,
                        "Paste MySQL EXPLAIN (table / \\G / FORMAT=JSON / FORMAT=TREE / ANALYZE), "
                                + "PostgreSQL EXPLAIN (text / ANALYZE / FORMAT JSON), or Oracle DBMS_XPLAN output (offline analysis only):",
                        "Analyze EXPLAIN Execution Plan (Offline)",
                        "",
                        null,
                        null);
            }
            if (input == null) return;

            ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport report =
                    ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(input);
            project.putUserData(LAST_EXPLAIN_REPORT_KEY, report);
            boolean shownInLab = MyBatisSqlLabToolWindowFactory.showExplainReport(project, input, report);
            if (!shownInLab && !isHeadlessOrTest()) {
                Messages.showInfoMessage(project, report.formatSummary(),
                        "Offline EXPLAIN Execution Plan Diagnosis");
            }
        }
    }

    public static final class GenerateMapperTestAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            e.getPresentation().setEnabledAndVisible(
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e)) != null);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            StandaloneMapperTestGenerator.ResolvedTarget target =
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e));
            if (target == null) return;
            GenerationPlan plan = StandaloneMapperTestGenerator.planForMapper(
                    target.mapperInterface, target.singleMethod, null, null);
            SafeChangeApplier.previewAndApply(project, plan);
        }
    }

    public static final class GenerateSpringBootMapperTestAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            StandaloneMapperTestGenerator.ResolvedTarget target =
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e));
            boolean available = target != null
                    && StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(target.mapperInterface);
            e.getPresentation().setEnabledAndVisible(available);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            StandaloneMapperTestGenerator.ResolvedTarget target =
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e));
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

    public static final class GenerateMybatisPlusMapperTestAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            StandaloneMapperTestGenerator.ResolvedTarget target =
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e));
            boolean available = target != null
                    && StandaloneMapperTestGenerator.isMybatisPlusTestAvailable(target.mapperInterface);
            e.getPresentation().setEnabledAndVisible(available);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            StandaloneMapperTestGenerator.ResolvedTarget target =
                    StandaloneMapperTestGenerator.resolveTarget(elementAtCaret(e));
            if (target == null) return;
            GenerationPlan plan = StandaloneMapperTestGenerator.planForMapper(
                    target.mapperInterface,
                    target.singleMethod,
                    StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST,
                    null,
                    null);
            SafeChangeApplier.previewAndApply(project, plan);
        }
    }
}
